package com.example.vanish.engine

import com.example.vanish.engine.RatchetPrimitives.b64Decode
import com.example.vanish.engine.RatchetPrimitives.b64Encode
import com.example.vanish.engine.RatchetPrimitives.compareUnsigned
import com.example.vanish.engine.RatchetPrimitives.computeX25519SharedSecret
import com.example.vanish.engine.RatchetPrimitives.generateX25519KeyPair
import com.example.vanish.engine.RatchetPrimitives.hkdfSha256
import com.example.vanish.engine.RatchetPrimitives.kdfChainKey
import com.example.vanish.engine.RatchetPrimitives.kdfRootKey
import com.example.vanish.engine.RatchetPrimitives.padPayload
import com.example.vanish.engine.RatchetPrimitives.unpadPayload
import com.example.vanish.engine.RatchetPrimitives.wipe
import com.google.gson.Gson

/**
 * Full Signal Double Ratchet wire envelope (version 2).
 * Every field is cryptographically authenticated via AEAD Associated Data (AAD).
 */
data class RatchetEnvelope(
    val version: Int = RatchetPrimitives.PROTOCOL_VERSION,
    val senderId: String,
    val receiverId: String,
    val senderEd25519PubB64: String,
    val messageId: String,
    val timestampMs: Long,
    val dhPubB64: String,
    val previousChainLength: Int,
    val messageNumber: Int,
    val isBlurred: Boolean,
    val ciphertextB64: String
) {
    fun associatedData(): ByteArray {
        val canonical = buildString {
            append("v=").append(version)
            append("|s=").append(senderId)
            append("|r=").append(receiverId)
            append("|ed=").append(senderEd25519PubB64)
            append("|id=").append(messageId)
            append("|ts=").append(timestampMs)
            append("|dh=").append(dhPubB64)
            append("|pn=").append(previousChainLength)
            append("|n=").append(messageNumber)
            append("|b=").append(if (isBlurred) 1 else 0)
        }
        return canonical.toByteArray(Charsets.UTF_8)
    }

    fun toJson(): String = gson.toJson(this)

    companion object {
        private val gson = Gson()
        fun fromJson(json: String): RatchetEnvelope {
            val env = gson.fromJson(json, RatchetEnvelope::class.java)
                ?: throw SecurityVerificationException("Empty Double Ratchet envelope")
            if (env.version != RatchetPrimitives.PROTOCOL_VERSION) {
                throw SecurityVerificationException("Unsupported protocol version: ${env.version}")
            }
            if (env.senderId.isBlank() || env.receiverId.isBlank() || env.messageId.isBlank()) {
                throw SecurityVerificationException("Envelope missing required routing fields")
            }
            if (env.messageNumber < 0 || env.previousChainLength < 0) {
                throw SecurityVerificationException("Envelope has negative ratchet counter")
            }
            return env
        }
    }
}

/**
 * Serializable Double Ratchet session state.
 * Stored inside EncryptedSharedPreferences backed by Android Keystore.
 */
data class RatchetSessionState(
    val myUserId: String,
    val peerUserId: String,
    val myEd25519PubB64: String,
    val peerEd25519PubB64: String,
    var rootKeyB64: String,
    var dhsPrivateB64: String,
    var dhsPublicB64: String,
    var dhrPublicB64: String?,
    var cksB64: String?,
    var ckrB64: String?,
    var ns: Int = 0,
    var nr: Int = 0,
    var pn: Int = 0,
    /** Skipped message keys keyed by "<dhPubB64>:<messageNumber>" -> "<msgKeyB64>". */
    val skippedKeys: LinkedHashMap<String, String> = LinkedHashMap(),
    /** Processed (dhPubB64, n) pairs to reject duplicate ratchet frames even if messageId changes. */
    val consumedCounters: LinkedHashMap<String, Long> = LinkedHashMap(),
    /** Triggers a fresh X25519 DH ratchet step on our very first reply after receiving a message. */
    var shouldRotateOnNextSend: Boolean = false
) {
    fun toJson(): String = gson.toJson(this)

    companion object {
        private val gson = Gson()
        fun fromJson(json: String): RatchetSessionState =
            gson.fromJson(json, RatchetSessionState::class.java)
                ?: throw SecurityVerificationException("Corrupted ratchet session state")
    }
}

