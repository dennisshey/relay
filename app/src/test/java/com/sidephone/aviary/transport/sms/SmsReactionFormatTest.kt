package com.sidephone.aviary.transport.sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsReactionFormatTest {

    @Test
    fun formatsStandardIosAndGoogleMessagesSmsTapbacks() {
        assertEquals("Loved “See you at 7”", formatSmsReactionText("❤️", "See you at 7", null, add = true))
        assertEquals("Liked “Sounds good”", formatSmsReactionText("👍", "Sounds good", null, add = true))
        assertEquals("Disliked “Rain again”", formatSmsReactionText("👎", "Rain again", null, add = true))
        assertEquals("Laughed at “Haha”", formatSmsReactionText("😂", "Haha", null, add = true))
        assertEquals("Emphasized “Don't forget”", formatSmsReactionText("‼️", "Don't forget", null, add = true))
        assertEquals("Questioned “Which door?”", formatSmsReactionText("❓", "Which door?", null, add = true))
        assertEquals("Reacted 🔥 to “Nice”", formatSmsReactionText("🔥", "Nice", null, add = true))
    }

    @Test
    fun formatsRemovalsMediaOnlyAndLongBodies() {
        assertEquals(
            "Removed a like from “Sounds good”",
            formatSmsReactionText("👍", "Sounds good", null, add = false),
        )
        assertEquals(
            "Removed a heart from an image",
            formatSmsReactionText("❤️", "", "image/jpeg", add = false),
        )
        assertEquals("Liked a video", formatSmsReactionText("👍", "", "video/mp4", add = true))
        assertEquals("Liked an audio message", formatSmsReactionText("👍", "", "audio/mp4", add = true))
        assertEquals("Liked an attachment", formatSmsReactionText("👍", "", "application/pdf", add = true))

        val longText = "a".repeat(120)
        val formatted = formatSmsReactionText("👍", longText, null, add = true)
        assertTrue(formatted.startsWith("Liked “"))
        assertTrue(formatted.endsWith("…”"))
        assertTrue(formatted.length < 100)
    }
}
