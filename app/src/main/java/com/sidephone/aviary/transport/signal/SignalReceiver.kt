package com.sidephone.aviary.transport.signal

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.util.Base64
import android.util.Log
import com.sidephone.aviary.data.InboxCategory
import com.sidephone.aviary.data.MessageEntity
import com.sidephone.aviary.data.MessageStatus
import com.sidephone.aviary.data.UnifiedRepository
import com.sidephone.aviary.data.shouldSilenceNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.signal.libsignal.metadata.ProtocolDuplicateMessageException
import org.signal.libsignal.metadata.ProtocolException
import org.signal.libsignal.metadata.SealedSessionCipher
import org.signal.libsignal.metadata.certificate.CertificateValidator
import org.signal.libsignal.metadata.protocol.UnidentifiedSenderMessageContent
import org.signal.libsignal.protocol.DuplicateMessageException
import org.signal.libsignal.protocol.ServiceId
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.groups.GroupSessionBuilder
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SenderKeyDistributionMessage
import org.signal.libsignal.protocol.message.SignalMessage
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Authenticated receive loop for the linked Signal device. Opens the chat websocket,
 * decrypts incoming envelopes with libsignal (double-ratchet, prekey, and sealed
 * sender), and writes message bodies into the unified inbox. Decryption state lives
 * in [AviaryProtocolStore]; nothing leaves the phone.
 *
 * Envelopes addressed to our phone-number identity (PNI) are decrypted with [pniStore].
 * People who only have our number encrypt to that identity; the ACI store cannot open them.
 */
