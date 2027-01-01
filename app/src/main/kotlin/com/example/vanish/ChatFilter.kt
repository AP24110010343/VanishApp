package com.example.vanish

/** The chat lists of the main page. [title] is what the top bar shows for them. */
enum class ChatFilter(val title: String) {
    /** The normal list, shown with the server bars. */
    TITLE(""),
    VITAL("Vital"),
    UNKNOWN("Unknown");

    /** The contacts that belong in this list, most recent first. */
    fun pick(all: List<Contact>): List<Contact> = all.filter {
        !it.hideEverywhere && when (this) {
            TITLE -> !it.hideInRecents
            VITAL -> it.isPinned
            UNKNOWN -> it.isUnknown
        }
    }.sortedByDescending { it.lastInteractionTime }

    companion object {
        fun pagesFor(all: List<Contact>): List<ChatFilter> =
            entries.filter { it != UNKNOWN || it.pick(all).isNotEmpty() }
    }
}

fun Contact.movedToVital() = copy(isPinned = true, hideInRecents = true)

fun Contact.removedFromVital() = copy(isPinned = false, hideInRecents = false)
