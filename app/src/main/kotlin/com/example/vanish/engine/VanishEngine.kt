package com.example.vanish.engine

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.example.vanish.CryptoManager
import com.example.vanish.DeviceIdManager
import com.example.vanish.Message
import com.example.vanish.call.CallSignalingCrypto
import com.example.vanish.engine.RatchetPrimitives.b64Decode
import com.example.vanish.engine.RatchetPrimitives.b64Encode
import com.example.vanish.engine.RatchetPrimitives.compareUnsigned
import com.example.vanish.engine.RatchetPrimitives.computeSafetyNumber
import com.example.vanish.engine.RatchetPrimitives.computeX25519SharedSecret
import com.example.vanish.engine.RatchetPrimitives.hkdfSha256
import com.example.vanish.engine.RatchetPrimitives.wipe
import com.google.gson.Gson
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * Single Hardened Facade for VanishApp's Security Engine (v2).
 *
 * Replaces raw static ECDH + unauthenticated Socket.IO keys with:
 *   1. Self-signed Ed25519 + X25519 Identity Bundles (prevents server key-swap MITM)
 *   2. Full Signal Double Ratchet (forward secrecy + post-compromise self-healing)
 *   3. XChaCha20-Poly1305 AEAD with strict header AAD + 256-byte bucket padding
 *   4. Persistent ReplayGuard + timestamp skew enforcement
 *   5. Explicit key-change alerts (NEVER silently trusts a changed peer key)
 *   6. QR Connect & Light Touch physical pairing hooks (mixing both optical secrets)
 *   7. Signed Ed25519 server challenge-response auth & signed remote message deletes
 *   8. Unified local storage encryption via Tink Android Keystore AEAD
 *      (fixes the old ChatActivity bug where sent messages failed local decryption)
 *   9. 30-second auto-lock session gate
 */
class VanishEngine private constructor(private val appContext: Context) {

    data class EncryptedLocalPayload(
        val senderId: String,
        val messageId: String,
        val localCiphertext: String,
        val isBlurred: Boolean,
        val senderEd25519PubB64: String,
        val timestampMs: Long,
        /** Covered by a word instead of a blur. */
        val isCoveredByWord: Boolean = false,
        val isDummy: Boolean = false,
        val profileNameUpdate: String? = null,
        val receipts: List<Receipt>? = null,
        val isTyping: Boolean = false,
        /** The sender's app understands receipts and typing signals. Older versions would show them as a message. */
        val understandsSignals: Boolean = false
    ) {
        val isMessage get() = !isDummy && !isTyping && profileNameUpdate == null && receipts == null
        val wantsReceipt get() = isMessage && understandsSignals
    }

    data class CreatedInvite(
        val lookupId: String,
        val stealthCode: String,
        val sealedBlob: String,
        val expiresAtMs: Long,
        /** Lets the relay check the PIN; null without one. */
        val pinHashB64: String?
    )

    data class AcceptedInviteResult(
        val pinnedPeer: RatchetSessionStore.PinnedPeer,
        val peerDisplayName: String,
        val sealedAcceptBlob: String,
        val fourEmojis: String
    )

    data class StagedInviteAcceptance(
        val pinnedPeer: RatchetSessionStore.PinnedPeer,
        val peerDisplayName: String,
        val sealedAcceptBlob: String,
        val fourEmojis: String
    )

    data class FinalizedInviteResult(
        val peerId: String,
        val peerDisplayName: String,
        val safetyNumber: String,
        val fourEmojis: String,
        val ed25519PublicKeyB64: String
    )

    companion object {
        private const val TAG = "VanishEngine"
        private const val AUTO_LOCK_MS = 30_000L
        private const val DELETE_WINDOW_MS = 5L * 60 * 1000L
        private const val LOCAL_V2_PREFIX = "v2:"

        @Volatile
        private var instance: VanishEngine? = null

        fun getInstance(context: Context): VanishEngine {
            return instance ?: synchronized(this) {
                instance ?: VanishEngine(context.applicationContext).also { instance = it }
            }
        }
    }

    private val gson = Gson()
    private val store = RatchetSessionStore(appContext)
    private val replayGuard = store.loadReplayGuard()
    private val inMemorySessions = mutableMapOf<String, DoubleRatchet>()
    private val stagedInvites = mutableMapOf<String, Pair<RatchetSessionStore.PinnedPeer, DoubleRatchet>>()

    private val _inviteFinalizedEvents = MutableSharedFlow<FinalizedInviteResult>(extraBufferCapacity = 8)
    val inviteFinalizedEvents: SharedFlow<FinalizedInviteResult> = _inviteFinalizedEvents.asSharedFlow()

    private val _alerts = MutableStateFlow<List<SecurityAlert>>(emptyList())
    val alerts: StateFlow<List<SecurityAlert>> = _alerts.asStateFlow()

    @Volatile
    private var backgroundElapsedMs: Long = 0L

    @Volatile
    private var sessionLocked: Boolean = true // unlocked by AppLock; ignored while App Lock is off

    val myUserId: String
        get() = DeviceIdManager.getId(appContext)

    // ------------------------------------------------------------------
    // Identity & Server Auth
    // ------------------------------------------------------------------
    fun getMyIdentityBundle(): IdentityBundle {
        val x25519 = store.getOrCreateX25519Identity()
        val ed25519 = store.getOrCreateEd25519Identity()
        val r0 = store.getOrCreateBootstrapRatchet()
        val bundle = RatchetPrimitives.createSignedIdentityBundle(
            userId = myUserId,
            x25519PublicKey = x25519.publicKey,
            ed25519KeyPair = ed25519,
            ratchetPublicKey = r0.publicKey
        )
        // Wipe private key copies returned from store immediately
        x25519.wipePrivate()
        ed25519.wipePrivate()
        r0.wipePrivate()
        return bundle
    }

    fun getMyIdentityBundleJson(): JSONObject {
        val b = getMyIdentityBundle()
        return JSONObject().apply {
            put("version", b.version)
            put("userId", b.userId)
            put("x25519PublicKeyB64", b.x25519PublicKeyB64)
            put("ed25519PublicKeyB64", b.ed25519PublicKeyB64)
            put("ratchetPublicKeyB64", b.ratchetPublicKeyB64)
            put("timestampMs", b.timestampMs)
            put("signatureB64", b.signatureB64)
        }
    }

    fun parseIdentityBundle(json: JSONObject): IdentityBundle? {
        return try {
            IdentityBundle(
                userId = json.getString("userId"),
                x25519PublicKeyB64 = json.getString("x25519PublicKeyB64"),
                ed25519PublicKeyB64 = json.getString("ed25519PublicKeyB64"),
                ratchetPublicKeyB64 = json.getString("ratchetPublicKeyB64"),
                timestampMs = json.getLong("timestampMs"),
                signatureB64 = json.getString("signatureB64"),
                version = json.optInt("version", 2)
            )
        } catch (_: Exception) {
            null
        }
    }

