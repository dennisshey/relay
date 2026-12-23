package com.sidephone.aviary.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
    fun concurrentRestoreWithMediaStorePreservesInboundMessageDuringAttachmentWrite() = runBlocking {
        val destDir = Files.createTempDirectory("relay-r2-1-media").toFile()
        try {
            val destMedia = MediaStore(destDir)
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

            val photoBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 7, 8, 9)
            val oldPhotoPath = "/old/device/photo.jpg"
            val backup = BackupSnapshot(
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
                        id = 5L,
                        transportId = "signal",
                        externalId = "aci-alice",
                        address = "+13145550101",
                        title = "Alice",
                        lastMessageAt = 200L,
                        lastPreview = "Old photo",
                    ),
                ),
                messages = listOf(
                    MessageEntity(
                        id = 10L,
                        conversationId = 5L,
                        transportId = "signal",
                        externalId = "aci-alice:200",
                        sender = "aci-alice",
                        body = "Old photo",
                        timestamp = 200L,
                        outgoing = false,
                        status = MessageStatus.RECEIVED,
                        mediaPath = oldPhotoPath,
                        mediaType = "image/jpeg",
                    ),
                ),
                linkPreviews = emptyList(),
                attachments = listOf(BackupAttachment(path = oldPhotoPath, bytes = photoBytes)),
            )

            val attachmentWriteStarted = CompletableDeferred<Unit>()
            val allowAttachmentWriteFinish = CountDownLatch(1)

            val restoreJob = launch(Dispatchers.IO) {
                repo.restoreBackupSnapshot(backup, destMedia) {
                    attachmentWriteStarted.complete(Unit)
                    allowAttachmentWriteFinish.await(5, TimeUnit.SECONDS)
                }
            }

            attachmentWriteStarted.await()

            var recordOutcome: RecordMessageOutcome? = null
            val recordJob = launch(Dispatchers.Default) {
                recordOutcome = repo.recordMessageWithConversation(
                    MessageEntity(
                        conversationId = aliceBefore.id,
                        transportId = "signal",
                        externalId = "aci-alice:900",
                        sender = "aci-alice",
                        body = "Arrived during attachment write",
                        timestamp = 900L,
                        outgoing = false,
                        status = MessageStatus.RECEIVED,
                    ),
                    expectedConversation = aliceBefore,
                )
            }

            // Give recordJob a chance to contend on restoreLock; it must wait until restore finishes.
            delay(50)
            assertTrue(recordJob.isActive)

            allowAttachmentWriteFinish.countDown()
            restoreJob.join()
            recordJob.join()

            // Inbound message survived and was returned with Alice's post-restore conversation id (5).
            val inserted = recordOutcome as? RecordMessageOutcome.Inserted
            assertNotNull(inserted)
            assertEquals(5L, inserted!!.conversation.id)
            assertEquals("aci-alice", inserted.conversation.externalId)

            assertTrue(repo.messages(1L).first().isEmpty())
            val aliceMsgs = repo.messages(5L).first()
            assertEquals(2, aliceMsgs.size)
            assertEquals("Old photo", aliceMsgs[0].body)
            assertArrayEquals(photoBytes, File(aliceMsgs[0].mediaPath!!).readBytes())
            assertEquals("Arrived during attachment write", aliceMsgs[1].body)
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    fun recordMessageWithConversationReturnsPostRestoreConversationIdForNotification() = runBlocking {
        val repo = InMemoryStore().repository()
        val aliceBefore = repo.upsertConversation(
            transportId = "sms",
            externalId = "thread-alice",
            address = "+13145550101",
            title = "Alice",
            category = InboxCategory.PRIMARY,
        )
        assertEquals(1L, aliceBefore.id)

        // Case 1: Restore moves Alice to id=9 and puts Bob at id=1.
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
                        lastPreview = "Bob",
                    ),
                    ConversationEntity(
                        id = 9L,
                        transportId = "sms",
                        externalId = "thread-alice",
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

        val outcome = repo.recordMessageWithConversation(
            MessageEntity(
                conversationId = aliceBefore.id,
                transportId = "sms",
                externalId = "sms-501",
                sender = "+13145550101",
                body = "Notify Alice not Bob",
                timestamp = 501L,
                outgoing = false,
                status = MessageStatus.RECEIVED,
            ),
            expectedConversation = aliceBefore,
        )
        val inserted = outcome as RecordMessageOutcome.Inserted
        assertEquals(9L, inserted.conversation.id)
        assertEquals("thread-alice", inserted.conversation.externalId)
        assertEquals("Alice", repo.getConversation(inserted.conversation.id)?.title)

        // Case 2: Restore omits Alice completely while Bob owns id=1.
        val carolBefore = ConversationEntity(
            id = 1L,
            transportId = "instagram",
            externalId = "ig-carol",
            address = "carol",
            title = "Carol",
            category = InboxCategory.PRIMARY,
        )
        val outcome2 = repo.recordMessageWithConversation(
            MessageEntity(
                conversationId = carolBefore.id,
                transportId = "instagram",
                externalId = "ig-item-1",
                sender = "carol",
                body = "Hello from Carol",
                timestamp = 600L,
                outgoing = false,
                status = MessageStatus.RECEIVED,
            ),
            expectedConversation = carolBefore,
        )
        val inserted2 = outcome2 as RecordMessageOutcome.Inserted
        assertNotEquals(1L, inserted2.conversation.id)
        assertEquals("ig-carol", inserted2.conversation.externalId)
        assertEquals("Carol", repo.getConversation(inserted2.conversation.id)?.title)
    }

    @Test
    fun mergeConversationsPreservesBlockedAndPinnedWithoutArchivingLiveTarget() = runBlocking {
        val repo = InMemoryStore().repository()

        // Case 1: flags set on source, unset on live target -> blocked & pinned carry, archived does NOT.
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
        assertFalse(kept.archived)
        assertTrue(kept.pinned)
        assertEquals(1, repo.messages(target.id).first().size)

        // Case 2: flags set on target, unset on source -> target keeps its flags (including archived).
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
    fun mergePhoneDuplicatesKeepsLiveSmsThreadInInboxWhenImessageDuplicateWasArchived() = runBlocking {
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
        assertFalse(kept.archived)
        assertTrue(kept.pinned)
        assertTrue(repo.conversations().first().any { it.id == sms.id })
        assertTrue(repo.archivedConversations().first().none { it.id == sms.id })
    }

    @Test
    fun applyReactionAndSetReactionsByExternalWaitForRestoreLockAndSurviveDeleteAll() = runBlocking {
        val destDir = Files.createTempDirectory("relay-m4-media").toFile()
        try {
            val destMedia = MediaStore(destDir)
            val store = InMemoryStore()
            val repo = store.repository()

            val convo = repo.upsertConversation("signal", "aci-alice", "+13145550101", "Alice", InboxCategory.PRIMARY)
            repo.recordMessage(
                MessageEntity(
                    conversationId = convo.id,
                    transportId = "signal",
                    externalId = "out:100",
                    sender = "me",
                    body = "Hi",
                    timestamp = 100L,
                    outgoing = true,
                    status = MessageStatus.SENT,
                ),
                expectedConversation = convo,
            )

            val photoBytes = byteArrayOf(1, 2, 3, 4)
            val backup = BackupSnapshot(
                conversations = listOf(
                    ConversationEntity(
                        id = 7L,
                        transportId = "signal",
                        externalId = "aci-alice",
                        address = "+13145550101",
                        title = "Alice",
                        lastMessageAt = 100L,
                        lastPreview = "Hi",
                    ),
                    ConversationEntity(
                        id = 8L,
                        transportId = "instagram",
                        externalId = "ig-thread-1",
                        address = "alice",
                        title = "Alice IG",
                        lastMessageAt = 200L,
                        lastPreview = "Photo",
                    ),
                ),
                messages = listOf(
                    MessageEntity(
                        id = 70L,
                        conversationId = 7L,
                        transportId = "signal",
                        externalId = "out:100",
                        sender = "me",
                        body = "Hi",
                        timestamp = 100L,
                        outgoing = true,
                        status = MessageStatus.SENT,
                    ),
                    MessageEntity(
                        id = 80L,
                        conversationId = 8L,
                        transportId = "instagram",
                        externalId = "ig-item-200",
                        sender = "me",
                        body = "Photo",
                        timestamp = 200L,
                        outgoing = true,
                        status = MessageStatus.SENT,
                        mediaPath = "/old/pic.jpg",
                        mediaType = "image/jpeg",
                    ),
                ),
                linkPreviews = emptyList(),
                attachments = listOf(BackupAttachment(path = "/old/pic.jpg", bytes = photoBytes)),
            )

            val attachmentWriteStarted = CompletableDeferred<Unit>()
            val allowRestoreFinish = CountDownLatch(1)

            val restoreJob = launch(Dispatchers.IO) {
                repo.restoreBackupSnapshot(backup, destMedia) {
                    attachmentWriteStarted.complete(Unit)
                    allowRestoreFinish.await(5, TimeUnit.SECONDS)
                }
            }

            attachmentWriteStarted.await()

            val applyJob = launch(Dispatchers.Default) {
                repo.applyReaction("signal", "out:100", "aci-alice", "❤️", remove = false)
            }
            var setResult: ReactionUpdateResult? = null
            val setJob = launch(Dispatchers.Default) {
                setResult = repo.setReactionsByExternal("instagram", "ig-item-200", """{"alice-pk":"🔥"}""")
            }

            delay(50)
            assertTrue(applyJob.isActive)
            assertTrue(setJob.isActive)

            allowRestoreFinish.countDown()
            restoreJob.join()
            applyJob.join()
            setJob.join()

            val sigMsg = repo.messageByExternal("signal", "out:100")
            assertNotNull(sigMsg)
            assertEquals("""{"aci-alice":"❤️"}""", sigMsg!!.reactions)

            val igMsg = repo.messageByExternal("instagram", "ig-item-200")
            assertNotNull(igMsg)
            assertEquals("""{"alice-pk":"🔥"}""", igMsg!!.reactions)
            assertNotNull(setResult)
            assertEquals(8L, setResult!!.conversation?.id)
        } finally {
            destDir.deleteRecursively()
        }
    }
}