/**
 * Pure-Kotlin Signal Double Ratchet implementation.
 *
 * Security properties:
 * 1. Forward Secrecy: every single message gets a unique key derived via HMAC-SHA256
 *    and immediately advances & overwrites the chain key.
 * 2. Post-Compromise Security (Self-Healing): every reply generates a brand-new
 *    ephemeral X25519 key pair and mixes a new DH shared secret into the root key.
 * 3. Out-of-order Delivery: caches skipped message keys safely (bounded against DoS).
 * 4. Atomic Decryption: invalid/tampered/replayed packets NEVER corrupt session state.
 * 5. Metadata Binding: AEAD AAD binds version, sender, receiver, Ed25519 key, messageId,
 *    timestamp, ratchet DH key, pn, n, and blur flag.
 * 6. Traffic-Analysis Defense: plaintexts are padded into 256-byte CSPRNG buckets.
 */
class DoubleRatchet(private var state: RatchetSessionState) {

    companion object {
        const val MAX_SKIP_PER_STEP = 2_000 // lost packets must not end a session
        const val MAX_TOTAL_SKIPPED = 2_000
        const val MAX_CONSUMED_COUNTERS = 2_000

        /**
         * Symmetric bootstrap allowing EITHER party to speak first immediately after
         * QR Connect or Light Touch verification, while preserving full DH ratcheting
         * on every subsequent turn.
         *
         * Tie-breaker: the party with lexicographically smaller Ed25519 public key
         * is designated Role A; the other is Role B.
         */
        fun initSymmetric(
            myUserId: String,
            peerUserId: String,
            myEd25519Pub: ByteArray,
            peerEd25519Pub: ByteArray,
            sharedRootKey: ByteArray,
            myInitialRatchetKeyPair: RatchetPrimitives.KeyPairBytes,
            peerInitialRatchetPub: ByteArray
        ): DoubleRatchet {
            require(sharedRootKey.size == 32) { "Root key must be 32 bytes" }
            require(peerInitialRatchetPub.size == 32) { "Peer ratchet public key must be 32 bytes" }

            val iAmRoleA = compareUnsigned(myEd25519Pub, peerEd25519Pub) < 0
            val chainAtoB = hkdfSha256(sharedRootKey, ByteArray(0), RatchetPrimitives.INFO_INIT_A_TO_B, 32)
            val chainBtoA = hkdfSha256(sharedRootKey, ByteArray(0), RatchetPrimitives.INFO_INIT_B_TO_A, 32)

            val mySendChain = if (iAmRoleA) chainAtoB else chainBtoA
            val myRecvChain = if (iAmRoleA) chainBtoA else chainAtoB

            val s = RatchetSessionState(
                myUserId = myUserId,
                peerUserId = peerUserId,
                myEd25519PubB64 = b64Encode(myEd25519Pub),
                peerEd25519PubB64 = b64Encode(peerEd25519Pub),
                rootKeyB64 = b64Encode(sharedRootKey),
                dhsPrivateB64 = b64Encode(myInitialRatchetKeyPair.privateKey),
                dhsPublicB64 = b64Encode(myInitialRatchetKeyPair.publicKey),
                dhrPublicB64 = b64Encode(peerInitialRatchetPub),
                cksB64 = b64Encode(mySendChain),
                ckrB64 = b64Encode(myRecvChain),
                ns = 0,
                nr = 0,
                pn = 0,
                // Role A initiates the first DH ratchet step (while Role B keeps B0 for simultaneous first sends).
                // This guarantees exact Signal sync for Alice-first, Bob-first, AND simultaneous messages.
                shouldRotateOnNextSend = iAmRoleA
            )
            mySendChain.wipe()
            myRecvChain.wipe()
            return DoubleRatchet(s)
        }

        /** Standard Signal Alice initialization (sender knows Bob's DH ratchet public key). */
        fun initAsSender(
            myUserId: String,
            peerUserId: String,
            myEd25519Pub: ByteArray,
            peerEd25519Pub: ByteArray,
            sharedRootKey: ByteArray,
            peerRatchetPub: ByteArray
        ): DoubleRatchet {
            val dhs = generateX25519KeyPair()
            val dhOut = computeX25519SharedSecret(dhs.privateKey, peerRatchetPub)
            val (newRoot, sendChain) = kdfRootKey(sharedRootKey, dhOut)
            dhOut.wipe()

            val s = RatchetSessionState(
                myUserId = myUserId,
                peerUserId = peerUserId,
                myEd25519PubB64 = b64Encode(myEd25519Pub),
                peerEd25519PubB64 = b64Encode(peerEd25519Pub),
                rootKeyB64 = b64Encode(newRoot),
                dhsPrivateB64 = dhs.privateKeyB64(),
                dhsPublicB64 = dhs.publicKeyB64(),
                dhrPublicB64 = b64Encode(peerRatchetPub),
                cksB64 = b64Encode(sendChain),
                ckrB64 = null
            )
            dhs.wipePrivate()
            newRoot.wipe()
            sendChain.wipe()
            return DoubleRatchet(s)
        }

        /** Standard Signal Bob initialization (waits for Alice's first message containing DH pub). */
        fun initAsReceiver(
            myUserId: String,
            peerUserId: String,
            myEd25519Pub: ByteArray,
            peerEd25519Pub: ByteArray,
            sharedRootKey: ByteArray,
            myRatchetKeyPair: RatchetPrimitives.KeyPairBytes
        ): DoubleRatchet {
            val s = RatchetSessionState(
                myUserId = myUserId,
                peerUserId = peerUserId,
                myEd25519PubB64 = b64Encode(myEd25519Pub),
                peerEd25519PubB64 = b64Encode(peerEd25519Pub),
                rootKeyB64 = b64Encode(sharedRootKey),
                dhsPrivateB64 = myRatchetKeyPair.privateKeyB64(),
                dhsPublicB64 = myRatchetKeyPair.publicKeyB64(),
                dhrPublicB64 = null,
                cksB64 = null,
                ckrB64 = null
            )
            return DoubleRatchet(s)
        }
    }

