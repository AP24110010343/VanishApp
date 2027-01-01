package com.example.vanish.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.ColorUtils
import com.example.vanish.R
import kotlin.math.roundToInt

/**
 * Self-contained in-app keyboard in the colours of the theme, designed to keep typed chat text completely
 * away from third-party keyboard apps (Gboard, SwiftKey, etc.).
 *
 * Includes:
 *  - Full QWERTY alphabets with Shift (single-tap) & Caps Lock (double-tap)
 *  - Numbers & symbols mode (`123` / `ABC`)
 *  - Explicit Paste and Copy buttons (user-initiated only)
 *  - Backspace with rapid long-press repeat, Space, Newline, and Hide
 */
class VanishSecureKeyboardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val dp = context.resources.displayMetrics.density

    private val trayColor = VanishTheme.color(context, R.attr.vanishIslandColor)
    private val keyColor = VanishTheme.color(context, R.attr.vanishRaisedColor)
    private val actionKeyColor = VanishTheme.color(context, R.attr.vanishCardColor)
    private val enterKeyColor = VanishTheme.color(context, R.attr.vanishMineColor)
    private val keyShadowColor = VanishTheme.color(context, R.attr.vanishInsetColor)
    private val textColorOnKeys = VanishTheme.color(context, R.attr.vanishOnSurfaceColor)
    private val shiftOnIconColor = VanishTheme.color(context, R.attr.vanishSurfaceColor)
    private val chipTextColor = ColorUtils.blendARGB(textColorOnKeys, actionKeyColor, 0.15f)
    private val spaceTextColor = ColorUtils.blendARGB(textColorOnKeys, keyColor, 0.35f)

    private val keyContainer = KeyTouchArea(context) { steps ->
        moveCursorBy(steps)
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private var targetEditText: EditText? = null
    private var onHideListener: (() -> Unit)? = null
    private var onDoneListener: (() -> Unit)? = null

    private var isNumbersMode = false
    private var shiftState = ShiftState.OFF
    private var lastShiftTapMs = 0L

    private val repeatHandler = Handler(Looper.getMainLooper())
    private var isBackspacing = false
    private val repeatBackspace = object : Runnable {
        override fun run() {
            if (!isBackspacing) return
            deleteOneChar()
            repeatHandler.postDelayed(this, BACKSPACE_REPEAT_MS)
        }
    }

    private val typefaceMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private enum class ShiftState { OFF, SHIFT, CAPS }

    /** Letter keys (lower-case label to view) and the Shift key of the current layout. */
    private val letterKeys = mutableListOf<Pair<String, TextView>>()
    private var shiftKey: FrameLayout? = null
    private var shiftIcon: ImageView? = null
    private var capsBar: View? = null

    init {
        orientation = VERTICAL
        // Swallow taps that land between keys so they never reach the view behind the keyboard.
        isClickable = true
        background = GradientDrawable().apply {
            setColor(trayColor)
            val r = TRAY_TOP_RADIUS_DP * dp
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        setPadding(0, px(8), 0, 0)

        // Top action strip: Paste, Copy, Hide
        addView(buildActionBar())

        // The space around the keys belongs to them, so touches near the edge still count.
        keyContainer.setPadding(px(SIDE_PADDING_DP), px(8), px(SIDE_PADDING_DP), px(BOTTOM_PADDING_DP))
        addView(keyContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(buildFooter())
        renderKeys()
    }

    fun attachTo(
        editText: EditText,
        onHide: (() -> Unit)? = null,
        onDone: (() -> Unit)? = null
    ) {
        targetEditText = editText
        onHideListener = onHide
        onDoneListener = onDone
        editText.showSoftInputOnFocus = false
    }

    /** See [KeyTouchArea.onRhythm]. */
    var onRhythm by keyContainer::onRhythm

    /** False as soon as the keyboard starts to close. */
    val isOpen: Boolean get() = visibility == VISIBLE && !isClosing

    /** Height when completely open. */
    var fullHeight = 0
        private set

    /**
     * In a screen the keyboard grows from the bottom edge, so whatever sits on top of it moves along.
     * In a dialog, where that would resize the window on every frame, it slides inside the window instead.
     */
    private val growsWithScreen = attrs != null
    private var openPart = 1f
    private var isClosing = false
    private var slide: ValueAnimator? = null

    /** Slides up. Keys work from the first moment. */
    fun show() {
        if (isOpen) return
        isClosing = false
        if (visibility != VISIBLE) {
            openPart = 0f
            visibility = VISIBLE
        }
        slideTo(1f, OPEN_MS, OPEN_CURVE)
    }

    /** Slides down, or closes at once if [immediate], for when the screen is going away. */
    fun hide(immediate: Boolean = false) {
        stopTouches()
        lastShiftTapMs = 0L
        if (visibility != VISIBLE) return
        val wasOpen = !isClosing
        isClosing = true
        if (immediate) {
            slide?.cancel()
            finishClosing()
        } else if (wasOpen) {
            slideTo(0f, CLOSE_MS, CLOSE_CURVE)
        }
        if (wasOpen) onHideListener?.invoke()
    }

    private fun slideTo(target: Float, durationMs: Long, curve: PathInterpolator) {
        slide?.cancel()
        // Nothing to animate from while the screen or dialog itself is still being opened.
        if ((parent as? View)?.isLaidOut != true) {
            if (target == 0f) finishClosing() else setOpenPart(1f)
            return
        }
        slide = ValueAnimator.ofFloat(openPart, target).apply {
            duration = durationMs
            interpolator = curve
            addUpdateListener { setOpenPart(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled && isClosing) finishClosing()
                }
            })
            start()
        }
    }

    private fun setOpenPart(part: Float) {
        openPart = part
        if (growsWithScreen) requestLayout() else translationY = (1f - part) * fullHeight
    }

    private fun finishClosing() {
        isClosing = false
        visibility = GONE
        setOpenPart(1f)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        fullHeight = measuredHeight
        if (growsWithScreen && openPart < 1f) setMeasuredDimension(measuredWidth, (fullHeight * openPart).roundToInt())
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (!growsWithScreen) translationY = (1f - openPart) * fullHeight // the height is only known from here on
    }

    /** A keyboard on its way out does not type any more. */
    override fun onInterceptTouchEvent(event: MotionEvent): Boolean = isClosing || super.onInterceptTouchEvent(event)

    private fun stopTouches() {
        keyContainer.cancelTouches()
        stopBackspacing()
    }

    private fun stopBackspacing() {
        isBackspacing = false
        repeatHandler.removeCallbacks(repeatBackspace)
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) stopBackspacing()
    }

    override fun onDetachedFromWindow() {
        slide?.cancel()
        if (isClosing) finishClosing()
        stopTouches()
        targetEditText = null
        onHideListener = null
        onDoneListener = null
        super.onDetachedFromWindow()
    }

    /** Room below the keys, so thumbs stay clear of the screen edge, with an arrow that closes the keyboard. */
    private fun buildFooter() = FrameLayout(context).apply {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, px(FOOTER_HEIGHT_DP))
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_kb_hide)
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = "Hide keyboard"
            isFocusable = true
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply {
                    setColor(keyColor)
                    cornerRadius = 999f * dp
                })
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                hide()
            }
        }, FrameLayout.LayoutParams(px(60), LayoutParams.MATCH_PARENT, Gravity.START).apply {
            leftMargin = px(10)
            bottomMargin = px(4)
        })
    }

    private fun buildActionBar(): LinearLayout {
        val bar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, px(34)).apply {
                setMargins(px(8), 0, px(8), 0)
            }
        }

        val pasteBtn = makeActionChip("Paste") { pasteFromClipboard() }
        val copyBtn = makeActionChip("Copy") { copyToClipboard() }

        bar.addView(pasteBtn)
        bar.addView(View(context).apply { layoutParams = LayoutParams(px(8), 1) })
        bar.addView(copyBtn)
        return bar
    }

    private fun makeActionChip(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            textSize = 12.5f
            typeface = typefaceMedium
            setTextColor(chipTextColor)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(px(14), px(7), px(14), px(7))
            background = makeKeyDrawable(actionKeyColor, 999f, lipDp = 1f)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
        }
    }

    private fun shifted(letter: String) = if (shiftState == ShiftState.OFF) letter else letter.uppercase()

    /**
     * Shows a Shift change by relabelling the existing keys. Rebuilding them would cancel a key the
     * other thumb is already holding, which lost letters when typing fast.
     */
    private fun refreshShift() {
        letterKeys.forEach { (letter, view) -> view.text = shifted(letter) }
        val isActive = shiftState != ShiftState.OFF
        val isCaps = shiftState == ShiftState.CAPS
        shiftKey?.background = makeKeyDrawable(if (isActive) textColorOnKeys else actionKeyColor, KEY_CORNER_RADIUS_DP)
        shiftIcon?.apply {
            setImageResource(if (isActive) R.drawable.ic_kb_shift_filled else R.drawable.ic_kb_shift)
            translationY = if (isCaps) -1.5f * dp else 0f
        }
        capsBar?.visibility = if (isCaps) VISIBLE else GONE
    }

    private fun onShiftTapped() {
        val now = android.os.SystemClock.uptimeMillis()
        shiftState = when {
            shiftState == ShiftState.CAPS -> ShiftState.OFF
            shiftState == ShiftState.SHIFT && (now - lastShiftTapMs) < 350L -> ShiftState.CAPS
            shiftState == ShiftState.SHIFT -> ShiftState.OFF
            else -> ShiftState.SHIFT
        }
        lastShiftTapMs = now
        refreshShift()
    }

    private fun addLetterKey(row: LinearLayout, letter: String) {
        val key = makeKeyButton(shifted(letter), weight = 1f, bgColor = keyColor) {
            insertText(shifted(letter))
            if (shiftState == ShiftState.SHIFT) {
                shiftState = ShiftState.OFF
                refreshShift()
            }
        }
        letterKeys.add(letter to key)
        row.addView(key)
    }

    private fun renderKeys() {
        keyContainer.removeAllViews()
        letterKeys.clear()
        shiftKey = null
        shiftIcon = null
        capsBar = null
        if (isNumbersMode) {
            addRow(arrayOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"))
            addRow(arrayOf("@", "#", "$", "_", "&", "-", "+", "(", ")", "/"))
            addSymbolThirdRow()
            addBottomRow(modeLabel = "ABC")
        } else {
            val row1 = arrayOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p")
            val row2 = arrayOf("a", "s", "d", "f", "g", "h", "j", "k", "l")
            val row3 = arrayOf("z", "x", "c", "v", "b", "n", "m")
            addRow(row1)
            addRow(row2, sideMarginDp = 17)
            addAlphaThirdRow(row3)
            addBottomRow(modeLabel = "123")
        }
    }

    private fun addRow(keys: Array<String>, sideMarginDp: Int = 0) {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, px(KEY_HEIGHT_DP)).apply {
                setMargins(px(sideMarginDp), 0, px(sideMarginDp), px(ROW_GAP_DP))
            }
        }
        for (key in keys) {
            if (isNumbersMode) row.addView(makeKeyButton(key, weight = 1f, bgColor = keyColor) { insertText(key) })
            else addLetterKey(row, key)
        }
        keyContainer.addView(row)
    }

    private fun addAlphaThirdRow(letters: Array<String>) {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, px(KEY_HEIGHT_DP)).apply {
                bottomMargin = px(ROW_GAP_DP)
            }
        }

        row.addView(makeShiftKey(weight = 1.45f))
        letters.forEach { addLetterKey(row, it) }

        row.addView(makeBackspaceButton(weight = 1.45f))
        keyContainer.addView(row)
        refreshShift()
    }

    private fun addSymbolThirdRow() {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, px(KEY_HEIGHT_DP)).apply {
                bottomMargin = px(ROW_GAP_DP)
            }
        }

        val symbols = arrayOf("*", "\"", "'", ":", ";", "!", "?", "=")
        for (sym in symbols) {
            row.addView(makeKeyButton(sym, weight = 1f, bgColor = keyColor) {
                insertText(sym)
            })
        }
        row.addView(makeBackspaceButton(weight = 1.5f))
        keyContainer.addView(row)
    }

    private fun addBottomRow(modeLabel: String) {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, px(KEY_HEIGHT_DP))
        }

        row.addView(makeKeyButton(modeLabel, weight = 1.45f, bgColor = actionKeyColor, textSizeSp = 13.5f) {
            isNumbersMode = !isNumbersMode
            renderKeys()
        })
        row.addView(makeKeyButton(",", weight = 0.85f, bgColor = actionKeyColor, textSizeSp = 18f) {
            insertText(",")
        })
        row.addView(makeSpaceBarButton(weight = 4.2f))
        row.addView(makeKeyButton(".", weight = 0.85f, bgColor = actionKeyColor, textSizeSp = 18f) {
            insertText(".")
        })
        row.addView(
            makeIconKeyButton(
                iconRes = R.drawable.ic_kb_enter,
                label = "Enter",
                weight = 1.55f,
                bgColor = enterKeyColor
            ) {
                insertText("\n")
            }
        )

        keyContainer.addView(row)
    }

    /**
     * Makes [view] a key. Touches come from [KeyTouchArea]; the click listener is for screen readers.
     */
    private fun <T : View> asKey(
        view: T,
        weight: Float,
        bgColor: Int,
        onTouch: Boolean = true,
        onHeld: (Boolean) -> Unit = {},
        onType: () -> Unit
    ): T = view.apply {
        background = makeKeyDrawable(bgColor, KEY_CORNER_RADIUS_DP)
        isFocusable = true
        layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, weight).apply {
            val gap = pxf(KEY_HALF_GAP_DP)
            setMargins(gap, 0, gap, 0)
        }
        setOnClickListener { onType() }
        tag = object : TypingKey {
            override val typesOnTouch = onTouch
            override fun type() {
                onType()
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
            override fun showHeld(held: Boolean) {
                view.isPressed = held
                onHeld(held)
            }
        }
    }

    private fun makeIcon(iconRes: Int) = ImageView(context).apply {
        setImageResource(iconRes)
        scaleType = ImageView.ScaleType.FIT_CENTER
        layoutParams = FrameLayout.LayoutParams(px(23), px(23), Gravity.CENTER)
    }

    private fun makeIconKeyButton(
        iconRes: Int,
        label: String,
        weight: Float,
        bgColor: Int,
        onClick: () -> Unit
    ): FrameLayout {
        val key = FrameLayout(context).apply {
            contentDescription = label
            addView(makeIcon(iconRes))
        }
        return asKey(key, weight, bgColor, onTouch = false, onType = onClick)
    }

    private fun makeShiftKey(weight: Float): FrameLayout {
        val icon = makeIcon(R.drawable.ic_kb_shift)
        val bar = View(context).apply {
            background = GradientDrawable().apply {
                setColor(shiftOnIconColor)
                cornerRadius = px(2).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(px(12), px(2), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = px(7)
            }
            visibility = GONE
        }
        val key = FrameLayout(context).apply {
            contentDescription = "Shift"
            addView(icon)
            addView(bar)
        }
        shiftKey = key
        shiftIcon = icon
        capsBar = bar
        return asKey(key, weight, actionKeyColor, onType = ::onShiftTapped)
    }

    private fun makeSpaceBarButton(weight: Float): TextView {
        val key = makeKeyButton("vanish", weight, keyColor, spaceTextColor, textSizeSp = 12f) { insertText(" ") }
        val plain = key.tag as TypingKey
        key.contentDescription = "Space"
        // Typed when the finger lifts, because sliding along it moves the cursor instead.
        key.tag = object : KeyTouchArea.SlidingKey, TypingKey by plain {
            override val typesOnTouch = false
        }
        return key
    }

    private fun moveCursorBy(deltaChars: Int) {
        val et = targetEditText ?: return
        val len = et.text?.length ?: return
        if (len == 0) return
        val cur = et.selectionStart.takeIf { it >= 0 } ?: len
        val next = (cur + deltaChars).coerceIn(0, len)
        if (next != cur) {
            et.setSelection(next)
        }
    }

    private fun makeKeyButton(
        label: String,
        weight: Float,
        bgColor: Int,
        textColor: Int = textColorOnKeys,
        textSizeSp: Float = LETTER_TEXT_SIZE_SP,
        onHeld: (Boolean) -> Unit = {},
        onClick: () -> Unit
    ): TextView {
        val key = TextView(context).apply {
            text = label
            // Follows the phone's text size, but never outgrows the key.
            val size = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, textSizeSp, resources.displayMetrics)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, size.coerceAtMost(textSizeSp * dp * 1.15f))
            typeface = typefaceMedium
            setTextColor(textColor)
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        return asKey(key, weight, bgColor, onHeld = onHeld, onType = onClick)
    }

    private fun makeBackspaceButton(weight: Float): TextView =
        makeKeyButton("⌫", weight, actionKeyColor, textSizeSp = 19f, onHeld = { held ->
            stopBackspacing()
            if (held) {
                isBackspacing = true
                repeatHandler.postDelayed(repeatBackspace, BACKSPACE_INITIAL_DELAY_MS)
            }
        }) { deleteOneChar() }.apply { contentDescription = "Delete" }

    private fun insertText(str: String) {
        val edit = targetEditText ?: return
        val editable = edit.text ?: return
        val rawStart = edit.selectionStart
        val rawEnd = edit.selectionEnd
        val start = if (rawStart < 0) editable.length else rawStart.coerceAtMost(editable.length)
        val end = if (rawEnd < 0) editable.length else rawEnd.coerceAtMost(editable.length)
        editable.replace(minOf(start, end), maxOf(start, end), str)
    }

    private fun deleteOneChar() {
        val edit = targetEditText ?: run {
            isBackspacing = false
            return
        }
        val editable = edit.text ?: return
        val rawStart = edit.selectionStart
        val rawEnd = edit.selectionEnd
        val start = if (rawStart < 0) editable.length else rawStart.coerceAtMost(editable.length)
        val end = if (rawEnd < 0) editable.length else rawEnd.coerceAtMost(editable.length)
        if (start != end) {
            editable.delete(minOf(start, end), maxOf(start, end))
        } else if (start > 0) {
            // One visible character: an emoji can be made of several code units.
            val breaker = java.text.BreakIterator.getCharacterInstance().apply { setText(editable.toString()) }
            val from = breaker.preceding(start).takeIf { it != java.text.BreakIterator.DONE } ?: (start - 1)
            editable.delete(from, start)
        }
    }

    private fun pasteFromClipboard() {
        val edit = targetEditText ?: return
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = clipboard.primaryClip
        val pasted = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
        if (pasted.isNullOrEmpty()) {
            Toast.makeText(context, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            return
        }
        insertText(pasted)
        edit.requestFocus()
    }

    private fun copyToClipboard() {
        val edit = targetEditText ?: return
        val fullText = edit.text?.toString().orEmpty()
        val start = edit.selectionStart.coerceAtLeast(0).coerceAtMost(fullText.length)
        val end = edit.selectionEnd.coerceAtLeast(0).coerceAtMost(fullText.length)
        val toCopy = if (start != end) {
            fullText.substring(minOf(start, end), maxOf(start, end))
        } else {
            fullText
        }
        if (toCopy.isEmpty()) {
            Toast.makeText(context, "Nothing to copy", Toast.LENGTH_SHORT).show()
            return
        }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText("Vanish", toCopy)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        clipboard.setPrimaryClip(clip)
        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
    }

    /** Lights up at once and goes dark at once, with no ripple fading out behind the finger. */
    private fun makeKeyDrawable(color: Int, cornerDp: Float, lipDp: Float = KEY_SHADOW_LIP_DP): StateListDrawable {
        val touched = if (ColorUtils.calculateLuminance(color) > 0.5) ColorUtils.blendARGB(color, trayColor, 0.2f)
        else ColorUtils.blendARGB(color, 0xFFFFFFFF.toInt(), 0.28f)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), makeKeySurface(touched, cornerDp, lipDp))
            addState(intArrayOf(), makeKeySurface(color, cornerDp, lipDp))
        }
    }

    private fun makeKeySurface(color: Int, cornerDp: Float, lipDp: Float): LayerDrawable {
        val lipPx = pxf(lipDp).coerceAtLeast(1)
        fun rounded(fill: Int) = GradientDrawable().apply {
            setColor(fill)
            cornerRadius = cornerDp * dp
        }
        return LayerDrawable(arrayOf(rounded(keyShadowColor), rounded(color))).apply {
            setLayerInset(0, 0, lipPx, 0, 0)
            setLayerInset(1, 0, 0, 0, lipPx)
        }
    }

    private fun px(valueDp: Int): Int = (valueDp * dp).toInt()
    private fun pxf(valueDp: Float): Int = (valueDp * dp).roundToInt()

    companion object {
        private const val TRAY_TOP_RADIUS_DP = 16f
        private const val KEY_CORNER_RADIUS_DP = 8f
        private const val KEY_SHADOW_LIP_DP = 1.5f
        private const val KEY_HEIGHT_DP = 47
        private const val SIDE_PADDING_DP = 3
        private const val BOTTOM_PADDING_DP = 4
        private const val FOOTER_HEIGHT_DP = 42
        private const val ROW_GAP_DP = 8
        private const val KEY_HALF_GAP_DP = 2.5f
        private const val LETTER_TEXT_SIZE_SP = 22f
        private const val BACKSPACE_INITIAL_DELAY_MS = 350L
        private const val BACKSPACE_REPEAT_MS = 45L
        private const val OPEN_MS = 220L
        private const val CLOSE_MS = 170L
        /** Starts fast and settles gently. */
        private val OPEN_CURVE = PathInterpolator(0.2f, 0f, 0f, 1f)
        private val CLOSE_CURVE = PathInterpolator(0.4f, 0f, 0.6f, 1f)
    }
}
