package com.example.vanish.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.AttributeSet
import android.widget.LinearLayout
import androidx.annotation.RequiresApi

/**
 * A chat bubble whose content fades from left to right until the message is sent.
 * Its content can also be covered with a blur that fills the bubble right up to its rounded edges.
 */
class MessageBubbleLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    private val sweep = SweepPainter(this)
    private var frost: Frost? = null

    private val frame = background
    private val frameMinHeight = minimumHeight
    private val framePadding = intArrayOf(paddingStart, paddingTop, paddingEnd, paddingBottom)
    private var isFramed = true
    private var forceRead: ForceRead? = null

    var isBlurred = false
        private set
    /** From 0 (readable) to 1 (covered). */
    private var blur = 0f
    private var blurAnimator: ValueAnimator? = null
    private var flashAnimator: ValueAnimator? = null

    /** A photo stands on its own, without the coloured bubble around it. */
    fun setFramed(framed: Boolean) {
        if (isFramed == framed) return
        isFramed = framed
        updateBackground()
        minimumHeight = if (framed) frameMinHeight else 0
        if (framed) setPaddingRelative(framePadding[0], framePadding[1], framePadding[2], framePadding[3])
        else setPadding(0, 0, 0, 0)
    }

    /** Puts a pattern behind the text that makes it hard to read and to photograph, or takes it away. */
    fun setForceRead(look: ForceRead?) {
        if (forceRead === look) return
        forceRead = look
        updateBackground()
    }

    private fun updateBackground() {
        background = if (isFramed) frame?.let { forceRead?.over(it) ?: it } else null
    }

    fun setSending(messageId: String, isSending: Boolean) = sweep.set(messageId, isSending)

    /** Only for Android 12 and newer: older versions cannot blur, so there the text must be replaced instead. */
    @RequiresApi(Build.VERSION_CODES.S)
    fun setBlurred(blurred: Boolean, fadeMs: Long = 0L) {
        if (isBlurred == blurred && (fadeMs > 0 || blurAnimator == null)) return
        isBlurred = blurred
        blurAnimator?.cancel()
        blurAnimator = null
        if (frost == null) frost = Frost()
        val target = if (blurred) 1f else 0f
        if (fadeMs <= 0 || !isAttachedToWindow) return setBlur(target)
        blurAnimator = ValueAnimator.ofFloat(blur, target).apply {
            duration = fadeMs
            interpolator = AnimationUtils.IOS_INTERPOLATOR
            addUpdateListener { setBlur(it.animatedValue as Float) }
            start()
        }
    }

    private fun setBlur(amount: Float) {
        blur = amount
        invalidate()
    }

    /** Lights up for a moment, to show that this is the message someone was looking for. */
    fun flash() {
        endFlash()
        val light = GradientDrawable().apply {
            setColor(Color.WHITE)
            alpha = 0
            val corners = (frame.takeIf { isFramed } as? GradientDrawable)?.cornerRadii
            if (corners != null) cornerRadii = corners else cornerRadius = PHOTO_CORNER_DP * resources.displayMetrics.density
        }
        foreground = light
        flashAnimator = ValueAnimator.ofInt(0, FLASH_ALPHA, FLASH_ALPHA, 0).apply {
            duration = FLASH_MS
            addUpdateListener { light.alpha = it.animatedValue as Int }
            start()
        }
    }

    /** The row may be about to show another message. */
    fun endFlash() {
        flashAnimator?.cancel()
        flashAnimator = null
        foreground = null
    }

    override fun dispatchDraw(canvas: Canvas) = sweep.draw(canvas) { target ->
        if (blur > 0f && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            frost?.draw(target) { super.dispatchDraw(it) }
        } else {
            super.dispatchDraw(target)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private inner class Frost {
        private val node = RenderNode("bubble blur")
        private var radius = 0f
        private val shape = Path()

        fun draw(canvas: Canvas, drawContent: (Canvas) -> Unit) {
            if (width == 0 || height == 0) return
            val wanted = (BLUR_PX * blur).coerceAtLeast(1f)
            if (wanted != radius) {
                radius = wanted
                node.setRenderEffect(RenderEffect.createBlurEffect(wanted, wanted, Shader.TileMode.CLAMP))
            }
            shape.rewind()
            val corners = (frame.takeIf { isFramed } as? GradientDrawable)?.cornerRadii ?: FloatArray(8)
            shape.addRoundRect(0f, 0f, width.toFloat(), height.toFloat(), corners, Path.Direction.CW)

            val saved = canvas.save()
            canvas.clipPath(shape)
            canvas.drawColor(((FROST_ALPHA * blur).toInt() shl 24) or 0xFFFFFF)
            // Without hardware drawing there is no blur, and then the text must stay hidden.
            if (canvas.isHardwareAccelerated) {
                node.setPosition(0, 0, width, height)
                val content = node.beginRecording()
                try {
                    drawContent(content)
                } finally {
                    node.endRecording()
                }
                canvas.drawRenderNode(node)
            }
            canvas.restoreToCount(saved)
        }
    }

    private companion object {
        const val BLUR_PX = 60f
        const val FROST_ALPHA = 0x14
        const val FLASH_MS = 1_100L
        const val FLASH_ALPHA = 56
        const val PHOTO_CORNER_DP = 18f
    }
}
