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
