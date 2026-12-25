package com.sidephone.aviary.transport.imessage

import android.content.Context
import android.provider.ContactsContract
import android.util.Log
import com.sidephone.aviary.data.ConversationEntity
import com.sidephone.aviary.data.InboxCategory
import com.sidephone.aviary.data.MessageEntity
import com.sidephone.aviary.data.MessageStatus
import com.sidephone.aviary.data.Protocol
import com.sidephone.aviary.data.UnifiedRepository
import com.sidephone.aviary.data.shouldSilenceNotification
import com.sidephone.aviary.imessage.ImessageNative
import com.sidephone.aviary.transport.MessageTransport
import com.sidephone.aviary.transport.ReachabilityAware
import com.sidephone.aviary.transport.TransportStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * iMessage via rustpush (OpenBubbles' engine) embedded as libaviary_imessage.so.
 *
 * Anisette (ADI) is generated on-device (Apple's libstoreservicescore.so via
 * android-loader). IDS validation data (NAC) comes from the RelayConfig's host/code
 * — a Mac generator/relay the user configures (Stage 7). This class only orchestrates
 * the native init → login → 2FA → register → send/poll flow.
 */
class IMessageTransport(
    private val context: Context,
    private val repo: UnifiedRepository,
    private val scope: CoroutineScope,
    private val avatarStore: com.sidephone.aviary.data.AvatarStore,
    private val mediaStore: com.sidephone.aviary.data.MediaStore,
) : MessageTransport, ReachabilityAware {

    override val id = ID
    override val protocol = Protocol.IMESSAGE

    sealed class SetupState {
        data object Idle : SetupState()
        /** No relay host/code configured yet. */
        data object NeedsConfig : SetupState()
        data object LoggingIn : SetupState()
        data class Needs2FA(val kind: String) : SetupState()
        data object Registering : SetupState()
        data object Ready : SetupState()
        data class Failed(val message: String) : SetupState()
    }

    private val prefs = context.getSharedPreferences("imessage", Context.MODE_PRIVATE)

    private val _status = MutableStateFlow<TransportStatus>(
        TransportStatus.NeedsSetup("Set up iMessage")
    )
    override val status: StateFlow<TransportStatus> = _status

    private val _setup = MutableStateFlow<SetupState>(SetupState.Idle)
    val setup: StateFlow<SetupState> = _setup

    private var pollJob: Job? = null
    @Volatile private var initialized = false

    // Cache of address -> iMessage-reachable, so the router doesn't do an IDS lookup
    // on every send. iMessage capability changes rarely.
    private val reachCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    // Apple re-delivers cached messages on each reconnect; skip ones we've already
    // handled this session so we don't churn the DB (which caused UI flicker).
    private val seenGuids =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    /** True if the address (phone or email) is registered on iMessage — routes it blue. */
    override suspend fun canReach(address: String): Boolean {
        if (!initialized || _status.value !is TransportStatus.Ready) return false
        val handle = imessageHandle(address)
        reachCache[handle]?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val res = json(ImessageNative.nativeCanReach(handle))
                val reachable = res.optBoolean("ok") && res.optBoolean("reachable")
                // Only cache positive/known results; leave transient failures uncached.
                if (res.optBoolean("ok")) reachCache[handle] = reachable
                reachable
            }.getOrDefault(false)
        }
    }

    /** Uncached IDS lookup for [handle]: true/false when Apple answered, null if every attempt
     *  errored. Updates [reachCache] with a real answer, so a stale "unreachable" (e.g. left by a
     *  one-off send failure) is corrected. */
    private suspend fun lookupReach(handle: String, attempts: Int = 3): Boolean? {
        repeat(attempts) { i ->
            if (initialized) {
                val res = runCatching { json(ImessageNative.nativeCanReach(handle)) }.getOrNull()
                if (res != null && res.optBoolean("ok")) {
                    return res.optBoolean("reachable").also { reachCache[handle] = it }
                }
                Log.w(TAG, "reachability lookup failed: ${res?.optString("error")}")
            }
            if (i < attempts - 1) delay(700L * (i + 1))
        }
        return null
    }

    override suspend fun start() = withContext(Dispatchers.IO) {
        // One-time cleanup: earlier builds keyed iMessage threads differently, leaving
        // duplicate conversations. Wipe once so re-synced messages land under the clean key.
        if (!prefs.getBoolean(KEY_CLEANED, false)) {
            repo.clearTransport(id)
            prefs.edit().putBoolean(KEY_CLEANED, true).apply()
        }
        val config = prefs.getString(KEY_CONFIG, null)
        if (config.isNullOrBlank()) {
            _status.value = TransportStatus.NeedsSetup("Set up iMessage")
            _setup.value = SetupState.NeedsConfig
            return@withContext
        }
        // Only stand up the push connection at launch if we completed setup before. An
        // unregistered app has no saved push certificate, so connecting would re-activate with
        // Apple on a loop (hammering albert.apple.com at every launch). Stay dormant until the
        // user explicitly signs in — this is how OpenBubbles behaves: activate once, then reuse.
        if (!prefs.getBoolean(KEY_REGISTERED, false)) {
            _status.value = TransportStatus.NeedsSetup("Sign in to iMessage")
            _setup.value = SetupState.Idle
            return@withContext
        }
        when (val r = ensureInit(config)) {
            is InitResult.Registered -> onRegistered()
            is InitResult.NotRegistered ->
                _status.value = TransportStatus.NeedsSetup("Sign in to iMessage")
            is InitResult.Error -> fail(r.message)
        }
    }

    /** Persist the one-time Mac hardware config (OABS blob from Mac Hardware Info.app). */
    fun configure(macConfig: String) {
        prefs.edit().putString(KEY_CONFIG, macConfig).apply()
    }

    /** The saved Mac hardware config, if one was already entered (so the UI can reuse it). */
    fun savedMacConfig(): String = prefs.getString(KEY_CONFIG, "").orEmpty()

    fun isRegistered(): Boolean = prefs.getBoolean(KEY_REGISTERED, false)

    fun isNativeInitialized(): Boolean = initialized

    /**
     * Nuke the native iMessage state — the push keypair, keystore keys, IDS registration and cached
     * identity — for a clean re-setup. Needed when the saved state is a legacy/partial format or the
     * keystore holds a stale activation key that collides with a fresh activation ("Key already
     * exists"). The Mac hardware config (in prefs) is kept, so re-setup only needs the Apple ID
     * again. The process is killed afterward so the running (hammering) push connection dies and the
     * next launch re-initializes from the clean slate.
     */
    fun resetAccountAndRestart() {
        val dir = java.io.File(context.filesDir, "imessage")
        dir.listFiles()?.forEach { f -> runCatching { f.delete() } }
        prefs.edit().remove(KEY_CLEANED).remove(KEY_REGISTERED).apply()
        Log.w(TAG, "iMessage native state wiped; killing process for a clean restart")
        // Kill the process: the APS retry loop holds its own Arc and won't stop otherwise, and a
        // fresh process guarantees nativeInit reloads from the now-empty config dir.
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    // ---- setup flow (called from the UI) -----------------------------------

    suspend fun login(email: String, password: String): Result<SetupState> =
        withContext(Dispatchers.IO) {
            val config = prefs.getString(KEY_CONFIG, null)
            if (config.isNullOrBlank()) {
                return@withContext Result.failure(IllegalStateException("paste your Mac config first"))
            }
            _setup.value = SetupState.LoggingIn
            when (val init = ensureInit(config)) {
                is InitResult.Error -> return@withContext fail(init.message).let { Result.failure(Exception(init.message)) }
                else -> {}
            }
            val res = json(ImessageNative.nativeLogin(email, password))
            Log.i(TAG, "nativeLogin ok=${res.optBoolean("ok")} state=${res.optString("state")}")
            if (!res.optBoolean("ok")) return@withContext fail(res.optString("error")).let {
                Result.failure(Exception(res.optString("error")))
            }
            when (res.optString("state")) {
                "logged_in" -> register()
                "needs_2fa" -> {
                    val st = SetupState.Needs2FA(res.optString("kind", "device"))
                    _setup.value = st
                    Result.success(st)
                }
                else -> Result.success(_setup.value)
            }
        }

    suspend fun submit2fa(code: String): Result<SetupState> = withContext(Dispatchers.IO) {
        val res = json(ImessageNative.nativeSubmit2fa(code))
        Log.i(TAG, "nativeSubmit2fa ok=${res.optBoolean("ok")} state=${res.optString("state")}")
        if (!res.optBoolean("ok")) return@withContext fail(res.optString("error")).let {
            Result.failure(Exception(res.optString("error")))
        }
        if (res.optString("state") == "logged_in") register()
        else Result.success(_setup.value)
    }

    private suspend fun register(): Result<SetupState> {
        _setup.value = SetupState.Registering
        val res = json(ImessageNative.nativeRegister())
        if (!res.optBoolean("ok")) {
            fail(res.optString("error"))
            return Result.failure(Exception(res.optString("error")))
        }
        onRegistered()
        return Result.success(SetupState.Ready)
    }

    // ---- send / receive ----------------------------------------------------

    override suspend fun sendText(
        conversation: ConversationEntity, body: String, replyTo: MessageEntity?,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            // Optimistic: show the bubble immediately as "Sending…" (tagged iMessage so it's
            // blue even in an SMS-owned thread), then reconcile once the network send returns.
            // Pre-generate the guid and store it on the row NOW, so a fast Delivered receipt
            // can't race in before we've persisted the id (which used to drop the label).
            val replyGuid = replyTo?.externalId
            val guid = java.util.UUID.randomUUID().toString().uppercase()
            seenGuids.add(guid) // it'll echo back on our own devices; don't re-insert it
            val rowId = repo.recordMessage(
                MessageEntity(
                    conversationId = conversation.id,
                    transportId = id,
                    externalId = guid,
                    sender = "me",
                    body = body,
                    timestamp = System.currentTimeMillis(),
                    outgoing = true,
                    status = MessageStatus.PENDING,
                    replyToExternalId = replyGuid,
                    replyToPreview = replyTo?.let { it.body.ifBlank { null } },
                ),
                expectedConversation = conversation,
            )
            val shareTo = profileRecipients(conversation)
            val participants = participantsJson(conversation, shareProfile = shareTo.isNotEmpty())
            val res = json(ImessageNative.nativeSendText(participants, body, replyGuid ?: "", guid))
            if (res.optBoolean("ok")) {
                markProfileShared(shareTo)
                // Only PENDING→SENT: never downgrade a DELIVERED/READ that already raced in.
                repo.upgradeFromPending(rowId, MessageStatus.SENT)
                Result.success(Unit)
            } else {
                smsFallback(conversation, rowId, guid)
                    ?.sendText(conversation, body, replyTo)
                    ?: run {
                        repo.setMessageStatus(rowId, MessageStatus.FAILED)
                        Result.failure(Exception(res.optString("error", "send failed")))
                    }
            }
        }

    override val canStartConversations: Boolean get() = false

    /**
     * Start (or reopen) a 1:1 iMessage thread addressed to an email (or any handle). Used by the
     * new-message picker so you can iMessage someone whose number isn't on iMessage — e.g. a contact
     * who moved to Android but still has iMessage on their email. Fails if the handle isn't
     * reachable on iMessage, since there's no SMS fallback for an email.
     */
    override suspend fun startConversation(address: String): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val handle = imessageHandle(address)
            if (!canReach(handle)) error("${cleanHandle(address)} isn't reachable on iMessage")
            val (name, _, contactId) = resolveContact(handle)
            val key = if (contactId != null) "imc:$contactId" else handle
            repo.upsertConversation(
                transportId = id, externalId = key, address = handle,
                title = name ?: cleanHandle(address), category = InboxCategory.PRIMARY,
            ).id
        }
    }

    /** Our own registered iMessage handles (emails), lowercased without scheme — so we can drop
     *  ourselves from a group's recipient list and member-name title. Includes this device's own
     *  phone number: a group created on an iPhone often lists us by BOTH email and number, and our
     *  number never registers on iMessage (Mac-class validation data), so it isn't in nativeHandles
     *  — leaving us counted as a member of our own group and addressed on every send. */
    private val selfHandles: Set<String> by lazy {
        buildSet {
            runCatching {
                val arr = json(ImessageNative.nativeHandles()).optJSONArray("handles")
                if (arr != null) for (i in 0 until arr.length()) add(cleanHandle(arr.getString(i)).lowercase())
            }
            addAll(selfNumbers())
        }
    }

    /** Last-10-digit key for a phone number, so formatting/country-code differences collapse. */
    private fun numKey(addr: String): String = addr.filter { it.isDigit() }.takeLast(10)

    /** This device's own numbers, in every form a handle might take, for [selfHandles]. */
    private fun selfNumbers(): Set<String> {
        val raw = buildSet {
            runCatching {
                context.getSystemService(android.telephony.TelephonyManager::class.java)
                    ?.line1Number?.let { add(it) }
            }
            runCatching {
                @Suppress("MissingPermission")
                context.getSystemService(android.telephony.SubscriptionManager::class.java)
                    ?.activeSubscriptionInfoList?.forEach { info -> info.number?.let { add(it) } }
            }
        }
        return buildSet {
            for (n in raw) {
                val key = numKey(n)
                if (key.length < 10) continue
                add(cleanHandle(imessageHandle(key)).lowercase())
            }
        }
    }

    /** True if [handle] is one of ours — matched on the last 10 digits for numbers, so a
     *  "+1555…" participant still matches a "555…" line1Number. */
    private fun isSelfHandle(handle: String): Boolean {
        val clean = cleanHandle(handle).lowercase()
        if (clean in selfHandles) return true
        if (clean.contains("@")) return false // an email with digits in it is not a phone number
        val key = numKey(clean)
        return key.length == 10 && selfHandles.any { numKey(it) == key }
    }

    /** Recipient list for a send. A group thread (externalId is a ";"-joined participant list) sends
     *  to every member except us; a 1:1 sends to the single handle. rustpush keys the group by its
     *  participant set, so addressing all members continues the same iMessage group. */
    private fun participantsJson(convo: ConversationEntity, shareProfile: Boolean = false): String {
        val isGroup = convo.externalId.contains(";")
        val handles = recipientHandles(convo)
        val list = JSONArray().apply { handles.forEach { put(it) } }
        // A named group is matched on its id, not its member list. Send both back, or the message
        // opens a brand-new unnamed group on everyone else's device instead of joining this one.
        val groupId = convo.groupId?.takeIf { it.isNotBlank() }?.takeIf { isGroup }
        val groupName = convo.groupName?.takeIf { it.isNotBlank() }?.takeIf { isGroup }
        if (groupId == null && groupName == null && !shareProfile) return list.toString()
        return JSONObject().apply {
            put("participants", list)
            if (groupName != null) put("cv_name", groupName)
            if (groupId != null) put("sender_guid", groupId)
            if (shareProfile) put("share_profile", true)
        }.toString()
    }

    private fun recipientHandles(convo: ConversationEntity): List<String> {
        val isGroup = convo.externalId.contains(";")
        val handles = if (isGroup) {
            convo.externalId.split(";").map { it.trim() }.filter { it.isNotEmpty() }
                .map { imessageHandle(it) }
                .filterNot { isSelfHandle(it) }
                .ifEmpty { convo.externalId.split(";").filter { it.isNotBlank() }.map { imessageHandle(it.trim()) } }
        } else listOf(imessageHandle(convo.address))
        return handles.distinct()
    }

    // ---- Name and Photo sharing ---------------------------------------------------------------
    // The iPhone on this Apple ID owns the profile (it lives in iCloud); we only learn its keys —
    // the iPhone syncs them to its other devices — and attach them to outgoing messages, which is
    // all "Share Name and Photo" is on the wire. Shared with everyone, once per person per profile
    // version. We never write the profile, so nothing here can clobber the iPhone's.

    /** The account's profile keys (native JSON form), or null if the iPhone hasn't sent them yet. */
    private fun storedProfile(): JSONObject? =
        prefs.getString(KEY_MY_PROFILE, null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** Recipients of [convo] who haven't been sent the current profile, or empty if there's none. */
    private fun profileRecipients(convo: ConversationEntity): List<String> {
        val record = storedProfile()?.optString("record")?.ifBlank { null } ?: return emptyList()
        val shared = prefs.getStringSet(KEY_PROFILE_SHARED, emptySet()).orEmpty()
        return recipientHandles(convo).filter { "$record|${it.lowercase()}" !in shared }
    }

    private fun markProfileShared(handles: List<String>) {
        val record = storedProfile()?.optString("record")?.ifBlank { null } ?: return
        if (handles.isEmpty()) return
        val shared = prefs.getStringSet(KEY_PROFILE_SHARED, emptySet()).orEmpty()
            .filter { it.startsWith("$record|") }.toMutableSet() // drop entries for old versions
        handles.forEach { shared += "$record|${it.lowercase()}" }
        prefs.edit().putStringSet(KEY_PROFILE_SHARED, shared).apply()
    }

    /** Accept profile keys only from our own account (the iPhone): anyone else's would make us
     *  hand out a stranger's name and photo as ours. */
    private fun onProfileKeys(sender: String, profile: JSONObject?, how: String) {
        if (!isSelfHandle(sender)) return
        val current = storedProfile()
        when {
            profile == null && how == "update" -> {
                Log.i(TAG, "iPhone deleted the Name and Photo profile")
                prefs.edit().remove(KEY_MY_PROFILE).apply()
            }
            profile == null -> return
            current?.optString("record") == profile.optString("record") &&
                current.optString("key") == profile.optString("key") -> return
            else -> {
                Log.i(TAG, "learned Name and Photo keys ($how)")
                prefs.edit().putString(KEY_MY_PROFILE, profile.toString()).apply()
            }
        }
        runCatching { ImessageNative.nativeSetProfile(prefs.getString(KEY_MY_PROFILE, null) ?: "") }
    }

    /** Hand the stored profile to native; if we have none, ask the iPhone for it. */
    private fun loadProfile() {
        val stored = prefs.getString(KEY_MY_PROFILE, null)
        if (stored != null) {
            runCatching { ImessageNative.nativeSetProfile(stored) }
        } else {
            val ok = runCatching { json(ImessageNative.nativeRequestProfile()).optBoolean("ok") }.getOrDefault(false)
            Log.i(TAG, "requested Name and Photo keys from own devices ok=$ok")
        }
    }

    /** Canonical key for an iMessage group: each member normalized to a tel:/mailto: handle, our own
     *  handles removed, lowercased, de-duped and sorted, joined by ";". Applied to both the native
     *  chat string on receive and a group we create, so the two map to the same thread regardless of
     *  the order/format Apple sends. */
    private fun canonicalGroupKey(chat: String): String =
        chat.split(";").map { it.trim() }.filter { it.isNotEmpty() }
            .map { imessageHandle(it).lowercase() }
            .filterNot { isSelfHandle(it) }
            .distinct().sorted().joinToString(";")

    /** Thrown by [startGroup] when the group can't be iMessage — someone isn't on iMessage, or
     *  iMessage itself is unavailable — so the caller should make a group MMS instead. Any other
     *  failure means "couldn't tell", which shouldn't silently turn into MMS. */
    class NotImessageGroup(message: String) : Exception(message)

    /** Start (or reopen) an iMessage group with [addresses]. Fails with [NotImessageGroup] unless
     *  every member is reachable on iMessage, so the caller can fall back to a group MMS. */
    suspend fun startGroup(addresses: List<String>): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val handles = addresses.map { imessageHandle(it) }.distinct()
            require(handles.size >= 2) { "a group needs at least two people" }
            // canReach() answers false for "iMessage is still connecting", "the lookup hiccuped" and
            // a stale cached miss alike — any of which used to drop the whole group to MMS. Wait for
            // the connection, ask Apple fresh, and retry lookups that error before deciding.
            if (_status.value is TransportStatus.NeedsSetup || _status.value is TransportStatus.Planned) {
                throw NotImessageGroup("iMessage isn't set up")
            }
            withTimeoutOrNull(15_000) { _status.first { it is TransportStatus.Ready } }
                ?: throw NotImessageGroup("iMessage isn't connected")
            for (h in handles) {
                when (lookupReach(h)) {
                    true -> Unit
                    false -> throw NotImessageGroup("${cleanHandle(h)} isn't on iMessage")
                    // Apple didn't answer: don't guess. Silently making an MMS group out of a group
                    // of iPhone users is the bug this replaces; let the user retry instead.
                    null -> error("Couldn't check ${cleanHandle(h)} on iMessage — try again")
                }
            }
            val key = canonicalGroupKey(handles.joinToString(";"))
            require(key.contains(";")) { "need at least two other members" }
            repo.upsertConversation(
                transportId = id, externalId = key, address = key,
                title = groupTitleFor(key), category = InboxCategory.PRIMARY,
            ).id
        }
    }

    /** A group's display title from its members' names (we're excluded), e.g. "Alice, Bob +2". */
    private fun groupTitleFor(chat: String): String {
        val members = chat.split(";").map { it.trim() }
            .filter { it.isNotEmpty() && !isSelfHandle(it) }
        val names = members.map { resolveContact(it).first ?: cleanHandle(it) }
        return when {
            names.isEmpty() -> "Group"
            names.size <= 3 -> names.joinToString(", ")
            else -> names.take(2).joinToString(", ") + " +${names.size - 2}"
        }
    }

    /**
     * Normalize a conversation address to an iMessage IDS handle ("tel:+E164" or "mailto:addr").
     * SMS-owned threads store a bare number like "3147240320"; iMessage's IDS lookup and send both
     * need the "tel:+1…" URI form, so the router's reachability check and the actual send only work
     * once it's normalized. Handles already in URI form pass through unchanged.
     */
    private fun imessageHandle(address: String): String {
        val a = address.trim()
        if (a.startsWith("mailto:") || a.startsWith("tel:")) return a
        if (a.contains("@")) return "mailto:$a"
        val digits = a.filter { it.isDigit() || it == '+' }
        val e164 = when {
            digits.startsWith("+") -> digits
            digits.length == 10 -> "+1$digits"
            digits.length == 11 && digits.startsWith("1") -> "+$digits"
            else -> "+$digits"
        }
        return "tel:$e164"
    }

    /**
     * When an iMessage send fails on a phone-number (SMS-owned) thread, the recipient may have left
     * iMessage (e.g. switched to Android). Drop the stale "reachable" cache so the router re-checks
     * capability, and if this thread can fall back to SMS, remove the failed blue bubble and return
     * the SMS transport for the caller to resend green. Returns null when there's no SMS fallback,
     * in which case the caller should mark the message FAILED.
     */
    private suspend fun smsFallback(
        conversation: ConversationEntity, rowId: Long, guid: String,
    ): MessageTransport? {
        // Mark unreachable so the router sends SMS directly next time instead of retrying a failing
        // iMessage on every message. Cleared on restart, which re-checks capability with Apple.
        reachCache[imessageHandle(conversation.address)] = false
        if (conversation.transportId != com.sidephone.aviary.transport.sms.SmsTransport.ID) return null
        val sms = (context as? com.sidephone.aviary.RelayApp)?.smsTransport ?: return null
        repo.deleteMessage(rowId)
        seenGuids.remove(guid)
        return sms
    }

    override suspend fun sendReaction(
        conversation: ConversationEntity, message: MessageEntity, emoji: String, add: Boolean,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val guid = message.externalId
            ?: return@withContext Result.failure(IllegalStateException("message not sent yet"))
        val res = json(ImessageNative.nativeSendReaction(
            participantsJson(conversation), guid, message.body, emoji, add,
        ))
        if (res.optBoolean("ok")) {
            // Show our own tapback immediately.
            repo.applyReaction(id, guid, "me", if (add) emoji else null, remove = !add)
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException(res.optString("error", "reaction failed")))
        }
    }

    override suspend fun sendTyping(conversation: ConversationEntity, isTyping: Boolean) {
        withContext(Dispatchers.IO) {
            runCatching { ImessageNative.nativeSendTyping(participantsJson(conversation), isTyping) }
        }
    }

    override suspend fun markConversationRead(conversation: ConversationEntity) {
        withContext(Dispatchers.IO) {
            val guid = repo.latestIncomingExternalId(conversation.id) ?: return@withContext
            runCatching { ImessageNative.nativeSendRead(participantsJson(conversation), guid) }
        }
    }

    override val supportsEditing: Boolean get() = true
    override val supportsUnsend: Boolean get() = true

    override suspend fun editMessage(
        conversation: ConversationEntity, message: MessageEntity, newBody: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val guid = message.externalId
            ?: return@withContext Result.failure(IllegalStateException("message not sent yet"))
        val res = json(ImessageNative.nativeSendEdit(participantsJson(conversation), guid, newBody))
        if (res.optBoolean("ok")) {
            repo.editMessageByExternal(id, guid, newBody)
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException(res.optString("error", "edit failed")))
        }
    }

    override suspend fun unsendMessage(
        conversation: ConversationEntity, message: MessageEntity,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val guid = message.externalId
            ?: return@withContext Result.failure(IllegalStateException("message not sent yet"))
        val res = json(ImessageNative.nativeSendUnsend(participantsJson(conversation), guid))
        if (res.optBoolean("ok")) {
            repo.deleteMessageByExternal(id, guid)
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException(res.optString("error", "unsend failed")))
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
    ): Result<Unit> = withContext(Dispatchers.IO) {
        // The recipient's iPhone renders inline off the UTI + filename extension, so resolve a real
        // MIME (sniff bytes if the picker gave a generic one) and give it a proper name.
        val localFile: java.io.File
        val mime: String
        try {
            val header = file.inputStream().use { com.sidephone.aviary.data.AttachmentStreams.prefix(it, 32) }
            mime = com.sidephone.aviary.data.MediaSniff.resolveMime(contentType, header)
            localFile = mediaStore.importFile(file, mime)
        } catch (e: Exception) { return@withContext Result.failure(e) }
        val sendName = com.sidephone.aviary.data.MediaSniff.fileName(mime, fileName)
        val guid = java.util.UUID.randomUUID().toString().uppercase()
        seenGuids.add(guid) // echoes back on our own devices; don't re-insert
        // Optimistic: keep a local copy so the bubble renders immediately.
        val localPath = localFile.absolutePath
        val rowId = repo.recordMessage(
            MessageEntity(
                conversationId = conversation.id,
                transportId = id,
                externalId = guid,
                sender = "me",
                body = caption,
                timestamp = System.currentTimeMillis(),
                outgoing = true,
                status = MessageStatus.PENDING,
                mediaPath = localPath,
                mediaType = mime,
            ),
            expectedConversation = conversation,
        )
        try {
            val shareTo = profileRecipients(conversation)
            val res = json(ImessageNative.nativeSendMedia(
                participantsJson(conversation, shareProfile = shareTo.isNotEmpty()), localPath, mime,
                sendName, caption, guid,
            ))
            if (res.optBoolean("ok")) {
                markProfileShared(shareTo)
                repo.upgradeFromPending(rowId, MessageStatus.SENT)
                Result.success(Unit)
            } else {
                smsFallback(conversation, rowId, guid)
                    ?.sendMediaFile(conversation, localFile, contentType, fileName, caption)
                    ?: run {
                        repo.setMessageStatus(rowId, MessageStatus.FAILED)
                        Result.failure(Exception(res.optString("error", "send failed")))
                    }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "sendMedia: threw", e)
            repo.setMessageStatus(rowId, MessageStatus.FAILED)
            Result.failure(e)
        }
    }

    override suspend fun resend(
        conversation: ConversationEntity, message: MessageEntity,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        repo.setMessageStatus(message.id, MessageStatus.PENDING)
        // Reuse the row's guid so a delivery receipt still matches it (it never delivered before).
        val guid = message.externalId
            ?: java.util.UUID.randomUUID().toString().uppercase().also { seenGuids.add(it) }
        val res = if (message.mediaPath != null) {
            val file = java.io.File(message.mediaPath)
            try {
                val header = file.inputStream().use { com.sidephone.aviary.data.AttachmentStreams.prefix(it, 32) }
                val mime = com.sidephone.aviary.data.MediaSniff.resolveMime(message.mediaType, header)
                val sendName = com.sidephone.aviary.data.MediaSniff.fileName(mime, null)
                json(ImessageNative.nativeSendMedia(
                    participantsJson(conversation), file.absolutePath, mime, sendName, message.body, guid,
                ))
            } catch (e: Exception) {
                repo.setMessageStatus(message.id, MessageStatus.FAILED)
                return@withContext Result.failure(e)
            }
        } else {
            json(ImessageNative.nativeSendText(
                participantsJson(conversation), message.body, message.replyToExternalId ?: "", guid,
            ))
        }
        if (res.optBoolean("ok")) {
            repo.setSentResult(message.id, guid, MessageStatus.SENT)
            Result.success(Unit)
        } else {
            repo.setMessageStatus(message.id, MessageStatus.FAILED)
            Result.failure(Exception(res.optString("error", "send failed")))
        }
    }

    private fun onRegistered() {
        // Remember we completed setup, so future launches reuse the saved certificate instead of
        // re-activating (see start()).
        if (!prefs.getBoolean(KEY_REGISTERED, false)) {
            prefs.edit().putBoolean(KEY_REGISTERED, true).apply()
        }
        _setup.value = SetupState.Ready
        _status.value = TransportStatus.Ready
        startPolling()
    }

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch(Dispatchers.IO) {
            // One-time cleanup: collapse duplicate threads that resolve to the same contact
            // (e.g. a person reached by both email and phone) into a single contact-keyed thread.
            runCatching { mergeDuplicateContactThreads() }
                .onFailure { Log.w(TAG, "merge duplicates failed", it) }
            // Also collapse SMS↔iMessage duplicates for the same number into one thread.
            runCatching { repo.mergePhoneDuplicates() }
                .onFailure { Log.w(TAG, "merge phone duplicates failed", it) }
            // Repair rows that earlier builds tagged with the literal string "null" (which made
            // every text message show a bogus "Attachment" label).
            runCatching { repo.repairLiteralNulls(id) }
                .onFailure { Log.w(TAG, "repair literal nulls failed", it) }
            // Clean the leftover object-replacement glyph from old attachment captions.
            runCatching { repo.stripPlaceholderChars() }
                .onFailure { Log.w(TAG, "strip placeholder chars failed", it) }
            // One-time: prove the emulated validation-data path still works. It is only
            // exercised at registration, so a regression there would otherwise stay hidden
            // until a re-register failed. Runs once per install, then never again.
            if (!prefs.getBoolean(KEY_NAC_CHECKED, false)) {
                runCatching {
                    val ok = json(ImessageNative.nativeTestNac()).optBoolean("ok")
                    Log.i(TAG, "nativeTestNac ok=$ok")
                }.onFailure { Log.e(TAG, "nac self-test", it) }
                prefs.edit().putBoolean(KEY_NAC_CHECKED, true).apply()
            }
            // One-time repair: drop the contact photo earlier builds saved as a group thread's
            // avatar (it was the first participant's face, and the store is write-once).
            runCatching { dropGroupMemberAvatars() }
                .onFailure { Log.w(TAG, "drop group avatars failed", it) }
            // Fill in names/photos for contacts saved after a thread was created, and keep them
            // in sync as the address book changes.
            runCatching { refreshContacts() }.onFailure { Log.w(TAG, "refresh contacts failed", it) }
            registerContactsObserver()
            runCatching { loadProfile() }.onFailure { Log.w(TAG, "load profile failed", it) }
            var pollState = ImessagePollState()
            while (isActive) {
                val startedNanos = System.nanoTime()
                val outcome = try {
                    val res = json(ImessageNative.nativePoll(ImessagePollPolicy.POLL_TIMEOUT_MS))
                    if (res.optBoolean("ok")) {
                        if (!res.optBoolean("empty", true)) {
                            handleIncoming(res)
                            ImessagePollResult.Message
                        } else {
                            val elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000L
                            ImessagePollResult.Empty(elapsedMs)
                        }
                    } else {
                        Log.w(TAG, "poll error: ${res.optString("error")}")
                        ImessagePollResult.Failure
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.e(TAG, "poll loop", t)
                    ImessagePollResult.Failure
                }
                val (waitMs, nextState) = ImessagePollPolicy.nextStep(outcome, pollState)
                pollState = nextState
                if (waitMs > 0L) delay(waitMs)
            }
        }
    }

    private suspend fun handleIncoming(msg: JSONObject) {
        // Our Name and Photo keys, synced from the iPhone (alone, or riding on its sent message).
        if (msg.optBoolean("profile_update", false)) {
            onProfileKeys(msg.optString("sender"), msg.optJSONObject("profile"), msg.optString("how"))
            return
        }
        if (msg.optBoolean("from_me", false)) {
            msg.optJSONObject("profile")?.let { onProfileKeys(msg.optString("sender"), it, "embedded") }
        }
        // Message edited or unsent by the other party.
        if (msg.optBoolean("edit", false)) {
            val target = msg.optString("target").ifBlank { return }
            repo.editMessageByExternal(id, target, msg.optString("text"))
            return
        }
        if (msg.optBoolean("unsend", false)) {
            val target = msg.optString("target").ifBlank { return }
            repo.deleteMessageByExternal(id, target)
            return
        }
        // Typing indicator from the other party.
        if (msg.has("typing")) {
            val chat = msg.optString("chat").ifBlank { return }
            val address = chat.substringBefore(";")
            // Groups key by the CANONICAL participant set, exactly as handleIncoming does — the raw
            // chat string isn't lowercased or self-filtered, so it matched no thread.
            val convoKey = if (chat.contains(";")) canonicalGroupKey(chat)
                else (resolveContact(address).third?.let { "imc:$it" } ?: chat)
            repo.conversationByExternal(id, convoKey)?.let { c ->
                (context.applicationContext as? com.sidephone.aviary.RelayApp)
                    ?.typing?.set(c.id, msg.optBoolean("typing"))
            }
            return
        }
        // Delivery/read receipt. For OUR sent messages this updates the bubble's status; a
        // "read" receipt whose guid is an INCOMING message means we read that thread on another
        // Apple device — so clear its notification + unread here too (read-sync across devices).
        val receipt = msg.optString("receipt")
        if (receipt.isNotBlank()) {
            val guid = msg.optString("guid").ifBlank { return }
            if (receipt == "read") {
                val m = repo.messageByExternal(id, guid)
                if (m != null && !m.outgoing) {
                    repo.markRead(m.conversationId)
                    com.sidephone.aviary.data.Notifier.cancel(context, m.conversationId)
                    return
                }
            }
            // Forward-only so a late Delivered never overwrites a Read (label was flickery before).
            repo.advanceStatusByExternal(
                id, guid,
                if (receipt == "read") MessageStatus.READ else MessageStatus.DELIVERED,
            )
            return
        }
        // Tapback/reaction on an existing message.
        if (msg.optBoolean("reaction", false)) {
            val target = msg.optString("target").ifBlank { return }
            val rawFrom = msg.optString("from")
            val from = rawFrom.let { if (it == "me") "me" else cleanHandle(it) }
            val emoji = msg.optString("emoji").ifBlank { null }
            val added = msg.optBoolean("enable", true)
            // What this person had on the message before, so a tapback Apple is merely
            // re-delivering (it caches and replays on every reconnect, and reactions carry no
            // guid to dedupe on) doesn't notify a second time.
            val had = repo.messageByExternal(id, target)?.reactions
                ?.let { runCatching { JSONObject(it).optString(from) }.getOrNull() }.orEmpty()
            repo.applyReaction(id, target, from, emoji = emoji, remove = !added)
            // A tapback someone put on one of OUR messages is worth a notification; our own,
            // removals, repeats, and tapbacks on other people's messages are not.
            if (added && from != "me" && emoji != null && had != emoji) {
                notifyReaction(target, rawFrom, emoji, msg.optLong("timestamp", 0L))
            }
            return
        }
        // A message you send to yourself (e.g. from your Mac) has no "other" participant, so the
        // native chat id is blank — fall back to the address so it lands in a self thread instead
        // of being dropped.
        val address = msg.optString("address").ifBlank { msg.optString("chat") }
        val chat = msg.optString("chat").ifBlank { address }.ifBlank { return }
        val fromMe = msg.optBoolean("from_me", false)
        val sender = msg.optString("sender")
        val text = msg.optString("text", "")
        val guid = msg.optString("guid").ifBlank { null }
        // A named group carries its display name ("n") and its group id ("gid") on every message.
        val cvName = msg.optStringOrNull("cv_name")
        val incomingGroupId = msg.optStringOrNull("sender_guid")
        if (guid != null && !seenGuids.add(guid)) return // already handled this session
        // Use the actual iMessage send time (Unix ms) so ordering is chronological.
        val timestamp = msg.optLong("timestamp", 0L).let { if (it > 0) it else System.currentTimeMillis() }

        val (name, photo, contactId) = resolveContact(address)
        val desiredTitle = name ?: cleanHandle(address)
        // A group chat is keyed by its canonical participant set (so a group we created and Apple's
        // echo of it map to one thread). 1:1 chats key by the resolved contact so a person reached
        // by both email and phone stays a single thread; else the raw chat id.
        val groupKey = if (chat.contains(";")) canonicalGroupKey(chat).takeIf { it.contains(";") } else null
        val convoKey = groupKey ?: if (contactId != null) "imc:$contactId" else chat
        // When this chat now resolves to a saved contact, fold any pre-existing raw-handle thread
        // (created before the contact was saved, keyed by "mailto:"/"tel:") into the contact-keyed
        // thread. Without this, once a contact becomes resolvable, new messages fork into a second
        // thread while the old one stays behind. The one-shot launch merge races live ingest, so we
        // reconcile here at message time too.
        if (contactId != null && !chat.contains(";") && convoKey != chat) {
            val raw = repo.conversationByExternal(id, chat)
            if (raw != null) {
                val existing = repo.conversationByExternal(id, convoKey)
                if (existing == null) {
                    Log.i(TAG, "rekey raw thread ${raw.id}")
                    repo.setConversationExternalId(raw.id, convoKey)
                } else if (existing.id != raw.id) {
                    Log.i(TAG, "fold raw thread ${raw.id} into ${existing.id}")
                    repo.mergeConversations(existing.id, raw.id)
                }
            }
        }
        // Prefer this message's NATURAL iMessage thread if it already exists; only when it doesn't
        // yet do we fold into an existing SMS thread for the same number (the "SMS thread converts
        // to iMessage" case). This avoids diverting an active iMessage thread onto a stray SMS one.
        // Prefer the thread carrying this group's id: the member list changes when someone is
        // added or removed, but the id doesn't, so keying off it alone keeps one thread. If a
        // participant-keyed thread for the new member set already exists (created before we knew
        // the id), fold it in rather than leaving two.
        val byGroupId = if (groupKey != null && incomingGroupId != null)
            repo.conversationByGroupId(id, incomingGroupId) else null
        val natural = if (byGroupId != null) {
            val byKey = repo.conversationByExternal(id, convoKey)
            if (byKey != null && byKey.id != byGroupId.id) {
                Log.i(TAG, "fold group thread ${byKey.id} into ${byGroupId.id}")
                repo.mergeConversations(byGroupId.id, byKey.id)
            }
            if (byGroupId.externalId != convoKey) {
                Log.i(TAG, "group ${byGroupId.id} membership changed")
                repo.setConversationExternalId(byGroupId.id, convoKey)
            }
            repo.getConversation(byGroupId.id) ?: byGroupId
        } else repo.conversationByExternal(id, convoKey)
        // Fold this iMessage into an existing SMS thread for the same person so we keep ONE thread.
        // A phone-handle iMessage matches by its own number; an EMAIL-handle iMessage (which has no
        // number to match) folds via the resolved contact's phone numbers. Survivor is the SMS
        // thread, matching how the app already unifies same-number SMS/iMessage.
        val folded = if (natural == null && !chat.contains(";")) {
            when {
                address.startsWith("tel:") ->
                    repo.conversationForPhone(cleanHandle(address))?.takeIf { it.transportId != id }
                contactId != null ->
                    contactPhones(contactId).firstNotNullOfOrNull { ph ->
                        val sms = repo.conversationForPhone(ph)?.takeIf { it.transportId != id }
                        // Fold an email-based iMessage into the phone thread ONLY when that number is
                        // itself iMessage-capable (same blue channel, one person one thread). If the
                        // number is SMS-only — e.g. the contact moved to Android — the email iMessage
                        // is a genuinely different channel and keeps its own thread.
                        if (sms != null && canReach(ph)) sms else null
                    }
                else -> null
            }
        } else null
        // A group thread is titled + addressed by its whole participant list, not the last sender.
        val convoTitle = if (groupKey != null) groupTitleFor(groupKey) else desiredTitle
        val convoAddress = groupKey ?: address
        val convo = natural ?: folded ?: repo.upsertConversation(
            transportId = id,
            externalId = convoKey,
            address = convoAddress,
            title = convoTitle,
            category = InboxCategory.PRIMARY,
        )
        // Reconcile the title (upgrades old "mailto:" titles / repairs a group mis-titled after a
        // sender), but don't clobber a good SMS-thread title we've folded into.
        if (groupKey != null) {
            if (incomingGroupId != null && convo.groupId != incomingGroupId) {
                repo.setGroupId(convo.id, incomingGroupId)
            }
            // Apple's own name for the group wins when it sends one. An unnamed group sends no
            // name, which leaves any name typed here in place rather than clearing it.
            if (cvName != null && cvName != convo.groupName) {
                repo.setGroupName(convo.id, cvName)
            }
            // The member-list title is only a fallback, used until the group has a real name.
            val named = cvName ?: convo.groupName
            if (named.isNullOrBlank() && convo.title != convoTitle) {
                repo.setConversationTitle(convo.id, convoTitle)
            }
            if (convo.address != groupKey) repo.setConversationAddress(convo.id, groupKey)
        } else if (folded == null && convo.title != desiredTitle) {
            repo.setConversationTitle(convo.id, desiredTitle)
        }
        val avatarKey = convo.externalId
        // Only a 1:1 thread takes the contact's photo. `photo` belongs to the FIRST participant, so
        // saving it on a group made the whole group wear one member's face (and it stuck, because
        // the store is write-once).
        if (groupKey == null && photo != null && !avatarStore.has(avatarKey)) {
            avatarStore.save(avatarKey, photo)
        }
        // Repair: an earlier build's phone-number merge moved group messages into a member's 1:1
        // thread. Apple re-delivers cached messages on each reconnect, so when one comes back and
        // we find its row sitting somewhere else, move it home. recordMessage below then no-ops on
        // the duplicate, so nothing is counted or notified twice.
        if (groupKey != null && guid != null && repo.relocateMessage(id, guid, convo.id)) {
            Log.i(TAG, "relocated message into group thread ${convo.id}")
        }
        val replyTo = msg.optStringOrNull("reply_to")
        val replyPreview = replyTo?.let { repo.bodyForExternal(id, it) }
        // Attachment downloaded by the native poll (MMCS), if any.
        val mediaPath = msg.optStringOrNull("media_path")
        // Voice messages are Apple CAF files; native often reports them with a blank or generic
        // type, which would render as a plain "Attachment". Tag them as audio so they play.
        val mediaMime = msg.optStringOrNull("media_mime").let { m ->
            if (mediaPath != null && m?.startsWith("audio/") != true && m?.startsWith("image/") != true &&
                m?.startsWith("video/") != true && com.sidephone.aviary.data.CafAudio.isCaf(java.io.File(mediaPath))
            ) "audio/x-caf" else m
        }
        val stored = repo.recordMessageWithConversation(
            MessageEntity(
                conversationId = convo.id,
                transportId = id,
                externalId = guid,
                sender = if (fromMe) "me" else cleanHandle(sender),
                body = text,
                timestamp = timestamp,
                outgoing = fromMe,
                status = if (fromMe) MessageStatus.SENT else MessageStatus.RECEIVED,
                replyToExternalId = replyTo,
                replyToPreview = replyPreview,
                mediaPath = mediaPath,
                mediaType = mediaMime,
            ),
            expectedConversation = convo,
        )
        if (stored is com.sidephone.aviary.data.RecordMessageOutcome.Inserted && !fromMe) {
            val targetConvo = stored.conversation
            val isGroup = groupKey != null
            val mentioned = msg.optBoolean("mentioned", false)
            // Secondary groups notify only when you're @mentioned; secondary 1:1 threads still
            // notify for every message; primary always notifies.
            val muted = targetConvo.shouldSilenceNotification(isGroup = isGroup, aimedAtMe = mentioned)
            val senderName = if (isGroup) (resolveContact(sender).first ?: cleanHandle(sender)) else desiredTitle
            // Cache the member's name so the group bubble labels them by name, not a raw handle.
            if (isGroup) resolveContact(sender).first?.let {
                (context as? com.sidephone.aviary.RelayApp)?.contactNames?.put(cleanHandle(sender), it)
            }
            com.sidephone.aviary.data.Notifier.post(
                context, targetConvo.id,
                sender = senderName,
                body = text.ifBlank { "📎 Attachment" },
                avatarPath = avatarStore.path(avatarKey),
                timestamp = timestamp,
                isGroup = isGroup,
                groupTitle = (cvName ?: targetConvo.groupName)?.takeIf { it.isNotBlank() } ?: targetConvo.title,
                muted = muted,
            )
        }
    }

    /** Notify about a tapback, but only when it landed on a message we sent. */
    private suspend fun notifyReaction(
        targetGuid: String, fromHandle: String, emoji: String, timestamp: Long,
    ) {
        val target = repo.messageByExternal(id, targetGuid) ?: return
        if (!target.outgoing) return
        val convo = repo.getConversation(target.conversationId) ?: return
        val isGroup = convo.externalId.contains(";")
        com.sidephone.aviary.data.Notifier.postReaction(
            context, convo.id,
            reactor = resolveContact(fromHandle).first ?: cleanHandle(fromHandle),
            emoji = emoji,
            targetPreview = target.body.ifBlank {
                com.sidephone.aviary.data.mediaLabel(target.mediaType)
            },
            avatarPath = avatarStore.path(convo.externalId),
            timestamp = if (timestamp > 0) timestamp else System.currentTimeMillis(),
            isGroup = isGroup,
            groupTitle = convo.groupName?.takeIf { it.isNotBlank() } ?: convo.title,
            muted = convo.shouldSilenceNotification(isGroup = isGroup, silenceSecondaryDirect = true),
        )
    }

    /** Strip the iMessage handle scheme, e.g. "mailto:a@b.com" -> "a@b.com", "tel:+1..." -> "+1...". */
    private fun cleanHandle(h: String): String =
        h.removePrefix("mailto:").removePrefix("tel:")

    /** Normalize an email for matching: lowercase; for Gmail, drop dots and +tags in the local part. */
    private fun normalizeEmail(email: String): String {
        val e = email.trim().lowercase()
        val at = e.indexOf('@')
        if (at <= 0) return e
        var local = e.substring(0, at)
        val domain = e.substring(at + 1)
        local = local.substringBefore('+')
        if (domain == "gmail.com" || domain == "googlemail.com") local = local.replace(".", "")
        return "$local@$domain"
    }

    /**
     * Resolve an iMessage handle against the phone's contacts (by email or phone number),
     * returning (displayName, photoJpegBytes). Either may be null.
     */
    private fun resolveContact(handle: String): Triple<String?, ByteArray?, Long?> {
        if (context.checkSelfPermission(android.Manifest.permission.READ_CONTACTS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return Triple(null, null, null)
        val clean = cleanHandle(handle)
        val cr = context.contentResolver
        return runCatching {
            var name: String? = null
            var contactId: Long = -1

            if (clean.contains("@")) {
                // Fast path: the exact-match filter URI.
                val uri = android.net.Uri.withAppendedPath(
                    ContactsContract.CommonDataKinds.Email.CONTENT_FILTER_URI,
                    android.net.Uri.encode(clean),
                )
                cr.query(
                    uri,
                    arrayOf(
                        ContactsContract.CommonDataKinds.Email.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.Email.CONTACT_ID,
                    ),
                    null, null, null,
                )?.use { c -> if (c.moveToFirst()) { name = c.getString(0); contactId = c.getLong(1) } }
                // Fallback: scan the email table and compare normalized (case + Gmail dots/+tags).
                if (name == null) {
                    val target = normalizeEmail(clean)
                    cr.query(
                        ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                        arrayOf(
                            ContactsContract.CommonDataKinds.Email.ADDRESS,
                            ContactsContract.CommonDataKinds.Email.DISPLAY_NAME,
                            ContactsContract.CommonDataKinds.Email.CONTACT_ID,
                        ),
                        null, null, null,
                    )?.use { c ->
                        while (c.moveToNext()) {
                            val addr = c.getString(0) ?: continue
                            if (normalizeEmail(addr) == target) {
                                name = c.getString(1); contactId = c.getLong(2); break
                            }
                        }
                    }
                }
            } else {
                val uri = android.net.Uri.withAppendedPath(
                    ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                    android.net.Uri.encode(clean),
                )
                cr.query(
                    uri,
                    arrayOf(
                        ContactsContract.PhoneLookup.DISPLAY_NAME,
                        ContactsContract.PhoneLookup.CONTACT_ID,
                    ),
                    null, null, null,
                )?.use { c -> if (c.moveToFirst()) { name = c.getString(0); contactId = c.getLong(1) } }
            }

            // The email fallback scan doesn't join the contact's name, so fetch it directly.
            if (name.isNullOrBlank() && contactId >= 0) {
                val contactUri = android.content.ContentUris.withAppendedId(
                    ContactsContract.Contacts.CONTENT_URI, contactId
                )
                cr.query(
                    contactUri, arrayOf(ContactsContract.Contacts.DISPLAY_NAME), null, null, null
                )?.use { c -> if (c.moveToFirst()) name = c.getString(0) }
            }

            val photo = if (contactId >= 0) {
                val contactUri = android.content.ContentUris.withAppendedId(
                    android.provider.ContactsContract.Contacts.CONTENT_URI, contactId
                )
                android.provider.ContactsContract.Contacts
                    .openContactPhotoInputStream(cr, contactUri, true)
                    ?.use { it.readBytes() }
            } else null
            Triple(name, photo, if (contactId >= 0) contactId else null)
        }.getOrDefault(Triple(null, null, null))
    }

    /** All phone numbers on the given Android contact (used to fold an email-iMessage thread into
     *  the same person's SMS thread). Empty if contacts aren't readable. */
    private fun contactPhones(contactId: Long): List<String> {
        if (context.checkSelfPermission(android.Manifest.permission.READ_CONTACTS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return emptyList()
        return runCatching {
            val out = mutableListOf<String>()
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
                arrayOf(contactId.toString()), null,
            )?.use { c -> while (c.moveToNext()) c.getString(0)?.let { out.add(it) } }
            out
        }.getOrDefault(emptyList())
    }

    /**
     * Stable conversation key for a 1:1 iMessage chat: the resolved contact when the handle is
     * in the address book (so a person reached by both email and phone folds into ONE thread),
     * otherwise the raw handle. Group chats keep their participant-list key.
     */
    private fun conversationKey(chat: String, address: String): String {
        if (chat.contains(";")) return chat // group chat — leave as-is
        val contactId = resolveContact(address).third ?: return chat
        return "imc:$contactId"
    }

    /**
     * Fold existing duplicate iMessage threads for the same contact into one contact-keyed
     * thread. Handles the case where a person messaged from two handles (email + phone) before
     * contact-based keying existed. Idempotent: safe to run on every launch.
     */
    // Re-sync contact names/photos for iMessage threads whenever the address book changes, so a
    // contact saved after the thread was created stops showing as a bare number/handle.
    @Volatile private var contactsObserver: android.database.ContentObserver? = null
    private val contactsSyncLock = Any()
    private var contactsSyncJob: Job? = null

    /** Re-resolve each 1:1 iMessage thread against contacts: fill in a name saved after the thread
     *  was created, and cache the contact photo. Group chats keep their participant-list key. */
    private suspend fun refreshContacts() = withContext(Dispatchers.IO) {
        for (c in repo.conversationsForTransport(id)) {
            if (c.externalId.contains(";")) {
                // Group thread: repair a title/address left pointing at a single sender by older
                // builds, and refresh member names as contacts are saved. The member list lives in
                // the externalId, so we can fix it without waiting for the next message.
                val title = groupTitleFor(c.externalId)
                // Only the member-list fallback is refreshed; a named group keeps its name.
                if (c.groupName.isNullOrBlank() && c.title != title) repo.setConversationTitle(c.id, title)
                if (c.address != c.externalId) repo.setConversationAddress(c.id, c.externalId)
                // Cache every member's name so messages ALREADY in the thread label by name rather
                // than a raw handle — otherwise old bubbles stay numeric until that person writes.
                val names = (context as? com.sidephone.aviary.RelayApp)?.contactNames
                if (names != null) for (member in c.externalId.split(";")) {
                    val handle = member.trim()
                    if (handle.isEmpty()) continue
                    resolveContact(handle).first?.let { names.put(cleanHandle(handle), it) }
                }
                continue
            }
            val (name, photo, _) = resolveContact(c.address)
            if (name != null && name != c.title) repo.setConversationTitle(c.id, name)
            if (photo != null && !avatarStore.has(c.externalId)) avatarStore.save(c.externalId, photo)
        }
    }

    private fun registerContactsObserver() {
        if (contactsObserver != null) return
        val obs = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                synchronized(contactsSyncLock) {
                    contactsSyncJob?.cancel()
                    contactsSyncJob = scope.launch {
                        delay(CONTACTS_DEBOUNCE_MS)
                        runCatching { refreshContacts() }
                    }
                }
            }
        }
        runCatching {
            context.contentResolver.registerContentObserver(
                ContactsContract.Contacts.CONTENT_URI, true, obs,
            )
            contactsObserver = obs
        }
    }

    /** Clear avatars wrongly stored for group threads. A group's picture should be the group
     *  glyph, not whichever member happened to be first in the participant list. */
    private suspend fun dropGroupMemberAvatars() = withContext(Dispatchers.IO) {
        if (prefs.getBoolean(KEY_GROUP_AVATARS_FIXED, false)) return@withContext
        for (c in repo.conversationsForTransport(id)) {
            if (c.externalId.contains(";") && avatarStore.has(c.externalId)) {
                Log.i(TAG, "dropping member avatar on group thread ${c.id}")
                avatarStore.remove(c.externalId)
            }
        }
        prefs.edit().putBoolean(KEY_GROUP_AVATARS_FIXED, true).apply()
    }

    private suspend fun mergeDuplicateContactThreads() {
        val convos = repo.conversationsForTransport(id)
        val byKey = LinkedHashMap<String, MutableList<com.sidephone.aviary.data.ConversationEntity>>()
        for (c in convos) {
            val key = if (c.externalId.startsWith("imc:")) c.externalId
            else conversationKey(c.externalId, c.address)
            byKey.getOrPut(key) { mutableListOf() }.add(c)
        }
        for ((key, group) in byKey) {
            if (group.size == 1 && group[0].externalId == key) continue // nothing to do
            val target = group.firstOrNull { it.externalId == key }
                ?: group.maxByOrNull { it.lastMessageAt } ?: continue
            for (c in group) if (c.id != target.id) {
                Log.i(TAG, "merging convo ${c.id} into ${target.id}")
                repo.mergeConversations(target.id, c.id)
            }
            if (target.externalId != key) repo.setConversationExternalId(target.id, key)
        }
    }

    // ---- native init helper ------------------------------------------------

    private sealed class InitResult {
        data object Registered : InitResult()
        data object NotRegistered : InitResult()
        data class Error(val message: String) : InitResult()
    }

    private fun ensureInit(macConfig: String): InitResult {
        return try {
            val wasInitialized = initialized
            val libDir = ImessageNative.prepareLibDir(context)
            val configDir = ImessageNative.configDir(context)
            val res = json(ImessageNative.nativeInit(macConfig, libDir, configDir))
            initialized = res.optBoolean("ok")
            if (initialized && !wasInitialized) {
                try {
                    val ok = json(ImessageNative.nativeTestAnisette()).optBoolean("ok")
                    Log.i(TAG, "nativeTestAnisette ok=$ok")
                } catch (t: Throwable) { Log.e(TAG, "anisette test", t) }
            }
            when {
                !res.optBoolean("ok") -> InitResult.Error(res.optString("error"))
                res.optBoolean("registered") -> InitResult.Registered
                else -> InitResult.NotRegistered
            }
        } catch (t: Throwable) {
            Log.e(TAG, "nativeInit", t)
            InitResult.Error(t.message ?: "init failed")
        }
    }

    private fun fail(message: String): TransportStatus.Error {
        val s = TransportStatus.Error(message)
        _status.value = s
        _setup.value = SetupState.Failed(message)
        return s
    }

    private fun json(s: String): JSONObject = try {
        JSONObject(s)
    } catch (e: Exception) {
        JSONObject().put("ok", false).put("error", "bad native response: $s")
    }

    /**
     * optString returns the literal string "null" for a JSON null value (not "" and not null),
     * so use this to get a real null instead — otherwise every text message picks up a bogus
     * media_path/reply_to of "null".
     */
    private fun JSONObject.optStringOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).ifBlank { null }

    companion object {
        const val ID = "imessage"
        private const val TAG = "IMessageTransport"
        private const val CONTACTS_DEBOUNCE_MS = 3_000L
        private const val KEY_CONFIG = "mac_config"
        private const val KEY_CLEANED = "cleaned_keys_v3"
        private const val KEY_REGISTERED = "imessage_registered"
        private const val KEY_GROUP_AVATARS_FIXED = "group_avatars_fixed"
        private const val KEY_NAC_CHECKED = "nac_checked_v1"
        private const val KEY_MY_PROFILE = "name_photo_profile"
        private const val KEY_PROFILE_SHARED = "name_photo_shared"
    }
}

