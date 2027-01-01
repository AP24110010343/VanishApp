package com.example.vanish.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import kotlin.math.abs

/**
 * Holds the rows of keys and handles every touch on them itself. Ordinary buttons only react once the finger has
 * lifted, and ignore touches that land between two of them, which makes fast typing feel slow and lose letters.
 *
 * Keys are the views in the rows whose tag is a [TypingKey].
 */
@SuppressLint("ViewConstructor")
class KeyTouchArea(context: Context, private val onMoveCursor: (steps: Int) -> Unit) : LinearLayout(context) {
    /** The key that moves the cursor when a finger slides along it. */
    interface SlidingKey : TypingKey

    private val tracker = KeyPressTracker()
    private val slideStart = 8f * resources.displayMetrics.density
    private val slideStep = 14f * resources.displayMetrics.density
    private val slideFrom = HashMap<Int, Float>()

    /** Called for each letter with the time since the previous key and how long it was held, never with the letter. */
    var onRhythm: ((sincePreviousMs: Long, heldMs: Long) -> Unit)? = null
    private var lastDownMs = 0L
    private val lettersDown = HashMap<Int, LongArray>()

    init {
        orientation = VERTICAL
    }

    fun cancelTouches() {
        slideFrom.clear()
        lettersDown.clear()
        tracker.cancel()
    }

    // Screen readers still press the keys through their click listeners.
    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = true

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val index = event.actionIndex
        val finger = event.getPointerId(index)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) cancelTouches()
                parent?.requestDisallowInterceptTouchEvent(true)
                tracker.typeWaiting()
                val key = keyAt(event.getX(index), event.getY(index)) ?: return true
                if (key is SlidingKey) slideFrom[finger] = event.getX(index)
                if (key.typesOnTouch) lettersDown[finger] = longArrayOf(event.eventTime, event.eventTime - lastDownMs)
                lastDownMs = event.eventTime
                tracker.down(finger, key)
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until event.pointerCount) slide(event.getPointerId(i), event.getX(i))
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                slideFrom.remove(finger)
                tracker.up(finger)
                lettersDown.remove(finger)?.let { (downMs, gapMs) -> onRhythm?.invoke(gapMs, event.eventTime - downMs) }
            }
            MotionEvent.ACTION_CANCEL -> cancelTouches()
        }
        return true
    }

    private fun slide(finger: Int, x: Float) {
        val from = slideFrom[finger] ?: return
        if (tracker.isWaiting(finger)) {
            if (abs(x - from) < slideStart) return
            tracker.useUp(finger)
            slideFrom[finger] = x
            return
        }
        val steps = ((x - from) / slideStep).toInt()
        if (steps != 0) {
            slideFrom[finger] = from + steps * slideStep
            onMoveCursor(steps)
        }
    }

    private fun keyAt(x: Float, y: Float): TypingKey? {
        val keys = ArrayList<TypingKey>(40)
        val boxes = ArrayList<KeyPressTracker.Companion.Box>(40)
        for (r in 0 until childCount) {
            val row = getChildAt(r) as? ViewGroup ?: continue
            for (k in 0 until row.childCount) {
                val view: View = row.getChildAt(k)
                keys.add(view.tag as? TypingKey ?: continue)
                boxes.add(
                    KeyPressTracker.Companion.Box(
                        row.left + view.left, row.top + view.top, row.left + view.right, row.top + view.bottom
                    )
                )
            }
        }
        return keys.getOrNull(KeyPressTracker.nearest(boxes, x, y))
    }
}
