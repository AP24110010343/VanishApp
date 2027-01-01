package com.example.vanish.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.recyclerview.widget.RecyclerView
import com.example.vanish.R
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Swipe a message to answer or delete it: my own go left to reply and right to delete, received ones the other way.
 *
 * A message being deleted follows the finger exactly and leaves the screen at the speed of the finger
 * ([ChatMessageItemAnimator] flies it out while the others close the gap). The next one can be swiped at once.
 */
class MessageSwipeHelper(
    private val list: RecyclerView,
    private val canSwipe: () -> Boolean,
    private val isFromMe: (position: Int) -> Boolean,
    private val onReply: (position: Int) -> Unit,
    private val onDelete: (position: Int) -> Unit
) : RecyclerView.ItemDecoration(), RecyclerView.OnItemTouchListener {

    /** The place of a row on the list, and how far its message is away from it. */
    private class Row(val left: Float, val right: Float, val centerY: Float, val height: Float, val offset: Float) {
        val width get() = right - left
    }

    /** The red area of a message that has already left. */
    private class Fading(val row: Row, val onRight: Boolean, var alpha: Float = 1f)

    private val density = list.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(list.context).scaledTouchSlop
    private val replyIcon = ContextCompat.getDrawable(list.context, R.drawable.ic_swipe_reply)?.mutate()
    private val deleteIcon = ContextCompat.getDrawable(list.context, R.drawable.ic_swipe_delete)?.mutate()
    private val backdropPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val backdropRect = RectF()
    private var lastTintAlpha = -1
    private var cachedRedTintFilter: PorterDuffColorFilter? = null

    private var touched: View? = null
    private var pointerId = 0
    private var downX = 0f
    private var downY = 0f
    private var isDragging = false
    private var offset = 0f
    private var isReply = false
    private var passedThreshold = false
    private var speedTracker: VelocityTracker? = null
    private val returning = HashMap<View, SpringAnimation>()
    private val fading = ArrayList<Fading>()

    init {
        list.addItemDecoration(this)
        list.addOnItemTouchListener(this)
        list.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) {}
            override fun onChildViewDetachedFromWindow(view: View) {
                val wasTouched = view === touched
                if (wasTouched) forget()
                // The row will be reused for another message, which must not start out of place.
                if (wasTouched || returning.containsKey(view)) stopReturning(view)
            }
        })
    }

    // Touch

    override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                forget()
                pointerId = e.getPointerId(0)
                downX = e.x
                downY = e.y
                touched = if (canSwipe()) rowAt(e.y) else null
                speedTracker = VelocityTracker.obtain().apply { addMovement(e) }
            }
            MotionEvent.ACTION_MOVE -> {
                speedTracker?.addMovement(e)
                val index = e.findPointerIndex(pointerId)
                if (touched == null || index < 0) return false
                val dx = e.getX(index) - downX
                val dy = e.getY(index) - downY
                if (abs(dy) > slop && abs(dy) >= abs(dx)) {
                    touched = null // scrolling
                } else if (abs(dx) > slop && canSwipe()) {
                    startDragging()
                    dragTo(dx)
                    return isDragging
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> forget()
        }
        return false
    }

    override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
        if (!isDragging) return
        speedTracker?.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val index = e.findPointerIndex(pointerId)
                if (index >= 0) dragTo(e.getX(index) - downX)
            }
            MotionEvent.ACTION_POINTER_UP -> if (e.getPointerId(e.actionIndex) == pointerId) letGo()
            MotionEvent.ACTION_UP -> letGo()
            MotionEvent.ACTION_CANCEL -> cancelDrag()
        }
    }

    override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {}

    /** Searched by height only, so a swipe may also start beside a short message. */
    private fun rowAt(y: Float): View? = (list.childCount - 1 downTo 0).map { list.getChildAt(it) }.firstOrNull {
        y >= it.top + it.translationY && y < it.bottom + it.translationY &&
            list.getChildAdapterPosition(it) != RecyclerView.NO_POSITION
    }

    private fun startDragging() {
        val view = touched ?: return
        stopReturning(view)
        isDragging = true
        passedThreshold = false
        list.parent?.requestDisallowInterceptTouchEvent(true)
    }

    private fun dragTo(dx: Float) {
        val view = touched ?: return
        val position = list.getChildAdapterPosition(view)
        if (position == RecyclerView.NO_POSITION) return cancelDrag() // deleted or vanished under the finger
        offset = sign(dx) * (abs(dx) - slop).coerceAtLeast(0f)
        isReply = isFromMe(position) == (offset < 0f)
        view.translationX = if (isReply) SwipeRules.replyOffset(offset / density) * density else offset

        val progress = progress(view)
        if (progress >= 1f && !passedThreshold) {
            passedThreshold = true
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        } else if (progress < THRESHOLD_RESET_HYSTERESIS) {
            passedThreshold = false
        }
        val bubble = bubbleOf(view)
        if (isReply) clearBubbleTint(bubble) else applyDeleteBubbleTint(bubble, progress)
        list.invalidate()
    }

    private fun letGo() {
        val view = touched ?: return forget()
        val speed = speedTracker?.run {
            computeCurrentVelocity(1000)
            getXVelocity(pointerId)
        } ?: 0f
        val position = list.getChildAdapterPosition(view)
        val counts = position != RecyclerView.NO_POSITION &&
            SwipeRules.counts(offset / density, speed / density, view.width / density)
        val wasReply = isReply
        val hadHaptic = passedThreshold
        forget()
        if (counts && !hadHaptic) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        if (counts && !wasReply) {
            fadeRedArea(view)
            val distance = (view.width - abs(view.translationX)).coerceAtLeast(0f)
            view.setTag(
                R.id.message_fly_out,
                FlyOut(sign(view.translationX) * view.width, SwipeRules.flyMs(distance / density, speed / density))
            )
            onDelete(position)
        } else {
            returnToPlace(view, if (wasReply) 0f else speed)
            if (counts) onReply(position)
        }
    }

    private fun cancelDrag() {
        val view = touched
        forget()
        if (view != null) returnToPlace(view, 0f)
    }

    private fun forget() {
        touched = null
        isDragging = false
        speedTracker?.recycle()
        speedTracker = null
    }

    private fun returnToPlace(view: View, speed: Float) {
        stopReturning(view, reset = false)
        returning[view] = SpringAnimation(view, DynamicAnimation.TRANSLATION_X, 0f).apply {
            spring.stiffness = SpringForce.STIFFNESS_MEDIUM
            spring.dampingRatio = 0.78f
            setStartVelocity(speed)
            addUpdateListener { _, _, _ -> list.invalidate() }
            addEndListener { animation, _, _, _ ->
                if (returning[view] === animation) {
                    returning.remove(view)
                    view.translationX = 0f
                    list.invalidate()
                }
            }
            start()
        }
        clearBubbleTint(bubbleOf(view))
    }

    private fun stopReturning(view: View, reset: Boolean = true) {
        returning.remove(view)?.cancel()
        if (reset) {
            view.translationX = 0f
            clearBubbleTint(bubbleOf(view))
        }
    }

    private fun fadeRedArea(view: View) {
        val area = Fading(rowOf(view), onRight = view.translationX < 0f)
        fading.add(area)
        ValueAnimator.ofFloat(1f, 0f).apply {
            duration = RED_FADE_MS
            addUpdateListener {
                area.alpha = it.animatedValue as Float
                list.invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    fading.remove(area)
                    list.invalidate()
                }
            })
            start()
        }
    }

    // Drawing

    override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        fading.forEach { drawDeletePillAndIcon(c, it.row, it.alpha, it.onRight, 1f, density) }
        val view = touched
        if (isDragging && view != null && offset != 0f) drawBehind(c, view, isReply, progress(view))
        for (other in returning.keys) {
            val position = list.getChildAdapterPosition(other)
            if (position == RecyclerView.NO_POSITION || abs(other.translationX) < 1f) continue
            val goingLeft = other.translationX < 0f
            val full = if (isFromMe(position) == goingLeft) REPLY_FULL_DP * density else other.width * SwipeRules.THRESHOLD
            drawBehind(c, other, isFromMe(position) == goingLeft, (abs(other.translationX) / full).coerceAtMost(1f))
        }
    }

    private fun drawBehind(c: Canvas, view: View, reply: Boolean, progress: Float) {
        val onRight = view.translationX < 0f
        if (reply) drawReplyPillAndIcon(c, rowOf(view), onRight, progress, density)
        else drawDeletePillAndIcon(c, rowOf(view), 1f, onRight, progress, density)
    }

    private fun rowOf(view: View) = Row(
        view.left.toFloat(), view.right.toFloat(),
        view.top + view.translationY + view.height * 0.5f, view.height.toFloat(), view.translationX
    )

    private fun progress(view: View) =
        (abs(offset) / (view.width * SwipeRules.THRESHOLD).coerceAtLeast(1f)).coerceIn(0f, 1f)

    private fun bubbleOf(view: View): View? = view.findViewById(R.id.bubble_container)

    private fun drawReplyPillAndIcon(
        c: Canvas,
        row: Row,
        onRightSide: Boolean,
        progress: Float,
        density: Float
    ) {
        val pillSize = PILL_HEIGHT_DP * density
        val pillWidth = pillSize + (progress * 8f * density)
        val margin = SIDE_MARGIN_DP * density
        val centerY = row.centerY

        val left: Float
        val right: Float
        if (onRightSide) {
            right = row.right - margin
            left = right - pillWidth
        } else {
            left = row.left + margin
            right = left + pillWidth
        }

        backdropRect.set(left, centerY - pillSize * 0.5f, right, centerY + pillSize * 0.5f)
        val pillAlpha = (progress * 230f).roundToInt().coerceIn(0, 230)
        backdropPaint.color = ColorUtils.setAlphaComponent(REPLY_PILL_COLOR, pillAlpha)
        val cornerRadius = pillSize * 0.5f
        c.drawRoundRect(backdropRect, cornerRadius, cornerRadius, backdropPaint)

        val icon = replyIcon ?: return
        val iconScale = 0.5f + 0.5f * progress
        val iconSize = (ICON_SIZE_DP * density * iconScale).roundToInt().coerceAtLeast(1)
        val cx = backdropRect.centerX().roundToInt()
        val cy = backdropRect.centerY().roundToInt()
        icon.setBounds(
            cx - iconSize / 2,
            cy - iconSize / 2,
            cx + iconSize / 2,
            cy + iconSize / 2
        )
        icon.alpha = ((0.35f + 0.65f * progress) * 255f).roundToInt().coerceIn(0, 255)
        icon.draw(c)
    }

    private fun drawDeletePillAndIcon(
        c: Canvas,
        row: Row,
        fade: Float,
        onRightSide: Boolean,
        progress: Float,
        density: Float
    ) {
        val margin = SIDE_MARGIN_DP * density
        val verticalInset = 4f * density
        val maxPillHeight = MAX_DELETE_PILL_HEIGHT_DP * density
        val rawHeight = (row.height - verticalInset * 2f).coerceAtLeast(PILL_HEIGHT_DP * density)
        val pillHeight = rawHeight.coerceAtMost(maxPillHeight)
        val centerY = row.centerY
        val top = centerY - pillHeight * 0.5f
        val bottom = centerY + pillHeight * 0.5f
        val minPillWidth = pillHeight
        val revealedWidth = (abs(row.offset) - margin).coerceAtMost(row.width - margin * 2f)

        val left: Float
        val right: Float
        if (onRightSide) {
            right = row.right - margin
            left = (right - revealedWidth).coerceAtMost(right - minPillWidth * 0.65f)
        } else {
            left = row.left + margin
            right = (left + revealedWidth).coerceAtLeast(left + minPillWidth * 0.65f)
        }

        backdropRect.set(left, top, right, bottom)
        val alphaFraction = DELETE_MIN_ALPHA + (DELETE_MAX_ALPHA - DELETE_MIN_ALPHA) * progress
        val pillAlpha = (alphaFraction * fade * 255f).roundToInt().coerceIn(0, 255)
        backdropPaint.color = ColorUtils.setAlphaComponent(DELETE_PILL_COLOR, pillAlpha)
        val cornerRadius = (backdropRect.height() * 0.5f).coerceAtMost(20f * density)
        c.drawRoundRect(backdropRect, cornerRadius, cornerRadius, backdropPaint)

        val icon = deleteIcon ?: return
        // Smooth scale-in with a subtle spring pop near/at the threshold.
        val iconScale = when {
            progress < 0.8f -> 0.55f + (progress / 0.8f) * 0.45f
            progress < 0.94f -> 1.0f + ((progress - 0.8f) / 0.14f) * 0.16f
            else -> 1.16f - ((progress - 0.94f) / 0.06f) * 0.10f
        }
        val iconSize = (ICON_SIZE_DP * density * iconScale).roundToInt().coerceAtLeast(1)
        val iconInset = 18f * density
        val cx = if (onRightSide) {
            (right - iconInset).roundToInt()
        } else {
            (left + iconInset).roundToInt()
        }
        val cy = backdropRect.centerY().roundToInt()
        icon.setBounds(
            cx - iconSize / 2,
            cy - iconSize / 2,
            cx + iconSize / 2,
            cy + iconSize / 2
        )
        icon.alpha = ((0.35f + 0.65f * progress) * fade * 255f).roundToInt().coerceIn(0, 255)
        icon.draw(c)
    }

    private fun applyDeleteBubbleTint(bubbleView: View?, progress: Float) {
        val bg = bubbleView?.background ?: return
        if (progress <= 0.25f) {
            clearBubbleTint(bubbleView)
            return
        }
        val tintFraction = ((progress - 0.25f) / 0.75f).coerceIn(0f, 1f)
        val tintAlpha = (tintFraction * MAX_BUBBLE_TINT_ALPHA).roundToInt().coerceIn(0, 255)
        if (tintAlpha != lastTintAlpha || cachedRedTintFilter == null) {
            lastTintAlpha = tintAlpha
            cachedRedTintFilter = PorterDuffColorFilter(
                ColorUtils.setAlphaComponent(DELETE_BUBBLE_TINT_COLOR, tintAlpha),
                PorterDuff.Mode.SRC_ATOP
            )
        }
        bg.mutate().colorFilter = cachedRedTintFilter
    }

    private fun clearBubbleTint(bubbleView: View?) {
        bubbleView?.background?.colorFilter = null
    }

    /** Where a deleted message flies to, and how long it takes. */
    class FlyOut(val toX: Float, val durationMs: Long)

    private companion object {
        const val THRESHOLD_RESET_HYSTERESIS = 0.85f
        const val REPLY_FULL_DP = 48f
        const val RED_FADE_MS = 180L
        const val PILL_HEIGHT_DP = 38f
        const val MAX_DELETE_PILL_HEIGHT_DP = 52f
        const val ICON_SIZE_DP = 20f
        const val SIDE_MARGIN_DP = 10f

        const val REPLY_PILL_COLOR = 0xFF2C2C2E.toInt()
        const val DELETE_PILL_COLOR = 0xFFB3363A.toInt()
        const val DELETE_BUBBLE_TINT_COLOR = 0xFFB3363A.toInt()

        const val DELETE_MIN_ALPHA = 0.15f
        const val DELETE_MAX_ALPHA = 0.95f
        const val MAX_BUBBLE_TINT_ALPHA = 140f // ~55% red blend at full drag
    }
}
