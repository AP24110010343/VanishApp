package com.example.vanish.engine

import android.content.Context
import android.util.Log
import com.example.vanish.CustomizationStorage
import com.example.vanish.SocketHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * Android coroutine scheduler for Ghost Burst encrypted cover traffic.
 *
 * Guarantees:
 *  - Refuses to start (and immediately halts mid-burst) whenever Ghost Mode is off
 *    so cover packets NEVER trigger Firebase push pings.
 *  - Enforces [GhostBurstProtocol.canAddBurst] so concurrent bursts stay below the
 *    relay server's 40 events / 10s rate limit.
 *  - Pauses cover traffic for a peer as soon as an ack reports `"queued"` so dummy
 *    packets never fill the 25-message per-sender offline queue.
 *  - Lets real messages ride the next scheduled beat (via [enqueueRealMessage]) so
 *    real sends blend seamlessly with cover traffic; flushes queued callbacks on stop.
 */
class GhostBurstManager private constructor(private val appContext: Context) {

    private data class BurstSession(
        val pace: GhostBurstProtocol.Pace,
        val expiresAtMs: Long,
        val job: Job
    )

    companion object {
        private const val TAG = "GhostBurstManager"
        private const val MSG_ID_LENGTH = 16
        private const val MSG_ID_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

        @Volatile
        private var instance: GhostBurstManager? = null

        fun getInstance(context: Context): GhostBurstManager {
            return instance ?: synchronized(this) {
                instance ?: GhostBurstManager(context.applicationContext).also { instance = it }
            }
        }
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val engine = VanishEngine.getInstance(appContext)
    private val secureRandom = SecureRandom()

    private val activeBursts = ConcurrentHashMap<String, BurstSession>()
    private val pausedPeers = ConcurrentHashMap.newKeySet<String>()
    /** Cover packets the relay did not take. Sent again instead of encrypting new ones, which would leave gaps. */
    private val unsentDummies = ConcurrentHashMap<String, org.json.JSONObject>()
    private val pendingRealMessages = ConcurrentHashMap<String, ArrayDeque<() -> Unit>>()
    private val startLock = Any()

    fun startBurst(
        peerId: String,
        duration: GhostBurstProtocol.Duration,
        pace: GhostBurstProtocol.Pace
    ): Result<Unit> {
        if (!CustomizationStorage.isGhostModeEnabled(appContext)) {
            return Result.failure(
                IllegalStateException("Ghost Mode must be enabled for cover traffic")
            )
        }
        if (!engine.hasSession(peerId)) {
            return Result.failure(
                IllegalStateException("No secure session with $peerId")
            )
        }

        synchronized(startLock) {
            val now = System.currentTimeMillis()
            val otherActivePaces = activeBursts
                .filterKeys { it != peerId }
                .values
                .filter { it.job.isActive && now < it.expiresAtMs }
                .map { it.pace }
            if (!GhostBurstProtocol.canAddBurst(otherActivePaces, pace)) {
                return Result.failure(
                    IllegalStateException(
                        "Cannot add ${pace.label} burst: would exceed safe server rate-limit budget (${GhostBurstProtocol.SAFE_BURST_BUDGET_PER_10S}/10s)"
                    )
                )
            }

            // Cancel any previous burst for this peer without flushing queued real messages.
            activeBursts.remove(peerId)?.job?.cancel()
            pausedPeers.remove(peerId)

            val expiresAtMs = now + duration.durationMs
            lateinit var session: BurstSession
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    while (isActive && System.currentTimeMillis() < expiresAtMs) {
                        if (!CustomizationStorage.isGhostModeEnabled(appContext)) {
                            Log.i(TAG, "Halting burst for peer: Ghost Mode disabled")
                            break
                        }

                        val delayMs = GhostBurstProtocol.nextJitteredDelayMs(pace)
                        val remainingMs = expiresAtMs - System.currentTimeMillis()
                        if (remainingMs <= 0L) break
                        delay(minOf(delayMs, remainingMs))

                        if (!isActive || System.currentTimeMillis() >= expiresAtMs) break
                        if (!CustomizationStorage.isGhostModeEnabled(appContext)) break
                        if (pausedPeers.contains(peerId)) continue
                        if (!SocketHandler.isAuthenticated()) continue

                        val realBeatCallback = pollRealMessage(peerId)
                        if (realBeatCallback != null) {
                            try {
                                realBeatCallback()
                            } catch (e: Exception) {
                                Log.w(TAG, "Real beat callback failed: ${e.message}")
                            }
                            continue
                        }

                        sendDummyBeat(peerId)
                    }
                } finally {
                    val toFlush = synchronized(startLock) {
                        if (activeBursts.remove(peerId, session)) {
                            pausedPeers.remove(peerId)
                            drainPendingRealMessagesLocked(peerId)
                        } else {
                            emptyList()
                        }
                    }
                    invokeCallbacks(toFlush)
                }
            }
            session = BurstSession(pace = pace, expiresAtMs = expiresAtMs, job = job)
            activeBursts[peerId] = session
            job.start()
        }

