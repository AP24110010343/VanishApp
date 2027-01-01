package com.example.vanish.ui

import com.example.vanish.Message
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** How far a sent message has got, as shown when it is pressed. */
data class MessageStatus(val delivered: Step, val read: Step) {

    /** [time] is null while the step has not happened. */
    data class Step(val done: Boolean, val time: Long? = null)

    companion object {
        fun of(message: Message): MessageStatus {
            // Being read proves it arrived, even if the "delivered" note got lost.
            val deliveredAt = message.deliveredAt ?: message.readAt
            return MessageStatus(
                delivered = Step(deliveredAt != null, deliveredAt),
                read = Step(message.readAt != null, message.readAt)
            )
        }

        /** "7:32 PM" today, "Yesterday, 7:32 PM", or "30 Dec, 7:32 PM". */
        fun timeText(time: Long, now: Long = System.currentTimeMillis(), locale: Locale = Locale.getDefault()): String {
            val clock = SimpleDateFormat("h:mm a", locale).format(Date(time))
            val day = Calendar.getInstance().apply { timeInMillis = now }
            if (sameDay(time, day)) return clock
            day.add(Calendar.DAY_OF_YEAR, -1)
            if (sameDay(time, day)) return "Yesterday, $clock"
            return SimpleDateFormat("d MMM", locale).format(Date(time)) + ", " + clock
        }

        private fun sameDay(time: Long, day: Calendar): Boolean {
            val other = Calendar.getInstance().apply { timeInMillis = time }
            return other.get(Calendar.YEAR) == day.get(Calendar.YEAR) &&
                other.get(Calendar.DAY_OF_YEAR) == day.get(Calendar.DAY_OF_YEAR)
        }
    }
}