    @Synchronized
    fun exportState(): RatchetSessionState = state.copy(
        skippedKeys = LinkedHashMap(state.skippedKeys),
        consumedCounters = LinkedHashMap(state.consumedCounters)
    )

    @Synchronized
    fun exportStateJson(): String = state.toJson()

    @Synchronized
    fun encrypt(
        plaintext: String,
        messageId: String,
        isBlurred: Boolean,
        timestampMs: Long = System.currentTimeMillis()
    ): RatchetEnvelope {
        val plaintextBytes = plaintext.toByteArray(Charsets.UTF_8)
        if (plaintextBytes.size > RatchetPrimitives.MAX_PLAINTEXT_BYTES) {
            val size = plaintextBytes.size
            plaintextBytes.wipe()
            throw SecurityVerificationException("Message exceeds maximum allowed size ($size bytes)")
        }

        val padded = try {
            padPayload(plaintextBytes)
        } finally {
            plaintextBytes.wipe()
        }

        val staging = exportState()
        try {
            val peerDhrB64 = staging.dhrPublicB64
            if (staging.cksB64 == null || (staging.shouldRotateOnNextSend && peerDhrB64 != null)) {
                // Perform a fresh X25519 DH ratchet step (self-healing / post-compromise security)
                val peerDhr = peerDhrB64?.let { b64Decode(it) }
                    ?: throw RatchetLimitException("Cannot send before receiving peer ratchet key")
                val freshDhs = generateX25519KeyPair()
                var dhOut: ByteArray? = null
                var oldRk: ByteArray? = null
                var newRk: ByteArray? = null
                var newCks: ByteArray? = null
                try {
                    dhOut = computeX25519SharedSecret(freshDhs.privateKey, peerDhr)
                    oldRk = b64Decode(staging.rootKeyB64)
                    val derived = kdfRootKey(oldRk, dhOut)
                    newRk = derived.first
                    newCks = derived.second
                    staging.pn = staging.ns
                    staging.ns = 0
                    staging.rootKeyB64 = b64Encode(newRk)
                    staging.dhsPrivateB64 = freshDhs.privateKeyB64()
                    staging.dhsPublicB64 = freshDhs.publicKeyB64()
                    staging.cksB64 = b64Encode(newCks)
                    staging.shouldRotateOnNextSend = false
                } finally {
                    peerDhr.wipe()
                    freshDhs.wipePrivate()
                    dhOut?.wipe()
                    oldRk?.wipe()
                    newRk?.wipe()
                    newCks?.wipe()
                }
            }

            val cksBytes = b64Decode(staging.cksB64!!)
            val (nextCk, messageKey) = try {
                kdfChainKey(cksBytes)
            } finally {
                cksBytes.wipe()
            }

            val msgNum = staging.ns
            val envelopeHeader = RatchetEnvelope(
                senderId = staging.myUserId,
                receiverId = staging.peerUserId,
                senderEd25519PubB64 = staging.myEd25519PubB64,
                messageId = messageId,
                timestampMs = timestampMs,
                dhPubB64 = staging.dhsPublicB64,
                previousChainLength = staging.pn,
                messageNumber = msgNum,
                isBlurred = isBlurred,
                ciphertextB64 = ""
            )

            val ciphertext = try {
                RatchetPrimitives.aeadEncrypt(messageKey, padded, envelopeHeader.associatedData())
            } finally {
                messageKey.wipe()
            }

            try {
                staging.cksB64 = b64Encode(nextCk)
            } finally {
                nextCk.wipe()
            }
            staging.ns = msgNum + 1

            // Commit staged state ONLY after AEAD encryption succeeds
            state = staging
            return envelopeHeader.copy(ciphertextB64 = b64Encode(ciphertext))
        } finally {
            padded.wipe()
        }
    }

