package com.example.vanish.engine

/**
 * Tells the other phone, inside the encryption, that a covered message was sent with a word instead of a blur.
 * The mark is made of invisible characters at the end, so an app version that does not know it still shows
 * the message correctly.
 */
object CoverMark {
    private const val WORD = "\u2063\u2062\u2063\u2062"

    fun add(text: String, coveredByWord: Boolean): String = if (coveredByWord) text + WORD else text

    /** The text without the mark, and whether the mark was there. */
    fun split(text: String): Pair<String, Boolean> =
        if (text.endsWith(WORD)) text.removeSuffix(WORD) to true else text to false
}
