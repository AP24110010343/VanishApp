package com.example.vanish

import com.example.vanish.ui.CaretBlink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaretBlinkTest {
    @Test
    fun `cursor is on right after typing and then blinks`() {
        assertTrue(CaretBlink.isOn(0))
        assertTrue(CaretBlink.isOn(499))
        assertFalse(CaretBlink.isOn(500))
        assertFalse(CaretBlink.isOn(999))
        assertTrue(CaretBlink.isOn(1000))
        assertTrue(CaretBlink.isOn(-5))
    }

    @Test
    fun `next change always lands on a switch and never repeats at once`() {
        for (t in 0L..3000L) {
            val wait = CaretBlink.nextChangeMs(t)
            assertTrue(wait in 1..CaretBlink.HALF_MS)
            assertEquals(!CaretBlink.isOn(t), CaretBlink.isOn(t + wait))
        }
    }
}
