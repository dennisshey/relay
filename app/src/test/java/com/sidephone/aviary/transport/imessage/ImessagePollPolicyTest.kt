package com.sidephone.aviary.transport.imessage

import org.junit.Assert.assertEquals
import org.junit.Test

class ImessagePollPolicyTest {

    @Test
    fun failuresAndFastEmptiesBackOffExponentiallyUpToSixtySeconds() {
        var faults = 0
        val expected = listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L)
        for (want in expected) {
            val (delayMs, next) = ImessagePollPolicy.nextStep(ImessagePollResult.Failure, faults)
            assertEquals(want, delayMs)
            assertEquals(faults + 1, next)
            faults = next
        }

        // Fast empty (< 1000 ms, e.g. closed Rust broadcast channel) follows the same backoff curve.
        val (fastDelay0, fastNext0) = ImessagePollPolicy.nextStep(ImessagePollResult.Empty(elapsedMs = 0L), 0)
        assertEquals(1_000L, fastDelay0)
        assertEquals(1, fastNext0)

        val (fastDelay1, fastNext1) = ImessagePollPolicy.nextStep(ImessagePollResult.Empty(elapsedMs = 999L), fastNext0)
        assertEquals(2_000L, fastDelay1)
        assertEquals(2, fastNext1)
    }

    @Test
    fun deliveredMessageAndNormalEmptyResetBackoffWithZeroDelay() {
        assertEquals(0L to 0, ImessagePollPolicy.nextStep(ImessagePollResult.Message, consecutiveFaults = 5))
        assertEquals(0L to 0, ImessagePollPolicy.nextStep(ImessagePollResult.Empty(elapsedMs = 1_000L), consecutiveFaults = 4))
        assertEquals(0L to 0, ImessagePollPolicy.nextStep(ImessagePollResult.Empty(elapsedMs = 30_000L), consecutiveFaults = 7))
    }
}
