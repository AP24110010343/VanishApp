package com.example.vanish.call

import com.example.vanish.call.CallManager.CallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CallBarRulesTest {
    private fun mode(state: CallState, isVideo: Boolean = true, isThisChat: Boolean = true, wasShown: Boolean = false) =
        CallBarMode.of(state, isVideo, isThisChat, wasShown)

    @Test
    fun `video shows only once connected, and only in the chat of that person`() {
        assertEquals(CallBarMode.VIDEO, mode(CallState.CONNECTED))
        assertEquals(CallBarMode.SLIM, mode(CallState.CONNECTED, isVideo = false))
        assertEquals(CallBarMode.SLIM, mode(CallState.OUTGOING_RINGING))
        assertEquals(CallBarMode.SLIM, mode(CallState.CONNECTING))
        for (state in CallState.values()) assertEquals(
            if (state == CallState.ENDED) CallBarMode.ENDED else CallBarMode.NONE, mode(state, isThisChat = false, wasShown = true)
        )
    }

    @Test
    fun `a call that rings or is over takes no room`() {
        assertEquals(CallBarMode.NONE, mode(CallState.IDLE, wasShown = true))
        assertEquals(CallBarMode.NONE, mode(CallState.INCOMING_RINGING))
        assertEquals(CallBarMode.NONE, mode(CallState.ENDED))
        assertEquals(CallBarMode.ENDED, mode(CallState.ENDED, wasShown = true))
    }

    @Test
    fun `the picture always fills the bar and shows the face`() {
        for ((w, h) in listOf(720 to 1280, 1280 to 720, 480 to 640, 640 to 640, 1080 to 2400)) for (bar in listOf(128, 264, 396)) {
            val crop = FaceCrop.of(880, bar, w, h)
            assertTrue(crop.top <= 0 && crop.top + crop.height >= bar)
        }
        val upright = FaceCrop.of(880, 370, 720, 1280)
        val face = upright.top + upright.height * 0.42f
        assertEquals(185f, face, 1f)
        assertEquals(FaceCrop(370, 0), FaceCrop.of(880, 370, 0, 0))
    }
}
