package com.example.vanish.call

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlin.math.abs

/**
 * Pure-Kotlin cryptographic canonicalization & validation helpers for WebRTC call signaling.
 * Zero Android framework dependencies so JVM unit tests execute quickly without Robolectric.
 *
 * Canonical domain-separated signing messages MUST match `server.js` byte-for-byte.
 */
object CallSignalingCrypto {

    const val CALL_ID_REGEX_STR = "^[a-zA-Z0-9_-]{8,48}$"
    const val MAX_SDP_BYTES = 32 * 1024
    const val MAX_ICE_BYTES = 4 * 1024
    const val CALL_SIGNAL_MAX_SKEW_MS = 5 * 60 * 1000L

    val ALLOWED_MEDIA_TYPES: Set<String> = setOf("audio", "video")
    val ALLOWED_CALL_ACTIONS: Set<String> = setOf("reject", "busy", "cancel", "end")

    private val CALL_ID_REGEX = Regex(CALL_ID_REGEX_STR)
    private val DTLS_FINGERPRINT_REGEX =
        Regex("(?m)^a=fingerprint:sha-256 ((?:[0-9A-Fa-f]{2}:){31}[0-9A-Fa-f]{2})\\r?$")
    private val secureRandom = SecureRandom()

    /**
     * Generates a 128-bit CSPRNG call identifier encoded as URL-safe unpadded Base64 (22 chars).
     */
    fun generateCallId(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /**
     * Returns the lowercase hexadecimal SHA-256 digest of UTF-8 [input].
     */
    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    // ------------------------------------------------------------------
    // Exact canonical domain-separated signing messages (matches server.js)
    // ------------------------------------------------------------------
    fun offerCanonical(
        callId: String,
        from: String,
        to: String,
        mediaType: String,
        timestamp: Long,
        sdp: String
    ): String = "vanish-call-v1|offer|$callId|$from|$to|$mediaType|$timestamp|${sha256Hex(sdp)}"

    fun answerCanonical(
        callId: String,
        from: String,
        to: String,
        timestamp: Long,
        sdp: String
    ): String = "vanish-call-v1|answer|$callId|$from|$to|$timestamp|${sha256Hex(sdp)}"

    fun iceCanonical(
        callId: String,
        from: String,
        to: String,
        timestamp: Long,
        candidate: String
    ): String = "vanish-call-v1|ice|$callId|$from|$to|$timestamp|${sha256Hex(candidate)}"

    fun controlCanonical(
        callId: String,
        from: String,
        to: String,
        action: String,
        timestamp: Long
    ): String = "vanish-call-v1|end|$callId|$from|$to|$action|$timestamp"

    // ------------------------------------------------------------------
    // Validation helpers
    // ------------------------------------------------------------------
    fun extractDtlsFingerprint(sdp: String): String? {
        return DTLS_FINGERPRINT_REGEX.find(sdp)?.groupValues?.get(1)
    }

    fun hasValidDtlsFingerprint(sdp: String): Boolean {
        return extractDtlsFingerprint(sdp) != null
    }

    fun isValidCallId(callId: String): Boolean {
        return CALL_ID_REGEX.matches(callId)
    }

    fun isTimestampFresh(
        timestampMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        return timestampMs > 0L && abs(nowMs - timestampMs) <= CALL_SIGNAL_MAX_SKEW_MS
    }

    fun isValidOfferInputs(
        callId: String,
        from: String,
        to: String,
        mediaType: String,
        timestampMs: Long,
        sdp: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!isValidCallId(callId)) return false
        if (from.isBlank() || to.isBlank() || from == to) return false
        if (mediaType !in ALLOWED_MEDIA_TYPES) return false
        if (!isTimestampFresh(timestampMs, nowMs)) return false
        if (sdp.isBlank()) return false
        if (sdp.toByteArray(Charsets.UTF_8).size > MAX_SDP_BYTES) return false
        return hasValidDtlsFingerprint(sdp)
    }

    fun isValidAnswerInputs(
        callId: String,
        from: String,
        to: String,
        timestampMs: Long,
        sdp: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!isValidCallId(callId)) return false
        if (from.isBlank() || to.isBlank() || from == to) return false
        if (!isTimestampFresh(timestampMs, nowMs)) return false
        if (sdp.isBlank()) return false
        if (sdp.toByteArray(Charsets.UTF_8).size > MAX_SDP_BYTES) return false
        return hasValidDtlsFingerprint(sdp)
    }

    fun isValidIceInputs(
        callId: String,
        from: String,
        to: String,
        timestampMs: Long,
        candidate: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!isValidCallId(callId)) return false
        if (from.isBlank() || to.isBlank() || from == to) return false
        if (!isTimestampFresh(timestampMs, nowMs)) return false
        if (candidate.isBlank()) return false
        return candidate.toByteArray(Charsets.UTF_8).size <= MAX_ICE_BYTES
    }

    fun isValidControlInputs(
        callId: String,
        from: String,
        to: String,
        action: String,
        timestampMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!isValidCallId(callId)) return false
        if (from.isBlank() || to.isBlank() || from == to) return false
        if (action !in ALLOWED_CALL_ACTIONS) return false
        return isTimestampFresh(timestampMs, nowMs)
    }
}
