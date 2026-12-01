package com.sidephone.aviary.transport.signal

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * What to tell the chat server about one websocket message request.
 * Signal deletes a queued envelope only when the response status is 2xx
 * ([org.whispersystems.textsecuregcm.websocket.WebSocketConnection] acknowledges on success).
 * A non-2xx leaves it queued, so a decrypt or processing failure can be delivered again.
 * After [MAX_ENVELOPE_ATTEMPTS] failures the envelope is acknowledged so one poison message
 * cannot sit at the head of the queue forever.
 *
 * A duplicate is acknowledged only when no decrypted plaintext is still waiting to be recorded.
 * libsignal commits the ratchet inside decrypt, so a throw after that looks like a duplicate on
 * redelivery even though the message was never saved. That case stays queued and is resumed
 * from the saved plaintext.
 */
internal enum class EnvelopeFate { ACK, RETRY }

internal const val MAX_ENVELOPE_ATTEMPTS = 3

internal fun envelopeFate(
    failed: Boolean,
    duplicate: Boolean,
    attempts: Int,
    savedPlaintext: Boolean = false,
): EnvelopeFate = when {
    savedPlaintext && (failed || duplicate) ->
        if (attempts >= MAX_ENVELOPE_ATTEMPTS) EnvelopeFate.ACK else EnvelopeFate.RETRY
    duplicate || !failed -> EnvelopeFate.ACK
    attempts >= MAX_ENVELOPE_ATTEMPTS -> EnvelopeFate.ACK
    else -> EnvelopeFate.RETRY
}

/** 200 deletes the server copy. 500 keeps it for redelivery. */
internal fun websocketStatus(fate: EnvelopeFate): Int = if (fate == EnvelopeFate.ACK) 200 else 500

/** An acknowledged envelope will not be delivered again, so its saved plaintext has to go. */
internal fun dropSavedPlaintext(fate: EnvelopeFate): Boolean = fate == EnvelopeFate.ACK

/**
 * Stable id for counting redeliveries. Prefers the server guid. The fallback is a hash of the
 * ciphertext, so the key never contains message text.
 */
internal fun envelopeAttemptKey(body: ByteArray): String {
    val env = MiniProto.parse(body)
    MiniProto.stringField(env, 9)?.takeIf { it.isNotBlank() }?.let { return "g:$it" }
    MiniProto.bytesField(env, 21)?.takeIf { it.size == 16 }?.let { bytes ->
        return "g:" + bytes.joinToString("") { "%02x".format(it) }
    }
    val type = MiniProto.varintField(env, 1) ?: 0L
    val timestamp = MiniProto.varintField(env, 5) ?: 0L
    val content = MiniProto.bytesField(env, 8)
    return "h:$type:$timestamp:${content?.contentHashCode() ?: 0}"
}

/**
 * Decrypted content kept until it has been recorded. A redelivery loads this and does not decrypt
 * again, so a duplicate-message error cannot ack the envelope away.
 */
internal data class PendingPlaintext(
    val sender: String,
    val device: Int,
    val e164: String,
    val bytes: ByteArray,
) {
    fun encode(): ByteArray = ByteArrayOutputStream().also { raw ->
        DataOutputStream(raw).use { out ->
            out.writeUTF(sender)
            out.writeInt(device)
            out.writeUTF(e164)
            out.writeInt(bytes.size)
            out.write(bytes)
        }
    }.toByteArray()

    companion object {
        fun decode(raw: ByteArray): PendingPlaintext = DataInputStream(ByteArrayInputStream(raw)).use { input ->
            val sender = input.readUTF()
            val device = input.readInt()
            val e164 = input.readUTF()
            val size = input.readInt()
            require(size in 0..raw.size)
            val bytes = ByteArray(size).also { input.readFully(it) }
            PendingPlaintext(sender, device, e164, bytes)
        }
    }
}
