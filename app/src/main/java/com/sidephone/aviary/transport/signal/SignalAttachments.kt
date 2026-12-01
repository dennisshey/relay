package com.sidephone.aviary.transport.signal

import android.net.Uri
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import org.json.JSONObject
import java.security.SecureRandom

/**
 * Downloads and decrypts Signal message attachments. An attachment on the CDN is
 * `[16-byte IV][AES-256-CBC ciphertext][32-byte HMAC-SHA256]`, encrypted with the
 * 64-byte key from the AttachmentPointer (aesKey||macKey). Everything is verified
 * and decrypted on-device.
 */
class SignalAttachments(private val client: OkHttpClient) {

    data class Pointer(
        val cdnId: Long?,
        val cdnKey: String?,
        val cdnNumber: Int,
        val contentType: String?,
        val key: ByteArray?,
        val size: Int,
        val digest: ByteArray?,
        val fileName: String?,
    )

    /** Parse a DataMessage AttachmentPointer proto. */
    fun parse(bytes: ByteArray): Pointer {
        val f = MiniProto.parse(bytes)
        return Pointer(
            // cdnId is a fixed64 in Signal's proto. Older uploads still use it instead of cdnKey.
            cdnId = MiniProto.uint64Field(f, 1),
            cdnKey = MiniProto.stringField(f, 15),
            cdnNumber = MiniProto.varintField(f, 14)?.toInt() ?: 0,
            contentType = MiniProto.stringField(f, 2),
            key = MiniProto.bytesField(f, 3),
            size = MiniProto.varintField(f, 4)?.toInt() ?: 0,
            digest = MiniProto.bytesField(f, 6),
            fileName = MiniProto.stringField(f, 7),
        )
    }

