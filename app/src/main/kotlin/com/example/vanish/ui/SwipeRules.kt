package com.example.vanish.ui

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sign

/** When a swiped message is deleted or answered, and how it moves. Distances are in dp, speeds in dp per second. */
object SwipeRules {
    /** Part of the row's width after which letting go always counts. */
    const val THRESHOLD = 0.28f
    private const val FLICK_SPEED = 450f
    private const val FLICK_MIN_DISTANCE = 24f
    private const val MAX_REPLY_DISTANCE = 82f
    private const val FLY_MIN_MS = 110f
    private const val FLY_MAX_MS = 220f

    /** A long enough drag counts, and so does a short quick flick. Flicking back always cancels. */
    fun counts(offset: Float, speed: Float, width: Float): Boolean {
        val forward = speed * sign(offset)
        return when {
            forward < -FLICK_SPEED -> false
            abs(offset) >= width * THRESHOLD -> true
            else -> forward >= FLICK_SPEED && abs(offset) >= FLICK_MIN_DISTANCE
        }
    }

    /** A reply only pulls the message a little way, with growing resistance. */
    fun replyOffset(offset: Float): Float =
        sign(offset) * MAX_REPLY_DISTANCE * (1f - exp(-abs(offset) / (MAX_REPLY_DISTANCE * 1.15f)))

    /**
     * Time to leave the screen. The movement slows down evenly, which starts at twice its average speed,
     * so this is the time in which it starts exactly as fast as the finger was moving.
     */
    fun flyMs(distance: Float, speed: Float): Long =
        (2000f * distance / abs(speed).coerceAtLeast(1f)).coerceIn(FLY_MIN_MS, FLY_MAX_MS).toLong()
}
