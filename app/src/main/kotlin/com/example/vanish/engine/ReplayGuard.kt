package com.example.vanish.engine

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/**
 * Bounded, persistent replay protection guard.
 *
 * Replaces the old SocketService bug where a mutableSetOf<String> wiped itself
 * completely after 500 entries and disappeared on restart.
 *
 * - Keeps the most recent [maxEntries] message IDs in FIFO insertion order.
 * - Rejects duplicates deterministically.
 * - Rejects timestamps outside [maxPastSkewMs] .. [maxFutureSkewMs].
 */
class ReplayGuard(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxPastSkewMs: Long = DEFAULT_MAX_PAST_SKEW_MS,
    private val maxFutureSkewMs: Long = DEFAULT_MAX_FUTURE_SKEW_MS
) {
    companion object {
        const val DEFAULT_MAX_ENTRIES = 5_000
        const val DEFAULT_MAX_PAST_SKEW_MS = 8L * 24 * 60 * 60 * 1000 // 7-day relay queue plus clock differences
        const val DEFAULT_MAX_FUTURE_SKEW_MS = 24L * 60 * 60 * 1000    // a phone set to the wrong day; replays are caught by ID and counter
        private val gson = Gson()
    }

    private val seenIds = object : LinkedHashMap<String, Long>(256, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
            return size > maxEntries
        }
    }

    @Synchronized
    fun validateTimestamp(timestampMs: Long, nowMs: Long = System.currentTimeMillis()) {
        if (timestampMs <= 0L) throw MessageStaleException(timestampMs)
        if (nowMs - timestampMs > maxPastSkewMs) throw MessageStaleException(timestampMs)
        if (timestampMs - nowMs > maxFutureSkewMs) throw MessageStaleException(timestampMs)
    }

    @Synchronized
    fun isSeen(messageId: String): Boolean = seenIds.containsKey(messageId)

    /**
     * Checks and records a message ID atomically.
     * Throws [ReplayDetectedException] if already seen.
     */
    @Synchronized
    fun checkAndMark(messageId: String, timestampMs: Long, nowMs: Long = System.currentTimeMillis()) {
        validateTimestamp(timestampMs, nowMs)
        if (messageId.isBlank()) throw ReplayDetectedException("Blank messageId")
        if (seenIds.containsKey(messageId)) {
            throw ReplayDetectedException("Duplicate messageId=$messageId")
        }
        seenIds[messageId] = timestampMs
    }

    /** Marks a message ID only after cryptographic verification succeeds. */
    @Synchronized
    fun markVerified(messageId: String, timestampMs: Long) {
        if (messageId.isNotBlank()) {
            seenIds[messageId] = timestampMs
        }
    }

    @Synchronized
    fun size(): Int = seenIds.size

    @Synchronized
    fun clear() {
        seenIds.clear()
    }

    @Synchronized
    fun toJson(): String = gson.toJson(seenIds)

    @Synchronized
    fun loadFromJson(json: String?) {
        if (json.isNullOrBlank()) return
        try {
            val type = object : TypeToken<LinkedHashMap<String, Long>>() {}.type
            val loaded: LinkedHashMap<String, Long>? = gson.fromJson(json, type)
            if (loaded != null) {
                seenIds.clear()
                loaded.entries.toList().takeLast(maxEntries).forEach { seenIds[it.key] = it.value }
            }
        } catch (_: Exception) {
            // Keep current in-memory state if serialized blob is corrupt
        }
    }
}
