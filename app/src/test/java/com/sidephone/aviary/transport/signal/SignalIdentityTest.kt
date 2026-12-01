package com.sidephone.aviary.transport.signal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.UUID

class SignalIdentityTest {
    private val aci = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val pni = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    private val sender = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"

    @Test fun identifiedMessageToOurPhoneNumberUsesThePniStore() {
        val route = routeEnvelope(
            destination = parseSignalServiceId("PNI:$pni", pniBytes(pni)),
            source = parseSignalServiceId(sender, null),
            envelopeType = 3,
            ourAci = aci,
            ourPni = pni,
        )
        assertEquals(ReceiveIdentity.PNI, route.identity)
    }

    @Test fun sealedSenderWithNoSourceAddressedToOurPniIsNotAChatMessage() {
        val route = routeEnvelope(
            destination = parseSignalServiceId(null, pniBytes(pni)),
            source = null,
            envelopeType = ENVELOPE_SEALED,
            ourAci = aci,
            ourPni = pni,
        )
        assertNull(route.identity)
        assertEquals("sealed-to-pni", route.reason)
    }

    @Test fun sealedSenderWithNoDestinationStillDecryptsAsAci() {
        val route = routeEnvelope(
            destination = null,
            source = null,
            envelopeType = ENVELOPE_SEALED,
            ourAci = aci,
            ourPni = pni,
        )
        assertEquals(ReceiveIdentity.ACI, route.identity)
    }

    @Test fun messageFromAPniIsNotShownAsAChat() {
        val route = routeEnvelope(
            destination = parseSignalServiceId(aci, null),
            source = parseSignalServiceId("PNI:$sender", null),
            envelopeType = 1,
            ourAci = aci.uppercase(),
            ourPni = pni,
        )
        assertNull(route.identity)
        assertEquals("source-pni", route.reason)
    }

    @Test fun unknownDestinationIsNotDecryptedWithEitherIdentity() {
        val route = routeEnvelope(
            destination = parseSignalServiceId("dddddddd-dddd-4ddd-8ddd-dddddddddddd", null),
            source = parseSignalServiceId(sender, null),
            envelopeType = 1,
            ourAci = aci,
            ourPni = pni,
        )
        assertNull(route.identity)
        assertEquals("unknown-destination", route.reason)
    }

    @Test fun discardedPniPrivateKeysAreReplacedOnceAndThenReuploadedAsTheSameSet() {
        assertEquals(PniRepairAction.GENERATE, pniRepairAction(hasLocalSignedPreKey = false, uploadConfirmed = false))
        assertEquals(PniRepairAction.UPLOAD_STORED, pniRepairAction(hasLocalSignedPreKey = true, uploadConfirmed = false))
        assertEquals(PniRepairAction.NONE, pniRepairAction(hasLocalSignedPreKey = true, uploadConfirmed = true))

        val stored = sampleMaterial()
        assertSameRecords(stored, keysForPniRepair(PniRepairAction.UPLOAD_STORED, stored) { error("minted a second set") })
        var minted = 0
        val missing = runCatching {
            keysForPniRepair(PniRepairAction.UPLOAD_STORED, null) { minted++; sampleMaterial() }
        }.exceptionOrNull()
        assertTrue(missing is IllegalStateException)
        assertEquals(0, minted)
        assertEquals("fresh", keysForPniRepair(PniRepairAction.GENERATE, null) { "fresh" })
    }

    @Test fun committedPniRecordsReloadAndLeaveAciRowsUntouched() {
        val prefs = MemoryPrefs()
        val aciSigned = "aci-signed".encodeToByteArray()
        val aciSession = "aci-session".encodeToByteArray()
        prefs.putAll(mapOf(
            "signed.7" to java.util.Base64.getEncoder().encodeToString(aciSigned),
            "session.aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa.1" to java.util.Base64.getEncoder().encodeToString(aciSession),
            "meta.repair.uploaded" to "1",
        ))
        val material = sampleMaterial()
        commitIdentityMaterialRecords(prefs, "pni.", material)
        val loaded = loadIdentityMaterialRecords(prefs, "pni.")
        assertSameRecords(material, loaded)
        assertEquals(java.util.Base64.getEncoder().encodeToString(aciSigned), prefs.get("signed.7"))
        assertEquals(
            java.util.Base64.getEncoder().encodeToString(aciSession),
            prefs.get("session.aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa.1"),
        )
        assertEquals("1", prefs.get("meta.repair.uploaded"))
        // A null reload is what used to mint a second set. The rows just written must not load as null.
        assertNotNull(loadIdentityMaterialRecords(prefs, "pni."))
    }

    private fun sampleMaterial() = SerializedIdentityMaterial(
        signedId = 11,
        signedRecord = byteArrayOf(1, 2, 3, 4),
        lastResortKyberId = 22,
        lastResortKyberRecord = byteArrayOf(5, 6, 7),
        oneTimePreKeys = listOf(31 to byteArrayOf(8, 9), 30 to byteArrayOf(10)),
        oneTimeKyberPreKeys = listOf(41 to byteArrayOf(11, 12, 13)),
    )

    private fun assertSameRecords(expected: SerializedIdentityMaterial, actual: SerializedIdentityMaterial?) {
        assertNotNull(actual)
        actual!!
        assertEquals(expected.signedId, actual.signedId)
        assertArrayEquals(expected.signedRecord, actual.signedRecord)
        assertEquals(expected.lastResortKyberId, actual.lastResortKyberId)
        assertArrayEquals(expected.lastResortKyberRecord, actual.lastResortKyberRecord)
        val expectedPre = expected.oneTimePreKeys.sortedBy { it.first }
        val actualPre = actual.oneTimePreKeys.sortedBy { it.first }
        assertEquals(expectedPre.map { it.first }, actualPre.map { it.first })
        expectedPre.zip(actualPre).forEach { (want, got) -> assertArrayEquals(want.second, got.second) }
        val expectedKyber = expected.oneTimeKyberPreKeys.sortedBy { it.first }
        val actualKyber = actual.oneTimeKyberPreKeys.sortedBy { it.first }
        assertEquals(expectedKyber.map { it.first }, actualKyber.map { it.first })
        expectedKyber.zip(actualKyber).forEach { (want, got) -> assertArrayEquals(want.second, got.second) }
    }

    private class MemoryPrefs : StringPrefs {
        private val rows = linkedMapOf<String, String>()
        override fun keys() = rows.keys.toSet()
        override fun get(key: String) = rows[key]
        override fun putAll(entries: Map<String, String>) { rows.putAll(entries) }
    }

    private fun pniBytes(uuid: String): ByteArray {
        val parsed = UUID.fromString(uuid)
        return ByteBuffer.allocate(17)
            .put(0x01)
            .putLong(parsed.mostSignificantBits)
            .putLong(parsed.leastSignificantBits)
            .array()
    }
}
