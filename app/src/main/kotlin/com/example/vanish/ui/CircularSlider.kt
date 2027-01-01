package com.example.vanish.ui

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.*

/**
 * Professional Circular Slider.
 * Engineered for ultra-smooth 60fps rotation and sub-pixel precision.
 */
class CircularSlider @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var angle = -PI / 2
    private var radius = 0f
    private var centerX = 0f
    private var centerY = 0f

    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#48484A")
        style = Paint.Style.STROKE
        strokeWidth = 14f
        strokeCap = Paint.Cap.ROUND
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        setShadowLayer(15f, 0f, 0f, Color.parseColor("#90000000"))
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 160f
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        alpha = 230
    }

    private var isTracking = false

    var value: Int = 0
        set(v) {
            val clamped = v.coerceIn(0, 100)
            if (field != clamped) {
                field = clamped
                if (!isTracking) {
                    angle = (field / 100.0 * 2 * PI) - PI / 2
                }
                postInvalidateOnAnimation()
            }
        }

    var onValueChanged: ((Int) -> Unit)? = null

    /** Fires once when the finger lifts, with the final value. */
    var onValueCommitted: ((Int) -> Unit)? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        centerX = w / 2f
        centerY = h / 2f
        radius = (minOf(w, h) / 2f) * 0.9f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // Draw ring
        canvas.drawCircle(centerX, centerY, radius, circlePaint)
        canvas.drawCircle(centerX, centerY, radius, borderPaint)

        // Draw center text
        val textY = centerY - (textPaint.descent() + textPaint.ascent()) / 2
        canvas.drawText(value.toString(), centerX, textY, textPaint)

        // Draw selector dot
        val dotRadius = radius * 0.72f
        val dotX = centerX + dotRadius * cos(angle).toFloat()
        val dotY = centerY + dotRadius * sin(angle).toFloat()
        canvas.drawCircle(dotX, dotY, 32f, dotPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                val dx = x - centerX
                val dy = y - centerY
                val dist = sqrt((dx * dx + dy * dy).toDouble())
                
                // Wider hit area for better professional feel
                if (dist < radius + 80) {
                    isTracking = true
                    parent.requestDisallowInterceptTouchEvent(true)
                    updateFromTouch(x, y)
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (isTracking) {
                    updateFromTouch(x, y)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasTracking = isTracking
                isTracking = false
                parent.requestDisallowInterceptTouchEvent(false)
                if (wasTracking) onValueCommitted?.invoke(value)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateFromTouch(x: Float, y: Float) {
        val dx = x - centerX
        val dy = y - centerY
        
        // Use atan2 for stable angle calculation
        val touchAngle = atan2(dy.toDouble(), dx.toDouble())
        angle = touchAngle
        
        // Smooth mapping logic
        var normalizedAngle = touchAngle + PI / 2
        while (normalizedAngle < 0) normalizedAngle += 2 * PI
        while (normalizedAngle >= 2 * PI) normalizedAngle -= 2 * PI
        
        val newValue = ((normalizedAngle / (2 * PI)) * 100).roundToInt().coerceIn(0, 100)
        
        if (newValue != value) {
            value = newValue
            onValueChanged?.invoke(value)
        }
        postInvalidateOnAnimation()
    }
}
