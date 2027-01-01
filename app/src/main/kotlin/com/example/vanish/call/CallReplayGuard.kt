package com.example.vanish.call

import android.content.Context
import android.content.SharedPreferences

/**
 * Persistent backing store abstraction for [CallReplayGuard].
 * Allows pure JVM unit tests to supply an in-memory map without Android framework deps.
 */
interface ReplayBackingStore {
    fun getAll(): Map<String, Long>
    fun put(key: String, timestampMs: Long)
    fun remove(key: String)
    fun clear()
}

/**
 * Thread-safe, bounded, TTL-expiring persistent replay cache for signed WebRTC `callId`s.
 *
 * Security properties:
 *  - Stores ONLY lowercase SHA-256 hex digests of `callId`s — raw call IDs never touch disk.
 *  - Survives app restarts within the ±5 min timestamp skew window (+1 min safety margin = 6 min).
 *  - Bounded to [maxEntries] (default 200), evicting the oldest entries first.
 */
class CallReplayGuard(
    private val backingStore: ReplayBackingStore? = null,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val ttlMs: Long = DEFAULT_TTL_MS
) {
    private val entries = LinkedHashMap<String, Long>()

    init {
        backingStore?.let { store ->
            val loaded = store.getAll().entries.sortedBy { it.value }
            for ((hashKey, ts) in loaded) {
                if (hashKey.isNotBlank() && ts > 0L) {
                    entries[hashKey] = ts
                }
            }
            pruneExpiredAndOverflow(System.currentTimeMillis())
        }
    }

    /**
     * Checks whether [callId] is fresh and has not been seen within [ttlMs].
     * If fresh, records its SHA-256 hash and returns `true`.
     * If already present (replayed) or blank, returns `false`.
     */
    @Synchronized
    fun checkAndRecord(callId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (callId.isBlank()) return false
        pruneExpiredAndOverflow(nowMs)

        val hashedKey = CallSignalingCrypto.sha256Hex(callId)
        if (entries.containsKey(hashedKey)) {
            return false
        }

        while (entries.size >= maxEntries && maxEntries > 0) {
            val iter = entries.entries.iterator()
            if (iter.hasNext()) {
                val oldest = iter.next()
                iter.remove()
                backingStore?.remove(oldest.key)
            } else {
                break
            }
        }

        if (maxEntries > 0) {
            entries[hashedKey] = nowMs
            backingStore?.put(hashedKey, nowMs)
        }
        return true
    }

    /** Whether [callId] was already used, without recording it. */
    @Synchronized
    fun hasSeen(callId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        pruneExpiredAndOverflow(nowMs)
        return entries.containsKey(CallSignalingCrypto.sha256Hex(callId))
    }

    /**
     * Wipes all recorded call ID hashes from memory and persistent storage (e.g. panic wipe).
     */
    @Synchronized
    fun clear() {
        entries.clear()
        backingStore?.clear()
    }

    private fun pruneExpiredAndOverflow(nowMs: Long) {
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (nowMs - entry.value > ttlMs) {
                iter.remove()
                backingStore?.remove(entry.key)
            }
        }
        while (entries.size > maxEntries && maxEntries >= 0) {
            val oldestIter = entries.entries.iterator()
            if (oldestIter.hasNext()) {
                val oldest = oldestIter.next()
                oldestIter.remove()
                backingStore?.remove(oldest.key)
            } else {
                break
            }
        }
    }

    private class SharedPrefsBackingStore(private val prefs: SharedPreferences) : ReplayBackingStore {
        override fun getAll(): Map<String, Long> {
            val result = HashMap<String, Long>()
            for ((k, v) in prefs.all) {
                if (v is Long) {
                    result[k] = v
                } else if (v is Number) {
                    result[k] = v.toLong()
                }
            }
            return result
        }

        override fun put(key: String, timestampMs: Long) {
            prefs.edit().putLong(key, timestampMs).apply()
        }

        override fun remove(key: String) {
            prefs.edit().remove(key).apply()
        }

        override fun clear() {
            prefs.edit().clear().apply()
        }
    }

    companion object {
        const val PREFS_NAME = "vanish_call_replay"
        const val DEFAULT_MAX_ENTRIES = 200
        const val DEFAULT_TTL_MS = CallSignalingCrypto.CALL_SIGNAL_MAX_SKEW_MS + 60_000L

        @Volatile
        private var sharedInstance: CallReplayGuard? = null

        fun getInstance(context: Context): CallReplayGuard {
            return sharedInstance ?: synchronized(this) {
                sharedInstance ?: create(context.applicationContext).also { sharedInstance = it }
            }
        }

        fun create(
            context: Context,
            maxEntries: Int = DEFAULT_MAX_ENTRIES,
            ttlMs: Long = DEFAULT_TTL_MS
        ): CallReplayGuard {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return CallReplayGuard(
                backingStore = SharedPrefsBackingStore(prefs),
                maxEntries = maxEntries,
                ttlMs = ttlMs
            )
        }
    }
}
