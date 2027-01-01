package com.example.vanish

import org.junit.Assert.*
import org.junit.Test

class StrangerRulesTest {
    private val friend = Contact(name = "A", id = "friend", symbolId = 1)
    private fun stranger(id: Int) = Contact(name = "Unknown Agent", id = "stranger$id", symbolId = 1, isUnknown = true)

    @Test fun `only people the user knows can call`() {
        assertTrue(StrangerRules.mayCall(friend))
        assertFalse(StrangerRules.mayCall(stranger(1)))
        assertFalse("a deleted contact", StrangerRules.mayCall(null))
        assertTrue("named by the user", StrangerRules.mayCall(stranger(1).copy(isRenamedByUser = true)))
    }

    @Test fun `strangers can't find out when the phone is on`() {
        assertTrue(StrangerRules.mayGetReceipts(friend))
        assertFalse(StrangerRules.mayGetReceipts(stranger(1)))
        assertFalse("their very first message", StrangerRules.mayGetReceipts(null))
    }

    @Test fun `strangers can't flood the contact list, and friends don't count`() {
        val friends = List(500) { friend.copy(id = "f$it") }
        assertTrue(StrangerRules.mayStartChat(friends + List(StrangerRules.MAX_STRANGERS - 1) { stranger(it) }))
        assertFalse(StrangerRules.mayStartChat(friends + List(StrangerRules.MAX_STRANGERS) { stranger(it) }))
    }
}
