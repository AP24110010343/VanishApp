package com.example.vanish.engine

/** What happened to one received message, on the clock of the phone that received it. */
data class Receipt(val messageId: String, val deliveredAt: Long, val readAt: Long?)

/**
 * "Delivered" and "read" notes. They travel inside the same end-to-end encryption as messages,
 * so the relay cannot tell them apart from any other packet.
 */
object ReceiptProtocol {
    private const val MAGIC = "\u0000VRCP1\u0001"
    const val MAX_PER_PACKET = 50
    /** Payload that says "I am typing". */
    const val TYPING = "\u0000VTYP1\u0001"
    private val ID = Regex("[A-Za-z0-9_-]{1,64}")

    fun encode(receipts: List<Receipt>): String =
        MAGIC + receipts.take(MAX_PER_PACKET).joinToString(";") {
            "${it.messageId},${it.deliveredAt},${it.readAt ?: ""}"
        }

    /** The receipts in a decrypted payload, or null if it is something else. Malformed entries are skipped. */
    fun parse(text: String): List<Receipt>? {
        if (!text.startsWith(MAGIC)) return null
        return text.removePrefix(MAGIC).split(";", limit = MAX_PER_PACKET + 1).take(MAX_PER_PACKET).mapNotNull { entry ->
            val parts = entry.split(",")
            val delivered = parts.getOrNull(1)?.toLongOrNull()
            if (parts.size != 3 || !ID.matches(parts[0]) || delivered == null || delivered <= 0) return@mapNotNull null
            val read = if (parts[2].isEmpty()) null else parts[2].toLongOrNull() ?: return@mapNotNull null
            Receipt(parts[0], delivered, read)
        }
    }
}
