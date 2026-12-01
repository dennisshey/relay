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
        val counts = InstagramPoll.requestCounts(400, known)
        assertEquals(1, counts.inboxGets)
        assertEquals(0, counts.threadGets)
        assertEquals(0, InstagramPoll.requestCounts(400, known + known).threadGets)
        assertEquals(3, InstagramPoll.requestCounts(200, known).inboxGets)
        assertEquals(0, InstagramPoll.requestCounts(200, known).threadGets)
    }

    @Test fun clientErrorDoesNotFanOutAndBacksOff() {
        val first = InstagramPoll.afterInbox(400, """{"status":"fail"}""", known, 0, 1.0)
        assertTrue(first.threadIds.isEmpty())
        assertEquals(30_000L, first.delayMs)
        assertEquals(1, first.nextFailureCount)
        assertEquals(InstagramPoll.requestCounts(400, known), InstagramPoll.PollCounts(1, 0))

        val second = InstagramPoll.afterInbox(429, """{"status":"fail"}""", known, 1, 1.0)
        assertEquals(60_000L, second.delayMs)
        assertEquals(0, InstagramPoll.requestCounts(429, known).threadGets)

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
        assertEquals(3, InstagramPoll.requestCounts(200, ids).inboxGets)
        assertEquals(0, InstagramPoll.requestCounts(200, ids).threadGets)
        assertEquals(3, InstagramPoll.threadIdsForCycle(200, ids + ids).size)
    }

    @Test fun anInFlightPollIsNotStartedTwice() {
        val gate = InstagramPoll.PollGate()
        assertTrue(gate.tryEnter())
        assertFalse(gate.tryEnter())
        gate.leave()
        assertTrue(gate.tryEnter())
    }
}
