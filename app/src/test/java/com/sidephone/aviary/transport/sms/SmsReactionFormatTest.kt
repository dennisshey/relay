package com.sidephone.aviary.transport.sms

import com.sidephone.aviary.data.InMemoryStore
import com.sidephone.aviary.data.InboxCategory
import com.sidephone.aviary.data.MessageEntity
import com.sidephone.aviary.data.MessageStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    @Test
    fun parsesIncomingAddAndRemoveSmsReactions() {
        assertEquals(
            ParsedSmsReaction("👍", true, SmsReactionTarget.Quote("Sounds good")),
            parseSmsReactionText("Liked “Sounds good”"),
        )
        assertEquals(
            ParsedSmsReaction("❤️", true, SmsReactionTarget.Quote("See you at 7")),
            parseSmsReactionText("Loved \"See you at 7\""),
        )
        assertEquals(
            ParsedSmsReaction("😂", true, SmsReactionTarget.Quote("Haha")),
            parseSmsReactionText("Laughed at “Haha”"),
        )
        assertEquals(
            ParsedSmsReaction("🔥", true, SmsReactionTarget.Quote("Nice")),
            parseSmsReactionText("Reacted 🔥 to “Nice”"),
        )
        assertEquals(
            ParsedSmsReaction("👍", false, SmsReactionTarget.Quote("Sounds good")),
            parseSmsReactionText("Removed a like from “Sounds good”"),
        )
        assertEquals(
            ParsedSmsReaction("❤️", false, SmsReactionTarget.Image),
            parseSmsReactionText("Removed a heart from an image"),
        )
        assertEquals(
            ParsedSmsReaction("🔥", false, SmsReactionTarget.Quote("Nice")),
            parseSmsReactionText("Removed 🔥 from “Nice”"),
        )
        // Ordinary sentences must not parse as reactions.
        assertNull(parseSmsReactionText("Liked it"))
        assertNull(parseSmsReactionText("Loved “Sounds good” and more"))
        assertNull(parseSmsReactionText("Removed keys from \"table\""))
    }

    @Test
    fun incomingSmsReactionAppliesAndRemovesWithoutStoringPlainBubble() = runBlocking {
        val repo = InMemoryStore().repository()
        val convo = repo.upsertConversation("sms", "t1", "+13145550101", "Alice", InboxCategory.PRIMARY)
        val otherConvo = repo.upsertConversation("sms", "t2", "+13145550102", "Bob", InboxCategory.PRIMARY)

        val longBody = "Meet at the south entrance by the fountain right after the meeting finishes around seven o'clock"
        val targetId = repo.recordMessage(
            MessageEntity(
                conversationId = convo.id,
                transportId = "sms",
                externalId = "101",
                sender = "me",
                body = "Sounds good",
                timestamp = 1000L,
                outgoing = true,
                status = MessageStatus.SENT,
            ),
            expectedConversation = convo,
        )
        val longId = repo.recordMessage(
            MessageEntity(
                conversationId = convo.id,
                transportId = "sms",
                externalId = "102",
                sender = "me",
                body = longBody,
                timestamp = 2000L,
                outgoing = true,
                status = MessageStatus.SENT,
            ),
            expectedConversation = convo,
        )
        val photoId = repo.recordMessage(
            MessageEntity(
                conversationId = convo.id,
                transportId = "sms",
                externalId = null,
                sender = "me",
                body = "",
                timestamp = 3000L,
                outgoing = true,
                status = MessageStatus.SENT,
                mediaPath = "/tmp/pic.jpg",
                mediaType = "image/jpeg",
            ),
            expectedConversation = convo,
        )

        // Add reaction via curly-quoted text phrase.
        val added = recordIncomingSmsOrReaction(
            repo = repo,
            convo = convo,
            externalId = "103",
            sender = "+13145550101",
            body = "Liked “Sounds good”",
            timestamp = 4000L,
        )
        assertTrue(added is IncomingSmsOutcome.ReactionApplied)
        assertEquals(3, repo.messages(convo.id).first().size)
        assertEquals("👍", JSONObject(repo.message(targetId)!!.reactions!!).getString("+13145550101"))

        // Remove reaction phrase clears the sender's reaction without adding a bubble.
        val removed = recordIncomingSmsOrReaction(
            repo = repo,
            convo = convo,
            externalId = "104",
            sender = "+13145550101",
            body = "Removed a like from “Sounds good”",
            timestamp = 5000L,
        )
        assertTrue(removed is IncomingSmsOutcome.ReactionApplied)
        assertEquals(3, repo.messages(convo.id).first().size)
        assertNull(repo.message(targetId)!!.reactions)

        // Truncated long-body phrase matches the earlier long message.
        val truncatedPhrase = formatSmsReactionText("❤️", longBody, null, add = true)
        val longAdded = recordIncomingSmsOrReaction(
            repo = repo,
            convo = convo,
            externalId = "105",
            sender = "+13145550101",
            body = truncatedPhrase,
            timestamp = 6000L,
        )
        assertTrue(longAdded is IncomingSmsOutcome.ReactionApplied)
        assertEquals("❤️", JSONObject(repo.message(longId)!!.reactions!!).getString("+13145550101"))

        // Media-only reaction matches an earlier MMS photo (even with null externalId).
        val mediaAdded = recordIncomingSmsOrReaction(
            repo = repo,
            convo = convo,
            externalId = null,
            sender = "+13145550101",
            body = "Loved an image",
            timestamp = 7000L,
        )
        assertTrue(mediaAdded is IncomingSmsOutcome.ReactionApplied)
        assertEquals("❤️", JSONObject(repo.message(photoId)!!.reactions!!).getString("+13145550101"))
        assertEquals(3, repo.messages(convo.id).first().size)

        // Unmatched phrase in another thread (where "Sounds good" does not exist) stays a normal text.
        val unmatched = recordIncomingSmsOrReaction(
            repo = repo,
            convo = otherConvo,
            externalId = "201",
            sender = "+13145550102",
            body = "Liked “Sounds good”",
            timestamp = 8000L,
        )
        assertTrue(unmatched is IncomingSmsOutcome.MessageInserted)
        val bobMsgs = repo.messages(otherConvo.id).first()
        assertEquals(1, bobMsgs.size)
        assertEquals("Liked “Sounds good”", bobMsgs[0].body)
        assertNotNull(bobMsgs[0].externalId)
    }
}