    fun signServerAuthChallenge(nonce: String): JSONObject {
        val x25519 = store.getOrCreateX25519Identity()
        val ed25519 = store.getOrCreateEd25519Identity()
        val r0 = store.getOrCreateBootstrapRatchet()
        val bundle = RatchetPrimitives.createSignedIdentityBundle(
            myUserId, x25519.publicKey, ed25519, r0.publicKey
        )
        val authPayload = RatchetPrimitives.canonicalAuthPayload(
            userId = myUserId,
            nonce = nonce,
            x25519PubB64 = bundle.x25519PublicKeyB64,
            ed25519PubB64 = bundle.ed25519PublicKeyB64
        )
        val signature = RatchetPrimitives.signEd25519(ed25519.privateKey, authPayload)
        x25519.wipePrivate()
        ed25519.wipePrivate()
        r0.wipePrivate()

        val bundleJson = JSONObject().apply {
            put("version", bundle.version)
            put("userId", bundle.userId)
            put("x25519PublicKeyB64", bundle.x25519PublicKeyB64)
            put("ed25519PublicKeyB64", bundle.ed25519PublicKeyB64)
            put("ratchetPublicKeyB64", bundle.ratchetPublicKeyB64)
            put("timestampMs", bundle.timestampMs)
            put("signatureB64", bundle.signatureB64)
        }

        return JSONObject().apply {
            put("userId", myUserId)
            put("nonce", nonce)
            put("signatureB64", b64Encode(signature))
            put("bundle", bundleJson)
        }
    }

    // ------------------------------------------------------------------
    // Server URL config (runtime Cloudflare tunnel rotation)
    // ------------------------------------------------------------------
    fun getServerUrl(defaultUrl: String): String = store.getServerUrl(defaultUrl)
    fun setServerUrl(url: String) = store.setServerUrl(url)
    fun clearServerUrl() = store.clearServerUrl()

    // ------------------------------------------------------------------
    // Pairing: TOFU (Server Fetch), QR Connect, and Light Touch
    // ------------------------------------------------------------------
    fun generateQrPairingPayload(): String {
        return gson.toJson(getMyIdentityBundle())
    }

    /**
     * Verifies a peer's signed [IdentityBundle] and establishes a Double Ratchet session.
     * Refuses to silently replace a previously pinned key (raises [IdentityKeyChangedException]
     * and emits a [SecurityAlert]).
     */
    @Synchronized
    fun pairWithBundle(
        peerBundle: IdentityBundle,
        trustLevel: TrustState = TrustState.UNVERIFIED_TOFU,
        forceApproveRotation: Boolean = false
    ): RatchetSessionStore.PinnedPeer {
        if (!RatchetPrimitives.verifyIdentityBundle(peerBundle)) {
            emitAlert(
                AlertType.SIGNATURE_INVALID,
                AlertSeverity.CRITICAL,
                peerBundle.userId,
                "Invalid identity bundle signature for ${peerBundle.userId}"
            )
            throw SecurityVerificationException("Peer identity bundle signature verification failed")
        }

        val existing = store.getPinnedPeer(peerBundle.userId)
        if (existing != null && !forceApproveRotation) {
            val sameEd = RatchetPrimitives.constantTimeEquals(
                existing.bundle.ed25519PublicKeyBytes(),
                peerBundle.ed25519PublicKeyBytes()
            )
            val sameX = RatchetPrimitives.constantTimeEquals(
                existing.bundle.x25519PublicKeyBytes(),
                peerBundle.x25519PublicKeyBytes()
            )
            if (!sameEd || !sameX) {
                store.savePinnedPeer(existing.copy(trustState = TrustState.KEY_CHANGED))
                emitAlert(
                    AlertType.KEY_CHANGED,
                    AlertSeverity.CRITICAL,
                    peerBundle.userId,
                    "Security alert: ${peerBundle.userId}'s identity key changed! Verify with QR or Light Touch before continuing.",
                    candidateBundle = peerBundle
                )
                throw IdentityKeyChangedException(
                    peerId = peerBundle.userId,
                    expectedEd25519PubB64 = existing.bundle.ed25519PublicKeyB64,
                    receivedEd25519PubB64 = peerBundle.ed25519PublicKeyB64
                )
            }
            // Promote trust state if upgrading (e.g., TOFU -> QR_VERIFIED or LIGHT_TOUCH_VERIFIED)
            if (trustLevel.ordinal > existing.trustState.ordinal && existing.trustState != TrustState.KEY_CHANGED) {
                val upgraded = existing.copy(trustState = trustLevel)
                store.savePinnedPeer(upgraded)
                return upgraded
            }
            return existing
        }

        val myX = store.getOrCreateX25519Identity()
        val myEd = store.getOrCreateEd25519Identity()
        val myR0 = if (forceApproveRotation && existing != null) {
            store.rotateBootstrapRatchet()
        } else {
            store.getOrCreateBootstrapRatchet()
        }

        val (pinned, session) = createStagedSession(peerBundle, trustLevel, myX, myEd, myR0)
        myX.wipePrivate()
        myEd.wipePrivate()
        myR0.wipePrivate()

        store.savePinnedPeer(pinned)
        store.saveSession(peerBundle.userId, session)
        inMemorySessions[peerBundle.userId] = session
        return pinned
    }

    private fun createStagedSession(
        peerBundle: IdentityBundle,
        trustLevel: TrustState,
        myX: RatchetPrimitives.KeyPairBytes,
        myEd: RatchetPrimitives.KeyPairBytes,
        myR0: RatchetPrimitives.KeyPairBytes
    ): Pair<RatchetSessionStore.PinnedPeer, DoubleRatchet> {
        val dhSecret = computeX25519SharedSecret(myX.privateKey, peerBundle.x25519PublicKeyBytes())
        val salt = buildCanonicalIdentitySalt(myEd.publicKey, peerBundle.ed25519PublicKeyBytes())
        val rootKey = try {
            hkdfSha256(dhSecret, salt, RatchetPrimitives.INFO_ROOT_X3DH, 32)
        } finally {
            dhSecret.wipe()
        }

        val session = try {
            DoubleRatchet.initSymmetric(
                myUserId = myUserId,
                peerUserId = peerBundle.userId,
                myEd25519Pub = myEd.publicKey,
                peerEd25519Pub = peerBundle.ed25519PublicKeyBytes(),
                sharedRootKey = rootKey,
                myInitialRatchetKeyPair = myR0,
                peerInitialRatchetPub = peerBundle.ratchetPublicKeyBytes()
            )
        } finally {
            rootKey.wipe()
        }

        val safetyNumber = computeSafetyNumber(
            myUserId, myX.publicKey, myEd.publicKey,
            peerBundle.userId, peerBundle.x25519PublicKeyBytes(), peerBundle.ed25519PublicKeyBytes()
        )
        return RatchetSessionStore.PinnedPeer(peerBundle, trustLevel, safetyNumber) to session
    }

