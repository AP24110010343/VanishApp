package com.example.vanish.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class PreviewShapeTest {
    private class Screen(width: Int, height: Int, val density: Float) {
        val area = PreviewArea(16 * density, 46 * density, width - 16 * density, height - 140 * density)
        val cardWidth = PreviewShape.SMALL_WIDTH_DP * density
        val cardHeight = PreviewShape.SMALL_HEIGHT_DP * density
        /** The card at both sides, at the top, in the middle and at the bottom. */
        val places = listOf(area.left, area.right - cardWidth).flatMap { x ->
            listOf(area.top, (area.top + area.bottom - cardHeight) / 2, area.bottom - cardHeight).map { y -> x to y }
        }
    }

    private val screens = listOf(Screen(720, 1600, 2f), Screen(1080, 2400, 2.75f), Screen(480, 800, 1.5f), Screen(1600, 2560, 2f))

    /** In percent. The spring swings about 4 further. */
    private val steps = -8..108

    private fun each(check: (Screen, Float, PreviewShape) -> Unit) {
        for (s in screens) for ((x, y) in s.places) for (step in steps) {
            check(s, step / 100f, PreviewShape.at(step / 100f, x, y, s.area, s.density))
        }
    }

    @Test
    fun `it never leaves the screen and stays held by the same edge`() = each { s, step, shape ->
        val slack = 15 * s.density // less than the space to the edge of the screen
        assertTrue("$step", shape.left >= s.area.left - slack && shape.right <= s.area.right + slack)
        assertTrue("$step", shape.top >= s.area.top - 30 * s.density && shape.bottom <= s.area.bottom + 30 * s.density)
        assertTrue(shape.left == s.area.left || kotlin.math.abs(shape.right - s.area.right) < 0.1f)
    }

    @Test
    fun `every corner stays round, and none of them overlap`() = each { s, step, shape ->
        val curves = shape.curves()
        for (i in curves.indices) {
            val c = curves[i]
            val next = curves[(i + 1) % curves.size]
            assertTrue("$step", hypot(c[6] - c[0], c[7] - c[1]) > 20 * s.density)
            // From the end of this corner to the start of the next one, it still goes the same way as along the whole side.
            val from = shape.corners[i]
            val to = shape.corners[(i + 1) % curves.size]
            val along = (next[0] - c[6]) * (to.x - from.x) + (next[1] - c[7]) * (to.y - from.y)
            assertTrue("$step", along >= -1f)
        }
    }

    @Test
    fun `it moves without a jump`() {
        for (s in screens) for ((x, y) in s.places) {
            val all = steps.map { PreviewShape.at(it / 100f, x, y, s.area, s.density).curves().flatMap { c -> c.toList() } }
            all.zipWithNext { a, b -> a.zip(b) { p, q -> assertTrue(kotlin.math.abs(p - q) < 6 * s.density) } }
        }
    }

    @Test
    fun `small it is the same card wherever it is`() {
        for (s in screens) for ((x, y) in s.places) {
            val card = PreviewShape.at(0f, x, y, s.area, s.density)
            assertEquals(x, card.left, 0.1f)
            assertEquals(y, card.top, 0.1f)
            assertEquals(s.cardWidth, card.width, 0.1f)
            assertEquals(s.cardHeight, card.height, 0.1f)
        }
    }

    @Test
    fun `large at the top right the long side is at the edge and the tip points down`() {
        val s = screens[0]
        val shape = PreviewShape.at(1f, s.area.right - s.cardWidth, s.area.top, s.area, s.density)
        val (topLeft, topRight, tip, inner) = shape.corners
        assertEquals(s.area.right, topRight.x, 0.1f)
        assertEquals(topRight.x, tip.x, 0.1f)
        assertEquals(topLeft.x, inner.x, 0.1f)
        assertTrue(tip.y > inner.y + 100 * s.density)
        assertTrue(shape.width > s.cardWidth * 1.5f)
    }
}
