package com.example.vanish.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import java.security.MessageDigest

/**
 * Deterministic, ultra-lightweight dark dot-matrix character avatar.
 *
 * Each contact receives a permanent, unique 5x5 horizontally symmetric micro-character
 * (32,768+ possible glyphs) paired with a refined dark tone derived from SHA-256(seed).
 * Zero images, zero network, zero server load.
 */
class ContactGlyphDrawable(seed: String) : Drawable() {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x2EFFFFFF
    }
    private val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val boundsRect = RectF()
    private val cellRect = RectF()

    private val grid = BooleanArray(25)

    init {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(seed.toByteArray(Charsets.UTF_8))

        val paletteIndex = (digest[0].toInt() and 0xFF) % DARK_PALETTES.size
        val (bgColor, fgColor) = DARK_PALETTES[paletteIndex]
        bgPaint.color = bgColor
        cellPaint.color = fgColor

        // Fill left 3 columns deterministically and mirror to right 2 columns
        // so every contact gets an iconic, symmetrical tiny character silhouette.
        var bitIdx = 0
        for (row in 0 until 5) {
            for (col in 0 until 3) {
                val byteVal = digest[1 + (bitIdx / 8)].toInt() and 0xFF
                val isOn = ((byteVal shr (bitIdx % 8)) and 1) == 1
                grid[row * 5 + col] = isOn
                grid[row * 5 + (4 - col)] = isOn
                bitIdx++
            }
        }

        // Ensure eyes / center presence so no character ever looks empty
        val activeCount = grid.count { it }
        if (activeCount < 6) {
            grid[1 * 5 + 1] = true
            grid[1 * 5 + 3] = true
            grid[2 * 5 + 2] = true
            grid[3 * 5 + 1] = true
            grid[3 * 5 + 2] = true
            grid[3 * 5 + 3] = true
        }
    }

    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return

        val strokeW = (w * 0.045f).coerceAtLeast(1f)
        rimPaint.strokeWidth = strokeW

        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val radius = (minOf(w, h) * 0.5f) - strokeW * 0.5f

        boundsRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        canvas.drawOval(boundsRect, bgPaint)
        canvas.drawOval(boundsRect, rimPaint)

        // Draw crisp 5x5 dot-matrix character centered inside the circle
        val glyphArea = radius * 1.12f
        val startX = cx - glyphArea * 0.5f
        val startY = cy - glyphArea * 0.5f
        val slot = glyphArea / 5f
        val dotSize = slot * 0.78f
        val dotOffset = (slot - dotSize) * 0.5f
        val dotRadius = dotSize * 0.34f

        for (row in 0 until 5) {
            for (col in 0 until 5) {
                if (!grid[row * 5 + col]) continue
                val left = startX + col * slot + dotOffset
                val top = startY + row * slot + dotOffset
                cellRect.set(left, top, left + dotSize, top + dotSize)
                canvas.drawRoundRect(cellRect, dotRadius, dotRadius, cellPaint)
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        bgPaint.alpha = alpha
        rimPaint.alpha = (alpha * 0.18f).toInt()
        cellPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        bgPaint.colorFilter = colorFilter
        cellPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        // Refined dark background + soft luminous monochrome/tinted glyph foreground pairs
        private val DARK_PALETTES = arrayOf(
            0xFF1A1E24.toInt() to 0xFFE2E6EC.toInt(), // Obsidian + Silver
            0xFF1B1F33.toInt() to 0xFFCFD8FF.toInt(), // Midnight Indigo + Ice
            0xFF162620.toInt() to 0xFFC7E8D8.toInt(), // Deep Forest + Mint Mist
            0xFF271B2B.toInt() to 0xFFE8D0F0.toInt(), // Smoked Plum + Lilac
            0xFF142529.toInt() to 0xFFC4E6EC.toInt(), // Abyssal Teal + Frost
            0xFF22252A.toInt() to 0xFFD9DCE2.toInt(), // Gunmetal + Ash White
            0xFF271F1A.toInt() to 0xFFECD8C6.toInt(), // Deep Espresso + Sand
            0xFF2B191E.toInt() to 0xFFF0CFD6.toInt()  // Dark Burgundy + Rose Mist
        )
    }
}
