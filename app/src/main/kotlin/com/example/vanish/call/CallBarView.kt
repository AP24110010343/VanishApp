package com.example.vanish.call

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.TextUtils
import android.text.format.DateUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.updateLayoutParams
import com.example.vanish.R
import com.example.vanish.ui.AnimationUtils
import com.example.vanish.ui.Motion
import com.example.vanish.ui.VanishTheme

/**
 * The running call inside the chat's top bar, so you can write while you talk: their video fills the bar, yours sits
 * in the circle where the dot normally is. A tap opens the call again. The call itself still belongs to [CallActivity].
 */
class CallBarView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {

    var onOpenCall: (() -> Unit)? = null
    var onBack: (() -> Unit)? = null

    /** The bar this one covers. It grows while there is video. */
    var header: ViewGroup? = null

    var mode = CallBarMode.NONE
        private set

    private var remoteVideo: TextureViewRenderer? = null
    private var localVideo: TextureViewRenderer? = null
    private var frameWidth = 0
    private var frameHeight = 0
    private var heightAnimator: ValueAnimator? = null

    private val shade = View(context).apply {
        // Keeps the white text readable on any picture.
        background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x59000000, 0x14000000, 0x99000000.toInt())
        )
    }
    private val back = ImageButton(context).apply {
        setImageResource(R.drawable.ic_chat_back_clean)
        setBackgroundColor(Color.TRANSPARENT)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(5), dp(5), dp(5), dp(5))
        contentDescription = "Back"
        setOnClickListener { onBack?.invoke() }
    }
    private val name = text(17f, "sans-serif-medium")
    private val status = text(13f, "sans-serif")
    private val texts = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(name)
        addView(status)
    }
    private val cameraOff = ImageView(context).apply {
        setImageResource(R.drawable.ic_call_video_off)
        contentDescription = "Your camera is off"
    }
    private val self = FrameLayout(context).apply {
        background = oval(VanishTheme.color(context, R.attr.vanishRaisedColor))
        foreground = oval(Color.TRANSPARENT).apply { setStroke(dp(2), 0x66FFFFFF) }
        outlineProvider = ViewOutlineProvider.BACKGROUND
        clipToOutline = true
        addView(cameraOff, LayoutParams(dp(22), dp(22), Gravity.CENTER))
    }
    private val hangUp = ImageButton(context).apply {
        setImageResource(R.drawable.ic_call_end_phone)
        imageTintList = ColorStateList.valueOf(0xFFFF3B30.toInt())
        background = oval(VanishTheme.color(context, R.attr.vanishInsetColor))
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(9), dp(9), dp(9), dp(9))
        contentDescription = "End call"
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            CallManager.endCall(context)
        }
    }
    private val clock = object : Runnable {
        override fun run() {
            showStatus()
            if (isAttachedToWindow && (mode == CallBarMode.SLIM || mode == CallBarMode.VIDEO)) postDelayed(this, 1000)
        }
    }

    init {
        visibility = GONE
        isClickable = true
        setBackgroundColor(VanishTheme.color(context, R.attr.vanishIslandColor))
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) =
                outline.setRoundRect(0, 0, view.width, view.height, dp(32).toFloat())
        }
        clipToOutline = true
        contentDescription = "Return to call"
        setOnClickListener { onOpenCall?.invoke() }
        addView(shade, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(back, LayoutParams(dp(34), dp(34)).apply { marginStart = dp(20); topMargin = dp(15) })
        addView(texts, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(self, LayoutParams(dp(56), dp(56), Gravity.END or Gravity.TOP).apply { marginEnd = dp(10); topMargin = dp(10) })
        addView(hangUp, LayoutParams(dp(42), dp(42)))
        AnimationUtils.applyIosScaleEffect(back)
        AnimationUtils.applyIosScaleEffect(hangUp)
    }

    fun setName(text: CharSequence) {
        name.text = text
    }

    /** Call this whenever anything about the call changes. Repeating it changes nothing. */
    fun show(newMode: CallBarMode, isCameraOn: Boolean) {
        if (newMode == CallBarMode.ENDED && mode == CallBarMode.VIDEO) {
            // The last picture stays while it says that the call is over.
            mode = newMode
            hangUp.visibility = GONE
            self.visibility = GONE
            keepScreenOn = false
            showStatus()
            return
        }
        val before = mode
        mode = newMode
        if (newMode == CallBarMode.NONE) {
            if (before != CallBarMode.NONE) hide()
            return
        }
        val isVideo = newMode == CallBarMode.VIDEO
        if (isVideo) startVideo() else stopVideo()
        localVideo?.visibility = if (isCameraOn) VISIBLE else GONE
        cameraOff.visibility = if (isCameraOn) GONE else VISIBLE
        if (before != newMode) {
            keepScreenOn = isVideo
            arrange(isVideo)
            appear(if (isVideo) dp(VIDEO_HEIGHT_DP) else dp(SLIM_HEIGHT_DP))
        }
        hangUp.visibility = if (newMode == CallBarMode.ENDED) GONE else VISIBLE
        removeCallbacks(clock)
        clock.run()
    }

    /** The screen is no longer visible. The videos belong to whoever shows them next. */
    fun stop() {
        removeCallbacks(clock)
        stopVideo()
        heightAnimator?.cancel()
        animate().cancel()
        mode = CallBarMode.NONE
        keepScreenOn = false
        visibility = GONE
        header?.let {
            it.updateLayoutParams { height = dp(SLIM_HEIGHT_DP) }
            showHeaderContent(true)
        }
    }

    private fun startVideo() {
        if (remoteVideo != null) return
        val egl = CallManager.initEgl(context).eglBaseContext
        val remote = TextureViewRenderer(context).apply {
            init(egl)
            onFrameSizeChanged = { w, h ->
                frameWidth = w
                frameHeight = h
                fitRemote()
            }
        }
        val local = TextureViewRenderer(context).apply { init(egl) }
        addView(remote, 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        self.addView(local, 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        remoteVideo = remote
        localVideo = local
        CallManager.attachRenderers(local, remote)
    }

    private fun stopVideo() {
        val remote = remoteVideo ?: return
        val local = localVideo
        remoteVideo = null
        localVideo = null
        remote.onFrameSizeChanged = null
        if (local != null) {
            CallManager.detachRenderers(local)
            self.removeView(local)
            local.release()
        }
        removeView(remote)
        remote.release()
        frameWidth = 0
        frameHeight = 0
    }

    private fun arrange(isVideo: Boolean) {
        shade.visibility = if (isVideo) VISIBLE else GONE
        self.visibility = if (isVideo) VISIBLE else GONE
        val onColor = if (isVideo) Color.WHITE else VanishTheme.color(context, R.attr.vanishOnSurfaceColor)
        name.setTextColor(onColor)
        status.setTextColor((onColor and 0xFFFFFF) or 0xCC000000.toInt())
        back.imageTintList = ColorStateList.valueOf(onColor)
        cameraOff.imageTintList = ColorStateList.valueOf(VanishTheme.color(context, R.attr.vanishOnSurfaceColor))
        val side = if (isVideo) Gravity.START else Gravity.CENTER_HORIZONTAL
        texts.gravity = side
        texts.updateLayoutParams<LayoutParams> {
            gravity = if (isVideo) Gravity.START or Gravity.BOTTOM else Gravity.CENTER
            marginStart = dp(if (isVideo) 24 else 64)
            marginEnd = dp(if (isVideo) 72 else 64)
            bottomMargin = dp(if (isVideo) 16 else 0)
        }
        hangUp.updateLayoutParams<LayoutParams> {
            gravity = Gravity.END or if (isVideo) Gravity.BOTTOM else Gravity.CENTER_VERTICAL
            marginEnd = dp(if (isVideo) 17 else 12)
            bottomMargin = dp(if (isVideo) 14 else 0)
        }
    }

    private fun appear(targetHeight: Int) {
        showHeaderContent(false)
        if (visibility != VISIBLE) {
            alpha = 0f
            visibility = VISIBLE
        }
        animate().cancel()
        animate().alpha(1f).setDuration(Motion.MEDIUM).withEndAction(null).start()
        growTo(targetHeight)
    }

    private fun hide() {
        keepScreenOn = false
        removeCallbacks(clock)
        showHeaderContent(true)
        animate().cancel()
        animate().alpha(0f).setDuration(Motion.MEDIUM).withEndAction {
            if (mode != CallBarMode.NONE) return@withEndAction
            visibility = GONE
            stopVideo()
        }.start()
        growTo(dp(SLIM_HEIGHT_DP))
    }

    private fun growTo(target: Int) {
        val header = header ?: return
        heightAnimator?.cancel()
        val from = header.layoutParams.height
        if (from == target) return
        heightAnimator = ValueAnimator.ofInt(from, target).apply {
            duration = Motion.SCREEN_ENTER
            interpolator = AnimationUtils.IOS_INTERPOLATOR
            addUpdateListener { header.updateLayoutParams { height = it.animatedValue as Int } }
            start()
        }
    }

    /** What is covered must not be read out or reached by a screen reader. */
    private fun showHeaderContent(isShown: Boolean) {
        val header = header ?: return
        for (i in 0 until header.childCount) header.getChildAt(i).visibility = if (isShown) VISIBLE else INVISIBLE
    }

    private fun showStatus() {
        val since = CallManager.connectedAtElapsedMs
        val label = when {
            mode == CallBarMode.ENDED || CallManager.state.value != CallManager.CallState.CONNECTED || since == 0L ->
                CallManager.statusText.value
            CallManager.isReconnecting.value -> "Reconnecting…"
            else -> DateUtils.formatElapsedTime((SystemClock.elapsedRealtime() - since).coerceAtLeast(0) / 1000)
        }
        if (status.text.toString() != label) status.text = label
    }

    private fun fitRemote() {
        val remote = remoteVideo ?: return
        if (width == 0 || height == 0) return
        val crop = FaceCrop.of(width, height, frameWidth, frameHeight)
        remote.translationY = crop.top.toFloat()
        val wanted = if (crop.top == 0 && crop.height == height) LayoutParams.MATCH_PARENT else crop.height
        if (remote.layoutParams.height != wanted) remote.updateLayoutParams { height = wanted }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        invalidateOutline()
        post { fitRemote() }
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    private fun text(size: Float, family: String) = TextView(context).apply {
        textSize = size
        typeface = android.graphics.Typeface.create(family, android.graphics.Typeface.NORMAL)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        setPadding(0, dp(2), 0, 0)
    }

    private fun oval(fill: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val SLIM_HEIGHT_DP = 64
        const val VIDEO_HEIGHT_DP = 148
    }
}
