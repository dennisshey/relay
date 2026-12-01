package com.sidephone.aviary.transport.signal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.signal.libsignal.protocol.UntrustedIdentityException

class IdentitySendTest {
    @Test fun changedIdentityIsAcceptedOnceAndNotRetriedForever() {
        var accepted = 0
        var calls = 0
        val done = acceptChangedIdentityOnce(accept = { accepted++ }) {
            calls++
            if (calls == 1) throw UntrustedIdentityException("member")
            "sent"
        }
        assertEquals("sent", done)
        assertEquals(1, accepted)
        assertEquals(2, calls)

        var always = 0
        val error = runCatching {
            acceptChangedIdentityOnce(accept = { }) {
                always++
                throw UntrustedIdentityException("member")
            }
        }.exceptionOrNull()
        assertTrue(error is UntrustedIdentityException)
        assertEquals(2, always)
    }
}
