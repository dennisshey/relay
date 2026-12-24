package com.sidephone.aviary.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.URLDecoder

class SignalLinkTest {

    @Test
    fun signalQrLinkEncodesValidUriIntoFragment() {
        val uri = "sgnl://linkdevice?uuid=zk9mQ2vT7pLxR4nB8sYe1A&pub_key=BXc3p9Kq2LmN8vRt5Yw1Za4Bc6De7Fg8Hi9Jk0Lm1No%3D"
        val link = signalQrLink(uri)
        assertEquals(
            "https://dennisshey.github.io/relay/link/#sgnl%3A%2F%2Flinkdevice%3Fuuid%3Dzk9mQ2vT7pLxR4nB8sYe1A%26pub_key%3DBXc3p9Kq2LmN8vRt5Yw1Za4Bc6De7Fg8Hi9Jk0Lm1No%253D",
            link,
        )
        val fragment = link!!.substringAfter("#")
        assertEquals(uri, URLDecoder.decode(fragment, "UTF-8"))
    }

    @Test
    fun signalQrLinkEncodesSpacesAsPercent20NotPlus() {
        val uri = "sgnl://linkdevice?uuid=abc 123&pub_key=XYZ+1/2"
        val link = signalQrLink(uri)
        val fragment = link!!.substringAfter("#")
        assertEquals(false, fragment.contains("+"))
        assertEquals(true, fragment.contains("%20"))
        assertEquals(true, fragment.contains("%2B"))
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
}
