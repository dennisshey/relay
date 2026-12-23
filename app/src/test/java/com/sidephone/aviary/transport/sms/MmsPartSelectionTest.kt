package com.sidephone.aviary.transport.sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MmsPartSelectionTest {

    @Test
    fun keepsImageVideoAudioAndVcardWhileExcludingVcardAndSmilFromText() {
        val vcard = "BEGIN:VCARD\nFN:Ada Lovelace\nEND:VCARD".toByteArray()
        val parts = listOf(
            MmsPdu.Part("application/smil", "<smil/>".toByteArray()),
            MmsPdu.Part("application/smil+xml", "<smil/>".toByteArray()),
            MmsPdu.Part("text/plain; charset=utf-8", "See attached".toByteArray()),
            MmsPdu.Part("image/jpeg", byteArrayOf(1, 2)),
            MmsPdu.Part("video/mp4", byteArrayOf(3, 4)),
            MmsPdu.Part("audio/amr", byteArrayOf(5, 6)),
            MmsPdu.Part("text/x-vCard; charset=utf-8", vcard),
            MmsPdu.Part("text/vcard", vcard),
            MmsPdu.Part("text/plain", "Second line".toByteArray()),
            MmsPdu.Part("application/octet-stream", byteArrayOf(7)),
        )

        val selected = MmsPdu.selectParts(parts)

        assertEquals("See attached\nSecond line", selected.text)
        assertEquals(
            listOf("image/jpeg", "video/mp4", "audio/amr", "text/x-vCard; charset=utf-8", "text/vcard"),
            selected.media.map { it.contentType },
        )
    }

    @Test
    fun vcardOnlyMmsProducesEmptyTextAndSingleMediaPart() {
        val vcard = "BEGIN:VCARD\nFN:Test\nEND:VCARD".toByteArray()
        val selected = MmsPdu.selectParts(
            listOf(
                MmsPdu.Part("application/smil", "<smil/>".toByteArray()),
                MmsPdu.Part("text/vcard", vcard),
            )
        )
        assertEquals("", selected.text)
        assertEquals(1, selected.media.size)
        assertEquals("text/vcard", selected.media.first().contentType)
    }

    @Test
    fun multipartSmsTrackerRequiresAllPartsForSentAndDelivered() {
        val tracker = SmsPartTracker()

        // Single part
        assertEquals(SmsSentOutcome.ALL_SENT, tracker.onSent(1L, 0, 1, ok = true))
        assertEquals(SmsSentOutcome.FAILED, tracker.onSent(2L, 0, 1, ok = false))
        assertTrue(tracker.onDelivered(1L, 0, 1, ok = true))
        assertFalse(tracker.onDelivered(1L, 0, 1, ok = false))

        // Multipart success (3 parts)
        assertEquals(SmsSentOutcome.PENDING, tracker.onSent(10L, 0, 3, ok = true))
        assertEquals(SmsSentOutcome.PENDING, tracker.onSent(10L, 1, 3, ok = true))
        assertEquals(SmsSentOutcome.ALL_SENT, tracker.onSent(10L, 2, 3, ok = true))

        assertFalse(tracker.onDelivered(10L, 0, 3, ok = true))
        assertFalse(tracker.onDelivered(10L, 2, 3, ok = true))
        assertTrue(tracker.onDelivered(10L, 1, 3, ok = true))

        // Multipart failure: one bad part prevents ALL_SENT even if others succeed
        assertEquals(SmsSentOutcome.PENDING, tracker.onSent(20L, 0, 2, ok = true))
        assertEquals(SmsSentOutcome.FAILED, tracker.onSent(20L, 1, 2, ok = false))
        assertEquals(SmsSentOutcome.PENDING, tracker.onSent(20L, 0, 2, ok = true))

        // Reset clears prior failed state for resend
        tracker.reset(20L)
        assertEquals(SmsSentOutcome.PENDING, tracker.onSent(20L, 0, 2, ok = true))
        assertEquals(SmsSentOutcome.ALL_SENT, tracker.onSent(20L, 1, 2, ok = true))
    }
}
