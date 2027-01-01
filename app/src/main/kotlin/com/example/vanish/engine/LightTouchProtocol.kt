package com.example.vanish.engine

import com.example.vanish.engine.RatchetPrimitives.compareUnsigned
import com.example.vanish.engine.RatchetPrimitives.hkdfSha256
import com.example.vanish.engine.RatchetPrimitives.sha256
import com.example.vanish.engine.RatchetPrimitives.wipe
import java.nio.ByteBuffer
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure-Kotlin Optical Handshake Protocol for "Light Touch" (head-to-tail duplex).
 *
 * Physical geometry:
 *   Phone 2 (screen down): [ Green light ]       [ Selfie camera ]
 *                              |                       ^
 *                              v                       |
 *   Phone 1 (screen up):   [ Selfie camera ]     [ Green light ]
 *
 * Features:
 * - Two modulation modes:
 *     1. FIVE_LEVEL_GRAY (4 data levels + black idle = 2 bits/symbol, ~7-9s at 20 fps)
 *     2. TWO_LEVEL_MANCHESTER (fallback on/off Manchester, ~18-24s, ultra-resilient)
 * - Adaptive calibration preamble so different phone screens/cameras auto-learn black & max levels.
 * - Slip / light-loss detector: aborts cleanly on excessive drift so both phones restart safely.
 * - CRC-16/CCITT integrity check on every optical frame.
 * - Canonical key commitment binding both phones' X25519 + Ed25519 public keys (stops MITM).
 * - HKDF-SHA256 root key combiner: X25519_DH || secretA || secretB -> FINAL ROOT KEY.
 */
object LightTouchProtocol {

    const val PROTOCOL_VERSION: Byte = 0x02
    const val SECRET_BYTES = 16       // 128-bit physical fresh nonce per phone
    const val KEY_COMMIT_BYTES = 8    // 64-bit truncated SHA-256 key commitment
    const val FRAME_BYTES = 1 + 1 + 1 + SECRET_BYTES + KEY_COMMIT_BYTES + 2 // 29 bytes total
    const val DEFAULT_DARK_THRESHOLD = 0.28f
    const val DEFAULT_MIN_CONTRAST = 0.20f

    /**
     * Maps a discrete optical level (0..maxLevel) to a perceptual gamma-precompensated
     * green channel value (0..255) so steps remain well-separated on IPS LCD panels.
     * For 5-level mode (maxLevel = 4), this produces [0, 136, 186, 224, 255].
     */
    fun levelToGreen(level: Int, maxLevel: Int): Int {
        if (maxLevel <= 0) return 0
        val clamped = level.coerceIn(0, maxLevel)
        if (clamped == 0) return 0
        if (clamped == maxLevel) return 255
        return (clamped.toDouble() / maxLevel.toDouble())
            .pow(1.0 / 2.2)
            .times(255.0)
            .roundToInt()
            .coerceIn(0, 255)
    }

    // Calibration preamble: BLACK, MAX, BLACK, MAX, MID-CHECK (for 5-level), BLACK, START_MAX
    private val PREAMBLE_5_LEVEL = listOf(0, 4, 0, 4, 0, 4, 2, 0, 4)
    private val PREAMBLE_2_LEVEL = listOf(0, 1, 0, 1, 0, 1, 0, 1, 1)

    // Gray code mapping for 2-bit symbols onto optical levels 1..4
    // Adjacent brightness mistakes only flip 1 bit.
    private val BITS_TO_LEVEL_5 = intArrayOf(1, 2, 4, 3) // 00->1, 01->2, 10->4, 11->3
    private val LEVEL_5_TO_BITS = intArrayOf(-1, 0, 1, 3, 2)

    enum class Mode(val id: Byte, val maxLevel: Int, val estimatedDurationSec: Int) {
        FIVE_LEVEL_GRAY(0x05, 4, 8),
        TWO_LEVEL_MANCHESTER(0x02, 1, 22)
    }

