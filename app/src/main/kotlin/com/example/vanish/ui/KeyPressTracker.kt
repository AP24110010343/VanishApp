package com.example.vanish.ui

/** One key as the fingers see it. */
interface TypingKey {
    /** Letters type the moment they are touched. Space and Enter wait for the finger to lift. */
    val typesOnTouch: Boolean
    fun type()
    fun showHeld(held: Boolean)
}

/**
 * Turns finger movements into typed keys, in the order the keys were touched. When typing fast the next finger
 * lands before the last one lifts, so a key still waiting for its finger to lift is typed first.
 */
class KeyPressTracker {
    private class Press(val key: TypingKey, var done: Boolean)

    private val presses = LinkedHashMap<Int, Press>()

    /** Call before looking up the key for a finger that just landed. */
    fun typeWaiting() = presses.values.toList().forEach(::finish)

    fun down(finger: Int, key: TypingKey) {
        typeWaiting()
        presses.remove(finger)?.key?.showHeld(false)
        presses[finger] = Press(key, done = key.typesOnTouch)
        key.showHeld(true)
        if (key.typesOnTouch) key.type()
    }

    fun up(finger: Int) {
        val press = presses.remove(finger) ?: return
        press.key.showHeld(false)
        finish(press)
    }

    /** The finger did something else, like sliding along the space bar to move the cursor. */
    fun useUp(finger: Int) {
        presses[finger]?.done = true
    }

    fun isWaiting(finger: Int): Boolean = presses[finger]?.done == false

    fun keyOf(finger: Int): TypingKey? = presses[finger]?.key

    fun cancel() {
        val held = presses.values.toList()
        presses.clear()
        held.forEach { it.key.showHeld(false) }
    }

    private fun finish(press: Press) {
        if (press.done) return
        press.done = true
        press.key.type()
    }

    companion object {
        /** A key's edges, in the same units as the touch. */
        data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int)

        /** The key under the touch or else the closest one, so the gaps between keys are never dead. */
        fun nearest(boxes: List<Box>, x: Float, y: Float): Int {
            fun outside(at: Float, from: Int, to: Int) = maxOf(from - at, at - to, 0f)
            return boxes.indices
                .filter { boxes[it].right > boxes[it].left && boxes[it].bottom > boxes[it].top }
                .minWithOrNull(
                    // The row first: a touch beside a short row still means that row.
                    compareBy({ outside(y, boxes[it].top, boxes[it].bottom) }, { outside(x, boxes[it].left, boxes[it].right) })
                ) ?: -1
        }
    }
}
