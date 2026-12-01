package com.sidephone.aviary.transport.signal

import com.sidephone.aviary.data.MessageStatus

/**
 * The bubble follows the server, not the worst recipient.
 * One accepted copy is Sent. A receipt that already landed is left alone.
 * Nobody accepted is Not Delivered.
 */
internal fun statusAfterSend(current: MessageStatus?, serverAccepted: Boolean): MessageStatus {
    if (serverAccepted) {
        return when (current) {
            MessageStatus.DELIVERED, MessageStatus.READ -> current
            else -> MessageStatus.SENT
        }
    }
    // A later total failure must not walk Sent, Delivered, or Read back to Not Delivered.
    return when (current) {
        MessageStatus.SENT, MessageStatus.DELIVERED, MessageStatus.READ -> current
        else -> MessageStatus.FAILED
    }
}

/**
 * A delivery receipt moves the bubble to Delivered, a read receipt to Read.
 * Failed is included: the receipt is proof a recipient got the message.
 * Incoming rows (Received) and anything already at or past the target stay put.
 */
internal fun statusAfterReceipt(current: MessageStatus?, read: Boolean): MessageStatus? {
    val target = if (read) MessageStatus.READ else MessageStatus.DELIVERED
    val rank = mapOf(
        MessageStatus.PENDING to 0,
        MessageStatus.SENT to 1,
        MessageStatus.FAILED to 1,
        MessageStatus.DELIVERED to 2,
        MessageStatus.READ to 3,
    )
    val now = rank[current] ?: return null
    val next = rank.getValue(target)
    if (now >= next) return null
    return target
}
