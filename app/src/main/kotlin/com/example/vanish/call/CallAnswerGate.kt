package com.example.vanish.call

/**
 * Knows whether the other phone has answered our call yet, and lets exactly one answer through.
 *
 * On the same Wi-Fi the other phone's first connection checks reach us directly, often before its answer has made
 * the trip through the relay. WebRTC then already reports "connecting" (or "failed", if the answer takes long).
 * That must neither count as an answer nor make us drop the real one, so this never looks at the connection state.
 */
class CallAnswerGate {
    /** We called and have no answer yet, so reports about the connection don't mean anything. */
    var isWaiting = false
        private set

    fun callPlaced() {
        isWaiting = true
    }

    /** @return true for the first answer only. Applying a second one would break the running call. */
    fun takeAnswer(): Boolean = isWaiting.also { isWaiting = false }

    fun reset() {
        isWaiting = false
    }
}
