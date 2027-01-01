package com.example.vanish.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

class VerticalVanishSwitch @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val onColor = VanishTheme.color(context, com.example.vanish.R.attr.vanishAccentColor)
    private val offColor = Color.parseColor("#3A3A3C")
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }
    
    var isChecked: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var onCheckedChangeListener: ((Boolean) -> Unit)? = null

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        
        trackPaint.color = if (isChecked) onColor else offColor
        
        // Track
        val trackRect = RectF(0f, 0f, w, h)
        canvas.drawRoundRect(trackRect, w / 2f, w / 2f, trackPaint)
        
        // Thumb
        val thumbW = w * (53f / 92f)
        val thumbH = h * (102f / 241f)
        val marginX = (w - thumbW) / 2f
        
        val padding = h * (41f / 241f) 
        
        // UP = isChecked (true), DOWN = !isChecked (false)
        val thumbTop = if (isChecked) padding else h - thumbH - padding
        
        val thumbRect = RectF(marginX, thumbTop, marginX + thumbW, thumbTop + thumbH)
        canvas.drawRoundRect(thumbRect, thumbW / 2f, thumbW / 2f, thumbPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_UP -> {
                isChecked = !isChecked
                onCheckedChangeListener?.invoke(isChecked)
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
    
    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
    
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        
        val w = if (widthMode == MeasureSpec.EXACTLY) widthSize else (32 * resources.displayMetrics.density).toInt()
        val h = (w * (241f / 92f)).toInt()
        setMeasuredDimension(w, h)
    }
}
