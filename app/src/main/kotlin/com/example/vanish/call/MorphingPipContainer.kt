package com.example.vanish.call

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Region
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Shows your own video on top of the call. A tap makes it larger or small again, see [PreviewShape]. While small
 * it can be moved anywhere and then glides to the nearest side. It fills the whole screen itself, but only the
 * video reacts to touches.
 */
class MorphingPipContainer @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val smallWidth = PreviewShape.SMALL_WIDTH_DP * density
    private val smallHeight = PreviewShape.SMALL_HEIGHT_DP * density

    // Seen until the camera delivers its first picture.
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF14161A.toInt() }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x40FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = density
    }
    private val erasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }
    private val outline = Path()
    private val outside = Path().apply { fillType = Path.FillType.EVEN_ODD }

    private var topInset = 0
    private var bottomInset = 0
    private var area = PreviewArea(0f, 0f, 0f, 0f)
    private var shape: PreviewShape? = null

    /** Top left of the small card. */
    private var cardX = 0f
    private var cardY = 0f
    private var wasMoved = false

    private var progress = 0f
    private var isLarge = false
    private val growing = spring(0.72f, 260f, 0.002f) { progress = it }
    private val glidingX = spring(0.8f, 320f, 0.5f) { cardX = it }
    private val glidingY = spring(0.8f, 320f, 0.5f) { cardY = it }

    private var velocity: VelocityTracker? = null
    private var isTracking = false
    private var isDragging = false
    private var downX = 0f
    private var downY = 0f
    private var grabX = 0f
    private var grabY = 0f

    init {
        setWillNotDraw(false)
    }

    private fun spring(damping: Float, stiffness: Float, step: Float, onChange: (Float) -> Unit) =
        SpringAnimation(FloatValueHolder()).apply {
            spring = SpringForce().setDampingRatio(damping).setStiffness(stiffness)
            minimumVisibleChange = step
            addUpdateListener { _, value, _ ->
                onChange(value)
                place()
            }
        }

    /** Starts from [from] with [speed], also when it is still moving, so nothing ever jumps. */
    private fun SpringAnimation.run(from: Float, to: Float, speed: Float = 0f) {
        if (isRunning) cancel()
        setStartValue(from)
        setStartVelocity(speed)
        animateToFinalPosition(to)
    }

    /** Keeps the card clear of the status and navigation bars. */
    fun setInsets(top: Int, bottom: Int) {
        if (topInset == top && bottomInset == bottom) return
        topInset = top
        bottomInset = bottom
        if (width > 0) requestLayout()
    }

    private fun toggleSize() {
        // Grows from where it is going to be, not from the middle of its way there.
        settle()
        isLarge = !isLarge
        val target = if (isLarge) 1f else 0f
        if (ValueAnimator.areAnimatorsEnabled()) {
            growing.run(progress, target)
        } else {
            progress = target
            place()
        }
    }

    /** Sends the card to the nearest side, further along if it was thrown. */
    private fun release(speedX: Float, speedY: Float) {
        val x = cardX + speedX * THROW_S
        val targetX = if (PreviewShape.isRight(x, area, density)) area.right - smallWidth else area.left
        val targetY = (cardY + speedY * THROW_S).coerceIn(area.top, area.bottom - smallHeight)
        if (ValueAnimator.areAnimatorsEnabled()) {
            glidingX.run(cardX, targetX, speedX)
            glidingY.run(cardY, targetY, speedY)
        } else {
            cardX = targetX
            cardY = targetY
            place()
        }
    }

    /** Ends a glide at once at its target. */
    private fun settle() {
        if (glidingX.isRunning) {
            glidingX.cancel()
            cardX = glidingX.spring.finalPosition
        }
        if (glidingY.isRunning) {
            glidingY.cancel()
            cardY = glidingY.spring.finalPosition
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val edge = EDGE_DP * density
        area = PreviewArea(edge, topInset + edge, w - edge, h - bottomInset - CONTROLS_DP * density)
        // The video always has its large size and is only scaled, so growing never restarts or blurs it.
        val childWidth = MeasureSpec.makeMeasureSpec(PreviewShape.largeWidth(area, density).roundToInt().coerceAtLeast(1), MeasureSpec.EXACTLY)
        val childHeight = MeasureSpec.makeMeasureSpec(PreviewShape.largeHeight(area, density).roundToInt().coerceAtLeast(1), MeasureSpec.EXACTLY)
        for (i in 0 until childCount) getChildAt(i).measure(childWidth, childHeight)
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        for (i in 0 until childCount) {
            getChildAt(i).apply {
                layout(0, 0, measuredWidth, measuredHeight)
                pivotX = 0f
                pivotY = 0f
            }
        }
        val isGliding = glidingX.isRunning || glidingY.isRunning
        if (!isDragging && !isGliding) {
            val isRight = !wasMoved || PreviewShape.isRight(cardX, area, density)
            cardX = if (isRight) area.right - smallWidth else area.left
            cardY = if (wasMoved) cardY.coerceIn(area.top, (area.bottom - smallHeight).coerceAtLeast(area.top)) else area.top
        }
        place()
    }

    private fun place() {
        if (width == 0 || height == 0) return
        val now = PreviewShape.at(progress, cardX, cardY, area, density)
        shape = now
        outline.rewind()
        now.curves().forEachIndexed { i, c ->
            if (i == 0) outline.moveTo(c[0], c[1]) else outline.lineTo(c[0], c[1])
            outline.cubicTo(c[2], c[3], c[4], c[5], c[6], c[7])
        }
        outline.close()
        outside.rewind()
        outside.fillType = Path.FillType.EVEN_ODD
        outside.addRect(now.left - 2, now.top - 2, now.right + 2, now.bottom + 2, Path.Direction.CW)
        outside.addPath(outline)

        // Large, one corner is cut away, so the picture moves over a little to keep your face in the middle of the rest.
        val shift = progress.coerceIn(0f, 1f) * 0.07f
        val shiftX = if (PreviewShape.isRight(cardX, area, density)) shift else -shift
        val shiftY = if (PreviewShape.isLow(cardY, area, density)) shift else -shift
        for (i in 0 until childCount) {
            getChildAt(i).apply {
                if (width == 0 || height == 0) return@apply
                val scale = maxOf(now.width / width, now.height / height) * (1 + 2 * shift)
                scaleX = scale
                scaleY = scale
                translationX = now.left + now.width * (0.5f + shiftX) - width * scale / 2
                translationY = now.top + now.height * (0.5f + shiftY) - height * scale / 2
            }
        }
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        val now = shape ?: return
        canvas.drawPath(outline, fillPaint)
        // Cutting the video with a path would leave jagged edges. Rubbing out what is outside of it gives smooth ones.
        val layer = canvas.saveLayer(now.left - 1, now.top - 1, now.right + 1, now.bottom + 1, null)
        super.dispatchDraw(canvas)
        canvas.drawPath(outside, erasePaint)
        canvas.restoreToCount(layer)
        canvas.drawPath(outline, edgePaint)
    }

    private fun isOnVideo(event: MotionEvent): Boolean {
        val region = Region().apply { setPath(outline, Region(Rect(0, 0, width, height))) }
        return region.contains(event.x.toInt(), event.y.toInt())
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean =
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) isOnVideo(ev) else isTracking

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isTracking = isOnVideo(event)
                if (!isTracking) return false
                isDragging = false
                velocity = VelocityTracker.obtain()
                velocity?.addMovement(event)
                downX = event.x
                downY = event.y
            }
            MotionEvent.ACTION_MOVE -> if (isTracking) {
                velocity?.addMovement(event)
                if (!isDragging && !isLarge && hypot(event.x - downX, event.y - downY) > touchSlop) {
                    // Caught on its way, it stays under the finger.
                    glidingX.cancel()
                    glidingY.cancel()
                    isDragging = true
                    wasMoved = true
                    grabX = event.x - cardX
                    grabY = event.y - cardY
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                if (isDragging) {
                    cardX = (event.x - grabX).coerceIn(area.left, area.right - smallWidth)
                    cardY = (event.y - grabY).coerceIn(area.top, area.bottom - smallHeight)
                    place()
                }
            }
            MotionEvent.ACTION_UP -> if (isTracking) {
                isTracking = false
                if (isDragging) {
                    isDragging = false
                    velocity?.apply {
                        addMovement(event)
                        computeCurrentVelocity(1000, MAX_SPEED_DP * density)
                    }
                    release(velocity?.xVelocity ?: 0f, velocity?.yVelocity ?: 0f)
                } else if (hypot(event.x - downX, event.y - downY) <= touchSlop) {
                    performClick()
                }
                endTouch()
            }
            MotionEvent.ACTION_CANCEL -> {
                if (isDragging) {
                    isDragging = false
                    release(0f, 0f)
                }
                isTracking = false
                endTouch()
            }
        }
        return true
    }

    private fun endTouch() {
        velocity?.recycle()
        velocity = null
    }

    override fun performClick(): Boolean {
        super.performClick()
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        toggleSize()
        return true
    }

    override fun onDetachedFromWindow() {
        growing.cancel()
        glidingX.cancel()
        glidingY.cancel()
        endTouch()
        super.onDetachedFromWindow()
    }

    private companion object {
        const val EDGE_DP = 16f
        const val CONTROLS_DP = 116f // the buttons at the bottom and some space above them
        const val THROW_S = 0.12f
        const val MAX_SPEED_DP = 4000f
    }
}
