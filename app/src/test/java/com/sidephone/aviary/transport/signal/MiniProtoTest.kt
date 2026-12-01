package com.sidephone.aviary.transport.signal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MiniProtoTest {
    @Test fun fixed64CdnIdSurvivesAndDoesNotShiftTheNextField() {
        val cdnId = 0x0102030405060708L
        val contentType = "image/jpeg".encodeToByteArray()
        val bytes = ByteArray(1 + 8 + 1 + 1 + contentType.size)
        var i = 0
        bytes[i++] = ((1 shl 3) or 1).toByte() // field 1, fixed64
        ByteBuffer.wrap(bytes, i, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(cdnId)
        i += 8
        bytes[i++] = ((2 shl 3) or 2).toByte() // field 2, length-delimited
        bytes[i++] = contentType.size.toByte()
        contentType.copyInto(bytes, i)

        val fields = MiniProto.parse(bytes)
        assertEquals(cdnId, MiniProto.uint64Field(fields, 1))
        assertArrayEquals(contentType, MiniProto.bytesField(fields, 2))

        val pointer = SignalAttachments(okhttp3.OkHttpClient()).parse(bytes)
        assertEquals(cdnId, pointer.cdnId)
        assertEquals("image/jpeg", pointer.contentType)
    }
}