    /**
     * Finalizes a physical head-to-tail Light Touch handshake.
     * Verifies the peer's optical key commitment matches their network bundle,
     * then mixes BOTH physical Light Touch secrets with X25519 ECDH into the
     * Double Ratchet root key.
     */
    @Synchronized
    fun completeLightTouchPairing(
        peerBundle: IdentityBundle,
        myOpticalSecret: ByteArray,
        peerOpticalSecret: ByteArray,
        receivedPeerCommit: ByteArray
    ): RatchetSessionStore.PinnedPeer {
        if (!RatchetPrimitives.verifyIdentityBundle(peerBundle)) {
            emitAlert(
                AlertType.SIGNATURE_INVALID,
                AlertSeverity.CRITICAL,
                peerBundle.userId,
                "Invalid peer bundle during Light Touch"
            )
            throw SecurityVerificationException("Invalid identity bundle during Light Touch")
        }

        if (RatchetPrimitives.constantTimeEquals(myOpticalSecret, peerOpticalSecret)) {
            emitAlert(
                AlertType.LIGHT_TOUCH_MITM_DETECTED,
                AlertSeverity.CRITICAL,
                peerBundle.userId,
                "Light Touch self-reflection detected — echoed optical secret rejected."
            )
            throw LightTouchException("Echoed optical secret rejected (self-reflection attack)")
        }

        val myX = store.getOrCreateX25519Identity()
        val myEd = store.getOrCreateEd25519Identity()
        val myR0 = store.getOrCreateBootstrapRatchet()

        val expectedCommit = LightTouchProtocol.computeKeyCommit(
            myX.publicKey, myEd.publicKey,
            peerBundle.x25519PublicKeyBytes(), peerBundle.ed25519PublicKeyBytes()
        )
        if (!LightTouchProtocol.verifyKeyCommit(expectedCommit, receivedPeerCommit)) {
            myX.wipePrivate(); myEd.wipePrivate(); myR0.wipePrivate()
            emitAlert(
                AlertType.LIGHT_TOUCH_MITM_DETECTED,
                AlertSeverity.CRITICAL,
                peerBundle.userId,
                "Light Touch key mismatch! Possible man-in-the-middle attack blocked."
            )
            throw LightTouchException("Light Touch key commitment mismatch — possible MITM")
        }

        val dhSecret = computeX25519SharedSecret(myX.privateKey, peerBundle.x25519PublicKeyBytes())
        val finalRootKey = LightTouchProtocol.deriveLightTouchRootKey(
            x25519DhSecret = dhSecret,
            mySecret = myOpticalSecret,
            peerSecret = peerOpticalSecret,
            myEd25519Pub = myEd.publicKey,
            peerEd25519Pub = peerBundle.ed25519PublicKeyBytes()
        )
        dhSecret.wipe()

        val session = DoubleRatchet.initSymmetric(
            myUserId = myUserId,
            peerUserId = peerBundle.userId,
            myEd25519Pub = myEd.publicKey,
            peerEd25519Pub = peerBundle.ed25519PublicKeyBytes(),
            sharedRootKey = finalRootKey,
            myInitialRatchetKeyPair = myR0,
            peerInitialRatchetPub = peerBundle.ratchetPublicKeyBytes()
        )
        finalRootKey.wipe()

        val safetyNumber = computeSafetyNumber(
            myUserId, myX.publicKey, myEd.publicKey,
            peerBundle.userId, peerBundle.x25519PublicKeyBytes(), peerBundle.ed25519PublicKeyBytes()
        )

        myX.wipePrivate(); myEd.wipePrivate(); myR0.wipePrivate()

        val pinned = RatchetSessionStore.PinnedPeer(
            peerBundle, TrustState.LIGHT_TOUCH_VERIFIED, safetyNumber
        )
        store.savePinnedPeer(pinned)
        store.saveSession(peerBundle.userId, session)
        inMemorySessions[peerBundle.userId] = session
        return pinned
    }

    /** For a deleted contact: without these keys, nothing they still send can be read, and they can't call. */
    @Synchronized
    fun forgetPeer(peerId: String) {
        inMemorySessions.remove(peerId)
        stagedInvites.remove(peerId)
        store.removePinnedPeer(peerId)
    }

    /** Explicit user approval after inspecting a KEY_CHANGED alert. */
    fun approveKeyChange(newBundle: IdentityBundle, trustLevel: TrustState = TrustState.UNVERIFIED_TOFU) =
        pairWithBundle(newBundle, trustLevel = trustLevel, forceApproveRotation = true)

    // ------------------------------------------------------------------
    // Hybrid Post-Quantum One-Time Invites (X25519 + ML-KEM-768)
    // ------------------------------------------------------------------
    @Synchronized
    fun createQuantumInvite(
        myDisplayName: String,
        expiryMs: Long,
        optionalPin: String = ""
    ): CreatedInvite {
        require(expiryMs > 0L) { "expiryMs must be positive" }
        val normalizedPin = QuantumSafeInvite.normalizePin(optionalPin)
        val cleanName = QuantumSafeInvite.sanitizeDisplayName(myDisplayName)
        val lookupId = QuantumSafeInvite.generateLookupId()
        val inviteSecret = QuantumSafeInvite.generateInviteSecret()
        val mlKemKp = QuantumSafeInvite.generateMlKem768KeyPair()
        val expiresAtMs = System.currentTimeMillis() + expiryMs
        val myBundle = getMyIdentityBundle()

        return try {
            val payload = QuantumSafeInvite.InvitePayload(
                displayName = cleanName,
                bundle = myBundle,
                mlKemPubB64 = mlKemKp.publicKeyB64()
            )
            val sealedBlob = QuantumSafeInvite.sealInvitePayload(
                lookupId = lookupId,
                inviteSecret = inviteSecret,
                optionalPin = normalizedPin,
                expiresAtMs = expiresAtMs,
                payload = payload
            )
            val stealthCode = QuantumSafeInvite.formatStealthCode(lookupId, inviteSecret)
            store.removeExpiredInvites()
            store.savePendingInvite(
                RatchetSessionStore.PendingInvite(
                    lookupId = lookupId,
                    inviteSecretB64 = b64Encode(inviteSecret),
                    optionalPin = normalizedPin,
                    myDisplayName = cleanName,
                    mlKemPrivB64 = mlKemKp.privateKeyB64(),
                    mlKemPubB64 = mlKemKp.publicKeyB64(),
                    expiresAtMs = expiresAtMs
                )
            )
            CreatedInvite(
                lookupId = lookupId,
                stealthCode = stealthCode,
                sealedBlob = sealedBlob,
                expiresAtMs = expiresAtMs,
                pinHashB64 = if (normalizedPin.isEmpty()) null else
                    QuantumSafeInvite.hashPinProof(QuantumSafeInvite.derivePinProof(inviteSecret, normalizedPin))
            )
        } finally {
            inviteSecret.wipe()
            mlKemKp.wipePrivate()
        }
    }

