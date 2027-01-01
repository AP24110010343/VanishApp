package com.example.vanish.ui

import android.graphics.Rect
import android.view.View
import androidx.core.widget.NestedScrollView
import kotlin.math.roundToInt

/**
 * While something is typed in [field], moves the page up together with the [keyboard], so that the whole [card]
 * around the field sits comfortably above it. When the keyboard closes, the page glides back to where it was.
 */
class KeyboardLift(
    private val page: NestedScrollView,
    private val card: View,
    private val field: View,
    private val keyboard: VanishSecureKeyboardView
) {
    private var restingAt = 0
    private var isLifting = false
    private val cardAt = Rect()

    init {
        page.setOnScrollChangeListener(NestedScrollView.OnScrollChangeListener { _, _, y, _, _ ->
            if (keyboard.visibility != View.VISIBLE) restingAt = y
            else if (!page.isInLayout) isLifting = false // scrolled by hand: leave it there
        })
        page.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) follow()
        }
    }

    private fun follow() {
        val isShown = keyboard.visibility == View.VISIBLE
        if (isShown && field.hasFocus() && keyboard.isOpen) isLifting = true
        if (!isLifting) return
        cardAt.set(0, 0, card.width, card.height)
        page.offsetDescendantRectToMyCoords(card, cardAt)
        // The page is laid out before the keyboard, so only the measured height is already the new one.
        val covered = if (isShown) keyboard.measuredHeight else 0
        page.scrollTo(0, scrollFor(restingAt, cardAt.top, cardAt.bottom, page.height + covered, keyboard.fullHeight, covered))
        if (!isShown) isLifting = false
    }

    companion object {
        /** Where to scroll to while [covered] of the [keyboardHeight] is up. In the end the card is in the middle of what is left. */
        fun scrollFor(restingAt: Int, cardTop: Int, cardBottom: Int, pageHeight: Int, keyboardHeight: Int, covered: Int): Int {
            if (keyboardHeight <= 0) return restingAt
            val left = pageHeight - keyboardHeight
            // A card that is taller than the space left shows its lower part, where the field and its label are.
            val lifted = if (cardBottom - cardTop <= left) (cardTop + cardBottom - left) / 2 else cardBottom - left
            val share = (covered.toFloat() / keyboardHeight).coerceIn(0f, 1f)
            return restingAt + ((lifted - restingAt).coerceAtLeast(0) * share).roundToInt()
        }
    }
}
