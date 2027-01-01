package com.example.vanish.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.ConnectivityManager
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.ColorUtils
import com.example.vanish.R
import com.example.vanish.SocketHandler

/**
 * Pill meter with dark bars, in the colours of the theme:
 *  - Centered horizontal pill track (full pill radius).
 *  - 10 fixed-height vertical rounded bars filling left-to-right.
 *  - Without a connection one deep red bar stays, so the meter never looks empty.
 *  - Zero text clutter, zero allocations in [onDraw], auto-pauses when backgrounded.
 */
class ServerMonitorGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private enum class NetState { LIVE, SYNC, OFF }

    private val density = context.resources.displayMetrics.density
    private val totalBars = 10
    private var filledBars = OFF_BARS
    private var currentState = NetState.OFF
    private var isTicking = false
    private var syncDir = 1

    @Volatile
    private var pulseRemaining = 0

    // Connecting looks like connected, only fainter.
    private val liveTrack = VanishTheme.color(context, R.attr.vanishBarsTrackColor)
    private val liveBars = VanishTheme.color(context, R.attr.vanishBarsColor)
    private val syncTrack = ColorUtils.blendARGB(liveTrack, liveBars, 0.15f)
    private val syncBars = ColorUtils.blendARGB(liveBars, liveTrack, 0.26f)

    private val trackRect = RectF()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val trackStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x1FFFFFFF
        style = Paint.Style.STROKE
        strokeWidth = 0.8f * density
    }

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isTicking) return
            stepMeter()
            invalidate()
            postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    init {
        contentDescription = "Live relay server monitor"
    }

    /** Brief left-to-right burst when tapped or on real relay activity. */
    fun recordActivityPulse(strength: Float = 1.0f) {
        if (currentState == NetState.OFF) return
        pulseRemaining = if (strength > 0.5f) 4 else 2
    }

    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private var hasNetwork = true
    private var ticksToNetworkCheck = 0

    private fun resolveState(): NetState = when {
        !checkNetwork() -> NetState.OFF
        SocketHandler.isAuthenticated() -> NetState.LIVE
        SocketHandler.isConnected() -> NetState.SYNC
        else -> NetState.OFF
    }

    /** The relay connection only notices a lost network after a while; the phone knows at once. */
    private fun checkNetwork(): Boolean {
        if (ticksToNetworkCheck-- <= 0) {
            ticksToNetworkCheck = NETWORK_CHECK_TICKS
            hasNetwork = connectivity == null || connectivity.activeNetwork != null
        }
        return hasNetwork
    }

    private fun stepMeter() {
        currentState = resolveState()
        if (currentState == NetState.OFF) pulseRemaining = 0
        if (pulseRemaining > 0) {
            pulseRemaining--
            filledBars = totalBars
            return
        }

        when (currentState) {
            NetState.LIVE -> {
                // Organic real-time left-to-right fluctuation (never a mechanical loop)
                val step = when (kotlin.random.Random.nextInt(10)) {
                    0, 1 -> -1
                    2, 3 -> 1
                    4 -> -2
                    5 -> 2
                    else -> 0
                }
                filledBars = (filledBars + step).coerceIn(totalBars - 3, totalBars)
            }
            NetState.SYNC -> {
                // Smooth left-to-right fill progression (1..10)
                filledBars += syncDir
                if (filledBars >= totalBars) {
                    filledBars = totalBars
                    syncDir = -1
                } else if (filledBars <= 1) {
                    filledBars = 1
                    syncDir = 1
                }
            }
            NetState.OFF -> {
                filledBars = OFF_BARS
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Minimal bold centered pill track
        val pillH = (h - 2f * density).coerceIn(22f * density, 28f * density)
        val maxPillW = (w - 10f * density).coerceAtLeast(60f * density)
        val targetPillW = (146f * density).coerceAtMost(maxPillW)
        val pillLeft = (w - targetPillW) * 0.5f
        val pillTop = (h - pillH) * 0.5f
        val pillRadius = pillH * 0.5f

        trackPaint.color = when (currentState) {
            NetState.LIVE -> liveTrack
            NetState.SYNC -> syncTrack
            NetState.OFF -> 0xFF2B2324.toInt()
        }
        barPaint.color = when (currentState) {
            NetState.LIVE -> liveBars
            NetState.SYNC -> syncBars
            NetState.OFF -> 0xFFA3262A.toInt()
        }

        trackRect.set(pillLeft, pillTop, pillLeft + targetPillW, pillTop + pillH)
        canvas.drawRoundRect(trackRect, pillRadius, pillRadius, trackPaint)
        canvas.drawRoundRect(trackRect, pillRadius, pillRadius, trackStrokePaint)

        // 10 bold rounded vertical bars inside the pill
        val innerPadX = 12f * density
        val innerPadY = 5.0f * density
        val barsAreaW = (targetPillW - innerPadX * 2f).coerceAtLeast(20f * density)
        val barTop = pillTop + innerPadY
        val barBottom = pillTop + pillH - innerPadY

        val slotW = barsAreaW / totalBars
        val barW = (slotW * 0.58f).coerceAtLeast(2.8f * density)
        val barRadius = barW * 0.42f
        val barOffset = (slotW - barW) * 0.5f

        val countToDraw = filledBars.coerceIn(0, totalBars)
        for (i in 0 until countToDraw) {
            val left = pillLeft + innerPadX + i * slotW + barOffset
            canvas.drawRoundRect(left, barTop, left + barW, barBottom, barRadius, barRadius, barPaint)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startTicks()
    }

    override fun onDetachedFromWindow() {
        stopTicks()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && windowVisibility == VISIBLE && isAttachedToWindow) {
            startTicks()
        } else {
            stopTicks()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE && this.visibility == VISIBLE && isAttachedToWindow) {
            startTicks()
        } else {
            stopTicks()
        }
    }

    private fun startTicks() {
        if (isTicking) return
        isTicking = true
        ticksToNetworkCheck = 0
        currentState = resolveState()
        filledBars = when (currentState) {
            NetState.LIVE -> totalBars
            NetState.SYNC -> 5
            NetState.OFF -> OFF_BARS
        }
        post(tickRunnable)
    }

    private fun stopTicks() {
        isTicking = false
        removeCallbacks(tickRunnable)
    }

    companion object {
        private const val TICK_INTERVAL_MS = 220L
        private const val NETWORK_CHECK_TICKS = 4 // about once a second
        private const val OFF_BARS = 1
    }
}
