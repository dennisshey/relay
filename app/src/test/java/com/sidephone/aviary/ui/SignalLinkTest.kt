package com.sidephone.aviary.ui

import com.sidephone.aviary.transport.signal.SignalTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder

class SignalLinkTest {

    /** Matches JS `decodeURIComponent`: decodes `%XX` without turning `+` into space. */
    private fun decodeUriComponent(value: String): String =
        URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")

    @Test
    fun signalQrLinkEncodesValidUriIntoFragment() {
        val uri = "sgnl://linkdevice?uuid=zk9mQ2vT7pLxR4nB8sYe1A&pub_key=BXc3p9Kq2LmN8vRt5Yw1Za4Bc6De7Fg8Hi9Jk0Lm1No%3D"
        val link = signalQrLink(uri)
        assertEquals(
            "https://dennisshey.github.io/relay/link/#sgnl%3A%2F%2Flinkdevice%3Fuuid%3Dzk9mQ2vT7pLxR4nB8sYe1A%26pub_key%3DBXc3p9Kq2LmN8vRt5Yw1Za4Bc6De7Fg8Hi9Jk0Lm1No%253D",
            link,
        )
        val fragment = link!!.substringAfter("#")
        assertEquals(uri, decodeUriComponent(fragment))
    }

    @Test
    fun signalQrLinkPreservesSignalTransportBase64PubKey() {
        val uri = "sgnl://linkdevice?uuid=zk9mQ2vT7pLxR4nB8sYe1A&pub_key=BXc3%2Bp9Kq2%2FLmN8vRt5Yw1Za4Bc6De7Fg8Hi9Jk0Lm1No"
        val link = signalQrLink(uri)
        val fragment = link!!.substringAfter("#")
        assertTrue(fragment.contains("%252B"))
        assertTrue(fragment.contains("%252F"))
        assertEquals(uri, decodeUriComponent(fragment))
    }

    @Test
    fun signalQrLinkEncodesSpacesAsPercent20NotPlus() {
        val uri = "sgnl://linkdevice?uuid=abc 123&pub_key=XYZ+1/2"
        val link = signalQrLink(uri)
        val fragment = link!!.substringAfter("#")
        assertFalse(fragment.contains("+"))
        assertTrue(fragment.contains("%20"))
        assertTrue(fragment.contains("%2B"))
        assertEquals(uri, decodeUriComponent(fragment))
    }

    @Test
    fun signalQrLinkRejectsInvalidUris() {
        assertNull(signalQrLink(""))
        assertNull(signalQrLink("https://signal.org/linkdevice?uuid=abc&pub_key=XYZ"))
        assertNull(signalQrLink("sgnl://linkdevice?uuid=abc"))
        assertNull(signalQrLink("sgnl://linkdevice?pub_key=XYZ"))
    }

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
