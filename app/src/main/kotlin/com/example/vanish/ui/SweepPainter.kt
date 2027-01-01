package com.example.vanish.ui

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.os.SystemClock
import android.view.View

/** Draws the content of [view] fading from left to right, again and again, while it is switched on. */
class SweepPainter(private val view: View) {
    private val fade = SendingFade()
    private val paint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
    private val matrix = Matrix()
    private var shader: Shader? = null
    private var shaderDim = -1f

    /** [id] says what the view shows now, so a reused row does not continue the fade of the previous one. */
    fun set(id: String, isOn: Boolean) {
        if (fade.update(id, isOn, SystemClock.uptimeMillis())) view.invalidate()
    }

    fun draw(canvas: Canvas, drawContent: (Canvas) -> Unit) {
        val now = SystemClock.uptimeMillis()
        val dim = fade.dim(now)
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        if (dim <= 0f || w == 0f) return drawContent(canvas)

        // With animations switched off in the phone's settings, the content is only dimmed.
        val animated = ValueAnimator.areAnimatorsEnabled()
        val band = maxOf(w * 0.6f, 56f * view.resources.displayMetrics.density)
        val center = if (animated) -band + fade.position(now) * (w + 2 * band) else -band
        if (shader == null || shaderDim != dim) {
            val dimmed = Color.argb(((1f - dim) * 255).toInt(), 0, 0, 0)
            shader = LinearGradient(-1f, 0f, 1f, 0f, intArrayOf(dimmed, Color.BLACK, dimmed), null, Shader.TileMode.CLAMP)
            shaderDim = dim
        }
        matrix.setScale(band, 1f)
        matrix.postTranslate(center, 0f)
        shader?.setLocalMatrix(matrix)
        paint.shader = shader

        val layer = canvas.saveLayer(0f, 0f, w, h, null)
        drawContent(canvas)
        canvas.drawRect(0f, 0f, w, h, paint)
        canvas.restoreToCount(layer)
        // Only a view that is drawn asks for another frame, so nothing runs while it is off screen.
        if (animated || dim < SendingFade.DIM) view.postInvalidateOnAnimation()
    }
}