    /**
     * Decrypts a received [RatchetEnvelope] atomically.
     * If authentication, key pinning, or replay checks fail, session state is untouched.
     */
    @Synchronized
    fun decrypt(envelope: RatchetEnvelope): String {
        if (envelope.version != RatchetPrimitives.PROTOCOL_VERSION) {
            throw SecurityVerificationException("Unsupported protocol version: ${envelope.version}")
        }
        if (envelope.senderId != state.peerUserId || envelope.receiverId != state.myUserId) {
            throw SecurityVerificationException("Envelope routing identity mismatch")
        }
        val senderEdBytes = try {
            b64Decode(envelope.senderEd25519PubB64)
        } catch (e: IllegalArgumentException) {
            throw SecurityVerificationException("Malformed base64 in envelope", e)
        }
        val expectedEdBytes = try {
            b64Decode(state.peerEd25519PubB64)
        } catch (e: IllegalArgumentException) {
            throw SecurityVerificationException("Malformed base64 in envelope", e)
        }
        if (!RatchetPrimitives.constantTimeEquals(senderEdBytes, expectedEdBytes)) {
            throw IdentityKeyChangedException(
                peerId = envelope.senderId,
                expectedEd25519PubB64 = state.peerEd25519PubB64,
                receivedEd25519PubB64 = envelope.senderEd25519PubB64
            )
        }

        val counterKey = "${envelope.dhPubB64}:${envelope.messageNumber}"
        if (state.consumedCounters.containsKey(counterKey)) {
            throw ReplayDetectedException("Ratchet counter already consumed ($counterKey)")
        }

        val aad = envelope.associatedData()
        val ciphertext = try {
            b64Decode(envelope.ciphertextB64)
        } catch (e: IllegalArgumentException) {
            throw SecurityVerificationException("Malformed base64 in envelope", e)
        }

        // Case 1: Check cached skipped message key first (out-of-order delivery)
        val skippedKeyB64 = state.skippedKeys[counterKey]
        if (skippedKeyB64 != null) {
            val mk = try {
                b64Decode(skippedKeyB64)
            } catch (e: IllegalArgumentException) {
                throw SecurityVerificationException("Malformed base64 in envelope", e)
            }
            var padded: ByteArray? = null
            var plaintextBytes: ByteArray? = null
            val plaintext = try {
                padded = RatchetPrimitives.aeadDecrypt(mk, ciphertext, aad)
                plaintextBytes = unpadPayload(padded)
                String(plaintextBytes, Charsets.UTF_8)
            } finally {
                mk.wipe()
                padded?.wipe()
                plaintextBytes?.wipe()
            }
            // Only remove and mark consumed AFTER AEAD verification succeeded
            state.skippedKeys.remove(counterKey)
            recordConsumed(counterKey, envelope.timestampMs)
            return plaintext
        }

        // Work on a cloned staging state so ANY failure rolls back atomically
        val staging = exportState()

        // Case 2: Peer rotated to a new DH ratchet public key
        val peerDhChanged = staging.dhrPublicB64 != envelope.dhPubB64
        if (peerDhChanged) {
            skipMessageKeys(staging, envelope.previousChainLength)
            try {
                dhRatchetStep(staging, envelope.dhPubB64)
            } catch (e: IllegalArgumentException) {
                throw SecurityVerificationException("Malformed base64 in envelope", e)
            }
        }

        // Case 3: Advance current receiving chain (caching any skipped keys)
        skipMessageKeys(staging, envelope.messageNumber)

        val currentCkrB64 = staging.ckrB64
            ?: throw SecurityVerificationException("Missing receiving chain key")
        val currentCkr = try {
            b64Decode(currentCkrB64)
        } catch (e: IllegalArgumentException) {
            throw SecurityVerificationException("Malformed base64 in envelope", e)
        }
        val (nextCkr, messageKey) = try {
            kdfChainKey(currentCkr)
        } finally {
            currentCkr.wipe()
        }

        var padded: ByteArray? = null
        var plaintextBytes: ByteArray? = null
        val plaintext = try {
            padded = RatchetPrimitives.aeadDecrypt(messageKey, ciphertext, aad)
            plaintextBytes = unpadPayload(padded)
            val result = String(plaintextBytes, Charsets.UTF_8)
            // Commit state ONLY after AEAD decryption & unpadding succeeded
            staging.ckrB64 = b64Encode(nextCkr)
            staging.nr = staging.nr + 1
            // dhRatchetStep already generates a fresh sending DH key; never rotate twice in one turn.
            if (peerDhChanged) {
                staging.shouldRotateOnNextSend = false
            }
            state = staging
            recordConsumed(counterKey, envelope.timestampMs)
            result
        } finally {
            messageKey.wipe()
            nextCkr.wipe()
            padded?.wipe()
            plaintextBytes?.wipe()
        }

        return plaintext
    }

