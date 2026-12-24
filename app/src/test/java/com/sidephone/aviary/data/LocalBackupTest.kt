package com.sidephone.aviary.data

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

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

    @Test
    fun roundTripRestoresAttachmentBytesIntoNewMediaStore() = runBlocking {
        val sourceDir = Files.createTempDirectory("relay-src-media").toFile()
        val destDir = Files.createTempDirectory("relay-dst-media").toFile()
        try {
            val sourceMedia = MediaStore(sourceDir)
            val destMedia = MediaStore(destDir)
            val photoBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3, 4, 5)
            val audioBytes = "OggS-test-voice-note".toByteArray()
            val photoPath = sourceMedia.save(photoBytes, "image/jpeg")
            val audioPath = sourceMedia.save(audioBytes, "audio/ogg")

            val sourceRepo = InMemoryStore().repository()
            val convo = sourceRepo.upsertConversation(
                transportId = "signal",
                externalId = "aci-maya",
                address = "+13145550101",
                title = "Maya",
                category = InboxCategory.PRIMARY,
            )
            sourceRepo.recordMessage(
                MessageEntity(
                    conversationId = convo.id,
                    transportId = "signal",
                    externalId = "aci-maya:1000",
                    sender = "aci-maya",
                    body = "Sunset photo",
                    timestamp = 1_000L,
                    outgoing = false,
                    status = MessageStatus.RECEIVED,
                    mediaPath = photoPath,
                    mediaType = "image/jpeg",
                ),
                expectedConversation = convo,
            )
            sourceRepo.recordMessage(
                MessageEntity(
                    conversationId = convo.id,
                    transportId = "signal",
                    externalId = "aci-maya:2000",
                    sender = "aci-maya",
                    body = "",
                    timestamp = 2_000L,
                    outgoing = false,
                    status = MessageStatus.RECEIVED,
                    mediaPath = audioPath,
                    mediaType = "audio/ogg",
                ),
                expectedConversation = convo,
            )

            val exported = sourceRepo.exportBackupSnapshot()
            assertEquals(2, exported.attachments.size)
            val blob = LocalBackup.encrypt(exported, "backup-passphrase".toCharArray(), iterations = 10_000)

            // Simulate reinstall / restore on another phone where the original media files are gone.
            sourceDir.deleteRecursively()
            assertFalse(File(photoPath).exists())
            assertFalse(File(audioPath).exists())

            val decrypted = LocalBackup.decrypt(blob, "backup-passphrase".toCharArray())
            val destRepo = InMemoryStore().repository()
            destRepo.restoreBackupSnapshot(decrypted, destMedia)

            val restoredMsgs = destRepo.messages(convo.id).first()
            assertEquals(2, restoredMsgs.size)

            val restoredPhotoPath = restoredMsgs[0].mediaPath
            val restoredAudioPath = restoredMsgs[1].mediaPath
            assertNotNull(restoredPhotoPath)
            assertNotNull(restoredAudioPath)
            assertNotEquals(photoPath, restoredPhotoPath)
            assertNotEquals(audioPath, restoredAudioPath)
            assertTrue(File(restoredPhotoPath!!).canonicalPath.startsWith(destDir.canonicalPath))
            assertTrue(File(restoredAudioPath!!).canonicalPath.startsWith(destDir.canonicalPath))
            assertArrayEquals(photoBytes, File(restoredPhotoPath).readBytes())
            assertArrayEquals(audioBytes, File(restoredAudioPath).readBytes())
        } finally {
            sourceDir.deleteRecursively()
            destDir.deleteRecursively()
        }
    }

    @Test
    fun missingAttachmentFileAtBackupTimeStillBacksUpMessage() = runBlocking {
        val destDir = Files.createTempDirectory("relay-dst-missing").toFile()
        try {
            val destMedia = MediaStore(destDir)
            val sourceRepo = InMemoryStore().repository()
            val convo = sourceRepo.upsertConversation(
                transportId = "sms",
                externalId = "thread-9",
                address = "+13145550109",
                title = "Alex",
                category = InboxCategory.PRIMARY,
            )
            sourceRepo.recordMessage(
                MessageEntity(
                    conversationId = convo.id,
                    transportId = "sms",
                    externalId = "mms:77",
                    sender = "+13145550109",
                    body = "Still keep this text",
                    timestamp = 5_000L,
                    outgoing = false,
                    status = MessageStatus.RECEIVED,
                    mediaPath = File(destDir, "does-not-exist.jpg").absolutePath,
                    mediaType = "image/jpeg",
                ),
                expectedConversation = convo,
            )

            val exported = sourceRepo.exportBackupSnapshot()
            assertTrue(exported.attachments.isEmpty())
            assertEquals(1, exported.messages.size)

            val blob = LocalBackup.encrypt(exported, "secret".toCharArray(), iterations = 10_000)
            val decrypted = LocalBackup.decrypt(blob, "secret".toCharArray())
            val destRepo = InMemoryStore().repository()
            destRepo.restoreBackupSnapshot(decrypted, destMedia)

            val restoredMsgs = destRepo.messages(convo.id).first()
            assertEquals(1, restoredMsgs.size)
            assertEquals("Still keep this text", restoredMsgs[0].body)
            assertNull(restoredMsgs[0].mediaPath)
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    fun roundTripPreservesAllAccountCredentialsAndAllAttachmentKindsAndHidesSecretsInCiphertext() = runBlocking {
        val sourceDir = Files.createTempDirectory("relay-src-allmedia").toFile()
        val destDir = Files.createTempDirectory("relay-dst-allmedia").toFile()
        try {
            val sourceMedia = MediaStore(sourceDir)
            val destMedia = MediaStore(destDir)
            val videoBytes = "ftypmp42-video-payload".toByteArray()
            val pdfBytes = "%PDF-1.4 sample document".toByteArray()
            val vcardBytes = "BEGIN:VCARD\nFN:Maya\nEND:VCARD".toByteArray()
            val videoPath = sourceMedia.save(videoBytes, "video/mp4")
            val pdfPath = sourceMedia.save(pdfBytes, "application/pdf")
            val vcardPath = sourceMedia.save(vcardBytes, "text/vcard")

            val sourceRepo = InMemoryStore().repository()
            val convo = sourceRepo.upsertConversation("signal", "aci-maya", "+13145550101", "Maya", InboxCategory.PRIMARY)
            listOf(
                Triple("m1", videoPath, "video/mp4"),
                Triple("m2", pdfPath, "application/pdf"),
                Triple("m3", vcardPath, "text/vcard"),
            ).forEachIndexed { idx, (ext, path, mime) ->
                sourceRepo.recordMessage(
                    MessageEntity(
                        conversationId = convo.id,
                        transportId = "signal",
                        externalId = ext,
                        sender = "aci-maya",
                        body = "",
                        timestamp = 1_000L + idx,
                        outgoing = false,
                        status = MessageStatus.RECEIVED,
                        mediaPath = path,
                        mediaType = mime,
                    ),
                    expectedConversation = convo,
                )
            }

            val accounts = BackupAccounts(
                signalAccount = mapOf(
                    "number" to "+13145550199",
                    "aci" to "11111111-1111-4111-8111-111111111111",
                    "device_id" to 2,
                    "password" to "SUPER_SECRET_SIGNAL_PW",
                    "aci_reg_id" to 12345,
                    "profile_key" to "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
                ),
                signalStore = mapOf(
                    "signed.1" to "c2lnbmVkLXByZWtleQ==",
                    "cooldown.messages.aci-maya" to 1_700_000_999_000L,
                ),
                contactNames = mapOf("aci-maya" to "Maya Chen"),
                instagramAccount = mapOf(
                    "user_id" to "42",
                    "username" to "dennis",
                    "session_id" to "SUPER_SECRET_IG_SESSION",
                    "session_surface" to "web",
                ),
                instagramDevice = mapOf(
                    "android_id" to "android-0123456789abcdef",
                    "device_id" to "dev-uuid-1",
                ),
                imessagePrefs = mapOf(
                    "mac_config" to "OABS_SECRET_HARDWARE_BLOB",
                    "imessage_registered" to true,
                    "name_photo_shared" to setOf("rec1|tel:+13145550101"),
                ),
                imessageFiles = listOf(
                    BackupFile("state.plist", "PLIST_PRIVATE_PUSH_KEY".toByteArray()),
                    BackupFile("keystore.plist", "KEYSTORE_SECRET_RSA".toByteArray()),
                ),
                imessageAdiFiles = listOf(
                    BackupFile("adi.pb", "ADI_PROVISION_BYTES".toByteArray()),
                ),
            )

            val exported = sourceRepo.exportBackupSnapshot().copy(accounts = accounts)
            assertEquals(3, exported.attachments.size)

            val encrypted = LocalBackup.encrypt(exported, "strong-passphrase".toCharArray(), iterations = 10_000)
            val rawText = String(encrypted, Charsets.ISO_8859_1)
            assertFalse(rawText.contains("SUPER_SECRET_SIGNAL_PW"))
            assertFalse(rawText.contains("SUPER_SECRET_IG_SESSION"))
            assertFalse(rawText.contains("OABS_SECRET_HARDWARE_BLOB"))
            assertFalse(rawText.contains("PLIST_PRIVATE_PUSH_KEY"))
            assertFalse(rawText.contains("KEYSTORE_SECRET_RSA"))

            sourceDir.deleteRecursively()
            val decrypted = LocalBackup.decrypt(encrypted, "strong-passphrase".toCharArray())
            assertEquals(accounts, decrypted.accounts)
            assertEquals(2, decrypted.accounts.signalAccount["device_id"])
            assertEquals(1_700_000_999_000L, decrypted.accounts.signalStore["cooldown.messages.aci-maya"])
            assertEquals(true, decrypted.accounts.imessagePrefs["imessage_registered"])
            assertEquals(setOf("rec1|tel:+13145550101"), decrypted.accounts.imessagePrefs["name_photo_shared"])

            val destRepo = InMemoryStore().repository()
            destRepo.restoreBackupSnapshot(decrypted, destMedia)
            val msgs = destRepo.messages(convo.id).first()
            assertEquals(3, msgs.size)
            assertArrayEquals(videoBytes, File(msgs[0].mediaPath!!).readBytes())
            assertArrayEquals(pdfBytes, File(msgs[1].mediaPath!!).readBytes())
            assertArrayEquals(vcardBytes, File(msgs[2].mediaPath!!).readBytes())
        } finally {
            sourceDir.deleteRecursively()
            destDir.deleteRecursively()
        }
    }

    @Test
    fun legacyV1AndV2BackupsRemainReadableWithEmptyAccounts() {
        val snap = sampleSnapshot()
        val v1 = LocalBackup.encryptLegacy(snap, "legacy-pass".toCharArray(), version = 1, iterations = 10_000)
        val decV1 = LocalBackup.decrypt(v1, "legacy-pass".toCharArray())
        assertEquals(snap.conversations, decV1.conversations)
        assertEquals(snap.messages, decV1.messages)
        assertFalse(decV1.accounts.hasAny)

        val snapWithAtt = snap.copy(attachments = listOf(BackupAttachment("/a.jpg", byteArrayOf(1, 2, 3))))
        val v2 = LocalBackup.encryptLegacy(snapWithAtt, "legacy-pass".toCharArray(), version = 2, iterations = 10_000)
        val decV2 = LocalBackup.decrypt(v2, "legacy-pass".toCharArray())
        assertEquals(snapWithAtt.attachments, decV2.attachments)
        assertFalse(decV2.accounts.hasAny)
    }

    @Test
    fun accountBackupPathsRejectTraversalAndSkipBundledAdiLibs() {
        assertTrue(LocalBackup.isSafeRelativeBackupPath("state.plist"))
        assertTrue(LocalBackup.isSafeRelativeBackupPath("sub/adi.pb"))
        assertFalse(LocalBackup.isSafeRelativeBackupPath(""))
        assertFalse(LocalBackup.isSafeRelativeBackupPath("/etc/passwd"))
        assertFalse(LocalBackup.isSafeRelativeBackupPath("../evil.plist"))
        assertFalse(LocalBackup.isSafeRelativeBackupPath("a/../../evil"))
        assertFalse(LocalBackup.isSafeRelativeBackupPath("a\\b"))
        assertFalse(LocalBackup.isSafeRelativeBackupPath("lib/arm64-v8a/libCoreADI.so"))

        val src = Files.createTempDirectory("relay-adi-src").toFile()
        val dst = Files.createTempDirectory("relay-adi-dst").toFile()
        try {
            File(src, "adi.pb").writeBytes("prov".toByteArray())
            File(src, "lib/arm64-v8a").apply { mkdirs() }
            File(src, "lib/arm64-v8a/libCoreADI.so").writeBytes("huge-so".toByteArray())

            val collected = AccountBackup.collectFiles(src, excludeRootDirs = setOf("lib"))
            assertEquals(1, collected.size)
            assertEquals("adi.pb", collected[0].name)

            AccountBackup.restoreFiles(
                dst,
                collected + BackupFile("../escape.txt", "bad".toByteArray()),
                clearExisting = false,
            )
            assertArrayEquals("prov".toByteArray(), File(dst, "adi.pb").readBytes())
            assertFalse(File(dst.parentFile, "escape.txt").exists())
        } finally {
            src.deleteRecursively()
            dst.deleteRecursively()
        }
    }
}