    @Synchronized
    fun acceptQuantumInvite(
        lookupId: String,
        inviteSecret: ByteArray,
        optionalPin: String,
        expiresAtMs: Long,
        sealedBlob: String,
        myDisplayName: String
    ): AcceptedInviteResult {
        val staged = acceptQuantumInviteStaged(
            lookupId = lookupId,
            inviteSecret = inviteSecret,
            optionalPin = optionalPin,
            expiresAtMs = expiresAtMs,
            sealedBlob = sealedBlob,
            myDisplayName = myDisplayName
        )
        val committed = commitStagedInvite(staged.pinnedPeer.bundle.userId)
            ?: staged.pinnedPeer
        return AcceptedInviteResult(
            pinnedPeer = committed,
            peerDisplayName = staged.peerDisplayName,
            sealedAcceptBlob = staged.sealedAcceptBlob,
            fourEmojis = staged.fourEmojis
        )
    }

    @Synchronized
    fun acceptQuantumInviteStaged(
        lookupId: String,
        inviteSecret: ByteArray,
        optionalPin: String,
        expiresAtMs: Long,
        sealedBlob: String,
        myDisplayName: String
    ): StagedInviteAcceptance {
        if (System.currentTimeMillis() > expiresAtMs) {
            throw SecurityVerificationException("Invite has expired")
        }
        val normalizedPin = try {
            QuantumSafeInvite.normalizePin(optionalPin)
        } catch (e: IllegalArgumentException) {
            throw SecurityVerificationException(e.message ?: "Invalid PIN format", e)
        }
        val invitePayload = QuantumSafeInvite.openInvitePayload(
            lookupId = lookupId,
            inviteSecret = inviteSecret,
            optionalPin = normalizedPin,
            expiresAtMs = expiresAtMs,
            sealedBlob = sealedBlob
        )
        val peerBundle = invitePayload.bundle
        if (peerBundle.userId == myUserId) {
            throw SecurityVerificationException("Cannot accept your own invite")
        }

        val existing = store.getPinnedPeer(peerBundle.userId)
        val trustState = ensureNoSilentKeyChange(existing, peerBundle)

        val myX = store.getOrCreateX25519Identity()
        val myEd = store.getOrCreateEd25519Identity()
        val myR0 = store.getOrCreateBootstrapRatchet()
        val myBundle = RatchetPrimitives.createSignedIdentityBundle(
            userId = myUserId,
            x25519PublicKey = myX.publicKey,
            ed25519KeyPair = myEd,
            ratchetPublicKey = myR0.publicKey
        )

        var peerMlKemPub: ByteArray? = null
        var encapsulation: QuantumSafeInvite.MlKemEncapsulation? = null
        var dhSecret: ByteArray? = null
        var hybridRootKey: ByteArray? = null

        return try {
            peerMlKemPub = b64Decode(invitePayload.mlKemPubB64)
            encapsulation = QuantumSafeInvite.mlKem768Encapsulate(peerMlKemPub)
            dhSecret = computeX25519SharedSecret(myX.privateKey, peerBundle.x25519PublicKeyBytes())
            hybridRootKey = QuantumSafeInvite.deriveHybridRootKey(
                x25519DhSecret = dhSecret,
                mlKemSharedSecret = encapsulation.sharedSecret,
                myEd25519Pub = myEd.publicKey,
                peerEd25519Pub = peerBundle.ed25519PublicKeyBytes()
            )
            val session = DoubleRatchet.initSymmetric(
                myUserId = myUserId,
                peerUserId = peerBundle.userId,
                myEd25519Pub = myEd.publicKey,
                peerEd25519Pub = peerBundle.ed25519PublicKeyBytes(),
                sharedRootKey = hybridRootKey,
                myInitialRatchetKeyPair = myR0,
                peerInitialRatchetPub = peerBundle.ratchetPublicKeyBytes()
            )
            val safetyNumber = computeSafetyNumber(
                myUserId, myX.publicKey, myEd.publicKey,
                peerBundle.userId, peerBundle.x25519PublicKeyBytes(), peerBundle.ed25519PublicKeyBytes()
            )
            val fourEmojis = QuantumSafeInvite.computeFourEmojis(
                myUserId, myX.publicKey, myEd.publicKey,
                peerBundle.userId, peerBundle.x25519PublicKeyBytes(), peerBundle.ed25519PublicKeyBytes()
            )
            val sealedAcceptBlob = QuantumSafeInvite.sealAcceptPayload(
                lookupId = lookupId,
                inviteSecret = inviteSecret,
                optionalPin = normalizedPin,
                payload = QuantumSafeInvite.AcceptPayload(
                    displayName = QuantumSafeInvite.sanitizeDisplayName(myDisplayName),
                    bundle = myBundle,
                    mlKemCiphertextB64 = b64Encode(encapsulation.ciphertext)
                )
            )
            val pinned = RatchetSessionStore.PinnedPeer(peerBundle, trustState, safetyNumber)
            stagedInvites[peerBundle.userId] = pinned to session

            StagedInviteAcceptance(
                pinnedPeer = pinned,
                peerDisplayName = invitePayload.displayName,
                sealedAcceptBlob = sealedAcceptBlob,
                fourEmojis = fourEmojis
            )
        } finally {
            myX.wipePrivate()
            myEd.wipePrivate()
            myR0.wipePrivate()
            peerMlKemPub?.wipe()
            encapsulation?.wipeSecret()
            dhSecret?.wipe()
            hybridRootKey?.wipe()
        }
    }

    @Synchronized
    fun commitStagedInvite(peerId: String): RatchetSessionStore.PinnedPeer? {
        val (pinnedPeer, session) = stagedInvites.remove(peerId) ?: return null
        store.savePinnedPeer(pinnedPeer)
        store.saveSession(peerId, session)
        inMemorySessions[peerId] = session
        return pinnedPeer
    }

    @Synchronized
    fun discardStagedInvite(peerId: String) {
        stagedInvites.remove(peerId)
    }

