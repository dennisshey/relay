package com.sidephone.aviary.transport.signal

import java.nio.ByteBuffer
import java.util.UUID

/**
 * Which of our identities an incoming envelope is encrypted to.
 * ACI is the account identity used by established chats. PNI is the phone-number
 * identity: people who only have our number (a new contact, a message request)
 * encrypt to it, and a store that only has the ACI keys cannot open those envelopes.
 */
internal enum class ReceiveIdentity { ACI, PNI }

internal data class ParsedServiceId(val rawUuid: String, val pni: Boolean)

internal data class ReceiveRoute(val identity: ReceiveIdentity?, val reason: String? = null)

internal enum class PniRepairAction { NONE, GENERATE, UPLOAD_STORED }

private val UUID_TEXT = Regex(
    "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
)

/**
 * Service ids on the wire are a UUID string, `PNI:<uuid>`, 16 raw ACI bytes, or 17 bytes
 * with a 0x00 (ACI) / 0x01 (PNI) prefix. Binary wins when it parses; the string is the fallback.
 */
internal fun parseSignalServiceId(stringForm: String?, binary: ByteArray?): ParsedServiceId? {
    parseServiceIdBinary(binary)?.let { return it }
    return parseServiceIdString(stringForm)
}

internal fun routeEnvelope(
    destination: ParsedServiceId?,
    source: ParsedServiceId?,
    envelopeType: Int,
    ourAci: String?,
    ourPni: String?,
): ReceiveRoute {
    // A content message whose sender is a PNI is not a chat message. Signal only
    // delivers server receipts from a PNI; those are handled before routing.
    if (source?.pni == true && envelopeType != ENVELOPE_RECEIPT) {
        return ReceiveRoute(null, "source-pni")
    }
    val aci = parseServiceIdString(ourAci)?.rawUuid
    val pni = parseServiceIdString(ourPni)?.rawUuid
    val dest = destination?.rawUuid
    return when {
        dest == null || (aci != null && dest == aci) -> ReceiveRoute(ReceiveIdentity.ACI)
        pni != null && dest == pni -> {
            // Sealed sender addressed at our PNI has no source and is rejected by Signal itself.
            if (envelopeType == ENVELOPE_SEALED && source == null) ReceiveRoute(null, "sealed-to-pni")
            else ReceiveRoute(ReceiveIdentity.PNI)
        }
        else -> ReceiveRoute(null, "unknown-destination")
    }
}

/**
 * A linked device that uploaded PNI prekeys and then threw away the private halves has to
 * mint a replacement set once, store it, and upload that same set. A later attempt must
 * upload the stored set again rather than minting a second set the server will never see.
 */
internal fun pniRepairAction(hasLocalSignedPreKey: Boolean, uploadConfirmed: Boolean): PniRepairAction =
    when {
        uploadConfirmed -> PniRepairAction.NONE
        hasLocalSignedPreKey -> PniRepairAction.UPLOAD_STORED
        else -> PniRepairAction.GENERATE
    }

private fun parseServiceIdBinary(binary: ByteArray?): ParsedServiceId? {
    if (binary == null) return null
    return when (binary.size) {
        16 -> ParsedServiceId(uuidFromBytes(binary), pni = false)
        17 -> {
            val pni = when (binary[0]) {
                0x00.toByte() -> false
                0x01.toByte() -> true
                else -> return null
            }
            ParsedServiceId(uuidFromBytes(binary.copyOfRange(1, 17)), pni)
        }
        else -> null
    }
}

private fun parseServiceIdString(stringForm: String?): ParsedServiceId? {
    if (stringForm.isNullOrBlank()) return null
    val trimmed = stringForm.trim()
    val pni = trimmed.startsWith("PNI:", ignoreCase = true)
    val uuid = when {
        pni -> trimmed.substring(4)
        trimmed.startsWith("ACI:", ignoreCase = true) -> trimmed.substring(4)
        else -> trimmed
    }
    if (!UUID_TEXT.matches(uuid)) return null
    return ParsedServiceId(uuid.lowercase(), pni)
}

private fun uuidFromBytes(bytes: ByteArray): String {
    val buffer = ByteBuffer.wrap(bytes)
    return UUID(buffer.long, buffer.long).toString()
}

internal const val ENVELOPE_RECEIPT = 5
internal const val ENVELOPE_SEALED = 6
