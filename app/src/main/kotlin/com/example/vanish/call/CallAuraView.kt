package com.example.vanish.call

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import com.example.vanish.R
import com.example.vanish.ui.VanishTheme
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * The person you are calling: their initial on the app's flower shape, inside rings of dots that show what the
 * call is doing. Waves run outwards while it rings, a light circles while it connects, and it breathes slowly
 * once you are talking.
 */
class CallAuraView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Mode(val cycleMs: Long) { RINGING(1_800L), CONNECTING(1_400L), TALKING(5_000L), STILL(0L) }

    private companion object {
        const val RINGS = 4
        const val PETALS = 8
        const val TWO_PI = (2 * PI).toFloat()
    }

    var initial: String = "V"
        set(value) {
            field = value
            invalidate()
        }

    var mode: Mode = Mode.STILL
        set(value) {
            if (field == value) return
            field = value
            restart()
        }

    private val accent = VanishTheme.color(context, com.google.android.material.R.attr.colorPrimary)
    private val flowerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = VanishTheme.color(context, R.attr.vanishRaisedColor) }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * resources.displayMetrics.density
        color = 0x33FFFFFF
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = VanishTheme.color(context, R.attr.vanishOnSurfaceColor)
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }
    private val flower = Path()
    private var phase = 0f
    private var animator: ValueAnimator? = null

    private fun restart() {
        animator?.cancel()
        animator = null
        if (mode != Mode.STILL && isShown && isAttachedToWindow) {
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = mode.cycleMs
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    phase = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        restart()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    /** Draws nothing, and costs nothing, while hidden or while the screen is off at the ear. */
    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) {
            if (animator == null) restart()
        } else {
            animator?.cancel()
            animator = null
        }
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val half = min(width, height) / 2f
        val breath = if (mode == Mode.TALKING) sin(phase * TWO_PI) * 0.012f else 0f
        val flowerRadius = half * (0.5f + breath)

        for (ring in 0 until RINGS) {
            val radius = half * (0.64f + ring * 0.105f)
            val count = 30 + ring * 6
            for (i in 0 until count) {
                val angle = i * TWO_PI / count + ring * 0.07f
                val glow = glow(ring, angle)
                dotPaint.color = if (glow > 0.45f) accent else Color.WHITE
                val fade = 1f - ring * 0.17f
                dotPaint.alpha = (255 * min(1f, 0.10f * fade + glow * 0.9f * fade)).toInt()
                canvas.drawCircle(
                    cx + cos(angle) * radius,
                    cy + sin(angle) * radius,
                    half * (0.0095f + glow * 0.009f),
                    dotPaint
                )
            }
        }

        buildFlower(cx, cy, flowerRadius)
        canvas.drawPath(flower, flowerPaint)
        canvas.drawPath(flower, edgePaint)

        textPaint.textSize = half * 0.42f
        val baseline = cy - (textPaint.ascent() + textPaint.descent()) / 2f
        canvas.drawText(initial, cx, baseline, textPaint)
    }

    /** Brightness from 0 to 1 of one dot. */
    private fun glow(ring: Int, angle: Float): Float = when (mode) {
        Mode.RINGING -> {
            val distance = phase * (RINGS + 1.5f) - 0.75f - ring
            max(0f, 1f - distance * distance * 1.6f)
        }
        Mode.CONNECTING -> {
            val head = phase * TWO_PI
            val behind = (((head - angle) % TWO_PI) + TWO_PI) % TWO_PI
            (1f - behind / TWO_PI).pow(5) * (1f - ring * 0.2f)
        }
        Mode.TALKING -> 0.10f + 0.10f * sin(phase * TWO_PI - ring * 0.9f)
        Mode.STILL -> 0f
    }.coerceIn(0f, 1f)

    private fun buildFlower(cx: Float, cy: Float, radius: Float) {
        flower.rewind()
        val steps = PETALS * 14
        for (i in 0..steps) {
            val angle = i * TWO_PI / steps
            val r = radius * (0.955f + 0.045f * cos(PETALS * angle))
            val x = cx + cos(angle) * r
            val y = cy + sin(angle) * r
            if (i == 0) flower.moveTo(x, y) else flower.lineTo(x, y)
        }
        flower.close()
    }
}
