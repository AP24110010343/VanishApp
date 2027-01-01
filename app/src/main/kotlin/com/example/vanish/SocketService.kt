package com.example.vanish

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.net.Uri
import android.net.Network
import android.net.NetworkCapabilities
import android.net.ConnectivityManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.example.vanish.call.CallActivity
import com.example.vanish.call.CallGlare
import com.example.vanish.call.CallManager
import com.example.vanish.ui.OpenAppActivity
import com.example.vanish.engine.GhostBurstManager
import com.example.vanish.engine.IdentityKeyChangedException
import com.example.vanish.engine.ReplayDetectedException
import com.example.vanish.engine.VanishEngine
import com.example.vanish.engine.VanishSecurityException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject

/**
 * Hardened Foreground Persistence Service (Engine v2).
 *
 * Security fixes over v1:
 *  - REMOVED silent auto-trust key overwrite (`updateContactKey`) — eliminates server MITM!
 *  - Decrypts & verifies EVERY incoming message through [VanishEngine] (Double Ratchet v2,
 *    XChaCha20-Poly1305 AEAD, strict AAD binding, persistent ReplayGuard).
 *  - Re-encrypts verified plaintext locally with Tink Android Keystore AEAD before Room insert.
 *  - Verifies Ed25519 signatures on remote `delete_message` requests before deleting anything.
 *  - Other apps can never read names or messages in notifications (see [MessageNotifier]).
 *  - Emits security-alert notification if a contact's identity key changes.
 */
class SocketService : Service() {

    private sealed class IncomingEvent {
        data class MessageEvent(val data: JSONObject, val done: (Boolean) -> Unit) : IncomingEvent()
        data class DeleteEvent(val data: JSONObject) : IncomingEvent()
        data class InviteAcceptedEvent(val data: JSONObject) : IncomingEvent()
        data class CallOfferEvent(val data: JSONObject) : IncomingEvent()
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val incomingChannel = Channel<IncomingEvent>(capacity = 256)
    private var database: AppDatabase? = null

    private val messagePersister: (JSONObject, (Boolean) -> Unit) -> Unit = { data, done ->
        if (incomingChannel.trySend(IncomingEvent.MessageEvent(data, done)).isFailure) {
            Log.w("SocketService", "Incoming message queue full; the relay keeps it for later")
            done(false)
        }
    }

    /** When something last happened, for closing an idle Wake Mode connection. */
    @Volatile private var lastActivityMs = SystemClock.elapsedRealtime()

    private val onDeleteListener: (JSONObject) -> Unit = { data ->
        if (incomingChannel.trySend(IncomingEvent.DeleteEvent(data)).isFailure) {
            Log.w("SocketService", "Incoming delete queue full; dropping packet")
        }
    }

    private val onInviteAcceptedListener: (JSONObject) -> Unit = { data ->
        if (incomingChannel.trySend(IncomingEvent.InviteAcceptedEvent(data)).isFailure) {
            Log.w("SocketService", "Incoming invite_accepted queue full; dropping packet")
        }
    }

    private val onCallOfferListener: (JSONObject) -> Unit = { data ->
        if (incomingChannel.trySend(IncomingEvent.CallOfferEvent(data)).isFailure) {
            Log.w("SocketService", "Incoming call_offer queue full; dropping packet")
        }
    }

    /** Returns true when the relay may forget the message: it is stored, or it can never be accepted. */
    private suspend fun handleIncomingMessage(data: JSONObject): Boolean {
        return try {
            val engine = VanishEngine.getInstance(this@SocketService)
            // Opened first: if storage is unavailable the packet must stay untouched.
            val dao = openDatabase().messageDao()
            if (isStrangerOverLimit(engine, data.optString("senderId", ""))) return true

            val verified = engine.decryptIncomingEnvelope(data) { payload ->
                val receipts = payload.receipts
                when {
                    receipts != null -> runBlocking {
                        dao.applyReceipts(payload.senderId, receipts, System.currentTimeMillis())
                    }
                    payload.isMessage -> runBlocking { storeIncoming(dao, payload) }
                }
            }

            GhostBurstManager.getInstance(this@SocketService).onPeerActive(verified.senderId)
            Typing.onPacket(this@SocketService, verified.senderId, verified.understandsSignals)
            if (verified.isTyping) Typing.started(verified.senderId, verified.timestampMs)
            if (verified.isDummy || verified.isTyping || verified.receipts != null) return true

            val updatedProfileName = verified.profileNameUpdate
            if (updatedProfileName != null) {
                ContactStorage.updateContactNameIfNotRenamed(
                    this@SocketService,
                    verified.senderId,
                    updatedProfileName
                )
                return true
            }

            Typing.stopped(verified.senderId)
            if (verified.wantsReceipt) Receipts.send(this@SocketService, verified.senderId)
            announce(dao, verified)
            true
        } catch (e: IdentityKeyChangedException) {
            Log.w("SocketService", "BLOCKED identity key change")
            withContext(Dispatchers.Main) { showSecurityAlert() }
            true
        } catch (e: ReplayDetectedException) {
            true // delivered before; confirm it so the relay stops sending it
        } catch (e: VanishSecurityException) {
            Log.w("SocketService", "BLOCKED forged/invalid packet")
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("SocketService", "Persistence failure: ${e.javaClass.simpleName}")
            false
        }
    }

