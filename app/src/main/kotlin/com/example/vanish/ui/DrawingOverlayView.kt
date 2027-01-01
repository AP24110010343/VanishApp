package com.example.vanish.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

class DrawingOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    data class Stroke(val path: Path, val paint: Paint)

    private val density = context.resources.displayMetrics.density
    private val strokes = mutableListOf<Stroke>()
    private var currentStroke: Stroke? = null
    private var currentColor: Int = DEFAULT_STROKE_COLOR
    private var drawingEnabled: Boolean = false
    private var lastX = 0f
    private var lastY = 0f

    var onStrokeCountChanged: ((Int) -> Unit)? = null

    fun setStrokeColor(color: Int) {
        currentColor = color
    }

    fun setDrawingEnabled(enabled: Boolean) {
        drawingEnabled = enabled
    }

    fun undo() {
        if (strokes.isNotEmpty()) {
            strokes.removeAt(strokes.lastIndex)
            invalidate()
            onStrokeCountChanged?.invoke(strokes.size)
        }
    }

    fun clear() {
        currentStroke = null
        if (strokes.isNotEmpty()) {
            strokes.clear()
            invalidate()
            onStrokeCountChanged?.invoke(0)
        } else {
            invalidate()
        }
    }

    fun hasStrokes(): Boolean = strokes.isNotEmpty()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (i in strokes.indices) {
            val stroke = strokes[i]
            canvas.drawPath(stroke.path, stroke.paint)
        }
        currentStroke?.let { canvas.drawPath(it.path, it.paint) }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!drawingEnabled) return false

        val x = event.x
        val y = event.y

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val path = Path().apply {
                    moveTo(x, y)
                }
                val paint = createStrokePaint(currentColor)
                currentStroke = Stroke(path, paint)
                lastX = x
                lastY = y
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val stroke = currentStroke ?: return false
                val dx = abs(x - lastX)
                val dy = abs(y - lastY)
                if (dx >= TOUCH_TOLERANCE_PX || dy >= TOUCH_TOLERANCE_PX) {
                    val midX = (lastX + x) * 0.5f
                    val midY = (lastY + y) * 0.5f
                    stroke.path.quadTo(lastX, lastY, midX, midY)
                    lastX = x
                    lastY = y
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val stroke = currentStroke ?: return false
                stroke.path.lineTo(x, y)
                strokes.add(stroke)
                currentStroke = null
                invalidate()
                onStrokeCountChanged?.invoke(strokes.size)
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                currentStroke = null
                invalidate()
                return true
            }
        }
        return false
    }

    private fun createStrokePaint(color: Int): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 5f * density
        isDither = true
    }

    companion object {
        private const val DEFAULT_STROKE_COLOR = 0xFFF5F7FA.toInt()
        private const val TOUCH_TOLERANCE_PX = 2f
    }
}