    @Synchronized
    fun finalizeAcceptedInvite(
        lookupId: String,
        sealedAcceptBlob: String
    ): FinalizedInviteResult {
        val pending = store.getPendingInvite(lookupId)
            ?: throw SecurityVerificationException("No pending invite found for $lookupId")
        // The relay enforces the real expiry when the invite is accepted. We may only hear about it days
        // later, after being offline, and by then the other side already counts us as connected.
        if (System.currentTimeMillis() > pending.expiresAtMs + RatchetSessionStore.INVITE_GRACE_MS) {
            store.removePendingInvite(lookupId)
            throw SecurityVerificationException("Invite has expired")
        }

        val inviteSecret = try {
            b64Decode(pending.inviteSecretB64)
        } catch (e: Exception) {
            throw SecurityVerificationException("Corrupted pending invite secret", e)
        }

        var mlKemPriv: ByteArray? = null
        var mlKemCt: ByteArray? = null
        var mlKemSharedSecret: ByteArray? = null
        var dhSecret: ByteArray? = null
        var hybridRootKey: ByteArray? = null
        val myX = store.getOrCreateX25519Identity()
        val myEd = store.getOrCreateEd25519Identity()
        val myR0 = store.getOrCreateBootstrapRatchet()

        return try {
            val acceptPayload = QuantumSafeInvite.openAcceptPayload(
                lookupId = lookupId,
                inviteSecret = inviteSecret,
                optionalPin = pending.optionalPin,
                sealedAcceptBlob = sealedAcceptBlob
            )
            val peerBundle = acceptPayload.bundle
            if (peerBundle.userId == myUserId) {
                throw SecurityVerificationException("Cannot accept your own invite")
            }

            val existing = store.getPinnedPeer(peerBundle.userId)
            val trustState = ensureNoSilentKeyChange(existing, peerBundle)

            mlKemPriv = b64Decode(pending.mlKemPrivB64)
            mlKemCt = b64Decode(acceptPayload.mlKemCiphertextB64)
            mlKemSharedSecret = QuantumSafeInvite.mlKem768Decapsulate(mlKemPriv, mlKemCt)
            dhSecret = computeX25519SharedSecret(myX.privateKey, peerBundle.x25519PublicKeyBytes())
            hybridRootKey = QuantumSafeInvite.deriveHybridRootKey(
                x25519DhSecret = dhSecret,
                mlKemSharedSecret = mlKemSharedSecret,
                myEd25519Pub = myEd.publicKey,
                peerEd25519Pub = peerBundle.ed25519PublicKeyBytes()
            )
            val session = DoubleRatchet.initSymmetric(
                myUserId = myUserId,
                peerUserId = peerBundle.userId,
                myEd25519Pub = myEd.publicKey,
                peerEd25519Pub = peerBundle.ed25519PublicKeyBytes(),
                sharedRootKey = hybridRootKey,
                myInitialRatchetKeyPair = myR0,
                peerInitialRatchetPub = peerBundle.ratchetPublicKeyBytes()
            )
            val safetyNumber = computeSafetyNumber(
                myUserId, myX.publicKey, myEd.publicKey,
                peerBundle.userId, peerBundle.x25519PublicKeyBytes(), peerBundle.ed25519PublicKeyBytes()
            )
            val fourEmojis = QuantumSafeInvite.computeFourEmojis(
                myUserId, myX.publicKey, myEd.publicKey,
                peerBundle.userId, peerBundle.x25519PublicKeyBytes(), peerBundle.ed25519PublicKeyBytes()
            )

            val pinned = RatchetSessionStore.PinnedPeer(peerBundle, trustState, safetyNumber)
            store.savePinnedPeer(pinned)
            store.saveSession(peerBundle.userId, session)
            inMemorySessions[peerBundle.userId] = session
            // Shred one-time invite & ML-KEM private key ONLY after successful verification & commit
            store.removePendingInvite(lookupId)

            val result = FinalizedInviteResult(
                peerId = peerBundle.userId,
                peerDisplayName = acceptPayload.displayName,
                safetyNumber = safetyNumber,
                fourEmojis = fourEmojis,
                ed25519PublicKeyB64 = acceptPayload.bundle.ed25519PublicKeyB64
            )
            _inviteFinalizedEvents.tryEmit(result)
            result
        } finally {
            inviteSecret.wipe()
            myX.wipePrivate()
            myEd.wipePrivate()
            myR0.wipePrivate()
            mlKemPriv?.wipe()
            mlKemCt?.wipe()
            mlKemSharedSecret?.wipe()
            dhSecret?.wipe()
            hybridRootKey?.wipe()
        }
    }

    fun getFourEmojis(peerId: String): String? {
        val pinned = store.getPinnedPeer(peerId) ?: return null
        val myX = store.getOrCreateX25519Identity()
        val myEd = store.getOrCreateEd25519Identity()
        return try {
            QuantumSafeInvite.computeFourEmojis(
                myUserId = myUserId,
                myX25519Pub = myX.publicKey,
                myEd25519Pub = myEd.publicKey,
                peerUserId = pinned.bundle.userId,
                peerX25519Pub = pinned.bundle.x25519PublicKeyBytes(),
                peerEd25519Pub = pinned.bundle.ed25519PublicKeyBytes()
            )
        } finally {
            myX.wipePrivate()
            myEd.wipePrivate()
        }
    }

    fun getPeerFourEmojis(peerId: String): String? = getFourEmojis(peerId)

    // ------------------------------------------------------------------
    // Authenticated WebRTC Call Signaling (Ed25519 signed)
    // ------------------------------------------------------------------
    private fun signCallCanonical(canonicalMessage: String): String {
        val ed = store.getOrCreateEd25519Identity()
        return try {
            val sig = RatchetPrimitives.signEd25519(
                ed.privateKey,
                canonicalMessage.toByteArray(Charsets.UTF_8)
            )
            b64Encode(sig)
        } finally {
            ed.wipePrivate()
        }
    }

    private fun decodeCanonicalBase64(encoded: String): ByteArray? {
        if (encoded.isEmpty()) return null
        return try {
            val decoded = b64Decode(encoded)
            if (b64Encode(decoded) == encoded) decoded else null
        } catch (_: Exception) {
            null
        }
    }

    private fun verifyCallCanonical(
        from: String,
        to: String,
        canonicalMessage: String,
        signatureB64: String
    ): Boolean {
        if (to != myUserId) return false
        val pinned = store.getPinnedPeer(from) ?: return false
        val sig = decodeCanonicalBase64(signatureB64) ?: return false
        if (sig.size != 64) return false
        return RatchetPrimitives.verifyEd25519(
            pinned.bundle.ed25519PublicKeyBytes(),
            canonicalMessage.toByteArray(Charsets.UTF_8),
            sig
        )
    }

    fun signCallOffer(
        callId: String,
        to: String,
        mediaType: String,
        timestamp: Long,
        sdp: String
    ): String {
        val canonical = CallSignalingCrypto.offerCanonical(callId, myUserId, to, mediaType, timestamp, sdp)
        return signCallCanonical(canonical)
    }

    fun signCallAnswer(
        callId: String,
        to: String,
        timestamp: Long,
        sdp: String
    ): String {
        val canonical = CallSignalingCrypto.answerCanonical(callId, myUserId, to, timestamp, sdp)
        return signCallCanonical(canonical)
    }

    fun signCallIce(
        callId: String,
        to: String,
        timestamp: Long,
        candidate: String
    ): String {
        val canonical = CallSignalingCrypto.iceCanonical(callId, myUserId, to, timestamp, candidate)
        return signCallCanonical(canonical)
    }

    fun signCallControl(
        callId: String,
        to: String,
        action: String,
        timestamp: Long
    ): String {
        val canonical = CallSignalingCrypto.controlCanonical(callId, myUserId, to, action, timestamp)
        return signCallCanonical(canonical)
    }

    fun verifyCallOffer(
        callId: String,
        from: String,
        to: String,
        mediaType: String,
        timestamp: Long,
        sdp: String,
        signatureB64: String
    ): Boolean {
        if (!CallSignalingCrypto.isValidOfferInputs(callId, from, to, mediaType, timestamp, sdp)) {
            return false
        }
        val canonical = CallSignalingCrypto.offerCanonical(callId, from, to, mediaType, timestamp, sdp)
        return verifyCallCanonical(from, to, canonical, signatureB64)
    }