class SignalReceiver(
    private val context: Context,
    private val account: SignalAccount,
    private val repo: UnifiedRepository,
    private val scope: CoroutineScope,
    private val contactNames: com.sidephone.aviary.data.ContactNames,
    private val avatarStore: com.sidephone.aviary.data.AvatarStore,
    private val mediaStore: com.sidephone.aviary.data.MediaStore,
    private val store: AviaryProtocolStore,
    private val pniStore: AviaryProtocolStore?,
    private val onConnected: (Boolean) -> Unit,
    private val onAuthRejected: () -> Unit = {},
) {
    private val certificateValidator = CertificateValidator(TRUST_ROOTS.map {
        ECPublicKey(Base64.decode(it, Base64.NO_WRAP))
    })
    @Volatile private var socket: WebSocket? = null
    private var keepAliveJob: Job? = null
    private var reconnectJob: Job? = null
    private val keepAliveIds = AtomicLong(0)
    private val inboundSequence = AtomicLong(0)
    private val lastInboundAtMs = AtomicLong(0L)
    private var reconnectFailures = 0
    private var awaitingReconnect = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val availableNetworks = HashSet<Network>()
    @Volatile private var stopped = false
    @Volatile private var diagnosticsRun = false

    fun start() {
        synchronized(this) {
            stopped = false
            reconnectFailures = 0
            awaitingReconnect = false
            registerNetworkCallbackLocked()
        }
        // Replace discarded PNI private keys before the socket can ack an envelope we cannot open.
        scope.launch(Dispatchers.IO) {
            runCatching { repairPniPreKeys() }
                .onFailure { Log.w(TAG, "pni prekey repair failed (${it.javaClass.simpleName})") }
            if (!stopped) connect()
        }
    }

    /**
     * Linking uploads PNI prekeys and, before they were persisted, threw the private halves away.
     * Those envelopes then fail decryption and are acked, so that sender never shows up. Mint one
     * replacement set, remember it, and upload that same set (a retry must not mint a second).
     */
    private fun repairPniPreKeys() {
        val pni = pniStore ?: return
        val identity = account.identity(SignalAccount.KIND_PNI) ?: return
        val action = pniRepairAction(pni.hasSignedPreKey(), pni.meta(PNI_REPAIR_UPLOADED) == "1")
        if (action == PniRepairAction.NONE) return
        val keys = keysForPniRepair(
            action,
            if (action == PniRepairAction.UPLOAD_STORED) {
                pni.loadIdentityMaterial(identity, account.pniRegistrationId)
            } else {
                null
            },
        ) {
            IdentityKeys.generate(identity).also { pni.commitIdentityMaterial(it) }
        } ?: return
        SignalApi(SignalTrust.okHttpClient(context)).uploadIdentityKeys(account.authToken(), "pni", keys)
        pni.putMeta(PNI_REPAIR_UPLOADED, "1")
        Log.i(TAG, "pni prekeys restored")
    }

    @Synchronized
    private fun connect() {
        if (stopped || socket != null) return
        if (account.password == null) return
        if (!isOnlineLocked()) {
            scheduleReconnect()
            return
        }
        awaitingReconnect = false
        reconnectJob?.cancel(); reconnectJob = null
        // Signal's message-delivery socket authenticates via the Authorization
        // header (Basic <aci.deviceId:password>), not query params. Query params
        // pass keepalive auth but do NOT engage message delivery.
        val request = Request.Builder()
            .url("$CHAT_WS/v1/websocket/")
            .header("Authorization", "Basic ${account.authToken()}")
            .header("X-Signal-Agent", "OWA")
            .header("X-Signal-Receive-Stories", "false")
            .header("User-Agent", USER_AGENT)
            .build()
        val client = SignalTrust.okHttpClient(context)
        socket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) = synchronized(this@SignalReceiver) {
                    // A superseded socket can finish its handshake after a replacement was made.
                    // Never let it announce connectivity or start a second keepalive loop.
                    if (socket !== webSocket || stopped) {
                        webSocket.cancel()
                        return
                    }
                    reconnectFailures = 0
                    awaitingReconnect = false
                    inboundSequence.incrementAndGet()
                    lastInboundAtMs.set(nowMs())
                    Log.i(TAG, "receive websocket open"); onConnected(true)
                    startKeepAlive(webSocket)
                    if (!diagnosticsRun) {
                        diagnosticsRun = true
                        topUpPreKeysIfLow()
                        backfillNames()
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (socket !== webSocket || stopped) return
                    // Any inbound frame proves the full round trip is alive. This includes the
                    // RESPONSE to /v1/keepalive, message envelopes, and empty-queue markers.
                    inboundSequence.incrementAndGet()
                    lastInboundAtMs.set(nowMs())
                    scope.launch(Dispatchers.IO) { handleFrame(webSocket, bytes.toByteArray()) }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    handleSocketDeath(webSocket, "closed $code $reason")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val httpCode = response?.code
                    if (isSignalAuthRejected(httpCode)) {
                        handleAuthRejected(webSocket, httpCode!!)
                        return
                    }
                    handleSocketDeath(webSocket, "failure: ${t.message}", t)
                }
            },
        )
    }

    /** Stop retrying permanently when Signal rejects credentials (401/403 — device unlinked). */
    private fun handleAuthRejected(ws: WebSocket, httpCode: Int) {
        var cbToUnregister: ConnectivityManager.NetworkCallback? = null
        val shouldNotify = synchronized(this) {
            if (socket !== ws || stopped) return
            stopped = true
            awaitingReconnect = false
            socket = null
            reconnectJob?.cancel(); reconnectJob = null
            keepAliveJob?.cancel(); keepAliveJob = null
            cbToUnregister = networkCallback
            networkCallback = null
            availableNetworks.clear()
            true
        }
        unregisterNetworkCallback(cbToUnregister)
        if (shouldNotify) {
            Log.w(TAG, "receive websocket rejected http=$httpCode; stopping")
            onAuthRejected()
        }
    }

    /** Retire only the currently active socket; late callbacks from old sockets are ignored. */
    @Synchronized
    private fun handleSocketDeath(ws: WebSocket, reason: String, error: Throwable? = null) {
        if (socket !== ws) return
        socket = null
        keepAliveJob?.cancel(); keepAliveJob = null
        if (error != null) Log.w(TAG, "receive websocket $reason", error)
        else Log.i(TAG, "receive websocket $reason")
        onConnected(false)
        scheduleReconnect()
    }

    /** A locally writable but remotely dead socket needs an explicit cancel before replacement. */
    private fun retireStaleSocket(ws: WebSocket, reason: String) {
        synchronized(this) {
            if (socket !== ws || stopped) return
            socket = null
            keepAliveJob?.cancel(); keepAliveJob = null
        }
        Log.w(TAG, "receive websocket stale: $reason")
        onConnected(false)
        ws.cancel()
        scheduleReconnect()
    }

    /**
     * Reconnect with network-aware capped exponential backoff. While offline, pause reconnects
     * until [ConnectivityManager.NetworkCallback.onAvailable] fires.
     */
    @Synchronized
    private fun scheduleReconnect() {
        keepAliveJob?.cancel(); keepAliveJob = null
        if (stopped || socket != null || reconnectJob?.isActive == true) return
        awaitingReconnect = true
        when (val action = SignalReconnectPolicy.onDisconnected(isOnlineLocked(), reconnectFailures)) {
            SignalReconnectAction.WaitForNetwork -> {
                Log.i(TAG, "offline; waiting for network before reconnecting")
            }
            is SignalReconnectAction.DelayMs -> {
                reconnectFailures++
                reconnectJob = scope.launch {
                    delay(action.ms)
                    if (!stopped) { Log.i(TAG, "reconnecting receive websocket"); connect() }
                }
            }
        }
    }

    private fun isOnlineLocked(): Boolean = networkCallback == null || availableNetworks.isNotEmpty()

    private fun registerNetworkCallbackLocked() {
        if (networkCallback != null) return
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        availableNetworks.clear()
        cm.activeNetwork?.let { active ->
            if (cm.getNetworkCapabilities(active)
                    ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            ) {
                availableNetworks.add(active)
            }
        }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val shouldReconnect = synchronized(this@SignalReceiver) {
                    if (stopped || networkCallback !== this) return
                    availableNetworks.add(network)
                    if (awaitingReconnect && socket == null) {
                        reconnectJob?.cancel()
                        reconnectJob = null
                        awaitingReconnect = false
                        true
                    } else {
                        false
                    }
                }
                if (shouldReconnect) {
                    scope.launch(Dispatchers.IO) {
                        if (!stopped) {
                            Log.i(TAG, "network available; reconnecting receive websocket")
                            connect()
                        }
                    }
                }
            }

            override fun onLost(network: Network) {
                synchronized(this@SignalReceiver) {
                    if (stopped || networkCallback !== this) return
                    availableNetworks.remove(network)
                    if (availableNetworks.isEmpty()) {
                        reconnectJob?.cancel()
                        reconnectJob = null
                    }
                }
            }

            override fun onUnavailable() {
                synchronized(this@SignalReceiver) {
                    if (stopped || networkCallback !== this) return
                    availableNetworks.clear()
                    reconnectJob?.cancel()
                    reconnectJob = null
                }
            }
        }
        runCatching {
            cm.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                cb,
            )
            networkCallback = cb
        }.onFailure {
            availableNetworks.clear()
            Log.w(TAG, "network callback registration failed", it)
        }
    }

    private fun unregisterNetworkCallback(cb: ConnectivityManager.NetworkCallback?) {
        if (cb == null) return
        runCatching {
            context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        }
    }

    fun stop() {
        var cbToUnregister: ConnectivityManager.NetworkCallback? = null
        val old = synchronized(this) {
            stopped = true
            awaitingReconnect = false
            reconnectJob?.cancel(); reconnectJob = null
            keepAliveJob?.cancel(); keepAliveJob = null
            cbToUnregister = networkCallback
            networkCallback = null
            availableNetworks.clear()
            socket.also { socket = null }
        }
        unregisterNetworkCallback(cbToUnregister)
        old?.close(1000, "stop")
    }

    /** Refill one-time prekeys when the server's supply runs low. */
    private fun topUpPreKeysIfLow() {
        scope.launch(Dispatchers.IO) {
            val api = SignalApi(SignalTrust.okHttpClient(context))
            val auth = account.authToken()
            val count = runCatching {
                JSONObject(api.debugGet(auth, "/v2/keys?identity=aci").substringAfter(": "))
                    .optInt("count", 0)
            }.getOrDefault(0)
            if (count >= PREKEY_LOW_THRESHOLD) return@launch
            val identity = account.identity(SignalAccount.KIND_ACI) ?: return@launch
            val keys = IdentityKeys.generate(identity)
            store.storeSignedPreKey(keys.signedPreKey.id, keys.signedPreKey)
            store.storeKyberPreKey(keys.lastResortKyberPreKey.id, keys.lastResortKyberPreKey)
            keys.oneTimePreKeys.forEach { store.storePreKey(it.id, it) }
            keys.oneTimeKyberPreKeys.forEach { store.storeKyberPreKey(it.id, it) }
            runCatching { api.uploadOneTimeKeys(auth, "aci", keys) }
                .onFailure { Log.w(TAG, "prekey top-up failed", it) }
        }
    }

    /**
     * Signal keeps a client websocket alive with a periodic application-level
     * request to /v1/keepalive (not a WebSocket ping). Merely getting `true` from send() only
     * means OkHttp accepted bytes into its local queue; a half-open mobile connection can do that
     * indefinitely while Signal queues messages. Require an inbound frame after every probe and
     * replace the socket if the round trip misses its deadline.
     */
    private fun nowMs(): Long = System.nanoTime() / 1_000_000L

    private fun startKeepAlive(ws: WebSocket) {
        keepAliveJob?.cancel()
        keepAliveJob = scope.launch {
            while (isActive) {
                if (socket !== ws || stopped) return@launch
                val remainingMs = keepAliveWaitMs(
                    nowMs = nowMs(),
                    lastInboundAtMs = lastInboundAtMs.get(),
                    intervalMs = KEEPALIVE_INTERVAL_MS,
                )
                if (remainingMs > 0L) {
                    delay(remainingMs)
                    continue
                }
                if (socket !== ws || stopped) return@launch
                val inboundBefore = inboundSequence.get()
                val requestId = keepAliveIds.incrementAndGet()
                val frame = buildKeepAliveFrame(requestId)
                if (!ws.send(frame.toByteString())) {
                    retireStaleSocket(ws, "keepalive send rejected")
                    return@launch
                }
                delay(KEEPALIVE_TIMEOUT_MS)
                if (socket === ws && inboundSequence.get() == inboundBefore) {
                    retireStaleSocket(ws, "no keepalive response in ${KEEPALIVE_TIMEOUT_MS}ms")
                    return@launch
                }
            }
        }
    }

    /** WebSocketMessage{type=1 REQUEST; request(2)={verb=1, path=2, body=3, id=4}}. */
    private suspend fun handleFrame(ws: WebSocket, frame: ByteArray) {
        val msg = MiniProto.parse(frame)
        if (MiniProto.varintField(msg, 1) != 1L) return // keepalive responses etc.
        val request = MiniProto.parse(MiniProto.bytesField(msg, 2) ?: return)
        val path = MiniProto.stringField(request, 2)
        val body = MiniProto.bytesField(request, 3)
        val requestId = MiniProto.varintField(request, 4) ?: 0

        if (path == "/api/v1/message" && body != null) {
            val key = envelopeAttemptKey(body)
            var duplicate = false
            var savedPlaintext = false
            val failed = try {
                processEnvelope(body)
                false
            } catch (e: DuplicateMessageException) {
                savedPlaintext = hasSavedPlaintext(key)
                if (savedPlaintext) true else { duplicate = true; false }
            } catch (e: ProtocolDuplicateMessageException) {
                savedPlaintext = hasSavedPlaintext(key)
                if (savedPlaintext) true else { duplicate = true; false }
            } catch (e: Exception) {
                savedPlaintext = hasSavedPlaintext(key)
                // Class name only: libsignal messages can echo key material.
                Log.w(TAG, "envelope processing failed (${e.javaClass.simpleName})")
                true
            }
            val attempts = if (failed) {
                envelopeAttempts.merge(key, 1) { left, right -> left + right } ?: 1
            } else {
                envelopeAttempts.remove(key)
                0
            }
            val fate = envelopeFate(failed, duplicate, attempts, savedPlaintext)
            if (dropSavedPlaintext(fate)) {
                // Includes the attempt that gives up. Otherwise the decrypted body stays in prefs
                // after the server has deleted the envelope.
                store.clearPendingPlaintext(key)
                pniStore?.clearPendingPlaintext(key)
            } else {
                Log.i(TAG, "envelope retained for redelivery attempt=$attempts")
            }
            ackRequest(ws, requestId, websocketStatus(fate))
        } else {
            // Keepalive responses and empty-queue markers are not envelopes.
            ackRequest(ws, requestId, 200)
        }
    }

    private suspend fun processEnvelope(envelopeBytes: ByteArray) {
        val env = MiniProto.parse(envelopeBytes)
        val type = MiniProto.varintField(env, 1)?.toInt() ?: return
        // Server delivery receipt: no content; clientTimestamp (5) is our message's ts.
        if (type == TYPE_RECEIPT) {
            // Server receipt. A still-pending group member must not hide that someone already got it.
            MiniProto.varintField(env, 5)?.let { noteReceipt(it, read = false) }
            return
        }
        val content = MiniProto.bytesField(env, 8) ?: return
        // Source is the string field (11) or, on modern envelopes, the binary field (19).
        // Binary keeps the ACI/PNI kind; a UUID string alone does not.
        val source = parseSignalServiceId(MiniProto.stringField(env, 11), MiniProto.bytesField(env, 19))
        val sourceServiceId = source?.rawUuid
        val sourceDevice = MiniProto.varintField(env, 7)?.toInt() ?: 1
        val serverTimestamp = MiniProto.varintField(env, 10) ?: System.currentTimeMillis()
        // Envelope.timestamp (5) is the sender's sent-timestamp — what a retry receipt
        // must name to identify the message the sender should resend.
        val sentTimestamp = MiniProto.varintField(env, 5) ?: serverTimestamp
        val destination = parseSignalServiceId(MiniProto.stringField(env, 13), MiniProto.bytesField(env, 20))
        val route = routeEnvelope(destination, source, type, account.aci, account.pni)
        val activeStore = when (route.identity) {
            ReceiveIdentity.ACI -> store
            ReceiveIdentity.PNI -> pniStore ?: run {
                Log.w(TAG, "envelope skipped: pni-not-ready")
                return
            }
            null -> {
                Log.i(TAG, "envelope skipped: ${route.reason}")
                return
            }
        }
        val localUuid = parseSignalServiceId(
            if (route.identity == ReceiveIdentity.PNI) account.pni else account.aci,
            null,
        )?.rawUuid ?: run {
            Log.w(TAG, "envelope skipped: missing-local-id")
            return
        }
        if (route.identity == ReceiveIdentity.PNI) Log.i(TAG, "decrypt identity=pni type=$type")

        var senderE164: String? = null
        var sender: String? = sourceServiceId
        var senderDevice = sourceDevice
        val attemptKey = envelopeAttemptKey(envelopeBytes)
        val savedPlaintext = activeStore.loadPendingPlaintext(attemptKey)

        val plaintext: ByteArray = if (savedPlaintext != null) {
            // The ratchet already moved on the first attempt. Resume the saved content
            // instead of decrypting again and treating the redelivery as a duplicate.
            sender = savedPlaintext.sender.ifBlank { null }
            senderE164 = savedPlaintext.e164.ifBlank { null }
            senderDevice = savedPlaintext.device
            savedPlaintext.bytes
        } else try {
            synchronized(activeStore) { when (type) {
                TYPE_DOUBLE_RATCHET -> {
                    val addr = SignalProtocolAddress(sourceServiceId ?: return, sourceDevice)
                    SessionCipher(activeStore, addr).decrypt(SignalMessage(content))
                }
                TYPE_PREKEY -> {
                    val addr = SignalProtocolAddress(sourceServiceId ?: return, sourceDevice)
                    SessionCipher(activeStore, addr).decrypt(PreKeySignalMessage(content))
                }
                TYPE_UNIDENTIFIED_SENDER -> {
                    val cipher = SealedSessionCipher(
                        activeStore, UUID.fromString(localUuid), account.number, account.deviceId,
                    )
                    val result = cipher.decrypt(certificateValidator, content, serverTimestamp)
                    sender = result.senderUuid
                    senderE164 = result.senderE164.orElse(null)
                    senderDevice = result.deviceId
                    result.paddedMessage
                }
                else -> return
            } }
        } catch (e: Exception) {
            maybeSendRetryReceipt(type, content, sourceServiceId, sourceDevice, sentTimestamp, e)
            throw e
        }
        if (savedPlaintext == null) {
            activeStore.savePendingPlaintext(
                attemptKey,
                PendingPlaintext(sender.orEmpty(), senderDevice, senderE164.orEmpty(), plaintext),
            )
        }

        var processingFailed = false
        try {
        val senderAci = sender ?: return
        val senderAddress = SignalProtocolAddress(senderAci, senderDevice)
        val contentProto = MiniProto.parse(stripPadding(plaintext))

        // Receipt (Content.receiptMessage): mark our sent messages delivered or read.
        MiniProto.bytesField(contentProto, 5)?.let { receiptBytes ->
            val rm = MiniProto.parse(receiptBytes)
            val type = MiniProto.varintField(rm, 1) ?: 0L
            val timestamps = rm.filter { it.number == 2 }.mapNotNull { it.varint }
            when (type) {
                0L -> timestamps.forEach { noteReceipt(it, read = false) } // DELIVERY
                1L -> timestamps.forEach { noteReceipt(it, read = true) } // READ
            }
            return
        }

        // Typing indicator (Content.typingMessage = 6), direct chats only.
        MiniProto.bytesField(contentProto, 6)?.let { typingBytes ->
            val tm = MiniProto.parse(typingBytes)
            val started = (MiniProto.varintField(tm, 2) ?: 0L) == 0L // STARTED = 0
            val groupId = MiniProto.bytesField(tm, 3)
            if (groupId == null && senderAci != null) {
                repo.conversationByExternal(SignalTransport.ID, senderAci)?.let { c ->
                    (context.applicationContext as? com.sidephone.aviary.RelayApp)?.typing?.set(c.id, started)
                }
            }
            return
        }

        // A group message is preceded by a SenderKeyDistributionMessage (Content
        // field 7); process it so subsequent sender-key group messages decrypt.
        MiniProto.bytesField(contentProto, 7)?.let { skdm ->
            runCatching {
                synchronized(activeStore) {
                    GroupSessionBuilder(activeStore).process(senderAddress, SenderKeyDistributionMessage(skdm))
                }
            }.onFailure { Log.w(TAG, "SKDM process failed: ${it.javaClass.simpleName}") }
        }

        // Sync from our own other devices.
        MiniProto.bytesField(contentProto, 2)?.let { syncBytes -> // Content.syncMessage
            val syncProto = MiniProto.parse(syncBytes)
            // SyncMessage.sent (1): a message we sent from the phone — mirror it here.
            MiniProto.bytesField(syncProto, 1)?.let { sent ->
                val sentProto = MiniProto.parse(sent)
                // Sent.editMessage (10): we edited one of our own messages on another device.
                MiniProto.bytesField(sentProto, 10)?.let { editBytes ->
                    applyEdit(editBytes, authorAci = account.aci)
                    return
                }
                val dm = MiniProto.bytesField(sentProto, 3) ?: return // Sent.message (DataMessage)
                // Sent.destinationServiceId — its field number has shifted across proto versions
                // (field 7 is now storyMessage), so take field 12 if it's a UUID, else the one
                // top-level string field that looks like a service-id. Without it, a 1:1 message
                // sent from Signal Desktop is dropped (its recipient is unknown).
                // destinationServiceId (field 12) is a binary ServiceId in newer proto; older
                // builds sent a UUID string. Try binary first, then a string UUID anywhere.
                val destBytes = MiniProto.bytesField(sentProto, 12)
                val destAci = destBytes?.let { b ->
                    runCatching { ServiceId.parseFromBinary(b).rawUUID.toString() }.getOrNull()
                        ?: UUID_RE.find(b.decodeToString())?.value
                } ?: sentProto.mapNotNull { it.bytes?.decodeToString() }
                    .firstNotNullOfOrNull { UUID_RE.find(it)?.value }
                processDataMessage(dm, "me", null, outgoing = true, destAci, serverTimestamp)
                return
            }
            // SyncMessage.read (5, repeated Read{senderAci=3}): we read these on another device,
            // so clear the matching 1:1 thread's unread dot + notification here too.
            val reads = syncProto.filter { it.number == 5 }.mapNotNull { it.bytes }
            if (reads.isNotEmpty()) {
                for (r in reads) {
                    val senderAci = MiniProto.stringField(MiniProto.parse(r), 3) ?: continue
                    repo.conversationByExternal(SignalTransport.ID, senderAci)?.let { c ->
                        repo.markRead(c.id)
                        com.sidephone.aviary.data.Notifier.cancel(context, c.id)
                    }
                }
                return
            }
            return
        }

        // Content.editMessage (11): the sender replaced the body of one of their earlier
        // messages. It shares a oneof with dataMessage, so it arrives instead of one.
        MiniProto.bytesField(contentProto, 11)?.let { editBytes ->
            applyEdit(editBytes, authorAci = senderAci)
            return
        }

        val dataMessage = MiniProto.bytesField(contentProto, 1) ?: return // Content.dataMessage
        processDataMessage(dataMessage, senderAci, senderE164, false, null, serverTimestamp)
        } catch (e: Exception) {
            processingFailed = true
            throw e
        } finally {
            if (!processingFailed) activeStore.clearPendingPlaintext(attemptKey)
        }
    }

    /**
     * Apply an EditMessage: targetSentTimestamp(1) names the message being replaced and
     * dataMessage(2) carries the replacement in full. The original keeps its timestamp — it is
     * what quotes and reactions point at — so only the body changes.
     */
    private suspend fun applyEdit(editBytes: ByteArray, authorAci: String?) {
        val edit = MiniProto.parse(editBytes)
        val targetTs = MiniProto.varintField(edit, 1) ?: return
        val newBody = MiniProto.bytesField(edit, 2)
            ?.let { MiniProto.stringField(MiniProto.parse(it), 1) } ?: return
        val externalId =
            if (authorAci != null && authorAci == account.aci) "out:$targetTs"
            else "$authorAci:$targetTs"
        repo.editMessageByExternal(SignalTransport.ID, externalId, newBody)
    }

    /**
     * On a decryption failure, ask the sender to resend — and, for a sender-key group,
     * to redistribute their sender key. Maps the failed envelope to the ciphertext type
     * + bytes a DecryptionErrorMessage needs, then posts a retry receipt. Only resendable
     * (group) content and non-duplicates trigger a retry, avoiding receipt storms. This
     * recovers group threads that went silent after we missed the original SKDM.
     */
    private fun maybeSendRetryReceipt(
        envelopeType: Int,
        content: ByteArray,
        sourceServiceId: String?,
        sourceDevice: Int,
        sentTimestamp: Long,
        error: Exception,
    ) {
        if (error is DuplicateMessageException || error is ProtocolDuplicateMessageException) {
            return // we already have this message; nothing to resend
        }

        val ciphertextType: Int
        val ciphertext: ByteArray
        val senderAci: String?
        val senderDevice: Int

        when {
            envelopeType == TYPE_UNIDENTIFIED_SENDER && error is ProtocolException -> {
                val usmc = error.unidentifiedSenderMessageContent.orElse(null) ?: return
                // Only resend content the sender flagged resendable (i.e. group messages).
                if (usmc.contentHint != UnidentifiedSenderMessageContent.CONTENT_HINT_RESENDABLE) return
                ciphertextType = usmc.type
                ciphertext = usmc.content
                senderAci = error.senderAci?.rawUUID?.toString() ?: error.sender
                senderDevice = error.senderDevice
            }
            envelopeType == TYPE_DOUBLE_RATCHET || envelopeType == TYPE_PREKEY -> {
                ciphertextType = if (envelopeType == TYPE_PREKEY)
                    CiphertextMessage.PREKEY_TYPE else CiphertextMessage.WHISPER_TYPE
                ciphertext = content
                senderAci = sourceServiceId
                senderDevice = sourceDevice
            }
            else -> return
        }

        val aci = senderAci ?: return
        if (!retriedEnvelopes.add("$aci.$senderDevice:$sentTimestamp")) return // once per message
        Log.i(TAG, "decrypt failed (${error.javaClass.simpleName}); sending retry receipt")
        scope.launch(Dispatchers.IO) {
            SignalSender(store, account, SignalTrust.okHttpClient(context))
                .sendRetryReceipt(
                    aci, senderDevice, ciphertextType, ciphertext, sentTimestamp,
                    System.currentTimeMillis(),
                )
                .onFailure { Log.w(TAG, "retry receipt send failed: ${it.message}") }
        }
    }

    /** Handle a DataMessage (incoming, or our own via sync): text + attachment. */
    private suspend fun processDataMessage(
        dmBytes: ByteArray,
        fromAci: String,
        fromE164: String?,
        outgoing: Boolean,
        recipientAci: String?,
        serverTimestamp: Long,
    ) {
        val dm = MiniProto.parse(dmBytes)

        // Reaction (DataMessage.reaction, field 16): a tapback on an existing message,
        // not a new bubble. Target is identified by author + original sent timestamp.
        MiniProto.bytesField(dm, 16)?.let { reactBytes ->
            val r = MiniProto.parse(reactBytes)
            val emoji = MiniProto.stringField(r, 1)
            val remove = (MiniProto.varintField(r, 2) ?: 0L) != 0L
            // targetAuthorAci(4) string or targetAuthorAciBinary(6) raw ServiceId.
            val targetAuthor = MiniProto.stringField(r, 4)
                ?: MiniProto.bytesField(r, 6)?.let { serviceIdToUuid(it) }
            val targetTs = MiniProto.varintField(r, 5) ?: return // targetSentTimestamp
            val targetExternalId =
                if (targetAuthor != null && targetAuthor == account.aci) "out:$targetTs"
                else "$targetAuthor:$targetTs"
            val from = if (outgoing) "me" else fromAci
            // Same guard as elsewhere: a resent envelope shouldn't notify twice.
            val had = repo.messageByExternal(SignalTransport.ID, targetExternalId)?.reactions
                ?.let { runCatching { org.json.JSONObject(it).optString(from) }.getOrNull() }
                .orEmpty()
            repo.applyReaction(SignalTransport.ID, targetExternalId, from, emoji, remove)
            if (!outgoing && !remove && !emoji.isNullOrBlank() && had != emoji) {
                notifyReaction(targetExternalId, fromAci, emoji, ts = serverTimestamp)
            }
            return
        }

        // Remote delete (DataMessage.delete, field 17): sender retracted a previously sent message.
        // Scoped to the verified sender (or our own outgoing row via SyncMessage.sent) so nobody
        // can delete another participant's message.
        MiniProto.bytesField(dm, 17)?.let { deleteBytes ->
            val targetTs = MiniProto.varintField(MiniProto.parse(deleteBytes), 1) ?: return
            val targetExternalId = if (outgoing) "out:$targetTs" else "$fromAci:$targetTs"
            repo.deleteMessageWithAttachmentsByExternal(SignalTransport.ID, targetExternalId)
            return
        }

        val text = MiniProto.stringField(dm, 1) // body
        val attachmentBytes = dm.mapNotNull { if (it.number == 2) it.bytes else null }
        val profileKey = MiniProto.bytesField(dm, 6)
        if (profileKey != null && profileKey.size == 32) {
            if (outgoing) {
                if (account.profileKey == null || !account.profileKey!!.contentEquals(profileKey)) {
                    account.profileKey = profileKey
                }
            } else {
                store.saveProfileKey(fromAci, profileKey)
            }
        }
        if (text == null && attachmentBytes.isEmpty()) return

        // Quote (DataMessage.quote, field 8): this message replies to another. The quote
        // carries the original's timestamp (1), author (3), and a text snapshot (4).
        var replyToExternalId: String? = null
        var replyToPreview: String? = null
        MiniProto.bytesField(dm, 8)?.let { quoteBytes ->
            val q = MiniProto.parse(quoteBytes)
            val qTs = MiniProto.varintField(q, 1) ?: return@let // Quote.id (target sent ts)
            // authorAciBinary(8) is the raw ServiceId, authorAci(5) the string form; senders
            // populate one or both depending on version. Field 2 is reserved (it was the old
            // E164) and must not be read.
            val qAuthor = MiniProto.bytesField(q, 8)?.let { serviceIdToUuid(it) }
                ?: MiniProto.stringField(q, 5)
            replyToExternalId =
                if (qAuthor != null && qAuthor == account.aci) "out:$qTs" else "$qAuthor:$qTs"
            replyToPreview = MiniProto.stringField(q, 3)?.take(90) // Quote.text snapshot
                ?: repo.bodyForExternal(SignalTransport.ID, replyToExternalId!!)?.take(90)
        }
        val groupMasterKey = MiniProto.bytesField(dm, 15)?.let { MiniProto.bytesField(MiniProto.parse(it), 1) }
        val ts = MiniProto.varintField(dm, 7) ?: serverTimestamp

        val downloaded = mutableListOf<Pair<String, String?>>()
        if (attachmentBytes.isNotEmpty()) {
            val attachments = SignalAttachments(SignalTrust.okHttpClient(context))
            for (raw in attachmentBytes) {
                val pointer = attachments.parse(raw)
                attachments.download(pointer, context.cacheDir)?.let { file ->
                    try {
                        downloaded += mediaStore.importFile(file, pointer.contentType).absolutePath to pointer.contentType
                    } finally { file.delete() }
                }
            }
        }

        // Mentions (DataMessage.bodyRanges, repeated field 18 — field 5 is expireTimer). Each range:
        // start(1), length(2), and mentionAci(3) as a string or a 16-byte ServiceId. Signal puts a
        // single U+FFFC placeholder in the body at each mention; we resolve the ACI to a name and
        // swap the placeholder for "@Name". A range that @-mentions our own ACI also flags the
        // message so a muted (Secondary) group still notifies. Returns (start, length, aci) per range.
        val mentionRanges: List<Triple<Int, Int, String>> = dm.asSequence()
            .filter { it.number == 18 && it.bytes != null }
            .mapNotNull { br ->
                val f = MiniProto.parse(br.bytes!!)
                // mentionAci: modern Signal encodes it as a 16-byte binary ServiceId at field 5
                // (mentionAciServiceIdBinary); older senders used a UUID string at field 3. Try the
                // binary field first, then fall back to the legacy string.
                val bin = MiniProto.bytesField(f, 5)
                val str = MiniProto.bytesField(f, 3)
                val aci = when {
                    bin != null && bin.size >= 16 -> serviceIdToUuid(bin)
                    str != null -> str.decodeToString().let { s ->
                        if (s.length == 36 && s.count { c -> c == '-' } == 4) s else serviceIdToUuid(str)
                    }
                    else -> null
                } ?: return@mapNotNull null
                val start = (MiniProto.varintField(f, 1) ?: 0L).toInt()
                val length = (MiniProto.varintField(f, 2) ?: 1L).toInt()
                Triple(start, length, aci)
            }.toList()
        // "@mentioned" isn't the only way a group message is aimed at you — a reply quoting
        // one of your messages is too, and those were staying silent in a secondary group.
        val mentioned = mentionRanges.any { it.third.equals(account.aci, ignoreCase = true) }
        val renderedText = applyMentions(text, mentionRanges)

        val repliedToMe = replyToExternalId?.startsWith("out:") == true
        val aimedAtMe = mentioned || repliedToMe

        val msgSender = if (outgoing) "me" else fromAci
        val msgExternalId = if (outgoing) "out:$ts" else "$fromAci:$ts"
        val convo = if (groupMasterKey != null) {
            recordInto(
                externalId = "group:" + Base64.encodeToString(groupMasterKey, Base64.NO_WRAP),
                title = "Signal group", address = "group",
                messageSender = msgSender, messageExternalId = msgExternalId,
                text = renderedText, ts = ts, outgoing = outgoing,
                attachments = downloaded,
                replyToExternalId = replyToExternalId, replyToPreview = replyToPreview,
                aimedAtMe = aimedAtMe,
            )
        } else {
            val convoAci = if (outgoing) (recipientAci ?: return) else fromAci
            recordInto(
                externalId = convoAci,
                // Use a name we already know (e.g. from a shared group); otherwise a placeholder
                // that resolveName() upgrades to their profile name once they reply.
                title = contactNames.get(convoAci) ?: fromE164 ?: "Signal user",
                address = fromE164 ?: convoAci,
                messageSender = msgSender, messageExternalId = msgExternalId,
                text = renderedText, ts = ts, outgoing = outgoing,
                attachments = downloaded,
                replyToExternalId = replyToExternalId, replyToPreview = replyToPreview,
                aimedAtMe = aimedAtMe,
            )
        }

        if (!outgoing && profileKey != null && fromAci !in resolvedNames) {
            resolvedNames += fromAci
            resolveName(fromAci, profileKey)
        }
        if (groupMasterKey != null && convo.externalId !in resolvedGroups) {
            resolvedGroups += convo.externalId
            resolveGroupName(groupMasterKey, convo.id, convo.externalId)
        }
    }

    /** Replace each mention's U+FFFC placeholder in [body] with "@Name". Ranges are (start, len, aci). */
    private fun applyMentions(body: String?, ranges: List<Triple<Int, Int, String>>): String {
        val text = body ?: return ""
        if (ranges.isEmpty()) return text
        var out = text
        // Apply from the end so earlier character offsets stay valid as we substitute.
        for ((start, length, aci) in ranges.sortedByDescending { it.first }) {
            if (start < 0 || length < 0 || start + length > out.length) continue
            out = out.substring(0, start) + "@" + mentionName(aci) + out.substring(start + length)
        }
        return out
    }

    /** Display name for an @-mentioned ACI: our own → "you", else the known contact/profile name. */
    private fun mentionName(aci: String): String =
        if (aci.equals(account.aci, ignoreCase = true)) "you"
        else contactNames.get(aci) ?: "someone"

    private suspend fun recordInto(
        externalId: String, title: String, address: String,
        messageSender: String, messageExternalId: String,
        text: String, ts: Long, outgoing: Boolean,
        attachments: List<Pair<String, String?>> = emptyList(),
        replyToExternalId: String? = null, replyToPreview: String? = null,
        /** The message @mentions you or replies to something you sent. */
        aimedAtMe: Boolean = false,
    ): com.sidephone.aviary.data.ConversationEntity {
        val convo = repo.upsertConversation(
            transportId = SignalTransport.ID,
            externalId = externalId,
            address = address,
            title = title,
            category = InboxCategory.PRIMARY,
        )
        val status = if (outgoing) MessageStatus.SENT else MessageStatus.RECEIVED
        val rows = buildSignalAttachmentMessages(
            conversationId = convo.id,
            messageExternalId = messageExternalId,
            messageSender = messageSender,
            text = text,
            timestamp = ts,
            outgoing = outgoing,
            status = status,
            attachments = attachments,
            replyToExternalId = replyToExternalId,
            replyToPreview = replyToPreview,
        )
        var storedConvo = convo
        var insertedFirst = false
        rows.forEachIndexed { i, msg ->
            when (val outcome = repo.recordMessageWithConversation(
                msg,
                countUnread = i == 0 && !outgoing,
                expectedConversation = storedConvo,
            )) {
                is com.sidephone.aviary.data.RecordMessageOutcome.Inserted -> {
                    storedConvo = outcome.conversation
                    if (i == 0) insertedFirst = true
                }
                is com.sidephone.aviary.data.RecordMessageOutcome.Skipped ->
                    outcome.conversation?.let { storedConvo = it }
            }
        }
        // Notify for genuinely new incoming messages (not our own, not re-syncs), using the
        // authoritative post-restore conversation id returned by recordMessageWithConversation.
        if (insertedFirst && !outgoing) {
            val isGroup = externalId.startsWith("group:")
            val senderName = contactNames.get(messageSender)
                ?: if (isGroup) "Someone" else storedConvo.title
            // A group message aimed at you — an @mention, or a reply to something you sent —
            // gets through even when the group is muted or filed as secondary. That is how
            // Signal itself treats mentions in a muted chat, and it is the whole point of
            // muting a busy group rather than leaving it: you still want the parts meant for
            // you. Everything else follows the usual rules — secondary groups stay quiet,
            // secondary 1:1 threads still notify, primary always notifies.
            val muted = storedConvo.shouldSilenceNotification(isGroup = isGroup, aimedAtMe = aimedAtMe)
            com.sidephone.aviary.data.Notifier.post(
                context, storedConvo.id,
                sender = senderName,
                body = text.ifBlank { "📎 Attachment" },
                // Group: prefer the sender's avatar, fall back to the group's.
                avatarPath = avatarStore.path(messageSender) ?: avatarStore.path(externalId),
                timestamp = ts,
                isGroup = isGroup,
                groupTitle = storedConvo.title,
                muted = muted,
            )
        }
        return storedConvo
    }

    /**
     * Notify about a reaction, but only when it landed on a message we sent — a tapback on
     * somebody else's message in a busy group is not news.
     */
    private suspend fun notifyReaction(
        targetExternalId: String, fromAci: String, emoji: String, ts: Long,
    ) {
        val target = repo.messageByExternal(SignalTransport.ID, targetExternalId) ?: return
        if (!target.outgoing) return
        val convo = repo.getConversation(target.conversationId) ?: return
        val isGroup = convo.externalId.startsWith("group:")
        com.sidephone.aviary.data.Notifier.postReaction(
            context, convo.id,
            reactor = contactNames.get(fromAci) ?: if (isGroup) "Someone" else convo.title,
            emoji = emoji,
            targetPreview = target.body.ifBlank {
                com.sidephone.aviary.data.mediaLabel(target.mediaType)
            },
            avatarPath = avatarStore.path(fromAci) ?: avatarStore.path(convo.externalId),
            timestamp = if (ts > 0) ts else System.currentTimeMillis(),
            isGroup = isGroup,
            groupTitle = convo.title,
            muted = convo.shouldSilenceNotification(isGroup = isGroup, silenceSecondaryDirect = true),
        )
    }

    /** Fetch the sender's profile name + avatar; rename their 1:1 thread. */
    private fun resolveName(aci: String, profileKey: ByteArray) {
        scope.launch(Dispatchers.IO) {
            val info = SignalProfile(SignalTrust.okHttpClient(context))
                .fetch(account.authToken(), aci, profileKey)
            info.avatar?.let { avatarStore.save(aci, it) }
            val name = info.name ?: return@launch
            contactNames.put(aci, name)
            repo.conversationByExternal(SignalTransport.ID, aci)
                ?.let { repo.setConversationTitle(it.id, name) }
        }
    }

    /**
     * Backfill names for conversations created before they could be resolved:
     * group titles (we have the master key in the id) and 1:1 names already known.
     */
    private fun backfillNames() {
        scope.launch(Dispatchers.IO) {
            repo.conversationsForTransport(SignalTransport.ID).forEach { convo ->
                when {
                    convo.externalId.startsWith("group:") &&
                        (convo.title == "Signal group" || !avatarStore.has(convo.externalId)) -> {
                        if (resolvedGroups.add(convo.externalId)) {
                            val masterKey = runCatching {
                                Base64.decode(convo.externalId.removePrefix("group:"), Base64.NO_WRAP)
                            }.getOrNull() ?: return@forEach
                            resolveGroupName(masterKey, convo.id, convo.externalId)
                        }
                    }
                    convo.title == "Signal user" ->
                        contactNames.get(convo.externalId)?.let { repo.setConversationTitle(convo.id, it) }
                }
            }
        }
    }

    /** Fetch the group's title + avatar and rename the thread. Also caches member profile keys. */
    private fun resolveGroupName(masterKey: ByteArray, convoId: Long, externalId: String) {
        val aci = account.aci ?: return
        val pni = account.pni ?: return
        scope.launch(Dispatchers.IO) {
            val info = SignalGroups(SignalTrust.okHttpClient(context))
                .fetch(account.authToken(), aci, pni, masterKey, includeAvatar = true)
            info.memberProfileKeys.forEach { (memberAci, key) ->
                if (memberAci.equals(aci, ignoreCase = true)) {
                    if (account.profileKey == null) account.profileKey = key
                } else {
                    store.saveProfileKey(memberAci, key)
                }
            }
            info.avatar?.let { avatarStore.save(externalId, it) }
            info.title?.let { repo.setConversationTitle(convoId, it) }
        }
    }

    private val resolvedNames = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    )
    private val resolvedGroups = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    )
    // (sender.device:sentTs) we've already asked to resend — one retry receipt per message.
    private val retriedEnvelopes = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    )
    // How many times this process has failed the same server envelope. Reset when it is acknowledged.
    private val envelopeAttempts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Map a delivery or read receipt onto the outgoing row `out:<timestamp>`. */
    private suspend fun noteReceipt(timestamp: Long, read: Boolean) {
        val externalId = "out:$timestamp"
        val (current, next) = repo.inTransaction {
            val current = repo.statusByExternal(SignalTransport.ID, externalId)
            val next = statusAfterReceipt(current, read)
            if (next != null) repo.setStatusByExternal(SignalTransport.ID, externalId, next)
            current to next
        }
        signalInfo(
            "SignalReceiver",
            "ts=$timestamp stage=receipt kind=${if (read) "read" else "delivery"} " +
                "matched=${current != null} status=${next ?: current ?: "none"}",
        )
    }

    private fun hasSavedPlaintext(key: String): Boolean =
        store.hasPendingPlaintext(key) || pniStore?.hasPendingPlaintext(key) == true

    private fun ackRequest(ws: WebSocket, requestId: Long, status: Int) {
        val response = MiniProto.Writer().varint(1, requestId).varint(2, status.toLong())
            .string(3, if (status in 200..299) "OK" else "retry")
            .toByteArray()
        ws.send(MiniProto.Writer().varint(1, 2).bytes(3, response).toByteArray().toByteString())
    }

    /**
     * Signal pads plaintext with PushTransportDetails: message | 0x80 | 0x00*.
     * Strip trailing zeros, then the 0x80 delimiter.
     */
    /** A ServiceId binary (16-byte ACI, or 17-byte PNI with a 0x01 prefix) -> its UUID string. */
    private fun serviceIdToUuid(b: ByteArray): String? = runCatching {
        val raw = if (b.size == 17) b.copyOfRange(1, 17) else b
        if (raw.size != 16) return null
        val bb = java.nio.ByteBuffer.wrap(raw)
        java.util.UUID(bb.long, bb.long).toString()
    }.getOrNull()

    private fun stripPadding(padded: ByteArray): ByteArray {
        var i = padded.size - 1
        while (i >= 0 && padded[i].toInt() == 0x00) i--
        if (i < 0 || padded[i].toInt() and 0xFF != 0x80) return padded // unpadded
        return padded.copyOfRange(0, i)
    }

    companion object {
        private const val TAG = "SignalReceiver"
        private val UUID_RE =
            Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        private const val CHAT_WS = "wss://chat.signal.org"
        private const val USER_AGENT = "Relay/0.1 (Android; linked-device)"
        private const val KEEPALIVE_INTERVAL_MS = 20_000L
        private const val KEEPALIVE_TIMEOUT_MS = 10_000L

        private const val PREKEY_LOW_THRESHOLD = 20
        private const val TYPE_DOUBLE_RATCHET = 1
        private const val TYPE_PREKEY = 3
        private const val TYPE_RECEIPT = ENVELOPE_RECEIPT
        private const val TYPE_UNIDENTIFIED_SENDER = ENVELOPE_SEALED
        private const val PNI_REPAIR_UPLOADED = "repair.uploaded"

        // Signal production sealed-sender trust roots (from Signal-Android BuildConfig).
        private val TRUST_ROOTS = listOf(
            "BXu6QIKVz5MA8gstzfOgRQGqyLqOwNKHL6INkv3IHWMF",
            "BUkY0I+9+oPgDCn4+Ac6Iu813yvqkDr/ga8DzLxFxuk6",
        )
    }
}

