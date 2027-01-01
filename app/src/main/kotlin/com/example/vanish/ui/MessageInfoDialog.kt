package com.example.vanish.ui

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.doOnLayout
import com.example.vanish.CustomizationStorage
import com.example.vanish.Message
import com.example.vanish.R

/**
 * Shows when a sent message arrived and was read, or when a received one came in, with the chat blurred behind it.
 * [text] must already be covered if the message is covered in the chat.
 */
class MessageInfoDialog(
    private val activity: Activity,
    private val blurred: View,
    private val bubble: View,
    private val message: Message,
    private val text: CharSequence?,
    private val photo: Bitmap?,
    private val forceRead: ForceRead?
) : Dialog(activity, R.style.MessageInfoDialog) {

    val messageId: String get() = message.messageId
    private var blurAnimator: ValueAnimator? = null
    private var blur = 0f
    private var isClosing = false

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(R.layout.dialog_message_info)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            WindowCompat.setDecorFitsSystemWindows(this, false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                attributes = attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            if (CustomizationStorage.isStealthModeEnabled(activity)) addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        findViewById<View>(R.id.message_info_root).apply {
            setOnClickListener { cancel() }
            // Older phones cannot blur, so there a darker layer hides the chat instead.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) setBackgroundColor(0xE0000000.toInt())
        }
        findViewById<View>(R.id.message_info_card).setOnClickListener { } // a tap on the card does not close it
        findViewById<TextView>(R.id.tv_info_message).apply {
            text = this@MessageInfoDialog.text
            if (!message.fromMe) setBackgroundResource(R.drawable.bg_message_left)
            if (forceRead != null) {
                setTextColor(forceRead.ink)
                background = forceRead.over(background)
            }
            visibility = if (photo == null) View.VISIBLE else View.GONE
        }
        // On the side where the message is.
        findViewById<LinearLayout>(R.id.message_info_content).gravity = if (message.fromMe) Gravity.END else Gravity.START
        findViewById<ImageView>(R.id.iv_info_photo).apply {
            setImageBitmap(photo)
            clipToOutline = true
            visibility = if (photo != null) View.VISIBLE else View.GONE
        }
        setOnDismissListener {
            blurAnimator?.cancel()
            setBlur(0f)
        }
    }

    fun bind(message: Message) {
        if (!message.fromMe) {
            bindRow(R.id.row_delivered, R.drawable.ic_status_delivered, "Received", MessageStatus.Step(true, message.creationTime))
            findViewById<View>(R.id.row_read).visibility = View.GONE
            return
        }
        val status = MessageStatus.of(message)
        bindRow(R.id.row_delivered, R.drawable.ic_status_delivered, "Delivered", status.delivered)
        bindRow(R.id.row_read, R.drawable.ic_status_read, "Read", status.read)
    }

    private fun bindRow(rowId: Int, icon: Int, label: String, step: MessageStatus.Step) {
        val row = findViewById<View>(rowId)
        row.findViewById<ImageView>(R.id.iv_status).apply {
            setImageResource(icon)
            isSelected = step.done
        }
        row.findViewById<TextView>(R.id.tv_status_label).text = label
        row.findViewById<TextView>(R.id.tv_status_time).text = step.time?.let { MessageStatus.timeText(it) } ?: "Not yet"
        row.alpha = if (step.done) 1f else 0.5f
    }

    override fun show() {
        ScreenShield.protect(this)
        super.show()
        val root = findViewById<FrameLayout>(R.id.message_info_root)
        val content = findViewById<View>(R.id.message_info_content)
        root.alpha = 0f
        root.doOnLayout {
            // Opens where the message is, moved up or down only as far as needed to fit on the screen.
            val rootAt = IntArray(2).also(root::getLocationOnScreen)
            val bubbleAt = IntArray(2).also(bubble::getLocationOnScreen)
            val margin = 48f * context.resources.displayMetrics.density
            val lowest = root.height - content.height - margin
            content.translationY = (bubbleAt[1] - rootAt[1]).toFloat().coerceAtMost(lowest).coerceAtLeast(margin)
            content.pivotX = if (message.fromMe) content.width.toFloat() else 0f
            content.pivotY = 0f
            content.scaleX = 0.92f
            content.scaleY = 0.92f
            content.animate().scaleX(1f).scaleY(1f).setDuration(OPEN_MS).setInterpolator(AnimationUtils.IOS_INTERPOLATOR).start()
            root.animate().alpha(1f).setDuration(OPEN_MS).start()
            animateBlur(MAX_BLUR_DP * context.resources.displayMetrics.density)
        }
    }

    /** Closes with a short fade. [dismiss] closes at once, for when the chat is being locked or left. */
    override fun cancel() {
        if (isClosing) return
        isClosing = true
        animateBlur(0f)
        findViewById<View>(R.id.message_info_root).animate().alpha(0f).setDuration(CLOSE_MS)
            .withEndAction { if (isShowing) dismiss() }.start()
    }

    private fun animateBlur(target: Float) {
        blurAnimator?.cancel()
        blurAnimator = ValueAnimator.ofFloat(blur, target).apply {
            duration = if (target > 0f) OPEN_MS else CLOSE_MS
            addUpdateListener { setBlur(it.animatedValue as Float) }
            start()
        }
    }

    private fun setBlur(radius: Float) {
        blur = radius
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        blurred.setRenderEffect(
            if (radius < 1f) null else RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
        )
    }

    private companion object {
        const val OPEN_MS = 200L
        const val CLOSE_MS = 130L
        const val MAX_BLUR_DP = 18f
    }
}
