package com.example.vanish.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.appcompat.widget.AppCompatEditText

/**
 * OS-level locked EditText for [VanishSecureKeyboardView].
 *
 * Guarantees that third-party system IMEs (Gboard, SwiftKey, OEM keyboards),
 * Android Autofill, and floating selection/smart-reply toolbars can NEVER bind
 * to or receive keystrokes from this field — even across app/tab switching,
 * screen rotation, or biometric/media-picker resume.
 *
 * Android draws no cursor in a field locked like this, so it draws its own.
 */
class VanishSecureEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.editTextStyle
) : AppCompatEditText(context, attrs, defStyleAttr) {

    private val caretPaint = Paint()
    private val caretWidth = 2f * resources.displayMetrics.density
    private var caretMovedAt = 0L
    private val blink = Runnable { invalidate() }

    // Android already reports text and selection while the parent class is still being built.
    private var isBuilt = false

    init {
        showSoftInputOnFocus = false
        isFocusable = true
        isFocusableInTouchMode = true
        isCursorVisible = true
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN
        privateImeOptions = "nm"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }

        val blockActionMode = object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode?, menu: Menu?) = false
            override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?) = false
            override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?) = false
            override fun onDestroyActionMode(mode: ActionMode?) = Unit
        }
        customSelectionActionModeCallback = blockActionMode
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            customInsertionActionModeCallback = blockActionMode
        }
        isBuilt = true
    }

    /** Prevents Android's InputMethodManager from treating this view as a system IME editor. */
    override fun onCheckIsTextEditor(): Boolean = false

    /** Refuses to hand out any InputConnection to Gboard or any other system keyboard. */
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? = null

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        drawCaret(canvas)
    }

    private fun drawCaret(canvas: Canvas) {
        removeCallbacks(blink)
        val at = selectionEnd
        if (!isFocused || !hasWindowFocus() || !isEnabled || at < 0 || at != selectionStart) return
        val textLayout = layout ?: return

        val sinceMove = SystemClock.uptimeMillis() - caretMovedAt
        postDelayed(blink, CaretBlink.nextChangeMs(sinceMove))
        if (!CaretBlink.isOn(sinceMove)) return

        val line = textLayout.getLineForOffset(at)
        val textTop = baseline - textLayout.getLineBaseline(0)
        val x = compoundPaddingLeft + textLayout.getPrimaryHorizontal(at) - caretWidth / 2f
        val left = x.coerceIn(scrollX.toFloat(), (scrollX + width - caretWidth).coerceAtLeast(scrollX.toFloat()))
        caretPaint.color = currentTextColor
        canvas.drawRect(
            left,
            (textTop + textLayout.getLineTop(line)).toFloat(),
            left + caretWidth,
            (textTop + textLayout.getLineBottom(line)).toFloat(),
            caretPaint
        )
    }

    /** Stays on while typing or moving, like any other cursor. */
    private fun showCaretNow() {
        if (!isBuilt) return
        caretMovedAt = SystemClock.uptimeMillis()
        invalidate()
    }

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        showCaretNow()
    }

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
        showCaretNow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        showCaretNow()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(blink)
        super.onDetachedFromWindow()
    }
}
