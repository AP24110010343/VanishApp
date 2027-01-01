package com.example.vanish.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import com.example.vanish.ChatFilter
import kotlin.math.abs

/**
 * The middle of the main page's top bar: a stack of pages that slide up and down under the finger.
 * The first page is the view given in the layout (the server bars), the others show the name of a chat list.
 */
class HeaderStackView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    /** Called as soon as a swipe is decided, so the list changes while the page slides in. */
    var onPageChanged: ((ChatFilter) -> Unit)? = null

    private val names = mutableMapOf<ChatFilter, TextView>()
    private var pages = listOf(ChatFilter.TITLE)
    private var page = 0
    /** How far the current page is from its place, in page heights. */
    private var offset = 0f

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var velocity: VelocityTracker? = null
    private var settling: ValueAnimator? = null
    private var downX = 0f
    private var downY = 0f
    private var downOffset = 0f
    private var isDragging = false

    init {
        ViewCompat.addAccessibilityAction(this, "Next chat list") { _, _ ->
            settle(-1)
            true
        }
    }

    fun setPages(newPages: List<ChatFilter>) {
        if (newPages == pages) return
        val shown = pages[page]
        pages = newPages
        pages.forEach(::viewOf) // now, so that a name is ready before it slides in
        page = 0
        jumpTo(shown)
    }

    /** Shows [filter] without sliding. Does nothing if a swipe already chose it. */
    fun showPage(filter: ChatFilter) {
        // A newer swipe that the list has not caught up with yet must not be undone.
        if (!isDragging && settling?.isRunning != true && pages[page] != filter) jumpTo(filter)
    }

    private fun jumpTo(filter: ChatFilter) {
        val target = pages.indexOf(filter).coerceAtLeast(0)
        if (target != page) {
            settling?.cancel()
            offset = 0f
        }
        page = target
        place()
    }

    private fun viewOf(filter: ChatFilter): View? =
        if (filter == ChatFilter.TITLE) getChildAt(0)
        else names.getOrPut(filter) {
            TextView(context).apply {
                text = filter.title
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                textSize = 17f
                letterSpacing = 0.02f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                this@HeaderStackView.addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }
        }

    /** Puts the current page and the one sliding in next to it where [offset] says, and hides the rest. */
    private fun place() {
        val current = pages.getOrNull(page)?.let(::viewOf) ?: return
        val neighbour = when {
            offset == 0f || pages.size < 2 -> null
            else -> viewOf(pages[StackSwipe.pageAfter(page, if (offset < 0f) -1 else 1, pages.size)])
        }
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child !== current && child !== neighbour) child.visibility = View.INVISIBLE
        }
        show(current, offset)
        if (neighbour != null) show(neighbour, if (offset < 0f) offset + 1f else offset - 1f)
    }

    private fun show(view: View, distance: Float) {
        val near = (1f - abs(distance)).coerceIn(0f, 1f)
        view.translationY = distance * height
        view.alpha = near
        view.scaleX = 0.86f + 0.14f * near
        view.scaleY = view.scaleX
        view.visibility = if (near > 0f) View.VISIBLE else View.INVISIBLE
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        place()
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        track(event)
        return isDragging
    }

    @SuppressLint("ClickableViewAccessibility") // tapping is handled by the page itself
    override fun onTouchEvent(event: MotionEvent): Boolean {
        track(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> if (isDragging && height > 0) {
                offset = (downOffset + (event.y - downY) / height).coerceIn(-1f, 1f)
                place()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> release(event.actionMasked == MotionEvent.ACTION_UP)
        }
        return true
    }

    /** Sees every touch once: here until the drag starts, and in [onTouchEvent] after that. */
    private fun track(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> if (velocity == null) {
                // Otherwise the whole top bar would be dragged away instead.
                parent?.requestDisallowInterceptTouchEvent(true)
                velocity = VelocityTracker.obtain()
                downX = event.x
                downY = event.y
                isDragging = false
            }
            MotionEvent.ACTION_MOVE -> if (!isDragging && pages.size > 1) {
                val dy = event.y - downY
                if (abs(dy) > touchSlop && abs(dy) > abs(event.x - downX)) {
                    isDragging = true
                    settling?.cancel()
                    downOffset = offset
                    downY = event.y
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (!isDragging) stopTracking()
        }
        velocity?.addMovement(event)
    }

    private fun release(lifted: Boolean) {
        if (!isDragging) return
        isDragging = false
        val tracker = velocity
        tracker?.computeCurrentVelocity(1000)
        val speed = if (lifted && height > 0) (tracker?.yVelocity ?: 0f) / height else 0f
        stopTracking()
        settle(if (lifted) StackSwipe.target(offset, speed) else 0)
    }

    private fun stopTracking() {
        velocity?.recycle()
        velocity = null
    }

    private fun settle(target: Int) {
        settling?.cancel()
        if (target != 0 && pages.size > 1) {
            page = StackSwipe.pageAfter(page, target, pages.size)
            offset -= target
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onPageChanged?.invoke(pages[page])
        }
        settling = ValueAnimator.ofFloat(offset, 0f).apply {
            duration = SETTLE_MS
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener {
                offset = it.animatedValue as Float
                place()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        settling?.cancel()
        offset = 0f
        stopTracking()
        super.onDetachedFromWindow()
    }

    private companion object {
        const val SETTLE_MS = 260L
    }
}
