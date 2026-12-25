package com.sidephone.aviary.transport.imessage

import org.junit.Assert.assertEquals
import org.junit.Test

class ImessagePollPolicyTest {

    @Test
    fun failureBacksOffImmediatelyUpToSixtySeconds() {
        var state = ImessagePollState()
        val expected = listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L)
        for ((index, want) in expected.withIndex()) {
            val (delayMs, next) = ImessagePollPolicy.nextStep(ImessagePollResult.Failure, state)
            assertEquals(want, delayMs)
            assertEquals(index + 1, next.consecutiveFaults)
            assertEquals(0, next.consecutiveFastEmpties)
            state = next
        }
    }

    @Test
    fun oneToFourConsecutiveTightEmptiesReturnZeroDelay() {
        var state = ImessagePollState()
        val elapsedSamples = listOf(0L, 5L, 50L, 99L)
        for ((index, elapsed) in elapsedSamples.withIndex()) {
            val (delayMs, next) = ImessagePollPolicy.nextStep(ImessagePollResult.Empty(elapsed), state)
            assertEquals(0L, delayMs)
            assertEquals(0, next.consecutiveFaults)
            assertEquals(index + 1, next.consecutiveFastEmpties)
            state = next
        }
    }

    @Test
    fun fifthConsecutiveTightEmptyEngagesExponentialBackoffUpToSixtySeconds() {
        var state = ImessagePollState()
        repeat(4) {
            val (delayMs, next) = ImessagePollPolicy.nextStep(ImessagePollResult.Empty(elapsedMs = 10L), state)
            assertEquals(0L, delayMs)
            state = next
        }

        val expected = listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L)
        for (want in expected) {
            val (delayMs, next) = ImessagePollPolicy.nextStep(ImessagePollResult.Empty(elapsedMs = 99L), state)
            assertEquals(want, delayMs)
            state = next
        }
    }

    @Test
    fun slowEmptyAndMessageResetStreakAndBackoff() {
        // Drive into tight-empty backoff first.
        var state = ImessagePollState()
        repeat(6) {
            state = ImessagePollPolicy.nextStep(ImessagePollResult.Empty(elapsedMs = 0L), state).second
        }
        assertEquals(2, state.consecutiveFaults)
        assertEquals(6, state.consecutiveFastEmpties)

        // An empty return taking >= 100 ms resets both streak and backoff with 0 ms delay.
        val (slowDelay, afterSlow) = ImessagePollPolicy.nextStep(ImessagePollResult.Empty(elapsedMs = 100L), state)
        assertEquals(0L, slowDelay)
        assertEquals(ImessagePollState(), afterSlow)

        // Next 4 tight empties return 0 ms again, and the 5th starts fresh at 1 s.
        state = afterSlow
        repeat(4) {
            val (delayMs, next) = ImessagePollPolicy.nextStep(ImessagePollResult.Empty(elapsedMs = 20L), state)
            assertEquals(0L, delayMs)
            state = next
        }
        val (fifthDelay, afterFifth) = ImessagePollPolicy.nextStep(ImessagePollResult.Empty(elapsedMs = 20L), state)
        assertEquals(1_000L, fifthDelay)

        // A Message also resets both streak and backoff with 0 ms delay.
        val (msgDelay, afterMsg) = ImessagePollPolicy.nextStep(ImessagePollResult.Message, afterFifth)
        assertEquals(0L, msgDelay)
        assertEquals(ImessagePollState(), afterMsg)

        // Next 4 tight empties return 0 ms again, and the 5th starts fresh at 1 s.
        state = afterMsg
        repeat(4) {
            val (delayMs, next) = ImessagePollPolicy.nextStep(ImessagePollResult.Empty(elapsedMs = 5L), state)
            assertEquals(0L, delayMs)
            state = next
        }
        val (fifthAfterMsg, _) = ImessagePollPolicy.nextStep(ImessagePollResult.Empty(elapsedMs = 5L), state)
        assertEquals(1_000L, fifthAfterMsg)

        // Also verify Message and slow empty reset failure backoff.
        val (_, afterFailure) = ImessagePollPolicy.nextStep(ImessagePollResult.Failure, ImessagePollState(consecutiveFaults = 5))
        assertEquals(0L to ImessagePollState(), ImessagePollPolicy.nextStep(ImessagePollResult.Message, afterFailure))
        assertEquals(0L to ImessagePollState(), ImessagePollPolicy.nextStep(ImessagePollResult.Empty(elapsedMs = 30_000L), afterFailure))
    }
}
