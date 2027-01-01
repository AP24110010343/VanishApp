package com.example.vanish

/** A received message that was not read yet. */
data class UnreadMessage(val friendId: String, val creationTime: Long)

/** How many new messages each chat has, and when the next of them vanishes, if any is left. */
data class UnreadCount(val byChat: Map<String, Int>, val nextChangeMs: Long?) {
    companion object {
        /** Leaves out messages whose time is up, even if they were not deleted yet. */
        fun of(unread: List<UnreadMessage>, contacts: List<Contact>, nowMs: Long): UnreadCount {
            val byId = contacts.associateBy { it.id }
            val counts = HashMap<String, Int>()
            var next: Long? = null
            for (message in unread) {
                val contact = byId[message.friendId] ?: continue
                val endMs = NotificationRules.endMs(contact, message.creationTime)
                if (endMs <= nowMs) continue
                counts[contact.id] = (counts[contact.id] ?: 0) + 1
                next = minOf(next ?: endMs, endMs)
            }
            return UnreadCount(counts, next)
        }

        /** Short enough for the small dot, or null when there is nothing new. */
        fun label(count: Int): String? = when {
            count <= 0 -> null
            count > 99 -> "99+"
            else -> count.toString()
        }
    }
}
