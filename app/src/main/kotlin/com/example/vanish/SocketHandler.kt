package com.example.vanish

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.example.vanish.engine.IdentityBundle
import com.example.vanish.engine.RatchetEnvelope
import com.example.vanish.engine.RatchetPrimitives
import com.example.vanish.engine.VanishEngine
import com.google.firebase.messaging.FirebaseMessaging
import io.socket.client.Ack
import io.socket.client.IO
import io.socket.client.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hardened Socket.IO Transport Layer (Protocol v2).
 *
 * Security upgrades over v1:
 *  - Ed25519 challenge-response authentication (`auth_challenge` -> `auth_response`)
 *    so attackers cannot hijack another user's `userId` or steal offline queues.
 *  - Uploads self-signed X25519+Ed25519 IdentityBundles instead of bare unsigned keys.
 *  - Transports Double Ratchet v2 envelopes exclusively (server sees only opaque padded blobs).
 *  - Authenticates remote delete requests with Ed25519 signatures.
 *  - Runtime-configurable HTTPS relay URL (rotate Cloudflare tunnels without rebuilding).
 */
object SocketHandler {
    private const val TAG = "Vanish_Net"
    /** Comes from `vanish.serverUrl` in `local.properties`, so nobody's own server ends up in the source code. */
    const val DEFAULT_SERVER_URL = BuildConfig.DEFAULT_SERVER_URL
    /** The invite was created, but the relay is too old to limit how often its PIN can be guessed. */
    const val INVITE_PIN_WEAK = "pin_weak"
    private const val ACK_TIMEOUT_MS = 10_000L
    private const val CHALLENGE_FALLBACK_DELAY_MS = 4_500L

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var rawDeviceId: String = ""

    private val mainHandler = Handler(Looper.getMainLooper())
    private val socketScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val connectionGeneration = AtomicInteger(0)

    /** Stores one incoming message, then reports whether the relay may forget it. */
    @Volatile
    private var messagePersister: ((JSONObject, (Boolean) -> Unit) -> Unit)? = null

    /** Invite acceptances that arrived before anyone was listening. The relay sends each only once per connection. */
    private val unclaimedInvites = ArrayDeque<JSONObject>()
    private val deleteListeners = CopyOnWriteArrayList<(JSONObject) -> Unit>()
    private val inviteAcceptedListeners = CopyOnWriteArrayList<(JSONObject) -> Unit>()
    private val callOfferListeners = CopyOnWriteArrayList<(JSONObject) -> Unit>()
    private val callAnswerListeners = CopyOnWriteArrayList<(JSONObject) -> Unit>()
    private val callIceListeners = CopyOnWriteArrayList<(JSONObject) -> Unit>()
    private val callControlListeners = CopyOnWriteArrayList<(JSONObject) -> Unit>()

    @Volatile
    private var isConnecting = false

    @Volatile
    private var isAuthenticatedWithServer = false

    @Volatile
    private var challengeReceivedForCurrentConnection = false

    @Volatile
    private var authSigningInProgress = false

    @Volatile
    private var challengeRetryAttemptedForCurrentConnection = false

    @Volatile
    private var lastAuthError: String? = null

    val lastError = MutableStateFlow<String?>(null)

    @Volatile
    private var consecutiveConnectErrors = 0

    /** A few networks block direct WebSockets. Then connections start with plain requests, until the app restarts. */
    @Volatile
    private var startWithPolling = false

    @Volatile
    private var serverDisconnectDelayMs = 3_000L

    @Volatile
    private var backupSinceMs = 0L

    @Volatile
    private var activeServerUrlOverride: String? = null

    @Volatile
    private var activeServerUrl: String? = null

    private var challengeFallbackRunnable: Runnable? = null

