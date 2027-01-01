package com.example.vanish

import com.example.vanish.ui.ReplyMessageHelper
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationRulesTest {
    private val chat = Contact(name = "A", id = "a", symbolId = 1)

    @Test
    fun `off and hidden chats never notify, others do`() {
        assertTrue(NotificationRules.notifies(chat))
        assertTrue(NotificationRules.notifies(chat.copy(hideInRecents = true)))
        assertFalse(NotificationRules.notifies(chat.copy(notificationsOff = true)))
        assertFalse(NotificationRules.notifies(chat.copy(hideEverywhere = true)))
        assertFalse(NotificationRules.notifies(chat.copy(hideEverywhere = true, notificationsOff = true)))
    }

    @Test
    fun `private chats keep their text out of notifications`() {
        assertTrue(NotificationRules.showsText(chat, isChatLocked = false))
        assertFalse(NotificationRules.showsText(chat, isChatLocked = true))
        assertFalse(NotificationRules.showsText(chat.copy(forcePrivacy = true), isChatLocked = false))
        assertFalse(NotificationRules.showsText(chat.copy(hideEverywhere = true), isChatLocked = false))
    }

    @Test
    fun `contacts saved by older versions notify and lose the lift settings`() {
        val json = """{"name":"A","id":"a","symbolId":1,"maxMessages":5,"notifiesWithoutLift":true,"isNotificationWaiting":true}"""
        val old = Gson().fromJson(json, Contact::class.java)
        assertTrue(NotificationRules.notifies(old))
        assertEquals(5, old.maxMessages)
        assertFalse(Gson().toJson(old).contains("Lift"))
    }

    @Test
    fun `the preview is one short line without the quoted message`() {
        fun preview(text: String) = NotificationRules.preview(text, isCovered = false)
        assertEquals("hi there", preview("hi\n\n  there "))
        assertEquals("New message", preview(" \n "))
        assertEquals(240, preview("a".repeat(9_000)).length)
        val reply = ReplyMessageHelper.formatOutgoingReply("Me", "secret quote", "sure")
        assertEquals("sure", preview(reply))
        assertEquals("sure", preview(ReplyMessageHelper.formatOutgoingReply("B", "q", reply)))
    }

    @Test
    fun `a covered message stays covered`() {
        assertEquals("Hidden message", NotificationRules.preview("secret", isCovered = true))
    }

    @Test
    fun `a notification ends with its message, after a day at the latest`() {
        val day = 24L * 60 * 60 * 1000
        assertEquals(1_000 + day, NotificationRules.endMs(chat, 1_000))
        assertEquals(31_000, NotificationRules.endMs(chat.copy(vanishRate = 30), 1_000))
        assertEquals(1_000 + day, NotificationRules.endMs(chat.copy(vanishRate = Int.MAX_VALUE), 1_000))
    }
}
