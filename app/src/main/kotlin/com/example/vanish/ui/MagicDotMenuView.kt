package com.example.vanish.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import com.example.vanish.R
import kotlin.math.abs

class MagicDotMenuView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    var onVoiceCall: (() -> Unit)? = null
    var onVideoCall: (() -> Unit)? = null
    var onSettings: (() -> Unit)? = null

    private val lightColor = VanishTheme.color(context, R.attr.vanishOnSurfaceColor)
    private val darkColor = VanishTheme.color(context, R.attr.vanishSurfaceColor)

    private val dotSizePx = dp(34)
    private val centerDotSizePx = dp(10)
    private val slotSizePx = dp(36)
    private val iconSizePx = dp(20)
    private val capsuleGapPx = dp(8)
    private val dragThresholdPx = dp(10).toFloat()

    private val capsuleView: LinearLayout
    private val dotContainer: FrameLayout
    private val centerDot: View

    // Slots indexed right-to-left: 0 = Phone (closest to dot), 1 = Video, 2 = Settings (leftmost)
    private val slotContainers: List<FrameLayout>
    private val slotHighlights: List<View>
    private val slotIcons: List<ImageView>

    private var isExpanded = false
    private var hoveredSlot = -1
    private var downRawX = 0f
    private var hasDragged = false
    private var wasExpandedOnDown = false

    private val screenLoc = IntArray(2)
    private val expandInterpolator = OvershootInterpolator(1.05f)
    private val collapseInterpolator = DecelerateInterpolator(1.4f)

    init {
        clipChildren = false
        clipToPadding = false

        capsuleView = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(3), dp(6), dp(3))
            clipChildren = false
            clipToPadding = false
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(999).toFloat()
                setColor(VanishTheme.color(context, R.attr.vanishCardColor))
                setStroke(dp(1), ColorUtils.setAlphaComponent(lightColor, 0x33))
            }
            visibility = View.GONE
            alpha = 0f
            scaleX = 0.65f
            scaleY = 0.65f
        }

        val settingsSlot = createSlot(R.drawable.ic_ig_settings, "Settings", slotIndex = 2)
        val videoSlot = createSlot(R.drawable.ic_ig_video, "Video call", slotIndex = 1)
        val phoneSlot = createSlot(R.drawable.ic_ig_phone, "Voice call", slotIndex = 0)

        // Arranged visually left-to-right: Settings | Video | Phone [Dot]
        capsuleView.addView(settingsSlot.container, createSlotLayoutParams(endMargin = dp(4)))
        capsuleView.addView(videoSlot.container, createSlotLayoutParams(endMargin = dp(4)))
        capsuleView.addView(phoneSlot.container, createSlotLayoutParams(endMargin = 0))

        // Stored indexed right-to-left: 0 = Phone, 1 = Video, 2 = Settings
        slotContainers = listOf(phoneSlot.container, videoSlot.container, settingsSlot.container)
        slotHighlights = listOf(phoneSlot.highlight, videoSlot.highlight, settingsSlot.highlight)
        slotIcons = listOf(phoneSlot.icon, videoSlot.icon, settingsSlot.icon)

        addView(
            capsuleView,
            LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(42),
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply {
                rightMargin = dotSizePx + capsuleGapPx
            }
        )

        dotContainer = FrameLayout(context).apply {
            contentDescription = "Quick actions menu"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ColorUtils.setAlphaComponent(lightColor, 0x26))
            }
            isClickable = true
            isFocusable = true
        }

        centerDot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(lightColor)
            }
        }
        dotContainer.addView(
            centerDot,
            LayoutParams(centerDotSizePx, centerDotSizePx, Gravity.CENTER)
        )

        addView(
            dotContainer,
            LayoutParams(dotSizePx, dotSizePx, Gravity.END or Gravity.CENTER_VERTICAL)
        )

        setupDotTouch()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        (parent as? ViewGroup)?.let {
            it.clipChildren = false
            it.clipToPadding = false
        }
    }

    override fun onDetachedFromWindow() {
        capsuleView.animate().cancel()
        dotContainer.animate().cancel()
        centerDot.animate().cancel()
        slotContainers.forEach { it.animate().cancel() }
        slotHighlights.forEach { it.animate().cancel() }
        super.onDetachedFromWindow()
    }

    fun collapse() {
        if (!isExpanded && capsuleView.visibility == View.GONE) {
            setHoveredSlot(-1, emitHaptic = false)
            return
        }
        isExpanded = false
        setHoveredSlot(-1, emitHaptic = false)

        capsuleView.animate().cancel()
        capsuleView.pivotX = capsuleView.width.toFloat().coerceAtLeast(1f)
        capsuleView.pivotY = capsuleView.height / 2f
        capsuleView.animate()
            .alpha(0f)
            .scaleX(0.6f)
            .scaleY(0.6f)
            .translationX(dp(12).toFloat())
            .setDuration(150L)
            .setInterpolator(collapseInterpolator)
            .withEndAction {
                if (!isExpanded) {
                    capsuleView.visibility = View.GONE
                    capsuleView.translationX = 0f
                }
            }
            .start()

        dotContainer.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(150L)
            .setInterpolator(collapseInterpolator)
            .start()
        centerDot.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(150L)
            .start()
    }

    private fun expand() {
        isExpanded = true
        capsuleView.animate().cancel()
        capsuleView.visibility = View.VISIBLE
        capsuleView.translationX = dp(10).toFloat()
        capsuleView.alpha = 0f
        capsuleView.scaleX = 0.8f
        capsuleView.scaleY = 0.8f
        capsuleView.pivotX = if (capsuleView.width > 0) capsuleView.width.toFloat() else dp(130).toFloat()
        capsuleView.pivotY = if (capsuleView.height > 0) capsuleView.height / 2f else dp(21).toFloat()
        capsuleView.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationX(0f)
            .setDuration(170L)
            .setInterpolator(expandInterpolator)
            .start()

        dotContainer.animate()
            .scaleX(0.92f)
            .scaleY(0.92f)
            .setDuration(140L)
            .setInterpolator(collapseInterpolator)
            .start()
        centerDot.animate()
            .scaleX(0.75f)
            .scaleY(0.75f)
            .setDuration(140L)
            .start()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDotTouch() {
        dotContainer.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    downRawX = event.rawX
                    hasDragged = false
                    hoveredSlot = -1
                    wasExpandedOnDown = isExpanded
                    if (!isExpanded) {
                        expand()
                    }
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dragDelta = abs(downRawX - event.rawX)
                    if (!hasDragged && dragDelta >= dragThresholdPx) {
                        hasDragged = true
                    }
                    if (hasDragged || isExpanded) {
                        val hit = hitTestSlot(event.rawX)
                        setHoveredSlot(hit, emitHaptic = true)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    val selected = hoveredSlot
                    val dragged = hasDragged
                    hasDragged = false

                    if (dragged && selected in 0..2) {
                        performAction(selected)
                        collapse()
                    } else if (!dragged) {
                        if (wasExpandedOnDown) {
                            collapse()
                        } else {
                            setHoveredSlot(-1, emitHaptic = false)
                        }
                    } else {
                        collapse()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    hasDragged = false
                    collapse()
                    true
                }

                else -> false
            }
        }
    }

    private fun hitTestSlot(rawX: Float): Int {
        if (capsuleView.visibility != View.VISIBLE) return -1
        for (slotIndex in slotContainers.indices) {
            val view = slotContainers[slotIndex]
            view.getLocationOnScreen(screenLoc)
            val left = screenLoc[0] - dp(2)
            val right = screenLoc[0] + view.width + dp(2)
            if (rawX >= left && rawX <= right) {
                return slotIndex
            }
        }
        return -1
    }

    private fun setHoveredSlot(newSlot: Int, emitHaptic: Boolean) {
        if (hoveredSlot == newSlot) return
        val previous = hoveredSlot
        hoveredSlot = newSlot

        if (previous in slotContainers.indices) {
            animateSlot(previous, active = false)
        }
        if (newSlot in slotContainers.indices) {
            animateSlot(newSlot, active = true)
            if (emitHaptic) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
        }
    }

    private fun animateSlot(index: Int, active: Boolean) {
        val container = slotContainers[index]
        val highlight = slotHighlights[index]
        val icon = slotIcons[index]

        val targetScale = if (active) 1.28f else 1.0f
        container.elevation = if (active) dp(6).toFloat() else 0f
        container.animate()
            .scaleX(targetScale)
            .scaleY(targetScale)
            .setDuration(if (active) 130L else 120L)
            .setInterpolator(if (active) expandInterpolator else collapseInterpolator)
            .start()

        highlight.animate()
            .alpha(if (active) 1f else 0f)
            .scaleX(if (active) 1f else 0.7f)
            .scaleY(if (active) 1f else 0.7f)
            .setDuration(110L)
            .start()

        icon.imageTintList = ColorStateList.valueOf(if (active) darkColor else lightColor)
    }

    private fun performAction(slotIndex: Int) {
        when (slotIndex) {
            0 -> onVoiceCall?.invoke()
            1 -> onVideoCall?.invoke()
            2 -> onSettings?.invoke()
        }
    }

    private fun createSlot(iconRes: Int, contentDesc: String, slotIndex: Int): SlotViews {
        val container = FrameLayout(context).apply {
            contentDescription = contentDesc
            isClickable = true
            isFocusable = true
            clipChildren = false
            clipToPadding = false
            setOnClickListener {
                if (!isExpanded) return@setOnClickListener
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                performAction(slotIndex)
                collapse()
            }
        }

        val highlight = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(lightColor)
            }
            alpha = 0f
            scaleX = 0.7f
            scaleY = 0.7f
        }
        container.addView(highlight, LayoutParams(slotSizePx, slotSizePx, Gravity.CENTER))

        val icon = ImageView(context).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(lightColor)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        container.addView(icon, LayoutParams(iconSizePx, iconSizePx, Gravity.CENTER))

        return SlotViews(container, highlight, icon)
    }

    private fun createSlotLayoutParams(endMargin: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(slotSizePx, slotSizePx).apply {
            marginEnd = endMargin
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density + 0.5f).toInt()
    }

    private data class SlotViews(
        val container: FrameLayout,
        val highlight: View,
        val icon: ImageView
    )
}
