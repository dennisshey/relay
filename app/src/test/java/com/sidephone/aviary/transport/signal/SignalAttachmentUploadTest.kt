package com.sidephone.aviary.transport.signal

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Signal rejects an upload form that omits uploadLength, and CDN 3 rejects a TUS
 * creation request that carries the ciphertext as its body. Both used to fail every send.
 */
class SignalAttachmentUploadTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun cdn3UploadDeclaresCiphertextLengthAndPatchesItAfterAnEmptyCreate() {
        val plain = ByteArray(2) { it.toByte() }
        val media = temporary.newFile().apply { writeBytes(plain) }
        var declared: Long? = null
        val calls = mutableListOf<String>()
        val client = client { request ->
            calls += "${request.method} ${request.url.encodedPath}"
            when (request.method) {
                "GET" -> {
                    declared = request.url.queryParameter("uploadLength")?.toLongOrNull()
                    if (declared == null) json(request, 400, "{}")
                    else json(request, 200, FORM_CDN3)
                }
                "POST" -> {
                    assertEquals(0L, request.body?.contentLength())
                    assertEquals("1", request.header("Upload-Defer-Length"))
                    assertEquals("1.0.0", request.header("Tus-Resumable"))
                    assertEquals("Bearer upload-token", request.header("Authorization"))
                    empty(request, 201, "Location" to "https://cdn.example/files/1")
                }
                "HEAD" -> empty(request, 200, "Upload-Offset" to "0")
                "PATCH" -> {
                    val sent = request.body?.contentLength() ?: -1
                    if (declared != sent || sent <= plain.size) json(request, 400, "{}")
                    else {
                        assertEquals("0", request.header("Upload-Offset"))
                        assertEquals("application/offset+octet-stream", request.header("Content-Type"))
                        empty(request, 204)
                    }
                }
                else -> json(request, 500, "{}")
            }
        }

        val pointer = SignalAttachments(client).upload("token", media, "image/png", "pic.png", "https://chat.example")
        val parsed = SignalAttachments(client).parse(pointer)
        assertEquals("image/png", parsed.contentType)
        assertEquals("abc", parsed.cdnKey)
        assertEquals(3, parsed.cdnNumber)
        assertEquals(plain.size, parsed.size)
        assertEquals(64, parsed.key?.size)
        assertTrue(calls.contains("PATCH /files/1"))
        assertTrue(declared!! > plain.size)
    }

    @Test fun cdn2UploadResolvesARelativeLocation() {
        val media = temporary.newFile().apply { writeBytes(ByteArray(20) { 7 }) }
        val client = client { request ->
            when (request.method) {
                "GET" -> {
                    if (request.url.queryParameter("uploadLength") == null) json(request, 400, "{}")
                    else json(request, 200, FORM_CDN2)
                }
                "POST" -> {
                    assertEquals(0L, request.body?.contentLength())
                    empty(request, 201, "Location" to "/resumable/object")
                }
                "PUT" -> {
                    assertEquals("https://storage.example/resumable/object", request.url.toString())
                    assertTrue(request.header("Content-Range")!!.startsWith("bytes 0-"))
                    empty(request, 200)
                }
                else -> json(request, 500, "{}")
            }
        }
        SignalAttachments(client).upload("token", media, null, null, "https://chat.example")
    }

    @Test fun relativeUploadLocationKeepsTheHostOfTheSessionUrl() {
        assertEquals(
            "https://storage.example/resumable/object",
            resolveUploadLocation("https://storage.example/upload/session", "/resumable/object"),
        )
        assertEquals(
            "https://cdn.example/files/1",
            resolveUploadLocation("https://storage.example/upload/session", "https://cdn.example/files/1"),
        )
    }

    private fun client(handler: (Request) -> Response) = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain -> handler(chain.request()) })
        .build()

    private fun json(request: Request, code: Int, body: String) = response(request, code, body, "application/json")

    private fun empty(request: Request, code: Int, vararg headers: Pair<String, String>) =
        response(request, code, "", "text/plain", headers.toMap())

    private fun response(
        request: Request, code: Int, body: String, type: String, headers: Map<String, String> = emptyMap(),
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("test")
        .apply { headers.forEach { (name, value) -> header(name, value) } }
        .body(body.toResponseBody(type.toMediaType()))
        .build()

    companion object {
        private const val FORM_CDN3 =
            """{"cdn":3,"key":"abc","headers":{"Authorization":"Bearer upload-token"},"signedUploadLocation":"https://cdn.example/upload/session"}"""
        private const val FORM_CDN2 =
            """{"cdn":2,"key":"abc","headers":{},"signedUploadLocation":"https://storage.example/upload/session"}"""
    }
}
