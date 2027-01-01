package com.example.vanish.engine

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.example.vanish.engine.RatchetPrimitives.b64Decode
import com.example.vanish.engine.RatchetPrimitives.b64Encode
import com.google.gson.Gson

/**
 * Hardware-keystore-wrapped persistent store for Vanish Engine v2:
 *  - Long-term X25519 identity keypair
 *  - Long-term Ed25519 signing keypair
 *  - Initial DH ratchet keypair (for QR / Light Touch bootstrap)
 *  - Pinned peer identity bundles + trust state (TOFU / QR / Light Touch / KEY_CHANGED)
 *  - Per-peer Double Ratchet session state
 *  - Persistent ReplayGuard state
 *  - Runtime-configurable relay server URL (no recompile when Cloudflare tunnel changes)
 */
class RatchetSessionStore(context: Context) {

    data class PinnedPeer(
        val bundle: IdentityBundle,
        val trustState: TrustState,
        val safetyNumber: String,
        val pinnedAtMs: Long = System.currentTimeMillis()
    )

    data class PendingInvite(
        val lookupId: String,
        val inviteSecretB64: String,
        val optionalPin: String,
        val myDisplayName: String,
        val mlKemPrivB64: String,
        val mlKemPubB64: String,
        val expiresAtMs: Long
    )

    private val prefs: SharedPreferences
    private val gson = Gson()

