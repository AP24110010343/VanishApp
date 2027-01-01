package com.example.vanish

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatFilterTest {
    private val plain = Contact("a", "1", 1, lastInteractionTime = 1)
    private val vital = Contact("b", "2", 1, isPinned = true, hideInRecents = true, lastInteractionTime = 2)
    private val unknown = Contact("c", "3", 1, isUnknown = true, lastInteractionTime = 3)
    private val hiddenVital = Contact("d", "4", 1, isPinned = true, hideInRecents = true, hideEverywhere = true)
    private val all = listOf(plain, vital, unknown, hiddenVital)

    @Test
    fun `each page shows its own chats, newest first`() {
        assertEquals(listOf(unknown, plain), ChatFilter.TITLE.pick(all))
        assertEquals(listOf(vital), ChatFilter.VITAL.pick(all))
        assertEquals(listOf(unknown), ChatFilter.UNKNOWN.pick(all))
    }

    @Test
    fun `a hidden chat is never shown on any page`() {
        ChatFilter.entries.forEach { assertEquals(false, hiddenVital in it.pick(all)) }
    }

    @Test
    fun `moving to Vital and back returns the chat to the main page`() {
        val moved = plain.movedToVital()
        assertEquals(emptyList<Contact>(), ChatFilter.TITLE.pick(listOf(moved)))
        assertEquals(listOf(moved), ChatFilter.VITAL.pick(listOf(moved)))
        val back = moved.removedFromVital()
        assertEquals(listOf(back), ChatFilter.TITLE.pick(listOf(back)))
        assertEquals(emptyList<Contact>(), ChatFilter.VITAL.pick(listOf(back)))
    }

    @Test
    fun `the unknown page only exists while there is someone unknown`() {
        assertEquals(listOf(ChatFilter.TITLE, ChatFilter.VITAL), ChatFilter.pagesFor(listOf(plain)))
        assertEquals(listOf(ChatFilter.TITLE, ChatFilter.VITAL, ChatFilter.UNKNOWN), ChatFilter.pagesFor(all))
    }
}