    private suspend fun isStrangerOverLimit(engine: VanishEngine, senderId: String): Boolean {
        if (engine.hasSession(senderId)) return false
        val contacts = ContactStorage.getContacts(this)
        return contacts.none { it.id == senderId } && !StrangerRules.mayStartChat(contacts)
    }

    /** The message is stored by now, so a problem here must not make the relay send it again. */
    private suspend fun announce(dao: MessageDao, verified: VanishEngine.EncryptedLocalPayload) {
        try {
            val contact = ContactStorage.getContacts(this).firstOrNull { it.id == verified.senderId }
            // Without the contact its settings are unknown, and a chat that is switched off must stay silent.
            if (contact != null) MessageNotifier.onMessage(this, contact, dao)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("SocketService", "Chat notification failed: ${e.javaClass.simpleName}")
        }
    }

    private suspend fun storeIncoming(dao: MessageDao, verified: VanishEngine.EncryptedLocalPayload) {
        // Register unknown sender contact WITHOUT silently overwriting any existing key
        val contact = ContactStorage.getContacts(this).firstOrNull { it.id == verified.senderId }
        if (contact == null) {
            ContactStorage.addContact(this, Contact(
                name = "Unknown Agent",
                id = verified.senderId,
                symbolId = (1..6).random(),
                isUnknown = true,
                hideInRecents = false,
                publicKey = verified.senderEd25519PubB64
            ))
        } else {
            ContactStorage.updateInteraction(this, verified.senderId)
        }
        // While this chat's settings are open its limit may still be mid-change; ChatActivity trims on close.
        val limit = if (ChatActivity.settingsOpenFriendId == verified.senderId) 0 else contact?.maxMessages ?: 0
        dao.insertIncoming(
            Message(
                text = verified.localCiphertext,
                fromMe = false,
                messageId = verified.messageId,
                // Our own clock: after a day offline, or with a wrong clock on the other phone, the sender's
                // time would make the message vanish before it was ever read.
                creationTime = System.currentTimeMillis(),
                isBlurred = verified.isBlurred,
                coverStyle = if (verified.isCoveredByWord) Contact.COVER_WORD else Contact.COVER_BLUR,
                friendId = verified.senderId,
                senderPublicKey = verified.senderEd25519PubB64,
                isEncrypted = true,
                receiptState = if (verified.wantsReceipt && StrangerRules.mayGetReceipts(contact)) Message.RECEIPT_NONE else Message.RECEIPT_DONE
            ),
            limit
        )
    }

    private suspend fun openDatabase(): AppDatabase =
        database ?: AppDatabase.getDatabase(this).also { database = it }

    private suspend fun handleIncomingDelete(data: JSONObject) {
        try {
            val engine = VanishEngine.getInstance(this@SocketService)
            if (!engine.verifySignedDeleteRequest(data)) {
                Log.w("SocketService", "BLOCKED unauthorized remote delete request")
                return
            }
            val msgId = data.optString("messageId", "")
            if (msgId.isNotEmpty()) {
                val senderId = data.optString("from", "")
                val dao = openDatabase().messageDao()
                dao.deleteReceived(msgId, senderId)
                MessageNotifier.onDeleted(this@SocketService, senderId, dao)
            }
        } catch (e: Exception) {
            Log.e("SocketService", "Delete verification failed: ${e.javaClass.simpleName}")
        }
    }

