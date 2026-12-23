package com.sidephone.aviary.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Arrays
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class BackupAttachment(
    val path: String,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is BackupAttachment && path == other.path && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * path.hashCode() + bytes.contentHashCode()
}

data class BackupFile(
    val name: String,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is BackupFile && name == other.name && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * name.hashCode() + bytes.contentHashCode()
}

data class BackupAccounts(
    val signalAccount: Map<String, Any> = emptyMap(),
    val signalStore: Map<String, Any> = emptyMap(),
    val contactNames: Map<String, String> = emptyMap(),
    val instagramAccount: Map<String, String> = emptyMap(),
    val instagramDevice: Map<String, String> = emptyMap(),
    val imessagePrefs: Map<String, Any> = emptyMap(),
    val imessageFiles: List<BackupFile> = emptyList(),
    val imessageAdiFiles: List<BackupFile> = emptyList(),
) {
    val hasAny: Boolean
        get() = signalAccount.isNotEmpty() || signalStore.isNotEmpty() || contactNames.isNotEmpty() ||
            instagramAccount.isNotEmpty() || instagramDevice.isNotEmpty() ||
            imessagePrefs.isNotEmpty() || imessageFiles.isNotEmpty() || imessageAdiFiles.isNotEmpty()

    val hasSignal: Boolean get() = signalAccount.isNotEmpty()
    val hasInstagram: Boolean get() = instagramAccount.isNotEmpty()
    val hasImessage: Boolean get() = imessagePrefs.isNotEmpty() || imessageFiles.isNotEmpty()
}

data class BackupSnapshot(
    val conversations: List<ConversationEntity>,
    val messages: List<MessageEntity>,
    val linkPreviews: List<LinkPreviewEntity>,
    val attachments: List<BackupAttachment> = emptyList(),
    val accounts: BackupAccounts = BackupAccounts(),
)

/**
 * Passphrase-protected encrypted backup of the local Room store, attachment files, and linked
 * account keys/credentials.
 *
 * Wire format:
 *   [4B magic "RLBK"][1B version][16B salt][12B iv][4B iterations BE][AES-256-GCM(payload)]
 * Version 1 payload: gzip(json).
 * Version 2 payload: [4B jsonGzipLen][gzip(json)][4B attachmentCount]([4B pathLen][pathUtf8][4B bytesLen][bytes])*.
 * Version 3 payload: Version 2 payload followed by
 *   [4B accountsJsonGzipLen][gzip(accountsJson)]
 *   [4B imessageFileCount]([4B nameLen][nameUtf8][4B bytesLen][bytes])*
 *   [4B adiFileCount]([4B nameLen][nameUtf8][4B bytesLen][bytes])*.
 * The 37-byte header is authenticated as GCM AAD. Neither the passphrase nor the derived key is
 * ever written outside memory, and the derived key bytes are wiped in finally. Account keys never
 * leave memory unencrypted and are never logged.
 */
object LocalBackup {
    private val MAGIC = byteArrayOf('R'.code.toByte(), 'L'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte())
    private const val VERSION_1: Byte = 1
    private const val VERSION_2: Byte = 2
    private const val VERSION_3: Byte = 3
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val HEADER_LEN = 4 + 1 + SALT_LEN + IV_LEN + 4
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128
    const val DEFAULT_ITERATIONS = 210_000
    private const val MIN_ITERATIONS = 10_000
    private const val MAX_ITERATIONS = 2_000_000

    /** Read existing attachment files referenced by [snapshot] into [BackupSnapshot.attachments].
     *  Missing or unreadable files are skipped so their messages are still backed up. */
    fun packAttachments(snapshot: BackupSnapshot): BackupSnapshot {
        val seen = LinkedHashSet<String>()
        val packed = ArrayList<BackupAttachment>()
        for (m in snapshot.messages) {
            val path = m.mediaPath ?: continue
            if (!seen.add(path)) continue
            val file = File(path)
            if (!file.isFile) continue
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
            packed += BackupAttachment(path = path, bytes = bytes)
        }
        return snapshot.copy(attachments = packed)
    }

