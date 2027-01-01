package com.example.vanish.ui

import com.example.vanish.Contact
import org.junit.Assert.assertEquals
import org.junit.Test

class MessageCoverTest {
    @Test
    fun tappingVisitsEveryTypeOnceAndStartsOver() {
        for (start in MessageCover.entries) {
            val seen = generateSequence(start) { it.next() }.take(MessageCover.entries.size + 1).toList()
            assertEquals(MessageCover.entries.toSet(), seen.dropLast(1).toSet())
            assertEquals(start, seen.last())
        }
    }

    @Test
    fun savedChoiceComesBack() {
        for (cover in MessageCover.entries - MessageCover.OFF) {
            assertEquals(cover, MessageCover.of(true, cover.styleOr(-1)))
        }
    }

    @Test
    fun turningItOffKeepsTheChatsType() {
        assertEquals(Contact.COVER_WORD, MessageCover.OFF.styleOr(Contact.COVER_WORD))
        assertEquals(MessageCover.OFF, MessageCover.of(false, Contact.COVER_WORD))
    }

    @Test
    fun unknownSavedTypeFallsBackToBlur() = assertEquals(MessageCover.BLUR, MessageCover.of(true, 99))
}
