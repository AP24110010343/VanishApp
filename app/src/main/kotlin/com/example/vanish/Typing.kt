package com.example.vanish

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.example.vanish.engine.ReceiptProtocol
import com.example.vanish.engine.VanishEngine
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Who is typing right now. The signal is encrypted like a message, so the relay cannot recognise it.
 * Nothing about it is stored.
 */
object Typing {
    private const val TAG = "Vanish_Typing"
    /** A little longer than the time between two signals, so the fade does not blink. */
    private const val SHOWN_MS = TypingPace.INTERVAL_MS + 2_000L
    private const val TOO_OLD_MS = 15_000L

    private val _friends = MutableStateFlow<Set<String>>(emptySet())
    /** The contacts who are typing to us. */
    val friends: StateFlow<Set<String>> = _friends.asStateFlow()

    private val pace = TypingPace()
    private val expiry = HashMap<String, Job>()
    /** Contacts whose app knows these signals. Older versions would show them as a message. */
    private val capable = ConcurrentHashMap.newKeySet<String>()
    /** Signals the relay did not take. Sent again, because an encrypted packet that is dropped leaves a gap. */
    private val unsent = ConcurrentHashMap<String, JSONObject>()

    fun textChanged(context: Context, friendId: String, hasText: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!hasText) return pace.restart(friendId, now)
        if (!SocketHandler.isAuthenticated() || !pace.take(friendId, now)) return
        val app = context.applicationContext
        VanishApp.scope.launch {
            try {
                if (friendId !in capable) {
                    val contact = ContactStorage.getContacts(app).firstOrNull { it.id == friendId }
                    if (contact?.understandsSignals != true) return@launch
                    capable.add(friendId)
                }
                val engine = VanishEngine.getInstance(app)
                if (!engine.hasSession(friendId)) return@launch
                val packet = unsent.remove(friendId) ?: run {
                    val packetId = UUID.randomUUID().toString().replace("-", "").take(16)
                    val envelope = engine.encryptOutgoingMessage(friendId, ReceiptProtocol.TYPING, packetId, false)
                    val bundle = if (engine.shouldIncludeSenderBundle(friendId)) engine.getMyIdentityBundle() else null
                    SocketHandler.buildWirePacket(envelope, bundle)
                }
                SocketHandler.sendPacket(packet) { status ->
                    if (status != "delivered" && status != "queued") unsent[friendId] = packet
                    pace.onStatus(friendId, status)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Typing signal not sent: ${e.javaClass.simpleName}")
            }
        }
    }

    fun onStatus(friendId: String, status: String) = pace.onStatus(friendId, status)

    /** A genuine packet from [friendId] arrived, so they are online. */
    suspend fun onPacket(context: Context, friendId: String, understandsSignals: Boolean) {
        pace.onStatus(friendId, "delivered")
        if (understandsSignals && capable.add(friendId)) {
            ContactStorage.modifyContact(context, friendId) { it.copy(understandsSignals = true) }
        }
    }

    fun started(friendId: String, sentAt: Long) {
        if (abs(System.currentTimeMillis() - sentAt) > TOO_OLD_MS) return // waited at the relay
        synchronized(expiry) {
            expiry.remove(friendId)?.cancel()
            _friends.update { it + friendId }
            expiry[friendId] = VanishApp.scope.launch {
                delay(SHOWN_MS)
                _friends.update { it - friendId }
            }
        }
    }

    fun stopped(friendId: String) {
        synchronized(expiry) {
            expiry.remove(friendId)?.cancel()
            _friends.update { it - friendId }
        }
    }
}
