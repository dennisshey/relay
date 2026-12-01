package com.sidephone.aviary.transport.signal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.signal.libsignal.protocol.UntrustedIdentityException

class IdentitySendTest {
    @Test fun changedSendingKeyIsRejectedOnceThenSavedAndTheSessionBuilds() {
        var stored: ByteArray? = byteArrayOf(1, 2, 3)
        val presented = byteArrayOf(9, 9, 9)
        assertFalse(AviaryProtocolStore.trustedFor(sending = true, stored, presented))
        assertTrue(AviaryProtocolStore.trustedFor(sending = false, stored, presented))
        assertTrue(AviaryProtocolStore.trustedFor(sending = true, stored = null, presented))

        var saved = 0
        var builds = 0
        acceptChangedIdentityOnce(accept = {
            // Same step as SignalSender after SessionBuilder throws: store the new key.
            check(!AviaryProtocolStore.trustedFor(true, stored, presented))
            stored = presented.copyOf()
            saved++
        }) {
            builds++
            // What SessionBuilder does before saving: AviaryProtocolStore.isTrustedIdentity
            // delegates to trustedFor for Direction.SENDING.
            if (!AviaryProtocolStore.trustedFor(true, stored, presented)) {
                throw UntrustedIdentityException("member")
            }
            "sent"
        }
        assertEquals("sent", acceptChangedIdentityOnce(accept = {}) {
            if (!AviaryProtocolStore.trustedFor(true, stored, presented)) throw UntrustedIdentityException("member")
            "sent"
        })
        assertEquals(1, saved)
        assertEquals(2, builds)
        assertTrue(AviaryProtocolStore.trustedFor(true, stored, presented))
    }

    @Test fun aSecondRejectionStops() {
        var attempts = 0
        val error = runCatching {
            acceptChangedIdentityOnce(accept = { }) {
                attempts++
                throw UntrustedIdentityException("member")
            }
        }.exceptionOrNull()
        assertTrue(error is UntrustedIdentityException)
        assertEquals(2, attempts)
    }
}