    fun verifyCallAnswer(
        callId: String,
        from: String,
        to: String,
        timestamp: Long,
        sdp: String,
        signatureB64: String
    ): Boolean {
        if (!CallSignalingCrypto.isValidAnswerInputs(callId, from, to, timestamp, sdp)) {
            return false
        }
        val canonical = CallSignalingCrypto.answerCanonical(callId, from, to, timestamp, sdp)
        return verifyCallCanonical(from, to, canonical, signatureB64)
    }

    fun verifyCallIce(
        callId: String,
        from: String,
        to: String,
        timestamp: Long,
        candidate: String,
        signatureB64: String
    ): Boolean {
        if (!CallSignalingCrypto.isValidIceInputs(callId, from, to, timestamp, candidate)) {
            return false
        }
        val canonical = CallSignalingCrypto.iceCanonical(callId, from, to, timestamp, candidate)
        return verifyCallCanonical(from, to, canonical, signatureB64)
    }

    fun verifyCallControl(
        callId: String,
        from: String,
        to: String,
        action: String,
        timestamp: Long,
        signatureB64: String
    ): Boolean {
        if (!CallSignalingCrypto.isValidControlInputs(callId, from, to, action, timestamp)) {
            return false
        }
        val canonical = CallSignalingCrypto.controlCanonical(callId, from, to, action, timestamp)
        return verifyCallCanonical(from, to, canonical, signatureB64)
    }

    private fun ensureNoSilentKeyChange(
        existing: RatchetSessionStore.PinnedPeer?,
        peerBundle: IdentityBundle
    ): TrustState {
        if (existing == null) return TrustState.UNVERIFIED_TOFU
        val sameEd = RatchetPrimitives.constantTimeEquals(
            existing.bundle.ed25519PublicKeyBytes(),
            peerBundle.ed25519PublicKeyBytes()
        )
        val sameX = RatchetPrimitives.constantTimeEquals(
            existing.bundle.x25519PublicKeyBytes(),
            peerBundle.x25519PublicKeyBytes()
        )
        if (!sameEd || !sameX) {
            store.savePinnedPeer(existing.copy(trustState = TrustState.KEY_CHANGED))
            emitAlert(
                AlertType.KEY_CHANGED,
                AlertSeverity.CRITICAL,
                peerBundle.userId,
                "Security alert: ${peerBundle.userId}'s identity key changed! Verify with QR or Light Touch before continuing.",
                candidateBundle = peerBundle
            )
            throw IdentityKeyChangedException(
                peerId = peerBundle.userId,
                expectedEd25519PubB64 = existing.bundle.ed25519PublicKeyB64,
                receivedEd25519PubB64 = peerBundle.ed25519PublicKeyB64
            )
        }
        return existing.trustState
    }

    fun getSafetyNumber(peerId: String): String? = store.getPinnedPeer(peerId)?.safetyNumber

    fun getTrustState(peerId: String): TrustState? = store.getPinnedPeer(peerId)?.trustState

    @Synchronized
    fun hasSession(peerId: String): Boolean =
        inMemorySessions.containsKey(peerId) || store.loadSession(peerId) != null

    /**
     * Returns true only when the wire packet should carry our ~400B signed `senderBundle`.
     * Strips the redundant bundle for QR/Light Touch verified peers and established
     * PQ-invite / bidirectional sessions.
     */
    @Synchronized
    fun shouldIncludeSenderBundle(peerId: String): Boolean {
        val pinned = store.getPinnedPeer(peerId) ?: return true
        return when (pinned.trustState) {
            TrustState.QR_VERIFIED,
            TrustState.LIGHT_TOUCH_VERIFIED -> false
            TrustState.UNVERIFIED_TOFU -> {
                val state = getSession(peerId)?.exportState()
                if (state != null && (state.nr > 0 || state.pn > 0 || state.consumedCounters.isNotEmpty())) {
                    false
                } else {
                    true
                }
            }
            TrustState.KEY_CHANGED -> true
        }
    }

    // ------------------------------------------------------------------
    // Outgoing & Incoming Double Ratchet Messages
    // ------------------------------------------------------------------
    @Synchronized
    fun encryptOutgoingMessage(
        peerId: String,
        plaintext: String,
        messageId: String,
        isBlurred: Boolean
    ): RatchetEnvelope {
        val session = getSession(peerId)
            ?: throw SecurityVerificationException("No secure session with $peerId. Sync or pair identity first.")
        val wrapped = GhostBurstProtocol.wrapRealPayload(plaintext)
        val envelope = session.encrypt(wrapped, messageId, isBlurred)
        store.saveSession(peerId, session)
        return envelope
    }

    /**
     * Encrypts an indistinguishable Ghost Burst cover-traffic packet through the
     * peer's Double Ratchet session (isBlurred = false) and persists the rotated state.
     */
    @Synchronized
    fun encryptOutgoingDummy(
        peerId: String,
        messageId: String
    ): RatchetEnvelope {
        val session = getSession(peerId)
            ?: throw SecurityVerificationException("No secure session with $peerId. Sync or pair identity first.")
        val wrapped = GhostBurstProtocol.wrapDummyPayload()
        val envelope = session.encrypt(wrapped, messageId, isBlurred = false)
        store.saveSession(peerId, session)
        return envelope
    }

    /**
     * Encrypts plaintext for local Room database storage using hardware-backed Tink AEAD.
     * Fixes the old bug where sent messages couldn't be decrypted in ChatAdapter.
     */
    fun encryptForLocalStorage(plaintext: String): String {
        return LOCAL_V2_PREFIX + CryptoManager.getInstance().encrypt(plaintext)
    }

    /**
     * Encrypts plaintext for local Room database storage bound to row metadata via Tink AAD.
     */
    fun encryptForLocalStorage(
        plaintext: String,
        friendId: String,
        messageId: String,
        fromMe: Boolean
    ): String {
        val aad = localStorageAad(friendId, messageId, fromMe)
        return LOCAL_V2_PREFIX + CryptoManager.getInstance().encrypt(plaintext, aad)
    }

    private fun localStorageAad(friendId: String, messageId: String, fromMe: Boolean): ByteArray =
        "v2|$friendId|$messageId|$fromMe".toByteArray(Charsets.UTF_8)