    fun normalizeHttpsOrigin(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "https") return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val port = uri.port
        return if (port != -1 && port != 443) {
            "https://$host:$port"
        } else {
            "https://$host"
        }
    }

    private fun setLastError(message: String?) {
        lastAuthError = message
        lastError.value = message
    }

    fun getLastAuthError(): String? = lastAuthError

    @Synchronized
    fun connect(context: Context) {
        val safeContext = context.applicationContext
        appContext = safeContext
        val existing = socket
        if (existing?.connected() == true || isConnecting) return

        isConnecting = true
        val gen = connectionGeneration.incrementAndGet()
        rawDeviceId = DeviceIdManager.getId(safeContext)

        socketScope.launch {
            try {
                val engine = VanishEngine.getInstance(safeContext)
                val serverUrl = activeServerUrlOverride ?: engine.getServerUrl(DEFAULT_SERVER_URL)
                activeServerUrl = serverUrl

                val targetSocket = synchronized(this@SocketHandler) {
                    if (gen != connectionGeneration.get()) return@launch
                    socket ?: run {
                        val opts = IO.Options().apply {
                            forceNew = true
                            reconnection = true
                            reconnectionDelay = 1000
                            // Waits longer and longer while the relay is down, which saves battery and data.
                            // NetworkRules and opening the app cut the wait short.
                            reconnectionDelayMax = 60_000
                            timeout = 20000
                            // Going straight to WebSocket takes one request instead of about five.
                            transports = if (startWithPolling) arrayOf("polling", "websocket") else arrayOf("websocket")
                            secure = serverUrl.startsWith("https://", ignoreCase = true)
                        }
                        IO.socket(serverUrl, opts).also { created ->
                            socket = created
                            setupSocketListeners(created, safeContext)
                        }
                    }
                }
                if (gen == connectionGeneration.get()) {
                    targetSocket.connect()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Connection error: ${e.message}")
                synchronized(this@SocketHandler) {
                    if (gen == connectionGeneration.get()) {
                        isConnecting = false
                    }
                }
            }
        }
    }

    /** Drops the current connection or pending retry and connects again now. Stays off if it was switched off. */
    @Synchronized
    fun reconnectNow(context: Context) {
        if (socket == null) return
        disconnect()
        connect(context)
    }

    /** Connected, or in the middle of the first attempt. */
    fun isBusy(): Boolean = isConnecting || isConnected()

    /** Rotate relay URL (e.g., new Cloudflare quick-tunnel) and reconnect cleanly. */
    @Synchronized
    fun updateServerUrl(context: Context, newHttpsUrl: String) {
        val normalized = normalizeHttpsOrigin(newHttpsUrl)
        if (normalized == null) {
            Log.w(TAG, "Ignored invalid relay URL update (must be valid https origin)")
            return
        }
        VanishEngine.getInstance(context.applicationContext).setServerUrl(normalized)
        activeServerUrlOverride = null
        consecutiveConnectErrors = 0
        setLastError(null)
        disconnect()
        connect(context.applicationContext)
    }

    /** Reset relay URL back to [DEFAULT_SERVER_URL] and reconnect cleanly. */
    @Synchronized
    fun clearServerUrl(context: Context) {
        activeServerUrlOverride = null
        consecutiveConnectErrors = 0
        setLastError(null)
        VanishEngine.getInstance(context.applicationContext).setServerUrl(DEFAULT_SERVER_URL)
        disconnect()
        connect(context.applicationContext)
    }

    /** Contacts meet on the main relay, so don't stay on the backup longer than needed. */
    @Synchronized
    fun returnToPrimaryRelay(context: Context) {
        if (activeServerUrlOverride == null || SystemClock.elapsedRealtime() - backupSinceMs < 10 * 60_000L) return
        activeServerUrlOverride = null
        consecutiveConnectErrors = 0
        disconnect()
        connect(context)
    }

    private fun hasInternet(context: Context): Boolean = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm?.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    } catch (_: RuntimeException) {
        true
    }

    @Synchronized
    fun disconnect() {
        connectionGeneration.incrementAndGet()
        cancelChallengeFallback()
        isAuthenticatedWithServer = false
        isConnecting = false
        challengeReceivedForCurrentConnection = false
        authSigningInProgress = false
        challengeRetryAttemptedForCurrentConnection = false
        activeServerUrl = null
        val old = socket
        socket = null
        old?.let {
            it.off()
            it.disconnect()
        }
    }

    private fun cancelChallengeFallback() {
        challengeFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        challengeFallbackRunnable = null
    }

    private fun setupSocketListeners(s: Socket, context: Context) {
        val engine = VanishEngine.getInstance(context)

        s.on(Socket.EVENT_CONNECT) {
            if (socket !== s) return@on
            synchronized(this@SocketHandler) {
                isConnecting = false
                isAuthenticatedWithServer = false
                challengeReceivedForCurrentConnection = false
                authSigningInProgress = false
                challengeRetryAttemptedForCurrentConnection = false
                consecutiveConnectErrors = 0
            }
            Log.d(TAG, "Connected to relay — awaiting Ed25519 challenge")
            // Server emits auth_challenge automatically on connect; only request manually
            // if none arrives shortly (avoids double-challenge races).
            cancelChallengeFallback()
            val fallback = Runnable {
                if (socket === s &&
                    s.connected() &&
                    !challengeReceivedForCurrentConnection &&
                    !authSigningInProgress &&
                    !isAuthenticatedWithServer
                ) {
                    s.emit("request_auth_challenge", rawDeviceId)
                }
            }
            challengeFallbackRunnable = fallback
            mainHandler.postDelayed(fallback, CHALLENGE_FALLBACK_DELAY_MS)
        }

        s.on(Socket.EVENT_DISCONNECT) { args ->
            if (socket !== s) return@on
            if (args.firstOrNull() == "io server disconnect") {
                // The library only reconnects by itself after network failures.
                val wait = serverDisconnectDelayMs
                serverDisconnectDelayMs = (wait * 2).coerceAtMost(60_000L)
                mainHandler.postDelayed({ if (socket === s && !s.connected()) s.connect() }, wait)
            }
            cancelChallengeFallback()
            synchronized(this@SocketHandler) {
                isAuthenticatedWithServer = false
                isConnecting = false
                challengeReceivedForCurrentConnection = false
                authSigningInProgress = false
            }
        }

        s.on(Socket.EVENT_CONNECT_ERROR) { args ->
            if (socket !== s) return@on
            cancelChallengeFallback()
            val errorCount: Int
            synchronized(this@SocketHandler) {
                isConnecting = false
                if (!s.connected()) {
                    isAuthenticatedWithServer = false
                    challengeReceivedForCurrentConnection = false
                    authSigningInProgress = false
                }
                // Without working internet every relay fails, so that says nothing about this one.
                if (hasInternet(context)) consecutiveConnectErrors += 1
                errorCount = consecutiveConnectErrors
            }
            val reason = args.firstOrNull()?.toString() ?: "unknown"
            Log.w(TAG, "Relay connect error: $reason")
            if (errorCount >= 2 && !startWithPolling) {
                startWithPolling = true
                synchronized(this@SocketHandler) { consecutiveConnectErrors = 0 }
                mainHandler.post { if (socket === s) reconnectNow(context) }
            } else if (errorCount >= 2) {
                val backupUrl = CustomizationStorage.getBackupServerUrl(context)
                    ?.let { normalizeHttpsOrigin(it) }
                val currentOverride = activeServerUrlOverride
                if (currentOverride != null) {
                    Log.w(TAG, "Backup relay failed after $errorCount errors — returning to primary")
                    synchronized(this@SocketHandler) {
                        consecutiveConnectErrors = 0
                        activeServerUrlOverride = null
                    }
                    mainHandler.post {
                        if (socket === s) {
                            disconnect()
                            connect(context)
                        }
                    }
                } else {
                    val primaryUrl = activeServerUrl ?: engine.getServerUrl(DEFAULT_SERVER_URL)
                    if (backupUrl != null && !backupUrl.equals(primaryUrl, ignoreCase = true)) {
                        Log.w(TAG, "Switching to backup relay after $errorCount consecutive errors")
                        synchronized(this@SocketHandler) {
                            consecutiveConnectErrors = 0
                            activeServerUrlOverride = backupUrl
                            backupSinceMs = SystemClock.elapsedRealtime()
                        }
                        mainHandler.post {
                            if (socket === s) {
                                disconnect()
                                connect(context)
                            }
                        }
                    }
                }
            }
        }

        s.on("auth_challenge") { args ->
            if (socket !== s) return@on
            val data = args.getOrNull(0) as? JSONObject ?: return@on
            val nonce = data.optString("nonce", "")
            if (nonce.isBlank()) return@on
            challengeReceivedForCurrentConnection = true
            authSigningInProgress = true
            cancelChallengeFallback()
            socketScope.launch {
                try {
                    val authResponse = engine.signServerAuthChallenge(nonce)
                    // Call signals sent while our connection was dying may be sent again; repeats are ignored here.
                    authResponse.put("redeliverCalls", true)
                    if (socket !== s || !s.connected()) {
                        authSigningInProgress = false
                        return@launch
                    }
                    s.emit("auth_response", authResponse, Ack { ackArgs ->
                        if (socket !== s) return@Ack
                        authSigningInProgress = false
                        val ack = ackArgs.getOrNull(0) as? JSONObject
                        if (ack?.optString("status") == "authenticated") {
                            isAuthenticatedWithServer = true
                            serverDisconnectDelayMs = 3_000L
                            challengeRetryAttemptedForCurrentConnection = false
                            setLastError(null)
                            Log.d(TAG, "Ed25519 server authentication verified")
                            // Upload signed v2 identity bundle
                            s.emit("upload_bundle", engine.getMyIdentityBundleJson())
                            // Synchronize FCM wake registration based on Ghost Mode
                            syncFcmWakeRegistration(context)
                            Outbox.flushAll(context)
                            Receipts.sendAll(context)
                        } else {
                            isAuthenticatedWithServer = false
                            val err = ack?.optString("error")?.ifBlank { "auth_failed" } ?: "auth_failed"
                            Log.w(TAG, "Server auth failed: $err")
                            when (err) {
                                "challenge_expired", "invalid_challenge" -> {
                                    setLastError(err)
                                    if (!challengeRetryAttemptedForCurrentConnection && s.connected()) {
                                        challengeRetryAttemptedForCurrentConnection = true
                                        s.emit("request_auth_challenge", rawDeviceId)
                                    }
                                }
                                "identity_key_mismatch" -> {
                                    setLastError("Identity key mismatch on server")
                                    Log.w(TAG, "Pausing auto-reconnect due to identity_key_mismatch")
                                    s.io().reconnection(false)
                                    mainHandler.post { if (socket === s) disconnect() }
                                }
                                else -> setLastError(err)
                            }
                        }
                    })
                } catch (e: Exception) {
                    authSigningInProgress = false
                    Log.e(TAG, "Auth signing failed: ${e.message}")
                }
            }
        }

        s.on("session_superseded") {
            if (socket !== s) return@on
            Log.w(TAG, "Session superseded by login on another device — disconnecting")
            setLastError("Signed in on another device")
            s.io().reconnection(false)
            mainHandler.post {
                if (socket === s) disconnect()
            }
        }

        s.on("new_message") { args ->
            if (socket !== s) return@on
            val ack = args.lastOrNull() as? Ack
            val data = args.getOrNull(0) as? JSONObject
            val persister = messagePersister
            // Confirm only what is safely stored: anything else stays queued on the relay and comes again.
            when {
                data == null -> ack?.call(JSONObject().put("ok", true))
                persister == null -> Log.w(TAG, "Nobody to store messages yet; leaving it queued on the relay")
                else -> persister(data) { finished -> ack?.call(JSONObject().put("ok", finished)) }
            }
        }

        s.on("delete_message") { args ->
            if (socket !== s) return@on
            val data = args.getOrNull(0) as? JSONObject ?: return@on
            deleteListeners.forEach { it(data) } // same thread as new_message, so the order is kept
        }

        s.on("invite_accepted") { args ->
            if (socket !== s) return@on
            val data = args.getOrNull(0) as? JSONObject ?: return@on
            // Same thread as new_message: a new contact's first message must not overtake the acceptance.
            synchronized(unclaimedInvites) {
                if (inviteAcceptedListeners.isEmpty()) {
                    if (unclaimedInvites.size >= 50) unclaimedInvites.removeFirst()
                    unclaimedInvites.addLast(data)
                } else {
                    inviteAcceptedListeners.forEach { it(data) }
                }
            }
        }

        s.on("call_offer") { args ->
            if (socket !== s) return@on
            val data = args.getOrNull(0) as? JSONObject ?: return@on
            mainHandler.post { callOfferListeners.forEach { it(data) } }
        }

        s.on("call_answer") { args ->
            if (socket !== s) return@on
            val data = args.getOrNull(0) as? JSONObject ?: return@on
            mainHandler.post { callAnswerListeners.forEach { it(data) } }
        }

        s.on("call_ice") { args ->
            if (socket !== s) return@on
            val data = args.getOrNull(0) as? JSONObject ?: return@on
            mainHandler.post { callIceListeners.forEach { it(data) } }
        }

        s.on("call_control") { args ->
            if (socket !== s) return@on
            val data = args.getOrNull(0) as? JSONObject ?: return@on
            mainHandler.post { callControlListeners.forEach { it(data) } }
        }
    }

    fun isConnected(): Boolean = socket?.connected() ?: false
    fun isAuthenticated(): Boolean = isAuthenticatedWithServer

    /**
     * Synchronizes push wake registration with the relay based on Ghost Mode.
     * - Ghost Mode ON: clears any server-side FCM token with zero Google contact.
     * - Ghost Mode OFF: registers the current FCM token for silent background wakes.
     */
    fun syncFcmWakeRegistration(context: Context) {
        val safeContext = context.applicationContext
        val s = socket
        val isAuthed = s != null && s.connected() && isAuthenticatedWithServer

        val prefs = safeContext.getSharedPreferences("vanish_prefs", Context.MODE_PRIVATE)
        if (CustomizationStorage.isGhostModeEnabled(safeContext)) {
            val everRegistered = prefs.getBoolean("fcm_token_ever_registered", false)
            try {
                val fcm = FirebaseMessaging.getInstance()
                fcm.isAutoInitEnabled = false
                // Only call deleteToken() if a token was previously minted so Ghost Mode
                // produces zero unnecessary Google requests on every reconnect.
                if (everRegistered) {
                    fcm.deleteToken().addOnCompleteListener { task ->
                        if (task.isSuccessful) {
                            prefs.edit().putBoolean("fcm_token_ever_registered", false).apply()
                        } else {
                            Log.w(TAG, "Failed to delete local FCM token in Ghost Mode: ${task.exception?.message}")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unable to disable/delete FCM token in Ghost Mode: ${e.message}")
            }
            if (isAuthed && s != null) {
                s.emit("clear_fcm_token", JSONObject(), Ack { ackArgs ->
                    val ack = ackArgs.getOrNull(0) as? JSONObject
                    if (ack?.optBoolean("ok") != true) {
                        Log.w(TAG, "clear_fcm_token failed: ${ack?.optString("error") ?: "unknown"}")
                    } else {
                        Log.d(TAG, "Ghost Mode ON — cleared server FCM token")
                    }
                })
            }
            return
        }

        if (!isAuthed || s == null) return

        try {
            val fcm = FirebaseMessaging.getInstance()
            fcm.isAutoInitEnabled = true
            fcm.token.addOnCompleteListener { task ->
                if (!task.isSuccessful) {
                    Log.w(TAG, "Failed to retrieve FCM token for Wake Mode")
                    return@addOnCompleteListener
                }
                val token = task.result
                if (token.isNullOrBlank()) return@addOnCompleteListener
                if (socket !== s || !s.connected() || !isAuthenticatedWithServer) return@addOnCompleteListener
                if (CustomizationStorage.isGhostModeEnabled(safeContext)) return@addOnCompleteListener
                s.emit("register_fcm_token", JSONObject().put("token", token), Ack { ackArgs ->
                    val ack = ackArgs.getOrNull(0) as? JSONObject
                    if (ack?.optBoolean("ok") != true) {
                        Log.w(TAG, "register_fcm_token failed: ${ack?.optString("error") ?: "unknown"}")
                    } else {
                        prefs.edit().putBoolean("fcm_token_ever_registered", true).apply()
                        Log.d(TAG, "Wake Mode ON — registered FCM token with relay")
                    }
                })
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to sync FCM token: ${e.message}")
        }
    }

    /** Sends an authenticated Double Ratchet v2 envelope over the relay. */
    fun sendEnvelope(
        envelope: RatchetEnvelope,
        senderBundle: IdentityBundle? = null,
        onResult: (String) -> Unit
    ) = sendPacket(buildWirePacket(envelope, senderBundle), onResult)

    fun buildWirePacket(envelope: RatchetEnvelope, senderBundle: IdentityBundle?): JSONObject =
        JSONObject().apply {
            put("protocol", RatchetPrimitives.PROTOCOL_VERSION)
            put("receiverId", envelope.receiverId)
            put("senderId", envelope.senderId)
            put("messageId", envelope.messageId)
            put("timestamp", envelope.timestampMs)
            put("isEncrypted", true)
            put("isBlurred", envelope.isBlurred)
            put("envelope", envelope.toJson())
            // On every packet alike, so it says nothing about what is inside.
            put("receipts", true)
            if (senderBundle != null) {
                put("senderBundle", JSONObject().apply {
                    put("version", senderBundle.version)
                    put("userId", senderBundle.userId)
                    put("x25519PublicKeyB64", senderBundle.x25519PublicKeyB64)
                    put("ed25519PublicKeyB64", senderBundle.ed25519PublicKeyB64)
                    put("ratchetPublicKeyB64", senderBundle.ratchetPublicKeyB64)
                    put("timestampMs", senderBundle.timestampMs)
                    put("signatureB64", senderBundle.signatureB64)
                })
            }
        }

    /** Sends a packet from [buildWirePacket]. Reports "delivered", "queued" or the reason it was not accepted. */
    fun sendPacket(wireJson: JSONObject, onResult: (String) -> Unit) {
        val s = socket
        if (s == null || !s.connected()) {
            onResult("disconnected")
            return
        }
        if (!isAuthenticatedWithServer) {
            onResult("unauthenticated")
            return
        }

        val completed = AtomicBoolean(false)
        val timeoutRunnable = Runnable {
            if (completed.compareAndSet(false, true)) {
                Log.w(TAG, "send_message ack timed out")
                onResult("timeout")
            }
        }
        mainHandler.postDelayed(timeoutRunnable, ACK_TIMEOUT_MS)

        s.emit("send_message", wireJson, Ack { args ->
            if (completed.compareAndSet(false, true)) {
                mainHandler.removeCallbacks(timeoutRunnable)
                val response = args.getOrNull(0) as? JSONObject
                val status = response?.optString("status") ?: "unknown"
                onResult(if (status == "error") response?.optString("error")?.ifBlank { status } ?: status else status)
            }
        })
    }

    /** Fetches a peer's signed v2 [IdentityBundle] from the relay server. */
    fun fetchIdentityBundle(friendId: String, onResult: (IdentityBundle?) -> Unit) {
        val s = socket
        val ctx = appContext
        if (s == null || ctx == null || !s.connected()) {
            onResult(null)
            return
        }
        if (!isAuthenticatedWithServer) {
            Log.w(TAG, "Cannot fetch bundle before relay authentication completes")
            onResult(null)
            return
        }

        val completed = AtomicBoolean(false)
        val timeoutRunnable = Runnable {
            if (completed.compareAndSet(false, true)) {
                Log.w(TAG, "get_bundle ack timed out")
                onResult(null)
            }
        }
        mainHandler.postDelayed(timeoutRunnable, ACK_TIMEOUT_MS)

        s.emit("get_bundle", friendId, Ack { args ->
            if (completed.compareAndSet(false, true)) {
                mainHandler.removeCallbacks(timeoutRunnable)
                val raw = args.firstOrNull() as? JSONObject
                val bundle = raw?.let { VanishEngine.getInstance(ctx).parseIdentityBundle(it) }
                onResult(bundle)
            }
        })
    }

    /** Backward-compatible signature retained; blocks unencrypted/legacy sends. */
    fun sendMessage(
        to: String,
        from: String,
        message: String,
        msgId: String,
        isBlurred: Boolean,
        isEncrypted: Boolean,
        onResult: (String) -> Unit
    ) {
        Log.e(TAG, "Blocked legacy v1 sendMessage() — use sendEnvelope() with Double Ratchet v2")
        onResult("error_legacy_blocked")
    }

    /** Last step before a wipe: the relay forgets our push address. */
    fun forgetPushToken() {
        val s = socket ?: return
        if (s.connected() && isAuthenticatedWithServer) s.emit("clear_fcm_token", JSONObject())
    }

    /** Sends an Ed25519-signed delete request so spoofed wipes are rejected. */
    fun deleteMessage(to: String, messageId: String) {
        val s = socket ?: return
        val ctx = appContext ?: return
        if (!s.connected() || !isAuthenticatedWithServer) {
            Log.w(TAG, "Skipping remote delete while unauthenticated/disconnected")
            return
        }
        val signedDelete = VanishEngine.getInstance(ctx).createSignedDeleteRequest(to, messageId)
        s.emit("delete_message", signedDelete)
    }

    /** Registers a sealed, expiring, single-use invite blob on the relay server. */
    fun createInvite(
        lookupId: String,
        sealedBlob: String,
        expiresAtMs: Long,
        pinHashB64: String? = null,
        onResult: (Boolean, String) -> Unit
    ) {
        val s = socket
        if (s == null || !s.connected()) {
            onResult(false, "disconnected")
            return
        }
        if (!isAuthenticatedWithServer) {
            onResult(false, "unauthenticated")
            return
        }

        val payload = JSONObject().apply {
            put("lookupId", lookupId)
            put("sealedBlob", sealedBlob)
            put("expiresAtMs", expiresAtMs)
            if (pinHashB64 != null) put("pinHashB64", pinHashB64)
        }

        val completed = AtomicBoolean(false)
        val timeoutRunnable = Runnable {
            if (completed.compareAndSet(false, true)) {
                Log.w(TAG, "create_invite ack timed out")
                onResult(false, "timeout")
            }
        }
        mainHandler.postDelayed(timeoutRunnable, ACK_TIMEOUT_MS)

        s.emit("create_invite", payload, Ack { args ->
            if (completed.compareAndSet(false, true)) {
                mainHandler.removeCallbacks(timeoutRunnable)
                val response = args.getOrNull(0) as? JSONObject
                val status = response?.optString("status") ?: "unknown"
                if (status == "ok") {
                    // A relay that hasn't been updated ignores the PIN check.
                    val isPinWeak = pinHashB64 != null && response?.optBoolean("pinProtected", false) != true
                    onResult(true, if (isPinWeak) INVITE_PIN_WEAK else "ok")
                } else {
                    val error = response?.optString("error")?.ifBlank { status } ?: status
                    onResult(false, error)
                }
            }
        })
    }

    /** Read-only peek of an invite blob; never consumes the invite. [pinProofB64] is only sent if the relay asks. */
    fun peekInvite(
        lookupId: String,
        pinProofB64: String? = null,
        onResult: (sealedBlob: String?, expiresAtMs: Long, error: String?) -> Unit
    ) = peek(lookupId) { sealedBlob, expiresAtMs, error ->
        if (error == "pin_required" && pinProofB64 != null) {
            peek(JSONObject().put("lookupId", lookupId).put("pinProofB64", pinProofB64), onResult)
        } else {
            onResult(sealedBlob, expiresAtMs, error)
        }
    }

    private fun peek(
        request: Any,
        onResult: (sealedBlob: String?, expiresAtMs: Long, error: String?) -> Unit
    ) {
        val s = socket
        if (s == null || !s.connected()) {
            onResult(null, 0L, "disconnected")
            return
        }
        if (!isAuthenticatedWithServer) {
            onResult(null, 0L, "unauthenticated")
            return
        }

        val completed = AtomicBoolean(false)
        val timeoutRunnable = Runnable {
            if (completed.compareAndSet(false, true)) {
                Log.w(TAG, "peek_invite ack timed out")
                onResult(null, 0L, "timeout")
            }
        }
        mainHandler.postDelayed(timeoutRunnable, ACK_TIMEOUT_MS)

        s.emit("peek_invite", request, Ack { args ->
            if (completed.compareAndSet(false, true)) {
                mainHandler.removeCallbacks(timeoutRunnable)
                val response = args.getOrNull(0) as? JSONObject
                val status = response?.optString("status")
                if (status == "ok") {
                    val sealedBlob = response.optString("sealedBlob", "").ifBlank { null }
                    val expiresAtMs = response.optLong("expiresAtMs", 0L)
                    if (sealedBlob != null) {
                        onResult(sealedBlob, expiresAtMs, null)
                    } else {
                        onResult(null, 0L, "invalid_response")
                    }
                } else {
                    val error = response?.optString("error")?.ifBlank { "unknown" } ?: "unknown"
                    onResult(null, 0L, error)
                }
            }
        })
    }

    /** Atomically consumes a single-use invite and forwards the sealed acceptance blob to its creator. */
    fun acceptInvite(
        lookupId: String,
        sealedAcceptBlob: String,
        pinProofB64: String?,
        onResult: (Boolean, String) -> Unit
    ) {
        val s = socket
        if (s == null || !s.connected()) {
            onResult(false, "disconnected")
            return
        }
        if (!isAuthenticatedWithServer) {
            onResult(false, "unauthenticated")
            return
        }

        val payload = JSONObject().apply {
            put("lookupId", lookupId)
            put("sealedAcceptBlob", sealedAcceptBlob)
            if (pinProofB64 != null) put("pinProofB64", pinProofB64)
        }

        val completed = AtomicBoolean(false)
        val timeoutRunnable = Runnable {
            if (completed.compareAndSet(false, true)) {
                Log.w(TAG, "accept_invite ack timed out")
                onResult(false, "timeout")
            }
        }
        mainHandler.postDelayed(timeoutRunnable, ACK_TIMEOUT_MS)

        s.emit("accept_invite", payload, Ack { args ->
            if (completed.compareAndSet(false, true)) {
                mainHandler.removeCallbacks(timeoutRunnable)
                val response = args.getOrNull(0) as? JSONObject
                val status = response?.optString("status") ?: "unknown"
                if (status == "accepted") {
                    onResult(true, "accepted")
                } else {
                    val error = response?.optString("error")?.ifBlank { status } ?: status
                    onResult(false, error)
                }
            }
        })
    }

    /**
     * Like [acceptInvite], but settles what happened when the answer got lost: if a repeat says the invite is
     * already used, our first try is the one that used it.
     */
    fun acceptInviteReliably(
        lookupId: String,
        sealedAcceptBlob: String,
        pinProofB64: String?,
        attempt: Int = 0,
        mayHaveArrived: Boolean = false,
        onResult: (Boolean, String) -> Unit
    ) {
        acceptInvite(lookupId, sealedAcceptBlob, pinProofB64) { ok, error ->
            when {
                ok || (mayHaveArrived && error == "already_used") -> onResult(true, "accepted")
                attempt < 4 && (error == "timeout" ||
                    (mayHaveArrived && (error == "disconnected" || error == "unauthenticated"))) ->
                    mainHandler.postDelayed({
                        acceptInviteReliably(lookupId, sealedAcceptBlob, pinProofB64, attempt + 1, true, onResult)
                    }, 3_000L)
                else -> onResult(false, error)
            }
        }
    }

    private fun emitCallEvent(
        eventName: String,
        payload: JSONObject,
        onResult: ((ok: Boolean, error: String?) -> Unit)? = null
    ) {
        val s = socket
        if (s == null || !s.connected() || !isAuthenticatedWithServer) {
            onResult?.invoke(false, "not_authenticated")
            return
        }

        val completed = AtomicBoolean(false)
        val timeoutRunnable = Runnable {
            if (completed.compareAndSet(false, true)) {
                onResult?.invoke(false, "timeout")
            }
        }
        mainHandler.postDelayed(timeoutRunnable, ACK_TIMEOUT_MS)

        s.emit(eventName, payload, Ack { args ->
            if (completed.compareAndSet(false, true)) {
                mainHandler.removeCallbacks(timeoutRunnable)
                val response = args.getOrNull(0) as? JSONObject
                val status = response?.optString("status", "") ?: ""
                val ok = when {
                    response == null -> false
                    response.has("ok") -> response.optBoolean("ok", false)
                    status == "ok" || status == "delivered" || status == "relayed" || status == "forwarded" -> true
                    else -> false
                }
                if (ok) {
                    onResult?.invoke(true, null)
                } else {
                    val error = response?.optString("error")?.ifBlank { status.ifBlank { "unknown" } }
                        ?: status.ifBlank { "unknown" }
                    onResult?.invoke(false, error)
                }
            }
        })
    }

    fun sendCallOffer(payload: JSONObject, onResult: ((ok: Boolean, error: String?) -> Unit)? = null) {
        emitCallEvent("call_offer", payload, onResult)
    }

    fun sendCallAnswer(payload: JSONObject, onResult: ((ok: Boolean, error: String?) -> Unit)? = null) {
        emitCallEvent("call_answer", payload, onResult)
    }

    fun sendCallIce(payload: JSONObject, onResult: ((ok: Boolean, error: String?) -> Unit)? = null) {
        emitCallEvent("call_ice", payload, onResult)
    }

    fun sendCallControl(payload: JSONObject, onResult: ((ok: Boolean, error: String?) -> Unit)? = null) {
        emitCallEvent("call_control", payload, onResult)
    }

    fun setMessagePersister(persister: (JSONObject, (Boolean) -> Unit) -> Unit) {
        messagePersister = persister
    }

    fun clearMessagePersister(persister: (JSONObject, (Boolean) -> Unit) -> Unit) {
        if (messagePersister === persister) messagePersister = null
    }

    fun addDeleteListener(l: (JSONObject) -> Unit) {
        if (!deleteListeners.contains(l)) deleteListeners.add(l)
    }

    fun removeDeleteListener(l: (JSONObject) -> Unit) {
        deleteListeners.remove(l)
    }

    fun addInviteAcceptedListener(l: (JSONObject) -> Unit) {
        synchronized(unclaimedInvites) {
            if (!inviteAcceptedListeners.contains(l)) inviteAcceptedListeners.add(l)
            while (unclaimedInvites.isNotEmpty()) l(unclaimedInvites.removeFirst())
        }
    }

    fun removeInviteAcceptedListener(l: (JSONObject) -> Unit) {
        inviteAcceptedListeners.remove(l)
    }

    fun addCallOfferListener(l: (JSONObject) -> Unit) {
        if (!callOfferListeners.contains(l)) callOfferListeners.add(l)
    }

    fun removeCallOfferListener(l: (JSONObject) -> Unit) {
        callOfferListeners.remove(l)
    }

    fun addCallAnswerListener(l: (JSONObject) -> Unit) {
        if (!callAnswerListeners.contains(l)) callAnswerListeners.add(l)
    }

    fun removeCallAnswerListener(l: (JSONObject) -> Unit) {
        callAnswerListeners.remove(l)
    }

    fun addCallIceListener(l: (JSONObject) -> Unit) {
        if (!callIceListeners.contains(l)) callIceListeners.add(l)
    }

    fun removeCallIceListener(l: (JSONObject) -> Unit) {
        callIceListeners.remove(l)
    }

    fun addCallControlListener(l: (JSONObject) -> Unit) {
        if (!callControlListeners.contains(l)) callControlListeners.add(l)
    }

    fun removeCallControlListener(l: (JSONObject) -> Unit) {
        callControlListeners.remove(l)
    }

    fun getSocket(): Socket? = socket
}
