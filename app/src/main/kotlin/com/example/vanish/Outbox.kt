package com.example.vanish

import android.content.Context
import android.util.Log
import android.widget.Toast
import androidx.room.Entity
import androidx.room.PrimaryKey
import com.example.vanish.engine.GhostBurstManager
import com.example.vanish.engine.IdentityBundle
import com.example.vanish.engine.RatchetEnvelope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/** An already encrypted message the relay has not confirmed yet. */
@Entity(tableName = "outbox")
data class OutboxEntry(
    @PrimaryKey val messageId: String,
    val friendId: String,
    val wireJson: String,
    val createdAt: Long
)

/**
 * Keeps every outgoing message until the relay confirms it, across lost connections and app restarts.
 * The same encrypted packet is sent again each time, so a message that did arrive is never shown twice.
 */
object Outbox {
    private const val TAG = "Vanish_Outbox"
    private const val MAX_AGE_MS = 24L * 60 * 60 * 1000 // messages are kept for 24 hours
    private const val RETRY_BASE_MS = 10_000L
    private const val RETRY_MAX_MS = 120_000L
    /** Repeating these can never succeed. */
    private val PERMANENT_ERRORS = setOf("protocol_v2_required", "invalid_routing", "payload_too_large")

    private val sending = ConcurrentHashMap<String, Job>()
    private val inFlight = AtomicInteger(0)
    @Volatile private var retryJob: Job? = null
    @Volatile private var retryDelayMs = RETRY_BASE_MS

    /** True while a message is on its way, so the connection must not be closed yet. */
    val isSending: Boolean get() = inFlight.get() > 0

    /** Stores a packet (with its chat bubble, if it has one) and sends it as soon as possible. */
    suspend fun enqueue(
        context: Context,
        envelope: RatchetEnvelope,
        senderBundle: IdentityBundle?,
        bubble: Message? = null,
        maxMessages: Int = 0
    ) {
        val entry = entryFor(envelope, senderBundle)
        AppDatabase.getDatabase(context).messageDao().insertOutgoing(entry, bubble, maxMessages)
        flush(context, entry.friendId)
    }

    /** Stores a packet that reports [receipts] and sends it as soon as possible. */
    suspend fun enqueueReceipts(
        context: Context,
        envelope: RatchetEnvelope,
        senderBundle: IdentityBundle?,
        receipts: List<OwedReceipt>
    ) {
        val entry = entryFor(envelope, senderBundle)
        AppDatabase.getDatabase(context).messageDao().insertReceiptPacket(entry, receipts)
        flush(context, entry.friendId)
    }

    private fun entryFor(envelope: RatchetEnvelope, senderBundle: IdentityBundle?) = OutboxEntry(
        messageId = envelope.messageId,
        friendId = envelope.receiverId,
        wireJson = SocketHandler.buildWirePacket(envelope, senderBundle).toString(),
        createdAt = System.currentTimeMillis()
    )

    /** Sends everything that is waiting. Called whenever the relay connection becomes ready. */
    fun flushAll(context: Context) {
        val app = context.applicationContext
        VanishApp.scope.launch {
            try {
                val dao = AppDatabase.getDatabase(app).messageDao()
                dao.deleteOldOutbox(System.currentTimeMillis() - MAX_AGE_MS)
                dao.friendsWithOutbox().forEach { flush(app, it) }
            } catch (e: Exception) {
                Log.e(TAG, "Outbox unavailable: ${e.javaClass.simpleName}")
            }
        }
    }

    /** One sender per chat, so messages leave in the order they were written. */
    private fun flush(context: Context, friendId: String) {
        val app = context.applicationContext
        synchronized(sending) {
            val previous = sending[friendId]
            sending[friendId] = VanishApp.scope.launch {
                previous?.join()
                try {
                    sendWaiting(app, friendId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Sending failed: ${e.javaClass.simpleName}")
                    retryLater(app)
                }
            }
        }
    }

    private suspend fun sendWaiting(app: Context, friendId: String) {
        val dao = AppDatabase.getDatabase(app).messageDao()
        for (messageId in dao.outboxIds(friendId)) {
            if (!SocketHandler.isAuthenticated()) return // flushAll runs again after reconnecting
            val entry = dao.outboxEntry(messageId) ?: continue
            inFlight.incrementAndGet()
            val status = try {
                send(JSONObject(entry.wireJson))
            } finally {
                inFlight.decrementAndGet()
            }
            GhostBurstManager.getInstance(app).onDeliveryAck(friendId, status)
            Typing.onStatus(friendId, status)
            when (status) {
                "delivered", "queued" -> {
                    dao.confirmSent(messageId, delivered = status == "delivered", now = System.currentTimeMillis())
                    retryDelayMs = RETRY_BASE_MS
                }
                in PERMANENT_ERRORS -> {
                    dao.deleteMessage(messageId)
                    VanishApp.scope.launch(Dispatchers.Main) {
                        Toast.makeText(app, "A message couldn't be sent", Toast.LENGTH_SHORT).show()
                    }
                }
                else -> {
                    Log.w(TAG, "Relay did not confirm ($status); will retry")
                    retryLater(app)
                    return
                }
            }
        }
    }

    private suspend fun send(packet: JSONObject): String = suspendCancellableCoroutine { cont ->
        SocketHandler.sendPacket(packet) { status -> if (cont.isActive) cont.resume(status) }
    }

    @Synchronized
    private fun retryLater(app: Context) {
        if (retryJob?.isActive == true) return
        val wait = retryDelayMs
        retryDelayMs = (wait * 2).coerceAtMost(RETRY_MAX_MS)
        retryJob = VanishApp.scope.launch {
            delay(wait)
            synchronized(this@Outbox) { retryJob = null }
            if (SocketHandler.isAuthenticated()) flushAll(app)
        }
    }
}
