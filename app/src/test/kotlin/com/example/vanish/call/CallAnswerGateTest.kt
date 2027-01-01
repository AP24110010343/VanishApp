package com.example.vanish.call

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAnswerGateTest {
    @Test
    fun connectionChecksBeforeTheAnswerDoNotCostTheCall() {
        val gate = CallAnswerGate().apply { callPlaced() }
        // "connecting" and even "failed" may be reported now; both are ignored while waiting.
        assertTrue(gate.isWaiting)
        assertTrue(gate.isWaiting)
        assertTrue("the real answer must still be used", gate.takeAnswer())
        assertFalse("from now on connection reports count", gate.isWaiting)
    }

    @Test
    fun repeatedAnswerIsNotAppliedTwice() {
        val gate = CallAnswerGate().apply { callPlaced() }
        assertTrue(gate.takeAnswer())
        assertFalse(gate.takeAnswer())
    }

    @Test
    fun answerIsRefusedWhenWeDidNotCall() = assertFalse(CallAnswerGate().takeAnswer())

    @Test
    fun answerIsRefusedAfterSwitchingToTheirCall() {
        val gate = CallAnswerGate().apply { callPlaced(); reset() }
        assertFalse(gate.isWaiting)
        assertFalse(gate.takeAnswer())
    }

    @Test
    fun nextCallWaitsForItsOwnAnswer() {
        val gate = CallAnswerGate().apply { callPlaced() }
        gate.takeAnswer()
        gate.reset()
        gate.callPlaced()
        assertTrue(gate.isWaiting)
        assertTrue(gate.takeAnswer())
    }
}
