package com.sidephone.aviary.transport.signal

import org.junit.Assert.assertEquals
import org.junit.Test

class SignalAttachmentExternalIdTest {

    @Test
    fun firstAttachmentKeepsBaseIdAndExtrasGetIndexedSuffix() {
        assertEquals("aci-1:1700000000000", signalAttachmentExternalId("aci-1:1700000000000", 0))
        assertEquals("aci-1:1700000000000#1", signalAttachmentExternalId("aci-1:1700000000000", 1))
        assertEquals("aci-1:1700000000000#2", signalAttachmentExternalId("aci-1:1700000000000", 2))
        assertEquals("out:1700000000000", signalAttachmentExternalId("out:1700000000000", 0))
        assertEquals("out:1700000000000#1", signalAttachmentExternalId("out:1700000000000", 1))
    }
}
