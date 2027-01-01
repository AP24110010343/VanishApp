package com.example.vanish

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkRulesTest {
    private val rules = NetworkRules()

    @Test
    fun `a normal start is left alone, and repeated reports change nothing`() {
        assertFalse(rules.onWorking(1, isBusy = true))
        assertFalse(rules.onWorking(1, isBusy = true))
        assertFalse(rules.onWorking(1, isBusy = false))
    }

    @Test
    fun `starting without internet connects as soon as it comes`() = assertTrue(rules.onWorking(1, isBusy = false))

    @Test
    fun `internet coming back reconnects once`() {
        rules.onWorking(1, isBusy = true)
        rules.onLost(1)
        assertTrue(rules.onWorking(1, isBusy = false))
        assertFalse(rules.onWorking(1, isBusy = true))
    }

    @Test
    fun `changing from Wi-Fi to mobile reconnects even if the old connection looks alive`() {
        rules.onWorking(1, isBusy = true)
        assertTrue(rules.onWorking(2, isBusy = true))
        rules.onLost(1) // the old network ends later and must not count
        assertFalse(rules.onWorking(2, isBusy = true))
    }
}
