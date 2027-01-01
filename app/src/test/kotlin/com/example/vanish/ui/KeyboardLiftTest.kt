package com.example.vanish.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardLiftTest {
    private val page = 1800
    private val keyboard = 900

    private fun scroll(covered: Int, resting: Int = 0, top: Int = 1000, bottom: Int = 1600) =
        KeyboardLift.scrollFor(resting, top, bottom, page, keyboard, covered)

    @Test
    fun `the whole card ends up above the keyboard with equal space around it`() {
        val y = scroll(keyboard)
        assertEquals(1000 - y, (page - keyboard) - (1600 - y))
        assertTrue(1000 - y > 0)
    }

    @Test
    fun `it moves smoothly and comes back to the same place`() {
        val up = (0..keyboard step 30).map { scroll(it, resting = 120) }
        assertEquals(120, up.first())
        assertTrue(up.zipWithNext().all { (a, b) -> b - a in 0..60 })
    }

    @Test
    fun `a card that is already high enough does not move`() {
        assertEquals(50, scroll(keyboard, resting = 50, top = 100, bottom = 500))
    }

    @Test
    fun `a card taller than the space shows its lower part`() {
        assertEquals(1700 - (page - keyboard), scroll(keyboard, top = 600, bottom = 1700))
    }

    @Test
    fun `nothing moves before the keyboard was measured`() {
        assertEquals(40, KeyboardLift.scrollFor(40, 1000, 1600, page, 0, 0))
    }
}
