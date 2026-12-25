package com.sidephone.aviary.transport.signal

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class SignalProvisioningTest {

    // ---- Pure helper tests ----

    @Test
    fun provisioningSessionsToEvictEnforcesMaxOpen() {
        assertEquals(emptyList<Long>(), provisioningSessionsToEvict(emptyList(), maxOpen = 2))
        assertEquals(emptyList<Long>(), provisioningSessionsToEvict(listOf(1L), maxOpen = 2))
        assertEquals(listOf(1L), provisioningSessionsToEvict(listOf(1L, 2L), maxOpen = 2))
        assertEquals(listOf(1L, 2L), provisioningSessionsToEvict(listOf(1L, 2L, 3L), maxOpen = 2))
    }

    @Test
    fun provisioningBackoffIsBoundedExponential() {
        assertEquals(0L, provisioningBackoffMs(0))
        assertEquals(2_000L, provisioningBackoffMs(1))
        assertEquals(4_000L, provisioningBackoffMs(2))
        assertEquals(8_000L, provisioningBackoffMs(3))
        assertEquals(15_000L, provisioningBackoffMs(4))
        assertEquals(15_000L, provisioningBackoffMs(5))
        assertEquals(15_000L, provisioningBackoffMs(20))
    }

    @Test
    fun onProvisioningSessionEndedDecidesIgnoreReplaceOrFail() {
        // Non-newest session closing or failing is always ignored (never fails or replaces).
        assertEquals(
            ProvisioningCloseAction.Ignore,
            onProvisioningSessionEnded(
                closedId = 1L, newestId = 2L, hadAddress = true, isFailure = false, consecutiveFailures = 4,
            ),
        )
        assertEquals(
            ProvisioningCloseAction.Ignore,
            onProvisioningSessionEnded(
                closedId = 1L, newestId = 2L, hadAddress = false, isFailure = true, consecutiveFailures = 4,
            ),
        )

        // Newest session closing cleanly after /v1/address replaces immediately without incrementing failures.
        assertEquals(
            ProvisioningCloseAction.Replace(delayMs = 0L, consecutiveFailures = 0),
            onProvisioningSessionEnded(
                closedId = 2L, newestId = 2L, hadAddress = true, isFailure = false, consecutiveFailures = 0,
            ),
        )

        // Newest session failing or closing before /v1/address backs off and counts toward the limit.
        assertEquals(
            ProvisioningCloseAction.Replace(delayMs = 2_000L, consecutiveFailures = 1),
            onProvisioningSessionEnded(
                closedId = 2L, newestId = 2L, hadAddress = false, isFailure = false, consecutiveFailures = 0,
            ),
        )
        assertEquals(
            ProvisioningCloseAction.Replace(delayMs = 8_000L, consecutiveFailures = 3),
            onProvisioningSessionEnded(
                closedId = 2L, newestId = 2L, hadAddress = true, isFailure = true, consecutiveFailures = 2,
            ),
        )

        // Reaching maxFailures transitions to Failed with the exact user-facing message.
        assertEquals(
            ProvisioningCloseAction.Fail("Couldn't reach Signal. Check the connection and try again."),
            onProvisioningSessionEnded(
                closedId = 2L, newestId = 2L, hadAddress = false, isFailure = true, consecutiveFailures = 4,
            ),
        )
    }

    @Test
    fun buildKeepAliveFrameMatchesSignalRequestWireShape() {
        val frame = buildKeepAliveFrame(requestId = 42L)
        val msg = MiniProto.parse(frame)
        assertEquals(1L, MiniProto.varintField(msg, 1))
        val reqBytes = MiniProto.bytesField(msg, 2)
        assertNotNull(reqBytes)
        val req = MiniProto.parse(reqBytes!!)
        assertEquals("GET", MiniProto.stringField(req, 1))
        assertEquals("/v1/keepalive", MiniProto.stringField(req, 2))
        assertEquals(42L, MiniProto.varintField(req, 4))
    }

    @Test
    fun buildSignalLinkUriUsesUnpaddedStandardBase64AndUrlEncoding() {
        // Choose bytes whose standard Base64 contains '+', '/', and would have '=' padding.
        val key = byteArrayOf(0x05) + ByteArray(32) { i -> if (i % 2 == 0) 0xFB.toByte() else 0xFF.toByte() }
        val uri = buildSignalLinkUri("uuid-1234", key)
        assertTrue(uri.startsWith("sgnl://linkdevice?uuid=uuid-1234&pub_key="))
        val pubKeyParam = uri.substringAfter("pub_key=")
        assertFalse(pubKeyParam.contains("="))
        assertFalse(pubKeyParam.contains("%3D", ignoreCase = true))
        assertTrue(pubKeyParam.contains("%2B") || pubKeyParam.contains("%2F"))
    }

    @Test
    fun isSignalAuthRejectedMatchesOnly401And403() {
        assertTrue(isSignalAuthRejected(401))
        assertTrue(isSignalAuthRejected(403))

        assertFalse(isSignalAuthRejected(null))
        assertFalse(isSignalAuthRejected(500))
        assertFalse(isSignalAuthRejected(502))
        assertFalse(isSignalAuthRejected(503))
        assertFalse(isSignalAuthRejected(429))
        assertFalse(isSignalAuthRejected(404))
    }

    @Test
    fun isLinkingInProgressMatchesOnlyActiveLinkingStates() {
        val awaiting = SignalTransport.LinkState.AwaitingScan("sgnl://linkdevice?uuid=u&pub_key=k")
        val linked = SignalTransport.LinkState.Linked("+15550100", 2)
        val failed = SignalTransport.LinkState.Failed("timeout")

        assertTrue(isLinkingInProgress(SignalTransport.LinkState.Connecting))
        assertTrue(isLinkingInProgress(awaiting))
        assertTrue(isLinkingInProgress(SignalTransport.LinkState.Registering))

        assertFalse(isLinkingInProgress(SignalTransport.LinkState.Idle))
        assertFalse(isLinkingInProgress(linked))
        assertFalse(isLinkingInProgress(failed))
    }

    @Test
    fun shouldResumeReceivingAfterLinkingResumesOnlyOnIdleOrFailedWhenRegisteredAndNotRejected() {
        val awaiting = SignalTransport.LinkState.AwaitingScan("sgnl://linkdevice?uuid=u&pub_key=k")
        val linked = SignalTransport.LinkState.Linked("+15550100", 2)
        val failed = SignalTransport.LinkState.Failed("registration failed")
        val allStates = listOf(
            SignalTransport.LinkState.Idle,
            SignalTransport.LinkState.Connecting,
            awaiting,
            SignalTransport.LinkState.Registering,
            linked,
            failed,
        )

        // Registered and not auth-rejected: resume only on Idle (cancelled) and Failed.
        assertTrue(shouldResumeReceivingAfterLinking(SignalTransport.LinkState.Idle, isRegistered = true, authRejected = false))
        assertTrue(shouldResumeReceivingAfterLinking(failed, isRegistered = true, authRejected = false))
        assertFalse(shouldResumeReceivingAfterLinking(SignalTransport.LinkState.Connecting, isRegistered = true, authRejected = false))
        assertFalse(shouldResumeReceivingAfterLinking(awaiting, isRegistered = true, authRejected = false))
        assertFalse(shouldResumeReceivingAfterLinking(SignalTransport.LinkState.Registering, isRegistered = true, authRejected = false))
        assertFalse(shouldResumeReceivingAfterLinking(linked, isRegistered = true, authRejected = false))

        // Unregistered: never resume.
        for (state in allStates) {
            assertFalse(
                "Unregistered account must not resume for $state",
                shouldResumeReceivingAfterLinking(state, isRegistered = false, authRejected = false),
            )
        }

        // Auth-rejected (401/403): never resume even if registered.
        for (state in allStates) {
            assertFalse(
                "Auth-rejected account must not resume for $state",
                shouldResumeReceivingAfterLinking(state, isRegistered = true, authRejected = true),
            )
        }
    }

    // ---- ProvisioningSessionManager lifecycle tests ----

    @Test
    fun rotationKeepsPreviousSocketOpenAndEvictsOldestAboveTwo() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sockets = CopyOnWriteArrayList<FakeWebSocket>()
        val states = CopyOnWriteArrayList<SignalTransport.LinkState>()
        val manager = ProvisioningSessionManager(
            scope = scope,
            openWebSocket = { listener -> FakeWebSocket(listener).also { sockets += it } },
            onState = { states += it },
            onProvisionMessage = {},
            rotateIntervalMs = 80L,
            keepAliveIntervalMs = 10_000L,
        )
        try {
            manager.start()
            awaitCondition { sockets.size >= 1 }
            sockets[0].deliverOpen()
            sockets[0].deliverMessage(addressFrame("uuid-1", 1L))
            awaitCondition { states.any { it is SignalTransport.LinkState.AwaitingScan && it.uri.contains("uuid-1") } }

            // Wait for 1st rotation -> socket 2 opens, socket 1 stays open.
            awaitCondition { sockets.size >= 2 }
            assertFalse("Previous socket must stay open during overlap", sockets[0].closed.get())
            sockets[1].deliverOpen()
            sockets[1].deliverMessage(addressFrame("uuid-2", 2L))
            awaitCondition { states.any { it is SignalTransport.LinkState.AwaitingScan && it.uri.contains("uuid-2") } }

            // Wait for 2nd rotation -> socket 3 opens, socket 1 is evicted/closed, socket 2 stays open.
            awaitCondition { sockets.size >= 3 }
            assertTrue("Oldest socket must be closed when 3rd opens", sockets[0].closed.get())
            assertFalse("Second socket must stay open during overlap", sockets[1].closed.get())
        } finally {
            manager.cancel()
            scope.cancel()
        }
    }

    @Test
    fun keepAliveSendsOnOpenSocketAndStopsWhenClosed() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sockets = CopyOnWriteArrayList<FakeWebSocket>()
        val manager = ProvisioningSessionManager(
            scope = scope,
            openWebSocket = { listener -> FakeWebSocket(listener).also { sockets += it } },
            onState = {},
            onProvisionMessage = {},
            rotateIntervalMs = 10_000L,
            keepAliveIntervalMs = 30L,
        )
        try {
            manager.start()
            awaitCondition { sockets.size == 1 }
            val ws = sockets[0]
            ws.deliverOpen()
            awaitCondition { ws.sentKeepAlivePaths().isNotEmpty() }
            assertTrue(ws.sentKeepAlivePaths().all { it == "/v1/keepalive" })

            manager.cancel()
            assertTrue(ws.closed.get())
            val countAfterCancel = ws.sentFrames.size
            Thread.sleep(90L)
            assertEquals(countAfterCancel, ws.sentFrames.size)
        } finally {
            manager.cancel()
            scope.cancel()
        }
    }

    @Test
    fun messageOnOlderSocketDecryptsWithItsOwnCryptoAndClosesNewer() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sockets = CopyOnWriteArrayList<FakeWebSocket>()
        val cryptos = CopyOnWriteArrayList<ProvisioningCrypto>()
        val states = CopyOnWriteArrayList<SignalTransport.LinkState>()
        val received = CopyOnWriteArrayList<List<MiniProto.Field>>()
        val manager = ProvisioningSessionManager(
            scope = scope,
            openWebSocket = { listener -> FakeWebSocket(listener).also { sockets += it } },
            onState = { states += it },
            onProvisionMessage = { received += it },
            cryptoFactory = { ProvisioningCrypto().also { cryptos += it } },
            rotateIntervalMs = 60L,
            keepAliveIntervalMs = 10_000L,
        )
        try {
            manager.start()
            awaitCondition { sockets.size >= 1 }
            sockets[0].deliverOpen()
            sockets[0].deliverMessage(addressFrame("uuid-old", 1L))

            // Wait for rotation so socket 2 is now newest while socket 1 remains open.
            awaitCondition { sockets.size >= 2 }
            sockets[1].deliverOpen()
            sockets[1].deliverMessage(addressFrame("uuid-new", 2L))
            awaitCondition { states.any { it is SignalTransport.LinkState.AwaitingScan && it.uri.contains("uuid-new") } }

            // Primary scans the OLD QR (socket 1 / cryptos[0])!
            val provisionPayload = MiniProto.Writer()
                .string(3, "+15550199")
                .string(4, "prov-code-42")
                .toByteArray()
            val msgFrame = encryptedProvisionMessageFrame(
                recipientPubSignalEncoded = cryptos[0].publicKeySignalEncoded(),
                plaintext = provisionPayload,
                requestId = 99L,
            )
            sockets[0].deliverMessage(msgFrame)

            awaitCondition { received.size == 1 }
            assertEquals("+15550199", MiniProto.stringField(received[0], 3))
            assertEquals("prov-code-42", MiniProto.stringField(received[0], 4))
            assertTrue("Other provisioning socket must close immediately", sockets[1].closed.get())
            assertTrue("Winning socket must close after handling message", sockets[0].closed.get())

            // Late closes/failures on either socket must not emit Failed or open a replacement.
            val stateCountBefore = states.size
            val socketCountBefore = sockets.size
            sockets[1].deliverFailure(IOException("late failure"))
            sockets[0].deliverClosed(1000, "done")
            Thread.sleep(100L)
            assertEquals(stateCountBefore, states.size)
            assertEquals(socketCountBefore, sockets.size)
        } finally {
            manager.cancel()
            scope.cancel()
        }
    }

    @Test
    fun nonNewestCloseIsIgnoredAndNewestCleanCloseReplacesPromptly() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sockets = CopyOnWriteArrayList<FakeWebSocket>()
        val states = CopyOnWriteArrayList<SignalTransport.LinkState>()
        val manager = ProvisioningSessionManager(
            scope = scope,
            openWebSocket = { listener -> FakeWebSocket(listener).also { sockets += it } },
            onState = { states += it },
            onProvisionMessage = {},
            rotateIntervalMs = 70L,
            keepAliveIntervalMs = 10_000L,
        )
        try {
            manager.start()
            awaitCondition { sockets.size >= 1 }
            sockets[0].deliverOpen()
            sockets[0].deliverMessage(addressFrame("uuid-1", 1L))

            awaitCondition { sockets.size >= 2 }
            sockets[1].deliverOpen()
            sockets[1].deliverMessage(addressFrame("uuid-2", 2L))
            awaitCondition { states.lastOrNull() == SignalTransport.LinkState.AwaitingScan(states.filterIsInstance<SignalTransport.LinkState.AwaitingScan>().last().uri) && (states.last() as SignalTransport.LinkState.AwaitingScan).uri.contains("uuid-2") }

            // Older socket closes with idle timeout 1001: must be dropped silently (no Failed, no immediate replacement).
            sockets[0].deliverClosed(1001, "Connection Idle Timeout")
            assertFalse(states.any { it is SignalTransport.LinkState.Failed })
            assertEquals(2, sockets.size)

            // Newest socket closes unexpectedly: replacement opens promptly.
            sockets[1].deliverClosed(1001, "Connection Idle Timeout")
            awaitCondition { sockets.size >= 3 }
            sockets[2].deliverOpen()
            sockets[2].deliverMessage(addressFrame("uuid-3", 3L))
            awaitCondition {
                val last = states.lastOrNull()
                last is SignalTransport.LinkState.AwaitingScan && last.uri.contains("uuid-3")
            }
            assertFalse(states.any { it is SignalTransport.LinkState.Failed })
        } finally {
            manager.cancel()
            scope.cancel()
        }
    }

    @Test
    fun repeatedFailuresResetOnAddressAndFailAfterBound() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sockets = CopyOnWriteArrayList<FakeWebSocket>()
        val states = CopyOnWriteArrayList<SignalTransport.LinkState>()
        val manager = ProvisioningSessionManager(
            scope = scope,
            openWebSocket = { listener -> FakeWebSocket(listener).also { sockets += it } },
            onState = { states += it },
            onProvisionMessage = {},
            rotateIntervalMs = 10_000L,
            keepAliveIntervalMs = 10_000L,
            backoffMs = { 10L },
            maxFailures = 5,
        )
        try {
            manager.start()
            // 4 failures should retry without entering Failed.
            for (i in 0 until 4) {
                awaitCondition { sockets.size == i + 1 }
                sockets[i].deliverFailure(IOException("offline $i"))
            }
            // 5th attempt succeeds and gets /v1/address -> resets failure counter.
            awaitCondition { sockets.size == 5 }
            sockets[4].deliverOpen()
            sockets[4].deliverMessage(addressFrame("uuid-recovered", 1L))
            awaitCondition { states.any { it is SignalTransport.LinkState.AwaitingScan } }
            assertFalse(states.any { it is SignalTransport.LinkState.Failed })

            // Now fail 5 consecutive times -> must transition to Failed with exact message and stop retrying.
            for (i in 0 until 5) {
                val idx = 4 + i
                awaitCondition { sockets.size >= idx + 1 }
                sockets[idx].deliverFailure(IOException("offline again $i"))
            }
            awaitCondition { states.lastOrNull() is SignalTransport.LinkState.Failed }
            assertEquals(
                SignalTransport.LinkState.Failed("Couldn't reach Signal. Check the connection and try again."),
                states.last(),
            )
            val countAfterFail = sockets.size
            Thread.sleep(60L)
            assertEquals(countAfterFail, sockets.size)
        } finally {
            manager.cancel()
            scope.cancel()
        }
    }

    @Test
    fun cancelAndRestartCloseAllSocketsAndIgnoreStaleCallbacks() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sockets = CopyOnWriteArrayList<FakeWebSocket>()
        val states = CopyOnWriteArrayList<SignalTransport.LinkState>()
        val manager = ProvisioningSessionManager(
            scope = scope,
            openWebSocket = { listener -> FakeWebSocket(listener).also { sockets += it } },
            onState = { states += it },
            onProvisionMessage = {},
            rotateIntervalMs = 50L,
            keepAliveIntervalMs = 10_000L,
        )
        try {
            manager.start()
            awaitCondition { sockets.size >= 2 }
            val old0 = sockets[0]
            val old1 = sockets[1]

            // Restart closes both old sockets and opens a fresh generation.
            manager.start()
            assertTrue(old0.closed.get())
            assertTrue(old1.closed.get())
            awaitCondition { sockets.size >= 3 }

            val stateCountBefore = states.size
            old0.deliverMessage(addressFrame("uuid-stale", 1L))
            old1.deliverFailure(IOException("stale failure"))
            assertEquals(stateCountBefore, states.size)

            manager.cancel()
            assertTrue(sockets[2].closed.get())
        } finally {
            manager.cancel()
            scope.cancel()
        }
    }

    @Test
    fun addressCancelDuringAckDoesNotEmitLateAwaitingScan() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sockets = CopyOnWriteArrayList<FakeWebSocket>()
        val states = CopyOnWriteArrayList<SignalTransport.LinkState>()
        val manager = ProvisioningSessionManager(
            scope = scope,
            openWebSocket = { listener -> FakeWebSocket(listener).also { sockets += it } },
            onState = { states += it },
            onProvisionMessage = {},
            rotateIntervalMs = 10_000L,
            keepAliveIntervalMs = 10_000L,
        )
        try {
            manager.start()
            awaitCondition { sockets.size == 1 }
            val ws = sockets[0]
            ws.deliverOpen()

            val ackEntered = CountDownLatch(1)
            val allowAckFinish = CountDownLatch(1)
            ws.sendHook = {
                ackEntered.countDown()
                assertTrue("Timed out waiting to release ack", allowAckFinish.await(2, TimeUnit.SECONDS))
            }

            val workerError = AtomicReference<Throwable?>(null)
            val worker = Thread {
                try {
                    ws.deliverMessage(addressFrame("uuid-cancelled", 1L))
                } catch (t: Throwable) {
                    workerError.set(t)
                }
            }.apply { start() }

            assertTrue("Handler never reached ackRequest", ackEntered.await(2, TimeUnit.SECONDS))
            manager.cancel()
            states += SignalTransport.LinkState.Idle
            allowAckFinish.countDown()
            worker.join(2_000L)
            assertFalse("Worker thread did not finish", worker.isAlive)
            workerError.get()?.let { throw AssertionError("Worker threw", it) }

            assertFalse(
                "Cancelled attempt must not emit late AwaitingScan: $states",
                states.any { it is SignalTransport.LinkState.AwaitingScan },
            )
            assertEquals(SignalTransport.LinkState.Idle, states.last())
        } finally {
            manager.cancel()
            scope.cancel()
        }
    }

    @Test
    fun addressRestartDuringAckDoesNotEmitStaleAwaitingScan() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sockets = CopyOnWriteArrayList<FakeWebSocket>()
        val states = CopyOnWriteArrayList<SignalTransport.LinkState>()
        val manager = ProvisioningSessionManager(
            scope = scope,
            openWebSocket = { listener -> FakeWebSocket(listener).also { sockets += it } },
            onState = { states += it },
            onProvisionMessage = {},
            rotateIntervalMs = 10_000L,
            keepAliveIntervalMs = 10_000L,
        )
        try {
            manager.start()
            awaitCondition { sockets.size == 1 }
            val oldWs = sockets[0]
            oldWs.deliverOpen()

            val ackEntered = CountDownLatch(1)
            val allowAckFinish = CountDownLatch(1)
            oldWs.sendHook = {
                ackEntered.countDown()
                assertTrue("Timed out waiting to release ack", allowAckFinish.await(2, TimeUnit.SECONDS))
            }

            val workerError = AtomicReference<Throwable?>(null)
            val worker = Thread {
                try {
                    oldWs.deliverMessage(addressFrame("uuid-stale", 1L))
                } catch (t: Throwable) {
                    workerError.set(t)
                }
            }.apply { start() }

            assertTrue("Handler never reached ackRequest", ackEntered.await(2, TimeUnit.SECONDS))

            // Restart into a new attempt and deliver its fresh QR before releasing the old ack.
            manager.start()
            awaitCondition { sockets.size == 2 }
            val newWs = sockets[1]
            newWs.deliverOpen()
            newWs.deliverMessage(addressFrame("uuid-fresh", 2L))
            awaitCondition {
                val last = states.lastOrNull()
                last is SignalTransport.LinkState.AwaitingScan && last.uri.contains("uuid-fresh")
            }

            allowAckFinish.countDown()
            worker.join(2_000L)
            assertFalse("Worker thread did not finish", worker.isAlive)
            workerError.get()?.let { throw AssertionError("Worker threw", it) }

            assertFalse(
                "Stale AwaitingScan must not be emitted: $states",
                states.any { it is SignalTransport.LinkState.AwaitingScan && it.uri.contains("uuid-stale") },
            )
            val last = states.last()
            assertTrue("Expected fresh AwaitingScan last, got $last", last is SignalTransport.LinkState.AwaitingScan && last.uri.contains("uuid-fresh"))
        } finally {
            manager.cancel()
            scope.cancel()
        }
    }

    @Test
    fun messageCancelDuringAckDoesNotInvokeProvisionCallback() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sockets = CopyOnWriteArrayList<FakeWebSocket>()
        val cryptos = CopyOnWriteArrayList<ProvisioningCrypto>()
        val states = CopyOnWriteArrayList<SignalTransport.LinkState>()
        val received = CopyOnWriteArrayList<List<MiniProto.Field>>()
        val manager = ProvisioningSessionManager(
            scope = scope,
            openWebSocket = { listener -> FakeWebSocket(listener).also { sockets += it } },
            onState = { states += it },
            onProvisionMessage = { pm ->
                received += pm
                states += SignalTransport.LinkState.Registering
            },
            cryptoFactory = { ProvisioningCrypto().also { cryptos += it } },
            rotateIntervalMs = 10_000L,
            keepAliveIntervalMs = 10_000L,
        )
        try {
            manager.start()
            awaitCondition { sockets.size == 1 }
            val ws = sockets[0]
            ws.deliverOpen()
            ws.deliverMessage(addressFrame("uuid-1", 1L))
            awaitCondition { states.lastOrNull() is SignalTransport.LinkState.AwaitingScan }

            val ackEntered = CountDownLatch(1)
            val allowAckFinish = CountDownLatch(1)
            ws.sendHook = {
                ackEntered.countDown()
                assertTrue("Timed out waiting to release ack", allowAckFinish.await(2, TimeUnit.SECONDS))
            }

            val payload = MiniProto.Writer()
                .string(3, "+15550199")
                .string(4, "prov-code-cancel")
                .toByteArray()
            val msgFrame = encryptedProvisionMessageFrame(
                recipientPubSignalEncoded = cryptos[0].publicKeySignalEncoded(),
                plaintext = payload,
                requestId = 2L,
            )

            val workerError = AtomicReference<Throwable?>(null)
            val worker = Thread {
                try {
                    ws.deliverMessage(msgFrame)
                } catch (t: Throwable) {
                    workerError.set(t)
                }
            }.apply { start() }

            assertTrue("Handler never reached ackRequest", ackEntered.await(2, TimeUnit.SECONDS))
            manager.cancel()
            states += SignalTransport.LinkState.Idle
            allowAckFinish.countDown()
            worker.join(2_000L)
            assertFalse("Worker thread did not finish", worker.isAlive)
            workerError.get()?.let { throw AssertionError("Worker threw", it) }

            assertTrue("onProvisionMessage must not be called after cancel", received.isEmpty())
            assertFalse("Registering must not be emitted after cancel: $states", states.any { it is SignalTransport.LinkState.Registering })
            assertFalse("Failed must not be emitted after cancel: $states", states.any { it is SignalTransport.LinkState.Failed })
            assertEquals(SignalTransport.LinkState.Idle, states.last())
        } finally {
            manager.cancel()
            scope.cancel()
        }
    }

    @Test
    fun messageDecryptFailureAfterCancelDoesNotEmitFailed() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sockets = CopyOnWriteArrayList<FakeWebSocket>()
        val cryptos = CopyOnWriteArrayList<ProvisioningCrypto>()
        val states = CopyOnWriteArrayList<SignalTransport.LinkState>()
        val received = CopyOnWriteArrayList<List<MiniProto.Field>>()
        val manager = ProvisioningSessionManager(
            scope = scope,
            openWebSocket = { listener -> FakeWebSocket(listener).also { sockets += it } },
            onState = { states += it },
            onProvisionMessage = { received += it },
            cryptoFactory = { ProvisioningCrypto().also { cryptos += it } },
            rotateIntervalMs = 10_000L,
            keepAliveIntervalMs = 10_000L,
        )
        try {
            manager.start()
            awaitCondition { sockets.size == 1 }
            val ws = sockets[0]
            ws.deliverOpen()
            ws.deliverMessage(addressFrame("uuid-1", 1L))
            awaitCondition { states.lastOrNull() is SignalTransport.LinkState.AwaitingScan }

            val ackEntered = CountDownLatch(1)
            val allowAckFinish = CountDownLatch(1)
            ws.sendHook = {
                ackEntered.countDown()
                assertTrue("Timed out waiting to release ack", allowAckFinish.await(2, TimeUnit.SECONDS))
            }

            // Corrupted ciphertext triggers decryptEnvelope failure.
            val badEnvelope = MiniProto.Writer()
                .bytes(1, cryptos[0].publicKeySignalEncoded())
                .bytes(2, ByteArray(64) { 0x42 })
                .toByteArray()
            val badReq = MiniProto.Writer()
                .string(1, "PUT")
                .string(2, "/v1/message")
                .bytes(3, badEnvelope)
                .varint(4, 3L)
                .toByteArray()
            val badFrame = MiniProto.Writer().varint(1, 1).bytes(2, badReq).toByteArray().toByteString()

            val workerError = AtomicReference<Throwable?>(null)
            val worker = Thread {
                try {
                    ws.deliverMessage(badFrame)
                } catch (t: Throwable) {
                    workerError.set(t)
                }
            }.apply { start() }

            assertTrue("Handler never reached ackRequest", ackEntered.await(2, TimeUnit.SECONDS))
            manager.cancel()
            states += SignalTransport.LinkState.Idle
            allowAckFinish.countDown()
            worker.join(2_000L)
            assertFalse("Worker thread did not finish", worker.isAlive)
            workerError.get()?.let { throw AssertionError("Worker threw", it) }

            assertTrue("onProvisionMessage must not be called", received.isEmpty())
            assertFalse("Failed must not be emitted after cancel: $states", states.any { it is SignalTransport.LinkState.Failed })
            assertEquals(SignalTransport.LinkState.Idle, states.last())
        } finally {
            manager.cancel()
            scope.cancel()
        }
    }

    @Test
    fun addressAndMessageControlCasesWithoutCancelStillEmitAndDeliver() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sockets = CopyOnWriteArrayList<FakeWebSocket>()
        val cryptos = CopyOnWriteArrayList<ProvisioningCrypto>()
        val states = CopyOnWriteArrayList<SignalTransport.LinkState>()
        val received = CopyOnWriteArrayList<List<MiniProto.Field>>()
        val manager = ProvisioningSessionManager(
            scope = scope,
            openWebSocket = { listener -> FakeWebSocket(listener).also { sockets += it } },
            onState = { states += it },
            onProvisionMessage = { received += it },
            cryptoFactory = { ProvisioningCrypto().also { cryptos += it } },
            rotateIntervalMs = 10_000L,
            keepAliveIntervalMs = 10_000L,
        )
        try {
            manager.start()
            awaitCondition { sockets.size == 1 }
            val ws = sockets[0]
            ws.deliverOpen()

            // Control case 1: /v1/address pauses in ackRequest, no cancel -> emits AwaitingScan.
            val addrEntered = CountDownLatch(1)
            val addrRelease = CountDownLatch(1)
            ws.sendHook = {
                addrEntered.countDown()
                assertTrue(addrRelease.await(2, TimeUnit.SECONDS))
            }
            val addrWorker = Thread { ws.deliverMessage(addressFrame("uuid-control", 1L)) }.apply { start() }
            assertTrue(addrEntered.await(2, TimeUnit.SECONDS))
            addrRelease.countDown()
            addrWorker.join(2_000L)
            assertFalse(addrWorker.isAlive)
            val lastAfterAddr = states.last()
            assertTrue(
                "Expected AwaitingScan for uuid-control, got $lastAfterAddr",
                lastAfterAddr is SignalTransport.LinkState.AwaitingScan && lastAfterAddr.uri.contains("uuid-control"),
            )

            // Control case 2: /v1/message pauses in ackRequest, no cancel -> invokes onProvisionMessage.
            val msgEntered = CountDownLatch(1)
            val msgRelease = CountDownLatch(1)
            ws.sendHook = {
                msgEntered.countDown()
                assertTrue(msgRelease.await(2, TimeUnit.SECONDS))
            }
            val payload = MiniProto.Writer()
                .string(3, "+15550177")
                .string(4, "prov-code-ok")
                .toByteArray()
            val msgFrame = encryptedProvisionMessageFrame(
                recipientPubSignalEncoded = cryptos[0].publicKeySignalEncoded(),
                plaintext = payload,
                requestId = 2L,
            )
            val msgWorker = Thread { ws.deliverMessage(msgFrame) }.apply { start() }
            assertTrue(msgEntered.await(2, TimeUnit.SECONDS))
            msgRelease.countDown()
            msgWorker.join(2_000L)
            assertFalse(msgWorker.isAlive)
            assertEquals(1, received.size)
            assertEquals("+15550177", MiniProto.stringField(received[0], 3))
            assertEquals("prov-code-ok", MiniProto.stringField(received[0], 4))
        } finally {
            manager.cancel()
            scope.cancel()
        }
    }

    @Test
    fun sessionEndedAndMessageFailureCancelDuringCloseDoNotEmitFailed() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sockets = CopyOnWriteArrayList<FakeWebSocket>()
        val states = CopyOnWriteArrayList<SignalTransport.LinkState>()
        val manager = ProvisioningSessionManager(
            scope = scope,
            openWebSocket = { listener -> FakeWebSocket(listener).also { sockets += it } },
            onState = { states += it },
            onProvisionMessage = {},
            rotateIntervalMs = 50L,
            keepAliveIntervalMs = 10_000L,
            maxFailures = 1,
        )
        try {
            // 1. handleSessionEnded Fail window: older socket blocks in close("failed") while cancel() runs.
            manager.start()
            awaitCondition { sockets.size >= 2 }
            val olderWs = sockets[0]
            val newestWs = sockets[1]
            olderWs.deliverOpen()
            newestWs.deliverOpen()

            val failCloseEntered = CountDownLatch(1)
            val allowFailClose = CountDownLatch(1)
            olderWs.closeHook = { _, reason ->
                if (reason == "failed") {
                    failCloseEntered.countDown()
                    assertTrue(allowFailClose.await(2, TimeUnit.SECONDS))
                }
            }

            val failWorker = Thread { newestWs.deliverFailure(IOException("network down")) }.apply { start() }
            assertTrue("handleSessionEnded never closed remaining sockets", failCloseEntered.await(2, TimeUnit.SECONDS))
            manager.cancel()
            states += SignalTransport.LinkState.Idle
            allowFailClose.countDown()
            failWorker.join(2_000L)
            assertFalse(failWorker.isAlive)
            assertFalse("Stale Failed from handleSessionEnded must be suppressed: $states", states.any { it is SignalTransport.LinkState.Failed })

            // 2. onMessage onFailure window: malformed frame closes socket while cancel() runs.
            val beforeStart = sockets.size
            manager.start()
            awaitCondition { sockets.size > beforeStart }
            val errWs = sockets[beforeStart]
            errWs.deliverOpen()

            val errCloseEntered = CountDownLatch(1)
            val allowErrClose = CountDownLatch(1)
            errWs.closeHook = { _, reason ->
                if (reason == null) {
                    errCloseEntered.countDown()
                    assertTrue(allowErrClose.await(2, TimeUnit.SECONDS))
                }
            }

            // Unterminated varint causes MiniProto.parse to throw inside handleFrame.
            val malformedFrame = byteArrayOf(0x80.toByte()).toByteString()
            val errWorker = Thread { errWs.deliverMessage(malformedFrame) }.apply { start() }
            assertTrue("onMessage onFailure never closed socket", errCloseEntered.await(2, TimeUnit.SECONDS))
            manager.cancel()
            states += SignalTransport.LinkState.Idle
            allowErrClose.countDown()
            errWorker.join(2_000L)
            assertFalse(errWorker.isAlive)
            assertFalse("Stale Failed from onMessage onFailure must be suppressed: $states", states.any { it is SignalTransport.LinkState.Failed })
        } finally {
            manager.cancel()
            scope.cancel()
        }
    }

    // ---- Test helpers ----

    private fun awaitCondition(timeoutMs: Long = 2_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition()) {
            if (System.nanoTime() >= deadline) {
                throw AssertionError("Timed out after ${timeoutMs}ms waiting for condition")
            }
            Thread.sleep(5L)
        }
    }

    private fun addressFrame(uuid: String, requestId: Long): ByteString {
        val body = MiniProto.Writer().string(1, uuid).toByteArray()
        val req = MiniProto.Writer()
            .string(1, "PUT")
            .string(2, "/v1/address")
            .bytes(3, body)
            .varint(4, requestId)
            .toByteArray()
        return MiniProto.Writer().varint(1, 1).bytes(2, req).toByteArray().toByteString()
    }

    private fun encryptedProvisionMessageFrame(
        recipientPubSignalEncoded: ByteArray,
        plaintext: ByteArray,
        requestId: Long,
    ): ByteString {
        val rng = SecureRandom()
        val senderPriv = X25519PrivateKeyParameters(rng)
        val senderPubEncoded = byteArrayOf(0x05) + senderPriv.generatePublicKey().encoded
        val shared = ByteArray(32)
        X25519Agreement().apply { init(senderPriv) }
            .calculateAgreement(X25519PublicKeyParameters(recipientPubSignalEncoded, 1), shared, 0)

        val derived = ByteArray(64)
        HKDFBytesGenerator(SHA256Digest()).apply {
            init(HKDFParameters(shared, null, "TextSecure Provisioning Message".encodeToByteArray()))
        }.generateBytes(derived, 0, 64)
        val cipherKey = derived.copyOfRange(0, 32)
        val macKey = derived.copyOfRange(32, 64)

        val iv = ByteArray(16).also { rng.nextBytes(it) }
        val ciphertext = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(cipherKey, "AES"), IvParameterSpec(iv))
        }.doFinal(plaintext)

        val bodyWithoutMac = byteArrayOf(1) + iv + ciphertext
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(macKey, "HmacSHA256"))
        }.doFinal(bodyWithoutMac)
        val encrypted = bodyWithoutMac + mac

        val envelope = MiniProto.Writer()
            .bytes(1, senderPubEncoded)
            .bytes(2, encrypted)
            .toByteArray()
        val req = MiniProto.Writer()
            .string(1, "PUT")
            .string(2, "/v1/message")
            .bytes(3, envelope)
            .varint(4, requestId)
            .toByteArray()
        return MiniProto.Writer().varint(1, 1).bytes(2, req).toByteArray().toByteString()
    }

    private class FakeWebSocket(private val listener: WebSocketListener) : WebSocket {
        val closed = AtomicBoolean(false)
        val sentFrames = CopyOnWriteArrayList<ByteArray>()
        @Volatile var sendHook: ((ByteArray) -> Unit)? = null
        @Volatile var closeHook: ((Int, String?) -> Unit)? = null

        private val dummyRequest = Request.Builder().url("https://chat.signal.org/v1/websocket/provisioning/").build()
        private val dummyResponse = Response.Builder()
            .request(dummyRequest)
            .protocol(Protocol.HTTP_1_1)
            .code(101)
            .message("Switching Protocols")
            .build()

        fun deliverOpen() = listener.onOpen(this, dummyResponse)
        fun deliverMessage(bytes: ByteString) = listener.onMessage(this, bytes)
        fun deliverClosed(code: Int, reason: String) = listener.onClosed(this, code, reason)
        fun deliverFailure(t: Throwable) = listener.onFailure(this, t, null)

        fun sentKeepAlivePaths(): List<String> = sentFrames.mapNotNull { frame ->
            val msg = MiniProto.parse(frame)
            if (MiniProto.varintField(msg, 1) != 1L) return@mapNotNull null
            val req = MiniProto.parse(MiniProto.bytesField(msg, 2) ?: return@mapNotNull null)
            MiniProto.stringField(req, 2)
        }

        override fun request(): Request = dummyRequest
        override fun queueSize(): Long = 0L
        override fun send(text: String): Boolean = !closed.get()
        override fun send(bytes: ByteString): Boolean {
            if (closed.get()) return false
            val raw = bytes.toByteArray()
            sentFrames += raw
            sendHook?.invoke(raw)
            return true
        }
        override fun close(code: Int, reason: String?): Boolean {
            closed.set(true)
            closeHook?.invoke(code, reason)
            return true
        }
        override fun cancel() {
            closed.set(true)
        }
    }
}