    /**
     * Decrypts a stored [Message] from Room (supports both v2 Tink-wrapped messages and
     * legacy v1 messages gracefully).
     */
    fun decryptStoredMessage(message: Message): String {
        return try {
            val crypto = CryptoManager.getInstance()
            when {
                message.text.startsWith(LOCAL_V2_PREFIX) -> {
                    val aad = localStorageAad(message.friendId, message.messageId, message.fromMe)
                    crypto.decrypt(message.text.removePrefix(LOCAL_V2_PREFIX), aad)
                }
                message.fromMe -> {
                    crypto.decrypt(message.text)
                }
                message.isEncrypted && message.senderPublicKey != null -> {
                    // Legacy v1 fallback read-only support
                    val sharedSecret = crypto.generateSharedSecret(Base64.decode(message.senderPublicKey, Base64.DEFAULT))
                    try {
                        crypto.decryptWithSharedSecret(message.text, sharedSecret)
                    } finally {
                        sharedSecret.wipe()
                    }
                }
                message.isEncrypted -> "[Encrypted Message]"
                else -> message.text
            }
        } catch (e: Exception) {
            Log.w("Vanish_Crypto", "Decrypt failed for ${message.messageId}: ${e.javaClass.simpleName}")
            "[Decryption Error]"
        }
    }

    /**
     * Validates and decrypts an incoming wire JSON payload into a local Tink-encrypted payload.
     * Checks:
     *   1. Signature-verified identity bundle (TOFU only if never seen; NEVER silently overwrites)
     *   2. Timestamp window validation
     *   3. Persistent ReplayGuard (messageId)
     *   4. Double Ratchet AEAD + AAD + counter replay check
     *   5. Re-encrypts plaintext locally with Tink Android Keystore AEAD
     */
    @Synchronized
    fun decryptIncomingEnvelope(
        data: JSONObject,
        persist: (EncryptedLocalPayload) -> Unit
    ): EncryptedLocalPayload {
        val protocol = data.optInt("protocol", 1)
        val envelopeJson = data.optString("envelope", "")
        if (protocol != RatchetPrimitives.PROTOCOL_VERSION || envelopeJson.isBlank()) {
            throw SecurityVerificationException("Rejected unauthenticated legacy/plaintext packet (protocol=$protocol)")
        }

        val envelope = try {
            RatchetEnvelope.fromJson(envelopeJson)
        } catch (e: RuntimeException) {
            throw SecurityVerificationException("Malformed envelope", e)
        }
        val senderId = envelope.senderId
        // The relay vouches for the outer sender only: a contact must not be able to write in another's name.
        if (data.optString("senderId", senderId) != senderId) {
            throw SecurityVerificationException("Outer sender does not match envelope sender")
        }

        // 1. Validate timestamp skew & reject already-seen messageId (atomic commit happens AFTER AEAD verify)
        replayGuard.validateTimestamp(envelope.timestampMs)
        if (replayGuard.isSeen(envelope.messageId)) {
            emitAlert(AlertType.REPLAY_REJECTED, AlertSeverity.WARNING, senderId, "Duplicate messageId=${envelope.messageId}")
            throw ReplayDetectedException("Duplicate messageId=${envelope.messageId}")
        }

        // 2. Ensure sender identity is pinned (stage TOFU session in memory ONLY until AEAD decrypt succeeds)
        var session = getSession(senderId)
        var pendingPinnedPeer: RatchetSessionStore.PinnedPeer? = null
        val candidateBundle = data.optJSONObject("senderBundle")?.let { parseIdentityBundle(it) }
        if (session == null) {
            val bundle = candidateBundle
                ?: throw SecurityVerificationException("Missing or malformed signed senderBundle for first contact with $senderId")
            if (bundle.userId != senderId || bundle.ed25519PublicKeyB64 != envelope.senderEd25519PubB64) {
                throw SecurityVerificationException("Bundle identity does not match envelope sender")
            }
            if (!RatchetPrimitives.verifyIdentityBundle(bundle)) {
                emitAlert(
                    AlertType.SIGNATURE_INVALID,
                    AlertSeverity.CRITICAL,
                    bundle.userId,
                    "Invalid identity bundle signature for ${bundle.userId}"
                )
                throw SecurityVerificationException("Peer identity bundle signature verification failed")
            }

            val existing = store.getPinnedPeer(senderId)
            val trustLevel = if (existing != null) {
                val sameEd = RatchetPrimitives.constantTimeEquals(
                    existing.bundle.ed25519PublicKeyBytes(),
                    bundle.ed25519PublicKeyBytes()
                )
                val sameX = RatchetPrimitives.constantTimeEquals(
                    existing.bundle.x25519PublicKeyBytes(),
                    bundle.x25519PublicKeyBytes()
                )
                if (!sameEd || !sameX) {
                    store.savePinnedPeer(existing.copy(trustState = TrustState.KEY_CHANGED))
                    emitAlert(
                        AlertType.KEY_CHANGED,
                        AlertSeverity.CRITICAL,
                        senderId,
                        "Identity key changed for $senderId — message blocked!",
                        candidateBundle = bundle
                    )
                    throw IdentityKeyChangedException(
                        peerId = senderId,
                        expectedEd25519PubB64 = existing.bundle.ed25519PublicKeyB64,
                        receivedEd25519PubB64 = bundle.ed25519PublicKeyB64
                    )
                }
                existing.trustState
            } else {
                TrustState.UNVERIFIED_TOFU
            }

            val myX = store.getOrCreateX25519Identity()
            val myEd = store.getOrCreateEd25519Identity()
            val myR0 = store.getOrCreateBootstrapRatchet()
            val staged = try {
                createStagedSession(bundle, trustLevel, myX, myEd, myR0)
            } finally {
                myX.wipePrivate()
                myEd.wipePrivate()
                myR0.wipePrivate()
            }
            pendingPinnedPeer = if (existing == null) staged.first else null
            session = staged.second
        }

        // 3. Atomic Double Ratchet decrypt (throws on key-change, tamper, AAD mismatch, or replay)
        val plaintext = try {
            session.decrypt(envelope)
        } catch (e: IdentityKeyChangedException) {
            // Only a properly signed new identity counts as a key change. Anything else is a forgery, and
            // must not be able to block a contact.
            val signedChange = candidateBundle != null && candidateBundle.userId == senderId &&
                candidateBundle.ed25519PublicKeyB64 == envelope.senderEd25519PubB64 &&
                RatchetPrimitives.verifyIdentityBundle(candidateBundle)
            if (!signedChange) {
                emitAlert(AlertType.TAMPER_REJECTED, AlertSeverity.WARNING, senderId, "Forged sender key rejected")
                throw SecurityVerificationException("Sender key does not match the pinned identity", e)
            }
            val existing = store.getPinnedPeer(senderId)
            if (existing != null) {
                store.savePinnedPeer(existing.copy(trustState = TrustState.KEY_CHANGED))
            }
            emitAlert(
                AlertType.KEY_CHANGED,
                AlertSeverity.CRITICAL,
                senderId,
                "Identity key changed for $senderId — message blocked!",
                candidateBundle = candidateBundle
            )
            throw e
        } catch (e: ReplayDetectedException) {
            emitAlert(AlertType.REPLAY_REJECTED, AlertSeverity.WARNING, senderId, e.message ?: "Replay blocked")
            throw e
        } catch (e: RatchetLimitException) {
            emitAlert(AlertType.RATCHET_LIMIT_HIT, AlertSeverity.WARNING, senderId, e.message ?: "Ratchet limit")
            throw e
        } catch (e: SecurityVerificationException) {
            emitAlert(AlertType.TAMPER_REJECTED, AlertSeverity.CRITICAL, senderId, "Tampered message blocked from $senderId")
            throw e
        } catch (e: RuntimeException) {
            if (e is VanishSecurityException) throw e
            throw SecurityVerificationException("Malformed envelope", e) // e.g. missing fields
        }

        // 4. Store the message first and the advanced ratchet second. If the app dies in between, the relay
        // sends the packet again and it decrypts again; the other order would lose the message for good.
        val payload = try {
            buildLocalPayload(plaintext, envelope, data.optBoolean("receipts", false)).also(persist)
        } catch (e: Exception) {
            inMemorySessions.remove(senderId) // back to the stored state, so the packet can be retried
            throw MessageStorageException(e)
        }
        if (pendingPinnedPeer != null) {
            store.savePinnedPeer(pendingPinnedPeer)
        }
        store.saveSession(senderId, session)
        inMemorySessions[senderId] = session
        replayGuard.markVerified(envelope.messageId, envelope.timestampMs)
        store.saveReplayGuard(replayGuard)
        return payload
    }

