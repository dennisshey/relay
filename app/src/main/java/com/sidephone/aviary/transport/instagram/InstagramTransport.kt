package com.sidephone.aviary.transport.instagram

import android.content.Context
import android.util.Log
import com.sidephone.aviary.data.ConversationEntity
import com.sidephone.aviary.data.ContactNames
import com.sidephone.aviary.data.InboxCategory
import com.sidephone.aviary.data.MessageEntity
import com.sidephone.aviary.data.MessageStatus
import com.sidephone.aviary.data.Protocol
import com.sidephone.aviary.data.UnifiedRepository
import com.sidephone.aviary.data.isGroup
import com.sidephone.aviary.data.shouldSilenceNotification
import com.sidephone.aviary.transport.MessageTransport
import com.sidephone.aviary.transport.TransportStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Instagram DMs over the private mobile API. Login is username/password (+2FA); receiving is
 * inbox polling for now (Facebook-MQTT realtime is a later milestone). Meta offers no official
 * personal-DM API, so this is an unofficial client — there is a real account-ban risk.
 */
class InstagramTransport(
    private val context: Context,
    private val repo: UnifiedRepository,
    private val scope: CoroutineScope,
    private val contactNames: ContactNames,
    private val avatarStore: com.sidephone.aviary.data.AvatarStore,
    private val mediaStore: com.sidephone.aviary.data.MediaStore,
) : MessageTransport {

    override val id = ID
    override val protocol = Protocol.INSTAGRAM

    private val device = InstagramDevice(context)
    private val account = InstagramAccount(context)
    private val api = InstagramApi(device, account)

    private val _status = MutableStateFlow<TransportStatus>(TransportStatus.NeedsSetup("Log in to Instagram"))
    override val status: StateFlow<TransportStatus> = _status

    /** Drives the login UI. */
    sealed class SetupState {
        data object LoggedOut : SetupState()
        data class AwaitingTwoFactor(
            val identifier: String,
            val username: String,
            val method: String,
        ) : SetupState()
        data class Challenge(val note: String) : SetupState()
        data object Ready : SetupState()
    }
    private val _setup = MutableStateFlow<SetupState>(SetupState.LoggedOut)
    val setup: StateFlow<SetupState> = _setup

    private var pollJob: Job? = null
    private val pollGate = InstagramPoll.PollGate()
    private var failureStreak = 0
    @Volatile private var authStopped = false

    override suspend fun start() {
        if (account.isLoggedIn) {
            if (authStopped) {
                _setup.value = SetupState.LoggedOut
                _status.value = TransportStatus.NeedsSetup(MSG_RELOGIN)
                return
            }
            _setup.value = SetupState.Ready
            _status.value = TransportStatus.Ready
            startPolling()
        } else {
            authStopped = false
            _setup.value = SetupState.LoggedOut
            _status.value = TransportStatus.NeedsSetup("Log in to Instagram")
        }
    }

    suspend fun login(username: String, password: String): Result<Unit> = withContext(Dispatchers.IO) {
        _status.value = TransportStatus.Linking("Logging in…")
        when (val r = api.login(username, password)) {
            is InstagramApi.LoginResult.Success -> { onLoggedIn(); Result.success(Unit) }
            is InstagramApi.LoginResult.TwoFactor -> {
                _setup.value = SetupState.AwaitingTwoFactor(r.identifier, r.username, r.method)
                _status.value = TransportStatus.Linking(InstagramLogin.twoFactorPrompt(r.method, r.username))
                Result.failure(TwoFactorNeeded)
            }
            is InstagramApi.LoginResult.Challenge -> {
                _setup.value = SetupState.Challenge(r.message)
                _status.value = TransportStatus.NeedsSetup(r.message)
                Result.failure(IllegalStateException(r.message))
            }
            is InstagramApi.LoginResult.Error -> {
                _status.value = TransportStatus.NeedsSetup(r.message)
                Result.failure(IllegalStateException(r.message))
            }
        }
    }

    suspend fun submitTwoFactor(code: String, method: String? = null): Result<Unit> = withContext(Dispatchers.IO) {
        val s = _setup.value as? SetupState.AwaitingTwoFactor
            ?: return@withContext Result.failure(IllegalStateException("not awaiting 2FA"))
        val chosen = method ?: s.method
        when (val r = api.submitTwoFactor(code, s.identifier, s.username, chosen)) {
            is InstagramApi.LoginResult.Success -> { onLoggedIn(); Result.success(Unit) }
            else -> {
                val message = InstagramLogin.twoFactorSubmitMessage(
                    success = false,
                    challengeMessage = (r as? InstagramApi.LoginResult.Challenge)?.message,
                    errorMessage = (r as? InstagramApi.LoginResult.Error)?.message,
                    stillTwoFactor = r is InstagramApi.LoginResult.TwoFactor,
                    method = (r as? InstagramApi.LoginResult.TwoFactor)?.method ?: chosen,
                    username = (r as? InstagramApi.LoginResult.TwoFactor)?.username ?: s.username,
                ) ?: InstagramLogin.MSG_CHOOSE_2FA
                if (r is InstagramApi.LoginResult.Challenge) {
                    _setup.value = SetupState.Challenge(message)
                    _status.value = TransportStatus.NeedsSetup(message)
                } else if (r is InstagramApi.LoginResult.Error) {
                    _status.value = TransportStatus.NeedsSetup(message)
                }
                Result.failure(IllegalStateException(message))
            }
        }
    }

    private fun onLoggedIn() {
        authStopped = false
        failureStreak = 0
        _setup.value = SetupState.Ready
        _status.value = TransportStatus.Ready
        startPolling()
    }

    fun isLoggedIn(): Boolean = account.isLoggedIn

    fun stopForRestore() {
        authStopped = false
        pollJob?.cancel()
        pollJob = null
        failureStreak = 0
    }

    fun logout() {
        authStopped = false
        pollJob?.cancel()
        pollJob = null
        failureStreak = 0
        account.clear()
        _setup.value = SetupState.LoggedOut
        _status.value = TransportStatus.NeedsSetup("Log in to Instagram")
    }

    // item_id -> client_context, captured while polling; used to thread outgoing replies.
    private val replyContexts = java.util.concurrent.ConcurrentHashMap<String, String>()

    // Old builds cached the first member's face under a group's thread id. Reconcile each group
    // once per process so that stale photo is removed or replaced with Instagram's group image.
    private val reconciledGroupAvatars = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    // ---- receiving (inbox polling) ----------------------------------------

    private fun startPolling() {
        if (authStopped || pollJob?.isActive == true) return
        val app = context.applicationContext as? com.sidephone.aviary.RelayApp
        pollJob = scope.launch(Dispatchers.IO) {
            // One-time cleanup of the pre-reconciliation duplicates (optimistic rows that had no
            // server id, so the poll inserted a second copy). Safe: only deletes twinned rows.
            runCatching { repo.deleteOrphanOptimisticDuplicates(ID) }
                .onFailure { Log.w(TAG, "dup cleanup", it) }
            while (isActive) {
                val fetched = try {
                    pollOnce()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "inbox sync", t)
                    InstagramPoll.afterInbox(0, "", emptyList(), failureStreak, Math.random())
                }
                // A poll already inside the gate made no calls. Wait, then try again.
                if (fetched == null) {
                    delay(InstagramPoll.INITIAL_BACKOFF_MS)
                    continue
                }
                failureStreak = fetched.nextFailureCount
                if (fetched.terminalAuthReason != null) {
                    Log.w(TAG, "instagram auth rejected (${fetched.terminalAuthReason}); stopping poll")
                    authStopped = true
                    pollJob = null
                    _setup.value = SetupState.LoggedOut
                    _status.value = TransportStatus.NeedsSetup(MSG_RELOGIN)
                    break
                }
                val wait = fetched.delayMs ?: if (app?.isForeground == true) 12_000L else 30_000L
                delay(wait)
            }
        }
    }

    /**
     * Instagram keeps DMs in more than one place, and only the default one comes back from a
     * plain inbox fetch. A thread the account has filed under General reads as an ordinary
     * conversation but is invisible to that request, which is why messages seemed to arrive
     * only sometimes. Pending threads (people not accepted yet) land in the secondary inbox,
     * matching how Instagram itself keeps requests out of your notifications.
     */
    /**
     * Primary inbox, then General and pending when that call is 2xx. A 4xx or 429 does not make
     * those two calls and does not fetch each known thread. All of this stays inside the poll gate.
     */
    private suspend fun pollOnce(): InstagramPoll.Outcome? {
        val fetched = InstagramPoll.pollOnce(api, pollGate, failureStreak, Math.random()) ?: return null
        val primaryThreads = fetched.primary.json?.optJSONObject("inbox")?.optJSONArray("threads")
        if (fetched.primary.httpStatus in 200..299 && fetched.outcome.terminalAuthReason == null) {
            syncListedThreads(primaryThreads, fetched.outcome.threadIds, InboxCategory.PRIMARY)
            val general = fetched.general
            if (general != null && general.httpStatus in 200..299) {
                val generalThreads = general.json?.optJSONObject("inbox")?.optJSONArray("threads")
                syncListedThreads(
                    generalThreads,
                    InstagramPoll.threadIdsForCycle(general.httpStatus, threadIds(generalThreads)),
                    InboxCategory.PRIMARY,
                )
            }
            val pendingThreads = fetched.pending?.optJSONObject("inbox")?.optJSONArray("threads")
            syncListedThreads(
                pendingThreads,
                InstagramPoll.threadIdsForCycle(200, threadIds(pendingThreads)),
                InboxCategory.SECONDARY,
            )
        }
        return fetched.outcome
    }

    private fun threadIds(threads: org.json.JSONArray?): List<String> {
        if (threads == null) return emptyList()
        return (0 until threads.length()).mapNotNull {
            threads.optJSONObject(it)?.optString("thread_id")?.takeIf { id -> id.isNotBlank() }
        }
    }

    /** Apply each listed thread once. Does not call [InstagramApi.fetchThread]. */
    private suspend fun syncListedThreads(
        threads: org.json.JSONArray?,
        ids: List<String>,
        category: InboxCategory,
    ) {
        if (threads == null) return
        val wanted = ids.toSet()
        val seen = HashSet<String>()
        for (i in 0 until threads.length()) {
            val thread = threads.optJSONObject(i) ?: continue
            val id = thread.optString("thread_id")
            if (id.isBlank() || id !in wanted || !seen.add(id)) continue
            syncThread(thread, category)
        }
    }

    private suspend fun syncThreads(inbox: JSONObject?, category: InboxCategory, label: String = "") {
        val threads = inbox?.optJSONArray("threads") ?: return
        if (label.isNotEmpty()) Log.i(TAG, "inbox[$label]: ${threads.length()} threads")
        for (i in 0 until threads.length()) {
            syncThread(threads.getJSONObject(i), category)
        }
    }

    private suspend fun syncThread(thread: JSONObject, category: InboxCategory) {
        val me = account.userId
        run {
            val threadId = thread.optString("thread_id")
            if (threadId.isBlank()) return
            // Instagram uses the same thread-id shape for 1:1 and group DMs, so participant count
            // (rather than the id) is the authoritative group signal.
            val users = thread.optJSONArray("users")
            val others = (0 until (users?.length() ?: 0)).mapNotNull { users?.optJSONObject(it) }
                .filter { it.opt("pk")?.toString() != me }
            val other = others.firstOrNull()
            val isGroup = thread.optBoolean("is_group", false) || others.size > 1
            for (user in others) cacheParticipant(user)
            val memberNames = others.mapNotNull { displayName(it) }
            val title = thread.optString("thread_title").ifBlank {
                if (isGroup) memberNames.joinToString(", ").ifBlank { "Instagram group" }
                else memberNames.firstOrNull() ?: "Instagram"
            }
            // A semicolon-delimited address is the existing persisted group marker used by the UI.
            val address = if (isGroup) {
                others.mapNotNull { it.optString("username").orEmptyIf() ?: it.opt("pk")?.toString() }
                    .joinToString(";")
            } else other?.optString("username").orEmptyIf() ?: threadId

            var convo = repo.upsertConversation(
                transportId = ID, externalId = threadId, address = address,
                title = title, category = category,
            )
            if (address.isNotBlank() && address != convo.address) {
                repo.setConversationAddress(convo.id, address)
                convo = convo.copy(address = address)
            }
            // upsert only titles on creation, so a renamed group or a contact who changed their
            // display name would keep the old title forever.
            if (title.isNotBlank() && title != convo.title) {
                repo.setConversationTitle(convo.id, title)
                convo = convo.copy(title = title)
            }
            // A 1:1 uses the other person's photo. A group must never inherit one member's face;
            // use Instagram's thread image when present, otherwise show the generic group glyph.
            if (isGroup && reconciledGroupAvatars.add(threadId)) {
                avatarStore.remove(threadId)
                groupImageOf(thread)?.let { url ->
                    api.download(url)?.let { avatarStore.save(threadId, it) }
                }
            } else if (!isGroup && other != null && !avatarStore.has(threadId)) {
                other.optString("profile_pic_url").ifBlank { null }
                    ?.let { url -> api.download(url)?.let { avatarStore.save(threadId, it) } }
            }

            val items = thread.optJSONArray("items") ?: return
            // Items come newest-first; insert oldest-first so ordering is chronological.
            for (k in items.length() - 1 downTo 0) {
                convo = recordItem(convo, items.getJSONObject(k), me, isGroup)
            }
            // The newest INCOMING item actually in this thread. The read-sync below has to be
            // judged against this, not against last_permanent_item: an ephemeral or visual
            // message leaves last_permanent_item pointing at something older, and an earlier
            // last_seen_at then reads as "already seen" — marking the thread read and cancelling
            // the notification for a message that just arrived.
            var newestIncoming = 0L
            for (k in 0 until items.length()) {
                val it = items.optJSONObject(k) ?: continue
                if (it.opt("user_id")?.toString() == me) continue
                newestIncoming = maxOf(newestIncoming, it.optLong("timestamp", 0L))
            }

            // Read-sync across devices: if THIS account has already seen the newest item (e.g. we
            // opened the DM on our phone), clear the local unread dot + notification here too.
            val lastSeenAt = thread.optJSONObject("last_seen_at")
            val lastItemTs = maxOf(
                newestIncoming,
                thread.optJSONObject("last_permanent_item")?.optLong("timestamp") ?: 0L,
            )
            val mySeenTs = me?.let {
                lastSeenAt?.optJSONObject(it)?.optString("timestamp")?.toLongOrNull()
            } ?: 0L
            if (lastItemTs > 0 && mySeenTs >= lastItemTs) {
                if (convo.unreadCount > 0) repo.markRead(convo.id)
                com.sidephone.aviary.data.Notifier.cancel(context, convo.id)
            }
            // Seen receipts: the OTHER participant's last_seen_at marks our outgoing messages
            // (timestamps ≤ it) as Seen, so the thread shows "Sent" → "Seen" like Instagram.
            val otherPk = other?.get("pk")?.toString()
            val otherSeenMicros = otherPk?.let {
                lastSeenAt?.optJSONObject(it)?.optString("timestamp")?.toLongOrNull()
            } ?: 0L
            if (otherSeenMicros > 0) {
                repo.markOutgoingReadUpTo(convo.id, otherSeenMicros / 1000)
            }
        }
    }

    private suspend fun recordItem(
        convo: ConversationEntity, item: JSONObject, me: String?, isGroup: Boolean,
    ): ConversationEntity {
        val itemId = item.optString("item_id").ifBlank { return convo }
        val senderId = item.opt("user_id")?.toString().orEmpty()
        val fromMe = senderId == me
        val sender = if (fromMe) "me" else if (isGroup) senderId.ifBlank { convo.address } else convo.address
        // Cache the item's client_context so a later reply to it can thread server-side.
        item.optString("client_context").ifBlank { null }?.let { replyContexts[itemId] = it }
        // Reactions live on the item and can change on already-stored messages, so reconcile them
        // every poll (before the dedup return below).
        reconcileReactions(itemId, item, me)
        // Also repairs recent group messages saved by older builds as if every member were the
        // first participant. Do this before the dedup return.
        if (repo.messageByExternal(ID, itemId) != null) {
            if (isGroup) repo.setSenderByExternal(ID, itemId, sender)
            return convo
        }
        val r = render(item) ?: return convo
        val tsMicros = item.optLong("timestamp", 0L)
        val timestamp = if (tsMicros > 0) tsMicros / 1000 else System.currentTimeMillis()

        // Instagram swipe-to-reply carries the original message inline as replied_to_message.
        val repliedTo = item.optJSONObject("replied_to_message")
        val replyToExternalId = repliedTo?.optString("item_id")?.ifBlank { null }
        val replyToPreview = repliedTo?.let { rt ->
            rt.optString("text").ifBlank { null } ?: render(rt)?.let {
                it.body.ifBlank { if (it.audioUrl != null) "🎤 Voice message" else "📷 Media" }
            }
        }?.take(90)
        if (repliedTo == null) {
            val replyKeys = item.keys().asSequence().filter { it.contains("repl", true) }.toList()
            if (replyKeys.isNotEmpty()) Log.i(TAG, "reply-ish item keys=$replyKeys")
        }

        // Reels/videos stream from the CDN url (no big download); we only pull the small thumbnail
        // as a poster. Photos and voice notes download locally. mediaUrl carries streamable video.
        var mediaPath: String? = null   // local poster/still/audio
        var mediaType: String? = null
        var mediaUrl: String? = null    // remote streamable video
        var body = r.body
        r.imageUrl?.let { url -> api.download(url)?.let { mediaPath = mediaStore.save(it, "image/jpeg") } }
        if (r.videoUrl != null) {
            mediaType = "video/mp4"; mediaUrl = r.videoUrl
        } else if (r.audioUrl != null) {
            val bytes = api.download(r.audioUrl)
            if (bytes != null) {
                val mime = audioMimeFor(r.audioUrl)
                mediaPath = mediaStore.save(bytes, mime)
                mediaType = mime
            } else {
                body = "🎤 Voice message"
            }
        } else if (mediaPath != null) {
            mediaType = "image/jpeg"
        }

        val stored = repo.recordMessageWithConversation(
            MessageEntity(
                conversationId = convo.id, transportId = ID, externalId = itemId,
                sender = sender,
                body = body, timestamp = timestamp, outgoing = fromMe,
                status = if (fromMe) MessageStatus.SENT else MessageStatus.RECEIVED,
                mediaPath = mediaPath, mediaType = mediaType, mediaUrl = mediaUrl,
                replyToExternalId = replyToExternalId, replyToPreview = replyToPreview,
            ),
            expectedConversation = convo,
        )
        if (stored is com.sidephone.aviary.data.RecordMessageOutcome.Inserted && !fromMe) {
            val targetConvo = stored.conversation
            val senderName = if (isGroup) contactNames.get(sender) ?: sender else targetConvo.title
            com.sidephone.aviary.data.Notifier.post(
                context, targetConvo.id, sender = senderName,
                body = body.ifBlank { com.sidephone.aviary.data.mediaLabel(mediaType).ifBlank { "New message" } },
                avatarPath = if (isGroup) avatarStore.path(sender) ?: avatarStore.path(targetConvo.externalId)
                    else avatarStore.path(targetConvo.externalId),
                timestamp = timestamp,
                muted = targetConvo.shouldSilenceNotification(isGroup = isGroup, silenceSecondaryDirect = true),
                isGroup = isGroup,
                groupTitle = if (isGroup) targetConvo.title else null,
            )
        }
        return when (stored) {
            is com.sidephone.aviary.data.RecordMessageOutcome.Inserted -> stored.conversation
            is com.sidephone.aviary.data.RecordMessageOutcome.Skipped -> stored.conversation ?: convo
        }
    }

    /** Cache a participant under their stable user id for group sender labels and notifications. */
    private suspend fun cacheParticipant(user: JSONObject) {
        val id = user.opt("pk")?.toString()?.takeIf { it.isNotBlank() } ?: return
        displayName(user)?.let { contactNames.put(id, it) }
        if (!avatarStore.has(id)) {
            user.optString("profile_pic_url").orEmptyIf()
                ?.let { url -> api.download(url)?.let { avatarStore.save(id, it) } }
        }
    }

    private fun displayName(user: JSONObject): String? =
        user.optString("full_name").orEmptyIf() ?: user.optString("username").orEmptyIf()

    private fun groupImageOf(thread: JSONObject): String? {
        val raw = thread.optString("thread_image").orEmptyIf()
        if (raw?.startsWith("http") == true) return raw
        val image = thread.optJSONObject("thread_image") ?: return null
        return image.optString("url").orEmptyIf() ?: imageOf(image)
    }

    /**
     * Mirror the reactions Instagram reports on [item] onto our stored message. Handles emoji
     * reactions and the classic ❤️ "like"; our own reactions map to "me" so they don't duplicate
     * the optimistic one. Replacing the whole map also picks up removals.
     */
    private suspend fun reconcileReactions(itemId: String, item: JSONObject, me: String?) {
        val notice = reconcileInstagramReactions(repo, itemId, item, me) ?: return
        val targetConvo = notice.conversation
        val group = targetConvo.isGroup
        com.sidephone.aviary.data.Notifier.postReaction(
            context, targetConvo.id,
            reactor = if (group) contactNames.get(notice.reactorId) ?: notice.reactorId else targetConvo.title,
            emoji = notice.emoji,
            targetPreview = notice.targetPreview,
            avatarPath = if (group) avatarStore.path(notice.reactorId) ?: avatarStore.path(targetConvo.externalId)
                else avatarStore.path(targetConvo.externalId),
            muted = targetConvo.shouldSilenceNotification(isGroup = group, silenceSecondaryDirect = true),
            isGroup = group,
            groupTitle = if (group) targetConvo.title else null,
        )
    }

    private data class Rendered(
        val body: String,
        val imageUrl: String? = null,
        val videoUrl: String? = null,
        val audioUrl: String? = null,
    )

    /** Map an inbox item to text + optional media URLs, or null to skip thread/system events. */
    private fun render(item: JSONObject): Rendered? = when (val type = item.optString("item_type")) {
        "text" -> Rendered(item.optString("text"))
        "link" -> Rendered(item.optJSONObject("link")?.optString("text").orEmptyIf() ?: "🔗 Link")
        "like" -> Rendered("❤️")
        "media" -> item.optJSONObject("media").let { Rendered("", imageOf(it), videoOf(it)) }
        "animated_media" -> Rendered(
            "GIF",
            item.optJSONObject("animated_media")?.optJSONObject("images")
                ?.optJSONObject("fixed_height")?.optString("url").orEmptyIf(),
        )
        "voice_media" -> {
            val vm = item.optJSONObject("voice_media")
            val audioUrl = vm?.optJSONObject("media")?.optJSONObject("audio")?.optString("audio_src").orEmptyIf()
                ?: vm?.optJSONObject("audio")?.optString("audio_src").orEmptyIf()
            Rendered(if (audioUrl != null) "" else "🎤 Voice message", audioUrl = audioUrl)
        }
        "media_share" -> shared(item.optJSONObject("media_share"), "📷 Shared a post")
        "clip" -> shared(item.optJSONObject("clip")?.optJSONObject("clip"), "🎬 Reel")
        "story_share" -> shared(item.optJSONObject("story_share")?.optJSONObject("media"), "📖 Shared a story")
        "reel_share" -> {
            val rs = item.optJSONObject("reel_share")
            val note = rs?.optString("text").orEmptyIf() ?: "Replied to a story"
            Rendered("↩️ $note", imageOf(rs?.optJSONObject("media")), videoOf(rs?.optJSONObject("media")))
        }
        "xma_media_share", "xma_reel_share", "xma_story_share", "clip_share" -> xma(item)
        else -> if (isSkippedItemType(type)) null else Rendered("Unsupported message")
    }

    private fun isSkippedItemType(type: String): Boolean =
        type in SKIPPED_ITEM_TYPES || type.endsWith("_action_log")

    private fun audioMimeFor(url: String): String {
        val path = url.substringBefore('?').lowercase()
        return when {
            path.endsWith(".ogg") || path.endsWith(".oga") || path.endsWith(".opus") -> "audio/ogg"
            path.endsWith(".mp3") -> "audio/mpeg"
            path.endsWith(".wav") -> "audio/wav"
            path.endsWith(".aac") -> "audio/aac"
            else -> "audio/mp4"
        }
    }

    /** Best thumbnail URL from a media node (photo, reel, shared post, carousel). */
    private fun imageOf(node: JSONObject?): String? {
        node ?: return null
        node.optJSONObject("image_versions2")?.optJSONArray("candidates")?.let {
            if (it.length() > 0) return it.getJSONObject(0).optString("url").orEmptyIf()
        }
        node.optJSONArray("carousel_media")?.let { if (it.length() > 0) return imageOf(it.getJSONObject(0)) }
        return null
    }

    /** Playable video URL from a media node (reels/videos carry video_versions), if any. */
    private fun videoOf(node: JSONObject?): String? {
        node ?: return null
        node.optJSONArray("video_versions")?.let {
            if (it.length() > 0) return it.getJSONObject(0).optString("url").orEmptyIf()
        }
        node.optJSONArray("carousel_media")?.let { if (it.length() > 0) return videoOf(it.getJSONObject(0)) }
        return null
    }

    private fun shared(media: JSONObject?, label: String): Rendered {
        val caption = media?.optJSONObject("caption")?.optString("text").orEmptyIf()
        val owner = media?.optJSONObject("user")?.optString("username").orEmptyIf()
        val body = buildString {
            append(label)
            if (owner != null) append(" · @$owner")
            if (caption != null) append("\n“").append(caption.take(140)).append("”")
        }
        return Rendered(body, imageOf(media), videoOf(media))
    }

    /** Newer "xma_*" shares wrap the preview differently. */
    private fun xma(item: JSONObject): Rendered {
        val arr = item.optJSONArray(item.optString("item_type")) ?: item.optJSONArray("xma_media_share")
        val x = if (arr != null && arr.length() > 0) arr.getJSONObject(0) else null
        val url = x?.optJSONObject("preview_url_info")?.optString("url").orEmptyIf() ?: imageOf(x)
        val title = x?.optString("header_title_text").orEmptyIf()
            ?: x?.optString("title_text").orEmptyIf() ?: "Shared a reel"
        return Rendered("🎬 $title", url)
    }

    // ---- sending -----------------------------------------------------------

    override suspend fun sendText(
        conversation: ConversationEntity, body: String, replyTo: MessageEntity?,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val rowId = repo.recordMessage(
            MessageEntity(
                conversationId = conversation.id, transportId = ID, externalId = null,
                sender = "me", body = body, timestamp = System.currentTimeMillis(),
                outgoing = true, status = MessageStatus.PENDING,
                replyToExternalId = replyTo?.externalId,
                replyToPreview = replyTo?.body?.ifBlank { null }?.take(90),
            ),
            expectedConversation = conversation,
        )
        // A brand-new conversation (started from the compose screen) has no thread yet — its
        // externalId is a "user:<pk>" marker. The first send creates the thread via recipient_users;
        // afterwards we swap in the real thread_id so later sends/polling use it.
        if (conversation.externalId.startsWith("user:")) {
            val userId = conversation.externalId.removePrefix("user:")
            val res = api.sendTextToUser(userId, body)
            // Broadcast usually returns the new thread_id; if it didn't, resolve it so later
            // sends + inbox polling attach to the real thread instead of the "user:" placeholder.
            val threadId = res.threadId ?: (if (res.itemId != null) api.threadIdForUser(userId) else null)
            threadId?.let { repo.setConversationExternalId(conversation.id, it) }
            repo.setSentResult(rowId, res.itemId, if (res.itemId != null) MessageStatus.SENT else MessageStatus.FAILED)
            return@withContext if (res.itemId != null) Result.success(Unit)
            else Result.failure(IllegalStateException("Instagram send failed"))
        }
        // For a reply, Instagram needs the quoted message's client_context too; use the cached
        // one (from polling) or look it up live so the reply threads on the other person's app.
        val replyItemId = replyTo?.externalId
        val replyContext = replyItemId?.let { replyContexts[it] ?: api.clientContextFor(it) }
        // Stamp the server item_id onto our row so the inbox poll recognizes this as the
        // same message (getByExternal) instead of inserting a second copy.
        val itemId = api.sendText(conversation.externalId, body, replyItemId, replyContext)
        repo.setSentResult(rowId, itemId, if (itemId != null) MessageStatus.SENT else MessageStatus.FAILED)
        if (itemId != null) Result.success(Unit)
        else Result.failure(IllegalStateException("Instagram send failed"))
    }

    override val canStartConversations: Boolean get() = account.isLoggedIn

    suspend fun searchUsers(query: String): List<InstagramApi.IgUser> = withContext(Dispatchers.IO) {
        if (!account.isLoggedIn) emptyList()
        else runCatching { api.searchUsers(query) }.getOrDefault(emptyList())
    }

    /** Start a chat with a user picked from search (we already have their id — no re-resolve). */
    suspend fun startConversationWithUser(userId: String, username: String): Result<Long> = withContext(Dispatchers.IO) {
        val externalId = api.threadIdForUser(userId) ?: "user:$userId"
        val convo = repo.upsertConversation(
            transportId = ID, externalId = externalId,
            address = username, title = username, category = InboxCategory.PRIMARY,
        )
        Result.success(convo.id)
    }

    /** Start a new Instagram DM group with [users] (2+ users) and optional [groupName]. */
    suspend fun startGroup(users: List<InstagramApi.IgUser>, groupName: String? = null): Result<Long> =
        withContext(Dispatchers.IO) {
            if (!account.isLoggedIn) {
                return@withContext Result.failure(IllegalStateException("Log in to Instagram first"))
            }
            val members = users.distinctBy { it.pk }
            if (members.size < 2) {
                return@withContext Result.failure(IllegalArgumentException("A group needs at least two people"))
            }
            val cleanName = groupName?.trim()?.takeIf { it.isNotEmpty() }
            val threadId = api.createGroupThread(members.map { it.pk }, cleanName)
                ?: return@withContext Result.failure(IllegalStateException("Couldn't create Instagram group"))
            val memberNames = members.map { it.fullName.ifBlank { it.username } }
            val title = cleanName ?: memberNames.joinToString(", ")
            val address = members.joinToString(";") { it.username.ifBlank { it.pk } }
            val convo = repo.upsertConversation(
                transportId = ID,
                externalId = threadId,
                address = address,
                title = title,
                category = InboxCategory.PRIMARY,
            )
            if (cleanName != null) repo.setGroupName(convo.id, cleanName)
            Result.success(convo.id)
        }

    override suspend fun startConversation(address: String): Result<Long> = withContext(Dispatchers.IO) {
        val userId = api.resolveUserId(address)
            ?: return@withContext Result.failure(IllegalStateException("No Instagram user “$address”"))
        // Prefer an existing thread id; otherwise mark it pending so the first send creates it.
        val externalId = api.threadIdForUser(userId) ?: "user:$userId"
        val convo = repo.upsertConversation(
            transportId = ID, externalId = externalId,
            address = address.trim().removePrefix("@"),
            title = address.trim().removePrefix("@"),
            category = InboxCategory.PRIMARY,
        )
        Result.success(convo.id)
    }

    override suspend fun sendMedia(
        conversation: ConversationEntity,
        media: ByteArray,
        contentType: String?,
        fileName: String?,
        caption: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val file = mediaStore.importStream(media.inputStream(), contentType)
            sendMediaFile(conversation, file, contentType, fileName, caption)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
    }

    override suspend fun sendMediaFile(
        conversation: ConversationEntity,
        file: java.io.File,
        contentType: String?,
        fileName: String?,
        caption: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (!account.isLoggedIn) {
            return@withContext Result.failure(IllegalStateException("Log in to Instagram first"))
        }
        val kind = classifyInstagramMedia(contentType, fileName ?: file.name, file.length())
        if (kind is InstagramMediaKind.Unsupported) {
            return@withContext Result.failure(UnsupportedOperationException(kind.reason))
        }
        val storedMime = when (kind) {
            is InstagramMediaKind.Photo -> contentType ?: "image/jpeg"
            is InstagramMediaKind.Video -> kind.entityType
            is InstagramMediaKind.Voice -> "audio/mp4"
            is InstagramMediaKind.Unsupported -> return@withContext Result.failure(UnsupportedOperationException(kind.reason))
        }
        val localFile = try {
            mediaStore.importFile(file, storedMime)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { return@withContext Result.failure(e) }
        val target = directTarget(conversation)
        sendInstagramMediaWithCaption(
            repo = repo,
            conversation = conversation,
            localPath = localFile.absolutePath,
            storedMime = storedMime,
            caption = caption,
            failMessage = mediaFailMessage(kind),
            sendMedia = { dispatchMedia(target, localFile, kind) },
            resolveThreadId = { userId -> api.threadIdForUser(userId) },
            sendCaption = { threadId, text -> api.sendText(threadId, text) },
        )
    }

    override val supportsUnsend: Boolean get() = true

    override suspend fun unsendMessage(
        conversation: ConversationEntity,
        message: MessageEntity,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (!account.isLoggedIn) {
            return@withContext Result.failure(IllegalStateException("Log in to Instagram first"))
        }
        if (!message.outgoing) {
            return@withContext Result.failure(IllegalStateException("Can only unsend your own messages"))
        }
        val itemId = message.externalId
            ?: return@withContext Result.failure(IllegalStateException("Message not sent yet"))
        if (conversation.externalId.startsWith("user:")) {
            return@withContext Result.failure(IllegalStateException("Thread not created yet"))
        }
        val ok = api.unsendMessage(conversation.externalId, itemId)
        if (ok) {
            repo.deleteMessageByExternal(ID, itemId)
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("Instagram unsend failed"))
        }
    }

    override suspend fun sendReaction(
        conversation: ConversationEntity, message: MessageEntity, emoji: String, add: Boolean,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val itemId = message.externalId
            ?: return@withContext Result.failure(IllegalStateException("message not sent yet"))
        val ok = api.reactToMessage(conversation.externalId, itemId, emoji, add)
        if (ok) {
            repo.applyReaction(ID, itemId, "me", if (add) emoji else null, remove = !add)
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("Instagram reaction failed"))
        }
    }

    override suspend fun resend(
        conversation: ConversationEntity, message: MessageEntity,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        repo.setMessageStatus(message.id, MessageStatus.PENDING)
        val itemId = if (message.mediaPath != null) {
            val file = java.io.File(message.mediaPath)
            if (!file.isFile) {
                repo.setMessageStatus(message.id, MessageStatus.FAILED)
                return@withContext Result.failure(IllegalStateException("Attachment file missing"))
            }
            val kind = classifyInstagramMedia(message.mediaType, file.name, file.length())
            if (kind is InstagramMediaKind.Unsupported) {
                repo.setMessageStatus(message.id, MessageStatus.FAILED)
                return@withContext Result.failure(UnsupportedOperationException(kind.reason))
            }
            dispatchMedia(directTarget(conversation), file, kind).itemId
        } else {
            val replyItemId = message.replyToExternalId
            val replyContext = replyItemId?.let { replyContexts[it] ?: api.clientContextFor(it) }
            api.sendText(conversation.externalId, message.body, replyItemId, replyContext)
        }
        repo.setSentResult(message.id, itemId, if (itemId != null) MessageStatus.SENT else MessageStatus.FAILED)
        if (itemId != null) Result.success(Unit)
        else Result.failure(IllegalStateException("Instagram send failed"))
    }

    private fun directTarget(conversation: ConversationEntity): InstagramApi.DirectTarget =
        if (conversation.externalId.startsWith("user:")) {
            InstagramApi.DirectTarget.User(conversation.externalId.removePrefix("user:"))
        } else {
            InstagramApi.DirectTarget.Thread(conversation.externalId)
        }

    private fun dispatchMedia(
        target: InstagramApi.DirectTarget,
        file: java.io.File,
        kind: InstagramMediaKind,
    ): InstagramApi.NewThreadSend = when (kind) {
        is InstagramMediaKind.Photo -> api.sendPhoto(target, toJpeg(file.readBytes()))
        is InstagramMediaKind.Video -> {
            val meta = probeVideoMeta(file)
            api.sendVideo(target, file, kind.entityType, meta.width, meta.height, meta.durationMs)
        }
        is InstagramMediaKind.Voice -> {
            val meta = probeVideoMeta(file)
            api.sendVoice(target, file, meta.durationMs)
        }
        is InstagramMediaKind.Unsupported -> InstagramApi.NewThreadSend(null, null)
    }

    private data class MediaMeta(val width: Int, val height: Int, val durationMs: Long)

    private fun probeVideoMeta(file: java.io.File): MediaMeta {
        val mmr = android.media.MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val w = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val dur = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (rot == 90 || rot == 270) MediaMeta(h, w, dur) else MediaMeta(w, h, dur)
        } catch (_: Throwable) {
            MediaMeta(0, 0, 0L)
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun mediaFailMessage(kind: InstagramMediaKind): String = when (kind) {
        is InstagramMediaKind.Photo -> "Instagram photo send failed"
        is InstagramMediaKind.Video -> "Instagram video send failed"
        is InstagramMediaKind.Voice -> "Instagram voice send failed"
        is InstagramMediaKind.Unsupported -> kind.reason
    }

    /** Re-encode arbitrary image bytes to JPEG (Instagram's photo upload expects JPEG). */
    private fun toJpeg(bytes: ByteArray): ByteArray {
        val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return bytes
        val out = java.io.ByteArrayOutputStream()
        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, out)
        return out.toByteArray()
    }

    private fun String?.orEmptyIf(): String? = this?.takeIf { it.isNotBlank() }

    companion object {
        const val ID = "instagram"
        private const val TAG = "InstagramTransport"
        internal const val MSG_RELOGIN = "Log in to Instagram again"
        val TwoFactorNeeded = IllegalStateException("two_factor_required")
        /** Thread/system events that are not user messages and should remain skipped. */
        private val SKIPPED_ITEM_TYPES = setOf(
            "",
            "action_log",
            "thread_activity",
            "thread_context",
            "change_thread_name",
            "change_thread_theme",
            "add_users",
            "remove_users",
            "leave_thread",
            "shh_mode",
            "vanish_mode",
        )
    }
}

