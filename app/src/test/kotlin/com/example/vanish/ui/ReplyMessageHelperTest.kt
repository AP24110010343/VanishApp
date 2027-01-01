package com.example.vanish.ui

import com.example.vanish.CallNotifier
import com.example.vanish.engine.GhostBurstProtocol
import org.junit.Assert.*
import org.junit.Test

class ReplyMessageHelperTest {
    private fun find(reply: String, replyAt: Int, chat: List<Pair<String, String>>) =
        ReplyMessageHelper.findOriginal(ReplyMessageHelper.parse(reply)!!, replyAt, chat.map { it.first }) { chat[it].second }

    private val photo = GhostBurstProtocol.wrapImagePayload("/9j/AAAA")

    @Test fun `a reply knows which message it answers`() {
        val reply = ReplyMessageHelper.parse(ReplyMessageHelper.formatOutgoingReply("You", "hi", "hello", "abc123"))!!
        assertEquals(ReplyMessageHelper.ParsedReply("You", "hi", "hello", "abc123"), reply)
    }

    @Test fun `older versions still show new replies correctly`() {
        // How they read it: everything before the first line is a header, split at the first bar.
        val header = ReplyMessageHelper.formatOutgoingReply("A|b", "q|uote", "body", "id1").substringBefore('\n')
        assertEquals("q|uote", header.substringAfter('|'))
        assertEquals("body", ReplyMessageHelper.formatOutgoingReply("A", "q", "body", "id1").substringAfter('\n'))
    }

    @Test fun `replies from older versions are still understood`() {
        assertNull(ReplyMessageHelper.parse("\u21aa\u0001You|hi\nhello")!!.messageId)
        assertEquals("You", ReplyMessageHelper.parse("\u21aa\u0001You|hi\nhello")!!.sender)
        assertEquals("hi", ReplyMessageHelper.parse("\u21aa hi\nhello")!!.quote)
    }

    @Test fun `a harmful id is ignored and the message stays readable`() {
        for (bad in listOf("", "a b", "x".repeat(65), "../x", "a\u0001b", "é")) {
            val parsed = ReplyMessageHelper.parse("\u21aa\u0001You\u0001$bad|hi\nhello")!!
            assertNull(bad, parsed.messageId)
            assertEquals("hello", parsed.body)
        }
        assertNull(ReplyMessageHelper.parse(ReplyMessageHelper.formatOutgoingReply("You", "hi", "x", "a|b\nc"))!!.messageId)
    }

    @Test fun `with an id the exact message is found, even among equal ones and for photos`() {
        val chat = listOf("a" to "ok", "b" to "ok", "c" to photo, "d" to photo, "r" to "")
        assertEquals(0, find(ReplyMessageHelper.formatOutgoingReply("You", "ok", "x", "a"), 4, chat))
        assertEquals(2, find(ReplyMessageHelper.formatOutgoingReply("You", "Photo", "x", "c"), 4, chat))
    }

    @Test fun `a deleted message is not mistaken for another one with the same words`() {
        val chat = listOf("a" to "ok", "r" to "")
        assertEquals(-1, find(ReplyMessageHelper.formatOutgoingReply("You", "ok", "x", "gone"), 1, chat))
    }

    @Test fun `without an id the closest earlier message with the same words is found`() {
        val long = "word ".repeat(40)
        val answered = ReplyMessageHelper.formatOutgoingReply("You", "ok", "nested", "a")
        val chat = listOf("a" to "ok", "b" to "ok", "c" to long, "d" to answered, "r" to "", "e" to "ok")
        fun old(quote: String) = ReplyMessageHelper.formatOutgoingReply("You", quote, "x")
        assertEquals(1, find(old("ok"), 4, chat))
        assertEquals(2, find(old(ReplyMessageHelper.buildSnippet(long)), 4, chat))
        assertEquals("a reply can be answered too", 3, find(old("nested"), 4, chat))
        assertEquals(-1, find(old("never said"), 4, chat))
        assertEquals(-1, find(old(""), 4, chat))
        assertEquals(-1, find(old(ReplyMessageHelper.HIDDEN_QUOTE), 4, chat))
    }

    @Test fun `without an id a photo is only found if there is just one`() {
        val old = ReplyMessageHelper.formatOutgoingReply("You", "Photo", "x")
        assertEquals(0, find(old, 1, listOf("a" to photo, "r" to "")))
        assertEquals(-1, find(old, 2, listOf("a" to photo, "b" to photo, "r" to "")))
    }

    @Test fun `one covered message is shown at a time, long enough to read it`() {
        assertEquals("a", CoverRules.afterTap(null, "a"))
        assertNull(CoverRules.afterTap("a", "a"))
        assertEquals("b", CoverRules.afterTap("a", "b"))
        assertTrue(CoverRules.shownMs("") >= 5_000)
        assertTrue(CoverRules.shownMs("x".repeat(200)) > CoverRules.shownMs("x".repeat(20)))
        assertEquals(30_000, CoverRules.shownMs("x".repeat(100_000)))
    }

    @Test fun `scrolling covers a message, but one taller than the screen can still be read`() {
        assertTrue(CoverRules.isCoveredByScroll(messageHeight = 200, listHeight = 1500))
        assertFalse(CoverRules.isCoveredByScroll(messageHeight = 1500, listHeight = 1500))
        assertFalse(CoverRules.isCoveredByScroll(messageHeight = 4000, listHeight = 1500))
        assertTrue("quicker than after a tap", CoverRules.SCROLL_FADE_MS in 1 until CoverRules.FADE_MS)
    }

    @Test fun `call notifications say what kind of call it is`() {
        assertEquals("Incoming video call", CallNotifier.kindOfCall(isVideo = true, isMissed = false))
        assertEquals("Missed voice call", CallNotifier.kindOfCall(isVideo = false, isMissed = true))
    }
}
