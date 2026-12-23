package com.sidephone.aviary.transport.signal

import android.util.Base64
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.kem.KEMPublicKey
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.DecryptionErrorMessage
import org.signal.libsignal.protocol.message.PlaintextContent
import org.signal.libsignal.protocol.state.PreKeyBundle

/**
 * Sends Signal text messages (1:1 and group) as a linked device. Establishes a
 * session with each recipient device from their pre-key bundle, encrypts the
 * padded Content with libsignal, and posts the per-device ciphertexts. Also sends
 * a sync transcript to our own other devices so sent messages show on the phone.
 * Identified (non-sealed) send; group messages are fanned out per-member as 1:1
 * ciphertexts carrying the group context.
 */
class SignalSender(
    private val store: AviaryProtocolStore,
    private val account: SignalAccount,
    private val client: OkHttpClient,
    private val baseUrl: String = "https://chat.signal.org",
) {
    /** A message being replied to: its sent timestamp, author ACI, and a text snapshot. */
    data class Quote(val targetTimestamp: Long, val authorAci: String, val text: String)

    /** Send a 1:1 message with the given (already-recorded) timestamp. */
    fun sendDirect(
        recipientAci: String, body: String, ts: Long, quote: Quote? = null,
        mentions: List<Triple<Int, Int, String>> = emptyList(),
    ): Result<Unit> =
        runCatching {
            val dataMessage = dataMessage(body, ts, null, quote, mentions)
            sendContent(recipientAci, content(dataMessage), ts, null).getOrThrow()
            syncSent(dataMessage, ts, recipientAci)
        }

    /**
     * Edit an already-sent 1:1 message. Signal models an edit as a whole replacement DataMessage
     * carrying its OWN new timestamp, wrapped in an EditMessage that points at the original's
     * sent timestamp — the recipient swaps the body in place and marks the bubble edited.
     * Signal only accepts edits for about 24 hours after the original.
     */
    fun sendEditDirect(
        recipientAci: String, targetTimestamp: Long, body: String, ts: Long,
    ): Result<Unit> =
        runCatching {
            val edit = editMessage(targetTimestamp, dataMessage(body, ts, null))
            sendContent(recipientAci, contentEdit(edit), ts, null).getOrThrow()
            syncSentEdit(edit, ts, recipientAci)
        }

    /** Edit an already-sent group message, fanned out to every member. */
    fun sendEditGroup(
        masterKey: ByteArray, group: SignalGroups.Info, targetTimestamp: Long, body: String, ts: Long,
    ): Result<Unit> =
        runCatching {
            val groupContext = MiniProto.Writer().bytes(1, masterKey)
                .varint(2, group.revision.toLong()).toByteArray()
            val edit = editMessage(targetTimestamp, dataMessage(body, ts, groupContext))
            val padded = contentEdit(edit)
            sendGroupContent(masterKey, group, ts, "edit") { padded }
            syncSentEdit(edit, ts, null)
        }

    /** Retract (delete for everyone) an already-sent 1:1 message via DataMessage.delete (field 17). */
    fun sendDeleteDirect(
        recipientAci: String, targetTimestamp: Long, ts: Long,
    ): Result<Unit> =
        runCatching {
            val dm = deleteDataMessage(targetTimestamp, ts, null)
            sendContent(recipientAci, content(dm), ts, null).getOrThrow()
            syncSent(dm, ts, recipientAci)
        }

    /** Retract (delete for everyone) an already-sent group message via DataMessage.delete (field 17). */
    fun sendDeleteGroup(
        masterKey: ByteArray, group: SignalGroups.Info, targetTimestamp: Long, ts: Long,
    ): Result<Unit> =
        runCatching {
            val groupContext = MiniProto.Writer().bytes(1, masterKey)
                .varint(2, group.revision.toLong()).toByteArray()
            val dm = deleteDataMessage(targetTimestamp, ts, groupContext)
            val padded = content(dm)
            sendGroupContent(masterKey, group, ts, "delete") { padded }
            syncSent(dm, ts, null)
        }

    /** Announce a newly created GroupV2 to its members and our own linked devices. */
    fun sendGroupCreateNotice(
        masterKey: ByteArray, group: SignalGroups.Info, ts: Long,
    ): Result<Unit> =
        runCatching {
            val groupContext = MiniProto.Writer().bytes(1, masterKey)
                .varint(2, group.revision.toLong()).toByteArray()
            val dm = MiniProto.Writer()
                .also { w -> account.profileKey?.let { w.bytes(6, it) } }
                .varint(7, ts)
                .bytes(15, groupContext)
                .toByteArray()
            val padded = content(dm)
            sendGroupContent(masterKey, group, ts, "group-create") { padded }
            syncSent(dm, ts, null)
        }

    /** Send a group message to every member with the given timestamp. */
    fun sendGroup(
        masterKey: ByteArray, group: SignalGroups.Info, body: String, ts: Long, quote: Quote? = null,
        mentions: List<Triple<Int, Int, String>> = emptyList(),
    ): Result<Unit> =
        runCatching {
            val groupContext = MiniProto.Writer().bytes(1, masterKey)
                .varint(2, group.revision.toLong()).toByteArray()
            val dataMessage = dataMessage(body, ts, groupContext, quote, mentions)
            val padded = content(dataMessage)
            val delivered = sendGroupContent(masterKey, group, ts, "message") { padded }
            syncSent(MiniProto.bytesField(MiniProto.parse(unpad(delivered)), 1)!!, ts, null)
        }

    private fun sendGroupContent(
        masterKey: ByteArray, group: SignalGroups.Info, ts: Long, kind: String,
        makeContent: () -> ByteArray,
    ): ByteArray {
        val key = "group-send.$ts.$kind.${Base64.encodeToString(masterKey, Base64.NO_WRAP)}"
        return synchronized(store.groupSendLock(key)) {
            val state = store.groupDelivery(key) ?: GroupDelivery(
                makeContent(), group.memberAcis.filter { it != account.aci }.toSet(),
            ).also {
                check(it.recipients.isNotEmpty()) { "No group recipients" }
                store.saveGroupDelivery(key, it)
            }
            // Never send historical content to newly added members; stop retrying removed members.
            Log.i("SignalDelivery", "ts=$ts stage=group recipients=${state.recipients.size} accepted=${state.accepted.size} pending=${state.pending.size}")
            val groupId = "group:" + Base64.encodeToString(masterKey, Base64.NO_WRAP)
            state.deliver(group.memberAcis.toSet(), { store.saveGroupDelivery(key, it) }) { member, content ->
                sendContent(member, content, ts, null, groupId)
                    .onFailure { SignalDiagnostics.failure("group-recipient", ts, it) }
            }
            state.content
        }
    }

    /** Send a 1:1 message with a media attachment. */
    fun sendMediaDirect(
        recipientAci: String, media: java.io.File, contentType: String?, fileName: String?,
        caption: String, ts: Long,
    ): Result<Unit> = runCatching {
        signalInfo("SignalAttachments", "stage=send-media bytes=${media.length()} group=false")
        val pointer = SignalAttachments(client.newBuilder().readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(30, java.util.concurrent.TimeUnit.MINUTES).build()).upload(account.authToken(), media, contentType, fileName)
        val dm = mediaDataMessage(caption, ts, null, pointer)
        sendContent(recipientAci, content(dm), ts, null).getOrThrow()
        syncSent(dm, ts, recipientAci)
    }

    /** Send a group message with a media attachment. */
    fun sendMediaGroup(
        masterKey: ByteArray, group: SignalGroups.Info, media: java.io.File, contentType: String?,
        fileName: String?, caption: String, ts: Long,
    ): Result<Unit> = runCatching {
        // Upload runs inside the group-content builder, before any recipient HTTP call, and only
        // on the first attempt. A retry reuses the saved pointer, so there is no second upload.
        signalInfo("SignalAttachments", "stage=send-media bytes=${media.length()} group=true")
        var dataMessage: ByteArray? = null
        val deliveredContent = sendGroupContent(masterKey, group, ts, "message") {
            val pointer = SignalAttachments(client.newBuilder()
                .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
                .writeTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(30, java.util.concurrent.TimeUnit.MINUTES).build())
                .upload(account.authToken(), media, contentType, fileName)
            val groupContext = MiniProto.Writer().bytes(1, masterKey)
                .varint(2, group.revision.toLong()).toByteArray()
            val dm = mediaDataMessage(caption, ts, groupContext, pointer)
            dataMessage = dm
            content(dm)
        }
        // Retry uses the original attachment pointer and exact message content.
        val dm = dataMessage ?: MiniProto.bytesField(MiniProto.parse(unpad(deliveredContent)), 1)
            ?: error("Missing group media content")
        syncSent(dm, ts, null)
    }

    /** DataMessage carrying only a reaction (DataMessage.reaction = 16). */
    private fun reactionDataMessage(
        targetAuthorAci: String, targetTs: Long, emoji: String, remove: Boolean, ts: Long,
        groupContext: ByteArray?,
    ): ByteArray {
        // Same dual-field story as Quote: targetAuthorAci(4) is the string form and
        // targetAuthorAciBinary(6) the 16-byte one. Send both so any client version can
        // match the reaction to its target.
        val reactionW = MiniProto.Writer()
            .string(1, emoji)
            .varint(2, if (remove) 1 else 0)
            .string(4, targetAuthorAci)  // targetAuthorAci
            .varint(5, targetTs)         // targetSentTimestamp
        aciToBytes(targetAuthorAci)?.let { reactionW.bytes(6, it) }
        val reaction = reactionW.toByteArray()
        return MiniProto.Writer().varint(7, ts).bytes(16, reaction)
            .also { if (groupContext != null) it.bytes(15, groupContext) }
            .toByteArray()
    }

    /** React to a 1:1 message. */
    fun sendReactionDirect(
        recipientAci: String, targetAuthorAci: String, targetTs: Long,
        emoji: String, remove: Boolean, ts: Long,
    ): Result<Unit> = runCatching {
        val dm = reactionDataMessage(targetAuthorAci, targetTs, emoji, remove, ts, null)
        sendContent(recipientAci, content(dm), ts, null).getOrThrow()
        syncSent(dm, ts, recipientAci)
    }

    /** React to a group message (delivers to every member). */
    fun sendReactionGroup(
        masterKey: ByteArray, group: SignalGroups.Info, targetAuthorAci: String, targetTs: Long,
        emoji: String, remove: Boolean, ts: Long,
    ): Result<Unit> = runCatching {
        val groupContext = MiniProto.Writer().bytes(1, masterKey)
            .varint(2, group.revision.toLong()).toByteArray()
        val dm = reactionDataMessage(targetAuthorAci, targetTs, emoji, remove, ts, groupContext)
        val padded = content(dm)
        sendGroupContent(masterKey, group, ts, "reaction") { padded }
        syncSent(dm, ts, null)
    }

    /** Send READ receipts for [timestamps] to the sender. */
    fun sendReadReceipt(recipientAci: String, timestamps: List<Long>, ts: Long): Result<Unit> =
        runCatching {
            val receipt = MiniProto.Writer().varint(1, 1) // ReceiptMessage.type = READ
                .also { w -> timestamps.forEach { w.varint(2, it) } }
                .toByteArray()
            val padded = pad(MiniProto.Writer().bytes(5, receipt).toByteArray()) // Content.receiptMessage
            sendContent(recipientAci, padded, ts, null).getOrThrow()
        }

    /** Send a typing indicator (started/stopped) to [recipientAci]. */
    fun sendTyping(recipientAci: String, started: Boolean, ts: Long): Result<Unit> = runCatching {
        val typing = MiniProto.Writer().varint(1, ts)
            .varint(2, if (started) 0 else 1) // TypingMessage.action STARTED/STOPPED
            .toByteArray()
        val padded = pad(MiniProto.Writer().bytes(6, typing).toByteArray()) // Content.typingMessage
        sendContent(recipientAci, padded, ts, null).getOrThrow()
    }

    private fun mediaDataMessage(
        caption: String, ts: Long, groupContext: ByteArray?, attachmentPointer: ByteArray,
    ): ByteArray = MiniProto.Writer()
        .also { if (caption.isNotEmpty()) it.string(1, caption) }
        .bytes(2, attachmentPointer) // DataMessage.attachments
        .varint(7, ts)
        .also { if (groupContext != null) it.bytes(15, groupContext) }
        .toByteArray()

    /**
     * Ask [senderAci]'s device to resend a message we couldn't decrypt — and, for a
     * sender-key group, to redistribute their sender key. This is Signal's standard
     * retry-receipt: an unencrypted PLAINTEXT_CONTENT envelope wrapping a
     * DecryptionErrorMessage that names the failed message by its type + timestamp.
     * Recovers group threads that went silent after we missed the original SKDM
     * (e.g. across reinstalls).
     */
    fun sendRetryReceipt(
        senderAci: String,
        senderDevice: Int,
        originalCiphertextType: Int,
        originalCiphertext: ByteArray,
        originalTimestamp: Long,
        now: Long,
    ): Result<Unit> = runCatching {
        val dem = DecryptionErrorMessage.forOriginalMessage(
            originalCiphertext, originalCiphertextType, originalTimestamp, senderDevice,
        )
        val plaintext = PlaintextContent(dem).serialize()
        val address = SignalProtocolAddress(senderAci, senderDevice)
        val registrationId = store.loadSession(address)?.remoteRegistrationId ?: 0
        val messages = JSONArray().put(JSONObject().apply {
            put("type", 8) // Envelope.Type.PLAINTEXT_CONTENT
            put("destinationDeviceId", senderDevice)
            put("destinationRegistrationId", registrationId)
            put("content", Base64.encodeToString(plaintext, Base64.NO_WRAP))
        })
        val payload = JSONObject().apply {
            put("destination", senderAci)
            put("timestamp", now)
            put("online", false)
            put("urgent", false)
            put("messages", messages)
        }
        val request = Request.Builder()
            .url("$baseUrl/v1/messages/$senderAci")
            .header("Authorization", "Basic ${account.authToken()}")
            .put(payload.toString().toRequestBody(JSON))
            .build()
        client.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            check(resp.isSuccessful) { "retry receipt HTTP ${resp.code}: $text" }
        }
        Log.i(TAG, "sent retry receipt for ts=$originalTimestamp")
    }

    /** Encrypt one padded Content for each of a recipient's devices and post it. */
    private fun sendContent(
        recipientAci: String,
        paddedContent: ByteArray,
        timestamp: Long,
        excludeDeviceId: Int?,
        groupExternalId: String? = null,
    ): Result<Unit> = runCatching {
        store.beginOutgoingGroup(groupExternalId)
        try {
            sendContentBody(recipientAci, paddedContent, timestamp, excludeDeviceId)
        } finally {
            store.endOutgoingGroup()
        }
    }.also { result ->
        val error = result.exceptionOrNull()
        signalInfo(
            "SignalDelivery",
            "ts=$timestamp stage=recipient result=${if (result.isSuccess) "accepted" else "failed"} " +
                "error=${error?.javaClass?.simpleName ?: "none"}",
        )
    }

    private fun sendContentBody(
        recipientAci: String,
        paddedContent: ByteArray,
        timestamp: Long,
        excludeDeviceId: Int?,
    ) {
        store.checkSendCooldown(recipientAci, "messages")
        store.challenge.checkSendingAllowed()
        var refreshDevices = false
        repeat(3) { attempt ->
            var deviceIds = synchronized(store) { store.sendingDevices(recipientAci) }
            if (deviceIds.isEmpty() || refreshDevices) {
                val bundle = fetchPreKeys(recipientAci)
                val identityKey = IdentityKey(Base64.decode(bundle.getString("identityKey"), Base64.NO_WRAP))
                val devices = bundle.getJSONArray("devices")
                deviceIds = (0 until devices.length()).map { devices.getJSONObject(it).getInt("deviceId") }
                synchronized(store) {
                    // The server's refreshed list is authoritative; discard removed devices.
                    for (old in store.sendingDevices(recipientAci) - deviceIds.toSet())
                        store.deleteSession(SignalProtocolAddress(recipientAci, old))
                    for (i in 0 until devices.length()) {
                        val d = devices.getJSONObject(i)
                        val deviceId = d.getInt("deviceId")
                        if (deviceId == excludeDeviceId) continue
                        val address = SignalProtocolAddress(recipientAci, deviceId)
                        if (!store.containsSession(address) || !store.loadSession(address).hasSenderChain() ||
                            store.loadSession(address).remoteRegistrationId != d.getInt("registrationId")) {
                            store.deleteSession(address)
                            val bundle = buildBundle(d, identityKey)
                            acceptIdentityOnce(store, address, bundle.identityKey) {
                                SessionBuilder(store, address).process(bundle)
                            }
                        }
                    }
                }
            }
            val messages = JSONArray()
            for (deviceId in deviceIds) {
                if (deviceId == excludeDeviceId) continue
                val address = SignalProtocolAddress(recipientAci, deviceId)
                val (ciphertext, registrationId) = synchronized(store) {
                    SessionCipher(store, address).encrypt(paddedContent) to store.loadSession(address).remoteRegistrationId
                }
                messages.put(JSONObject().apply {
                    put("type", if (ciphertext.type == CiphertextMessage.PREKEY_TYPE) 3 else 1)
                    put("destinationDeviceId", deviceId)
                    put("destinationRegistrationId", registrationId)
                    put("content", Base64.encodeToString(ciphertext.serialize(), Base64.NO_WRAP))
                })
            }
            if (messages.length() == 0) {
                check(excludeDeviceId != null) { "Recipient has no registered devices" }
                return
            }

            val payload = JSONObject().apply {
                put("destination", recipientAci)
                put("timestamp", timestamp)
                put("online", false)
                put("urgent", true)
                put("messages", messages)
            }
            val request = Request.Builder()
                .url("$baseUrl/v1/messages/$recipientAci")
                .header("Authorization", "Basic ${account.authToken()}")
                .put(payload.toString().toRequestBody(JSON))
                .build()
            client.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                Log.i("SignalDelivery", "ts=$timestamp stage=message-http attempt=$attempt status=${resp.code}")
                if (resp.code == 428) store.requireVerification(text)
                if (resp.code == 429) store.deferSend(recipientAci, "messages", resp.header("Retry-After"))
                if ((resp.code == 409 || resp.code == 410) && attempt < 2) {
                    refreshDevices = true
                    if (resp.code == 409) {
                        val mismatch = JSONObject(text)
                        val extra = mismatch.optJSONArray("extraDevices")
                        val missing = mismatch.optJSONArray("missingDevices")
                        Log.i("SignalDelivery", "ts=$timestamp stage=device-mismatch extra=${extra?.length() ?: 0} missing=${missing?.length() ?: 0}")
                        synchronized(store) {
                            if (extra != null) for (i in 0 until extra.length())
                                store.deleteSession(SignalProtocolAddress(recipientAci, extra.getInt(i)))
                        }
                        // Fetch only newly linked devices, not every established device's prekeys.
                        refreshDevices = missing == null
                        if (missing != null) for (i in 0 until missing.length()) {
                            val newDeviceId = missing.getInt(i)
                            val keys = fetchPreKeys(recipientAci, newDeviceId)
                            val identity = IdentityKey(Base64.decode(keys.getString("identityKey"), Base64.NO_WRAP))
                            val bundles = keys.getJSONArray("devices")
                            check(bundles.length() > 0) { "Missing device returned no prekeys" }
                            synchronized(store) {
                                for (j in 0 until bundles.length()) {
                                    val device = bundles.getJSONObject(j)
                                    check(device.getInt("deviceId") == newDeviceId)
                                    val address = SignalProtocolAddress(recipientAci, newDeviceId)
                                    val bundle = buildBundle(device, identity)
                                    acceptIdentityOnce(store, address, bundle.identityKey) {
                                        SessionBuilder(store, address).process(bundle)
                                    }
                                }
                            }
                        }
                    }
                    if (resp.code == 410) {
                        val stale = JSONObject(text).optJSONArray("staleDevices")
                        synchronized(store) {
                            if (stale != null) for (i in 0 until stale.length()) {
                                store.deleteSession(SignalProtocolAddress(recipientAci, stale.getInt(i)))
                            }
                        }
                    }
                    return@repeat
                }
                check(resp.isSuccessful) { "send failed HTTP ${resp.code}: $text" }
            }
            return
        }
    }

    /** Post a SyncMessage.Sent transcript to our own other devices (best-effort). */
    private fun syncSent(dataMessage: ByteArray, timestamp: Long, destinationAci: String?) {
        val ourAci = account.aci ?: return
        val sent = MiniProto.Writer().varint(2, timestamp).bytes(3, dataMessage)
            .also { if (destinationAci != null) it.string(7, destinationAci) }
            .toByteArray()
        val sync = MiniProto.Writer().bytes(1, sent).toByteArray() // SyncMessage.sent = 1
        val content = MiniProto.Writer().bytes(2, sync).toByteArray() // Content.syncMessage = 2
        runCatching { sendContent(ourAci, pad(content), timestamp, account.deviceId).getOrThrow() }
            .onFailure { Log.w(TAG, "sent-sync failed: ${it.message}") }
    }

    // ---- proto builders ----

    private fun dataMessage(
        body: String, ts: Long, groupContext: ByteArray?, quote: Quote? = null,
        mentions: List<Triple<Int, Int, String>> = emptyList(),
    ): ByteArray =
        MiniProto.Writer().string(1, body).varint(7, ts)
            .also { if (quote != null) it.bytes(8, quoteProto(quote)) } // DataMessage.quote
            .also { if (groupContext != null) it.bytes(15, groupContext) }
            // DataMessage.bodyRanges (repeated field 18 — field 5 of DataMessage is expireTimer).
            // Each mention BodyRange: start(1), length(2) over the U+FFFC placeholder in body, and
            // the mentionAci as a 16-byte binary ServiceId at field 5 (modern Signal; the legacy
            // string at field 3 is no longer read by current clients).
            .also { w ->
                mentions.forEach { (start, len, aci) ->
                    val br = MiniProto.Writer().varint(1, start.toLong()).varint(2, len.toLong())
                    aciToBytes(aci)?.let { br.bytes(5, it) }
                    w.bytes(18, br.toByteArray())
                }
            }
            .toByteArray()

    /**
     * DataMessage.Quote: id(1)=target sent ts, text(3)=snapshot, type(7)=NORMAL,
     * authorAciBinary(8)=the author's ACI as a raw 16-byte ServiceId. Modern Signal
     * matches the quote by (authorAciBinary, id); the old string author(2) is gone,
     * so we MUST send the binary field or recipients report "original not found".
     */
    private fun quoteProto(q: Quote): ByteArray {
        val w = MiniProto.Writer()
            .varint(1, q.targetTimestamp)
            .string(3, q.text)
            .varint(7, 0) // Quote.Type.NORMAL
            // Signal is mid-migration from string ServiceIds to binary and carries BOTH
            // authorAci(5) and authorAciBinary(8). Which one a client reads depends on its
            // version, so send both: sending only the binary left older clients unable to find
            // the author, and they rendered the reply as an ordinary message.
            .string(5, q.authorAci)
        aciToBytes(q.authorAci)?.let { w.bytes(8, it) }
        return w.toByteArray()
    }

    /** A bare ACI UUID string -> its 16-byte ServiceId encoding (no type prefix for ACIs). */
    private fun aciToBytes(aci: String): ByteArray? = runCatching {
        val u = java.util.UUID.fromString(aci)
        java.nio.ByteBuffer.allocate(16).putLong(u.mostSignificantBits).putLong(u.leastSignificantBits).array()
    }.getOrNull()

    /** Content.dataMessage = 1, padded and tagged with its timestamp for the send call. */
    private fun content(dataMessage: ByteArray): ByteArray =
        pad(MiniProto.Writer().bytes(1, dataMessage).toByteArray())

    /** EditMessage: targetSentTimestamp(1) = the message being replaced, dataMessage(2) = the
     *  replacement in full. */
    private fun editMessage(targetTimestamp: Long, dataMessage: ByteArray): ByteArray =
        MiniProto.Writer().varint(1, targetTimestamp).bytes(2, dataMessage).toByteArray()

    /** Content.editMessage = 11. It shares a oneof with dataMessage, so an edit is sent INSTEAD
     *  of a data message, never alongside one. */
    private fun contentEdit(edit: ByteArray): ByteArray =
        pad(MiniProto.Writer().bytes(11, edit).toByteArray())

    /** Mirror an edit to our own other devices: SyncMessage.Sent.editMessage = 10, alongside the
     *  same timestamp/destination the original transcript used. */
    private fun syncSentEdit(edit: ByteArray, timestamp: Long, destinationAci: String?) {
        val ourAci = account.aci ?: return
        val sent = MiniProto.Writer().varint(2, timestamp).bytes(10, edit)
            .also { if (destinationAci != null) it.string(7, destinationAci) }
            .toByteArray()
        val sync = MiniProto.Writer().bytes(1, sent).toByteArray()      // SyncMessage.sent = 1
        val content = MiniProto.Writer().bytes(2, sync).toByteArray()   // Content.syncMessage = 2
        runCatching { sendContent(ourAci, pad(content), timestamp, account.deviceId).getOrThrow() }
            .onFailure { Log.w(TAG, "edit sent-sync failed: ${it.message}") }
    }

    private fun fetchPreKeys(aci: String, deviceId: Int? = null): JSONObject {
        store.challenge.checkSendingAllowed()
        store.checkSendCooldown(aci, "keys")
        val request = Request.Builder()
            .url("$baseUrl/v2/keys/$aci/${deviceId ?: "*"}")
            .header("Authorization", "Basic ${account.authToken()}")
            .get()
            .build()
        client.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.code == 428) store.requireVerification(text)
            if (resp.code == 429) store.deferSend(aci, "keys", resp.header("Retry-After"))
            check(resp.isSuccessful) { "prekey fetch HTTP ${resp.code}: $text" }
            return JSONObject(text)
        }
    }

    private fun buildBundle(d: JSONObject, identityKey: IdentityKey): PreKeyBundle {
        val signed = d.getJSONObject("signedPreKey")
        val pq = d.getJSONObject("pqPreKey")
        val preKey = d.optJSONObject("preKey")
        return PreKeyBundle(
            d.getInt("registrationId"),
            d.getInt("deviceId"),
            preKey?.getInt("keyId") ?: -1,
            preKey?.let { ECPublicKey(Base64.decode(it.getString("publicKey"), Base64.NO_WRAP)) },
            signed.getInt("keyId"),
            ECPublicKey(Base64.decode(signed.getString("publicKey"), Base64.NO_WRAP)),
            Base64.decode(signed.getString("signature"), Base64.NO_WRAP),
            identityKey,
            pq.getInt("keyId"),
            KEMPublicKey(Base64.decode(pq.getString("publicKey"), Base64.NO_WRAP)),
            Base64.decode(pq.getString("signature"), Base64.NO_WRAP),
        )
    }

    private fun unpad(content: ByteArray): ByteArray {
        var end = content.size - 1
        while (end >= 0 && content[end] == 0.toByte()) end--
        require(end >= 0 && content[end] == 0x80.toByte()) { "Invalid saved content padding" }
        return content.copyOf(end)
    }

    /** Signal pads plaintext to a multiple of 160: message | 0x80 | 0x00*. */
    private fun pad(msg: ByteArray): ByteArray {
        val blocks = (msg.size + 1 + 159) / 160
        return ByteArray(blocks * 160).also {
            msg.copyInto(it)
            it[msg.size] = 0x80.toByte()
        }
    }

    companion object {
        private const val TAG = "SignalSender"
        private val JSON = "application/json".toMediaType()

        /** DataMessage carrying only a RemoteDelete (DataMessage.delete = 17, Delete.targetSentTimestamp = 1). */
        internal fun deleteDataMessage(
            targetTs: Long,
            ts: Long,
            groupContext: ByteArray?,
        ): ByteArray {
            val delete = MiniProto.Writer().varint(1, targetTs).toByteArray()
            return MiniProto.Writer()
                .varint(7, ts)
                .bytes(17, delete)
                .also { if (groupContext != null) it.bytes(15, groupContext) }
                .toByteArray()
        }
    }
}
