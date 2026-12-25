package com.sidephone.aviary.ui

import com.sidephone.aviary.transport.signal.SignalTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalLinkTest {

    @Test
    fun signalQrSizeScalesForSp01AndCapsOnLargerPhones() {
        // SP-01 xhdpi: 240dp wide (compact = true) -> fills column width (240 - 24 = 216dp)
        assertEquals(216f, signalQrSizeDp(240f, compact = true), 0.01f)
        // SP-01 hdpi: 320dp wide (compact = false) -> capped at 280dp
        assertEquals(280f, signalQrSizeDp(320f, compact = false), 0.01f)
        // Standard phone: 412dp wide -> capped at 280dp
        assertEquals(280f, signalQrSizeDp(412f, compact = false), 0.01f)
    }

    @Test
    fun shouldCancelLinkingSkipsOnConfigChangeAndCancelsOnRealLeave() {
        val awaiting = SignalTransport.LinkState.AwaitingScan(
            "sgnl://linkdevice?uuid=abc&pub_key=XYZ"
        )
        val linked = SignalTransport.LinkState.Linked("+15550100", 2)
        val failed = SignalTransport.LinkState.Failed("timeout")

        // Config change (e.g. rotation) must never tear down an in-progress linking session.
        assertFalse(shouldCancelLinking(changingConfigurations = true, SignalTransport.LinkState.Idle))
        assertFalse(shouldCancelLinking(changingConfigurations = true, SignalTransport.LinkState.Connecting))
        assertFalse(shouldCancelLinking(changingConfigurations = true, awaiting))
        assertFalse(shouldCancelLinking(changingConfigurations = true, SignalTransport.LinkState.Registering))
        assertFalse(shouldCancelLinking(changingConfigurations = true, linked))
        assertFalse(shouldCancelLinking(changingConfigurations = true, failed))

        // Real leave cancels uncompleted states, but keeps Registering and Linked intact.
        assertTrue(shouldCancelLinking(changingConfigurations = false, SignalTransport.LinkState.Idle))
        assertTrue(shouldCancelLinking(changingConfigurations = false, SignalTransport.LinkState.Connecting))
        assertTrue(shouldCancelLinking(changingConfigurations = false, awaiting))
        assertFalse(shouldCancelLinking(changingConfigurations = false, SignalTransport.LinkState.Registering))
        assertFalse(shouldCancelLinking(changingConfigurations = false, linked))
        assertTrue(shouldCancelLinking(changingConfigurations = false, failed))
    }
}
