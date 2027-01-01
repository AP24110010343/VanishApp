package com.example.vanish.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class StackSwipeTest {
    @Test
    fun `a long or fast swipe turns the page and a small one does not`() {
        assertEquals(-1, StackSwipe.target(-0.5f, 0f))
        assertEquals(1, StackSwipe.target(0.5f, 0f))
        assertEquals(-1, StackSwipe.target(-0.1f, -10f))
        assertEquals(0, StackSwipe.target(-0.2f, -1f))
        assertEquals(0, StackSwipe.target(0f, 10f))
    }

    @Test
    fun `flicking back cancels the swipe`() = assertEquals(0, StackSwipe.target(-0.8f, 10f))

    @Test
    fun `the stack goes round in both directions`() {
        assertEquals(1, StackSwipe.pageAfter(0, -1, 2))
        assertEquals(1, StackSwipe.pageAfter(0, 1, 2))
        assertEquals(0, StackSwipe.pageAfter(1, -1, 2))
        assertEquals(2, StackSwipe.pageAfter(0, 1, 3))
        assertEquals(0, StackSwipe.pageAfter(2, -1, 3))
        assertEquals(1, StackSwipe.pageAfter(1, 0, 3))
    }
}
