package com.example.vanish

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.util.Base64
import android.util.Log
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import com.example.vanish.ui.OpenAppActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * One notification per chat. Any app with notification access can read what a notification holds, so it holds neither
 * name nor text: only the title "Vanish" and the address of a picture that [NotificationPictureProvider] gives to
 * Android's own notification screen and to nobody else.
 *
 * Nothing is remembered here. What a notification shows is always read from the encrypted database, so the app does
 * not have to stay running for it.
 */
object MessageNotifier {
    private const val TAG = "MessageNotifier"
    private const val NOTIFICATION_ID = 1007
    private const val TITLE = "Vanish"
    private const val PREFS = "vanish_notifications"
    private const val KEY_SECRET = "secret"
    const val MAX_LINES = 5

    @Volatile private var secret: ByteArray? = null

    /** Announces a newly stored message. */
    suspend fun onMessage(context: Context, contact: Contact, dao: MessageDao) {
        if (notifies(context, contact)) show(context.applicationContext, contact, dao, isSilent = false)
    }

    /** The sender took a message back. */
    suspend fun onDeleted(context: Context, friendId: String, dao: MessageDao) {
        val app = context.applicationContext
        if (!isOnScreen(app, tagOf(app, friendId))) return
        val contact = ContactStorage.getContacts(app).firstOrNull { it.id == friendId }
        if (contact == null || !notifies(app, contact)) clear(app, friendId)
        else show(app, contact, dao, isSilent = true)
    }

    /** The chat was opened or deleted. */
    fun clear(context: Context, friendId: String) {
        val app = context.applicationContext
        manager(app)?.cancel(tagOf(app, friendId), NOTIFICATION_ID)
    }

    fun notifies(context: Context, contact: Contact): Boolean =
        CustomizationStorage.areNotificationsOn(context) && NotificationRules.notifies(contact)

    /** Unread messages that have not vanished yet, oldest first. */
    suspend fun unread(contact: Contact, dao: MessageDao): List<Message> {
        val now = System.currentTimeMillis()
        return dao.newestUnread(contact.id, MAX_LINES).reversed()
            .filter { NotificationRules.endMs(contact, it.creationTime) > now }
    }

    fun isLocked(context: Context, contact: Contact): Boolean =
        contact.biometricLock && CustomizationStorage.isContactBiometricsEnabled(context)

    private suspend fun show(app: Context, contact: Contact, dao: MessageDao, isSilent: Boolean) {
        val unread = unread(contact, dao)
        if (unread.isEmpty()) return clear(app, contact.id)
        val tag = tagOf(app, contact.id)
        val endMs = unread.maxOf { NotificationRules.endMs(contact, it.creationTime) }
        val withPicture = NotificationRules.showsText(contact, isLocked(app, contact))
        SocketService.ensureMessageAlertChannel(app)

        val open = PendingIntent.getActivity(
            app, 0, OpenAppActivity.chatIntent(app, contact.id, contact.name, tag),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        fun builder() = NotificationCompat.Builder(app, SocketService.CHANNEL_MESSAGE_ALERT)
            .setSmallIcon(R.drawable.ic_vanish_notif)
            .setContentTitle(TITLE)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setWhen(unread.last().creationTime)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        val notification = builder()
            .setTimeoutAfter((endMs - System.currentTimeMillis()).coerceAtLeast(1))
            .setSilent(isSilent)
        if (withPicture) {
            notification
                .setStyle(NotificationCompat.DecoratedCustomViewStyle())
                .setCustomContentView(pictureView(app, tag, isLarge = false))
                .setCustomBigContentView(pictureView(app, tag, isLarge = true))
                // If Android hides sensitive content on the lock screen, only "Vanish" appears there.
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(builder().build())
        }
        // On the main thread, where chats open: one that opens now still clears this right after.
        withContext(Dispatchers.Main) {
            if (ChatActivity.activeFriendId == contact.id) return@withContext
            try {
                manager(app)?.notify(tag, NOTIFICATION_ID, notification.build())
            } catch (e: RuntimeException) {
                Log.w(TAG, "Notification refused: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun pictureView(app: Context, tag: String, isLarge: Boolean): RemoteViews {
        val uri = NotificationPictureProvider.uri(
            tag, if (isLarge) NotificationPictureProvider.LARGE else NotificationPictureProvider.SMALL
        )
        val layout = if (isLarge) R.layout.notification_picture_large else R.layout.notification_picture_small
        return RemoteViews(app.packageName, layout).apply { setImageViewUri(R.id.notification_picture, uri) }
    }

    private fun isOnScreen(app: Context, tag: String): Boolean = try {
        manager(app)?.activeNotifications?.any { it.id == NOTIFICATION_ID && it.tag == tag } == true
    } catch (_: RuntimeException) {
        false
    }

    /** Names a chat without telling which one: other apps can read the tag, but only this app knows the secret. */
    fun tagOf(context: Context, friendId: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret(context.applicationContext), "HmacSHA256"))
        return mac.doFinal(friendId.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
    }

    private fun secret(app: Context): ByteArray = secret ?: synchronized(this) {
        secret ?: run {
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val saved = prefs.getString(KEY_SECRET, null)?.let { Base64.decode(it, Base64.NO_WRAP) }
            val value = saved ?: ByteArray(32).also {
                SecureRandom().nextBytes(it)
                prefs.edit().putString(KEY_SECRET, Base64.encodeToString(it, Base64.NO_WRAP)).commit()
            }
            value.also { secret = it }
        }
    }

    private fun manager(app: Context) = app.getSystemService(NotificationManager::class.java)
}
