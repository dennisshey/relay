package com.sidephone.aviary.transport.sms

import com.sidephone.aviary.data.InMemoryStore
import com.sidephone.aviary.data.InboxCategory
import com.sidephone.aviary.data.MessageEntity
import com.sidephone.aviary.data.MessageStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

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

    @Test
    fun multipartSmsTrackerPersistsAcrossProcessRestartAndRespectsStatusOrder() = runBlocking {
        val dir = Files.createTempDirectory("relay-sms-parts").toFile()
        val stateFile = File(dir, "sms_parts.json")
        try {
            val repo = InMemoryStore().repository()
            val convo = repo.upsertConversation(
                transportId = SmsTransport.ID,
                externalId = "thread-1",
                address = "+13145550101",
                title = "Maya",
                category = InboxCategory.PRIMARY,
            )
            val rowId = repo.recordMessage(
                MessageEntity(
                    conversationId = convo.id,
                    transportId = SmsTransport.ID,
                    externalId = null,
                    sender = "me",
                    body = "A very long multipart message",
                    timestamp = 1_000L,
                    outgoing = true,
                    status = MessageStatus.PENDING,
                ),
                expectedConversation = convo,
            )

            // Process 1: part 0 of 3 succeeds -> row stays PENDING.
            val process1 = SmsPartTracker(stateFile)
            val out0 = process1.onSent(rowId, part = 0, total = 3, ok = true)
            assertEquals(SmsSentOutcome.PENDING, out0)
            applySmsSentStatus(repo, rowId, out0)
            assertEquals(MessageStatus.PENDING, repo.message(rowId)?.status)

            // Process dies and restarts: new SmsPartTracker reads persisted state from disk.
            val process2 = SmsPartTracker(stateFile)
            val out1 = process2.onSent(rowId, part = 1, total = 3, ok = true)
            assertEquals(SmsSentOutcome.PENDING, out1)
            applySmsSentStatus(repo, rowId, out1)
            assertEquals(MessageStatus.PENDING, repo.message(rowId)?.status)

            // Another restart before final part arrives.
            val process3 = SmsPartTracker(stateFile)
            val out2 = process3.onSent(rowId, part = 2, total = 3, ok = true)
            assertEquals(SmsSentOutcome.ALL_SENT, out2)
            applySmsSentStatus(repo, rowId, out2) { "sms-ext-42" }
            assertEquals(MessageStatus.SENT, repo.message(rowId)?.status)
            assertEquals("sms-ext-42", repo.message(rowId)?.externalId)

            // Delivery callbacks split across a restart advance SENT -> DELIVERED only when all arrive.
            assertFalse(process3.onDelivered(rowId, part = 0, total = 3, ok = true))
            assertFalse(process3.onDelivered(rowId, part = 1, total = 3, ok = true))
            val process4 = SmsPartTracker(stateFile)
            assertTrue(process4.onDelivered(rowId, part = 2, total = 3, ok = true))
            applySmsDeliveredStatus(repo, rowId)
            assertEquals(MessageStatus.DELIVERED, repo.message(rowId)?.status)

            // Late sent/failed callbacks never downgrade DELIVERED or READ.
            applySmsSentStatus(repo, rowId, SmsSentOutcome.ALL_SENT) { "sms-ext-99" }
            assertEquals(MessageStatus.DELIVERED, repo.message(rowId)?.status)
            applySmsSentStatus(repo, rowId, SmsSentOutcome.FAILED)
            assertEquals(MessageStatus.DELIVERED, repo.message(rowId)?.status)

            repo.setMessageStatus(rowId, MessageStatus.READ)
            applySmsSentStatus(repo, rowId, SmsSentOutcome.ALL_SENT)
            applySmsSentStatus(repo, rowId, SmsSentOutcome.FAILED)
            applySmsDeliveredStatus(repo, rowId)
            assertEquals(MessageStatus.READ, repo.message(rowId)?.status)

            // A part failure persisted before restart prevents ALL_SENT after restart until reset.
            val failedRow = 99L
            val beforeCrash = SmsPartTracker(stateFile)
            assertEquals(SmsSentOutcome.FAILED, beforeCrash.onSent(failedRow, part = 0, total = 2, ok = false))
            val afterCrash = SmsPartTracker(stateFile)
            assertEquals(SmsSentOutcome.PENDING, afterCrash.onSent(failedRow, part = 1, total = 2, ok = true))
            afterCrash.reset(failedRow)
            val afterResetRestart = SmsPartTracker(stateFile)
            assertEquals(SmsSentOutcome.PENDING, afterResetRestart.onSent(failedRow, part = 0, total = 2, ok = true))
            assertEquals(SmsSentOutcome.ALL_SENT, afterResetRestart.onSent(failedRow, part = 1, total = 2, ok = true))
        } finally {
            dir.deleteRecursively()
        }
    }
}
