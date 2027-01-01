package com.example.vanish.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.example.vanish.ChatActivity
import com.example.vanish.MainActivity
import com.example.vanish.call.CallActivity
import com.example.vanish.call.CallManager

/**
 * Invisible step behind notification taps. Opening the main screen fresh closes every other screen, which would
 * hang up a running call, and only at the moment of the tap is it known whether there is one.
 */
class OpenAppActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
        if (CallManager.isCallActive()) {
            startActivity(CallActivity.returnIntent(this))
            return
        }
        val main = Intent(this, MainActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val friendId = intent.getStringExtra(EXTRA_FRIEND_ID)
        if (friendId.isNullOrEmpty()) {
            startActivity(main)
        } else {
            // The chat asks for its own unlock. Back leads to the main screen.
            startActivities(arrayOf(main, Intent(this, ChatActivity::class.java)
                .putExtra("friendId", friendId)
                .putExtra("friendName", intent.getStringExtra(EXTRA_FRIEND_NAME))))
        }
    }

    companion object {
        private const val EXTRA_FRIEND_ID = "friendId"
        private const val EXTRA_FRIEND_NAME = "friendName"

        /** Opens one chat. Android keeps one intent per [key], so every chat needs its own. */
        fun chatIntent(context: Context, friendId: String, name: String, key: String): Intent =
            intent(context).setAction("open_chat_$key").putExtra(EXTRA_FRIEND_ID, friendId).putExtra(EXTRA_FRIEND_NAME, name)

        fun intent(context: Context): Intent =
            Intent(context, OpenAppActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
