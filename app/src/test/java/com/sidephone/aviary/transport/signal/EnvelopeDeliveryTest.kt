package com.sidephone.aviary.transport.signal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvelopeDeliveryTest {
    @Test fun decryptFailureIsRedeliveredUntilTheBoundThenAcknowledged() {
        assertEquals(EnvelopeFate.RETRY, envelopeFate(failed = true, duplicate = false, attempts = 1))
        assertEquals(EnvelopeFate.RETRY, envelopeFate(failed = true, duplicate = false, attempts = MAX_ENVELOPE_ATTEMPTS - 1))
        assertEquals(EnvelopeFate.ACK, envelopeFate(failed = true, duplicate = false, attempts = MAX_ENVELOPE_ATTEMPTS))
        assertEquals(500, websocketStatus(EnvelopeFate.RETRY))
        assertEquals(200, websocketStatus(EnvelopeFate.ACK))
    }

    @Test fun successAndDuplicatesAreDeletedFromTheServerQueue() {
        assertEquals(EnvelopeFate.ACK, envelopeFate(failed = false, duplicate = false, attempts = 1))
        assertEquals(EnvelopeFate.ACK, envelopeFate(failed = true, duplicate = true, attempts = 1))
    }

    @Test fun failureAfterDecryptIsNotAckedAsADuplicateWhilePlaintextIsSaved() {
        val saved = PendingPlaintext("sender", 1, "", "body".encodeToByteArray())
        val restored = PendingPlaintext.decode(saved.encode())
        assertEquals(saved.sender, restored.sender)
        assertEquals(saved.device, restored.device)
        assertArrayEquals(saved.bytes, restored.bytes)
        // Redelivery looks like a duplicate because the ratchet already moved, but the
        // plaintext is still waiting to be recorded, so the envelope stays queued.
        assertEquals(
            EnvelopeFate.RETRY,
            envelopeFate(failed = true, duplicate = true, attempts = 1, savedPlaintext = true),
        )
        assertEquals(
            EnvelopeFate.ACK,
            envelopeFate(failed = true, duplicate = true, attempts = 1, savedPlaintext = false),
        )
    }

    @Test fun acknowledgingDropsSavedPlaintextIncludingTheGiveUpAttempt() {
        val giveUp = envelopeFate(failed = true, duplicate = false, attempts = MAX_ENVELOPE_ATTEMPTS, savedPlaintext = true)
        assertEquals(EnvelopeFate.ACK, giveUp)
        assertTrue(dropSavedPlaintext(giveUp))
        assertFalse(dropSavedPlaintext(EnvelopeFate.RETRY))
        assertTrue(dropSavedPlaintext(envelopeFate(failed = false, duplicate = false, attempts = 1, savedPlaintext = true)))
    }

    @Test fun redeliveryKeyUsesTheServerGuidAndNotTheCiphertext() {
        val secret = "hello +15551212"
        val body = MiniProto.Writer()
            .varint(1, 6)
            .varint(5, 42)
            .string(9, "11111111-1111-4111-8111-111111111111")
            .bytes(8, secret.encodeToByteArray())
            .toByteArray()
        val key = envelopeAttemptKey(body)
        assertEquals("g:11111111-1111-4111-8111-111111111111", key)
        assertFalse(key.contains("1555"))
        assertFalse(key.contains("hello"))

        val withoutGuid = MiniProto.Writer()
            .varint(1, 1)
            .varint(5, 7)
            .bytes(8, secret.encodeToByteArray())
            .toByteArray()
        val hashed = envelopeAttemptKey(withoutGuid)
        assertFalse(hashed.contains("1555"))
        assertFalse(hashed.contains("hello"))
        assertFalse(envelopeAttemptKey(MiniProto.Writer().varint(1, 1).bytes(8, byteArrayOf(1)).toByteArray()) == hashed)
    }
}
