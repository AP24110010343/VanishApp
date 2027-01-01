package com.example.vanish.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SendingFadeTest {
    private val fade = SendingFade()

    @Test fun keepsGoingUntilSent() {
        assertTrue(fade.update("a", true, 0))
        assertEquals(SendingFade.DIM, fade.dim(60_000), 0f)
        assertTrue(fade.update("a", false, 60_000))
        assertTrue(fade.dim(60_100) in 0.01f..SendingFade.DIM)
        assertEquals(0f, fade.dim(60_000 + SendingFade.FADE_OUT_MS), 0f)
    }

    @Test fun quickSendIsStillVisibleButShort() {
        fade.update("a", true, 0)
        fade.update("a", false, 30)
        assertEquals(SendingFade.DIM, fade.dim(400), 0f)
        assertEquals(0f, fade.dim(SendingFade.MIN_VISIBLE_MS + SendingFade.FADE_OUT_MS), 0f)
    }

    @Test fun sentMessagesNeverFade() {
        assertFalse(fade.update("a", false, 0))
        assertEquals(0f, fade.dim(10), 0f)
    }

    @Test fun reusedRowForgetsThePreviousMessage() {
        fade.update("a", true, 0)
        assertTrue(fade.update("b", false, 10))
        assertEquals(0f, fade.dim(11), 0f)
    }

    @Test fun repeatedUpdatesDoNotRestart() {
        fade.update("a", true, 0)
        assertFalse(fade.update("a", true, 300))
        assertEquals(0.25f, fade.position(300), 0.001f)
        fade.update("a", false, 1000)
        assertFalse(fade.update("a", false, 1100))
        assertEquals(0f, fade.dim(1000 + SendingFade.FADE_OUT_MS), 0f)
    }

    @Test fun lightMovesFromLeftToRight() {
        fade.update("a", true, 0)
        val positions = listOf(0L, 300L, 600L, 900L, 1199L).map(fade::position)
        assertEquals(positions.sorted(), positions)
    }
}
