package com.example.vanish

import android.content.Context
import android.util.Log
import com.example.vanish.engine.Receipt
import com.example.vanish.engine.ReceiptProtocol
import com.example.vanish.engine.VanishEngine
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** Tells contacts when their messages arrived and were read. What is still owed is kept in the database. */
object Receipts {
    private const val TAG = "Vanish_Receipts"
    /** Collects a burst of messages into one packet. */
    private const val COLLECT_MS = 600L

    private val jobs = HashMap<String, Job>()
    private val sending = Mutex()

    fun send(context: Context, friendId: String) {
        val app = context.applicationContext
        synchronized(jobs) {
            jobs[friendId]?.cancel()
            jobs[friendId] = VanishApp.scope.launch {
                delay(COLLECT_MS)
                // A job of its own, so a newer call cannot cancel a packet that is already being encrypted.
                VanishApp.scope.launch { sendOwed(app, friendId) }
            }
        }
    }

    /** Sends what was still owed when the app was last closed. */
    fun sendAll(context: Context) {
        val app = context.applicationContext
        VanishApp.scope.launch {
            try {
                AppDatabase.getDatabase(app).messageDao().friendsOwedReceipts().forEach { sendOwed(app, it) }
            } catch (e: Exception) {
                Log.e(TAG, "Receipts unavailable: ${e.javaClass.simpleName}")
            }
        }
    }

    private suspend fun sendOwed(app: Context, friendId: String) = sending.withLock {
        try {
            val engine = VanishEngine.getInstance(app)
            val dao = AppDatabase.getDatabase(app).messageDao()
            while (engine.hasSession(friendId)) {
                val owed = dao.owedReceipts(friendId, ReceiptProtocol.MAX_PER_PACKET)
                if (owed.isEmpty()) return@withLock
                val payload = ReceiptProtocol.encode(owed.map { Receipt(it.messageId, it.creationTime, it.readAt) })
                val packetId = UUID.randomUUID().toString().replace("-", "").take(16)
                val envelope = engine.encryptOutgoingMessage(friendId, payload, packetId, false)
                val bundle = if (engine.shouldIncludeSenderBundle(friendId)) engine.getMyIdentityBundle() else null
                Outbox.enqueueReceipts(app, envelope, bundle, owed)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Receipts not sent: ${e.javaClass.simpleName}")
        }
    }
}
