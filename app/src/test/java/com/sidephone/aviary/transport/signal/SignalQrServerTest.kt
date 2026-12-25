package com.sidephone.aviary.transport.signal

import com.sidephone.aviary.ui.shouldCancelLinking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class SignalQrServerTest {

    private val realisticUri =
        "sgnl://linkdevice?uuid=3f2a9c1e-7b4d-4e8a-9f01-2c3d4e5f6a7b&pub_key=xiF81zKN6EOe%2BVSvCmXAG3bRLIfiPZjzTqkEX7oVcMsm"

    private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")

    private data class RawHttpResponse(
        val statusLine: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private fun readResponse(sock: Socket): RawHttpResponse {
        val bytes = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        val input = sock.getInputStream()
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            bytes.write(buf, 0, n)
        }
        val full = bytes.toString(Charsets.UTF_8.name())
        val split = full.indexOf("\r\n\r\n")
        val head = if (split >= 0) full.substring(0, split) else full
        val body = if (split >= 0) full.substring(split + 4) else ""
        val lines = head.split("\r\n")
        val statusLine = lines.firstOrNull().orEmpty()
        val headers = lines.drop(1)
            .mapNotNull { line ->
                val idx = line.indexOf(':')
                if (idx <= 0) null
                else line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim()
            }
            .toMap()
        return RawHttpResponse(statusLine, headers, body)
    }

    private fun sendRaw(port: Int, rawRequest: String): RawHttpResponse {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 3_000
            val out = sock.getOutputStream()
            out.write(rawRequest.toByteArray(Charsets.ISO_8859_1))
            out.flush()
            return readResponse(sock)
        }
    }

    @Test
    fun getAndHeadServeCrispSvgWithSecurityHeaders() {
        val server = SignalQrServer.start(realisticUri, loopback)
        try {
            assertTrue(server.port > 0)
            assertEquals(16, server.token.length)
            assertTrue(server.token.all { it.isLetterOrDigit() || it == '-' || it == '_' })
            assertEquals("http://127.0.0.1:${server.port}/${server.token}", server.url)

            val get = sendRaw(server.port, "GET /${server.token} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
            assertEquals("HTTP/1.1 200 OK", get.statusLine)
            assertEquals("text/html; charset=utf-8", get.headers["content-type"])
            assertEquals("default-src 'none'; style-src 'unsafe-inline'", get.headers["content-security-policy"])
            assertEquals("no-referrer", get.headers["referrer-policy"])
            assertEquals("no-store", get.headers["cache-control"])
            assertEquals("noindex", get.headers["x-robots-tag"])
            assertEquals("close", get.headers["connection"])
            assertEquals(get.body.toByteArray(Charsets.UTF_8).size.toString(), get.headers["content-length"])

            assertTrue(get.body.contains("<meta http-equiv=\"refresh\" content=\"30\">"))
            val headSection = get.body.substringAfter("<head>").substringBefore("</head>")
            assertTrue(headSection.contains("<meta http-equiv=\"refresh\" content=\"30\">"))
            assertTrue(get.body.contains("<title>Relay Signal QR code</title>"))
            assertTrue(get.body.contains("<svg "))
            assertTrue(get.body.contains("shape-rendering=\"crispEdges\""))
            assertTrue(get.body.contains("Scan with Signal: Settings, Linked devices, Link new device."))
            assertFalse(get.body.contains("<script", ignoreCase = true))
            // No external requests/URLs (only the standard SVG XML namespace URI).
            val bodyWithoutSvgNs = get.body.replace("xmlns=\"http://www.w3.org/2000/svg\"", "")
            assertFalse(bodyWithoutSvgNs.contains("http://", ignoreCase = true))
            assertFalse(bodyWithoutSvgNs.contains("https://", ignoreCase = true))
            // URI must never leak as text/HTML.
            assertFalse(get.body.contains("sgnl://"))
            assertFalse(get.body.contains("3f2a9c1e-7b4d-4e8a-9f01-2c3d4e5f6a7b"))

            System.getenv("RELAY_QR_DUMP")?.takeIf { it.isNotBlank() }?.let { dumpPath ->
                File(dumpPath).writeText(get.body, Charsets.UTF_8)
            }

            val head = sendRaw(server.port, "HEAD /${server.token} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
            assertEquals("HTTP/1.1 200 OK", head.statusLine)
            assertEquals(get.headers["content-length"], head.headers["content-length"])
            assertEquals(get.headers["content-security-policy"], head.headers["content-security-policy"])
            assertEquals("", head.body)
        } finally {
            server.stop()
            assertTrue(server.awaitStopped())
        }
    }

    @Test
    fun concurrentGetSucceedsQuicklyWhileIdleSocketIsHeldOpen() {
        val server = SignalQrServer.start(realisticUri, loopback)
        try {
            Socket("127.0.0.1", server.port).use { _ ->
                // Hold an idle preconnect socket open without sending any bytes.
                val startNanos = System.nanoTime()
                val res = sendRaw(server.port, "GET /${server.token} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
                assertEquals("HTTP/1.1 200 OK", res.statusLine)
                assertTrue("GET took ${elapsedMs}ms while idle socket was open", elapsedMs < 1_000L)
            }
        } finally {
            server.stop()
            assertTrue(server.awaitStopped())
        }
    }

    @Test
    fun getSucceedsWhileEightIdleSocketsAreHeldOpen() {
        val server = SignalQrServer.start(realisticUri, loopback)
        val idleSockets = mutableListOf<Socket>()
        try {
            repeat(8) {
                idleSockets += Socket("127.0.0.1", server.port)
            }
            val res = sendRaw(server.port, "GET /${server.token} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
            assertEquals("HTTP/1.1 200 OK", res.statusLine)
        } finally {
            for (sock in idleSockets) {
                runCatching { sock.close() }
            }
            server.stop()
            assertTrue(server.awaitStopped())
        }
    }

    @Test
    fun slowDripClientIsCutOffByOverallRequestDeadline() {
        val deadlineMs = 250L
        val server = SignalQrServer.start(realisticUri, loopback, requestDeadlineMs = deadlineMs)
        try {
            val request = "GET /${server.token} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
            val startNanos = System.nanoTime()
            var responseStatus = ""
            Socket("127.0.0.1", server.port).use { sock ->
                sock.soTimeout = 2_000
                val out = sock.getOutputStream()
                // Drip 1 byte every 60 ms; full request would take >2.5 s, well past the 250 ms deadline.
                runCatching {
                    for (b in request) {
                        out.write(b.toInt())
                        out.flush()
                        Thread.sleep(60L)
                    }
                }
                responseStatus = runCatching { readResponse(sock).statusLine }.getOrDefault("")
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
            assertNotEquals("HTTP/1.1 200 OK", responseStatus)
            assertTrue("Slow drip client was not cut off promptly (${elapsedMs}ms)", elapsedMs < 1_500L)

            // Normal GET still works immediately afterwards.
            val ok = sendRaw(server.port, "GET /${server.token} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
            assertEquals("HTTP/1.1 200 OK", ok.statusLine)
        } finally {
            server.stop()
            assertTrue(server.awaitStopped())
        }
    }

    @Test
    fun truncatedRequestWithoutTerminatorIsRejected() {
        val server = SignalQrServer.start(realisticUri, loopback)
        try {
            val res = Socket("127.0.0.1", server.port).use { sock ->
                sock.soTimeout = 2_000
                val out = sock.getOutputStream()
                out.write("GET /${server.token} HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
                sock.shutdownOutput()
                readResponse(sock)
            }
            assertEquals("HTTP/1.1 400 Bad Request", res.statusLine)
        } finally {
            server.stop()
            assertTrue(server.awaitStopped())
        }
    }

    @Test
    fun wrongPathReturns404AndNonGetHeadReturns405() {
        val server = SignalQrServer.start(realisticUri, loopback)
        try {
            assertEquals("HTTP/1.1 404 Not Found", sendRaw(server.port, "GET / HTTP/1.1\r\n\r\n").statusLine)
            assertEquals("HTTP/1.1 404 Not Found", sendRaw(server.port, "GET /wrong-token HTTP/1.1\r\n\r\n").statusLine)
            assertEquals("HTTP/1.1 404 Not Found", sendRaw(server.port, "GET /${server.token}/extra HTTP/1.1\r\n\r\n").statusLine)
            assertEquals("HTTP/1.1 404 Not Found", sendRaw(server.port, "GET /${server.token}?q=1 HTTP/1.1\r\n\r\n").statusLine)

            val post = sendRaw(server.port, "POST /${server.token} HTTP/1.1\r\nContent-Length: 0\r\n\r\n")
            assertEquals("HTTP/1.1 405 Method Not Allowed", post.statusLine)
            assertEquals("GET, HEAD", post.headers["allow"])
        } finally {
            server.stop()
            assertTrue(server.awaitStopped())
        }
    }

    @Test
    fun oversizedAndMalformedRequestsDoNotCrashServer() {
        val server = SignalQrServer.start(realisticUri, loopback)
        try {
            val oversized = "GET /${server.token} HTTP/1.1\r\nX-Pad: " + "A".repeat(9_000) + "\r\n\r\n"
            val r1 = sendRaw(server.port, oversized)
            assertEquals("HTTP/1.1 400 Bad Request", r1.statusLine)

            val malformed = "NOT_A_VALID_REQUEST_LINE\r\n\r\n"
            val r2 = sendRaw(server.port, malformed)
            assertEquals("HTTP/1.1 400 Bad Request", r2.statusLine)

            // Server stays alive and serves subsequent valid requests cleanly.
            val ok = sendRaw(server.port, "GET /${server.token} HTTP/1.1\r\n\r\n")
            assertEquals("HTTP/1.1 200 OK", ok.statusLine)
        } finally {
            server.stop()
            assertTrue(server.awaitStopped())
        }
    }

    @Test
    fun stopClosesSocketAndEndsAcceptAndWorkerThreads() {
        val server = SignalQrServer.start(realisticUri, loopback)
        val port = server.port
        assertEquals("HTTP/1.1 200 OK", sendRaw(port, "GET /${server.token} HTTP/1.1\r\n\r\n").statusLine)

        // Leave an active worker blocked on an idle client while stopping.
        val idle = Socket("127.0.0.1", port)
        try {
            Thread.sleep(50L)
            server.stop()
            assertTrue(server.awaitStopped())
        } finally {
            runCatching { idle.close() }
        }

        var connected = false
        try {
            Socket("127.0.0.1", port).use { connected = true }
        } catch (_: IOException) {
            connected = false
        }
        assertFalse(connected)
    }

    @Test
    fun stopReleasesListenSocketBeforeReturning() {
        repeat(200) { iteration ->
            val server = SignalQrServer.start(realisticUri, loopback)
            val port = server.port
            server.stop()
            var connected = false
            try {
                Socket("127.0.0.1", port).use { connected = true }
            } catch (_: IOException) {
                connected = false
            }
            assertFalse("Connected to stopped server on iteration $iteration (port $port)", connected)
            // Idempotent second stop call.
            server.stop()
            assertTrue(server.awaitStopped())
        }
    }

    @Test
    fun updateUriChangesServedQrWhileKeepingSameUrl() {
        val uri2 = "sgnl://linkdevice?uuid=99999999-aaaa-bbbb-cccc-dddddddddddd&pub_key=BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"
        val server = SignalQrServer.start(realisticUri, loopback)
        try {
            val urlBefore = server.url
            val body1 = sendRaw(server.port, "GET /${server.token} HTTP/1.1\r\n\r\n").body

            server.updateUri(uri2)
            assertEquals(urlBefore, server.url)
            val body2 = sendRaw(server.port, "GET /${server.token} HTTP/1.1\r\n\r\n").body
            assertNotEquals(body1, body2)
            assertTrue(body2.contains("<svg "))
        } finally {
            server.stop()
            assertTrue(server.awaitStopped())
        }
    }

    @Test
    fun selectLanIpv4PrefersWifiAndIgnoresCellularTunnelsAndNonPrivate() {
        val wifiAndEth = listOf(
            NetInterfaceInfo("rmnet_data0", isUp = true, isLoopback = false, listOf("10.20.30.40")),
            NetInterfaceInfo("ccmni0", isUp = true, isLoopback = false, listOf("10.1.2.3")),
            NetInterfaceInfo("tun0", isUp = true, isLoopback = false, listOf("10.8.0.2")),
            NetInterfaceInfo("p2p-wlan0-0", isUp = true, isLoopback = false, listOf("192.168.49.1")),
            NetInterfaceInfo("dummy0", isUp = true, isLoopback = false, listOf("192.168.99.1")),
            NetInterfaceInfo("lo", isUp = true, isLoopback = true, listOf("127.0.0.1")),
            NetInterfaceInfo("eth0", isUp = true, isLoopback = false, listOf("10.0.0.5")),
            NetInterfaceInfo("wlan0", isUp = true, isLoopback = false, listOf("169.254.1.2", "192.168.1.23")),
        )
        assertEquals("192.168.1.23", selectLanIpv4(wifiAndEth))

        // Falls back to eth0 when Wi-Fi is down or missing.
        val ethOnly = listOf(
            NetInterfaceInfo("wlan0", isUp = false, isLoopback = false, listOf("192.168.1.23")),
            NetInterfaceInfo("eth0", isUp = true, isLoopback = false, listOf("172.16.4.10")),
        )
        assertEquals("172.16.4.10", selectLanIpv4(ethOnly))

        // Rejects public, link-local, loopback, non-RFC1918 172.32, and cellular/tunnel interfaces.
        val noneValid = listOf(
            NetInterfaceInfo("lo", isUp = true, isLoopback = true, listOf("127.0.0.1")),
            NetInterfaceInfo("rmnet0", isUp = true, isLoopback = false, listOf("10.0.0.1")),
            NetInterfaceInfo("tun0", isUp = true, isLoopback = false, listOf("10.8.0.1")),
            NetInterfaceInfo("p2p0", isUp = true, isLoopback = false, listOf("192.168.49.1")),
            NetInterfaceInfo("wlan0", isUp = true, isLoopback = false, listOf("169.254.10.20", "8.8.8.8", "172.32.0.1")),
        )
        assertNull(selectLanIpv4(noneValid))
        assertNull(selectLanIpv4(emptyList()))
    }

    @Test
    fun holderSurvivesConfigChangeUpdatesInPlaceAndStopsOnLeave() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val holder = SignalQrServerHolder(scope = scope, bindAddressProvider = { loopback })
        try {
            val awaiting1 = SignalTransport.LinkState.AwaitingScan(realisticUri)
            holder.onLinkState(SignalTransport.LinkState.Connecting)
            assertNull(holder.shareUrl.value)

            holder.onLinkState(awaiting1)
            val url1 = holder.shareUrl.value
            assertNotNull(url1)
            val port = url1!!.substringAfter("127.0.0.1:").substringBefore("/").toInt()
            val token = url1.substringAfterLast("/")
            val html1 = sendRaw(port, "GET /$token HTTP/1.1\r\n\r\n").body

            // Config change: screen does not cancel linking, same AwaitingScan remains -> URL unchanged.
            assertFalse(shouldCancelLinking(changingConfigurations = true, awaiting1))
            holder.onLinkState(awaiting1)
            assertEquals(url1, holder.shareUrl.value)

            // New URI while still awaiting scan -> same URL, updated QR SVG.
            val awaiting2 = SignalTransport.LinkState.AwaitingScan(
                "sgnl://linkdevice?uuid=11111111-2222-3333-4444-555555555555&pub_key=CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC"
            )
            holder.onLinkState(awaiting2)
            assertEquals(url1, holder.shareUrl.value)
            val html2 = sendRaw(port, "GET /$token HTTP/1.1\r\n\r\n").body
            assertNotEquals(html1, html2)

            // Subsequent rotation -> still same token/port/URL, updated QR SVG again.
            val awaiting3 = SignalTransport.LinkState.AwaitingScan(
                "sgnl://linkdevice?uuid=22222222-3333-4444-5555-666666666666&pub_key=DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD"
            )
            holder.onLinkState(awaiting3)
            assertEquals(url1, holder.shareUrl.value)
            val html3 = sendRaw(port, "GET /$token HTTP/1.1\r\n\r\n").body
            assertNotEquals(html2, html3)
            assertTrue(html3.contains("<meta http-equiv=\"refresh\" content=\"30\">"))

            // Leaving AwaitingScan (e.g. Registering) stops server and clears URL.
            holder.onLinkState(SignalTransport.LinkState.Registering)
            assertNull(holder.shareUrl.value)
            var connected = false
            try {
                Socket("127.0.0.1", port).use { connected = true }
            } catch (_: IOException) {
                connected = false
            }
            assertFalse(connected)

            // Re-entering AwaitingScan starts a fresh server; real leave cancels and stops it.
            holder.onLinkState(awaiting1)
            val url2 = holder.shareUrl.value
            assertNotNull(url2)
            assertTrue(shouldCancelLinking(changingConfigurations = false, awaiting1))
            holder.stop()
            assertNull(holder.shareUrl.value)
        } finally {
            holder.stop()
            scope.cancel()
        }
    }

    @Test
    fun holderRetriesAndPublishesUrlWhenWifiConnectsAfterAwaitingScan() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val addr = AtomicReference<InetAddress?>(null)
        val holder = SignalQrServerHolder(
            scope = scope,
            retryIntervalMs = 50L,
            bindAddressProvider = { addr.get() },
        )
        try {
            holder.onLinkState(SignalTransport.LinkState.AwaitingScan(realisticUri))
            assertNull(holder.shareUrl.value)

            // Simulate Wi-Fi connecting later without a new link state emission.
            addr.set(loopback)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (holder.shareUrl.value == null && System.nanoTime() < deadline) {
                Thread.sleep(25L)
            }
            val url = holder.shareUrl.value
            assertNotNull("Expected holder to publish shareUrl after retry", url)

            val port = url!!.substringAfter("127.0.0.1:").substringBefore("/").toInt()
            val token = url.substringAfterLast("/")
            val res = sendRaw(port, "GET /$token HTTP/1.1\r\n\r\n")
            assertEquals("HTTP/1.1 200 OK", res.statusLine)
        } finally {
            holder.stop()
            scope.cancel()
        }
    }

    @Test
    fun holderReturnsNullWithoutCrashingWhenNoLanAddress() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val holder = SignalQrServerHolder(scope = scope, retryIntervalMs = 50L, bindAddressProvider = { null })
        try {
            holder.onLinkState(SignalTransport.LinkState.AwaitingScan(realisticUri))
            assertNull(holder.shareUrl.value)
        } finally {
            holder.stop()
            scope.cancel()
        }
    }

    @Test
    fun qrRetryDelayBacksOffFromInjectedIntervalUpToCap() {
        assertEquals(2_000L, qrRetryDelayMs(0))
        assertEquals(4_000L, qrRetryDelayMs(1))
        assertEquals(8_000L, qrRetryDelayMs(2))
        assertEquals(15_000L, qrRetryDelayMs(3))
        assertEquals(15_000L, qrRetryDelayMs(10))

        assertEquals(50L, qrRetryDelayMs(0, initialMs = 50L))
        assertEquals(100L, qrRetryDelayMs(1, initialMs = 50L))
        assertEquals(200L, qrRetryDelayMs(2, initialMs = 50L))
        assertEquals(400L, qrRetryDelayMs(3, initialMs = 50L))
        assertEquals(400L, qrRetryDelayMs(6, initialMs = 50L))
    }

    @Test
    fun coordinatorStaleCollectedAwaitingScanCannotRestartQrServerAfterCancel() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val holder = SignalQrServerHolder(scope = scope, bindAddressProvider = { loopback })
        val applied = CopyOnWriteArrayList<SignalTransport.LinkState>()
        val coordinator = LinkStateQrCoordinator(
            qrOnState = { state ->
                applied += state
                holder.onLinkState(state)
            },
            qrStop = holder::stop,
        )
        try {
            val awaitingReceived = CountDownLatch(1)
            val allowCollectorSync = CountDownLatch(1)
            val collectorDone = CountDownLatch(1)
            val collectorJob = scope.launch {
                coordinator.linkState.collect { emitted ->
                    if (emitted is SignalTransport.LinkState.AwaitingScan) {
                        awaitingReceived.countDown()
                        assertTrue(allowCollectorSync.await(2, TimeUnit.SECONDS))
                        coordinator.syncQrToCurrentState()
                        collectorDone.countDown()
                    }
                }
            }

            coordinator.setState(SignalTransport.LinkState.AwaitingScan(realisticUri))
            assertTrue("Collector never received AwaitingScan", awaitingReceived.await(2, TimeUnit.SECONDS))

            // Cancel while collector is paused holding the stale AwaitingScan value.
            val next = coordinator.cancelAndStopQr()
            assertEquals(SignalTransport.LinkState.Idle, next)
            assertEquals(SignalTransport.LinkState.Idle, coordinator.linkState.value)
            assertNull(holder.shareUrl.value)

            // Releasing the stale collector must apply the current Idle state, never restarting the server.
            allowCollectorSync.countDown()
            assertTrue("Collector never finished sync", collectorDone.await(2, TimeUnit.SECONDS))
            assertNull("Stale AwaitingScan must not restart QR server", holder.shareUrl.value)
            assertFalse(
                "Stale AwaitingScan must never be passed to qrOnState after cancel: $applied",
                applied.any { it is SignalTransport.LinkState.AwaitingScan },
            )
            collectorJob.cancel()

            // Control case: without cancel, syncQrToCurrentState starts the real server and serves HTTP 200.
            coordinator.setState(SignalTransport.LinkState.AwaitingScan(realisticUri))
            coordinator.syncQrToCurrentState()
            val url = holder.shareUrl.value
            assertNotNull("Control case must start QR server", url)
            val port = url!!.substringAfter("127.0.0.1:").substringBefore("/").toInt()
            val token = url.substringAfterLast("/")
            assertEquals("HTTP/1.1 200 OK", sendRaw(port, "GET /$token HTTP/1.1\r\n\r\n").statusLine)
        } finally {
            holder.stop()
            scope.cancel()
        }
    }

    @Test
    fun coordinatorCancelWaitsForInFlightQrSyncAndStopsServer() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val holder = SignalQrServerHolder(scope = scope, bindAddressProvider = { loopback })
        val syncEntered = CountDownLatch(1)
        val allowSyncExit = CountDownLatch(1)
        val coordinator = LinkStateQrCoordinator(
            qrOnState = { state ->
                holder.onLinkState(state)
                if (state is SignalTransport.LinkState.AwaitingScan) {
                    syncEntered.countDown()
                    assertTrue(allowSyncExit.await(2, TimeUnit.SECONDS))
                }
            },
            qrStop = holder::stop,
        )
        try {
            coordinator.setState(SignalTransport.LinkState.AwaitingScan(realisticUri))
            val syncError = AtomicReference<Throwable?>(null)
            val syncThread = Thread {
                try {
                    coordinator.syncQrToCurrentState()
                } catch (t: Throwable) {
                    syncError.set(t)
                }
            }.apply { start() }

            assertTrue("In-flight QR sync never entered qrOnState", syncEntered.await(2, TimeUnit.SECONDS))
            val activeUrl = holder.shareUrl.value
            assertNotNull(activeUrl)
            val port = activeUrl!!.substringAfter("127.0.0.1:").substringBefore("/").toInt()

            val cancelFinished = CountDownLatch(1)
            val cancelError = AtomicReference<Throwable?>(null)
            val cancelThread = Thread {
                try {
                    assertEquals(SignalTransport.LinkState.Idle, coordinator.cancelAndStopQr())
                    cancelFinished.countDown()
                } catch (t: Throwable) {
                    cancelError.set(t)
                }
            }.apply { start() }

            // Cancel must block until the in-flight qrOnState exits the coordinator lock.
            assertFalse("cancelAndStopQr must serialize with in-flight sync", cancelFinished.await(100, TimeUnit.MILLISECONDS))

            allowSyncExit.countDown()
            assertTrue("cancelAndStopQr never completed", cancelFinished.await(2, TimeUnit.SECONDS))
            syncThread.join(2_000L)
            cancelThread.join(2_000L)
            syncError.get()?.let { throw AssertionError("Sync thread threw", it) }
            cancelError.get()?.let { throw AssertionError("Cancel thread threw", it) }

            assertEquals(SignalTransport.LinkState.Idle, coordinator.linkState.value)
            assertNull(holder.shareUrl.value)
            var connected = false
            try {
                Socket("127.0.0.1", port).use { connected = true }
            } catch (_: IOException) {
                connected = false
            }
            assertFalse("QR server socket must be closed after serialized cancel", connected)
        } finally {
            holder.stop()
            scope.cancel()
        }
    }

    @Test
    fun coordinatorBeginLinkingAndResetPreventStaleOverridesAndPreserveTerminalStatesOnCancel() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val holder = SignalQrServerHolder(scope = scope, bindAddressProvider = { loopback })
        val applied = CopyOnWriteArrayList<SignalTransport.LinkState>()
        val coordinator = LinkStateQrCoordinator(
            qrOnState = { state ->
                applied += state
                holder.onLinkState(state)
            },
            qrStop = holder::stop,
        )
        val newUri =
            "sgnl://linkdevice?uuid=11111111-2222-3333-4444-555555555555&pub_key=CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC"
        try {
            // 1. beginLinking() transitions to Connecting and stops any prior QR server.
            coordinator.setState(SignalTransport.LinkState.AwaitingScan(realisticUri))
            coordinator.syncQrToCurrentState()
            assertNotNull(holder.shareUrl.value)

            coordinator.setState(SignalTransport.LinkState.Connecting)
            coordinator.stopQrUnlessAwaitingScan()
            assertNull(holder.shareUrl.value)

            // A delayed collector sync after Connecting must see Connecting (stopped), not old AwaitingScan.
            applied.clear()
            coordinator.syncQrToCurrentState()
            assertEquals(listOf<SignalTransport.LinkState>(SignalTransport.LinkState.Connecting), applied)
            assertNull(holder.shareUrl.value)

            // 2. If a fresh AwaitingScan already arrived before stopQrUnlessAwaitingScan(), do not tear it down.
            coordinator.setState(SignalTransport.LinkState.AwaitingScan(newUri))
            coordinator.syncQrToCurrentState()
            val freshUrl = holder.shareUrl.value
            assertNotNull(freshUrl)
            coordinator.stopQrUnlessAwaitingScan()
            assertEquals(freshUrl, holder.shareUrl.value)

            // 3. cancelAndStopQr() preserves Registering and Linked while still stopping the QR server.
            coordinator.setState(SignalTransport.LinkState.Registering)
            assertEquals(SignalTransport.LinkState.Registering, coordinator.cancelAndStopQr())
            assertEquals(SignalTransport.LinkState.Registering, coordinator.linkState.value)
            assertNull(holder.shareUrl.value)

            val linked = SignalTransport.LinkState.Linked("+15550100", 2)
            coordinator.setState(linked)
            assertEquals(linked, coordinator.cancelAndStopQr())
            assertEquals(linked, coordinator.linkState.value)

            // 4. resetAndStopQr() always resets to Idle and stops the server, and delayed sync stays Idle.
            coordinator.setState(SignalTransport.LinkState.AwaitingScan(newUri))
            coordinator.syncQrToCurrentState()
            assertNotNull(holder.shareUrl.value)
            coordinator.resetAndStopQr()
            assertEquals(SignalTransport.LinkState.Idle, coordinator.linkState.value)
            assertNull(holder.shareUrl.value)
            coordinator.syncQrToCurrentState()
            assertNull(holder.shareUrl.value)
        } finally {
            holder.stop()
            scope.cancel()
        }
    }
}
