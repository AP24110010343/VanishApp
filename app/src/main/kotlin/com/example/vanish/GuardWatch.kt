package com.example.vanish

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/**
 * How one person usually does something, as the average and spread of two timings. It judges small groups of actions
 * instead of single ones, and slowly follows the person as their habits change.
 */
class Rhythm(private val groupSize: Int) {
    private var sumA = 0.0
    private var sumB = 0.0
    private var count = 0
    private var strikes = 0
    private var trustedGroups = 0

    private var groups = 0
    private var meanA = 0.0
    private var meanB = 0.0
    private var varianceA = 0.0
    private var varianceB = 0.0

    val isLearning: Boolean get() = groups < LEARN_GROUPS

    /** Returns true if the last actions don't look like this person's. */
    fun add(a: Double, b: Double): Boolean {
        sumA += ln(a)
        sumB += ln(b)
        if (++count < groupSize) return false
        val groupA = sumA / count
        val groupB = sumB / count
        clearGroup()

        if (isLearning || trustedGroups > 0) {
            if (trustedGroups > 0) trustedGroups--
            learn(groupA, groupB)
            return false
        }
        val offA = (groupA - meanA) / sqrt(varianceA).coerceIn(LEAST_SPREAD, MOST_SPREAD)
        val offB = (groupB - meanB) / sqrt(varianceB).coerceIn(LEAST_SPREAD, MOST_SPREAD)
        val distance = sqrt((offA * offA + offB * offB) / 2)
        // One odd group happens to everybody. Two close together, or a very odd one, do not.
        strikes = when {
            distance >= VERY_ODD -> ALARM
            distance >= ODD -> strikes + 1
            strikes < ALARM && distance < FITS -> 0
            else -> strikes
        }
        // Nothing odd is learned, so someone else can't teach it their own habits.
        if (strikes == 0) learn(groupA, groupB)
        return strikes >= ALARM
    }

    /** Starts over with the current actions. The next groups after [isProven] are known to be the owner's. */
    fun restart(isProven: Boolean) {
        clearGroup()
        strikes = 0
        if (isProven) trustedGroups = TRUSTED_GROUPS
    }

    fun save(): String = listOf(groups, meanA, varianceA, meanB, varianceB).joinToString(",")

    fun load(saved: String) {
        val v = saved.split(',').mapNotNull { it.toDoubleOrNull() }
        if (v.size != 5 || v.any { !it.isFinite() } || v[0] < 0 || v[2] < 0 || v[4] < 0) return
        groups = v[0].toInt()
        meanA = v[1]
        varianceA = v[2]
        meanB = v[3]
        varianceB = v[4]
    }

    private fun clearGroup() {
        sumA = 0.0
        sumB = 0.0
        count = 0
    }

    private fun learn(a: Double, b: Double) {
        val share = max(1.0 / (groups + 1), LEAST_SHARE)
        val stepA = a - meanA
        val stepB = b - meanB
        meanA += share * stepA
        meanB += share * stepB
        varianceA = (1 - share) * (varianceA + share * stepA * stepA)
        varianceB = (1 - share) * (varianceB + share * stepB * stepB)
        if (groups < 1_000) groups++
    }

    companion object {
        const val LEARN_GROUPS = 12
        private const val TRUSTED_GROUPS = 3
        private const val LEAST_SHARE = 0.05
        private const val LEAST_SPREAD = 0.15
        private const val MOST_SPREAD = 0.3
        private const val FITS = 1.4
        private const val ODD = 2.0
        private const val VERY_ODD = 3.2
        private const val ALARM = 2
    }
}

/**
 * Notices when an open chat may be in someone else's hands: they type or swipe differently, or rush back through old
 * messages. It only sees timings, never which letters are typed, and does nothing while nobody touches the screen.
 */
class GuardWatch {
    private val typing = Rhythm(LETTERS)
    private val swiping = Rhythm(SWIPES)
    private var mayDig = false
    private var digStartMs = 0L
    private var dugScreens = 0f

    var isChanged = false
        private set

    /** [sincePreviousMs] and [heldMs] of one letter. */
    fun letter(sincePreviousMs: Long, heldMs: Long): Boolean {
        // Longer gaps are thinking, not typing.
        if (sincePreviousMs !in 30..1_200 || heldMs !in 10..500) return false
        isChanged = true
        return typing.add(sincePreviousMs.toDouble(), heldMs.toDouble())
    }

    fun swipe(durationMs: Long, distanceDp: Float): Boolean {
        if (durationMs !in 15..1_000 || distanceDp < 40f) return false
        isChanged = true
        return swiping.add(durationMs.toDouble(), distanceDp / durationMs.toDouble())
    }

    /** Older messages came into view. */
    fun scrolledBack(screens: Float, nowMs: Long): Boolean {
        if (mayDig) return false
        if (nowMs - digStartMs > DIG_MS) {
            digStartMs = nowMs
            dugScreens = 0f
        }
        dugScreens += screens
        return dugScreens >= DIG_SCREENS
    }

    /** The owner just proved who they are. After an alarm they aren't bothered for the same thing again. */
    fun verified(afterAlarm: Boolean) {
        typing.restart(afterAlarm)
        swiping.restart(afterAlarm)
        mayDig = afterAlarm
        digStartMs = 0L
        dugScreens = 0f
    }

    fun save(): String {
        isChanged = false
        return "${typing.save()};${swiping.save()}"
    }

    fun load(saved: String) {
        val parts = saved.split(';')
        if (parts.size != 2) return
        typing.load(parts[0])
        swiping.load(parts[1])
    }

    companion object {
        const val AWAY_MS = 120_000L
        const val LETTERS = 20
        const val SWIPES = 6
        private const val DIG_MS = 15_000L
        private const val DIG_SCREENS = 6f
    }
}