    data class DecodedFrame(
        val secret: ByteArray,
        val keyCommitTrunc: ByteArray,
        val mode: Mode
    )

    sealed class DecodeEvent {
        object WaitingForDark : DecodeEvent()
        object Calibrating : DecodeEvent()
        data class Progress(val fraction: Float) : DecodeEvent()
        data class Success(val frame: DecodedFrame) : DecodeEvent()
        data class Restart(val reason: String) : DecodeEvent()
    }

    /**
     * Generates a canonical 8-byte commitment over BOTH phones' identity keys.
     * Order-independent so both phones compute the exact same commitment.
     */
    fun computeKeyCommit(
        xPubA: ByteArray,
        edPubA: ByteArray,
        xPubB: ByteArray,
        edPubB: ByteArray
    ): ByteArray {
        require(xPubA.size == 32 && edPubA.size == 32 && xPubB.size == 32 && edPubB.size == 32) {
            "Light Touch identity keys must be 32 bytes"
        }
        val partyA = xPubA + edPubA
        val partyB = xPubB + edPubB
        val (first, second) = if (compareUnsigned(partyA, partyB) <= 0) partyA to partyB else partyB to partyA
        val material = "VANISH-LT-COMMIT-V2".toByteArray(Charsets.UTF_8) + first + second
        return sha256(material).copyOfRange(0, KEY_COMMIT_BYTES)
    }

    /**
     * Verifies received peer commitment matches expected commitment in constant time.
     */
    fun verifyKeyCommit(expectedCommit: ByteArray, receivedCommit: ByteArray): Boolean {
        return RatchetPrimitives.constantTimeEquals(expectedCommit, receivedCommit)
    }

    /**
     * Combines X25519 ECDH shared secret with BOTH phones' freshly exchanged Light Touch secrets.
     * Output: 32-byte final root key for the Double Ratchet session.
     */
    fun deriveLightTouchRootKey(
        x25519DhSecret: ByteArray,
        mySecret: ByteArray,
        peerSecret: ByteArray,
        myEd25519Pub: ByteArray,
        peerEd25519Pub: ByteArray
    ): ByteArray {
        require(x25519DhSecret.size == 32) { "X25519 DH secret must be 32 bytes" }
        require(mySecret.size == SECRET_BYTES && peerSecret.size == SECRET_BYTES) {
            "Light Touch secrets must be $SECRET_BYTES bytes"
        }
        val iAmFirst = compareUnsigned(myEd25519Pub, peerEd25519Pub) <= 0
        val salt = ByteArray(SECRET_BYTES * 2)
        if (iAmFirst) {
            System.arraycopy(mySecret, 0, salt, 0, SECRET_BYTES)
            System.arraycopy(peerSecret, 0, salt, SECRET_BYTES, SECRET_BYTES)
        } else {
            System.arraycopy(peerSecret, 0, salt, 0, SECRET_BYTES)
            System.arraycopy(mySecret, 0, salt, SECRET_BYTES, SECRET_BYTES)
        }
        return try {
            hkdfSha256(
                ikm = x25519DhSecret,
                salt = salt,
                info = RatchetPrimitives.INFO_LIGHT_TOUCH,
                outputLength = 32
            )
        } finally {
            salt.wipe()
        }
    }

