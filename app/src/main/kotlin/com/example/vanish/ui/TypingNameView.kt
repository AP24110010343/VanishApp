package com.example.vanish.ui

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatTextView

/** A contact's name that fades from left to right while they are typing. */
class TypingNameView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatTextView(context, attrs) {

    private val sweep = SweepPainter(this)

    fun setTyping(contactId: String, isTyping: Boolean) {
        sweep.set(contactId, isTyping)
        contentDescription = if (isTyping) "$text, typing" else null
    }

    override fun onDraw(canvas: Canvas) = sweep.draw(canvas) { super.onDraw(it) }
}