    private suspend fun handleInviteAccepted(data: JSONObject) {
        try {
            val lookupId = data.optString("lookupId", "")
            val sealedAcceptBlob = data.optString("sealedAcceptBlob", "")
            if (lookupId.isBlank() || sealedAcceptBlob.isBlank()) {
                Log.w("SocketService", "Ignoring malformed invite_accepted payload")
                return
            }
            val engine = VanishEngine.getInstance(this@SocketService)
            val result = engine.finalizeAcceptedInvite(lookupId, sealedAcceptBlob)

            ContactStorage.savePairedContact(
                this@SocketService,
                id = result.peerId,
                name = result.peerDisplayName,
                publicKey = result.ed25519PublicKeyB64
            )

            withContext(Dispatchers.Main) {
                showInviteConnectedNotification()
            }
        } catch (e: IdentityKeyChangedException) {
            Log.w("SocketService", "BLOCKED identity key change during invite finalization")
            withContext(Dispatchers.Main) { showSecurityAlert() }
        } catch (e: VanishSecurityException) {
            Log.w("SocketService", "BLOCKED invalid invite_accepted payload")
        } catch (e: Exception) {
            Log.e("SocketService", "Invite finalization failure: ${e.javaClass.simpleName}")
        }
    }

    private suspend fun handleIncomingCallOffer(data: JSONObject) {
        try {
            val callId = data.optString("callId", "")
            val from = data.optString("from", "")
            val to = data.optString("to", "")
            val mediaType = data.optString("mediaType", "")
            val timestamp = data.optLong("timestamp", 0L)
            val sdp = data.optString("sdp", "")
            val signatureB64 = data.optString("signatureB64", "")
            if (callId.isBlank() || from.isBlank() || to.isBlank() ||
                mediaType.isBlank() || sdp.isBlank() || signatureB64.isBlank()
            ) {
                return
            }

            val engine = VanishEngine.getInstance(this@SocketService)
            if (!engine.verifyCallOffer(callId, from, to, mediaType, timestamp, sdp, signatureB64)) {
                return
            }
            val contact = ContactStorage.getContacts(this@SocketService).firstOrNull { it.id == from }
            // No answer at all: even "busy" would tell them that this phone is on.
            if (!StrangerRules.mayCall(contact)) return

            val decision = withContext(Dispatchers.Main) {
                CallManager.onVerifiedOffer(
                    this@SocketService,
                    CallManager.IncomingOffer(callId, from, mediaType, timestamp, sdp, signatureB64)
                )
            }
            if (decision == CallGlare.Decision.BUSY) {
                val busyTimestamp = System.currentTimeMillis()
                val busySig = engine.signCallControl(callId, from, "busy", busyTimestamp)
                val busyPayload = JSONObject().apply {
                    put("callId", callId)
                    put("from", engine.myUserId)
                    put("to", from)
                    put("action", "busy")
                    put("timestamp", busyTimestamp)
                    put("signatureB64", busySig)
                }
                SocketHandler.sendCallControl(busyPayload)
                return
            }
            // In the other cases the open call screen already carries on by itself.
            if (decision != CallGlare.Decision.RING && decision != CallGlare.Decision.REPLACE_AND_RING) return

            // The call screen shows over the lock screen, so a hidden contact's name must not be on it.
            val peerName = contact?.name?.takeIf { it.isNotBlank() && !contact.hideEverywhere } ?: "Private call"

            val callIntent = Intent(this@SocketService, CallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(CallActivity.EXTRA_IS_INCOMING, true)
                putExtra(CallActivity.EXTRA_CALL_ID, callId)
                putExtra(CallActivity.EXTRA_PEER_ID, from)
                putExtra(CallActivity.EXTRA_PEER_NAME, peerName)
                putExtra(CallActivity.EXTRA_MEDIA_TYPE, mediaType)
                putExtra(CallActivity.EXTRA_OFFER_SDP, sdp)
                putExtra(CallActivity.EXTRA_OFFER_TIMESTAMP, timestamp)
                putExtra(CallActivity.EXTRA_OFFER_SIG, signatureB64)
                putExtra(CallActivity.EXTRA_SIG_ALREADY_VERIFIED, true)
            }
            withContext(Dispatchers.Main) {
                // Answered or cancelled while we were getting here.
                if (!CallManager.hasWaitingCall()) return@withContext
                val isUnlocked = getSystemService(PowerManager::class.java)?.isInteractive == true &&
                    getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false
                if (isUnlocked && VanishApp.isInForeground() && openCallScreen(callIntent)) return@withContext
                CallNotifier.ring(
                    this@SocketService, callIntent, callId, from,
                    isVideo = mediaType == "video", isNameHidden = contact?.hideEverywhere != false, isQuiet = false
                )
                // Without notifications the screen is the only way to notice the call, where Android still allows it.
                if (isUnlocked && !NotificationManagerCompat.from(this@SocketService).areNotificationsEnabled()) {
                    openCallScreen(callIntent)
                }
            }
        } catch (_: Exception) {
            // Drop silently without logging SDP, keys, or peer identifiers
        }
    }