    /**
     * Encodes a complete optical frame (preamble + payload + CRC-16) into discrete brightness levels.
     * Normalize each level to screen brightness via `level.toFloat() / mode.maxLevel`.
     */
    fun encodeFrame(
        secret: ByteArray,
        keyCommitTrunc: ByteArray,
        mode: Mode = Mode.FIVE_LEVEL_GRAY
    ): List<Int> {
        require(secret.size == SECRET_BYTES) { "Secret must be $SECRET_BYTES bytes" }
        require(keyCommitTrunc.size == KEY_COMMIT_BYTES) { "Key commit must be $KEY_COMMIT_BYTES bytes" }

        val payloadWithoutCrc = ByteBuffer.allocate(FRAME_BYTES - 2).apply {
            put(PROTOCOL_VERSION)
            put(mode.id)
            put(SECRET_BYTES.toByte())
            put(secret)
            put(keyCommitTrunc)
        }.array()

        val crc = crc16Ccitt(payloadWithoutCrc)
        val frameBytes = ByteBuffer.allocate(FRAME_BYTES).apply {
            put(payloadWithoutCrc)
            putShort(crc.toShort())
        }.array()

        return when (mode) {
            Mode.FIVE_LEVEL_GRAY -> {
                val symbols = ArrayList<Int>(PREAMBLE_5_LEVEL.size + frameBytes.size * 4)
                symbols.addAll(PREAMBLE_5_LEVEL)
                for (b in frameBytes) {
                    val v = b.toInt() and 0xFF
                    symbols.add(BITS_TO_LEVEL_5[(v ushr 6) and 0x03])
                    symbols.add(BITS_TO_LEVEL_5[(v ushr 4) and 0x03])
                    symbols.add(BITS_TO_LEVEL_5[(v ushr 2) and 0x03])
                    symbols.add(BITS_TO_LEVEL_5[v and 0x03])
                }
                symbols
            }
            Mode.TWO_LEVEL_MANCHESTER -> {
                val symbols = ArrayList<Int>(PREAMBLE_2_LEVEL.size + frameBytes.size * 16)
                symbols.addAll(PREAMBLE_2_LEVEL)
                for (b in frameBytes) {
                    val v = b.toInt() and 0xFF
                    for (shift in 7 downTo 0) {
                        val bit = (v ushr shift) and 0x01
                        // Manchester: bit 1 -> (1, 0), bit 0 -> (0, 1)
                        if (bit == 1) {
                            symbols.add(1)
                            symbols.add(0)
                        } else {
                            symbols.add(0)
                            symbols.add(1)
                        }
                    }
                }
                symbols
            }
        }
    }

    fun decodeFrameSymbols(rawSymbols: List<Int>, mode: Mode): DecodedFrame {
        val frameBytes = when (mode) {
            Mode.FIVE_LEVEL_GRAY -> {
                val expected = FRAME_BYTES * 4
                if (rawSymbols.size != expected) {
                    throw LightTouchException("Expected $expected 5-level symbols, got ${rawSymbols.size}")
                }
                ByteArray(FRAME_BYTES) { i ->
                    val s0 = LEVEL_5_TO_BITS.getOrElse(rawSymbols[i * 4]) { -1 }
                    val s1 = LEVEL_5_TO_BITS.getOrElse(rawSymbols[i * 4 + 1]) { -1 }
                    val s2 = LEVEL_5_TO_BITS.getOrElse(rawSymbols[i * 4 + 2]) { -1 }
                    val s3 = LEVEL_5_TO_BITS.getOrElse(rawSymbols[i * 4 + 3]) { -1 }
                    if (s0 < 0 || s1 < 0 || s2 < 0 || s3 < 0) {
                        throw LightTouchException("Illegal 5-level symbol (dark/slip detected at byte $i)")
                    }
                    ((s0 shl 6) or (s1 shl 4) or (s2 shl 2) or s3).toByte()
                }
            }
            Mode.TWO_LEVEL_MANCHESTER -> {
                val expected = FRAME_BYTES * 16
                if (rawSymbols.size != expected) {
                    throw LightTouchException("Expected $expected Manchester chips, got ${rawSymbols.size}")
                }
                ByteArray(FRAME_BYTES) { i ->
                    var value = 0
                    for (bitIdx in 0 until 8) {
                        val c0 = rawSymbols[i * 16 + bitIdx * 2]
                        val c1 = rawSymbols[i * 16 + bitIdx * 2 + 1]
                        val bit = when {
                            c0 == 1 && c1 == 0 -> 1
                            c0 == 0 && c1 == 1 -> 0
                            else -> throw LightTouchException("Manchester violation at byte $i bit $bitIdx")
                        }
                        value = (value shl 1) or bit
                    }
                    value.toByte()
                }
            }
        }

        val payloadWithoutCrc = frameBytes.copyOfRange(0, FRAME_BYTES - 2)
        val expectedCrc = crc16Ccitt(payloadWithoutCrc)
        val receivedCrc = ByteBuffer.wrap(frameBytes, FRAME_BYTES - 2, 2).short.toInt() and 0xFFFF
        if (expectedCrc != receivedCrc) {
            throw LightTouchException("CRC mismatch (expected=0x${expectedCrc.toString(16)}, got=0x${receivedCrc.toString(16)})")
        }

        val version = frameBytes[0]
        val modeId = frameBytes[1]
        val secretLen = frameBytes[2].toInt() and 0xFF
        if (version != PROTOCOL_VERSION || modeId != mode.id || secretLen != SECRET_BYTES) {
            throw LightTouchException("Invalid frame header (v=$version, mode=$modeId, len=$secretLen)")
        }

        val secret = frameBytes.copyOfRange(3, 3 + SECRET_BYTES)
        val commit = frameBytes.copyOfRange(3 + SECRET_BYTES, 3 + SECRET_BYTES + KEY_COMMIT_BYTES)
        return DecodedFrame(secret, commit, mode)
    }

