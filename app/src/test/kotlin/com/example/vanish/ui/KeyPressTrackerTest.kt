package com.example.vanish.ui

import com.example.vanish.ui.KeyPressTracker.Companion.Box
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyPressTrackerTest {
    private val typed = StringBuilder()
    private val held = mutableSetOf<String>()

    private inner class Key(val label: String, override val typesOnTouch: Boolean = true) : TypingKey {
        override fun type() { typed.append(label) }
        override fun showHeld(held: Boolean) { if (held) this@KeyPressTrackerTest.held.add(label) else this@KeyPressTrackerTest.held.remove(label) }
    }

    private val tracker = KeyPressTracker()
    private val space = Key(" ", typesOnTouch = false)

    @Test
    fun letterTypesOnTouchAndOnlyOnce() {
        tracker.down(0, Key("a"))
        assertEquals("a", typed.toString())
        assertEquals(setOf("a"), held)
        tracker.up(0)
        assertEquals("a", typed.toString())
        assertTrue(held.isEmpty())
    }

    @Test
    fun overlappingThumbsKeepTheirOrder() {
        tracker.down(0, Key("o"))
        tracker.down(1, space)
        tracker.down(2, Key("w")) // lands before the space bar is released
        tracker.up(1)
        tracker.up(0)
        tracker.up(2)
        assertEquals("o w", typed.toString())
        assertTrue(held.isEmpty())
    }

    @Test
    fun spaceWaitsForTheFingerToLift() {
        tracker.down(0, space)
        assertTrue(tracker.isWaiting(0))
        assertEquals("", typed.toString())
        tracker.up(0)
        assertEquals(" ", typed.toString())
    }

    @Test
    fun slidingAlongTheSpaceBarTypesNothing() {
        tracker.down(0, space)
        tracker.useUp(0)
        assertFalse(tracker.isWaiting(0))
        tracker.down(1, Key("x"))
        tracker.up(0)
        assertEquals("x", typed.toString())
    }

    @Test
    fun cancelReleasesKeysWithoutTyping() {
        tracker.down(0, space)
        tracker.cancel()
        tracker.up(0)
        assertEquals("", typed.toString())
        assertTrue(held.isEmpty())
    }

    @Test
    fun aKeyMayCancelEverythingWhileItTypes() {
        // Enter closes the keyboard in the search box.
        tracker.down(0, object : TypingKey {
            override val typesOnTouch = false
            override fun type() { typed.append("\n"); tracker.cancel() }
            override fun showHeld(held: Boolean) = Unit
        })
        tracker.up(0)
        assertEquals("\n", typed.toString())
    }

    // Two rows: three keys, then a shorter row of two.
    private val keys = listOf(
        Box(5, 0, 35, 46), Box(41, 0, 71, 46), Box(77, 0, 107, 46),
        Box(23, 55, 53, 101), Box(59, 55, 89, 101)
    )

    @Test
    fun touchOnAKeyFindsIt() = keys.forEachIndexed { i, k ->
        assertEquals(i, KeyPressTracker.nearest(keys, (k.left + k.right) / 2f, (k.top + k.bottom) / 2f))
    }

    @Test
    fun gapsAndEdgesBelongToTheClosestKey() {
        assertEquals(0, KeyPressTracker.nearest(keys, 37f, 20f))
        assertEquals(1, KeyPressTracker.nearest(keys, 39f, 20f))
        assertEquals(0, KeyPressTracker.nearest(keys, 0f, 20f))
        assertEquals("beside the short row", 3, KeyPressTracker.nearest(keys, 2f, 80f))
        assertEquals("below everything", 4, KeyPressTracker.nearest(keys, 70f, 130f))
        for (x in 0..112) for (y in -8..110) assertTrue(KeyPressTracker.nearest(keys, x.toFloat(), y.toFloat()) >= 0)
    }

    @Test
    fun keysNotLaidOutYetAreSkipped() {
        assertEquals(-1, KeyPressTracker.nearest(listOf(Box(0, 0, 0, 0)), 5f, 5f))
        assertEquals(-1, KeyPressTracker.nearest(emptyList(), 5f, 5f))
    }
}
