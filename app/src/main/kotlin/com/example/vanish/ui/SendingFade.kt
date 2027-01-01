package com.example.vanish.ui

/** Timing of the light that sweeps over a message until it is sent. Times are in milliseconds. */
class SendingFade {
    private var messageId: String? = null
    private var startedAt = 0L
    private var endsAt = NEVER
    private var active = false

    /** Returns true if the message has to be drawn again. */
    fun update(id: String, isSending: Boolean, now: Long): Boolean {
        if (id != messageId) { // the row now shows another message
            val wasActive = active
            messageId = id
            active = isSending
            startedAt = now
            endsAt = NEVER
            return active || wasActive
        }
        if (isSending) {
            if (active && endsAt == NEVER) return false
            if (!active) startedAt = now
            active = true
            endsAt = NEVER
            return true
        }
        if (!active || endsAt != NEVER) return false
        endsAt = maxOf(now, startedAt + MIN_VISIBLE_MS) + FADE_OUT_MS
        return true
    }

    /** How much the message is dimmed away from the light, from 0 (normal) to [DIM]. */
    fun dim(now: Long): Float {
        if (!active) return 0f
        if (endsAt == NEVER) return DIM
        if (now >= endsAt) {
            active = false
            return 0f
        }
        return DIM * ((endsAt - now).toFloat() / FADE_OUT_MS).coerceAtMost(1f)
    }

    /** Position of the light: 0 is just left of the message, 1 is just right of it. */
    fun position(now: Long): Float = Math.floorMod(now - startedAt, SWEEP_MS) / SWEEP_MS.toFloat()

    companion object {
        const val DIM = 0.7f
        const val SWEEP_MS = 1200L
        const val FADE_OUT_MS = 220L
        /** Most messages leave almost at once; without this the effect would only be a flicker. */
        const val MIN_VISIBLE_MS = 450L
        private const val NEVER = Long.MAX_VALUE
    }
}
