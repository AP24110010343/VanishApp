package com.example.vanish

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UnreadCountTest {
    private val normal = Contact("a", "1", 1)
    private val fast = Contact("b", "2", 1, vanishRate = 10)

    @Test
    fun `each chat counts its own messages`() {
        val now = 1_000_000L
        val unread = listOf(UnreadMessage(normal.id, now), UnreadMessage(normal.id, now - 5), UnreadMessage(fast.id, now), UnreadMessage("deleted contact", now))
        assertEquals(mapOf(normal.id to 2, fast.id to 1), UnreadCount.of(unread, listOf(normal, fast), now).byChat)
        assertEquals(UnreadCount(emptyMap(), null), UnreadCount.of(emptyList(), listOf(normal, fast), now))
    }

    @Test
    fun `a message stops counting the moment it vanishes`() {
        val unread = listOf(UnreadMessage(fast.id, 0), UnreadMessage(fast.id, 4_000))
        assertEquals(UnreadCount(mapOf(fast.id to 2), 10_000), UnreadCount.of(unread, listOf(fast), 9_999))
        assertEquals(UnreadCount(mapOf(fast.id to 1), 14_000), UnreadCount.of(unread, listOf(fast), 10_000))
        assertEquals(UnreadCount(emptyMap(), null), UnreadCount.of(unread, listOf(fast), 14_000))
    }

    @Test
    fun `the dot shows a short number, or nothing`() {
        assertNull(UnreadCount.label(0))
        assertNull(UnreadCount.label(-1))
        assertEquals("1", UnreadCount.label(1))
        assertEquals("99", UnreadCount.label(99))
        assertEquals("99+", UnreadCount.label(100))
    }
}
