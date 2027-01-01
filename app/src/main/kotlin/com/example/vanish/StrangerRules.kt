package com.example.vanish

/** What people we never agreed to talk to may do. Anyone who learns an ID can write to it, so the answer is: little. */
object StrangerRules {
    /** Registering identities is free, so without a limit one attacker could fill the contact list. */
    const val MAX_STRANGERS = 20

    /** True for people the user paired with, or gave a name to. */
    fun isTrusted(contact: Contact?): Boolean = contact != null && (!contact.isUnknown || contact.isRenamedByUser)

    /** A call makes the phone ring, so it is only for people the user knows. Deleted contacts can't call either. */
    fun mayCall(contact: Contact?): Boolean = isTrusted(contact)

    /** Receipts tell the sender when this phone is on and in use. */
    fun mayGetReceipts(contact: Contact?): Boolean = isTrusted(contact)

    fun mayStartChat(contacts: List<Contact>): Boolean = contacts.count { !isTrusted(it) } < MAX_STRANGERS
}
