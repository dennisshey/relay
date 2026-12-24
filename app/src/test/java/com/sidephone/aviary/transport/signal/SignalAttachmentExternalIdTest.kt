package com.sidephone.aviary.transport.signal

import com.sidephone.aviary.data.InMemoryStore
import com.sidephone.aviary.data.InboxCategory
import com.sidephone.aviary.data.MessageStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

    @Test
    fun extraAttachmentsKeepOriginalTimestampPreserveOrderAndReceiveReactions() = runBlocking {
        val repo = InMemoryStore().repository()
        val convo = repo.upsertConversation(
            transportId = SignalTransport.ID,
            externalId = "aci-1",
            address = "+13145550101",
            title = "Maya",
            category = InboxCategory.PRIMARY,
        )
        val originalTs = 1_700_000_000_000L
        val baseExternalId = "aci-1:$originalTs"
        val attachments = listOf(
            "/media/photo0.jpg" to "image/jpeg",
            "/media/photo1.jpg" to "image/jpeg",
            "/media/photo2.jpg" to "image/jpeg",
        )

        val built = buildSignalAttachmentMessages(
            conversationId = convo.id,
            messageExternalId = baseExternalId,
            messageSender = "aci-1",
            text = "Three photos",
            timestamp = originalTs,
            outgoing = false,
            status = MessageStatus.RECEIVED,
            attachments = attachments,
        )
        assertEquals(3, built.size)
        built.forEachIndexed { index, msg ->
            repo.recordMessage(msg, countUnread = index == 0, expectedConversation = convo)
        }

        // Display query (timestamp ASC, id ASC) keeps exact attachment order with identical original timestamp.
        val stored = repo.messages(convo.id).first()
        assertEquals(3, stored.size)
        assertEquals(listOf(originalTs, originalTs, originalTs), stored.map { it.timestamp })
        assertEquals(
            listOf("/media/photo0.jpg", "/media/photo1.jpg", "/media/photo2.jpg"),
            stored.map { it.mediaPath },
        )
        assertEquals(
            listOf(baseExternalId, "$baseExternalId#1", "$baseExternalId#2"),
            stored.map { it.externalId },
        )

        // Incoming reaction targeting the original Signal sent timestamp lands on the message.
        repo.applyReaction(
            transportId = SignalTransport.ID,
            targetExternalId = baseExternalId,
            from = "aci-2",
            emoji = "❤️",
            remove = false,
        )
        val reacted = repo.messageByExternal(SignalTransport.ID, baseExternalId)
        assertNotNull(reacted)
        assertEquals("""{"aci-2":"❤️"}""", reacted!!.reactions)
    }
}
