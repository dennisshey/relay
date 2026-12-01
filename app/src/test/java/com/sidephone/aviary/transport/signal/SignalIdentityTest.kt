package com.sidephone.aviary.transport.signal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
