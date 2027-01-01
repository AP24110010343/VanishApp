package com.example.vanish.engine

import java.security.SecureRandom

/**
 * Pure Kotlin/JVM protocol definitions for Ghost Burst encrypted cover traffic.
 *
 * Zero Android dependencies so it can be unit-tested directly on the JVM.
 *
 * Security design:
 *  - The dummy/real discriminator lives strictly INSIDE the XChaCha20-Poly1305
 *    encrypted Double Ratchet payload. The relay server and network observers
 *    never see `isDummy`.
 *  - Every dummy payload and short real message (<= 245 UTF-8 bytes of plaintext,
 *    252 bytes after the 7-byte magic header) lands in the exact same 256-byte
 *    CSPRNG-padded Double Ratchet ciphertext bucket.
 *  - Rate-limit guard keeps aggregate burst traffic below the relay server's
 *    40 events / 10s limit, reserving headroom for real messages and acks.
 */
object GhostBurstProtocol {

    private const val MAGIC_DUMMY = "\u0000VGB2\u0001D"
    private const val MAGIC_REAL = "\u0000VGB2\u0001R"
    const val MAGIC_IMAGE = "\u0000VIMG1\u0001"
    const val MAGIC_PROFILE = "\u0000VPROF1\u0001"

    /** Max raw UTF-8 byte length that fits inside a single 256-byte Double Ratchet bucket (4B length prefix). */
    const val MAX_SINGLE_BUCKET_RAW_BYTES = RatchetPrimitives.PADDING_BLOCK_SIZE - 4

    /** Relay server hard rate limit (events per 10-second window). */
    const val SERVER_RATE_LIMIT_PER_10S = 40

    /** Safe aggregate burst budget leaving headroom for real messages, acks, and control frames. */
    const val SAFE_BURST_BUDGET_PER_10S = 30

    /** Approximate wire size per cover packet after Base64 + AEAD + JSON envelope headers. */
    const val DEFAULT_BYTES_PER_PACKET = 1024

    private const val DUMMY_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private val MAGIC_DUMMY_BYTE_LEN = MAGIC_DUMMY.toByteArray(Charsets.UTF_8).size
    private val MAX_DUMMY_PAD_BYTES = MAX_SINGLE_BUCKET_RAW_BYTES - MAGIC_DUMMY_BYTE_LEN
    private val secureRandom = SecureRandom()

    data class InnerPayload(
        val isDummy: Boolean,
        val text: String
    )

    enum class Duration(val label: String, val durationMs: Long) {
        MIN_15("15 min", 15 * 60_000L),
        MIN_30("30 min", 30 * 60_000L),
        HOUR_1("1 hr", 60 * 60_000L)
    }

    enum class Pace(
        val label: String,
        val minIntervalMs: Long,
        val maxIntervalMs: Long,
        val approxKbPerHour: Int
    ) {
        FAST_1S("~1s", 800L, 1200L, 3600),
        NORMAL_2S("~2s", 1600L, 2400L, 1800),
        LIGHT_10S("~10s", 8000L, 12000L, 360),
        RANDOM_10_30S("10–30s random", 10_000L, 30_000L, 180)
    }

    /** Wraps a real user message with the inner VGB2 magic header prior to ratchet encryption. */
    fun wrapRealPayload(plaintext: String): String = MAGIC_REAL + plaintext

    /** Wraps a Base64-encoded compressed JPEG with the inner VIMG1 magic header. */
    fun wrapImagePayload(jpegBase64: String): String = MAGIC_IMAGE + jpegBase64

    /** Returns true when a decrypted message payload represents an encrypted image. */
    fun isImagePayload(text: String): Boolean = text.startsWith(MAGIC_IMAGE)

    /** Extracts the Base64 JPEG payload from an encrypted image message, or null if not an image. */
    fun extractImageB64(text: String): String? =
        if (isImagePayload(text)) text.removePrefix(MAGIC_IMAGE) else null

    /** Wraps the sender's display name for silent E2EE profile sync over the existing ratchet. */
    fun wrapProfileNamePayload(displayName: String): String {
        val clean = displayName.replace("\n", " ").replace("\r", " ").trim().take(24)
        return MAGIC_PROFILE + clean
    }

