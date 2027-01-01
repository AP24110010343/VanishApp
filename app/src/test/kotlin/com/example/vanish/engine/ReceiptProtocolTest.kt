package com.example.vanish.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReceiptProtocolTest {
    private val start = ReceiptProtocol.encode(emptyList())

    @Test fun roundTrip() {
        val receipts = listOf(Receipt("a1B2c3D4e5F6g7H8", 1000, null), Receipt("id-2_x", 2000, 3000))
        assertEquals(receipts, ReceiptProtocol.parse(ReceiptProtocol.encode(receipts)))
    }

    @Test fun ordinaryMessagesAreNotReceipts() {
        listOf("", "hello", "VRCP1a,1,2", GhostBurstProtocol.wrapProfileNamePayload("Sam"), GhostBurstProtocol.wrapImagePayload("abc"))
            .forEach { assertNull(ReceiptProtocol.parse(it)) }
    }

    @Test fun malformedEntriesAreSkippedAndNeverShownAsText() {
        val bad = listOf("", "x", "a,b,c", "a,1", "a,1,2,3", ",1,2", "a b,1,", "a,-5,", "a,1,x", "${"z".repeat(65)},1,")
        assertEquals(listOf(Receipt("good", 5, null)), ReceiptProtocol.parse(start + bad.joinToString(";") + ";good,5,"))
        assertEquals(emptyList<Receipt>(), ReceiptProtocol.parse(start))
    }

    @Test fun packetSizeIsLimited() {
        val many = (1..500).map { Receipt("m$it", 1L, 2L) }
        assertEquals(ReceiptProtocol.MAX_PER_PACKET, ReceiptProtocol.parse(ReceiptProtocol.encode(many))!!.size)
        val forged = start + many.joinToString(";") { "${it.messageId},1,2" }
        assertEquals(ReceiptProtocol.MAX_PER_PACKET, ReceiptProtocol.parse(forged)!!.size)
    }

    @Test fun survivesTheRealMessageWrapper() {
        val receipts = listOf(Receipt("abc", 1, 2))
        val inner = GhostBurstProtocol.unwrapInnerPayload(GhostBurstProtocol.wrapRealPayload(ReceiptProtocol.encode(receipts)))
        assertEquals(receipts, ReceiptProtocol.parse(inner.text))
    }
}
