package com.example.vanish

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.util.Log
import com.example.vanish.engine.VanishEngine
import com.example.vanish.ui.NotificationPicture
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Draws the picture inside a message notification at the moment Android's notification screen asks for it.
 *
 * It has to be exported, because a private provider would need permission grants, and Android passes those on to every
 * app with notification access. Instead each request is checked here: only the notification screen gets an answer.
 * The picture is never written to storage.
 */
class NotificationPictureProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val app = context?.applicationContext
        if (app == null || mode != "r" || !isNotificationScreen(app, Binder.getCallingUid())) throw FileNotFoundException()
        val parts = uri.pathSegments
        if (parts.size != 3) throw FileNotFoundException()

        // Off this thread, so a slow start of the app can never hold up the notification screen for long.
        val drawing = VanishApp.scope.async { draw(app, parts[0], parts[1]) }
        val png = try {
            runBlocking { withTimeoutOrNull(MAX_WAIT_MS) { drawing.await() } }
        } catch (e: Exception) {
            Log.w(TAG, "Drawing failed: ${e.javaClass.simpleName}")
            null
        } ?: throw FileNotFoundException()

        return openPipeHelper(uri, "image/png", null, png) { output, _, _, _, bytes ->
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(output).use { it.write(bytes) }
            } catch (_: IOException) {
                // The notification went away while it was loading.
            }
        }
    }

    private suspend fun draw(app: Context, tag: String, kind: String): ByteArray? {
        val contact = ContactStorage.getContacts(app).firstOrNull { MessageNotifier.tagOf(app, it.id) == tag } ?: return null
        if (kind == CALLER) return if (contact.hideEverywhere) null else NotificationPicture.drawName(app, contact.name)
        // Checked again: the chat may have become private or silent since the notification appeared.
        if (!MessageNotifier.notifies(app, contact) ||
            !NotificationRules.showsText(contact, MessageNotifier.isLocked(app, contact))
        ) return null
        val unread = MessageNotifier.unread(contact, AppDatabase.getDatabase(app).messageDao())
        if (unread.isEmpty()) return null
        val engine = VanishEngine.getInstance(app)
        val lines = unread.map { message ->
            val isCovered = message.isBlurred == true
            NotificationRules.preview(if (isCovered) "" else engine.decryptStoredMessage(message), isCovered)
        }
        return NotificationPicture.draw(app, contact.name, lines, kind == LARGE)
    }

    private fun isNotificationScreen(app: Context, callingUid: Int): Boolean = try {
        val info = app.packageManager.getApplicationInfo(SYSTEM_UI, 0)
        info.flags and ApplicationInfo.FLAG_SYSTEM != 0 && appId(info.uid) == appId(callingUid)
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    /** The same app has another number in front for every user of the phone, such as a work profile. */
    private fun appId(uid: Int) = uid % 100_000

    override fun getType(uri: Uri): String = "image/png"
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int = 0
    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = 0

    companion object {
        /** A new address every time, or Android would keep showing the picture it already has. */
        fun uri(tag: String, kind: String): Uri = Uri.Builder().scheme("content").authority(AUTHORITY)
            .appendPath(tag).appendPath(kind).appendPath(System.nanoTime().toString()).build()

        const val AUTHORITY = "com.example.vanish.notification"
        const val SMALL = "small"
        const val LARGE = "large"
        const val CALLER = "caller"
        private const val TAG = "NotificationPicture"
        private const val SYSTEM_UI = "com.android.systemui"
        private const val MAX_WAIT_MS = 4_000L
    }
}
