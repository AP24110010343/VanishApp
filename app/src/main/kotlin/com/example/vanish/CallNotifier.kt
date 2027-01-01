package com.example.vanish

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import com.example.vanish.call.CallActivity
import com.example.vanish.ui.OpenAppActivity
import kotlinx.coroutines.launch

/**
 * Notifications for ringing and missed calls. As in [MessageNotifier], other apps can't read who is calling: the name
 * is a picture that only Android's own notification screen gets.
 */
object CallNotifier {
    private const val TAG = "CallNotifier"
    private const val TITLE = "Vanish"
    private const val RINGING_ID = 1004
    private const val MISSED_ID = 1005
    private const val REQUEST_OPEN = 1004
    private const val REQUEST_ANSWER = 1006
    /** Never keeps ringing, even if the app is killed. A little longer than the call itself rings. */
    private const val RING_LIMIT_MS = 40_000L
    private const val CHANNEL_QUIET = "vanish_incoming_call_quiet"
    private const val DECLINE_COLOR = 0xFFE5484D.toInt()
    private const val ANSWER_COLOR = 0xFF30A46C.toInt()

    fun kindOfCall(isVideo: Boolean, isMissed: Boolean): String =
        (if (isMissed) "Missed " else "Incoming ") + (if (isVideo) "video call" else "voice call")

    /**
     * @param callIntent opens the call screen for this call.
     * @param isQuiet the call screen is already ringing, and was only left for a moment.
     */
    fun ring(
        context: Context, callIntent: Intent, callId: String, peerId: String,
        isVideo: Boolean, isNameHidden: Boolean, isQuiet: Boolean
    ) {
        val app = context.applicationContext
        if (isQuiet) ensureQuietChannel(app) else SocketService.ensureIncomingCallChannel(app)
        val open = activity(app, REQUEST_OPEN, callIntent)
        // Straight to the screen: Android doesn't let a notification button open one in a roundabout way.
        val answer = activity(app, REQUEST_ANSWER, Intent(callIntent).putExtra(CallActivity.EXTRA_ANSWER, true))
        val decline = PendingIntent.getBroadcast(
            app, 0, CallDeclineReceiver.intent(app, callId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = kindOfCall(isVideo, isMissed = false)

        val builder = base(app, if (isQuiet) CHANNEL_QUIET else SocketService.CHANNEL_INCOMING_CALL, text, open)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setShowWhen(false)
            .setTimeoutAfter(RING_LIMIT_MS)
            .addAction(R.drawable.ic_call_end_phone, colored("Decline", DECLINE_COLOR), decline)
            .addAction(R.drawable.ic_call_accept, colored("Answer", ANSWER_COLOR), answer)
        // Not when quiet: it would switch the screen back on right after the user switched it off.
        if (!isQuiet) builder.setFullScreenIntent(open, true)
        if (!isNameHidden) showName(app, builder, peerId, text)

        val notification = builder.build()
        // Without this the ringtone plays once and stops.
        if (!isQuiet && CustomizationStorage.isCustomSoundsEnabled(app)) {
            notification.flags = notification.flags or Notification.FLAG_INSISTENT
        }
        notify(app, null, RINGING_ID, notification)
    }

    fun stopRinging(context: Context) {
        manager(context)?.cancel(RINGING_ID)
    }

    fun missed(context: Context, peerId: String, isVideo: Boolean) {
        val app = context.applicationContext
        VanishApp.scope.launch {
            try {
                val contact = ContactStorage.getContacts(app).firstOrNull { it.id == peerId }
                val tag = MessageNotifier.tagOf(app, peerId)
                val isNameHidden = contact == null || contact.hideEverywhere
                val target = if (contact == null || isNameHidden) OpenAppActivity.intent(app)
                    else OpenAppActivity.chatIntent(app, contact.id, contact.name, tag)
                SocketService.ensureMessageAlertChannel(app)
                val text = kindOfCall(isVideo, isMissed = true)
                val builder = base(app, SocketService.CHANNEL_MESSAGE_ALERT, text, activity(app, MISSED_ID, target))
                    .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
                if (!isNameHidden) showName(app, builder, peerId, text)
                // One per person, so a second caller doesn't replace the first.
                notify(app, tag, MISSED_ID, builder.build())
            } catch (e: Exception) {
                Log.w(TAG, "Missed call not shown: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun base(app: Context, channel: String, text: String, open: PendingIntent) =
        NotificationCompat.Builder(app, channel)
            .setSmallIcon(R.drawable.ic_vanish_notif)
            .setContentTitle(TITLE)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .setAutoCancel(true)

    private fun showName(app: Context, builder: NotificationCompat.Builder, peerId: String, text: String) {
        val withoutName = builder.build()
        val view = RemoteViews(app.packageName, R.layout.notification_call).apply {
            setImageViewUri(
                R.id.notification_picture,
                NotificationPictureProvider.uri(MessageNotifier.tagOf(app, peerId), NotificationPictureProvider.CALLER)
            )
            setTextViewText(R.id.notification_text, text)
            setViewVisibility(R.id.notification_picture, View.VISIBLE)
        }
        builder.setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(view)
            .setCustomBigContentView(view)
            .setCustomHeadsUpContentView(view)
            // If Android hides sensitive content on the lock screen, the name is left out there.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(withoutName)
    }

    private fun colored(text: String, color: Int) = SpannableString(text).apply {
        setSpan(ForegroundColorSpan(color), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun activity(app: Context, request: Int, intent: Intent): PendingIntent =
        PendingIntent.getActivity(app, request, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun ensureQuietChannel(app: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        manager(app)?.createNotificationChannel(
            NotificationChannel(CHANNEL_QUIET, "Calls while ringing", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)
                enableVibration(false)
            }
        )
    }

    private fun notify(app: Context, tag: String?, id: Int, notification: Notification) {
        try {
            manager(app)?.notify(tag, id, notification)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Notification refused: ${e.javaClass.simpleName}")
        }
    }

    private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java)
}
