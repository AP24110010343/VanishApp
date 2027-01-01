package com.example.vanish.ui

import com.example.vanish.Contact
import com.example.vanish.R

/** The ways to cover a message. The eye button steps through them in this order and then starts over. */
enum class MessageCover(val label: String, val iconRes: Int, private val savedStyle: Int?) {
    OFF("Off", R.drawable.ic_chat_eye, null),
    BLUR("Blur", R.drawable.ic_cover_blur, Contact.COVER_BLUR),
    WORD("Random word", R.drawable.ic_cover_word, Contact.COVER_WORD);

    fun next(): MessageCover = entries[(ordinal + 1) % entries.size]

    /** The [Contact.privacyStyle] to save. Turning the cover off keeps the chat's [current] one. */
    fun styleOr(current: Int): Int = savedStyle ?: current

    companion object {
        fun of(isOn: Boolean, style: Int): MessageCover = when {
            !isOn -> OFF
            else -> entries.firstOrNull { it.savedStyle == style } ?: BLUR
        }
    }
}
