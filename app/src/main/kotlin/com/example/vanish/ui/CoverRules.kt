package com.example.vanish.ui

/** How a covered message is uncovered: a tap shows it; another tap, scrolling or a little time covers it again. */
object CoverRules {
    /** After a tap, or when time is up. */
    const val FADE_MS = 220L
    /** While scrolling: soft to look at, but covered before anyone else can read along. */
    const val SCROLL_FADE_MS = 120L
    private const val MIN_MS = 6_000L
    private const val MAX_MS = 30_000L
    /** A comfortable reading speed, with time to spare. */
    private const val MS_PER_CHARACTER = 70L

    /** Long enough to read [text], but never so long that it stays open on a phone that was put down. */
    fun shownMs(text: CharSequence): Long = (MIN_MS + text.length * MS_PER_CHARACTER).coerceAtMost(MAX_MS)

    /** Scrolling covers a message at once, except one so tall that it can only be read by scrolling. */
    fun isCoveredByScroll(messageHeight: Int, listHeight: Int): Boolean = messageHeight < listHeight

    /** The message shown after a tap on [tapped]. Only one is ever uncovered. */
    fun afterTap(shown: String?, tapped: String): String? = if (shown == tapped) null else tapped
}