    private fun buildLocalPayload(plaintext: String, envelope: RatchetEnvelope, understandsSignals: Boolean): EncryptedLocalPayload {
        val inner = GhostBurstProtocol.unwrapInnerPayload(plaintext)
        val profileName = if (inner.isDummy) null else GhostBurstProtocol.extractProfileName(inner.text)
        val receipts = if (inner.isDummy) null else ReceiptProtocol.parse(inner.text)
        val isTyping = !inner.isDummy && inner.text == ReceiptProtocol.TYPING
        val hasContent = !inner.isDummy && !isTyping && profileName == null && receipts == null
        val (text, isCoveredByWord) =
            if (hasContent && envelope.isBlurred) CoverMark.split(inner.text) else inner.text to false
        return EncryptedLocalPayload(
            senderId = envelope.senderId,
            messageId = envelope.messageId,
            localCiphertext = if (hasContent) {
                encryptForLocalStorage(text, envelope.senderId, envelope.messageId, fromMe = false)
            } else "",
            isBlurred = hasContent && envelope.isBlurred,
            senderEd25519PubB64 = envelope.senderEd25519PubB64,
            timestampMs = envelope.timestampMs,
            isCoveredByWord = isCoveredByWord,
            isDummy = inner.isDummy,
            profileNameUpdate = profileName,
            receipts = receipts,
            isTyping = isTyping,
            understandsSignals = understandsSignals
        )
    }

    // ------------------------------------------------------------------
    // Authenticated Remote Message Deletes (Ed25519 signed)
    // ------------------------------------------------------------------
    fun createSignedDeleteRequest(peerId: String, messageId: String): JSONObject {
        val ts = System.currentTimeMillis()
        val ed = store.getOrCreateEd25519Identity()
        val payload = RatchetPrimitives.canonicalDeletePayload(myUserId, peerId, messageId, ts)
        val sig = RatchetPrimitives.signEd25519(ed.privateKey, payload)
        ed.wipePrivate()
        return JSONObject().apply {
            put("to", peerId)
            put("from", myUserId)
            put("messageId", messageId)
            put("timestampMs", ts)
            put("signatureB64", b64Encode(sig))
        }
    }

    @Synchronized
    fun verifySignedDeleteRequest(data: JSONObject): Boolean {
        return try {
            val from = data.getString("from")
            val to = data.getString("to")
            val msgId = data.getString("messageId")
            val ts = data.getLong("timestampMs")
            val sig = b64Decode(data.getString("signatureB64"))
            if (to != myUserId) return false
            val now = System.currentTimeMillis()
            if (ts <= 0L || kotlin.math.abs(now - ts) > DELETE_WINDOW_MS) {
                emitAlert(
                    AlertType.STALE_MESSAGE_REJECTED,
                    AlertSeverity.WARNING,
                    from,
                    "Blocked stale delete request for message $msgId"
                )
                return false
            }
            val replayKey = "del:$from:$msgId:$ts"
            if (replayGuard.isSeen(replayKey)) {
                emitAlert(
                    AlertType.REPLAY_REJECTED,
                    AlertSeverity.WARNING,
                    from,
                    "Blocked replayed delete request for message $msgId"
                )
                return false
            }
            val pinned = store.getPinnedPeer(from) ?: return false
            val payload = RatchetPrimitives.canonicalDeletePayload(from, to, msgId, ts)
            val ok = RatchetPrimitives.verifyEd25519(pinned.bundle.ed25519PublicKeyBytes(), payload, sig)
            if (!ok) {
                emitAlert(
                    AlertType.DELETE_UNAUTHORIZED,
                    AlertSeverity.WARNING,
                    from,
                    "Blocked forged delete request for message $msgId"
                )
                return false
            }
            replayGuard.markVerified(replayKey, ts)
            store.saveReplayGuard(replayGuard)
            true
        } catch (_: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------
    // 30-second Auto-Lock State
    // ------------------------------------------------------------------
    fun onAppBackgrounded() {
        backgroundElapsedMs = SystemClock.elapsedRealtime()
    }

    fun onAppForegrounded(): Boolean {
        if (backgroundElapsedMs != 0L &&
            (SystemClock.elapsedRealtime() - backgroundElapsedMs) >= AUTO_LOCK_MS
        ) {
            sessionLocked = true
        }
        backgroundElapsedMs = 0L
        return sessionLocked
    }

    fun unlockSession() {
        sessionLocked = false
    }

    fun lockSession() {
        sessionLocked = true
    }

    fun isSessionLocked(): Boolean = sessionLocked

    // ------------------------------------------------------------------
    // Alerts & Panic Wipe
    // ------------------------------------------------------------------
    fun clearAlerts() {
        _alerts.value = emptyList()
    }

    @Synchronized
    fun panicWipe() {
        inMemorySessions.clear()
        stagedInvites.clear()
        replayGuard.clear()
        store.wipeAll()
        sessionLocked = true
    }

    private fun emitAlert(
        type: AlertType,
        severity: AlertSeverity,
        peerId: String?,
        message: String,
        candidateBundle: IdentityBundle? = null
    ) {
        Log.w(TAG, "[$severity/$type]") // no peer IDs in the system log
        val alert = SecurityAlert(
            type = type,
            severity = severity,
            peerId = peerId,
            message = message,
            candidateBundle = candidateBundle
        )
        _alerts.value = (_alerts.value + alert).takeLast(50)
    }

    private fun getSession(peerId: String): DoubleRatchet? {
        return inMemorySessions[peerId] ?: store.loadSession(peerId)?.also {
            inMemorySessions[peerId] = it
        }
    }

    private fun buildCanonicalIdentitySalt(edA: ByteArray, edB: ByteArray): ByteArray {
        val (first, second) = if (compareUnsigned(edA, edB) <= 0) edA to edB else edB to edA
        return RatchetPrimitives.sha256(first + second)
    }
}