    /** Download, authenticate and decrypt without whole-file allocations. Caller owns the result. */
    fun download(pointer: Pointer, directory: File): File? = runCatching {
        val key = pointer.key ?: error("Missing attachment key")
        require(pointer.size >= 0 && pointer.size.toLong() <= com.sidephone.aviary.data.MediaStore.MAX_ATTACHMENT_BYTES)
        val id = pointer.cdnKey?.let { Uri.encode(it) }
            ?: pointer.cdnId?.let { java.lang.Long.toUnsignedString(it) }
            ?: error("Missing attachment id")
        val encrypted = File.createTempFile("signal-download-", ".tmp", directory)
        val plain = File.createTempFile("signal-plain-", ".tmp", directory)
        try {
            val downloadClient = client.newBuilder().readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(30, java.util.concurrent.TimeUnit.MINUTES).build()
            downloadClient.newCall(Request.Builder().url("${cdnHost(pointer.cdnNumber)}/attachments/$id").build())
                .execute().use { response ->
                    check(response.isSuccessful) { "Attachment download HTTP ${response.code}" }
                    val body = response.body ?: error("Empty attachment response")
                    body.byteStream().use { input ->
                        encrypted.outputStream().buffered().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                check(total <= com.sidephone.aviary.data.MediaStore.MAX_ATTACHMENT_BYTES + 1024 * 1024) {
                                    "Attachment exceeds download limit"
                                }
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                }
            AttachmentCipher.decrypt(encrypted, plain, key, pointer.digest, pointer.size.toLong())
            plain
        } catch (e: Exception) { plain.delete(); throw e }
        finally { encrypted.delete() }
    }.onFailure { Log.w(TAG, "attachment download failed: ${it.message}") }.getOrNull()

    private fun cdnHost(cdnNumber: Int): String = when (cdnNumber) {
        2 -> "https://cdn2.signal.org"
        3 -> "https://cdn3.signal.org"
        else -> "https://cdn.signal.org"
    }

    /**
     * Encrypt + upload media, returning a serialized AttachmentPointer proto. Encryption is AES-256-CBC + HMAC-SHA256 with a random key.
     */
    fun upload(
        authToken: String,
        media: File,
        contentType: String?,
        fileName: String?,
        chatBaseUrl: String = "https://chat.signal.org",
    ): ByteArray = runCatching {
        val aesKey = randomBytes(32)
        val macKey = randomBytes(32)
        val iv = randomBytes(16)
        require(media.isFile && media.length() <= Int.MAX_VALUE) { "Invalid attachment file" }
        val file = File.createTempFile("signal-upload-", ".tmp", media.parentFile)
        try {
            val digest = AttachmentCipher.encrypt(media, file, aesKey, macKey, iv)
            // The form's uploadLength is a hard cap on what the CDN will accept, and it
            // has to be the ciphertext size. Omitting it is a 400; passing the plaintext
            // size rejects the upload because the IV, padding, and MAC make it larger.
            val uploadLength = file.length()
            signalInfo(TAG, "stage=upload-start bytes=${media.length()} ciphertext=$uploadLength")

            val formReq = Request.Builder()
                .url("$chatBaseUrl/v4/attachments/form/upload?uploadLength=$uploadLength")
                .header("Authorization", "Basic $authToken").get().build()
            val form = client.newCall(formReq).execute().use { resp ->
                signalInfo(TAG, "stage=upload-form http=${resp.code}")
                check(resp.isSuccessful) { "Attachment upload form HTTP ${resp.code}" }
                JSONObject(resp.body?.string() ?: error("Empty upload form"))
            }
            val cdn = form.getInt("cdn")
            val cdnKey = form.getString("key")
            val signedUploadLocation = form.getString("signedUploadLocation")
            val headers = form.getJSONObject("headers")

            uploadBytes(cdn, signedUploadLocation, headers, file)
            signalInfo(TAG, "stage=pointer-attached bytes=${media.length()} cdn=$cdn")

            // 3. Build the AttachmentPointer.
            MiniProto.Writer()
                .string(15, cdnKey)                 // cdnKey
                .string(2, contentType ?: "application/octet-stream")
                .bytes(3, aesKey + macKey)          // key
                .varint(4, media.length())     // size
                .bytes(6, digest)                   // digest
                .varint(14, cdn.toLong())           // cdnNumber
                .also { if (!fileName.isNullOrBlank()) it.string(7, fileName) }
                .toByteArray()
        } finally { file.delete() }
    }.getOrThrow()

    private fun uploadBytes(
        cdn: Int, signedUploadLocation: String, headers: JSONObject, file: File,
    ) {
        when (cdn) {
            2 -> uploadCdn2(signedUploadLocation, headers, file)
            3 -> uploadCdn3(signedUploadLocation, headers, file)
            else -> error("Unsupported attachment CDN $cdn")
        }
    }

    /** GCS resumable upload: empty POST, then PUT the ciphertext to the (possibly relative) Location. */
    private fun uploadCdn2(signedUploadLocation: String, headers: JSONObject, file: File) {
        val post = Request.Builder().url(signedUploadLocation)
            .applyHeaders(headers)
            .header("Content-Type", "application/octet-stream")
            .post(ByteArray(0).toRequestBody(null))
            .build()
        val rawLocation = client.newCall(post).execute().use {
            check(it.isSuccessful) { "Attachment upload session HTTP ${it.code}" }
            it.header("location") ?: error("Missing attachment upload location")
        }
        val location = resolveUploadLocation(signedUploadLocation, rawLocation)
        val put = Request.Builder().url(location)
            .put(file.asRequestBody("application/octet-stream".toMediaType()))
            .header("Content-Range", "bytes 0-${file.length() - 1}/${file.length()}").build()
        client.newCall(put).execute().use {
            signalInfo(TAG, "stage=upload-status cdn=2 http=${it.code}")
            check(it.isSuccessful) { "Attachment upload HTTP ${it.code}" }
        }
    }

    /**
     * CDN 3 is TUS, not a single POST of the body. Creation is an empty POST
     * (Upload-Defer-Length), then a PATCH carries the ciphertext. Posting the
     * file as the creation body is rejected.
     */
    private fun uploadCdn3(signedUploadLocation: String, headers: JSONObject, file: File) {
        val post = Request.Builder().url(signedUploadLocation)
            .applyHeaders(headers)
            .header("Tus-Resumable", "1.0.0")
            .header("Upload-Defer-Length", "1")
            .post(ByteArray(0).toRequestBody(null))
            .build()
        val rawLocation = client.newCall(post).execute().use {
            check(it.isSuccessful) { "Attachment upload session HTTP ${it.code}" }
            it.header("location") ?: error("Missing attachment upload location")
        }
        val location = resolveUploadLocation(signedUploadLocation, rawLocation)
        val offset = uploadOffset(location, headers)
        if (offset == file.length()) return
        check(offset == 0L) { "Attachment upload resumed at a non-zero offset" }
        val patch = Request.Builder().url(location)
            .applyHeaders(headers)
            .header("Tus-Resumable", "1.0.0")
            .header("Upload-Offset", "0")
            .header("Upload-Length", file.length().toString())
            .header("Content-Type", "application/offset+octet-stream")
            .patch(file.asRequestBody("application/offset+octet-stream".toMediaType()))
            .build()
        client.newCall(patch).execute().use {
            signalInfo(TAG, "stage=upload-status cdn=3 http=${it.code}")
            check(it.isSuccessful) { "Attachment upload HTTP ${it.code}" }
        }
    }

    private fun uploadOffset(url: String, headers: JSONObject): Long = runCatching {
        val head = Request.Builder().url(url).applyHeaders(headers)
            .header("Tus-Resumable", "1.0.0").head().build()
        client.newCall(head).execute().use { resp ->
            if (!resp.isSuccessful) return@use 0L
            resp.header("Upload-Offset")?.toLongOrNull() ?: 0L
        }
    }.getOrDefault(0L)

    private fun Request.Builder.applyHeaders(headers: JSONObject): Request.Builder = apply {
        headers.keys().forEach { k ->
            if (!k.equals("host", ignoreCase = true)) header(k, headers.getString(k))
        }
    }

    private fun randomBytes(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }

    companion object {
        private const val TAG = "SignalAttachments"
    }
}

/** Location from a resumable upload may be relative to the URL we posted to. */
internal fun resolveUploadLocation(baseUrl: String, location: String): String {
    val trimmed = location.trim()
    if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) return trimmed
    return java.net.URI(baseUrl).resolve(trimmed).toString()
}
