package com.example.vanish.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class CoverMarkTest {
    @Test
    fun `cover and text both survive the trip`() {
        for (text in listOf("", "hi", "two\nlines ", "emoji 👨‍👩‍👧", "\u2063")) {
            for (word in listOf(true, false)) {
                assertEquals(text to word, CoverMark.split(CoverMark.add(text, word)))
            }
        }
    }

    @Test
    fun `a blurred message is sent exactly as written`() = assertEquals("hello", CoverMark.add("hello", false))

    @Test
    fun `the mark is not mistaken for a receipt or typing signal`() {
        assertEquals(null, ReceiptProtocol.parse(CoverMark.add("hello", true)))
    }
}