    /**
     * Streaming luminance decoder with automatic dark-detection, calibration preamble
     * learning, slip detection, and CRC verification.
     */
    class FrameDecoder(
        private val mode: Mode = Mode.TWO_LEVEL_MANCHESTER,
        private val darkThreshold: Float = DEFAULT_DARK_THRESHOLD,
        private val minContrast: Float = DEFAULT_MIN_CONTRAST
    ) {
        private val preamble = if (mode == Mode.FIVE_LEVEL_GRAY) PREAMBLE_5_LEVEL else PREAMBLE_2_LEVEL
        private val dataSymbolCount = if (mode == Mode.FIVE_LEVEL_GRAY) FRAME_BYTES * 4 else FRAME_BYTES * 16

        private var state = State.WAIT_DARK
        private var preambleSamples = mutableListOf<Float>()
        private var dataSymbols = mutableListOf<Int>()
        private var blackLevel = 0f
        private var maxLevel = 1f
        private var gamma = 1f

        private enum class State { WAIT_DARK, CALIBRATING, RECEIVING }

        fun reset() {
            state = State.WAIT_DARK
            preambleSamples.clear()
            dataSymbols.clear()
            gamma = 1f
        }

        fun onLuminanceSample(rawLuminance: Float): DecodeEvent {
            val lum = rawLuminance.coerceIn(0f, 1f)
            return when (state) {
                State.WAIT_DARK -> {
                    if (lum <= darkThreshold) {
                        state = State.CALIBRATING
                        preambleSamples.clear()
                        preambleSamples.add(lum)
                        DecodeEvent.Calibrating
                    } else {
                        DecodeEvent.WaitingForDark
                    }
                }
                State.CALIBRATING -> {
                    preambleSamples.add(lum)
                    if (preambleSamples.size < preamble.size) {
                        DecodeEvent.Calibrating
                    } else {
                        // Learn black floor and bright ceiling from preamble positions
                        val blacks = preamble.indices.filter { preamble[it] == 0 }.map { preambleSamples[it] }
                        val maxs = preamble.indices.filter { preamble[it] == mode.maxLevel }.map { preambleSamples[it] }
                        blackLevel = blacks.average().toFloat()
                        maxLevel = maxs.average().toFloat()
                        val contrast = maxLevel - blackLevel
                        if (contrast < minContrast) {
                            reset()
                            return DecodeEvent.Restart("Low optical contrast (${"%.2f".format(contrast)}) — press screens closer")
                        }
                        // Require explicit alternating preamble contrast (0 -> max -> 0 -> max)
                        // before accepting entry into RECEIVING.
                        val midpoint = blackLevel + contrast * 0.5f
                        val hasAlternatingSync = preambleSamples.size >= 4 &&
                            preambleSamples[0] < midpoint &&
                            preambleSamples[1] >= midpoint &&
                            preambleSamples[2] < midpoint &&
                            preambleSamples[3] >= midpoint
                        if (!hasAlternatingSync || blacks.any { it >= midpoint } || maxs.any { it < midpoint }) {
                            reset()
                            return DecodeEvent.Restart("Preamble alignment mismatch")
                        }
                        // For 5-level mode, verify mid-level (2) sample sits between black and max and calibrate gamma
                        if (mode == Mode.FIVE_LEVEL_GRAY) {
                            val mids = preamble.indices.filter { preamble[it] == 2 }.map { preambleSamples[it] }
                            if (mids.isEmpty()) {
                                reset()
                                return DecodeEvent.Restart("Missing mid-level calibration sample")
                            }
                            val midAvg = mids.average().toFloat()
                            val midNorm = (midAvg - blackLevel) / contrast
                            if (midNorm <= 0.15f || midNorm >= 0.85f) {
                                reset()
                                return DecodeEvent.Restart("Mid-level calibration out of range")
                            }
                            gamma = (ln(0.5) / ln(midNorm.toDouble())).toFloat().coerceIn(0.4f, 2.5f)
                        } else {
                            gamma = 1f
                        }
                        dataSymbols.clear()
                        state = State.RECEIVING
                        DecodeEvent.Progress(0f)
                    }
                }
                State.RECEIVING -> {
                    val linear = ((lum - blackLevel) / (maxLevel - blackLevel)).coerceIn(0f, 1.25f)
                    val normalized = if (mode == Mode.FIVE_LEVEL_GRAY && linear > 0f && gamma != 1f) {
                        linear.pow(gamma).coerceIn(0f, 1.25f)
                    } else {
                        linear
                    }
                    val quantized = quantize(normalized)

                    // In 5-level mode, data symbols are strictly 1..4; abort immediately on first 0 (slip/light loss)
                    if (mode == Mode.FIVE_LEVEL_GRAY && quantized == 0) {
                        reset()
                        return DecodeEvent.Restart("Light lost (phones slipped)")
                    }

                    dataSymbols.add(quantized)

                    // In 2-level Manchester mode, abort immediately on first illegal chip pair (0,0) or (1,1)
                    if (mode == Mode.TWO_LEVEL_MANCHESTER && dataSymbols.size % 2 == 0) {
                        val c0 = dataSymbols[dataSymbols.size - 2]
                        val c1 = dataSymbols[dataSymbols.size - 1]
                        if (c0 == c1) {
                            reset()
                            return DecodeEvent.Restart("Manchester violation (sync lost)")
                        }
                    }

                    if (dataSymbols.size < dataSymbolCount) {
                        DecodeEvent.Progress(dataSymbols.size.toFloat() / dataSymbolCount)
                    } else {
                        return try {
                            val decoded = decodeFrameSymbols(dataSymbols, mode)
                            reset()
                            DecodeEvent.Success(decoded)
                        } catch (e: LightTouchException) {
                            reset()
                            DecodeEvent.Restart(e.message ?: "Frame error")
                        }
                    }
                }
            }
        }

        private fun quantize(normalized: Float): Int {
            return when (mode) {
                Mode.TWO_LEVEL_MANCHESTER -> if (normalized >= 0.5f) 1 else 0
                Mode.FIVE_LEVEL_GRAY -> when {
                    normalized < 0.125f -> 0
                    normalized < 0.375f -> 1
                    normalized < 0.625f -> 2
                    normalized < 0.875f -> 3
                    else -> 4
                }
            }
        }
    }

    /** Standard CRC-16/CCITT (poly 0x1021, init 0xFFFF). */
    fun crc16Ccitt(data: ByteArray): Int {
        var crc = 0xFFFF
        for (b in data) {
            crc = crc xor ((b.toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) ((crc shl 1) xor 0x1021) and 0xFFFF else (crc shl 1) and 0xFFFF
            }
        }
        return crc
    }
}
