package com.example.vanish.ui

import com.example.vanish.Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Locale

class MessageStatusTest {
    private fun message(delivered: Long? = null, read: Long? = null) =
        Message("id", "x", true, 100, "friend", deliveredAt = delivered, readAt = read)

    @Test fun nothingHappenedYet() {
        val s = MessageStatus.of(message())
        assertFalse(s.delivered.done || s.read.done)
    }

    @Test fun eachStep() {
        assertFalse(MessageStatus.of(message(120)).read.done)
        val s = MessageStatus.of(message(120, 130))
        assertEquals(listOf(120L, 130L), listOf(s.delivered.time, s.read.time))
    }

    @Test fun readImpliesDelivered() {
        val s = MessageStatus.of(message(read = 130))
        assertTrue(s.delivered.done && s.read.done)
        assertEquals(130L, s.delivered.time)
    }

    @Test fun statusChangesDoNotCountAsNewContent() = assertEquals(message().content(), message(120, 130).content())

    @Test fun times() {
        fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int) = Calendar.getInstance().apply { clear(); set(y, mo, d, h, mi) }.timeInMillis
        val now = at(2027, 0, 1, 0, 5)
        fun text(t: Long) = MessageStatus.timeText(t, now, Locale.US)
        assertEquals("12:01 AM", text(at(2027, 0, 1, 0, 1)))
        assertEquals("Yesterday, 11:59 PM", text(at(2026, 11, 31, 23, 59)))
        assertEquals("30 Dec, 7:32 PM", text(at(2026, 11, 30, 19, 32)))
    }
}
