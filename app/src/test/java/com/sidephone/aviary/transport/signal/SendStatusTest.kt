package com.sidephone.aviary.transport.signal

import com.sidephone.aviary.data.MessageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SendStatusTest {
    @Test fun oneAcceptedRecipientIsSentAndAReceiptMakesItDelivered() {
        assertEquals(MessageStatus.SENT, statusAfterSend(MessageStatus.PENDING, serverAccepted = true))
        assertEquals(MessageStatus.FAILED, statusAfterSend(MessageStatus.PENDING, serverAccepted = false))
        assertEquals(MessageStatus.SENT, statusAfterSend(MessageStatus.SENT, serverAccepted = false))
        assertEquals(MessageStatus.SENT, statusAfterSend(MessageStatus.FAILED, serverAccepted = true))
        // The receipt can arrive before the send call writes Sent, and must not be walked back.
        assertEquals(MessageStatus.DELIVERED, statusAfterReceipt(MessageStatus.PENDING, read = false))
        assertEquals(MessageStatus.DELIVERED, statusAfterSend(MessageStatus.DELIVERED, serverAccepted = true))
        assertEquals(MessageStatus.DELIVERED, statusAfterReceipt(MessageStatus.SENT, read = false))
        assertEquals(MessageStatus.READ, statusAfterReceipt(MessageStatus.DELIVERED, read = true))
        assertNull(statusAfterReceipt(MessageStatus.READ, read = false))
    }

    @Test fun aReceiptCorrectsNotDeliveredAndAPendingMemberDoesNotBlockIt() {
        // Failed is the "Not Delivered" bubble. A delivery receipt means someone got the copy,
        // including when another group member is still pending.
        assertEquals(MessageStatus.DELIVERED, statusAfterReceipt(MessageStatus.FAILED, read = false))
        assertEquals(MessageStatus.READ, statusAfterReceipt(MessageStatus.FAILED, read = true))
        assertNull(statusAfterReceipt(MessageStatus.RECEIVED, read = false))
    }
}
