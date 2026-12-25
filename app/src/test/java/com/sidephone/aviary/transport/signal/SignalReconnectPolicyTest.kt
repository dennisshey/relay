package com.sidephone.aviary.transport.signal

import org.junit.Assert.assertEquals
import org.junit.Test

class SignalReconnectPolicyTest {

    @Test
    fun offlineAlwaysWaitsForNetwork() {
        assertEquals(SignalReconnectAction.WaitForNetwork, SignalReconnectPolicy.onDisconnected(isOnline = false, consecutiveFailures = 0))
        assertEquals(SignalReconnectAction.WaitForNetwork, SignalReconnectPolicy.onDisconnected(isOnline = false, consecutiveFailures = 5))
    }

    @Test
    fun onlineUsesShortCappedExponentialBackoff() {
        assertEquals(SignalReconnectAction.DelayMs(3_000L), SignalReconnectPolicy.onDisconnected(isOnline = true, consecutiveFailures = 0))
        assertEquals(SignalReconnectAction.DelayMs(6_000L), SignalReconnectPolicy.onDisconnected(isOnline = true, consecutiveFailures = 1))
        assertEquals(SignalReconnectAction.DelayMs(12_000L), SignalReconnectPolicy.onDisconnected(isOnline = true, consecutiveFailures = 2))
        assertEquals(SignalReconnectAction.DelayMs(24_000L), SignalReconnectPolicy.onDisconnected(isOnline = true, consecutiveFailures = 3))
        assertEquals(SignalReconnectAction.DelayMs(30_000L), SignalReconnectPolicy.onDisconnected(isOnline = true, consecutiveFailures = 4))
        assertEquals(SignalReconnectAction.DelayMs(30_000L), SignalReconnectPolicy.onDisconnected(isOnline = true, consecutiveFailures = 20))
    }

    @Test
    fun keepAliveWaitDefersUntilFullIdleIntervalAfterLastInbound() {
        val interval = 20_000L
        // Just opened or just received an inbound frame: wait the full interval.
        assertEquals(20_000L, keepAliveWaitMs(nowMs = 1_000L, lastInboundAtMs = 1_000L, intervalMs = interval))
        // Frame arrived 5s ago: wait the remaining 15s.
        assertEquals(15_000L, keepAliveWaitMs(nowMs = 20_000L, lastInboundAtMs = 15_000L, intervalMs = interval))
        // Idle for full interval or longer: probe now (0 ms remaining).
        assertEquals(0L, keepAliveWaitMs(nowMs = 21_000L, lastInboundAtMs = 1_000L, intervalMs = interval))
        assertEquals(0L, keepAliveWaitMs(nowMs = 35_000L, lastInboundAtMs = 1_000L, intervalMs = interval))
        // Inbound timestamp updated slightly ahead of nowMs read: wait full interval safely.
        assertEquals(20_000L, keepAliveWaitMs(nowMs = 1_000L, lastInboundAtMs = 1_005L, intervalMs = interval))
    }
}