    private fun openCallScreen(callIntent: Intent): Boolean = try {
        startActivity(callIntent)
        true
    } catch (e: RuntimeException) {
        Log.w("SocketService", "Call screen not opened: ${e.javaClass.simpleName}")
        false
    }

    private val networkRules = NetworkRules()
    private val networkWatch = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                networkRules.onWorking(network.networkHandle, SocketHandler.isBusy())
            ) SocketHandler.reconnectNow(this@SocketService)
        }

        override fun onLost(network: Network) = networkRules.onLost(network.networkHandle)
    }

    override fun onCreate() {
        super.onCreate()
        ensureIncomingCallChannel(this)
        ensureMessageAlertChannel(this)
        startForegroundSafe()

        // Single sequential consumer prevents concurrent races on VanishEngine and ContactStorage
        serviceScope.launch {
            for (event in incomingChannel) {
                lastActivityMs = SystemClock.elapsedRealtime()
                when (event) {
                    is IncomingEvent.MessageEvent -> event.done(handleIncomingMessage(event.data))
                    is IncomingEvent.DeleteEvent -> handleIncomingDelete(event.data)
                    is IncomingEvent.InviteAcceptedEvent -> handleInviteAccepted(event.data)
                    is IncomingEvent.CallOfferEvent -> handleIncomingCallOffer(event.data)
                }
            }
        }

        serviceScope.launch {
            database = AppDatabase.getDatabase(this@SocketService)
            while (isActive) {
                try {
                    val expiryTime = System.currentTimeMillis() - (24L * 60 * 60 * 1000)
                    database?.messageDao()?.autoDeleteOldMessages(expiryTime)
                    // Vanish timers also apply to chats that aren't open.
                    ContactStorage.getContacts(this@SocketService).filter { it.vanishRate > 0 }.forEach {
                        database?.messageDao()?.deleteExpired(it.id, System.currentTimeMillis() - it.vanishRate * 1000L)
                    }
                } catch (_: Exception) { }
                delay(60L * 60 * 1000)
            }
        }

        SocketHandler.setMessagePersister(messagePersister)
        SocketHandler.addDeleteListener(onDeleteListener)
        SocketHandler.addInviteAcceptedListener(onInviteAcceptedListener)
        SocketHandler.addCallOfferListener(onCallOfferListener)
        CallManager.listen(this)
        SocketHandler.connect(this)
        try {
            getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(networkWatch)
        } catch (e: RuntimeException) {
            Log.w("SocketService", "Network changes can't be watched: ${e.javaClass.simpleName}") // normal retries still work
        }

        serviceScope.launch {
            while (isActive) {
                delay(20_000L)
                if (isIdleWake()) {
                    // Without a connection the phone can sleep. A push connects again.
                    withContext(Dispatchers.Main) {
                        SocketHandler.disconnect()
                        stopSelf()
                    }
                    break
                }
            }
        }
    }

    /** In Wake Mode a push starts this service. Once the message is in, it must not stay on draining the battery. */
    private fun isIdleWake(): Boolean =
        !CustomizationStorage.isGhostModeEnabled(this) &&
            !VanishApp.isInForeground() &&
            !CallManager.isCallActive() &&
            !CallManager.hasWaitingCall() &&
            !Outbox.isSending &&
            SystemClock.elapsedRealtime() - lastActivityMs > IDLE_STOP_MS

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastActivityMs = SystemClock.elapsedRealtime()
        startForegroundSafe()
        SocketHandler.setMessagePersister(messagePersister)
        SocketHandler.addDeleteListener(onDeleteListener)
        SocketHandler.addInviteAcceptedListener(onInviteAcceptedListener)
        SocketHandler.addCallOfferListener(onCallOfferListener)
        SocketHandler.connect(this)
        return if (CustomizationStorage.isGhostModeEnabled(this)) START_STICKY else START_NOT_STICKY
    }

    private fun startForegroundSafe() {
        val channelId = "socket_service"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Vanish Engine",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle(if (CallManager.isCallActive()) "Call in progress. Tap to return." else "Secure Connection Active")
            .setSmallIcon(R.drawable.ic_vanish_notif)
            .setContentIntent(if (CallManager.isCallActive()) returnToCallIntent() else null)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setOngoing(true)
            .build()

        val types = foregroundTypes()
        try {
            startForegroundAs(notification, types)
        } catch (e: RuntimeException) {
            // SecurityException, or ForegroundServiceStartNotAllowedException on Android 12+
            Log.w("SocketService", "Foreground service launch rejected: ${e.javaClass.simpleName}")
            // The call types are only allowed while the app is visible: fall back to staying connected.
            val recovered = types != DATA_SYNC_TYPE && try {
                startForegroundAs(notification, DATA_SYNC_TYPE)
                true
            } catch (_: RuntimeException) {
                false
            }
            if (!recovered) stopSelf()
        }
    }

    private fun returnToCallIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        3,
        CallActivity.returnIntent(this),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun startForegroundAs(notification: Notification, types: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(FOREGROUND_NOTIFICATION_ID, notification, types)
        else startForeground(FOREGROUND_NOTIFICATION_ID, notification)
    }

    /** During a call Android only keeps the microphone and camera on in the background if they are declared here. */
    private fun foregroundTypes(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !CallManager.isCallActive()) return DATA_SYNC_TYPE
        fun granted(permission: String) =
            checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
        var types = DATA_SYNC_TYPE
        if (granted(android.Manifest.permission.RECORD_AUDIO)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (CallManager.isVideoCallActive() && granted(android.Manifest.permission.CAMERA)) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        return types
    }

    private fun showSecurityAlert() {
        val manager = getSystemService(NotificationManager::class.java)
        val channelId = "security_alerts"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "Security Alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            manager.createNotificationChannel(channel)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            1,
            OpenAppActivity.intent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_vanish_notif)
            .setContentTitle("Vanish Security Alert")
            .setContentText("A contact's security key changed")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        manager.notify(SECURITY_ALERT_NOTIFICATION_ID, notification)
    }

    private fun showInviteConnectedNotification() {
        ensureMessageAlertChannel(this)
        val manager = getSystemService(NotificationManager::class.java)

        val intent = OpenAppActivity.intent(this)
        val pendingIntent = PendingIntent.getActivity(
            this,
            2,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_MESSAGE_ALERT)
            .setSmallIcon(R.drawable.ic_vanish_notif)
            .setContentTitle("Vanish")
            .setContentText("New contact connected")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        manager.notify(INVITE_CONNECTED_NOTIFICATION_ID, notification)
    }

    override fun onTimeout(startId: Int) {
        Log.w("SocketService", "Foreground service timeout (startId=$startId); stopping cleanly")
        stopSelf(startId)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkWatch)
        } catch (_: RuntimeException) {
            // It was never registered.
        }
        SocketHandler.clearMessagePersister(messagePersister)
        SocketHandler.removeDeleteListener(onDeleteListener)
        SocketHandler.removeInviteAcceptedListener(onInviteAcceptedListener)
        SocketHandler.removeCallOfferListener(onCallOfferListener)
        incomingChannel.close()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_INCOMING_CALL = "vanish_incoming_call_v3"
        const val CHANNEL_MESSAGE_ALERT = "vanish_msg_alert_v3"

        private const val FOREGROUND_NOTIFICATION_ID = 100
        private const val DATA_SYNC_TYPE = 1 // ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, which needs API 29
        private const val IDLE_STOP_MS = 60_000L
        private const val SECURITY_ALERT_NOTIFICATION_ID = 1002
        private const val INVITE_CONNECTED_NOTIFICATION_ID = 1003

        /** Call when a call starts or ends, so the service holds the microphone and camera only while needed. */
        fun refreshForegroundState(context: Context) {
            try {
                androidx.core.content.ContextCompat.startForegroundService(
                    context, Intent(context, SocketService::class.java)
                )
            } catch (e: RuntimeException) {
                Log.w("SocketService", "Could not refresh service state: ${e.javaClass.simpleName}")
            }
        }

        fun ensureIncomingCallChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(NotificationManager::class.java) ?: return
                val ringtoneUri = Uri.parse("android.resource://${context.packageName}/${R.raw.vanish_ringtone}")
                val audioAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val channel = NotificationChannel(
                    CHANNEL_INCOMING_CALL,
                    "Incoming Calls",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                    enableVibration(true)
                    // Channel is created cleanly regardless of toggle; playback is gated via VanishSoundEngine / channel settings.
                    setSound(ringtoneUri, audioAttrs)
                }
                manager.createNotificationChannel(channel)
            }
        }

        fun ensureMessageAlertChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(NotificationManager::class.java) ?: return
                val popUri = Uri.parse("android.resource://${context.packageName}/${R.raw.vanish_msg_pop}")
                val audioAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val channel = NotificationChannel(
                    CHANNEL_MESSAGE_ALERT,
                    "Secure Messages",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    lockscreenVisibility = Notification.VISIBILITY_SECRET
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 35, 50, 25)
                    setSound(popUri, audioAttrs)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }
}
