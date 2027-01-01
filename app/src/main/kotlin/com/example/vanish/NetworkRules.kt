package com.example.vanish

/**
 * Decides when to reconnect right away instead of waiting for the next retry: when working internet comes back,
 * and when the phone moves to another network, where the old connection is dead without anyone noticing.
 */
class NetworkRules {
    private var isFirst = true
    private var working: Long? = null

    /** [isBusy]: connected, or connecting right now. */
    @Synchronized
    fun onWorking(network: Long, isBusy: Boolean): Boolean {
        val reconnect = network != working && (!isFirst || !isBusy)
        isFirst = false
        working = network
        return reconnect
    }

    @Synchronized
    fun onLost(network: Long) {
        if (working == network) working = null
    }
}