internal data class InstagramReactionNotice(
    val conversation: ConversationEntity,
    val reactorId: String,
    val emoji: String,
    val targetPreview: String,
)

/**
 * Apply Instagram's reaction snapshot for [itemId] and return notification details when someone
 * else added a new reaction to an outgoing message, using the post-transaction [ConversationEntity]
 * the reacted message is actually stored in.
 */
internal suspend fun reconcileInstagramReactions(
    repo: UnifiedRepository,
    itemId: String,
    item: JSONObject,
    me: String?,
): InstagramReactionNotice? {
    if (!item.has("reactions")) return null
    val reactions = item.optJSONObject("reactions")
    val map = JSONObject()
    reactions?.optJSONArray("emojis")?.let { arr ->
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i) ?: continue
            val emoji = r.optString("emoji")
            if (emoji.isBlank()) continue
            val sid = r.opt("sender_id")?.toString() ?: continue
            map.put(if (sid == me) "me" else sid, emoji)
        }
    }
    reactions?.optJSONArray("likes")?.let { arr ->
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i) ?: continue
            val sid = r.opt("sender_id")?.toString() ?: continue
            val key = if (sid == me) "me" else sid
            if (!map.has(key)) map.put(key, "❤️")
        }
    }
    val updated = repo.setReactionsByExternal(
        InstagramTransport.ID,
        itemId,
        if (map.length() == 0) null else map.toString(),
    ) ?: return null
    val existing = updated.previous
    val targetConvo = updated.conversation ?: return null
    if (!existing.outgoing) return null
    val before = JSONObject(existing.reactions ?: "{}")
    val added = map.keys().asSequence()
        .filter { it != "me" && map.optString(it) != before.optString(it) }
        .firstOrNull() ?: return null
    return InstagramReactionNotice(
        conversation = targetConvo,
        reactorId = added,
        emoji = map.optString(added),
        targetPreview = existing.body.ifBlank {
            com.sidephone.aviary.data.mediaLabel(existing.mediaType)
        },
    )
}