    /** Write backup attachment bytes into [mediaStore] and rewrite message mediaPath references
     *  to the newly written files. */
    fun restoreAttachments(
        snapshot: BackupSnapshot,
        mediaStore: MediaStore,
        onAttachmentSaved: ((String) -> Unit)? = null,
    ): BackupSnapshot {
        val byPath = snapshot.attachments.associateBy { it.path }
        val restoredPaths = HashMap<Pair<String, String?>, String>()
        val rewritten = snapshot.messages.map { m ->
            val oldPath = m.mediaPath ?: return@map m
            val att = byPath[oldPath]
            if (att != null) {
                val newPath = restoredPaths.getOrPut(oldPath to m.mediaType) {
                    mediaStore.save(att.bytes, m.mediaType).also { saved ->
                        onAttachmentSaved?.invoke(saved)
                    }
                }
                m.copy(mediaPath = newPath)
            } else if (File(oldPath).isFile) {
                m
            } else {
                m.copy(mediaPath = null)
            }
        }
        return snapshot.copy(messages = rewritten, attachments = emptyList())
    }

    fun encrypt(
        snapshot: BackupSnapshot,
        passphrase: CharArray,
        iterations: Int = DEFAULT_ITERATIONS,
    ): ByteArray {
        require(passphrase.isNotEmpty()) { "Passphrase cannot be empty" }
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) { "Invalid KDF iterations" }
        val rng = SecureRandom()
        val salt = ByteArray(SALT_LEN).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { rng.nextBytes(it) }
        val header = ByteBuffer.allocate(HEADER_LEN)
            .put(MAGIC)
            .put(VERSION_3)
            .put(salt)
            .put(iv)
            .putInt(iterations)
            .array()