    /** Returns true when a decrypted message is a silent profile-name update control packet. */
    fun isProfileNamePayload(text: String): Boolean = text.startsWith(MAGIC_PROFILE)

    /** Extracts the peer's updated display name, or null if not a profile packet. */
    fun extractProfileName(text: String): String? =
        if (isProfileNamePayload(text)) text.removePrefix(MAGIC_PROFILE).trim().take(24).ifEmpty { null } else null

    /**
     * Produces a dummy cover-traffic payload strictly inside a single 256-byte bucket.
     * Adds random printable ASCII filler up to [MAX_SINGLE_BUCKET_RAW_BYTES] so even the
     * pre-pad length varies realistically while staying indistinguishable on the wire.
     */
    fun wrapDummyPayload(): String {
        val padLen = secureRandom.nextInt(MAX_DUMMY_PAD_BYTES + 1)
        val sb = StringBuilder(MAGIC_DUMMY.length + padLen)
        sb.append(MAGIC_DUMMY)
        for (i in 0 until padLen) {
            sb.append(DUMMY_ALPHABET[secureRandom.nextInt(DUMMY_ALPHABET.length)])
        }
        return sb.toString()
    }

    /**
     * Unwraps a decrypted Double Ratchet payload into dummy vs real.
     * Legacy unwrapped messages without a VGB2 magic prefix remain valid real messages.
     */
    fun unwrapInnerPayload(rawDecrypted: String): InnerPayload = when {
        rawDecrypted.startsWith(MAGIC_DUMMY) -> InnerPayload(isDummy = true, text = "")
        rawDecrypted.startsWith(MAGIC_REAL) -> InnerPayload(
            isDummy = false,
            text = rawDecrypted.removePrefix(MAGIC_REAL)
        )
        else -> InnerPayload(isDummy = false, text = rawDecrypted)
    }

    /**
     * Returns true if the wrapped real message fits inside a single 256-byte ciphertext bucket.
     * False means the message will jump to a 512B+ bucket.
     */
    fun isWithinSingleBucket(plaintext: String): Boolean {
        return wrapRealPayload(plaintext).toByteArray(Charsets.UTF_8).size <= MAX_SINGLE_BUCKET_RAW_BYTES
    }

    /** Draws a CSPRNG jittered delay uniformly in `[pace.minIntervalMs, pace.maxIntervalMs]`. */
    fun nextJitteredDelayMs(pace: Pace): Long {
        val span = pace.maxIntervalMs - pace.minIntervalMs
        if (span <= 0L) return pace.minIntervalMs
        return pace.minIntervalMs + nextNonNegativeLong(span + 1L)
    }

    /** Estimates total wire bytes for a burst using the pace's mean interval (~1 KB/packet). */
    fun estimateBytes(
        duration: Duration,
        pace: Pace,
        bytesPerPacket: Int = DEFAULT_BYTES_PER_PACKET
    ): Long {
        require(bytesPerPacket > 0) { "bytesPerPacket must be positive" }
        val avgIntervalMs = (pace.minIntervalMs + pace.maxIntervalMs) / 2.0
        val packets = (duration.durationMs / avgIntervalMs).toLong()
        return packets * bytesPerPacket.toLong()
    }

    /**
     * Checks whether adding [candidate] alongside [activePaces] stays within
     * [SAFE_BURST_BUDGET_PER_10S] under worst-case (`minIntervalMs`) inclusive 10s windows.
     */
    fun canAddBurst(activePaces: Collection<Pace>, candidate: Pace): Boolean {
        val totalWorstCasePer10s = activePaces.sumOf { kotlin.math.floor(10_000.0 / it.minIntervalMs) + 1.0 } +
            (kotlin.math.floor(10_000.0 / candidate.minIntervalMs) + 1.0)
        return totalWorstCasePer10s <= SAFE_BURST_BUDGET_PER_10S.toDouble()
    }

    /** Unbiased uniform long in `[0, bound)` compatible with Android API 26+. */
    private fun nextNonNegativeLong(bound: Long): Long {
        require(bound > 0L) { "bound must be positive" }
        var bits: Long
        var value: Long
        do {
            bits = secureRandom.nextLong() and Long.MAX_VALUE
            value = bits % bound
        } while (bits - value + (bound - 1L) < 0L)
        return value
    }
}