    init {
        prefs = try {
            val masterKey = MasterKey.Builder(context, MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            EncryptedSharedPreferences.create(
                context,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize EncryptedSharedPreferences '$PREFS_NAME'", e)
            throw e
        }
    }

    // ------------------------------------------------------------------
    // Local identity keys (X25519 + Ed25519 + bootstrap ratchet key)
    // ------------------------------------------------------------------
    @Synchronized
    fun getOrCreateX25519Identity(): RatchetPrimitives.KeyPairBytes =
        getOrCreateKeyPair(KEY_ID_X25519_PRIV, KEY_ID_X25519_PUB) {
            RatchetPrimitives.generateX25519KeyPair()
        }

    @Synchronized
    fun getOrCreateEd25519Identity(): RatchetPrimitives.KeyPairBytes =
        getOrCreateKeyPair(KEY_ID_ED25519_PRIV, KEY_ID_ED25519_PUB) {
            RatchetPrimitives.generateEd25519KeyPair()
        }

    @Synchronized
    fun getOrCreateBootstrapRatchet(): RatchetPrimitives.KeyPairBytes =
        getOrCreateKeyPair(KEY_ID_RATCHET0_PRIV, KEY_ID_RATCHET0_PUB) {
            RatchetPrimitives.generateX25519KeyPair()
        }

    @Synchronized
    fun rotateBootstrapRatchet(): RatchetPrimitives.KeyPairBytes {
        val kp = RatchetPrimitives.generateX25519KeyPair()
        prefs.edit()
            .putString(KEY_ID_RATCHET0_PRIV, kp.privateKeyB64())
            .putString(KEY_ID_RATCHET0_PUB, kp.publicKeyB64())
            .commit()
        return kp
    }

    private fun getOrCreateKeyPair(
        privKeyName: String,
        pubKeyName: String,
        generator: () -> RatchetPrimitives.KeyPairBytes
    ): RatchetPrimitives.KeyPairBytes {
        val privB64 = prefs.getString(privKeyName, null)
        val pubB64 = prefs.getString(pubKeyName, null)
        if (privB64 != null && pubB64 != null) {
            return RatchetPrimitives.KeyPairBytes(b64Decode(privB64), b64Decode(pubB64))
        }
        val kp = generator()
        prefs.edit()
            .putString(privKeyName, kp.privateKeyB64())
            .putString(pubKeyName, kp.publicKeyB64())
            .commit()
        return kp
    }

    // ------------------------------------------------------------------
    // Pinned peer identities & trust levels
    // ------------------------------------------------------------------
    @Synchronized
    fun getPinnedPeer(peerId: String): PinnedPeer? {
        val json = prefs.getString(PREFIX_PEER + peerId, null) ?: return null
        return try {
            gson.fromJson(json, PinnedPeer::class.java)
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun savePinnedPeer(peer: PinnedPeer) {
        prefs.edit()
            .putString(PREFIX_PEER + peer.bundle.userId, gson.toJson(peer))
            .commit()
    }

    @Synchronized
    fun removePinnedPeer(peerId: String) {
        prefs.edit()
            .remove(PREFIX_PEER + peerId)
            .remove(PREFIX_SESSION + peerId)
            .commit()
    }

    // ------------------------------------------------------------------
    // Pending Quantum-Safe One-Time Invites (stores creator's ML-KEM privkey)
    // ------------------------------------------------------------------
    @Synchronized
    fun savePendingInvite(invite: PendingInvite) {
        prefs.edit()
            .putString(PREFIX_PENDING_INVITE + invite.lookupId, gson.toJson(invite))
            .commit()
    }

    @Synchronized
    fun getPendingInvite(lookupId: String): PendingInvite? {
        val json = prefs.getString(PREFIX_PENDING_INVITE + lookupId, null) ?: return null
        return try {
            gson.fromJson(json, PendingInvite::class.java)
        } catch (_: Exception) {
            null
        }
    }

    /** Drops the private keys of invites that can no longer be completed. */
    @Synchronized
    fun removeExpiredInvites(nowMs: Long = System.currentTimeMillis()) {
        prefs.all.keys.filter { it.startsWith(PREFIX_PENDING_INVITE) }.forEach { key ->
            val lookupId = key.removePrefix(PREFIX_PENDING_INVITE)
            val invite = getPendingInvite(lookupId)
            if (invite == null || nowMs > invite.expiresAtMs + INVITE_GRACE_MS) removePendingInvite(lookupId)
        }
    }

    @Synchronized
    fun removePendingInvite(lookupId: String) {
        prefs.edit()
            .remove(PREFIX_PENDING_INVITE + lookupId)
            .commit()
    }

    // ------------------------------------------------------------------
    // Double Ratchet sessions
    // ------------------------------------------------------------------
    @Synchronized
    fun loadSession(peerId: String): DoubleRatchet? {
        val json = prefs.getString(PREFIX_SESSION + peerId, null) ?: return null
        return try {
            DoubleRatchet(RatchetSessionState.fromJson(json))
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun saveSession(peerId: String, ratchet: DoubleRatchet) {
        prefs.edit()
            .putString(PREFIX_SESSION + peerId, ratchet.exportStateJson())
            .commit()
    }

    @Synchronized
    fun deleteSession(peerId: String) {
        prefs.edit().remove(PREFIX_SESSION + peerId).commit()
    }

    // ------------------------------------------------------------------
    // Persistent ReplayGuard
    // ------------------------------------------------------------------
    @Synchronized
    fun loadReplayGuard(): ReplayGuard {
        val guard = ReplayGuard()
        guard.loadFromJson(prefs.getString(KEY_REPLAY_GUARD, null))
        return guard
    }

    @Synchronized
    fun saveReplayGuard(guard: ReplayGuard) {
        prefs.edit().putString(KEY_REPLAY_GUARD, guard.toJson()).commit()
    }

    // ------------------------------------------------------------------
    // Server URL override (for rotating Cloudflare quick-tunnels)
    // ------------------------------------------------------------------
    fun getServerUrl(defaultUrl: String): String {
        val saved = prefs.getString(KEY_SERVER_URL, null)
        return if (!saved.isNullOrBlank()) saved else defaultUrl
    }

    fun setServerUrl(url: String) {
        val trimmed = url.trim()
        require(trimmed.startsWith("https://", ignoreCase = true)) { "Vanish requires HTTPS/WSS server URL" }
        prefs.edit().putString(KEY_SERVER_URL, trimmed).commit()
    }

    fun clearServerUrl() {
        prefs.edit().remove(KEY_SERVER_URL).commit()
    }

    // ------------------------------------------------------------------
    // Full engine wipe (for forensic panic mode)
    // ------------------------------------------------------------------
    @Synchronized
    fun wipeAll() {
        prefs.edit().clear().commit()
    }

    companion object {
        /** The relay holds an acceptance for up to 7 days; one more day covers clock differences. */
        const val INVITE_GRACE_MS = 8L * 24 * 60 * 60 * 1000
        private const val TAG = "RatchetSessionStore"
        private const val PREFS_NAME = "vanish_engine_v2_vault"
        private const val KEY_ID_X25519_PRIV = "id_x25519_priv"
        private const val KEY_ID_X25519_PUB = "id_x25519_pub"
        private const val KEY_ID_ED25519_PRIV = "id_ed25519_priv"
        private const val KEY_ID_ED25519_PUB = "id_ed25519_pub"
        private const val KEY_ID_RATCHET0_PRIV = "id_r0_priv"
        private const val KEY_ID_RATCHET0_PUB = "id_r0_pub"
        private const val KEY_REPLAY_GUARD = "replay_guard_v2"
        private const val KEY_SERVER_URL = "server_url_override"
        private const val PREFIX_PEER = "peer_"
        private const val PREFIX_SESSION = "session_"
        private const val PREFIX_PENDING_INVITE = "pending_invite_"
    }
}