/**
 * Send Instagram media (which has no native caption field) and, when [caption] is non-blank, send
 * the caption as its own text row so a caption failure does not look sent and reports failure.
 */
internal suspend fun sendInstagramMediaWithCaption(
    repo: UnifiedRepository,
    conversation: ConversationEntity,
    localPath: String,
    storedMime: String,
    caption: String,
    failMessage: String,
    sendMedia: () -> InstagramApi.NewThreadSend,
    resolveThreadId: (String) -> String?,
    sendCaption: (threadId: String, text: String) -> String?,
): Result<Unit> {
    val mediaTs = System.currentTimeMillis()
    val mediaRowId = repo.recordMessage(
        MessageEntity(
            conversationId = conversation.id,
            transportId = InstagramTransport.ID,
            externalId = null,
            sender = "me",
            body = "",
            timestamp = mediaTs,
            outgoing = true,
            status = MessageStatus.PENDING,
            mediaPath = localPath,
            mediaType = storedMime,
        ),
        expectedConversation = conversation,
    )
    val res = sendMedia()
    val threadId = res.threadId ?: if (conversation.externalId.startsWith("user:") && res.itemId != null) {
        resolveThreadId(conversation.externalId.removePrefix("user:"))
    } else null
    val currentConversation = if (conversation.externalId.startsWith("user:") && threadId != null) {
        repo.setConversationExternalId(conversation.id, threadId)
        conversation.copy(externalId = threadId)
    } else {
        conversation
    }
    repo.setSentResult(mediaRowId, res.itemId, if (res.itemId != null) MessageStatus.SENT else MessageStatus.FAILED)
    if (res.itemId == null) {
        return Result.failure(IllegalStateException(failMessage))
    }
    if (caption.isBlank()) {
        return Result.success(Unit)
    }
    val captionRowId = repo.recordMessage(
        MessageEntity(
            conversationId = currentConversation.id,
            transportId = InstagramTransport.ID,
            externalId = null,
            sender = "me",
            body = caption,
            timestamp = maxOf(System.currentTimeMillis(), mediaTs + 1),
            outgoing = true,
            status = MessageStatus.PENDING,
        ),
        expectedConversation = currentConversation,
    )
    val resolvedThreadId = threadId ?: currentConversation.externalId.takeUnless { it.startsWith("user:") }
    val captionItemId = resolvedThreadId?.let { sendCaption(it, caption) }
    repo.setSentResult(
        captionRowId,
        captionItemId,
        if (captionItemId != null) MessageStatus.SENT else MessageStatus.FAILED,
    )
    return if (captionItemId != null) Result.success(Unit)
    else Result.failure(IllegalStateException("Instagram caption send failed"))
}
