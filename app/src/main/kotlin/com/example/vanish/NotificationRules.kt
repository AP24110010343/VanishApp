package com.example.vanish

import com.example.vanish.engine.GhostBurstProtocol
import com.example.vanish.ui.ReplyMessageHelper

/** When a chat may notify, and what its notification may show. */
object NotificationRules {
    private const val MAX_TEXT = 240
    private const val MAX_AGE_MS = 24L * 60 * 60 * 1000 // the app deletes every message after a day

    /** Off means nothing at all, and a hidden chat gives no sign of itself either. */
    fun notifies(contact: Contact): Boolean = !contact.hideEverywhere && !contact.notificationsOff

    /** Hide Chats, Guard and hidden chats keep the text out of notifications: they only say "Vanish". */
    fun showsText(contact: Contact, isChatLocked: Boolean): Boolean =
        !contact.forcePrivacy && !contact.hideEverywhere && !isChatLocked

    /** When a message vanishes from the chat, and so from its notification too. */
    fun endMs(contact: Contact, createdMs: Long): Long =
        createdMs + if (contact.vanishRate > 0) minOf(contact.vanishRate * 1000L, MAX_AGE_MS) else MAX_AGE_MS

    /** The message as one short line, without the quote of a reply. The sender's cover stays on. */
    fun preview(rawText: String, isCovered: Boolean): String {
        if (isCovered) return "Hidden message"
        var body = rawText
        repeat(8) { body = ReplyMessageHelper.parse(body)?.body ?: return@repeat } // a reply can quote a reply
        if (GhostBurstProtocol.isImagePayload(body)) return "Photo"
        return oneLine(body).take(MAX_TEXT).ifEmpty { "New message" }
    }

    private fun oneLine(text: String) = text.map { if (it.isISOControl()) ' ' else it }.joinToString("")
        .replace(Regex("\\s+"), " ").trim()
}
