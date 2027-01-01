package com.example.vanish.ui

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.example.vanish.R
import kotlin.math.hypot

/**
 * Slides up from the eye button on long press and names every way to cover a message, with the current one marked.
 * Works like the header's quick-action dot: keep holding and slide to an option, or let go and tap one.
 */
@SuppressLint("ClickableViewAccessibility")
class PrivacyCoverMenu(
    private val anchor: View,
    private val overlay: ViewGroup,
    private val current: () -> MessageCover,
    private val onSelected: (MessageCover) -> Unit
) {
    private class Option(val cover: MessageCover, val row: LinearLayout, val icon: ImageView, val label: TextView)

    private val lightColor = VanishTheme.color(anchor.context, R.attr.vanishOnSurfaceColor)
    private val darkColor = VanishTheme.color(anchor.context, R.attr.vanishSurfaceColor)
    private val density = anchor.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(anchor.context).scaledTouchSlop
    private val screenPos = IntArray(2)

    private var layer: FrameLayout? = null
    private var capsule: LinearLayout? = null
    private var options = emptyList<Option>()
    private var hovered: Option? = null

    private var fingerDown = false
    private var sliding = false
    private var downX = 0f
    private var downY = 0f

    val isOpen: Boolean get() = layer != null

    init {
        anchor.setOnLongClickListener {
            open()
            true
        }
        anchor.setOnTouchListener { _, event -> handleAnchorTouch(event) }
    }

    /** Before the long press fires this only observes, so a normal tap on the button still works. */
    private fun handleAnchorTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                fingerDown = true
                sliding = false
                downX = event.rawX
                downY = event.rawY
            }
            MotionEvent.ACTION_MOVE -> if (isOpen) {
                if (!sliding && hypot(event.rawX - downX, event.rawY - downY) > touchSlop) sliding = true
                if (sliding) hover(optionAt(event.rawX, event.rawY))
                return true
            }
            MotionEvent.ACTION_UP -> {
                fingerDown = false
                if (isOpen) {
                    anchor.isPressed = false
                    anchor.parent?.requestDisallowInterceptTouchEvent(false)
                    // Released without sliding: stay open so an option can be tapped.
                    if (sliding) hovered?.let { choose(it) } ?: close()
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                fingerDown = false
                close()
            }
        }
        return false
    }

    private fun open() {
        if (isOpen || !anchor.isAttachedToWindow) return
        val context = anchor.context
        options = MessageCover.entries.map(::createOption)
        val menu = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(5), dp(5), dp(5), dp(5))
            background = roundRect(VanishTheme.color(context, R.attr.vanishCardColor), 22f).apply { setStroke(dp(1), ColorUtils.setAlphaComponent(lightColor, 0x33)) }
            elevation = dp(8).toFloat()
        }
        options.forEach {
            menu.addView(it.row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))
        }
        // Full-screen layer: a tap anywhere outside the menu closes it instead of hitting the chat.
        val touchLayer = FrameLayout(context).apply {
            elevation = dp(20).toFloat()
            setOnClickListener { close() }
        }

        val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        menu.measure(unspecified, unspecified)
        overlay.getLocationInWindow(screenPos)
        val overlayX = screenPos[0]
        val overlayY = screenPos[1]
        anchor.getLocationInWindow(screenPos)
        val anchorRight = screenPos[0] - overlayX + anchor.width
        val anchorTop = screenPos[1] - overlayY
        touchLayer.addView(
            menu,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT).apply {
                leftMargin = (anchorRight - menu.measuredWidth).coerceAtLeast(dp(8))
                topMargin = (anchorTop - menu.measuredHeight - dp(8)).coerceAtLeast(dp(8))
            }
        )
        overlay.addView(touchLayer, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        layer = touchLayer
        capsule = menu
        options.forEach { style(it, active = false) }

        anchor.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        if (fingerDown) anchor.parent?.requestDisallowInterceptTouchEvent(true)

        menu.pivotX = menu.measuredWidth.toFloat()
        menu.pivotY = menu.measuredHeight.toFloat()
        menu.alpha = 0f
        menu.scaleX = 0.9f
        menu.scaleY = 0.9f
        menu.translationY = dp(18).toFloat()
        menu.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
            .setDuration(Motion.SHORT)
            .setInterpolator(OvershootInterpolator(1.05f))
            .start()
    }

    fun close(immediate: Boolean = false) {
        val closingLayer = layer ?: return
        val menu = capsule
        layer = null
        capsule = null
        options = emptyList()
        hovered = null
        sliding = false
        menu?.animate()?.cancel()
        if (immediate || menu == null) {
            overlay.removeView(closingLayer)
            return
        }
        closingLayer.isClickable = false
        menu.animate().alpha(0f).translationY(dp(10).toFloat())
            .setDuration(Motion.EXIT)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction { overlay.removeView(closingLayer) }
            .start()
    }

    private fun choose(option: Option) {
        close()
        onSelected(option.cover)
    }

    private fun hover(option: Option?) {
        if (option === hovered) return
        hovered?.let { style(it, active = false) }
        hovered = option
        option?.let {
            style(it, active = true)
            anchor.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    /** Matches by height only, with a little slack, so the thumb doesn't have to cover the option. */
    private fun optionAt(rawX: Float, rawY: Float): Option? {
        val menu = capsule ?: return null
        menu.getLocationOnScreen(screenPos)
        if (rawX < screenPos[0] - dp(24) || rawX > screenPos[0] + menu.width + dp(24)) return null
        return options.firstOrNull {
            it.row.getLocationOnScreen(screenPos)
            rawY >= screenPos[1] && rawY < screenPos[1] + it.row.height
        }
    }

    private fun createOption(cover: MessageCover): Option {
        val context = anchor.context
        val icon = ImageView(context).apply { setImageResource(cover.iconRes) }
        val label = TextView(context).apply {
            text = cover.label
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            includeFontPadding = false
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(16), 0)
            contentDescription = "Message cover: ${cover.label}"
            addView(icon, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(10) })
            addView(label)
        }
        val option = Option(cover, row, icon, label)
        row.setOnClickListener {
            row.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            choose(option)
        }
        return option
    }

    private fun style(option: Option, active: Boolean) {
        val isCurrent = option.cover == current()
        val foreground = if (active) darkColor else lightColor
        option.row.background = when {
            active -> roundRect(lightColor, 17f)
            isCurrent -> roundRect(ColorUtils.setAlphaComponent(lightColor, 0x26), 17f)
            else -> null
        }
        option.row.isSelected = isCurrent
        option.icon.imageTintList = ColorStateList.valueOf(foreground)
        option.label.setTextColor(foreground)
    }

    private fun roundRect(color: Int, radiusDp: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radiusDp * density
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}
