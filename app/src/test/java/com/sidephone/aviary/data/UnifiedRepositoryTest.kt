package com.sidephone.aviary.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedRepositoryTest {

    @Test
    fun restoreRaceReResolvesConversationWhenIdIsReusedForAnotherChat() = runBlocking {
        val store = InMemoryStore()
        val repo = store.repository()

        // Before restore: Alice owns conversation id = 1.
        val aliceBefore = repo.upsertConversation(
            transportId = "signal",
            externalId = "aci-alice",
            address = "+13145550101",
            title = "Alice",
            category = InboxCategory.PRIMARY,
        )
        assertEquals(1L, aliceBefore.id)

        // Restore replaces the table so Bob now owns id = 1 and Alice owns id = 2.
        val backup = BackupSnapshot(
            conversations = listOf(
                ConversationEntity(
                    id = 1L,
                    transportId = "signal",
                    externalId = "aci-bob",
                    address = "+13145550102",
                    title = "Bob",
                    lastMessageAt = 100L,
                    lastPreview = "Hey from Bob",
                ),
                ConversationEntity(
                    id = 2L,
                    transportId = "signal",
                    externalId = "aci-alice",
                    address = "+13145550101",
                    title = "Alice",
                    lastMessageAt = 50L,
                    lastPreview = "Old Alice msg",
                ),
            ),
            messages = emptyList(),
            linkPreviews = emptyList(),
        )
        repo.restoreBackupSnapshot(backup)

        // Transport loaded aliceBefore (id = 1) before restore, then records Alice's inbound message.
        val rowId = repo.recordMessage(
            MessageEntity(
                conversationId = aliceBefore.id,
                transportId = "signal",
                externalId = "aci-alice:500",
                sender = "aci-alice",
                body = "Private message from Alice",
                timestamp = 500L,
                outgoing = false,
                status = MessageStatus.RECEIVED,
            ),
            expectedConversation = aliceBefore,
        )
        assertTrue(rowId > 0)

        // Bob (id = 1) must NOT receive Alice's message or preview.
        assertTrue(repo.messages(1L).first().isEmpty())
        assertEquals("Hey from Bob", repo.getConversation(1L)?.lastPreview)

        // Alice (id = 2) must receive her message.
        val aliceMsgs = repo.messages(2L).first()
        assertEquals(1, aliceMsgs.size)
        assertEquals("Private message from Alice", aliceMsgs[0].body)
        assertEquals("Private message from Alice", repo.getConversation(2L)?.lastPreview)
    }

    @Test
    fun restoreRaceRecreatesConversationWhenMissingFromBackupAndIdReused() = runBlocking {
        val store = InMemoryStore()
        val repo = store.repository()

        val aliceBefore = repo.upsertConversation(
            transportId = "signal",
            externalId = "aci-alice",
            address = "+13145550101",
            title = "Alice",
            category = InboxCategory.PRIMARY,
        )
        assertEquals(1L, aliceBefore.id)

        // Backup contains ONLY Bob at id = 1.
        repo.restoreBackupSnapshot(
            BackupSnapshot(
                conversations = listOf(
                    ConversationEntity(
                        id = 1L,
                        transportId = "signal",
                        externalId = "aci-bob",
                        address = "+13145550102",
                        title = "Bob",
                        lastMessageAt = 100L,
                        lastPreview = "Bob only",
                    )
                ),
                messages = emptyList(),
                linkPreviews = emptyList(),
            )
        )

        val rowId = repo.recordMessage(
            MessageEntity(
                conversationId = aliceBefore.id,
                transportId = "signal",
                externalId = "aci-alice:600",
                sender = "aci-alice",
                body = "New from Alice",
                timestamp = 600L,
                outgoing = false,
                status = MessageStatus.RECEIVED,
            ),
            expectedConversation = aliceBefore,
        )
        assertTrue(rowId > 0)

        // Bob (id = 1) stays clean.
        assertTrue(repo.messages(1L).first().isEmpty())
        assertEquals("Bob only", repo.getConversation(1L)?.lastPreview)

        // Alice gets a newly created conversation row with her message attached.
        val aliceAfter = repo.conversationByExternal("signal", "aci-alice")
        assertNotNull(aliceAfter)
        assertNotEquals(1L, aliceAfter!!.id)
        val aliceMsgs = repo.messages(aliceAfter.id).first()
        assertEquals(1, aliceMsgs.size)
        assertEquals("New from Alice", aliceMsgs[0].body)
    }

    @Test
    fun concurrentRestoreAndRecordMessageSerializeSafely() = runBlocking {
        val store = InMemoryStore()
        val repo = store.repository()

        val aliceBefore = repo.upsertConversation(
            transportId = "signal",
            externalId = "aci-alice",
            address = "+13145550101",
            title = "Alice",
            category = InboxCategory.PRIMARY,
        )

        val restoreEnteredTx = CompletableDeferred<Unit>()
        val allowRestoreToFinish = CompletableDeferred<Unit>()
        var intercepted = false
        store.onTransactionStart = {
            if (!intercepted) {
                intercepted = true
                restoreEnteredTx.complete(Unit)
                allowRestoreToFinish.await()
            }
        }

        val restoreJob = launch(Dispatchers.Default) {
            repo.restoreBackupSnapshot(
                BackupSnapshot(
                    conversations = listOf(
                        ConversationEntity(
                            id = 1L,
                            transportId = "sms",
                            externalId = "thread-bob",
                            address = "+13145550102",
                            title = "Bob",
                            lastMessageAt = 100L,
                            lastPreview = "Bob SMS",
                        ),
                        ConversationEntity(
                            id = 7L,
                            transportId = "signal",
                            externalId = "aci-alice",
                            address = "+13145550101",
                            title = "Alice",
                            lastMessageAt = 50L,
                            lastPreview = "Old",
                        ),
                    ),
                    messages = emptyList(),
                    linkPreviews = emptyList(),
                )
            )
        }

        restoreEnteredTx.await()
        // Launch recordMessage while restore is mid-transaction holding the lock.
        val recordJob = launch(Dispatchers.Default) {
            repo.recordMessage(
                MessageEntity(
                    conversationId = aliceBefore.id,
                    transportId = "signal",
                    externalId = "aci-alice:999",
                    sender = "aci-alice",
                    body = "Raced inbound",
                    timestamp = 999L,
                    outgoing = false,
                    status = MessageStatus.RECEIVED,
                ),
                expectedConversation = aliceBefore,
            )
        }

        allowRestoreToFinish.complete(Unit)
        restoreJob.join()
        recordJob.join()

        // Bob (id = 1) must have zero messages; Alice (id = 7) has the raced inbound message.
        assertTrue(repo.messages(1L).first().isEmpty())
        val aliceMsgs = repo.messages(7L).first()
        assertEquals(1, aliceMsgs.size)
        assertEquals("Raced inbound", aliceMsgs[0].body)
    }

    @Test
    fun mergeConversationsPreservesBlockedArchivedAndPinnedFromEitherSide() = runBlocking {
        val repo = InMemoryStore().repository()

        // Case 1: flags set on source, unset on target -> carried onto kept target.
        val target = repo.upsertConversation("sms", "t-1", "+13145550101", "Maya", InboxCategory.PRIMARY)
        val source = repo.upsertConversation("imessage", "tel:+13145550101", "+13145550101", "Maya", InboxCategory.PRIMARY)
        repo.setBlocked(source.id, true)
        repo.setArchived(source.id, true)
        repo.setPinned(source.id, true)
        repo.recordMessage(
            MessageEntity(
                conversationId = source.id,
                transportId = "imessage",
                externalId = "guid-1",
                sender = "+13145550101",
                body = "From iMessage",
                timestamp = 1_000L,
                outgoing = false,
                status = MessageStatus.RECEIVED,
            ),
            expectedConversation = source,
        )

        repo.mergeConversations(target.id, source.id)

        assertNull(repo.getConversation(source.id))
        val kept = repo.getConversation(target.id)!!
        assertTrue(kept.blocked)
        assertTrue(kept.archived)
        assertTrue(kept.pinned)
        assertEquals(1, repo.messages(target.id).first().size)

        // Case 2: flags set on target, unset on source -> target keeps its flags.
        val target2 = repo.upsertConversation("sms", "t-2", "+13145550102", "Sam", InboxCategory.PRIMARY)
        val source2 = repo.upsertConversation("imessage", "tel:+13145550102", "+13145550102", "Sam", InboxCategory.PRIMARY)
        repo.setBlocked(target2.id, true)
        repo.setArchived(target2.id, true)
        repo.setPinned(target2.id, true)

        repo.mergeConversations(target2.id, source2.id)

        val kept2 = repo.getConversation(target2.id)!!
        assertTrue(kept2.blocked)
        assertTrue(kept2.archived)
        assertTrue(kept2.pinned)

        // Case 3: unflagged stays unflagged.
        val target3 = repo.upsertConversation("sms", "t-3", "+13145550103", "Pat", InboxCategory.PRIMARY)
        val source3 = repo.upsertConversation("imessage", "tel:+13145550103", "+13145550103", "Pat", InboxCategory.PRIMARY)
        repo.mergeConversations(target3.id, source3.id)

        val kept3 = repo.getConversation(target3.id)!!
        assertFalse(kept3.blocked)
        assertFalse(kept3.archived)
        assertFalse(kept3.pinned)
    }

    @Test
    fun mergePhoneDuplicatesCarriesFlagsOntoSurvivingSmsThread() = runBlocking {
        val repo = InMemoryStore().repository()
        val sms = repo.upsertConversation("sms", "t-10", "+13145550199", "Taylor", InboxCategory.PRIMARY)
        val im = repo.upsertConversation("imessage", "tel:+13145550199", "314-555-0199", "Taylor", InboxCategory.PRIMARY)
        repo.setBlocked(im.id, true)
        repo.setArchived(im.id, true)
        repo.setPinned(im.id, true)

        repo.mergePhoneDuplicates()

        assertNull(repo.getConversation(im.id))
        val kept = repo.getConversation(sms.id)!!
        assertTrue(kept.blocked)
        assertTrue(kept.archived)
        assertTrue(kept.pinned)
    }
}
