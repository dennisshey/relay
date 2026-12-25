package com.sidephone.aviary.transport.signal

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.sidephone.aviary.ui.isValidSignalLinkUri
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val QUIET_ZONE_MODULES = 4
private const val DEFAULT_REQUEST_DEADLINE_MS = 5_000L
private const val DEFAULT_MAX_WORKERS = 16
private const val STOP_JOIN_TIMEOUT_MS = 2_000L
private const val DEFAULT_RETRY_INTERVAL_MS = 2_000L
private const val DEFAULT_MAX_RETRY_INTERVAL_MS = 15_000L
private const val MAX_REQUEST_BYTES = 8 * 1024
private const val TOKEN_BYTES = 12
private val WIFI_PREFIXES = listOf("wlan", "wifi", "swlan", "ap")
private val IGNORED_PREFIXES = listOf(
    "rmnet", "r_rmnet", "ccmni", "tun", "tap", "ppp", "p2p", "dummy",
    "lo", "v4-", "clat", "ipsec", "wg", "utun", "tailscale", "docker", "br-", "virbr",
)

/** Snapshot of a network interface used for pure, testable LAN IPv4 selection. */
internal data class NetInterfaceInfo(
    val name: String,
    val isUp: Boolean,
    val isLoopback: Boolean,
    val ipv4Addresses: List<String>,
)

/** Select the best RFC1918 LAN IPv4 address, preferring Wi-Fi over wired and ignoring cellular/tunnels. */
internal fun selectLanIpv4(interfaces: List<NetInterfaceInfo>): String? {
    var bestPriority = Int.MAX_VALUE
    var bestIp: String? = null
    for (iface in interfaces) {
        if (!iface.isUp || iface.isLoopback) continue
        val lower = iface.name.lowercase(Locale.US)
        if (IGNORED_PREFIXES.any { lower.startsWith(it) }) continue
        val priority = if (WIFI_PREFIXES.any { lower.startsWith(it) }) 0 else 1
        if (priority >= bestPriority) continue
        val ip = iface.ipv4Addresses.firstOrNull(::isPrivateLanIpv4) ?: continue
        bestPriority = priority
        bestIp = ip
        if (priority == 0) break
    }
    return bestIp
}

internal fun isPrivateLanIpv4(ip: String): Boolean {
    val parts = ip.split('.')
    if (parts.size != 4) return false
    val octets = IntArray(4)
    for (i in 0 until 4) {
        val v = parts[i].toIntOrNull() ?: return false
        if (v !in 0..255) return false
        octets[i] = v
    }
    val a = octets[0]
    val b = octets[1]
    return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
}

internal fun discoverLanIpv4(): String? = runCatching {
    val list = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().map { iface ->
        val ips = iface.inetAddresses.toList()
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
        NetInterfaceInfo(
            name = iface.name.orEmpty(),
            isUp = runCatching { iface.isUp }.getOrDefault(false),
            isLoopback = runCatching { iface.isLoopback }.getOrDefault(true),
            ipv4Addresses = ips,
        )
    }
    selectLanIpv4(list)
}.getOrNull()