        return Result.success(Unit)
    }

    fun stopBurst(peerId: String) {
        val removed: BurstSession?
        val toFlush: List<() -> Unit>
        synchronized(startLock) {
            removed = activeBursts.remove(peerId)
            pausedPeers.remove(peerId)
            toFlush = drainPendingRealMessagesLocked(peerId)
        }
        removed?.job?.cancel()
        invokeCallbacks(toFlush)
    }

    fun stopAll() {
        val jobs: List<Job>
        val toFlush: List<() -> Unit>
        synchronized(startLock) {
            val peerIds = activeBursts.keys.toList()
            jobs = activeBursts.values.map { it.job }
            activeBursts.clear()
            pausedPeers.clear()
            toFlush = (peerIds + pendingRealMessages.keys.toList())
                .distinct()
                .flatMap { drainPendingRealMessagesLocked(it) }
        }
        jobs.forEach { it.cancel() }
        invokeCallbacks(toFlush)
    }

    fun isBurstActive(peerId: String): Boolean {
        val session = activeBursts[peerId] ?: return false
        return session.job.isActive && System.currentTimeMillis() < session.expiresAtMs
    }

    fun isBurstPaused(peerId: String): Boolean =
        isBurstActive(peerId) && pausedPeers.contains(peerId)

    /**
     * Queues a real message send callback to ride the next scheduled cover-traffic beat.
     * Returns true if queued, or false if the caller should send immediately.
     */
    fun enqueueRealMessage(peerId: String, onBeatSend: () -> Unit): Boolean {
        synchronized(startLock) {
            if (!isBurstActive(peerId) || pausedPeers.contains(peerId) || !SocketHandler.isAuthenticated()) {
                return false
            }
            val queue = pendingRealMessages.getOrPut(peerId) { ArrayDeque() }
            queue.addLast(onBeatSend)
            return true
        }
    }

    fun onDeliveryAck(peerId: String, status: String) {
        when (status.lowercase()) {
            "queued" -> {
                val toFlush = synchronized(startLock) {
                    if (isBurstActive(peerId)) {
                        pausedPeers.add(peerId)
                        drainPendingRealMessagesLocked(peerId)
                    } else {
                        emptyList()
                    }
                }
                if (toFlush.isNotEmpty() || pausedPeers.contains(peerId)) {
                    invokeCallbacks(toFlush)
                }
            }
            "delivered", "sent" -> {
                onPeerActive(peerId)
            }
        }
    }

    fun onPeerActive(peerId: String) {
        synchronized(startLock) {
            pausedPeers.remove(peerId)
        }
    }

    private fun sendDummyBeat(peerId: String) {
        try {
            val packet = unsentDummies.remove(peerId) ?: run {
                val envelope = engine.encryptOutgoingDummy(peerId, generateMessageId())
                val bundle = if (engine.shouldIncludeSenderBundle(peerId)) engine.getMyIdentityBundle() else null
                SocketHandler.buildWirePacket(envelope, bundle)
            }
            SocketHandler.sendPacket(packet) { status ->
                if (status != "delivered" && status != "queued") unsentDummies[peerId] = packet
                onDeliveryAck(peerId, status)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Dummy beat skipped: ${e.message}")
            if (e is IdentityKeyChangedException || e is SecurityVerificationException) {
                stopBurst(peerId)
            }
        }
    }

    private fun pollRealMessage(peerId: String): (() -> Unit)? {
        synchronized(startLock) {
            val queue = pendingRealMessages[peerId] ?: return null
            return queue.pollFirst()
        }
    }

    private fun drainPendingRealMessagesLocked(peerId: String): List<() -> Unit> {
        val queue = pendingRealMessages.remove(peerId) ?: return emptyList()
        return ArrayList(queue).also { queue.clear() }
    }

    private fun invokeCallbacks(callbacks: List<() -> Unit>) {
        for (callback in callbacks) {
            try {
                callback()
            } catch (e: Exception) {
                Log.w(TAG, "Failed flushing real message: ${e.message}")
            }
        }
    }

    private fun generateMessageId(): String {
        val chars = CharArray(MSG_ID_LENGTH)
        for (i in chars.indices) {
            chars[i] = MSG_ID_ALPHABET[secureRandom.nextInt(MSG_ID_ALPHABET.length)]
        }
        return String(chars)
    }
}
