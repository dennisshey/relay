package com.sidephone.aviary.transport.instagram

import com.sidephone.aviary.data.BackupSnapshot
import com.sidephone.aviary.data.ConversationEntity
import com.sidephone.aviary.data.InMemoryStore
import com.sidephone.aviary.data.InboxCategory
import com.sidephone.aviary.data.MessageEntity
import com.sidephone.aviary.data.MessageStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstagramMediaAndGroupTest {

    @Test
    fun classifiesPhotosVideosVoiceAndRejectsGenericFiles() {
        assertEquals(
            InstagramMediaKind.Photo,
            classifyInstagramMedia("image/jpeg", "pic.jpg", 1024),
        )
        assertEquals(
            InstagramMediaKind.Photo,
            classifyInstagramMedia("application/octet-stream", "pic.png", 1024),
        )
        assertEquals(
            InstagramMediaKind.Video("video/mp4"),
            classifyInstagramMedia("video/mp4", "clip.mp4", 5 * 1024 * 1024),
        )
        assertEquals(
            InstagramMediaKind.Video("video/quicktime"),
            classifyInstagramMedia("video/quicktime", "clip.mov", 5 * 1024 * 1024),
        )
        assertEquals(
            InstagramMediaKind.Video("video/mp4"),
            classifyInstagramMedia(null, "clip.mp4", 1024),
        )
        assertEquals(
            InstagramMediaKind.Voice,
            classifyInstagramMedia("audio/mp4", "voice.m4a", 120_000),
        )

        val webm = classifyInstagramMedia("video/webm", "clip.webm", 1024)
        assertTrue(webm is InstagramMediaKind.Unsupported)
        assertTrue((webm as InstagramMediaKind.Unsupported).reason.contains("MP4"))

        val pdf = classifyInstagramMedia("application/pdf", "doc.pdf", 1024)
        assertTrue(pdf is InstagramMediaKind.Unsupported)
        assertEquals("Instagram doesn't support sending files", (pdf as InstagramMediaKind.Unsupported).reason)

        val ogg = classifyInstagramMedia("audio/ogg", "voice.ogg", 1024)
        assertTrue(ogg is InstagramMediaKind.Unsupported)

        val hugeVideo = classifyInstagramMedia("video/mp4", "big.mp4", InstagramApi.MAX_VIDEO_BYTES + 1)
        assertTrue(hugeVideo is InstagramMediaKind.Unsupported)
        assertTrue((hugeVideo as InstagramMediaKind.Unsupported).reason.contains("100 MB"))

        val hugePhoto = classifyInstagramMedia("image/jpeg", "big.jpg", InstagramApi.MAX_PHOTO_BYTES + 1)
        assertTrue(hugePhoto is InstagramMediaKind.Unsupported)
        assertTrue((hugePhoto as InstagramMediaKind.Unsupported).reason.contains("30 MB"))
    }

    @Test
    fun videoAndVoiceRuploadParamsIncludeRequiredFields() {
        val videoJson = JSONObject(InstagramApi.videoRuploadParamsJson("12345", 1080, 1920, 4200L))
        assertEquals("2", videoJson.getString("media_type"))
        assertEquals("1", videoJson.getString("is_direct"))
        assertEquals("12345", videoJson.getString("upload_id"))
        assertEquals("1080", videoJson.getString("upload_media_width"))
        assertEquals("1920", videoJson.getString("upload_media_height"))
        assertEquals("4200", videoJson.getString("upload_media_duration_ms"))

        val voiceJson = JSONObject(InstagramApi.voiceRuploadParamsJson("99999", 3100L))
        assertEquals("11", voiceJson.getString("media_type"))
        assertEquals("1", voiceJson.getString("is_direct_voice"))
        assertEquals("99999", voiceJson.getString("upload_id"))
        assertEquals("3100", voiceJson.getString("upload_media_duration_ms"))
    }

    @Test
    fun parsesCreatedGroupThreadIdFromTopLevelOrNestedThread() {
        assertEquals(
            "340282366841710300949128123456789",
            InstagramApi.parseCreatedGroupThreadId(
                """{"status":"ok","thread_id":"340282366841710300949128123456789","is_group":true}""",
            ),
        )
        assertEquals(
            "987654321",
            InstagramApi.parseCreatedGroupThreadId(
                """{"status":"ok","thread":{"thread_id":"987654321"}}""",
            ),
        )
        assertNull(InstagramApi.parseCreatedGroupThreadId("""{"status":"fail","thread_id":"123"}"""))
        assertNull(InstagramApi.parseCreatedGroupThreadId("not json"))
    }

    @Test
    fun reconcileInstagramReactionsUsesPostRestoreConversationId() = runBlocking {
        val repo = InMemoryStore().repository()
        // Before restore: Alice is id = 1.
        val aliceBefore = repo.upsertConversation(
            transportId = InstagramTransport.ID,
            externalId = "thread-alice",
            address = "alice",
            title = "Alice",
            category = InboxCategory.PRIMARY,
        )
        assertEquals(1L, aliceBefore.id)

        // Restore moves Alice to id = 9 and puts Bob at id = 1.
        repo.restoreBackupSnapshot(
            BackupSnapshot(
                conversations = listOf(
                    ConversationEntity(
                        id = 1L,
                        transportId = InstagramTransport.ID,
                        externalId = "thread-bob",
                        address = "bob",
                        title = "Bob",
                        lastMessageAt = 100L,
                        lastPreview = "Bob",
                    ),
                    ConversationEntity(
                        id = 9L,
                        transportId = InstagramTransport.ID,
                        externalId = "thread-alice",
                        address = "alice",
                        title = "Alice",
                        lastMessageAt = 200L,
                        lastPreview = "Hey",
                    ),
                ),
                messages = listOf(
                    MessageEntity(
                        id = 50L,
                        conversationId = 9L,
                        transportId = InstagramTransport.ID,
                        externalId = "ig-item-1",
                        sender = "me",
                        body = "Dinner at 7?",
                        timestamp = 200L,
                        outgoing = true,
                        status = MessageStatus.SENT,
                    ),
                ),
                linkPreviews = emptyList(),
            )
        )

        val item = JSONObject().put(
            "reactions",
            JSONObject().put(
                "emojis",
                JSONArray().put(JSONObject().put("sender_id", "alice-pk").put("emoji", "❤️")),
            ),
        )
        val notice = reconcileInstagramReactions(repo, "ig-item-1", item, me = "me-pk")
        assertNotNull(notice)
        assertEquals(9L, notice!!.conversation.id)
        assertEquals("thread-alice", notice.conversation.externalId)
        assertEquals("Alice", notice.conversation.title)
        assertEquals("❤️", notice.emoji)
        assertEquals("Dinner at 7?", notice.targetPreview)
        // Re-reconciling the exact same reaction does not re-notify.
        assertNull(reconcileInstagramReactions(repo, "ig-item-1", item, me = "me-pk"))
    }

    @Test
    fun sendMediaWithCaptionReportsFailureAndMarksCaptionFailedWhenCaptionSendFails() = runBlocking {
        val repo = InMemoryStore().repository()
        val convo = repo.upsertConversation(
            transportId = InstagramTransport.ID,
            externalId = "thread-1",
            address = "alice",
            title = "Alice",
            category = InboxCategory.PRIMARY,
        )

        val result = sendInstagramMediaWithCaption(
            repo = repo,
            conversation = convo,
            localPath = "/tmp/photo.jpg",
            storedMime = "image/jpeg",
            caption = "Look at this",
            failMessage = "Instagram photo send failed",
            sendMedia = { InstagramApi.NewThreadSend(itemId = "photo-item-1", threadId = "thread-1") },
            resolveThreadId = { null },
            sendCaption = { _, _ -> null },
        )

        assertTrue(result.isFailure)
        val msgs = repo.messages(convo.id).first()
        assertEquals(2, msgs.size)
        val photo = msgs[0]
        val caption = msgs[1]
        assertEquals("photo-item-1", photo.externalId)
        assertEquals(MessageStatus.SENT, photo.status)
        assertEquals("", photo.body)
        assertNull(caption.externalId)
        assertEquals(MessageStatus.FAILED, caption.status)
        assertEquals("Look at this", caption.body)
    }

    @Test
    fun sendMediaWithCaptionMarksBothSentWhenPhotoAndCaptionSucceed() = runBlocking {
        val repo = InMemoryStore().repository()
        val convo = repo.upsertConversation(
            transportId = InstagramTransport.ID,
            externalId = "user:42",
            address = "alice",
            title = "Alice",
            category = InboxCategory.PRIMARY,
        )

        val result = sendInstagramMediaWithCaption(
            repo = repo,
            conversation = convo,
            localPath = "/tmp/photo.jpg",
            storedMime = "image/jpeg",
            caption = "Caption ok",
            failMessage = "Instagram photo send failed",
            sendMedia = { InstagramApi.NewThreadSend(itemId = "photo-item-2", threadId = "thread-42") },
            resolveThreadId = { null },
            sendCaption = { threadId, text ->
                assertEquals("thread-42", threadId)
                assertEquals("Caption ok", text)
                "caption-item-2"
            },
        )

        assertTrue(result.isSuccess)
        assertEquals("thread-42", repo.getConversation(convo.id)?.externalId)
        val msgs = repo.messages(convo.id).first()
        assertEquals(2, msgs.size)
        assertEquals(MessageStatus.SENT, msgs[0].status)
        assertEquals("photo-item-2", msgs[0].externalId)
        assertEquals("", msgs[0].body)
        assertEquals(MessageStatus.SENT, msgs[1].status)
        assertEquals("caption-item-2", msgs[1].externalId)
        assertEquals("Caption ok", msgs[1].body)
    }

    @Test
    fun sendMediaWithCaptionFailsCaptionWhenUserThreadIdCannotBeResolved() = runBlocking {
        val repo = InMemoryStore().repository()
        val convo = repo.upsertConversation(
            transportId = InstagramTransport.ID,
            externalId = "user:99",
            address = "carol",
            title = "Carol",
            category = InboxCategory.PRIMARY,
        )

        var captionCalled = false
        val result = sendInstagramMediaWithCaption(
            repo = repo,
            conversation = convo,
            localPath = "/tmp/photo.jpg",
            storedMime = "image/jpeg",
            caption = "Unresolved thread",
            failMessage = "Instagram photo send failed",
            sendMedia = { InstagramApi.NewThreadSend(itemId = "photo-item-3", threadId = null) },
            resolveThreadId = { null },
            sendCaption = { _, _ -> captionCalled = true; "never" },
        )

        assertFalse(captionCalled)
        assertTrue(result.isFailure)
        val msgs = repo.messages(convo.id).first()
        assertEquals(2, msgs.size)
        assertEquals(MessageStatus.SENT, msgs[0].status)
        assertEquals(MessageStatus.FAILED, msgs[1].status)
        assertEquals("Unresolved thread", msgs[1].body)
    }
}