/** Render a self-contained HTML page with a crisp inline SVG QR code for [uri]. Zero JS; [uri] is never placed as text. */
internal fun renderQrPageHtml(uri: String): String {
    val hints = mapOf(
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
        EncodeHintType.MARGIN to 0,
    )
    val matrix = QRCodeWriter().encode(uri, BarcodeFormat.QR_CODE, 0, 0, hints)
    val size = matrix.width
    val total = size + QUIET_ZONE_MODULES * 2
    val path = StringBuilder(size * size)
    for (y in 0 until size) {
        var x = 0
        while (x < size) {
            if (!matrix.get(x, y)) {
                x++
                continue
            }
            val start = x
            while (x < size && matrix.get(x, y)) x++
            val run = x - start
            path.append('M').append(start + QUIET_ZONE_MODULES)
                .append(',').append(y + QUIET_ZONE_MODULES)
                .append('h').append(run)
                .append("v1h-").append(run).append('z')
        }
    }
    return """<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="refresh" content="30">
<title>Relay Signal QR code</title>
<style>
*{box-sizing:border-box;margin:0;padding:0}
html,body{height:100%;background:#f5f5f7;color:#1c1c1e;font-family:system-ui,-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif}
main{min-height:100%;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:20px;padding:24px;text-align:center}
svg{display:block;width:min(85vmin,calc(100vh - 104px),calc(100vw - 48px));height:min(85vmin,calc(100vh - 104px),calc(100vw - 48px));background:#fff;border-radius:12px;box-shadow:0 1px 3px rgba(0,0,0,.08)}
p{font-size:16px;line-height:1.4;color:#3c3c43}
</style>
</head>
<body>
<main>
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 $total $total" shape-rendering="crispEdges" role="img" aria-label="Signal linking QR code"><rect width="$total" height="$total" fill="#fff"/><path fill="#000" d="$path"/></svg>
<p>Scan with Signal: Settings, Linked devices, Link new device.</p>
</main>
</body>
</html>
"""
}

/**
 * Tiny temporary HTTP/1.1 server serving the large Signal linking QR page on the phone's LAN IP.
 * Uses plain JVM sockets so it runs directly in JVM unit tests. Never logs the URI or token.
 */