        val keyBytes = deriveKey(passphrase, salt, iterations)
        try {
            val plain = encodePayloadV3(snapshot)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(header)
            val ciphertext = cipher.doFinal(plain)
            Arrays.fill(plain, 0.toByte())
            return ByteArray(header.size + ciphertext.size).also { out ->
                header.copyInto(out, 0)
                ciphertext.copyInto(out, header.size)
            }
        } finally {
            Arrays.fill(keyBytes, 0.toByte())
        }
    }

    fun decrypt(blob: ByteArray, passphrase: CharArray): BackupSnapshot {
        require(passphrase.isNotEmpty()) { "Passphrase cannot be empty" }
        require(blob.size > HEADER_LEN + 16) { "Not a valid Relay backup" }
        val buf = ByteBuffer.wrap(blob)
        val magic = ByteArray(4).also { buf.get(it) }
        require(magic.contentEquals(MAGIC)) { "Not a valid Relay backup" }
        val version = buf.get()
        require(version == VERSION_1 || version == VERSION_2 || version == VERSION_3) {
            "Unsupported backup version $version"
        }
        val salt = ByteArray(SALT_LEN).also { buf.get(it) }
        val iv = ByteArray(IV_LEN).also { buf.get(it) }
        val iterations = buf.int
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) { "Invalid backup header" }
        val header = blob.copyOfRange(0, HEADER_LEN)
        val ciphertext = blob.copyOfRange(HEADER_LEN, blob.size)

        val keyBytes = deriveKey(passphrase, salt, iterations)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(header)
            val plain = try {
                cipher.doFinal(ciphertext)
            } catch (_: AEADBadTagException) {
                throw IllegalArgumentException("Wrong passphrase or damaged backup")
            }
            return try {
                when (version) {
                    VERSION_1 -> decodeJson(gunzip(plain).toString(Charsets.UTF_8))
                    VERSION_2 -> decodePayloadV2(plain)
                    else -> decodePayloadV3(plain)
                }
            } finally {
                Arrays.fill(plain, 0.toByte())
            }
        } finally {
            Arrays.fill(keyBytes, 0.toByte())
        }
    }

    /** Encode an explicit v1 or v2 blob (used to verify backward-compatible decrypt). */
    internal fun encryptLegacy(
        snapshot: BackupSnapshot,
        passphrase: CharArray,
        version: Byte,
        iterations: Int = DEFAULT_ITERATIONS,
    ): ByteArray {
        require(version == VERSION_1 || version == VERSION_2)
        val rng = SecureRandom()
        val salt = ByteArray(SALT_LEN).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { rng.nextBytes(it) }
        val header = ByteBuffer.allocate(HEADER_LEN)
            .put(MAGIC)
            .put(version)
            .put(salt)
            .put(iv)
            .putInt(iterations)
            .array()
        val keyBytes = deriveKey(passphrase, salt, iterations)
        try {
            val plain = if (version == VERSION_1) gzip(encodeJson(snapshot).toByteArray(Charsets.UTF_8))
            else encodePayloadV2(snapshot)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(header)
            val ciphertext = cipher.doFinal(plain)
            return ByteArray(header.size + ciphertext.size).also { out ->
                header.copyInto(out, 0)
                ciphertext.copyInto(out, header.size)
            }
        } finally {
            Arrays.fill(keyBytes, 0.toByte())
        }
    }

    private fun encodePayloadV2(snapshot: BackupSnapshot): ByteArray {
        val jsonGzip = gzip(encodeJson(snapshot).toByteArray(Charsets.UTF_8))
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { dos ->
            writeChunk(dos, jsonGzip)
            dos.writeInt(snapshot.attachments.size)
            for (att in snapshot.attachments) {
                writeChunk(dos, att.path.toByteArray(Charsets.UTF_8))
                writeChunk(dos, att.bytes)
            }
        }
        return out.toByteArray()
    }

    private fun encodePayloadV3(snapshot: BackupSnapshot): ByteArray {
        val jsonGzip = gzip(encodeJson(snapshot).toByteArray(Charsets.UTF_8))
        val accountsGzip = gzip(encodeAccountsJson(snapshot.accounts).toByteArray(Charsets.UTF_8))
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { dos ->
            writeChunk(dos, jsonGzip)
            dos.writeInt(snapshot.attachments.size)
            for (att in snapshot.attachments) {
                writeChunk(dos, att.path.toByteArray(Charsets.UTF_8))
                writeChunk(dos, att.bytes)
            }
            writeChunk(dos, accountsGzip)
            dos.writeInt(snapshot.accounts.imessageFiles.size)
            for (f in snapshot.accounts.imessageFiles) {
                writeChunk(dos, f.name.toByteArray(Charsets.UTF_8))
                writeChunk(dos, f.bytes)
            }
            dos.writeInt(snapshot.accounts.imessageAdiFiles.size)
            for (f in snapshot.accounts.imessageAdiFiles) {
                writeChunk(dos, f.name.toByteArray(Charsets.UTF_8))
                writeChunk(dos, f.bytes)
            }
        }
        return out.toByteArray()
    }

    private fun writeChunk(dos: DataOutputStream, bytes: ByteArray) {
        dos.writeInt(bytes.size)
        dos.write(bytes)
    }

    private fun readChunk(dis: DataInputStream): ByteArray {
        val len = try {
            dis.readInt()
        } catch (_: EOFException) {
            throw IllegalArgumentException("Damaged backup payload")
        }
        require(len >= 0 && len <= dis.available()) { "Damaged backup payload" }
        return ByteArray(len).also { dis.readFully(it) }
    }

    private fun readCount(dis: DataInputStream): Int {
        val count = try {
            dis.readInt()
        } catch (_: EOFException) {
            throw IllegalArgumentException("Damaged backup payload")
        }
        require(count >= 0) { "Damaged backup payload" }
        return count
    }

    private fun decodePayloadV2(plain: ByteArray): BackupSnapshot {
        val dis = DataInputStream(ByteArrayInputStream(plain))
        val base = decodeJson(gunzip(readChunk(dis)).toString(Charsets.UTF_8))
        val count = readCount(dis)
        val attachments = ArrayList<BackupAttachment>(count)
        for (i in 0 until count) {
            val path = readChunk(dis).toString(Charsets.UTF_8)
            val bytes = readChunk(dis)
            attachments += BackupAttachment(path = path, bytes = bytes)
        }
        return base.copy(attachments = attachments)
    }

    private fun decodePayloadV3(plain: ByteArray): BackupSnapshot {
        val dis = DataInputStream(ByteArrayInputStream(plain))
        val base = decodeJson(gunzip(readChunk(dis)).toString(Charsets.UTF_8))
        val attCount = readCount(dis)
        val attachments = ArrayList<BackupAttachment>(attCount)
        for (i in 0 until attCount) {
            val path = readChunk(dis).toString(Charsets.UTF_8)
            val bytes = readChunk(dis)
            attachments += BackupAttachment(path = path, bytes = bytes)
        }
        val accountsBase = decodeAccountsJson(gunzip(readChunk(dis)).toString(Charsets.UTF_8))
        val imsgCount = readCount(dis)
        val imsgFiles = ArrayList<BackupFile>(imsgCount)
        for (i in 0 until imsgCount) {
            val name = readChunk(dis).toString(Charsets.UTF_8)
            val bytes = readChunk(dis)
            if (isSafeRelativeBackupPath(name, allowLib = false)) {
                imsgFiles += BackupFile(name = name, bytes = bytes)
            }
        }
        val adiCount = readCount(dis)
        val adiFiles = ArrayList<BackupFile>(adiCount)
        for (i in 0 until adiCount) {
            val name = readChunk(dis).toString(Charsets.UTF_8)
            val bytes = readChunk(dis)
            if (isSafeRelativeBackupPath(name, allowLib = false)) {
                adiFiles += BackupFile(name = name, bytes = bytes)
            }
        }
        return base.copy(
            attachments = attachments,
            accounts = accountsBase.copy(
                imessageFiles = imsgFiles,
                imessageAdiFiles = adiFiles,
            ),
        )
    }

    internal fun isSafeRelativeBackupPath(name: String, allowLib: Boolean = false): Boolean {
        if (name.isBlank() || name.startsWith("/") || name.contains("\\") || name.contains('\u0000')) return false
        val segments = name.split("/")
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return false
        if (!allowLib && segments.first() == "lib") return false
        return true
    }

    private fun encodeAccountsJson(a: BackupAccounts): String = JSONObject().apply {
        put("signalAccount", encodeTypedMap(a.signalAccount))
        put("signalStore", encodeTypedMap(a.signalStore))
        put("contactNames", JSONObject().apply { a.contactNames.forEach { (k, v) -> put(k, v) } })
        put("instagramAccount", JSONObject().apply { a.instagramAccount.forEach { (k, v) -> put(k, v) } })
        put("instagramDevice", JSONObject().apply { a.instagramDevice.forEach { (k, v) -> put(k, v) } })
        put("imessagePrefs", encodeTypedMap(a.imessagePrefs))
    }.toString()

    private fun decodeAccountsJson(raw: String): BackupAccounts {
        val root = JSONObject(raw)
        return BackupAccounts(
            signalAccount = decodeTypedMap(root.optJSONObject("signalAccount")),
            signalStore = decodeTypedMap(root.optJSONObject("signalStore")),
            contactNames = decodeStringMap(root.optJSONObject("contactNames")),
            instagramAccount = decodeStringMap(root.optJSONObject("instagramAccount")),
            instagramDevice = decodeStringMap(root.optJSONObject("instagramDevice")),
            imessagePrefs = decodeTypedMap(root.optJSONObject("imessagePrefs")),
        )
    }

    private fun encodeTypedMap(map: Map<String, Any>): JSONObject = JSONObject().apply {
        for ((k, v) in map) {
            val entry = JSONObject()
            when (v) {
                is String -> { entry.put("t", "s"); entry.put("v", v) }
                is Int -> { entry.put("t", "i"); entry.put("v", v) }
                is Long -> { entry.put("t", "l"); entry.put("v", v) }
                is Boolean -> { entry.put("t", "b"); entry.put("v", v) }
                is Float -> { entry.put("t", "f"); entry.put("v", v.toDouble()) }
                is Set<*> -> {
                    entry.put("t", "ss")
                    val arr = JSONArray()
                    v.filterIsInstance<String>().forEach { arr.put(it) }
                    entry.put("v", arr)
                }
                else -> continue
            }
            put(k, entry)
        }
    }

    private fun decodeTypedMap(obj: JSONObject?): Map<String, Any> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, Any>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val entry = obj.optJSONObject(k) ?: continue
            when (entry.optString("t")) {
                "s" -> out[k] = entry.getString("v")
                "i" -> out[k] = entry.getInt("v")
                "l" -> out[k] = entry.getLong("v")
                "b" -> out[k] = entry.getBoolean("v")
                "f" -> out[k] = entry.getDouble("v").toFloat()
                "ss" -> {
                    val arr = entry.optJSONArray("v") ?: JSONArray()
                    val set = LinkedHashSet<String>(arr.length())
                    for (i in 0 until arr.length()) set += arr.getString(i)
                    out[k] = set
                }
            }
        }
        return out
    }

    private fun decodeStringMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.opt(k) as? String ?: continue
            out[k] = v
        }
        return out
    }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase, salt, iterations, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().use { bos ->
        GZIPOutputStream(bos).use { it.write(bytes) }
        bos.toByteArray()
    }

    private fun gunzip(bytes: ByteArray): ByteArray =
        GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }

    private fun encodeJson(s: BackupSnapshot): String {
        val convos = JSONArray()
        for (c in s.conversations) {
            convos.put(JSONObject().apply {
                put("id", c.id)
                put("transportId", c.transportId)
                put("externalId", c.externalId)
                put("address", c.address)
                put("title", c.title)
                put("category", c.category.name)
                put("lastMessageAt", c.lastMessageAt)
                put("lastPreview", c.lastPreview)
                put("unreadCount", c.unreadCount)
                put("muted", c.muted)
                put("draft", c.draft)
                put("hidden", c.hidden)
                put("hiddenAt", c.hiddenAt)
                putOpt("lastTransportId", c.lastTransportId)
                putOpt("groupName", c.groupName)
                putOpt("protocolData", c.protocolData)
                putOpt("groupId", c.groupId)
                put("archived", c.archived)
                put("pinned", c.pinned)
                put("blocked", c.blocked)
            })
        }
        val msgs = JSONArray()
        for (m in s.messages) {
            msgs.put(JSONObject().apply {
                put("id", m.id)
                put("conversationId", m.conversationId)
                put("transportId", m.transportId)
                putOpt("externalId", m.externalId)
                put("sender", m.sender)
                put("body", m.body)
                put("timestamp", m.timestamp)
                put("outgoing", m.outgoing)
                put("status", m.status.name)
                putOpt("mediaPath", m.mediaPath)
                putOpt("mediaType", m.mediaType)
                putOpt("mediaUrl", m.mediaUrl)
                putOpt("reactions", m.reactions)
                putOpt("replyToExternalId", m.replyToExternalId)
                putOpt("replyToPreview", m.replyToPreview)
                putOpt("firstAttemptAt", m.firstAttemptAt)
            })
        }
        val previews = JSONArray()
        for (p in s.linkPreviews) {
            previews.put(JSONObject().apply {
                put("url", p.url)
                putOpt("title", p.title)
                putOpt("description", p.description)
                putOpt("imageUrl", p.imageUrl)
                putOpt("siteName", p.siteName)
                put("fetchedAt", p.fetchedAt)
                put("failed", p.failed)
            })
        }
        return JSONObject().apply {
            put("schema", 13)
            put("conversations", convos)
            put("messages", msgs)
            put("linkPreviews", previews)
        }.toString()
    }

    private fun decodeJson(raw: String): BackupSnapshot {
        val root = JSONObject(raw)
        val convosArr = root.getJSONArray("conversations")
        val conversations = ArrayList<ConversationEntity>(convosArr.length())
        for (i in 0 until convosArr.length()) {
            val o = convosArr.getJSONObject(i)
            conversations += ConversationEntity(
                id = o.getLong("id"),
                transportId = o.getString("transportId"),
                externalId = o.getString("externalId"),
                address = o.getString("address"),
                title = o.getString("title"),
                category = InboxCategory.valueOf(o.getString("category")),
                lastMessageAt = o.getLong("lastMessageAt"),
                lastPreview = o.getString("lastPreview"),
                unreadCount = o.getInt("unreadCount"),
                muted = o.optBoolean("muted", false),
                draft = o.optString("draft", ""),
                hidden = o.optBoolean("hidden", false),
                hiddenAt = o.optLong("hiddenAt", 0L),
                lastTransportId = o.optNullableString("lastTransportId"),
                groupName = o.optNullableString("groupName"),
                protocolData = o.optNullableString("protocolData"),
                groupId = o.optNullableString("groupId"),
                archived = o.optBoolean("archived", false),
                pinned = o.optBoolean("pinned", false),
                blocked = o.optBoolean("blocked", false),
            )
        }
        val msgsArr = root.getJSONArray("messages")
        val messages = ArrayList<MessageEntity>(msgsArr.length())
        for (i in 0 until msgsArr.length()) {
            val o = msgsArr.getJSONObject(i)
            messages += MessageEntity(
                id = o.getLong("id"),
                conversationId = o.getLong("conversationId"),
                transportId = o.getString("transportId"),
                externalId = o.optNullableString("externalId"),
                sender = o.getString("sender"),
                body = o.getString("body"),
                timestamp = o.getLong("timestamp"),
                outgoing = o.getBoolean("outgoing"),
                status = MessageStatus.valueOf(o.getString("status")),
                mediaPath = o.optNullableString("mediaPath"),
                mediaType = o.optNullableString("mediaType"),
                mediaUrl = o.optNullableString("mediaUrl"),
                reactions = o.optNullableString("reactions"),
                replyToExternalId = o.optNullableString("replyToExternalId"),
                replyToPreview = o.optNullableString("replyToPreview"),
                firstAttemptAt = if (o.has("firstAttemptAt") && !o.isNull("firstAttemptAt")) {
                    o.getLong("firstAttemptAt")
                } else null,
            )
        }
        val prevArr = root.optJSONArray("linkPreviews") ?: JSONArray()
        val linkPreviews = ArrayList<LinkPreviewEntity>(prevArr.length())
        for (i in 0 until prevArr.length()) {
            val o = prevArr.getJSONObject(i)
            linkPreviews += LinkPreviewEntity(
                url = o.getString("url"),
                title = o.optNullableString("title"),
                description = o.optNullableString("description"),
                imageUrl = o.optNullableString("imageUrl"),
                siteName = o.optNullableString("siteName"),
                fetchedAt = o.optLong("fetchedAt", 0L),
                failed = o.optBoolean("failed", false),
            )
        }
        return BackupSnapshot(conversations, messages, linkPreviews)
    }

    private fun JSONObject.optNullableString(key: String): String? =
        if (has(key) && !isNull(key)) getString(key) else null
}
