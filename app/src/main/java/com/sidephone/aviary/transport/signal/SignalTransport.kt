package com.sidephone.aviary.transport.signal

import android.content.Context
import android.util.Base64
import android.util.Log
import com.sidephone.aviary.data.ConversationEntity
import com.sidephone.aviary.data.InboxCategory
import com.sidephone.aviary.data.MessageEntity
import com.sidephone.aviary.data.MessageStatus
import com.sidephone.aviary.data.Protocol
import com.sidephone.aviary.data.UnifiedRepository
import com.sidephone.aviary.transport.MessageTransport
import com.sidephone.aviary.transport.TransportStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.sync.withLock
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicLong

/**
 * Signal as a linked device (like Signal Desktop). Flow:
 *   1. Provisioning handshake over the provisioning websocket → QR scanned by the
 *      primary phone → we receive & decrypt a ProvisionMessage (identity keys,
 *      number, provisioning code).  [DONE]
 *   2. Generate key material with libsignal and register via PUT /v1/devices/link,
 *      then upload one-time prekeys.  [DONE — needs live validation]
 *   3. Authenticated receive loop + send.  [NEXT MILESTONE]
 *
 * Credentials and keys are stored only on-device, Keystore-encrypted.
 */
class SignalTransport(
    private val context: Context,
    private val repo: UnifiedRepository,
    private val scope: CoroutineScope,
    private val contactNames: com.sidephone.aviary.data.ContactNames,
    private val avatarStore: com.sidephone.aviary.data.AvatarStore,
    private val mediaStore: com.sidephone.aviary.data.MediaStore,
) : MessageTransport {

    override val id = ID
    override val protocol = Protocol.SIGNAL

    sealed class LinkState {
        data object Idle : LinkState()
        data object Connecting : LinkState()
        /** Show this URI as a QR code; the primary phone scans it. */
        data class AwaitingScan(val uri: String) : LinkState()
        /** ProvisionMessage received; registering with the server. */
        data object Registering : LinkState()
        data class Linked(val number: String, val deviceId: Int) : LinkState()
        data class Failed(val message: String) : LinkState()
    }

    private val account = SignalAccount(context)

    private val _status = MutableStateFlow<TransportStatus>(
        TransportStatus.NeedsSetup("Link to your Signal account")
    )
    override val status: StateFlow<TransportStatus> = _status

    private val qrServer = SignalQrServerHolder(scope)
    val qrShareUrl: StateFlow<String?> = qrServer.shareUrl

    private val linkStateQr = LinkStateQrCoordinator(
        qrOnState = qrServer::onLinkState,
        qrStop = qrServer::stop,
    )
    val linkState: StateFlow<LinkState> = linkStateQr.linkState

    init {
        scope.launch(Dispatchers.IO) {
            linkState.collect { linkStateQr.syncQrToCurrentState() }
        }
    }

    private var receiver: SignalReceiver? = null
    @Volatile private var authRejected = false

    private val provisioning = ProvisioningSessionManager(
        scope = scope,
        openWebSocket = { listener ->
            val request = Request.Builder()
                .url("$PROVISIONING_WS/v1/websocket/provisioning/")
                .header("User-Agent", USER_AGENT)
                .build()
            SignalTrust.okHttpClient(context).newWebSocket(request, listener)
        },
        onState = ::onLinkStateChanged,
        onProvisionMessage = ::onProvisionMessage,
    )

    /** libsignal state, shared by the receive and send paths. Built once linked, reset on restore. */
    @Volatile private var aciStoreCache: AviaryProtocolStore? = null

    private fun aciStore(): AviaryProtocolStore {
        aciStoreCache?.let { return it }
        return synchronized(this) {
            aciStoreCache ?: AviaryProtocolStore(
                context, account.identity(SignalAccount.KIND_ACI)!!, account.aciRegistrationId,
            ).also { aciStoreCache = it }
        }
    }

    /** Phone-number identity sessions. Separate prekey namespace from [aciStore]. */
    @Volatile private var pniStoreCache: AviaryProtocolStore? = null

    private fun pniStore(): AviaryProtocolStore? {
        pniStoreCache?.let { return it }
        val identity = account.identity(SignalAccount.KIND_PNI) ?: return null
        val registrationId = account.pniRegistrationId
        if (registrationId < 0) return null
        return AviaryProtocolStore(context, identity, registrationId, keyPrefix = "pni.")
            .also { pniStoreCache = it }
    }

    fun resetStoresForRestore() {
        provisioning.cancel()
        synchronized(this) {
            stopReceiving()
            authRejected = false
            linkStateQr.resetAndStopQr()
            aciStoreCache = null
            pniStoreCache = null
        }
    }

    private val noChallenge = MutableStateFlow<String?>(null)
    internal val verificationChallenge: StateFlow<String?>
        get() = if (account.isRegistered) aciStore().challenge.state else noChallenge
    override val sendingPaused: Boolean get() = verificationChallenge.value != null
    private val verificationLock = kotlinx.coroutines.sync.Mutex()

    internal suspend fun verifyCaptcha(callback: String): Result<Unit> = withContext(Dispatchers.IO) {
        verificationLock.withLock {
            try {
                val challenge = verificationChallenge.value ?: error("No Signal verification is pending")
                check(challenge.isNotBlank()) { "Signal returned an unsupported verification challenge" }
                val captcha = SignalChallenge.captchaToken(callback) ?: error("Invalid CAPTCHA response")
                val body = org.json.JSONObject().put("type", "captcha").put("token", challenge)
                    .put("captcha", captcha).toString()
                val request = Request.Builder().url("https://chat.signal.org/v1/challenge")
                    .header("Authorization", "Basic ${account.authToken()}")
                    .put(body.toRequestBody("application/json".toMediaType())).build()
                SignalTrust.okHttpClient(context).newCall(request).execute().use { response ->
                    check(response.isSuccessful) {
                        when (response.code) {
                            429 -> "Signal asks you to wait before verifying again. Sending remains paused."
                            428 -> "Signal rejected this verification. Please try a new CAPTCHA."
                            else -> "Verification failed (HTTP ${response.code}). Sending remains paused."
                        }
                    }
                }
                aciStore().challenge.accepted(challenge)
                Log.i("SignalDelivery", "stage=verification-accepted")
                Result.success(Unit)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { Result.failure(e) }
        }
    }

    override suspend fun start() {
        if (account.isRegistered) {
            startReceiving()
        } else {
            _status.value = TransportStatus.NeedsSetup("Link to your Signal account")
        }
    }

    /** Opens the authenticated receive websocket. Idempotent and thread-safe. */
    @Synchronized
    fun startReceiving() {
        if (!account.isRegistered || receiver != null || authRejected || isLinkingInProgress(linkState.value)) return
        lateinit var created: SignalReceiver
        created = SignalReceiver(
            context, account, repo, scope, contactNames, avatarStore, mediaStore, aciStore(), pniStore(),
            onConnected = { connected ->
                synchronized(this) {
                    if (receiver !== created) return@synchronized
                    _status.value = if (connected) {
                        TransportStatus.Ready
                    } else {
                        TransportStatus.Linking(
                            "Linked as device ${account.deviceId} for ${account.number} — reconnecting…"
                        )
                    }
                }
            },
            onAuthRejected = {
                synchronized(this) {
                    if (receiver !== created) return@synchronized
                    receiver = null
                    authRejected = true
                    _status.value = TransportStatus.NeedsSetup(UNLINKED_STATUS_MESSAGE)
                    linkStateQr.clearLinkedToIdle()
                }
            },
        )
        receiver = created
        created.start()
    }

    @Synchronized
    fun stopReceiving() {
        receiver?.stop(); receiver = null
    }

    fun isRegistered(): Boolean = account.isRegistered

    /** Banner copy for a thread whose safety number changed. Null when this thread is unaffected. */
    fun safetyNumberWarning(externalId: String): String? {
        if (!account.isRegistered) return null
        return if (aciStore().hasSafetyWarning(externalId)) "Safety number changed" else null
    }

    override suspend fun sendText(
        conversation: ConversationEntity, body: String, replyTo: MessageEntity?,
    ): Result<Unit> = deliver(conversation, recordBody = body, wireBody = body, replyTo = replyTo)

    /** An @-mention inserted from the group member picker: which ACI, and the exact "@Name" text. */
    data class Mention(val aci: String, val token: String)

    /**
     * Send [body] (with visible "@Name" tokens) to a group, turning each mention into Signal's wire
     * form: the "@Name" text becomes a single U+FFFC placeholder plus a bodyRange carrying the ACI.
     * The locally-recorded message keeps the readable "@Name" text.
     */
    suspend fun sendTextWithMentions(
        conversation: ConversationEntity, body: String, replyTo: MessageEntity?, mentions: List<Mention>,
    ): Result<Unit> {
        if (mentions.isEmpty()) return deliver(conversation, body, body, replyTo)
        val (wireBody, ranges) = toWire(body, mentions)
        return deliver(conversation, recordBody = body, wireBody = wireBody, replyTo = replyTo, mentions = ranges)
    }

    /** Turn "@Name" tokens in [display] into U+FFFC + (start,length,aci) ranges over the wire body. */
    private fun toWire(display: String, mentions: List<Mention>): Pair<String, List<Triple<Int, Int, String>>> {
        val sb = StringBuilder()
        val ranges = mutableListOf<Triple<Int, Int, String>>()
        val remaining = mentions.toMutableList()
        var i = 0
        while (i < display.length) {
            val hit = remaining.firstOrNull {
                it.token.isNotEmpty() && display.regionMatches(i, it.token, 0, it.token.length)
            }
            if (hit != null) {
                ranges.add(Triple(sb.length, 1, hit.aci))
                sb.append('\uFFFC')
                i += hit.token.length
                remaining.remove(hit)
            } else {
                sb.append(display[i]); i++
            }
        }
        return sb.toString() to ranges
    }

    private suspend fun deliver(
        conversation: ConversationEntity, recordBody: String, wireBody: String,
        replyTo: MessageEntity?, mentions: List<Triple<Int, Int, String>> = emptyList(),
    ): Result<Unit> {
        if (!account.isRegistered) {
            return Result.failure(IllegalStateException("Link Signal first"))
        }
        // Record the message immediately so it appears instantly, then send and
        // update the status when the network call resolves.
        val ts = System.currentTimeMillis()
        val externalId = "out:$ts"
        Log.i("SignalDelivery", "ts=$ts stage=start group=${conversation.externalId.startsWith("group:")}")
        // An inline reply carries a Quote naming the target's author + sent timestamp.
        val quote = replyTo?.let {
            val authorAci = if (it.outgoing) account.aci else it.sender
            if (authorAci == null) null
            else SignalSender.Quote(it.timestamp, authorAci, it.body)
        }
        repo.recordMessage(
            MessageEntity(
                conversationId = conversation.id,
                transportId = ID,
                externalId = externalId,
                sender = "me",
                body = recordBody,
                timestamp = ts,
                outgoing = true,
                status = MessageStatus.PENDING,
                replyToExternalId = replyTo?.externalId,
                replyToPreview = replyTo?.let { it.body.ifBlank { null } },
            ),
            expectedConversation = conversation,
        )
        return withContext(Dispatchers.IO) {
            val sender = SignalSender(aciStore(), account, SignalTrust.okHttpClient(context))
            val sent: Result<Unit> = if (conversation.externalId.startsWith("group:")) {
                val masterKey = Base64.decode(
                    conversation.externalId.removePrefix("group:"), Base64.NO_WRAP
                )
                val group = SignalGroups(SignalTrust.okHttpClient(context))
                    .fetch(account.authToken(), account.aci!!, account.pni!!, masterKey)
                if (group.memberAcis.isEmpty()) {
                    Result.failure(IllegalStateException("Couldn't load group members"))
                } else {
                    sender.sendGroup(masterKey, group, wireBody, ts, quote, mentions)
                }
            } else {
                sender.sendDirect(conversation.externalId, wireBody, ts, quote, mentions)
            }
            finishGroupSend(conversation, externalId, ts, sent) {
                val again = SignalSender(aciStore(), account, SignalTrust.okHttpClient(context))
                if (conversation.externalId.startsWith("group:")) {
                    val masterKey = Base64.decode(conversation.externalId.removePrefix("group:"), Base64.NO_WRAP)
                    val group = SignalGroups(SignalTrust.okHttpClient(context))
                        .fetch(account.authToken(), account.aci!!, account.pni!!, masterKey)
                    again.sendGroup(masterKey, group, wireBody, ts, quote, mentions)
                } else {
                    sent
                }
            }
        }
    }

    override val supportsEditing: Boolean get() = true
    override val supportsUnsend: Boolean get() = true

    /**
     * Replace the body of a message we already sent. Signal keeps the original's timestamp as the
     * thread's anchor (quotes and reactions still point at it) and the edit carries its own, so
     * the stored row keeps its externalId and only its body changes.
     */
    override suspend fun editMessage(
        conversation: ConversationEntity, message: MessageEntity, newBody: String,
    ): Result<Unit> {
        if (!account.isRegistered) return Result.failure(IllegalStateException("Link Signal first"))
        if (!message.outgoing) return Result.failure(IllegalStateException("can only edit your own messages"))
        val externalId = message.externalId
            ?: return Result.failure(IllegalStateException("message not sent yet"))
        val body = newBody.trim()
        if (body.isEmpty()) return Result.failure(IllegalStateException("an edit can't be empty"))
        val ts = System.currentTimeMillis()
        return withContext(Dispatchers.IO) {
            val sender = SignalSender(aciStore(), account, SignalTrust.okHttpClient(context))
            val r = if (conversation.externalId.startsWith("group:")) {
                val masterKey = Base64.decode(conversation.externalId.removePrefix("group:"), Base64.NO_WRAP)
                val group = SignalGroups(SignalTrust.okHttpClient(context))
                    .fetch(account.authToken(), account.aci!!, account.pni!!, masterKey)
                if (group.memberAcis.isEmpty()) Result.failure(IllegalStateException("Couldn't load group members"))
                else sender.sendEditGroup(masterKey, group, message.timestamp, body, ts)
            } else {
                sender.sendEditDirect(conversation.externalId, message.timestamp, body, ts)
            }
            if (r.isSuccess) repo.editMessageByExternal(ID, externalId, body)
            r
        }
    }

    /** Retract a previously sent Signal message for everyone (DataMessage.delete / RemoteDelete). */
    override suspend fun unsendMessage(
        conversation: ConversationEntity, message: MessageEntity,
    ): Result<Unit> {
        if (!account.isRegistered) return Result.failure(IllegalStateException("Link Signal first"))
        if (!message.outgoing) return Result.failure(IllegalStateException("Can only unsend your own messages"))
        val externalId = message.externalId
            ?: return Result.failure(IllegalStateException("Message not sent yet"))
        val ts = System.currentTimeMillis()
        return withContext(Dispatchers.IO) {
            val sender = SignalSender(aciStore(), account, SignalTrust.okHttpClient(context))
            val r = if (conversation.externalId.startsWith("group:")) {
                val masterKey = Base64.decode(conversation.externalId.removePrefix("group:"), Base64.NO_WRAP)
                val group = SignalGroups(SignalTrust.okHttpClient(context))
                    .fetch(account.authToken(), account.aci!!, account.pni!!, masterKey)
                if (group.memberAcis.isEmpty()) Result.failure(IllegalStateException("Couldn't load group members"))
                else sender.sendDeleteGroup(masterKey, group, message.timestamp, ts)
            } else {
                sender.sendDeleteDirect(conversation.externalId, message.timestamp, ts)
            }
            if (r.isSuccess) {
                repo.deleteMessageWithAttachmentsByExternal(ID, externalId)
            }
            r
        }
    }

    override suspend fun sendReaction(
        conversation: ConversationEntity, message: MessageEntity, emoji: String, add: Boolean,
    ): Result<Unit> {
        if (!account.isRegistered) return Result.failure(IllegalStateException("Link Signal first"))
        val targetExternal = message.externalId
            ?: return Result.failure(IllegalStateException("message not sent yet"))
        val targetAuthor = (if (message.outgoing) account.aci else message.sender)
            ?: return Result.failure(IllegalStateException("no target author"))
        val ts = System.currentTimeMillis()
        return withContext(Dispatchers.IO) {
            val sender = SignalSender(aciStore(), account, SignalTrust.okHttpClient(context))
            val r = if (conversation.externalId.startsWith("group:")) {
                val masterKey = Base64.decode(conversation.externalId.removePrefix("group:"), Base64.NO_WRAP)
                val group = SignalGroups(SignalTrust.okHttpClient(context))
                    .fetch(account.authToken(), account.aci!!, account.pni!!, masterKey)
                sender.sendReactionGroup(masterKey, group, targetAuthor, message.timestamp, emoji, !add, ts)
            } else {
                sender.sendReactionDirect(conversation.externalId, targetAuthor, message.timestamp, emoji, !add, ts)
            }
            if (r.isSuccess) repo.applyReaction(ID, targetExternal, "me", if (add) emoji else null, remove = !add)
            r
        }
    }

    override suspend fun sendTyping(conversation: ConversationEntity, isTyping: Boolean) {
        if (!account.isRegistered || conversation.externalId.startsWith("group:")) return
        withContext(Dispatchers.IO) {
            runCatching {
                SignalSender(aciStore(), account, SignalTrust.okHttpClient(context))
                    .sendTyping(conversation.externalId, isTyping, System.currentTimeMillis())
            }
        }
    }

    override suspend fun markConversationRead(conversation: ConversationEntity) {
        // Read receipts are 1:1 for now.
        if (!account.isRegistered || conversation.externalId.startsWith("group:")) return
        withContext(Dispatchers.IO) {
            val extId = repo.latestIncomingExternalId(conversation.id) ?: return@withContext
            val targetTs = extId.substringAfter(":").substringBefore("#").toLongOrNull() ?: return@withContext
            runCatching {
                SignalSender(aciStore(), account, SignalTrust.okHttpClient(context))
                    .sendReadReceipt(conversation.externalId, listOf(targetTs), System.currentTimeMillis())
            }
        }
    }

    override suspend fun sendMedia(
        conversation: ConversationEntity, media: ByteArray, contentType: String?,
        fileName: String?, caption: String,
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
    ): Result<Unit> {
        if (!account.isRegistered) return Result.failure(IllegalStateException("Link Signal first"))
        val ts = System.currentTimeMillis()
        val externalId = "out:$ts"
        // Optimistic: store a local copy and show the message immediately.
        val localFile = try {
            withContext(Dispatchers.IO) { mediaStore.importFile(file, contentType) }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { return Result.failure(e) }
        val localPath = localFile.absolutePath
        repo.recordMessage(
            MessageEntity(
                conversationId = conversation.id, transportId = ID, externalId = externalId,
                sender = "me", body = caption, timestamp = ts, outgoing = true,
                status = MessageStatus.PENDING, mediaPath = localPath, mediaType = contentType,
            ),
            expectedConversation = conversation,
        )
        return withContext(Dispatchers.IO) {
            val sender = SignalSender(aciStore(), account, SignalTrust.okHttpClient(context))
            val sent = if (conversation.externalId.startsWith("group:")) {
                val masterKey = Base64.decode(conversation.externalId.removePrefix("group:"), Base64.NO_WRAP)
                val group = SignalGroups(SignalTrust.okHttpClient(context))
                    .fetch(account.authToken(), account.aci!!, account.pni!!, masterKey)
                if (group.memberAcis.isEmpty()) Result.failure(IllegalStateException("Couldn't load group members"))
                else sender.sendMediaGroup(masterKey, group, localFile, contentType, fileName, caption, ts)
            } else {
                sender.sendMediaDirect(conversation.externalId, localFile, contentType, fileName, caption, ts)
            }
            finishGroupSend(conversation, externalId, ts, sent) {
                if (!conversation.externalId.startsWith("group:")) sent
                else {
                    val masterKey = Base64.decode(conversation.externalId.removePrefix("group:"), Base64.NO_WRAP)
                    val group = SignalGroups(SignalTrust.okHttpClient(context))
                        .fetch(account.authToken(), account.aci!!, account.pni!!, masterKey)
                    SignalSender(aciStore(), account, SignalTrust.okHttpClient(context))
                        .sendMediaGroup(masterKey, group, localFile, contentType, fileName, caption, ts)
                }
            }
        }
    }

    override val canStartConversations: Boolean get() = account.isRegistered

    override suspend fun startConversation(address: String): Result<Long> = withContext(Dispatchers.IO) {
        if (!account.isRegistered) return@withContext Result.failure(IllegalStateException("Link Signal first"))
        val cds = SignalContactDiscovery(account, SignalTrust.okHttpClient(context))
        // A Signal @username contains letters; otherwise treat it as a phone number (CDSI lookup).
        val isUsername = address.any { it.isLetter() }
        val (aci, addr, title) = if (isUsername) {
            val a = cds.aciForUsername(address)
                ?: return@withContext Result.failure(IllegalStateException("No Signal user “$address”"))
            Triple(a, address.trim().removePrefix("@"), address.trim().removePrefix("@"))
        } else {
            val e164 = normalizeE164(address)
                ?: return@withContext Result.failure(IllegalStateException("Enter a valid phone number"))
            val a = cds.aciFor(e164)
                ?: return@withContext Result.failure(IllegalStateException("$address isn't on Signal"))
            Triple(a, e164, contactNames.get(e164) ?: e164)
        }
        val convo = repo.upsertConversation(
            transportId = ID, externalId = aci, address = addr, title = title,
            category = InboxCategory.PRIMARY,
        )
        Result.success(convo.id)
    }

    /** Open (or create) a 1:1 with a Signal ACI we already know — e.g. a member of a group. */
    suspend fun startWithAci(aci: String, name: String?): Result<Long> = withContext(Dispatchers.IO) {
        if (!account.isRegistered) return@withContext Result.failure(IllegalStateException("Link Signal first"))
        val convo = repo.upsertConversation(
            transportId = ID, externalId = aci, address = aci,
            title = name ?: contactNames.get(aci) ?: "Signal user", category = InboxCategory.PRIMARY,
        )
        Result.success(convo.id)
    }

    /**
     * Create a new Signal GroupV2 with [memberInputs] (each an ACI UUID, phone number, or @username)
     * and optional [groupName]. Uses our account profile key (captured from ProvisionMessage field 6,
     * sync messages, or recovered on-demand from any existing group we belong to).
     */
    suspend fun startGroup(memberInputs: List<String>, groupName: String? = null): Result<Long> =
        withContext(Dispatchers.IO) {
            runCatching {
                check(account.isRegistered) { "Link Signal first" }
                val myAci = account.aci ?: error("Missing Signal account ACI")
                val myPni = account.pni ?: error("Missing Signal account PNI")
                val http = SignalTrust.okHttpClient(context)
                val groups = SignalGroups(http)

                // Recover our own profile key from an existing Signal group if this device linked
                // before ProvisionMessage field 6 was persisted.
                val selfProfileKey = ensureSelfProfileKey(groups, myAci, myPni)
                    ?: error("Signal profile key missing — send a message from your primary phone or re-link Signal")

                val cds = SignalContactDiscovery(account, http)
                val resolvedAcis = LinkedHashSet<String>()
                val displayNames = ArrayList<String>()
                for (raw in memberInputs) {
                    val trimmed = raw.trim()
                    if (trimmed.isEmpty()) continue
                    val aci = when {
                        UUID_RE.matches(trimmed) -> trimmed
                        trimmed.any { it.isLetter() } -> cds.aciForUsername(trimmed)
                            ?: error("No Signal user “$trimmed”")
                        else -> {
                            val e164 = normalizeE164(trimmed) ?: error("Invalid phone number: $trimmed")
                            cds.aciFor(e164) ?: error("$trimmed isn't on Signal")
                        }
                    }
                    if (!aci.equals(myAci, ignoreCase = true) && resolvedAcis.add(aci)) {
                        displayNames += contactNames.get(aci) ?: trimmed.removePrefix("@")
                    }
                }
                val members = validateSignalGroupMembers(myAci, resolvedAcis)

                val knownKeys = HashMap<String, ByteArray>()
                val protocolStore = aciStore()
                for (aci in members) {
                    protocolStore.profileKey(aci)?.let { knownKeys[aci] = it }
                }

                val cleanName = groupName?.trim()?.takeIf { it.isNotEmpty() }
                val title = cleanName ?: when {
                    displayNames.size <= 3 -> displayNames.joinToString(", ")
                    else -> displayNames.take(2).joinToString(", ") + " +${displayNames.size - 2}"
                }

                val created = groups.create(
                    authToken = account.authToken(),
                    aci = myAci,
                    pni = myPni,
                    selfProfileKey = selfProfileKey,
                    title = title,
                    memberAcis = members,
                    knownProfileKeys = knownKeys,
                )

                val externalId = "group:" + Base64.encodeToString(created.masterKey, Base64.NO_WRAP)
                val convo = repo.upsertConversation(
                    transportId = ID,
                    externalId = externalId,
                    address = "group",
                    title = title,
                    category = InboxCategory.PRIMARY,
                )
                if (cleanName != null) repo.setGroupName(convo.id, cleanName)

                // Best-effort announce the new group to members and our primary device so it appears right away.
                val info = SignalGroups.Info(
                    title = created.title,
                    avatar = null,
                    memberAcis = created.memberAcis,
                    revision = created.revision,
                )
                runCatching {
                    SignalSender(protocolStore, account, http)
                        .sendGroupCreateNotice(created.masterKey, info, System.currentTimeMillis())
                }.onFailure { Log.w(TAG, "group create notice failed: ${it.message}") }

                convo.id
            }
        }

    private suspend fun ensureSelfProfileKey(groups: SignalGroups, myAci: String, myPni: String): ByteArray? {
        account.profileKey?.let { return it }
        val protocolStore = aciStore()
        for (convo in repo.conversationsForTransport(ID)) {
            if (!convo.externalId.startsWith("group:")) continue
            val masterKey = runCatching {
                Base64.decode(convo.externalId.removePrefix("group:"), Base64.NO_WRAP)
            }.getOrNull() ?: continue
            val info = groups.fetch(account.authToken(), myAci, myPni, masterKey)
            var foundSelf: ByteArray? = null
            for ((memberAci, key) in info.memberProfileKeys) {
                if (memberAci.equals(myAci, ignoreCase = true)) foundSelf = key
                else protocolStore.saveProfileKey(memberAci, key)
            }
            if (foundSelf != null) {
                account.profileKey = foundSelf
                return foundSelf
            }
        }
        return null
    }

    /** Best-effort E.164: keep a leading +, else assume US (+1) for a 10-digit number. */
    private fun normalizeE164(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.startsWith("+")) {
            val d = "+" + trimmed.drop(1).filter { it.isDigit() }
            return d.takeIf { it.length in 9..16 }
        }
        val d = trimmed.filter { it.isDigit() }
        return when {
            d.length == 10 -> "+1$d"
            d.length == 11 && d.startsWith("1") -> "+$d"
            d.length in 8..15 -> "+$d"
            else -> null
        }
    }

    override suspend fun resend(
        conversation: ConversationEntity, message: MessageEntity,
    ): Result<Unit> {
        if (!account.isRegistered) return Result.failure(IllegalStateException("Link Signal first"))
        val externalId = message.externalId ?: "out:${message.timestamp}"
        val ts = externalId.substringAfter("out:").substringBefore("#").toLongOrNull() ?: message.timestamp
        repo.setMessageStatus(message.id, MessageStatus.PENDING)
        return withContext(Dispatchers.IO) {
            val sender = SignalSender(aciStore(), account, SignalTrust.okHttpClient(context))
            val isGroup = conversation.externalId.startsWith("group:")
            val masterKey = if (isGroup)
                Base64.decode(conversation.externalId.removePrefix("group:"), Base64.NO_WRAP) else null
            val group = if (isGroup) SignalGroups(SignalTrust.okHttpClient(context))
                .fetch(account.authToken(), account.aci!!, account.pni!!, masterKey!!) else null
            val media = message.mediaPath?.let { java.io.File(it) }
            if (media != null && !media.isFile) {
                repo.setMessageStatus(message.id, MessageStatus.FAILED)
                return@withContext Result.failure(IllegalStateException("Attachment file missing"))
            }
            // Reply-quote is dropped on retry (target reconstruction isn't stored); text/media kept.
            val sent: Result<Unit> = when {
                media != null && isGroup ->
                    sender.sendMediaGroup(masterKey!!, group!!, media, message.mediaType, null, message.body, ts)
                media != null ->
                    sender.sendMediaDirect(conversation.externalId, media, message.mediaType, null, message.body, ts)
                isGroup ->
                    if (group!!.memberAcis.isEmpty()) Result.failure(IllegalStateException("Couldn't load group members"))
                    else sender.sendGroup(masterKey!!, group, message.body, ts, null)
                else -> sender.sendDirect(conversation.externalId, message.body, ts, null)
            }
            finishGroupSend(conversation, externalId, ts, sent) {
                if (!isGroup) sent
                else if (media != null) sender.sendMediaGroup(masterKey!!, group!!, media, message.mediaType, null, message.body, ts)
                else sender.sendGroup(masterKey!!, group!!, message.body, ts, null)
            }
        }
    }

    /**
     * Eight of nine group members accepting is a sent message. The remaining member stays in the
     * saved group-delivery snapshot and is tried again without flipping the bubble back to failed.
     */
    private suspend fun finishGroupSend(
        conversation: ConversationEntity,
        externalId: String,
        ts: Long,
        sent: Result<Unit>,
        retry: suspend () -> Result<Unit>,
    ): Result<Unit> {
        val error = sent.exceptionOrNull()
        val ok = groupSendSucceeded(error)
        val next = repo.inTransaction {
            val current = repo.statusByExternal(ID, externalId)
            val updated = statusAfterSend(current, ok)
            if (updated != current) repo.setStatusByExternal(ID, externalId, updated)
            updated
        }
        val pending = (error as? GroupPartialDelivery)?.pending ?: 0
        signalInfo(
            "SignalDelivery",
            "ts=$ts stage=status status=$next pending=$pending error=${error?.javaClass?.simpleName ?: "none"}",
        )
        if (!ok && error != null) SignalDiagnostics.failure("send-result", ts, error)
        // A captcha has to be solved before another attempt. A rate limit waits out its deadline.
        // Any other pending member is tried again without flipping the bubble back to failed.
        if (error is GroupPartialDelivery && error.cause !is SignalVerificationRequired) {
            val rateLimit = error.cause as? com.sidephone.aviary.transport.SendDeferredException
            scope.launch {
                repeat(3) { attempt ->
                    val wait = if (attempt == 0 && rateLimit != null) {
                        (rateLimit.retryAt - System.currentTimeMillis()).coerceIn(2_000L, 300_000L)
                    } else {
                        2_000L
                    }
                    delay(wait)
                    val again = runCatching { withContext(Dispatchers.IO) { retry().getOrThrow() } }
                    val still = again.exceptionOrNull() is GroupPartialDelivery
                    signalInfo(
                        "SignalDelivery",
                        "ts=$ts stage=group-pending-retry ok=${again.isSuccess} partial=$still",
                    )
                    if (!still) return@launch
                }
            }
        }
        return if (ok) Result.success(Unit) else sent
    }

    fun beginLinking() {
        provisioning.start()
        linkStateQr.stopQrUnlessAwaitingScan()
    }

    fun cancelLinking() {
        provisioning.cancel()
        val next = linkStateQr.cancelAndStopQr()
        if (shouldResumeReceivingAfterLinking(next, account.isRegistered, authRejected)) {
            startReceiving()
        }
    }

    private fun onLinkStateChanged(state: LinkState) {
        linkStateQr.setState(state)
        when {
            state is LinkState.Connecting -> stopReceiving()
            shouldResumeReceivingAfterLinking(state, account.isRegistered, authRejected) -> startReceiving()
        }
    }

    /**
     * ProvisionMessage field numbers per Signal's Provisioning.proto. These are
     * version-sensitive; validate against the current proto if linking fails.
     */
    private fun onProvisionMessage(pm: List<MiniProto.Field>) {
        val aciPublic = MiniProto.bytesField(pm, 1) ?: error("missing ACI identity public key")
        val aciPrivate = MiniProto.bytesField(pm, 2) ?: error("missing ACI identity private key")
        val number = MiniProto.stringField(pm, 3) ?: error("missing number")
        val provisioningCode = MiniProto.stringField(pm, 4) ?: error("missing provisioning code")
        val profileKey = MiniProto.bytesField(pm, 6)?.takeIf { it.size == 32 }
        val aciUuid = MiniProto.stringField(pm, 8)
        val pniUuid = MiniProto.stringField(pm, 10)
        val pniPublic = MiniProto.bytesField(pm, 11)
        val pniPrivate = MiniProto.bytesField(pm, 12)

        linkStateQr.setState(LinkState.Registering)
        _status.value = TransportStatus.Linking("Registering device with Signal…")

        scope.launch {
            runCatching {
                register(
                    number = number,
                    provisioningCode = provisioningCode,
                    profileKey = profileKey,
                    aciUuid = aciUuid,
                    pniUuid = pniUuid,
                    aciPublic = aciPublic,
                    aciPrivate = aciPrivate,
                    pniPublic = pniPublic,
                    pniPrivate = pniPrivate,
                )
            }.onSuccess {
                authRejected = false
                linkStateQr.setState(LinkState.Linked(account.number ?: number, account.deviceId))
                _status.value = TransportStatus.Linking(
                    "Linked as device ${account.deviceId} for ${account.number} — connecting…"
                )
                startReceiving()
            }.onFailure { e ->
                val message = e.message ?: "registration failed"
                _status.value = TransportStatus.Error(message)
                onLinkStateChanged(LinkState.Failed(message))
            }
        }
    }

    private suspend fun register(
        number: String,
        provisioningCode: String,
        profileKey: ByteArray?,
        aciUuid: String?,
        pniUuid: String?,
        aciPublic: ByteArray,
        aciPrivate: ByteArray,
        pniPublic: ByteArray?,
        pniPrivate: ByteArray?,
    ) = withContext(Dispatchers.IO) {
        // Re-link starts clean: drop the old receive socket and any stale key state.
        stopReceiving()
        aciStoreCache = null
        pniStoreCache = null
        val aciIdentity = IdentityKeys.identityFrom(aciPublic, aciPrivate)
        // PNI identity is required by the modern link flow; fall back to ACI's shape
        // only if the primary didn't send one (older accounts).
        val pniIdentity = if (pniPublic != null && pniPrivate != null)
            IdentityKeys.identityFrom(pniPublic, pniPrivate) else aciIdentity

        val aciKeys = IdentityKeys.generate(aciIdentity)
        val pniKeys = IdentityKeys.generate(pniIdentity)

        val password = SignalAccount.generatePassword()
        val deviceName = DeviceName.encryptBase64("Relay (SP-01)", aciIdentity)

        val api = SignalApi(SignalTrust.okHttpClient(context))
        val result = api.linkDevice(
            number = number,
            password = password,
            provisioningCode = provisioningCode,
            encryptedDeviceName = deviceName,
            aci = aciKeys,
            pni = pniKeys,
        )

        account.apply {
            this.number = number
            this.password = password
            this.aci = result.aci
            this.pni = result.pni
            this.deviceId = result.deviceId
            this.aciRegistrationId = aciKeys.registrationId
            this.pniRegistrationId = pniKeys.registrationId
            this.profileKey = profileKey
            storeIdentity(SignalAccount.KIND_ACI, aciIdentity)
            storeIdentity(SignalAccount.KIND_PNI, pniIdentity)
        }

        // Persist both identities' prekeys (private halves included). A device linked
        // before the PNI store existed uploaded PNI keys it can never decrypt; new links
        // keep them, and the receive loop marks that upload as already done.
        val aciPersisted = AviaryProtocolStore(context, aciIdentity, aciKeys.registrationId).apply {
            clear() // drop any prior link's stale sessions/keys
            commitIdentityMaterial(aciKeys)
        }
        aciStoreCache = aciPersisted
        val pniPersisted = AviaryProtocolStore(
            context, pniIdentity, pniKeys.registrationId, keyPrefix = "pni.",
        )
        pniPersisted.commitIdentityMaterial(pniKeys)
        pniPersisted.putMeta("repair.uploaded", "1")
        pniStoreCache = pniPersisted

        // One-time prekey upload. The endpoint's ?identity= expects the literal
        // "aci"/"pni", NOT the UUID — passing the UUID makes the upload silently
        // fail and leaves the device with zero one-time prekeys.
        runCatching {
            api.uploadOneTimeKeys(account.authToken(), "aci", aciKeys)
            api.uploadOneTimeKeys(account.authToken(), "pni", pniKeys)
        }.onFailure { Log.w(TAG, "one-time prekey upload failed", it) }
    }

    companion object {
        const val ID = "signal"
        private const val TAG = "SignalProvision"
        private const val PROVISIONING_WS = "wss://chat.signal.org"
        private const val USER_AGENT = "Relay/0.1 (Android; linked-device)"
        internal const val UNLINKED_STATUS_MESSAGE = "Signal unlinked this device. Link it again."
        private val UUID_RE =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    }
}

internal const val MAX_OPEN_PROVISIONING_SESSIONS = 2
internal const val MAX_PROVISIONING_FAILURES = 5
internal const val PROVISIONING_ROTATE_INTERVAL_MS = 45_000L
internal const val PROVISIONING_KEEPALIVE_INTERVAL_MS = 25_000L
internal const val PROVISIONING_FAILED_MESSAGE =
    "Couldn't reach Signal. Check the connection and try again."

internal sealed interface ProvisioningCloseAction {
    data object Ignore : ProvisioningCloseAction
    data class Replace(val delayMs: Long, val consecutiveFailures: Int) : ProvisioningCloseAction
    data class Fail(val message: String) : ProvisioningCloseAction
}

/**
 * Serializes [SignalTransport.LinkState] updates with QR server lifecycle changes so a delayed
 * collector delivery of an older [SignalTransport.LinkState.AwaitingScan] cannot restart the QR
 * server after cancel/reset or override a newer state.
 *
 * Lock ordering in [SignalTransport] is strictly:
 * `ProvisioningSessionManager.lock` -> `SignalTransport` monitor -> `LinkStateQrCoordinator.lock` -> `SignalQrServerHolder`.
 */
internal class LinkStateQrCoordinator(
    private val qrOnState: (SignalTransport.LinkState) -> Unit,
    private val qrStop: () -> Unit,
) {
    private val lock = Any()
    private val _linkState = MutableStateFlow<SignalTransport.LinkState>(SignalTransport.LinkState.Idle)
    val linkState: StateFlow<SignalTransport.LinkState> = _linkState

    fun setState(state: SignalTransport.LinkState) {
        synchronized(lock) {
            _linkState.value = state
        }
    }

    /** Apply the current [linkState] (never a stale collected value) to the QR server under [lock]. */
    fun syncQrToCurrentState() {
        synchronized(lock) {
            qrOnState(_linkState.value)
        }
    }

    /** Stop the QR server unless [linkState] has already advanced to [SignalTransport.LinkState.AwaitingScan]. */
    fun stopQrUnlessAwaitingScan() {
        synchronized(lock) {
            if (_linkState.value !is SignalTransport.LinkState.AwaitingScan) {
                qrStop()
            }
        }
    }

    /**
     * Cancel linking state and stop the QR server atomically with respect to collector updates.
     * Preserves [SignalTransport.LinkState.Linked] and [SignalTransport.LinkState.Registering].
     */
    fun cancelAndStopQr(): SignalTransport.LinkState = synchronized(lock) {
        val current = _linkState.value
        val next = if (current !is SignalTransport.LinkState.Linked && current !is SignalTransport.LinkState.Registering) {
            SignalTransport.LinkState.Idle.also { _linkState.value = it }
        } else {
            current
        }
        qrStop()
        next
    }

    /** Reset state to [SignalTransport.LinkState.Idle] and stop the QR server atomically. */
    fun resetAndStopQr() {
        synchronized(lock) {
            _linkState.value = SignalTransport.LinkState.Idle
            qrStop()
        }
    }

    /** Clear [SignalTransport.LinkState.Linked] back to [SignalTransport.LinkState.Idle] on auth rejection. */
    fun clearLinkedToIdle() {
        synchronized(lock) {
            if (_linkState.value is SignalTransport.LinkState.Linked) {
                _linkState.value = SignalTransport.LinkState.Idle
            }
        }
    }
}

/** Whether a Signal linking attempt is currently in progress. */
internal fun isLinkingInProgress(state: SignalTransport.LinkState): Boolean = when (state) {
    SignalTransport.LinkState.Connecting,
    is SignalTransport.LinkState.AwaitingScan,
    SignalTransport.LinkState.Registering -> true
    SignalTransport.LinkState.Idle,
    is SignalTransport.LinkState.Linked,
    is SignalTransport.LinkState.Failed -> false
}

/**
 * Whether to resume the authenticated receive websocket when linking ends in [state]
 * (cancelled to [SignalTransport.LinkState.Idle] or ended in [SignalTransport.LinkState.Failed]).
 *
 * Never resumes while linking is in progress, after [SignalTransport.LinkState.Linked]
 * (which starts receiving on its own success path), when the account is unregistered, or
 * after a 401/403 auth rejection.
 */
internal fun shouldResumeReceivingAfterLinking(
    state: SignalTransport.LinkState,
    isRegistered: Boolean,
    authRejected: Boolean,
): Boolean {
    if (!isRegistered || authRejected) return false
    return when (state) {
        SignalTransport.LinkState.Idle,
        is SignalTransport.LinkState.Failed -> true
        SignalTransport.LinkState.Connecting,
        is SignalTransport.LinkState.AwaitingScan,
        SignalTransport.LinkState.Registering,
        is SignalTransport.LinkState.Linked -> false
    }
}

/**
 * Given the currently open session IDs in creation order (oldest first), return the IDs
 * to close before adding one more session so at most [maxOpen] stay open.
 */
internal fun provisioningSessionsToEvict(
    openSessionIds: List<Long>,
    maxOpen: Int = MAX_OPEN_PROVISIONING_SESSIONS,
): List<Long> {
    val excess = openSessionIds.size + 1 - maxOpen
    return if (excess > 0) openSessionIds.take(excess) else emptyList()
}

/** Bounded exponential backoff for provisioning retries: 2s, 4s, 8s, 15s. */
internal fun provisioningBackoffMs(consecutiveFailures: Int): Long {
    if (consecutiveFailures <= 0) return 0L
    val shift = (consecutiveFailures - 1).coerceAtMost(4)
    return (2_000L shl shift).coerceAtMost(15_000L)
}

/** Decide how to react when provisioning session [closedId] closes or fails while awaiting scan. */
internal fun onProvisioningSessionEnded(
    closedId: Long,
    newestId: Long?,
    hadAddress: Boolean,
    isFailure: Boolean,
    consecutiveFailures: Int,
    maxFailures: Int = MAX_PROVISIONING_FAILURES,
    backoffMs: (Int) -> Long = ::provisioningBackoffMs,
): ProvisioningCloseAction {
    if (closedId != newestId) return ProvisioningCloseAction.Ignore
    if (!isFailure && hadAddress) {
        return ProvisioningCloseAction.Replace(delayMs = 0L, consecutiveFailures = 0)
    }
    val nextFailures = consecutiveFailures + 1
    if (nextFailures >= maxFailures) {
        return ProvisioningCloseAction.Fail(PROVISIONING_FAILED_MESSAGE)
    }
    return ProvisioningCloseAction.Replace(
        delayMs = backoffMs(nextFailures),
        consecutiveFailures = nextFailures,
    )
}

/** Build a Signal WebSocketMessage REQUEST frame for `GET /v1/keepalive`. */
internal fun buildKeepAliveFrame(requestId: Long): ByteArray {
    val req = MiniProto.Writer()
        .string(1, "GET")
        .string(2, "/v1/keepalive")
        .varint(4, requestId)
        .toByteArray()
    return MiniProto.Writer()
        .varint(1, 1)
        .bytes(2, req)
        .toByteArray()
}

/** Build a Signal linked-device QR URI using standard unpadded Base64 + URL encoding. */
internal fun buildSignalLinkUri(uuid: String, publicKeySignalEncoded: ByteArray): String {
    // Match signal-cli exactly: STANDARD base64 (not URL-safe) with padding
    // stripped, then URL-encode both params. The primary phone decodes the
    // pub_key with a strict standard base64 decoder that rejects '-'/'_', so
    // URL-safe encoding here makes some QRs "invalid".
    val pubKey = java.util.Base64.getEncoder().withoutPadding()
        .encodeToString(publicKeySignalEncoded)
    return "sgnl://linkdevice?uuid=" +
        URLEncoder.encode(uuid, "UTF-8") +
        "&pub_key=" + URLEncoder.encode(pubKey, "UTF-8")
}

/**
 * Manages Signal's provisioning websocket lifecycle:
 * - Up to 2 open sessions (each with its own WebSocket, ProvisioningCrypto, and QR URI).
 * - Periodic GET /v1/keepalive on every open session.
 * - Periodic rotation (~45 s) while awaiting scan, keeping the previous socket open for overlap.
 * - Accepts /v1/message on any open session, decrypts with that session's crypto, closes others.
 * - Replaces the newest session if it closes/fails, with bounded retry backoff and failure limit.
 * - Generation counter ignores late callbacks from superseded or cancelled attempts.
 */
internal class ProvisioningSessionManager(
    private val scope: CoroutineScope,
    private val openWebSocket: (WebSocketListener) -> WebSocket,
    private val onState: (SignalTransport.LinkState) -> Unit,
    private val onProvisionMessage: (List<MiniProto.Field>) -> Unit,
    private val cryptoFactory: () -> ProvisioningCrypto = { ProvisioningCrypto() },
    private val rotateIntervalMs: Long = PROVISIONING_ROTATE_INTERVAL_MS,
    private val keepAliveIntervalMs: Long = PROVISIONING_KEEPALIVE_INTERVAL_MS,
    private val backoffMs: (Int) -> Long = ::provisioningBackoffMs,
    private val maxOpenSessions: Int = MAX_OPEN_PROVISIONING_SESSIONS,
    private val maxFailures: Int = MAX_PROVISIONING_FAILURES,
) {
    private class Session(
        val id: Long,
        val generation: Long,
        val crypto: ProvisioningCrypto,
        @Volatile var webSocket: WebSocket? = null,
        var keepAliveJob: Job? = null,
        var qrUri: String? = null,
    )

    private val lock = Any()
    private val sessions = ArrayList<Session>()
    private var generation = 0L
    private var nextSessionId = 0L
    private var newestSessionId: Long? = null
    private var consecutiveFailures = 0
    private var rotationJob: Job? = null
    private var retryJob: Job? = null
    private val keepAliveIds = AtomicLong(0)

    fun start() {
        val gen: Long
        val oldSockets: List<WebSocket>
        synchronized(lock) {
            gen = ++generation
            oldSockets = clearAllLocked()
            consecutiveFailures = 0
            onState(SignalTransport.LinkState.Connecting)
        }
        closeSockets(oldSockets, 1000, "restart")
        openSession(gen)
    }

    fun cancel() {
        val oldSockets = synchronized(lock) {
            generation++
            clearAllLocked()
        }
        closeSockets(oldSockets, 1000, "cancelled")
    }

    private fun openSession(expectedGen: Long) {
        val session: Session
        val evictedSockets: List<WebSocket>
        synchronized(lock) {
            if (expectedGen != generation) return
            val evictIds = provisioningSessionsToEvict(sessions.map { it.id }, maxOpenSessions).toSet()
            evictedSockets = if (evictIds.isEmpty()) {
                emptyList()
            } else {
                val evicted = sessions.filter { it.id in evictIds }
                sessions.removeAll { it.id in evictIds }
                evicted.mapNotNull {
                    it.keepAliveJob?.cancel()
                    it.keepAliveJob = null
                    it.webSocket
                }
            }
            session = Session(
                id = ++nextSessionId,
                generation = expectedGen,
                crypto = cryptoFactory(),
            )
            sessions.add(session)
            newestSessionId = session.id
            retryJob?.cancel()
            retryJob = null
            scheduleRotationLocked(expectedGen)
        }
        closeSockets(evictedSockets, 1000, "rotated")

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val stale = synchronized(lock) {
                    if (session.generation != generation || sessions.none { it.id == session.id }) {
                        true
                    } else {
                        session.webSocket = webSocket
                        startKeepAliveLocked(session, webSocket)
                        false
                    }
                }
                if (stale) {
                    webSocket.close(1000, "stale")
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val active = synchronized(lock) {
                    session.generation == generation && sessions.any { it.id == session.id }
                }
                if (!active) return
                runCatching { handleFrame(session, webSocket, bytes.toByteArray()) }
                    .onFailure { e ->
                        val failedGen: Long
                        val others = synchronized(lock) {
                            if (session.generation != generation || sessions.none { it.id == session.id }) {
                                return@onFailure
                            }
                            failedGen = ++generation
                            clearAllLocked().filter { it !== webSocket }
                        }
                        closeSockets(others, 1000, "error")
                        webSocket.close(1000, null)
                        synchronized(lock) {
                            if (generation == failedGen) {
                                onState(SignalTransport.LinkState.Failed(e.message ?: "provisioning error"))
                            }
                        }
                    }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleSessionEnded(session, isFailure = false)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handleSessionEnded(session, isFailure = true)
            }
        }

        val ws = try {
            openWebSocket(listener)
        } catch (_: Throwable) {
            handleSessionEnded(session, isFailure = true)
            return
        }

        val stale = synchronized(lock) {
            if (session.generation != generation || sessions.none { it.id == session.id }) {
                true
            } else {
                session.webSocket = ws
                false
            }
        }
        if (stale) {
            ws.close(1000, "stale")
        }
    }

    private fun handleFrame(session: Session, ws: WebSocket, frame: ByteArray) {
        val msg = MiniProto.parse(frame)
        if (MiniProto.varintField(msg, 1) != 1L) return
        val requestBytes = MiniProto.bytesField(msg, 2) ?: return
        val request = MiniProto.parse(requestBytes)
        val path = MiniProto.stringField(request, 2) ?: return
        val body = MiniProto.bytesField(request, 3)
        val requestId = MiniProto.varintField(request, 4) ?: 0L

        when (path) {
            "/v1/address" -> {
                val uuid = MiniProto.stringField(MiniProto.parse(body ?: return), 1) ?: return
                val qrUri = buildSignalLinkUri(uuid, session.crypto.publicKeySignalEncoded())
                val shouldDisplay = synchronized(lock) {
                    if (session.generation != generation || sessions.none { it.id == session.id }) {
                        return
                    }
                    session.qrUri = qrUri
                    consecutiveFailures = 0
                    if (session.id == newestSessionId) {
                        scheduleRotationLocked(session.generation)
                        true
                    } else {
                        false
                    }
                }
                ackRequest(ws, requestId)
                if (shouldDisplay) {
                    val emitted = synchronized(lock) {
                        if (session.generation != generation ||
                            sessions.none { it.id == session.id } ||
                            session.id != newestSessionId
                        ) {
                            false
                        } else {
                            onState(SignalTransport.LinkState.AwaitingScan(qrUri))
                            true
                        }
                    }
                    if (emitted) {
                        signalInfo("SignalProvision", "provisioning address received")
                    }
                }
            }

            "/v1/message" -> {
                val envelope = MiniProto.parse(body ?: return)
                val theirKey = MiniProto.bytesField(envelope, 1) ?: return
                val encrypted = MiniProto.bytesField(envelope, 2) ?: return
                val claimedGen: Long
                val others = synchronized(lock) {
                    if (session.generation != generation || sessions.none { it.id == session.id }) {
                        return
                    }
                    claimedGen = ++generation
                    clearAllLocked().filter { it !== ws }
                }
                closeSockets(others, 1000, "superseded")
                ackRequest(ws, requestId)
                ws.close(1000, "done")
                val decrypted = try {
                    Result.success(MiniProto.parse(session.crypto.decryptEnvelope(theirKey, encrypted)))
                } catch (e: Exception) {
                    Result.failure(e)
                }
                synchronized(lock) {
                    if (generation != claimedGen) return
                    val pm = decrypted.getOrNull()
                    if (pm != null) {
                        try {
                            onProvisionMessage(pm)
                        } catch (e: Exception) {
                            onState(SignalTransport.LinkState.Failed(e.message ?: "provisioning error"))
                        }
                    } else {
                        val e = decrypted.exceptionOrNull()
                        onState(SignalTransport.LinkState.Failed(e?.message ?: "provisioning error"))
                    }
                }
            }

            else -> ackRequest(ws, requestId)
        }
    }

    private fun handleSessionEnded(session: Session, isFailure: Boolean) {
        val action: ProvisioningCloseAction
        val remainingToClose: List<WebSocket>
        var failedGen: Long? = null
        val gen = session.generation
        synchronized(lock) {
            if (gen != generation) return
            val removed = sessions.removeAll { it.id == session.id }
            session.keepAliveJob?.cancel()
            session.keepAliveJob = null
            if (!removed) return

            action = onProvisioningSessionEnded(
                closedId = session.id,
                newestId = newestSessionId,
                hadAddress = session.qrUri != null,
                isFailure = isFailure,
                consecutiveFailures = consecutiveFailures,
                maxFailures = maxFailures,
                backoffMs = backoffMs,
            )
            when (action) {
                ProvisioningCloseAction.Ignore -> {
                    remainingToClose = emptyList()
                }
                is ProvisioningCloseAction.Replace -> {
                    consecutiveFailures = action.consecutiveFailures
                    newestSessionId = null
                    rotationJob?.cancel()
                    rotationJob = null
                    remainingToClose = emptyList()
                    retryJob?.cancel()
                    retryJob = scope.launch {
                        if (action.delayMs > 0L) delay(action.delayMs)
                        openSession(gen)
                    }
                }
                is ProvisioningCloseAction.Fail -> {
                    failedGen = ++generation
                    remainingToClose = clearAllLocked()
                }
            }
        }
        if (action is ProvisioningCloseAction.Fail) {
            closeSockets(remainingToClose, 1000, "failed")
            synchronized(lock) {
                if (generation == failedGen) {
                    onState(SignalTransport.LinkState.Failed(action.message))
                }
            }
        }
    }

    private fun startKeepAliveLocked(session: Session, ws: WebSocket) {
        session.keepAliveJob?.cancel()
        val gen = session.generation
        session.keepAliveJob = scope.launch {
            while (isActive) {
                delay(keepAliveIntervalMs)
                val stillOpen = synchronized(lock) {
                    gen == generation && sessions.any { it.id == session.id && it.webSocket === ws }
                }
                if (!stillOpen) return@launch
                val frame = buildKeepAliveFrame(keepAliveIds.incrementAndGet())
                if (!ws.send(frame.toByteString())) return@launch
            }
        }
    }

    private fun scheduleRotationLocked(gen: Long) {
        rotationJob?.cancel()
        rotationJob = scope.launch {
            delay(rotateIntervalMs)
            openSession(gen)
        }
    }

    private fun clearAllLocked(): List<WebSocket> {
        rotationJob?.cancel(); rotationJob = null
        retryJob?.cancel(); retryJob = null
        val sockets = sessions.mapNotNull {
            it.keepAliveJob?.cancel()
            it.keepAliveJob = null
            it.webSocket
        }
        sessions.clear()
        newestSessionId = null
        return sockets
    }

    private fun closeSockets(sockets: List<WebSocket>, code: Int, reason: String) {
        for (ws in sockets) {
            ws.close(code, reason)
        }
    }

    private fun ackRequest(ws: WebSocket, requestId: Long) {
        val response = MiniProto.Writer()
            .varint(1, requestId)
            .varint(2, 200)
            .string(3, "OK")
            .toByteArray()
        val frame = MiniProto.Writer()
            .varint(1, 2)
            .bytes(3, response)
            .toByteArray()
        ws.send(frame.toByteString())
    }
}

/** Validate and deduplicate other members for Signal GroupV2 creation (at least one other person). */
internal fun validateSignalGroupMembers(myAci: String, resolvedAcis: Collection<String>): List<String> {
    val others = LinkedHashSet<String>()
    for (raw in resolvedAcis) {
        val aci = raw.trim()
        if (aci.isNotEmpty() && !aci.equals(myAci, ignoreCase = true)) {
            others.add(aci)
        }
    }
    require(others.isNotEmpty()) { "A group needs at least one other person" }
    return others.toList()
}
