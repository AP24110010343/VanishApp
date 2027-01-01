package com.example.vanish.ui

/** When the typing cursor is on: half a second on, half a second off, starting with on. */
object CaretBlink {
    const val HALF_MS = 500L

    fun isOn(sinceLastMoveMs: Long): Boolean = sinceLastMoveMs.coerceAtLeast(0L) / HALF_MS % 2L == 0L

    /** Time until the cursor next turns on or off. */
    fun nextChangeMs(sinceLastMoveMs: Long): Long = HALF_MS - sinceLastMoveMs.coerceAtLeast(0L) % HALF_MS
}
