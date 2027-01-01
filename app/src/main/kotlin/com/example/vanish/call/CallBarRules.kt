package com.example.vanish.call

/** What the chat's top bar shows of a running call. */
enum class CallBarMode {
    NONE,
    /** Name, time and a button to hang up. */
    SLIM,
    /** The other person's video, with yours in the small circle. */
    VIDEO,
    /** "Call ended", for a moment. */
    ENDED;

    companion object {
        /** [wasShown] is true if the bar was showing this call just before. */
        fun of(state: CallManager.CallState, isVideo: Boolean, isThisChat: Boolean, wasShown: Boolean): CallBarMode = when (state) {
            CallManager.CallState.IDLE, CallManager.CallState.INCOMING_RINGING -> NONE
            CallManager.CallState.ENDED -> if (wasShown) ENDED else NONE
            CallManager.CallState.CONNECTED -> if (!isThisChat) NONE else if (isVideo) VIDEO else SLIM
            CallManager.CallState.OUTGOING_RINGING, CallManager.CallState.CONNECTING -> if (isThisChat) SLIM else NONE
        }
    }
}

/** Fits an upright picture into the wide, low bar so that the face stays in view. */
data class FaceCrop(val height: Int, val top: Int) {
    companion object {
        /** In a video call the face is usually a little above the middle. */
        private const val FACE_AT = 0.42f

        /** The picture is as wide as the bar. [top] is where it starts, 0 or less, so the bar is always filled. */
        fun of(barWidth: Int, barHeight: Int, frameWidth: Int, frameHeight: Int): FaceCrop {
            if (barWidth <= 0 || barHeight <= 0 || frameWidth <= 0 || frameHeight <= 0) return FaceCrop(barHeight, 0)
            val height = (barWidth.toLong() * frameHeight / frameWidth).toInt()
            if (height <= barHeight) return FaceCrop(barHeight, 0)
            return FaceCrop(height, (barHeight / 2f - height * FACE_AT).toInt().coerceIn(barHeight - height, 0))
        }
    }
}
