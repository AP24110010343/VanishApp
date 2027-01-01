package com.example.vanish.ui

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import com.example.vanish.engine.EncryptedMediaHelper
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Thread-safe in-memory LRU cache and single-threaded async decoder for inline
 * chat photos so RecyclerView scrolling stays smooth without disk writes.
 */
object ChatImageCache {

    private const val MAX_CACHE_BYTES = 16 * 1024 * 1024 // 16 MB cap

    private val cacheSizeBytes: Int = run {
        val maxHeap = Runtime.getRuntime().maxMemory().coerceAtLeast(1L)
        (maxHeap / 12L).coerceAtMost(MAX_CACHE_BYTES.toLong()).toInt().coerceAtLeast(1024 * 1024)
    }

    private val memoryCache = object : LruCache<String, Bitmap>(cacheSizeBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val decodeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "vanish-chat-img-decode").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    /** Returns a non-recycled cached bitmap for [messageId], or null on miss. */
    fun getCached(messageId: String): Bitmap? {
        val cached = memoryCache.get(messageId) ?: return null
        if (cached.isRecycled) {
            memoryCache.remove(messageId)
            return null
        }
        return cached
    }

    /** Removes a single entry from the cache (e.g. when a message is deleted/expired). */
    fun evict(messageId: String) {
        memoryCache.remove(messageId)
    }

    /** Clears all cached bitmaps. */
    fun clear() {
        memoryCache.evictAll()
    }

    /**
     * Decodes [base64] off the main thread on a single bounded executor, caches
     * the result under [messageId], and delivers it to [onReady] on the main thread.
     */
    fun loadAsync(
        messageId: String,
        base64: String,
        maxPx: Int = 720,
        onReady: (Bitmap?) -> Unit
    ) {
        getCached(messageId)?.let { cached ->
            if (Looper.myLooper() == Looper.getMainLooper()) {
                onReady(cached)
            } else {
                mainHandler.post { onReady(cached) }
            }
            return
        }

        decodeExecutor.execute {
            val existing = getCached(messageId)
            if (existing != null) {
                mainHandler.post { onReady(existing) }
                return@execute
            }

            val decoded = EncryptedMediaHelper.decodeImageBytes(base64)
            val result = if (decoded != null && maxPx > 0) {
                scaleDownIfNeeded(decoded, maxPx)
            } else {
                decoded
            }

            if (result != null && !result.isRecycled) {
                memoryCache.put(messageId, result)
            }
            mainHandler.post { onReady(result) }
        }
    }

    private fun scaleDownIfNeeded(src: Bitmap, maxPx: Int): Bitmap {
        val longest = max(src.width, src.height)
        if (longest <= maxPx) return src
        val ratio = maxPx.toFloat() / longest.toFloat()
        val targetW = (src.width * ratio).roundToInt().coerceAtLeast(1)
        val targetH = (src.height * ratio).roundToInt().coerceAtLeast(1)
        return try {
            val scaled = Bitmap.createScaledBitmap(src, targetW, targetH, true)
            if (scaled !== src) {
                src.recycle()
            }
            scaled
        } catch (_: OutOfMemoryError) {
            src
        }
    }
}
