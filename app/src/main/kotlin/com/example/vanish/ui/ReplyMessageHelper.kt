package com.example.vanish.ui

import com.example.vanish.engine.GhostBurstProtocol

/**
 * Encodes, parses, and summarizes WhatsApp-style inline reply quotes
 * carried inside E2EE text payloads without changing the wire protocol.
 *
 * Current format:
 *   "\u21aa\u0001<sender>\u0001<message id>|<quote>\n<body>"
 * The id was added later. Older versions take it for a part of the sender, which they don't show.
 * Legacy format (gracefully parsed):
 *   "\u21aa <quote>\n<body>"
 */
object ReplyMessageHelper {

    private const val REPLY_PREFIX_V2 = "\u21aa\u0001"
    private const val REPLY_PREFIX_LEGACY = "\u21aa "
    private const val MAX_SENDER_LEN = 24
    private const val MAX_QUOTE_LEN = 80
    private const val MAX_SNIPPET_LEN = 60
    private const val ID_MARK = '\u0001'
    private const val PHOTO = "Photo"
    /** Stands for the quote of a covered message, which an uncovered answer must not give away. */
    const val HIDDEN_QUOTE = "Hidden message"
    private val ID = Regex("[A-Za-z0-9_-]{1,64}")

    data class ParsedReply(
        val sender: String?,
        val quote: String,
        val body: String,
        /** The message this answers, if the sender's app is new enough to say so. */
        val messageId: String? = null
    )

    /**
     * Formats an outgoing reply payload with sanitized sender and quote headers.
     */
    fun formatOutgoingReply(sender: String, quote: String, body: String, messageId: String? = null): String {
        val cleanSender = sender
            .replace("|", " ")
            .replace(ID_MARK, ' ')
            .replace("\n", " ")
            .replace("\r", " ")
            .trim()
            .take(MAX_SENDER_LEN)
        val cleanQuote = quote
            .replace("\n", " ")
            .replace("\r", " ")
            .trim()
            .take(MAX_QUOTE_LEN)
        val id = if (messageId != null && ID.matches(messageId)) "$ID_MARK$messageId" else ""
        return "$REPLY_PREFIX_V2$cleanSender$id|$cleanQuote\n$body"
    }

    /**
     * Parses either the V2 reply format or legacy reply format.
     * Returns null if [rawText] does not contain a reply header.
     */
    fun parse(rawText: String): ParsedReply? {
        if (rawText.startsWith(REPLY_PREFIX_V2)) {
            val newlineIdx = rawText.indexOf('\n')
            if (newlineIdx == -1) return null
            val header = rawText.substring(REPLY_PREFIX_V2.length, newlineIdx)
            val body = rawText.substring(newlineIdx + 1)
            val sepIdx = header.indexOf('|')
            if (sepIdx == -1) return null
            val from = header.substring(0, sepIdx)
            val sender = from.substringBefore(ID_MARK).trim().ifEmpty { null }
            val messageId = from.substringAfter(ID_MARK, "").takeIf { ID.matches(it) }
            val quote = header.substring(sepIdx + 1).trim()
            return ParsedReply(sender = sender, quote = quote, body = body, messageId = messageId)
        }

        if (rawText.startsWith(REPLY_PREFIX_LEGACY)) {
            val newlineIdx = rawText.indexOf('\n')
            if (newlineIdx == -1) return null
            val quote = rawText.substring(REPLY_PREFIX_LEGACY.length, newlineIdx).trim()
            val body = rawText.substring(newlineIdx + 1)
            return ParsedReply(sender = null, quote = quote, body = body)
        }

        return null
    }

    /**
     * Where the message that [reply] answers is in the chat, or -1. Replies from older versions only carry the
     * quote, so for those the closest earlier message with the same words counts.
     * @param replyAt where the reply itself is.
     */
    fun findOriginal(reply: ParsedReply, replyAt: Int, ids: List<String>, textAt: (Int) -> String): Int {
        // If that message is gone, another one with the same words would be the wrong one.
        if (reply.messageId != null) return ids.indexOf(reply.messageId)
        if (reply.quote.isBlank() || reply.quote == HIDDEN_QUOTE) return -1
        val matches = (replyAt - 1 downTo 0).asSequence().filter { buildSnippet(textAt(it)) == reply.quote }
        // Every photo has the same quote, so with several there is no telling which one was meant.
        return if (reply.quote == PHOTO) matches.take(2).toList().singleOrNull() ?: -1 else matches.firstOrNull() ?: -1
    }

    /**
     * Builds a short single-line preview snippet for reply bars and quote headers.
     * Returns `"Photo"` for encrypted image payloads.
     */
    fun buildSnippet(rawText: String): String {
        if (GhostBurstProtocol.isImagePayload(rawText)) {
            return PHOTO
        }
        var current = rawText
        var depth = 0
        while (depth < 8) {
            val parsed = parse(current) ?: break
            current = parsed.body
            depth++
        }
        if (GhostBurstProtocol.isImagePayload(current)) {
            return PHOTO
        }
        return current
            .replace("\n", " ")
            .replace("\r", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(MAX_SNIPPET_LEN)
            .trim() // cut at a space, it would not equal the quote that was sent
    }
}
