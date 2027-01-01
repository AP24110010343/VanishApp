package com.example.vanish

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.vanish.call.CallManager

/** "Decline" on the notification of a ringing call. Works without opening the app. */
class CallDeclineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        CallNotifier.stopRinging(context)
        CallManager.declineRinging(context, intent.getStringExtra(EXTRA_CALL_ID) ?: return)
    }

    companion object {
        private const val EXTRA_CALL_ID = "callId"

        fun intent(context: Context, callId: String): Intent =
            Intent(context, CallDeclineReceiver::class.java).putExtra(EXTRA_CALL_ID, callId)
    }
}
