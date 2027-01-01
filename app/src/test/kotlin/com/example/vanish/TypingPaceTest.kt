package com.example.vanish

import com.example.vanish.engine.ReceiptProtocol
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TypingPaceTest {
    private val pace = TypingPace()

    @Test fun oneSignalPerInterval() {
        assertTrue(pace.take("a", 0))
        assertFalse(pace.take("a", 2_999))
        assertTrue(pace.take("a", 3_000))
        assertTrue(pace.take("b", 3_000))
    }

    @Test fun typingAgainAfterSendingIsSignalledSooner() {
        pace.take("a", 0)
        pace.restart("a", 100)
        assertFalse(pace.take("a", 999)) // but never in a flood
        assertTrue(pace.take("a", 1_000))
        pace.restart("a", 50_000)
        assertTrue(pace.take("a", 50_000))
    }

    @Test fun nothingIsSentToSomeoneOfflineUntilTheyAreBack() {
        assertTrue(pace.take("a", 0))
        pace.onStatus("a", "queued")
        assertFalse(pace.take("a", 60_000))
        pace.onStatus("a", "timeout")
        assertFalse(pace.take("a", 90_000))
        pace.onStatus("a", "delivered")
        assertTrue(pace.take("a", 90_000))
    }

    @Test fun signalIsNeitherReceiptNorOrdinaryText() {
        assertNull(ReceiptProtocol.parse(ReceiptProtocol.TYPING))
        assertTrue(ReceiptProtocol.TYPING.startsWith("\u0000"))
    }
}
