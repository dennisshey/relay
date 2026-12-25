package com.sidephone.aviary.transport.instagram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstagramPollTest {

    private val promptBody = """
        {"status":"fail","status_code":"400","message":"secret dm text",
         "content":{"status":"Prompt has contribution","error_code":4415001,
         "checkpoint_url":"https://www.instagram.com/challenge/x","sessionid":"TOKENVALUE"}}
    """.trimIndent()

    private val known = (1..30).map { "thread-$it" } + listOf("thread-1")

    @Test fun promptStopsPollingAndDoesNotFetchThreads() {
        val shape = InstagramPoll.responseShape(promptBody)
        assertTrue(shape.contains("keys="))
        assertTrue(shape.contains("content.keys="))
        assertTrue(shape.contains("error_code=4415001"))
        assertTrue(shape.contains("status=Prompt has contribution"))
        assertTrue(shape.contains("checkpoint_url=https://www.instagram.com/challenge/x"))
        assertTrue(shape.contains("message=secret dm text"))
        assertFalse(shape.contains("TOKENVALUE"))
        assertFalse(shape.contains("Bearer"))

        // The whole body is those keys plus a status string. There is no prompt URL to show.
        val outcome = InstagramPoll.afterInbox(400, promptBody, known, 0, 1.0)
        assertFalse(outcome.threadIds.isNotEmpty())
        assertEquals(1, outcome.inboxGets)
        assertEquals(30_000L, outcome.delayMs)
        assertTrue(outcome.threadIds.isEmpty())
    }

    @Test fun clientErrorDoesNotFanOutAndBacksOff() {
        val first = InstagramPoll.afterInbox(400, """{"status":"fail"}""", known, 0, 1.0)
        assertTrue(first.threadIds.isEmpty())
        assertEquals(30_000L, first.delayMs)
        assertEquals(1, first.nextFailureCount)

        val second = InstagramPoll.afterInbox(429, """{"status":"fail"}""", known, 1, 1.0)
        assertEquals(60_000L, second.delayMs)
        assertTrue(second.threadIds.isEmpty())

        val capped = InstagramPoll.afterInbox(400, "{}", known, 10, 1.0)
        assertEquals(InstagramPoll.MAX_BACKOFF_MS, capped.delayMs)
        assertEquals(15 * 60_000L, capped.delayMs)

        val jittered = InstagramPoll.backoffMs(0, 0.0)
        assertEquals(15_000L, jittered)
    }

    @Test fun successListsEachThreadOnce() {
        val ids = listOf("a", "a", "b", "b", "c")
        val outcome = InstagramPoll.afterInbox(200, """{"status":"ok"}""", ids, 4, 1.0)
        assertEquals(listOf("a", "b", "c"), outcome.threadIds)
        assertEquals(0, outcome.nextFailureCount)
        assertEquals(null, outcome.delayMs)
        assertEquals(3, outcome.inboxGets)
        assertEquals(3, InstagramPoll.threadIdsForCycle(200, ids + ids).size)
    }

    @Test fun pollOnceHitsTheFakeApiThreeTimesOnSuccessAndOnceOnClientError() {
        val ok = FakeInstagramApi(200)
        val success = InstagramPoll.pollOnce(ok, InstagramPoll.PollGate(), 0, 1.0)
        assertEquals(listOf("inbox:primary", "inbox:1", "pending"), ok.calls)
        assertEquals(3, ok.calls.size)
        assertEquals(3, success!!.outcome.inboxGets)

        val denied = FakeInstagramApi(400)
        val failure = InstagramPoll.pollOnce(denied, InstagramPoll.PollGate(), 0, 1.0)
        assertEquals(listOf("inbox:primary"), denied.calls)
        assertEquals(1, denied.calls.size)
        assertEquals(1, failure!!.outcome.inboxGets)
        assertTrue(failure.general == null)
        assertTrue(failure.pending == null)
    }

    @Test fun anOverlappingPollOnceMakesNoCalls() {
        val gate = InstagramPoll.PollGate()
        val api = FakeInstagramApi(200)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        api.block = {
            entered.countDown()
            release.await()
        }
        val running = Thread { InstagramPoll.pollOnce(api, gate, 0, 1.0) }
        running.start()
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(null, InstagramPoll.pollOnce(api, gate, 0, 1.0))
        assertEquals(listOf("inbox:primary"), api.calls)
        release.countDown()
        running.join(5000)
        assertEquals(listOf("inbox:primary", "inbox:1", "pending"), api.calls)
    }

    @Test fun anInFlightPollIsNotStartedTwice() {
        val gate = InstagramPoll.PollGate()
        assertTrue(gate.tryEnter())
        assertFalse(gate.tryEnter())
        gate.leave()
        assertTrue(gate.tryEnter())
    }

    @Test fun terminalAuthFailuresStopPollingWithoutFanOutAndKeepPlain403And429OnBackoff() {
        // HTTP 401 -> terminal stop.
        val unauthorized = InstagramPoll.afterInbox(401, """{"status":"fail"}""", known, 0, 1.0)
        assertEquals("http_401", unauthorized.terminalAuthReason)
        assertEquals(null, unauthorized.delayMs)
        assertEquals(1, unauthorized.inboxGets)
        assertTrue(unauthorized.threadIds.isEmpty())

        // HTTP 403 with login_required -> terminal stop (both JSON message and plain body).
        val forbiddenLogin = InstagramPoll.afterInbox(403, """{"message":"login_required","status":"fail"}""", known, 0, 1.0)
        assertEquals("login_required", forbiddenLogin.terminalAuthReason)
        assertEquals(null, forbiddenLogin.delayMs)

        val forbiddenPlain = InstagramPoll.afterInbox(403, "error: login_required", known, 0, 1.0)
        assertEquals("login_required", forbiddenPlain.terminalAuthReason)
        assertEquals(null, forbiddenPlain.delayMs)

        // Any status with message or status in terminal markers -> terminal stop.
        for (marker in listOf("login_required", "challenge_required", "checkpoint_required", "consent_required")) {
            val byMsg = InstagramPoll.classifyInboxResponse(400, """{"message":"$marker","status":"fail"}""")
            assertEquals(InstagramPoll.InboxDecision.StopAuth(marker), byMsg)
            val byStatus = InstagramPoll.classifyInboxResponse(200, """{"status":"$marker"}""")
            assertEquals(InstagramPoll.InboxDecision.StopAuth(marker), byStatus)
        }

        // Plain 403 without markers keeps existing backoff.
        val plain403 = InstagramPoll.afterInbox(403, """{"message":"rate limit","status":"fail"}""", known, 0, 1.0)
        assertEquals(null, plain403.terminalAuthReason)
        assertEquals(30_000L, plain403.delayMs)

        // 429 always keeps existing backoff.
        val rateLimited = InstagramPoll.afterInbox(429, """{"message":"login_required","status":"fail"}""", known, 1, 1.0)
        assertEquals(null, rateLimited.terminalAuthReason)
        assertEquals(60_000L, rateLimited.delayMs)

        // Normal 200 inbox whose DM text happens to contain "login_required" must NOT trip circuit breaker.
        val dmBody = """{"status":"ok","inbox":{"threads":[{"thread_id":"t1","items":[{"text":"login_required"}]}]}}"""
        assertEquals(InstagramPoll.InboxDecision.Continue, InstagramPoll.classifyInboxResponse(200, dmBody))

        // pollOnce makes only 1 GET on terminal auth failure (no general/pending fan-out).
        val authApi = FakeInstagramApi(401)
        val authFetch = InstagramPoll.pollOnce(authApi, InstagramPoll.PollGate(), 0, 1.0)!!
        assertEquals(listOf("inbox:primary"), authApi.calls)
        assertEquals("http_401", authFetch.outcome.terminalAuthReason)
        assertEquals(null, authFetch.general)
        assertEquals(null, authFetch.pending)
    }

    private class FakeInstagramApi(private val status: Int) : InstagramPoll.InboxSource {
        val calls = mutableListOf<String>()
        var block: (() -> Unit)? = null

        override fun fetchInbox(folder: Int?): InstagramApi.InboxPage {
            calls += if (folder == null) "inbox:primary" else "inbox:$folder"
            block?.let {
                block = null
                it()
            }
            val threads = org.json.JSONArray().put(org.json.JSONObject().put("thread_id", "a"))
            val json = org.json.JSONObject().put("status", "ok")
                .put("inbox", org.json.JSONObject().put("threads", threads))
            val body = if (status in 200..299) json.toString()
            else """{"message":"useragent mismatch","status":"fail","status_code":"$status"}"""
            return InstagramApi.InboxPage(status, body, if (status in 200..299) json else org.json.JSONObject(body))
        }

        override fun fetchPendingInbox(): org.json.JSONObject {
            calls += "pending"
            return org.json.JSONObject()
                .put("inbox", org.json.JSONObject().put("threads", org.json.JSONArray()))
        }
    }
}