    private fun skipMessageKeys(target: RatchetSessionState, until: Int) {
        val currentCkrB64 = target.ckrB64 ?: return
        val dhrPub = target.dhrPublicB64 ?: return
        if (until < target.nr) {
            throw ReplayDetectedException("Message number $until behind receive counter ${target.nr}")
        }
        val gap = until - target.nr
        if (gap > MAX_SKIP_PER_STEP) {
            throw RatchetLimitException("Skipped message gap $gap exceeds limit $MAX_SKIP_PER_STEP")
        }

        var ckr = b64Decode(currentCkrB64)
        while (target.nr < until) {
            val (nextCkr, mk) = kdfChainKey(ckr)
            ckr.wipe()
            ckr = nextCkr
            val key = "$dhrPub:${target.nr}"
            target.skippedKeys[key] = b64Encode(mk)
            mk.wipe()
            target.nr += 1
            // Enforce total cache bound (evict oldest)
            while (target.skippedKeys.size > MAX_TOTAL_SKIPPED) {
                val oldestKey = target.skippedKeys.entries.iterator().next().key
                target.skippedKeys.remove(oldestKey)
            }
        }
        target.ckrB64 = b64Encode(ckr)
        ckr.wipe()
    }

    private fun dhRatchetStep(target: RatchetSessionState, newRemoteDhPubB64: String) {
        val newRemoteDhPub = b64Decode(newRemoteDhPubB64)
        if (newRemoteDhPub.size != RatchetPrimitives.KEY_LENGTH_BYTES) {
            throw SecurityVerificationException("Invalid peer DH ratchet public key length")
        }

        target.pn = target.ns
        target.ns = 0
        target.nr = 0
        target.dhrPublicB64 = newRemoteDhPubB64

        var oldDhsPriv: ByteArray? = null
        var oldRk: ByteArray? = null
        var dhRecv: ByteArray? = null
        var midRk: ByteArray? = null
        var newCkr: ByteArray? = null
        var freshDhs: RatchetPrimitives.KeyPairBytes? = null
        var dhSend: ByteArray? = null
        var finalRk: ByteArray? = null
        var newCks: ByteArray? = null
        try {
            oldDhsPriv = b64Decode(target.dhsPrivateB64)
            oldRk = b64Decode(target.rootKeyB64)

            // Step 1: Receive chain update with existing sending DH key & peer's new DH key
            dhRecv = computeX25519SharedSecret(oldDhsPriv, newRemoteDhPub)
            val step1 = kdfRootKey(oldRk, dhRecv)
            midRk = step1.first
            newCkr = step1.second

            // Step 2: Generate a brand-new ephemeral X25519 key pair for our next replies (self-healing!)
            freshDhs = generateX25519KeyPair()
            dhSend = computeX25519SharedSecret(freshDhs.privateKey, newRemoteDhPub)
            val step2 = kdfRootKey(midRk, dhSend)
            finalRk = step2.first
            newCks = step2.second

            target.rootKeyB64 = b64Encode(finalRk)
            target.dhsPrivateB64 = freshDhs.privateKeyB64()
            target.dhsPublicB64 = freshDhs.publicKeyB64()
            target.ckrB64 = b64Encode(newCkr)
            target.cksB64 = b64Encode(newCks)
        } finally {
            oldDhsPriv?.wipe()
            oldRk?.wipe()
            dhRecv?.wipe()
            midRk?.wipe()
            newCkr?.wipe()
            freshDhs?.wipePrivate()
            dhSend?.wipe()
            finalRk?.wipe()
            newCks?.wipe()
        }
    }

    private fun recordConsumed(counterKey: String, timestampMs: Long) {
        state.consumedCounters[counterKey] = timestampMs
        while (state.consumedCounters.size > MAX_CONSUMED_COUNTERS) {
            val oldest = state.consumedCounters.entries.iterator().next().key
            state.consumedCounters.remove(oldest)
        }
    }
}