internal sealed class ImessagePollResult {
    data object Message : ImessagePollResult()
    data class Empty(val elapsedMs: Long) : ImessagePollResult()
    data object Failure : ImessagePollResult()
}

internal data class ImessagePollState(
    val consecutiveFaults: Int = 0,
    val consecutiveFastEmpties: Int = 0,
)

internal object ImessagePollPolicy {
    const val POLL_TIMEOUT_MS = 30_000L
    const val FAST_EMPTY_THRESHOLD_MS = 100L
    const val FAST_EMPTY_STREAK_LIMIT = 5
    const val INITIAL_BACKOFF_MS = 1_000L
    const val MAX_BACKOFF_MS = 60_000L

    /**
     * Decide delay and next poll state after one nativePoll() call.
     * Delivered messages and empty polls taking >= 100 ms reset both the fast-empty streak
     * and backoff with 0 ms delay.
     * Errors back off immediately (1 s -> 60 s).
     * Tight empty returns (< 100 ms, e.g. delivery/read receipts or ignored packets) pass with
     * 0 ms delay for the first 4 consecutive empties; starting on the 5th consecutive tight empty,
     * exponential backoff (1 s -> 60 s) engages to guard against a closed-channel spin.
     */
    fun nextStep(
        result: ImessagePollResult,
        state: ImessagePollState = ImessagePollState(),
    ): Pair<Long, ImessagePollState> = when (result) {
        ImessagePollResult.Message -> 0L to ImessagePollState()
        is ImessagePollResult.Empty -> {
            if (result.elapsedMs < FAST_EMPTY_THRESHOLD_MS) {
                val nextStreak = state.consecutiveFastEmpties + 1
                if (nextStreak < FAST_EMPTY_STREAK_LIMIT) {
                    0L to state.copy(consecutiveFastEmpties = nextStreak)
                } else {
                    backoffMs(state.consecutiveFaults) to ImessagePollState(
                        consecutiveFaults = state.consecutiveFaults + 1,
                        consecutiveFastEmpties = nextStreak,
                    )
                }
            } else {
                0L to ImessagePollState()
            }
        }
        ImessagePollResult.Failure -> backoffMs(state.consecutiveFaults) to ImessagePollState(
            consecutiveFaults = state.consecutiveFaults + 1,
            consecutiveFastEmpties = 0,
        )
    }

    fun backoffMs(consecutiveFaults: Int): Long {
        var delay = INITIAL_BACKOFF_MS
        repeat(consecutiveFaults.coerceIn(0, 10)) {
            delay = (delay * 2L).coerceAtMost(MAX_BACKOFF_MS)
        }
        return delay
    }
}
