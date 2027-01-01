package com.example.vanish.ui

import kotlin.math.abs
import kotlin.math.sign

/** Decides where a swiped stack of pages comes to rest. Up is negative, and 1 is the height of one page. */
object StackSwipe {
    private const val FAR_ENOUGH = 0.35f
    private const val FAST_ENOUGH = 4f

    /** -1 for the next page, 1 for the previous one, 0 to stay. [speed] is in pages per second. */
    fun target(offset: Float, speed: Float): Int = when {
        offset == 0f -> 0
        abs(speed) >= FAST_ENOUGH -> if (sign(speed) == sign(offset)) sign(offset).toInt() else 0
        abs(offset) >= FAR_ENOUGH -> sign(offset).toInt()
        else -> 0
    }

    /** The page after a swipe. The stack goes round, so there is always a next and a previous one. */
    fun pageAfter(page: Int, target: Int, count: Int): Int = if (count == 0) 0 else Math.floorMod(page - target, count)
}
