package com.example.vanish.ui

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import java.io.ByteArrayOutputStream

/** Draws a name and its messages as a see-through picture that looks like normal notification text. */
object NotificationPicture {
    private const val SIDE_SPACE_DP = 96f // what Android keeps free around the content of a notification
    private const val MAX_WIDTH_DP = 440f
    private const val MAX_ROWS = 8 // Android cuts off taller notifications

    /** Only a name, for calls. */
    fun drawName(context: Context, name: String): ByteArray = draw(context, name, emptyList(), isLarge = false, nameSp = 16f)

    fun draw(context: Context, name: String, lines: List<String>, isLarge: Boolean, nameSp: Float = 14f): ByteArray {
        val metrics = context.resources.displayMetrics
        val screen = minOf(metrics.widthPixels, metrics.heightPixels)
        val width = (screen - SIDE_SPACE_DP * metrics.density).coerceIn(160 * metrics.density, MAX_WIDTH_DP * metrics.density).toInt()
        val color = if (isDark()) 0xFFFFFF else 0x1B1B1F

        fun layout(text: String, alpha: Int, isBold: Boolean, maxRows: Int, sp: Float = 14f): StaticLayout {
            val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
                textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, metrics)
                typeface = if (isBold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                this.color = (alpha shl 24) or color
            }
            return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .setMaxLines(maxRows)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build()
        }

        val title = layout(name.replace('\n', ' '), 0xFF, isBold = true, maxRows = 1, sp = nameSp)
        val body = ArrayDeque<StaticLayout>()
        if (!isLarge) {
            lines.lastOrNull()?.let { body += layout(it, 0xCC, isBold = false, maxRows = 1) }
        } else {
            // The newest ones matter most, so older ones only get the rows that are left.
            var rows = MAX_ROWS
            for (line in lines.asReversed()) {
                if (rows <= 0) break
                val next = layout(line, 0xCC, isBold = false, maxRows = if (lines.size == 1) rows else minOf(rows, 2))
                body.addFirst(next)
                rows -= next.lineCount
            }
        }

        val gap = 2 * metrics.density
        val height = (title.height + body.sumOf { it.height } + gap * body.size).toInt() + 1
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            title.draw(canvas)
            canvas.translate(0f, title.height.toFloat())
            for (part in body) {
                canvas.translate(0f, gap)
                part.draw(canvas)
                canvas.translate(0f, part.height.toFloat())
            }
            return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    /** The phone's own dark mode, not the app's theme. Before Android 10 notifications were always light. */
    private fun isDark(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
        Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
}
