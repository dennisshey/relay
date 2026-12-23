package com.sidephone.aviary.transport.instagram

import org.json.JSONObject
import org.junit.Assert.assertEquals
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
}