/** True when Signal rejected the receive websocket handshake as unauthorized/unlinked. */
internal fun isSignalAuthRejected(httpCode: Int?): Boolean = httpCode == 401 || httpCode == 403

internal sealed class SignalReconnectAction {
    data object WaitForNetwork : SignalReconnectAction()
    data class DelayMs(val ms: Long) : SignalReconnectAction()
}

internal object SignalReconnectPolicy {
    const val INITIAL_DELAY_MS = 3_000L
    const val MAX_DELAY_MS = 30_000L

    fun nextDelayMs(consecutiveFailures: Int): Long {
        var delay = INITIAL_DELAY_MS
        repeat(consecutiveFailures.coerceIn(0, 10)) {
            delay = (delay * 2L).coerceAtMost(MAX_DELAY_MS)
        }
        return delay
    }

    fun onDisconnected(isOnline: Boolean, consecutiveFailures: Int): SignalReconnectAction =
        if (!isOnline) SignalReconnectAction.WaitForNetwork
        else SignalReconnectAction.DelayMs(nextDelayMs(consecutiveFailures))
}

/** Remaining ms to wait before sending the next keepalive probe, given the last inbound frame time. */
internal fun keepAliveWaitMs(nowMs: Long, lastInboundAtMs: Long, intervalMs: Long): Long {
    val elapsed = (nowMs - lastInboundAtMs).coerceAtLeast(0L)
    return (intervalMs - elapsed).coerceAtLeast(0L)
}

