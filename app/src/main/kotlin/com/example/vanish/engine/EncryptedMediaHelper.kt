package com.example.vanish.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.util.Base64
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Helpers for EXIF-free, size-bounded E2EE image sharing over the existing
 * Double Ratchet + XChaCha20-Poly1305 channel (no server changes required).
 *
 * All metadata (EXIF, GPS, camera model, thumbnails) is stripped automatically
 * by decoding into a raw pixel Bitmap and re-encoding as JPEG.
 */
object EncryptedMediaHelper {

    /**
     * Raw JPEG ceiling (46 KiB -> ~61.3 KiB Base64).
     * Strictly under [RatchetPrimitives.MAX_PLAINTEXT_BYTES] (64 KiB, even
     * after VGB2 + VIMG1 inner magic headers) and the 128 KiB relay wire cap.
     */
    const val MAX_IMAGE_RAW_BYTES = 46 * 1024

    /** Maximum width or height after proportional downscaling. */
    const val MAX_DIMENSION_PX = 720

    private val QUALITY_STEPS = intArrayOf(75, 60, 45, 35, 25, 20)
    private val EXTRA_HEADER_BYTES =
        GhostBurstProtocol.MAGIC_IMAGE.toByteArray(Charsets.UTF_8).size + 7 // VGB2 real prefix

    /** Maximum raw input bytes read from a gallery URI to guard against runaway files. */
    private const val MAX_INPUT_READ_BYTES = 25 * 1024 * 1024

    /**
     * Decodes [uri] with OOM-safe subsampling, scales to at most [MAX_DIMENSION_PX],
     * strips all EXIF/GPS/camera metadata by re-encoding to JPEG, and reduces quality
     * (and dimensions if necessary) until the result is `<= MAX_IMAGE_RAW_BYTES`.
     *
     * Reads the URI **once** (with `openFileDescriptor` fallback) so single-use or
     * restricted Android 14/15 content URIs never fail on a second open.
     */
    fun compressAndStripExif(context: Context, uri: Uri): ByteArray {
        val rawBytes = readUriBytesOnce(context, uri)
            ?: throw IllegalArgumentException("Unable to open selected image.")

        var workingBitmap: Bitmap? = null
        try {
            // Prefer ImageDecoder on API 28+ so EXIF orientation, HEIC, and WebP
            // are decoded and auto-rotated natively from the already-read bytes;
            // fall back to BitmapFactory.
            workingBitmap = decodeWithImageDecoderFallback(rawBytes, MAX_DIMENSION_PX)
                ?: decodeBitmapFromBytes(rawBytes, MAX_DIMENSION_PX)
                ?: throw IllegalArgumentException("Unsupported or corrupted image format.")

            // Proportional scale to <= MAX_DIMENSION_PX on the longest edge
            var current = scaleDownIfNeeded(workingBitmap, MAX_DIMENSION_PX)
            if (current !== workingBitmap) {
                workingBitmap.recycle()
                workingBitmap = current
            }

            return compressBitmapUnderCap(current)
        } finally {
            workingBitmap?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    /** Compresses an in-memory [Bitmap] (e.g. annotated doodle photo) under [MAX_IMAGE_RAW_BYTES]. */
    fun compressBitmapUnderCap(source: Bitmap): ByteArray {
        var current = scaleDownIfNeeded(source, MAX_DIMENSION_PX)
        val ownsInitial = current !== source
        try {
            val out = ByteArrayOutputStream()
            var maxDim = max(current.width, current.height)
            while (true) {
                for (quality in QUALITY_STEPS) {
                    out.reset()
                    current.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    if (out.size() <= MAX_IMAGE_RAW_BYTES) {
                        return out.toByteArray()
                    }
                }
                if (maxDim <= 180) {
                    throw IllegalStateException(
                        "Image could not be compressed under ${MAX_IMAGE_RAW_BYTES / 1024} KB."
                    )
                }
                maxDim = (maxDim * 0.75f).roundToInt().coerceAtLeast(180)
                val smaller = scaleDownIfNeeded(current, maxDim)
                if (smaller === current) {
                    throw IllegalStateException(
                        "Image could not be compressed under ${MAX_IMAGE_RAW_BYTES / 1024} KB."
                    )
                }
                if (current !== source && !current.isRecycled) current.recycle()
                current = smaller
            }
        } finally {
            if ((ownsInitial || current !== source) && !current.isRecycled) {
                current.recycle()
            }
        }
    }

    private fun readUriBytesOnce(context: Context, uri: Uri): ByteArray? {
        val resolver = context.contentResolver
        try {
            resolver.openInputStream(uri)?.use { stream ->
                return readBoundedBytes(stream)
            }
        } catch (_: Exception) {
            // Fall through to openFileDescriptor
        }
        try {
            resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { stream ->
                    return readBoundedBytes(stream)
                }
            }
        } catch (_: Exception) {
            // Handled by caller
        }
        return null
    }

    private fun readBoundedBytes(input: java.io.InputStream): ByteArray {
        val buffer = ByteArray(16 * 1024)
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            if (total > MAX_INPUT_READ_BYTES) {
                throw IllegalArgumentException("Selected image is too large (max 25 MB).")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun decodeBitmapFromBytes(rawBytes: ByteArray, maxDim: Int): Bitmap? {
        if (rawBytes.isEmpty()) return null
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = computeInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, maxDim)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
    }

    private fun decodeWithImageDecoderFallback(rawBytes: ByteArray, maxDim: Int): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return try {
            val source = ImageDecoder.createSource(ByteBuffer.wrap(rawBytes))
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val sample = computeInSampleSize(info.size.width, info.size.height, maxDim)
                decoder.setTargetSampleSize(sample)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Vanish only ever sends JPEG. Anything else is refused before Android's decoders see it: booby-trapped
     * WebP and DNG pictures have been used to take over phones through messengers.
     */
    fun isJpeg(raw: ByteArray): Boolean =
        raw.size > 3 && raw[0] == 0xFF.toByte() && raw[1] == 0xD8.toByte() && raw[2] == 0xFF.toByte()

    /** Standard Base64 encoding (pure JVM, API 26+). */
    fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    /** Safe Base64 decode into an in-memory [Bitmap], or `null` if invalid/corrupted. */
    fun decodeImageBytes(base64: String): Bitmap? {
        return try {
            val raw = Base64.getDecoder().decode(base64)
            if (!isJpeg(raw) || raw.size > MAX_IMAGE_RAW_BYTES * 2) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, 2048)
            }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    /**
     * Pure JVM guard verifying that [base64] plus the VIMG1 and VGB2 inner magic headers
     * stays strictly within [RatchetPrimitives.MAX_PLAINTEXT_BYTES] (64 KiB).
     */
    fun isPayloadSizeSafe(base64: String): Boolean {
        val totalUtf8Bytes = base64.length + EXTRA_HEADER_BYTES
        return totalUtf8Bytes <= RatchetPrimitives.MAX_PLAINTEXT_BYTES
    }

    private fun computeInSampleSize(width: Int, height: Int, maxDim: Int): Int {
        var sample = 1
        val longest = max(width, height)
        while (longest / (sample * 2) >= maxDim) {
            sample *= 2
        }
        return sample
    }

    private fun scaleDownIfNeeded(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width
        val h = src.height
        val longest = max(w, h)
        if (longest <= maxDim) return src
        val ratio = maxDim.toFloat() / longest.toFloat()
        val newW = (w * ratio).roundToInt().coerceAtLeast(1)
        val newH = (h * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, newW, newH, true)
    }
}