internal class SignalQrServer private constructor(
    private val serverSocket: ServerSocket,
    val token: String,
    val host: String,
    initialHtml: ByteArray,
    private val requestDeadlineMs: Long,
    maxWorkers: Int,
) {
    val port: Int = serverSocket.localPort
    val url: String = "http://$host:$port/$token"

    private val expectedPathBytes = "/$token".toByteArray(Charsets.UTF_8)
    private val stopped = AtomicBoolean(false)
    @Volatile private var pageBytes: ByteArray = initialHtml
    private val activeClients = ConcurrentHashMap.newKeySet<Socket>()
    private val workerSeq = AtomicInteger(0)

    private val workers = ThreadPoolExecutor(
        0,
        maxWorkers,
        15L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ThreadFactory { task ->
            Thread(task, "signal-qr-worker-${workerSeq.incrementAndGet()}").apply { isDaemon = true }
        },
    )

    private val acceptThread = Thread(::acceptLoop, "signal-qr-server").apply {
        isDaemon = true
        start()
    }

    fun updateUri(uri: String) {
        pageBytes = renderQrPageHtml(uri).toByteArray(Charsets.UTF_8)
    }

    fun stop() {
        if (stopped.compareAndSet(false, true)) {
            runCatching { serverSocket.close() }
            workers.shutdownNow()
            for (client in activeClients) {
                runCatching { client.close() }
            }
            activeClients.clear()
        }
        if (Thread.currentThread() !== acceptThread) {
            try {
                acceptThread.join(STOP_JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    internal fun awaitStopped(timeoutMs: Long = 2_000): Boolean {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        if (Thread.currentThread() !== acceptThread) {
            acceptThread.join(timeoutMs)
        }
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).coerceAtLeast(1L)
        val poolTerminated = workers.awaitTermination(remainingMs, TimeUnit.MILLISECONDS)
        return !acceptThread.isAlive && poolTerminated
    }

    private fun acceptLoop() {
        try {
            while (!stopped.get()) {
                val client = try {
                    serverSocket.accept()
                } catch (_: IOException) {
                    break
                }
                val acceptedNanos = System.nanoTime()
                activeClients.add(client)
                if (stopped.get()) {
                    activeClients.remove(client)
                    runCatching { client.close() }
                    break
                }
                try {
                    workers.execute {
                        try {
                            handleClient(client, acceptedNanos)
                        } catch (_: IOException) {
                            // Client timed out or closed early.
                        } finally {
                            activeClients.remove(client)
                            runCatching { client.close() }
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    activeClients.remove(client)
                    runCatching { client.close() }
                }
            }
        } finally {
            runCatching { serverSocket.close() }
        }
    }

    private fun handleClient(client: Socket, acceptedNanos: Long) {
        val deadlineNanos = acceptedNanos + TimeUnit.MILLISECONDS.toNanos(requestDeadlineMs)
        val head = readRequestHead(client, client.getInputStream(), deadlineNanos)
        val out = client.getOutputStream()
        when (head) {
            ReadResult.Eof,
            ReadResult.TimedOut -> return
            ReadResult.Truncated,
            ReadResult.TooLarge -> {
                runCatching { writeStatus(out, "400 Bad Request") }
                return
            }
            is ReadResult.Head -> {
                val firstLine = head.text.lineSequence().firstOrNull()?.trimEnd('\r').orEmpty()
                val parts = firstLine.split(' ')
                if (parts.size != 3 || !parts[1].startsWith("/") || !parts[2].startsWith("HTTP/1.")) {
                    writeStatus(out, "400 Bad Request")
                    return
                }
                val method = parts[0]
                if (method.isEmpty() || !method.all { it in 'A'..'Z' }) {
                    writeStatus(out, "400 Bad Request")
                    return
                }
                if (method != "GET" && method != "HEAD") {
                    writeStatus(out, "405 Method Not Allowed", extraHeader = "Allow: GET, HEAD\r\n")
                    return
                }
                val pathBytes = parts[1].toByteArray(Charsets.UTF_8)
                if (!MessageDigest.isEqual(pathBytes, expectedPathBytes)) {
                    writeStatus(out, "404 Not Found")
                    return
                }
                writePage(out, pageBytes, includeBody = method == "GET")
            }
        }
    }

    private sealed interface ReadResult {
        data object Eof : ReadResult
        data object TimedOut : ReadResult
        data object Truncated : ReadResult
        data object TooLarge : ReadResult
        data class Head(val text: String) : ReadResult
    }

    private fun readRequestHead(client: Socket, input: InputStream, deadlineNanos: Long): ReadResult {
        val buf = ByteArrayOutputStream(256)
        val chunk = ByteArray(1024)
        var b0 = 0
        var b1 = 0
        var b2 = 0
        var b3 = 0
        while (true) {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
            if (remainingMs <= 0L) return ReadResult.TimedOut
            client.soTimeout = remainingMs.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
            val n = try {
                input.read(chunk)
            } catch (_: SocketTimeoutException) {
                return ReadResult.TimedOut
            }
            if (n == -1) {
                return if (buf.size() == 0) ReadResult.Eof else ReadResult.Truncated
            }
            for (i in 0 until n) {
                if (buf.size() >= MAX_REQUEST_BYTES) return ReadResult.TooLarge
                val next = chunk[i].toInt() and 0xFF
                buf.write(next)
                b0 = b1
                b1 = b2
                b2 = b3
                b3 = next
                val crlfcrlf = b0 == '\r'.code && b1 == '\n'.code && b2 == '\r'.code && b3 == '\n'.code
                val lflf = b2 == '\n'.code && b3 == '\n'.code
                if (crlfcrlf || lflf) {
                    return ReadResult.Head(buf.toString(Charsets.ISO_8859_1.name()))
                }
            }
        }
    }

    private fun writePage(out: OutputStream, body: ByteArray, includeBody: Boolean) {
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Robots-Tag: noindex\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        out.write(headers)
        if (includeBody) out.write(body)
        out.flush()
    }

    private fun writeStatus(out: OutputStream, status: String, extraHeader: String = "") {
        val response = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Robots-Tag: noindex\r\n")
            if (extraHeader.isNotEmpty()) append(extraHeader)
            append("Content-Length: 0\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        out.write(response)
        out.flush()
    }

    companion object {
        private val rng = SecureRandom()

        fun start(
            uri: String,
            bindAddress: InetAddress,
            requestDeadlineMs: Long = DEFAULT_REQUEST_DEADLINE_MS,
            maxWorkers: Int = DEFAULT_MAX_WORKERS,
        ): SignalQrServer {
            val html = renderQrPageHtml(uri).toByteArray(Charsets.UTF_8)
            val raw = ByteArray(TOKEN_BYTES)
            rng.nextBytes(raw)
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
            val host = requireNotNull(bindAddress.hostAddress) { "bind address has no host" }
            val socket = ServerSocket(0, 8, bindAddress)
            return SignalQrServer(socket, token, host, html, requestDeadlineMs, maxWorkers)
        }
    }
}

/**
 * App-scoped controller tying [SignalQrServer] to [SignalTransport.LinkState].
 * Keeps the server alive across configuration changes while in [SignalTransport.LinkState.AwaitingScan],
 * updates the QR in place if the URI changes, retries periodically if no LAN IP is available yet,
 * and closes the socket on any other state or [stop].
 */
internal class SignalQrServerHolder(
    private val scope: CoroutineScope,
    private val retryIntervalMs: Long = DEFAULT_RETRY_INTERVAL_MS,
    private val retryDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val bindAddressProvider: () -> InetAddress? = { discoverLanIpv4()?.let(InetAddress::getByName) },
) {
    private val _shareUrl = MutableStateFlow<String?>(null)
    val shareUrl: StateFlow<String?> = _shareUrl

    private var server: SignalQrServer? = null
    private var currentUri: String? = null
    private var pendingUri: String? = null
    private var retryJob: Job? = null

    @Synchronized
    fun onLinkState(state: SignalTransport.LinkState) {
        if (state is SignalTransport.LinkState.AwaitingScan && isValidSignalLinkUri(state.uri)) {
            val existing = server
            if (existing != null) {
                if (currentUri != state.uri) {
                    runCatching { existing.updateUri(state.uri) }
                        .onSuccess { currentUri = state.uri }
                        .onFailure { stop() }
                }
                return
            }
            pendingUri = state.uri
            if (!tryStartLocked(state.uri)) {
                ensureRetryLocked()
            }
        } else {
            stop()
        }
    }

    @Synchronized
    private fun tryStartLocked(uri: String): Boolean {
        if (server != null) return true
        val bindAddr = runCatching { bindAddressProvider() }.getOrNull() ?: return false
        val started = runCatching { SignalQrServer.start(uri, bindAddr) }.getOrNull() ?: return false
        server = started
        currentUri = uri
        pendingUri = null
        retryJob?.cancel()
        retryJob = null
        _shareUrl.value = started.url
        return true
    }

    @Synchronized
    private fun retryOnce(): Boolean {
        val uri = pendingUri ?: return true
        return tryStartLocked(uri)
    }

    private fun ensureRetryLocked() {
        if (retryJob?.isActive == true) return
        retryJob = scope.launch(retryDispatcher) {
            var attempt = 0
            while (isActive) {
                delay(qrRetryDelayMs(attempt, retryIntervalMs))
                attempt++
                if (retryOnce()) break
            }
        }
    }

    @Synchronized
    fun stop() {
        retryJob?.cancel()
        retryJob = null
        pendingUri = null
        server?.stop()
        server = null
        currentUri = null
        _shareUrl.value = null
    }
}

internal fun qrRetryDelayMs(
    attempt: Int,
    initialMs: Long = DEFAULT_RETRY_INTERVAL_MS,
    maxMs: Long = minOf(DEFAULT_MAX_RETRY_INTERVAL_MS, initialMs.coerceAtLeast(1L) * 8L).coerceAtLeast(initialMs),
): Long {
    var delay = initialMs.coerceAtLeast(1L)
    repeat(attempt.coerceIn(0, 10)) {
        delay = (delay * 2L).coerceAtMost(maxMs)
    }
    return delay
}
