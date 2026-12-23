package com.sidephone.aviary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class LocalBackupTest {

    private fun sampleSnapshot(): BackupSnapshot = BackupSnapshot(
        conversations = listOf(
            ConversationEntity(
                id = 1,
                transportId = "signal",
                externalId = "aci-maya",
                address = "+13145550101",
                title = "Maya Chen",
                category = InboxCategory.PRIMARY,
                lastMessageAt = 1_700_000_100_000L,
                lastPreview = "Are we still on?",
                unreadCount = 2,
                muted = false,
                draft = "On my way",
                hidden = false,
                hiddenAt = 0L,
                lastTransportId = "signal",
                groupName = null,
                protocolData = "opaque",
                groupId = null,
                archived = false,
                pinned = true,
                blocked = false,
            ),
            ConversationEntity(
                id = 2,
                transportId = "sms",
                externalId = "thread-2",
                address = "+13145550102",
                title = "Spam",
                category = InboxCategory.SECONDARY,
                lastMessageAt = 1_700_000_050_000L,
                lastPreview = "Promo",
                unreadCount = 0,
                archived = true,
                pinned = false,
                blocked = true,
            ),
        ),
        messages = listOf(
            MessageEntity(
                id = 10,
                conversationId = 1,
                transportId = "signal",
                externalId = "out:1700000100000",
                sender = "me",
                body = "Yes! ☕️ 10 at Comet",
                timestamp = 1_700_000_100_000L,
                outgoing = true,
                status = MessageStatus.DELIVERED,
                mediaPath = null,
                mediaType = null,
                mediaUrl = null,
                reactions = """{"me":"❤️","aci-maya":"👍"}""",
                replyToExternalId = "aci-maya:1700000000000",
                replyToPreview = "Are we still on?",
                firstAttemptAt = 1_700_000_100_000L,
            ),
            MessageEntity(
                id = 11,
                conversationId = 1,
                transportId = "signal",
                externalId = null,
                sender = "aci-maya",
                body = "Perfect",
                timestamp = 1_700_000_200_000L,
                outgoing = false,
                status = MessageStatus.RECEIVED,
                firstAttemptAt = null,
            ),
        ),
        linkPreviews = listOf(
            LinkPreviewEntity(
                url = "https://example.com",
                title = "Example",
                description = "Desc",
                imageUrl = null,
                siteName = "Example",
                fetchedAt = 1_700_000_000_000L,
                failed = false,
            )
        ),
    )

    @Test
    fun roundTripPreservesAllEntitiesWithDefaultKdf() {
        val original = sampleSnapshot()
        val blob = LocalBackup.encrypt(original, "correct horse battery staple".toCharArray())
        val restored = LocalBackup.decrypt(blob, "correct horse battery staple".toCharArray())
        assertEquals(original, restored)
    }

    @Test
    fun wrongPassphraseAndTamperingFailAuthentication() {
        val original = sampleSnapshot()
        val blob = LocalBackup.encrypt(original, "my-secret".toCharArray(), iterations = 10_000)

        val err = assertThrows(IllegalArgumentException::class.java) {
            LocalBackup.decrypt(blob, "wrong-secret".toCharArray())
        }
        assertEquals("Wrong passphrase or damaged backup", err.message)

        // Tamper with ciphertext tail
        val badCipher = blob.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        assertThrows(IllegalArgumentException::class.java) {
            LocalBackup.decrypt(badCipher, "my-secret".toCharArray())
        }

        // Tamper with header salt byte (covered by GCM AAD)
        val badHeader = blob.copyOf().also { it[8] = (it[8].toInt() xor 0x01).toByte() }
        assertThrows(IllegalArgumentException::class.java) {
            LocalBackup.decrypt(badHeader, "my-secret".toCharArray())
        }
    }

    @Test
    fun randomSaltAndIvProduceDistinctCiphertexts() {
        val original = sampleSnapshot()
        val a = LocalBackup.encrypt(original, "same-pass".toCharArray(), iterations = 10_000)
        val b = LocalBackup.encrypt(original, "same-pass".toCharArray(), iterations = 10_000)
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun invalidHeaderIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            LocalBackup.decrypt("not a backup at all".toByteArray(), "pass".toCharArray())
        }
    }
}
