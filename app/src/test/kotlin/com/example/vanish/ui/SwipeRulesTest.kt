package com.example.vanish.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SwipeRulesTest {
    private val width = 300f

    @Test fun longDragCountsEvenWhenSlow() {
        assertTrue(SwipeRules.counts(90f, 0f, width))
        assertTrue(SwipeRules.counts(-90f, 0f, width))
        assertFalse(SwipeRules.counts(60f, 0f, width))
    }

    @Test fun quickFlickCountsInBothDirections() {
        assertTrue(SwipeRules.counts(30f, 900f, width))
        assertTrue(SwipeRules.counts(-30f, -900f, width))
    }

    @Test fun tinyTwitchNeverDeletes() = assertFalse(SwipeRules.counts(10f, 3000f, width))

    @Test fun flickingBackCancels() {
        assertFalse(SwipeRules.counts(200f, -900f, width))
        assertFalse(SwipeRules.counts(-200f, 900f, width))
    }

    @Test fun replyIsPulledOnlyALittle() {
        val offsets = listOf(0f, 20f, 60f, 150f, 300f).map(SwipeRules::replyOffset)
        assertEquals(offsets.sorted(), offsets)
        assertTrue(offsets.last() < 82f)
        assertEquals(-SwipeRules.replyOffset(60f), SwipeRules.replyOffset(-60f), 0.001f)
    }

    @Test fun fliesOutAtTheSpeedOfTheFinger() {
        val ms = SwipeRules.flyMs(200f, 2500f)
        assertTrue(abs(2000f * 200f / ms - 2500f) < 30f)
        assertEquals(110L, SwipeRules.flyMs(200f, 20_000f))
        assertEquals(220L, SwipeRules.flyMs(200f, 0f))
        assertEquals(110L, SwipeRules.flyMs(0f, 500f))
    }
}
