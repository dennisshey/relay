package com.sidephone.aviary.ui

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiAttachmentBatchTest {

    @Test
    fun sendsAllItemsInOrderAttachingCaptionOnlyToFirstAndContinuesPastFailures() = runBlocking {
        val calls = mutableListOf<Pair<String, Boolean>>()
        val outcomes = sendAttachmentBatch(
            items = listOf("a.jpg", "b.pdf", "c.mp4"),
            labelFor = { it },
            sendOne = { name, isFirst ->
                calls += name to isFirst
                when (name) {
                    "b.pdf" -> Result.failure(UnsupportedOperationException("Instagram doesn't support sending files"))
                    else -> Result.success(Unit)
                }
            },
        )

        assertEquals(listOf("a.jpg" to true, "b.pdf" to false, "c.mp4" to false), calls)
        assertEquals(
            listOf(
                BatchAttachmentOutcome.Sent("a.jpg"),
                BatchAttachmentOutcome.Failed("b.pdf", "Instagram doesn't support sending files"),
                BatchAttachmentOutcome.Sent("c.mp4"),
            ),
            outcomes,
        )
        assertEquals(
            "Sent 2 of 3. Failed: b.pdf: Instagram doesn't support sending files",
            formatBatchAttachmentFailures(outcomes),
        )
    }

    @Test
    fun catchesThrownExceptionsPerItemAndFormatsAllFailureAndSuccessCases() = runBlocking {
        val allGood = sendAttachmentBatch(
            items = listOf("one.jpg", "two.jpg"),
            labelFor = { it },
            sendOne = { _, _ -> Result.success(Unit) },
        )
        assertNull(formatBatchAttachmentFailures(allGood))

        val singleFail = sendAttachmentBatch(
            items = listOf("Attachment"),
            labelFor = { it },
            sendOne = { _, _ -> throw IllegalStateException("Too large") },
        )
        assertEquals("Too large", formatBatchAttachmentFailures(singleFail))

        val allFailed = sendAttachmentBatch(
            items = listOf("doc.pdf", "clip.webm"),
            labelFor = { it },
            sendOne = { item, _ ->
                if (item == "doc.pdf") Result.failure(UnsupportedOperationException("No files"))
                else Result.failure(UnsupportedOperationException("MP4 only"))
            },
        )
        val summary = formatBatchAttachmentFailures(allFailed)!!
        assertTrue(summary.startsWith("Couldn't send 2 items:"))
        assertTrue(summary.contains("doc.pdf: No files"))
        assertTrue(summary.contains("clip.webm: MP4 only"))
    }
}
