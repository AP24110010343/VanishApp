package com.example.vanish

import com.example.vanish.ui.OpenAppActivity
import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Silent Wakeup Service for VanishApp.
 * Wakes the Socket connection in the background and shows only a zero-metadata
 * notification with VISIBILITY_SECRET so lock screens never leak sender IDs or content.
 */
class FCMService : FirebaseMessagingService() {

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)

        if (CustomizationStorage.isGhostModeEnabled(applicationContext)) {
            Log.d("VANISH_FCM", "Ignoring FCM ping because Ghost Mode is enabled")
            return
        }

        Log.d("VANISH_FCM", "Silent wakeup received; waking relay service")
        var serviceStarted = false
        try {
            ContextCompat.startForegroundService(
                applicationContext,
                Intent(applicationContext, SocketService::class.java)
            )
            serviceStarted = true
        } catch (e: Exception) {
            // Without the service nothing could store a message, so only tell the user to open the app.
            Log.w("VANISH_FCM", "Foreground service start restricted")
        }

        val isWakeOnly = remoteMessage.data.size == 1 && remoteMessage.data["type"] == "wake"
        if (remoteMessage.data.isNotEmpty() && !(isWakeOnly && serviceStarted)) {
            showSecureNotification()
        }
    }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        // Never log raw push tokens.
        Log.d("VANISH_FCM", "FCM token refreshed")
        if (CustomizationStorage.isGhostModeEnabled(applicationContext)) {
            return
        }
        if (SocketHandler.isAuthenticated()) {
            SocketHandler.syncFcmWakeRegistration(applicationContext)
        } else {
            try {
                ContextCompat.startForegroundService(
                    applicationContext,
                    Intent(applicationContext, SocketService::class.java)
                )
            } catch (_: Exception) {
                // Background FGS start may be restricted; token will sync on next authenticated start.
            }
        }
    }

    private fun showSecureNotification() {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val intent = OpenAppActivity.intent(this)

        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val channelId = SocketService.CHANNEL_MESSAGE_ALERT
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        SocketService.ensureMessageAlertChannel(this)

        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_vanish_notif)
            .setContentTitle("Vanish")
            .setContentText("New encrypted update received")
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    companion object {
        private const val NOTIFICATION_ID = 1006
    }
}