/** Unique externalId per attachment in a multi-attachment Signal DataMessage. */
internal fun signalAttachmentExternalId(baseExternalId: String, index: Int): String =
    if (index == 0) baseExternalId else "$baseExternalId#$index"

/** Build one or more message rows for a Signal DataMessage. Every attachment row keeps the
 *  original Signal [timestamp] so replies and reactions always address the true sent timestamp;
 *  display order is preserved by insertion row id order (`ORDER BY timestamp ASC, id ASC`). */
internal fun buildSignalAttachmentMessages(
    conversationId: Long,
    messageExternalId: String,
    messageSender: String,
    text: String,
    timestamp: Long,
    outgoing: Boolean,
    status: MessageStatus,
    attachments: List<Pair<String, String?>> = emptyList(),
    replyToExternalId: String? = null,
    replyToPreview: String? = null,
): List<MessageEntity> {
    val first = attachments.firstOrNull()
    val rows = ArrayList<MessageEntity>(maxOf(1, attachments.size))
    rows += MessageEntity(
        conversationId = conversationId,
        transportId = SignalTransport.ID,
        externalId = signalAttachmentExternalId(messageExternalId, 0),
        sender = messageSender,
        body = text,
        timestamp = timestamp,
        outgoing = outgoing,
        status = status,
        mediaPath = first?.first,
        mediaType = first?.second,
        replyToExternalId = replyToExternalId,
        replyToPreview = replyToPreview,
    )
    for (i in 1 until attachments.size) {
        val (path, type) = attachments[i]
        rows += MessageEntity(
            conversationId = conversationId,
            transportId = SignalTransport.ID,
            externalId = signalAttachmentExternalId(messageExternalId, i),
            sender = messageSender,
            body = "",
            timestamp = timestamp,
            outgoing = outgoing,
            status = status,
            mediaPath = path,
            mediaType = type,
        )
    }
    return rows
}
