package com.sidephone.aviary.ui

import com.sidephone.aviary.data.InMemoryStore
import com.sidephone.aviary.data.InboxCategory
import com.sidephone.aviary.data.MessageEntity
import com.sidephone.aviary.data.MessageStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InboxUnreadBadgeTest {

    @Test
    fun badgeTextShowsOneThrough99AndCapsAt99Plus() {
        assertNull(formatUnreadBadge(-1))
        assertNull(formatUnreadBadge(0))
        assertEquals("1", formatUnreadBadge(1))
        assertEquals("2", formatUnreadBadge(2))
        assertEquals("14", formatUnreadBadge(14))
        assertEquals("99", formatUnreadBadge(99))
        assertEquals("99+", formatUnreadBadge(100))
        assertEquals("99+", formatUnreadBadge(250))
    }

    @Test
    fun signalLinkUriValidationAcceptsProvisioningLinksOnly() {
        assertEquals(true, isValidSignalLinkUri("sgnl://linkdevice?uuid=abc-123&pub_key=XYZ"))
        assertEquals(false, isValidSignalLinkUri("https://signal.org/linkdevice?uuid=abc&pub_key=XYZ"))
        assertEquals(false, isValidSignalLinkUri("sgnl://linkdevice?uuid=abc"))
    }

    @Test
    fun incomingMessagesIncrementRealUnreadCountAndMarkReadClearsIt() = runBlocking {
        val repo = InMemoryStore().repository()
        val convo = repo.upsertConversation("sms", "t1", "+13145550101", "Maya", InboxCategory.PRIMARY)

        repeat(3) { i ->
            repo.recordMessage(
                MessageEntity(
                    conversationId = convo.id,
                    transportId = "sms",
                    externalId = "in-$i",
                    sender = "+13145550101",
                    body = "Msg $i",
                    timestamp = 1_000L + i,
                    outgoing = false,
                    status = MessageStatus.RECEIVED,
                ),
                expectedConversation = convo,
            )
        }
        // Duplicate externalId must not inflate unread count.
        repo.recordMessage(
            MessageEntity(
                conversationId = convo.id,
                transportId = "sms",
                externalId = "in-1",
                sender = "+13145550101",
                body = "Msg 1",
                timestamp = 1_001L,
                outgoing = false,
                status = MessageStatus.RECEIVED,
            ),
            expectedConversation = convo,
        )
        // Outgoing message must not increment unread count.
        repo.recordMessage(
            MessageEntity(
                conversationId = convo.id,
                transportId = "sms",
                externalId = "out-1",
                sender = "me",
                body = "Reply",
                timestamp = 2_000L,
                outgoing = true,
                status = MessageStatus.SENT,
            ),
            expectedConversation = convo,
        )

        assertEquals(3, repo.getConversation(convo.id)?.unreadCount)

        repo.markRead(convo.id)
        assertEquals(0, repo.getConversation(convo.id)?.unreadCount)
    }
}
