package com.example.vanish

/** Decides when a "typing" signal may be sent. Times are in milliseconds. */
class TypingPace {
    private val nextAt = HashMap<String, Long>()
    private val offline = HashSet<String>()

    /** True if a signal is due. Counts as sent from then on. */
    @Synchronized
    fun take(friendId: String, now: Long): Boolean {
        if (friendId in offline || now < (nextAt[friendId] ?: Long.MIN_VALUE)) return false
        nextAt[friendId] = now + INTERVAL_MS
        return true
    }

    /** The text was sent or cleared, so typing again is news. */
    @Synchronized
    fun restart(friendId: String, now: Long) {
        val next = nextAt[friendId] ?: return
        nextAt[friendId] = minOf(next, maxOf(now, next - INTERVAL_MS + MIN_GAP_MS))
    }

    /** Signals to someone offline would only wait at the relay and wake their phone for nothing. */
    @Synchronized
    fun onStatus(friendId: String, status: String) {
        if (status == "queued") offline.add(friendId) else if (status == "delivered") offline.remove(friendId)
    }

    companion object {
        const val INTERVAL_MS = 3_000L
        const val MIN_GAP_MS = 1_000L
    }
}
