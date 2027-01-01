package com.example.vanish.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import com.example.vanish.R
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Makes messages hard to read from the side and hard to photograph: the text is only a little brighter than its
 * bubble, and lies on a pattern of short strokes that are as thick and as bright as its letters.
 * It is still, so it uses no battery. The pattern is a new one each time.
 */
class ForceRead(context: Context, bubble: Int) {
    /** The colour for the text. */
    val ink = ForceReadColors.towards(bubble, VanishTheme.color(context, R.attr.vanishForceReadColor), ForceReadColors.TEXT)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        val other = ForceReadColors.towards(bubble, WHITE, ForceReadColors.PATTERN)
        shader = BitmapShader(strokes(context.resources.displayMetrics.density, other), Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }

    private fun strokes(density: Float, other: Int): Bitmap {
        val size = (TILE_DP * density).roundToInt()
        val tile = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(tile)
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = STROKE_DP * density }
        repeat(STROKES) {
            // Some strokes have the colour of the text, so it cannot be picked out by its colour either.
            line.color = if (Random.nextInt(STROKES) < INK_STROKES) ink else other
            val x = Random.nextFloat() * size
            val y = Random.nextFloat() * size
            val angle = Math.toRadians(ANGLES.random().toDouble())
            val length = (4f + Random.nextFloat() * 5.3f) * density
            val dx = (cos(angle) * length).toFloat()
            val dy = (sin(angle) * length).toFloat()
            // What leaves the tile on one side comes back on the other, so no seams are seen.
            for (ox in -size..size step size) for (oy in -size..size step size) {
                canvas.drawLine(x + ox, y + oy, x + ox + dx, y + oy + dy, line)
            }
        }
        return tile
    }

    /** The bubble [frame] with the pattern on it, inside its round corners. */
    fun over(frame: Drawable): Drawable = LayerDrawable(arrayOf(frame, Pattern((frame as? GradientDrawable)?.cornerRadii)))

    private inner class Pattern(private val corners: FloatArray?) : Drawable() {
        private val shape = Path()

        override fun onBoundsChange(bounds: android.graphics.Rect) {
            shape.rewind()
            shape.addRoundRect(RectF(bounds), corners ?: FloatArray(8), Path.Direction.CW)
        }

        override fun draw(canvas: Canvas) = canvas.drawPath(shape, paint)
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(filter: ColorFilter?) = Unit

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private companion object {
        const val WHITE = 0xFFFFFFFF.toInt()
        const val TILE_DP = 64f
        const val STROKE_DP = 1.35f // like the letters
        const val STROKES = 230
        const val INK_STROKES = 60
        val ANGLES = listOf(0, 30, 60, 90, 120)
    }
}

/** Picks colours by how much they stand out from their background. 1 is not at all, 21 is black on white. */
object ForceReadColors {
    const val TEXT = 1.75
    const val PATTERN = 1.63

    /** [from] moved towards [goal], and then to white, just until it stands out enough. */
    fun towards(from: Int, goal: Int, contrast: Double): Int {
        for (target in intArrayOf(goal, 0xFFFFFF)) for (percent in 1..100) {
            val color = mix(from, target, percent)
            if (contrast(color, from) >= contrast) return color
        }
        return 0xFFFFFFFF.toInt()
    }

    fun contrast(a: Int, b: Int) = (maxOf(light(a), light(b)) + 0.05) / (minOf(light(a), light(b)) + 0.05)

    private fun mix(from: Int, to: Int, percent: Int): Int {
        fun part(shift: Int): Int {
            val a = from shr shift and 0xFF
            val b = to shr shift and 0xFF
            return (a + (b - a) * percent / 100f).roundToInt() shl shift
        }
        return 0xFF000000.toInt() or part(16) or part(8) or part(0)
    }

    private fun light(color: Int): Double {
        fun part(shift: Int): Double {
            val c = (color shr shift and 0xFF) / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * part(16) + 0.7152 * part(8) + 0.0722 * part(0)
    }
}
