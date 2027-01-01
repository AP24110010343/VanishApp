package com.example.vanish.engine

import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.Ed25519Verify
import com.google.crypto.tink.subtle.Hkdf
import com.google.crypto.tink.subtle.X25519
import com.google.crypto.tink.subtle.XChaCha20Poly1305
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-JVM audited cryptographic primitives backed by Google Tink subtle + JCA.
 *
 * - Key agreement:   X25519 (rejects low-order / all-zero shared secrets)
 * - Signatures:      Ed25519 (identity bundles, server challenge-response, delete auth)
 * - KDF:             HKDF-SHA256 (RFC 5869) with domain-separated info strings
 * - Chain Ratchet:   HMAC-SHA256
 * - AEAD:            XChaCha20-Poly1305 (256-bit key, 192-bit nonce, strict AAD)
 * - Padding:         256-byte CSPRNG-padded buckets (traffic-analysis resistance)
 * - Safety Number:   60-digit Signal-style iterative SHA-512 fingerprint
 */
object RatchetPrimitives {

    const val PROTOCOL_VERSION = 2
    const val KEY_LENGTH_BYTES = 32
    const val PADDING_BLOCK_SIZE = 256
    const val MAX_PLAINTEXT_BYTES = 64 * 1024 // 64 KiB cap to prevent memory DoS

    private val secureRandom = SecureRandom()

    val INFO_ROOT_X3DH = "Vanish-v2-RootKey-ECDH".toByteArray(Charsets.UTF_8)
    val INFO_ROOT_RATCHET = "Vanish-v2-Ratchet-RK".toByteArray(Charsets.UTF_8)
    val INFO_INIT_A_TO_B = "Vanish-v2-Init-Chain-AtoB".toByteArray(Charsets.UTF_8)
    val INFO_INIT_B_TO_A = "Vanish-v2-Init-Chain-BtoA".toByteArray(Charsets.UTF_8)
    val INFO_MSG_KEY = "Vanish-v2-MsgKey-XChaCha20".toByteArray(Charsets.UTF_8)
    val INFO_LIGHT_TOUCH = "Vanish-v2-LightTouch-Bind".toByteArray(Charsets.UTF_8)

    private val DOMAIN_CK_STEP = byteArrayOf(0x02)
    private val DOMAIN_MK_STEP = byteArrayOf(0x01)
    private val ZERO_32 = ByteArray(32)

    data class KeyPairBytes(
        val privateKey: ByteArray,
        val publicKey: ByteArray
    ) {
        fun publicKeyB64(): String = b64Encode(publicKey)
        fun privateKeyB64(): String = b64Encode(privateKey)
        fun wipePrivate() = privateKey.wipe()
    }

    // ------------------------------------------------------------------
    // Base64 (java.util.Base64 — works on Android API 26+ and plain JVM)
    // ------------------------------------------------------------------
    fun b64Encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun b64Decode(encoded: String): ByteArray = Base64.getDecoder().decode(encoded)

    // ------------------------------------------------------------------
    // Randomness, constant-time compare, memory wiping
    // ------------------------------------------------------------------
    fun randomBytes(length: Int): ByteArray = ByteArray(length).also { secureRandom.nextBytes(it) }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun ByteArray.wipe() {
        java.util.Arrays.fill(this, 0.toByte())
    }

    // ------------------------------------------------------------------
    // X25519 (Curve25519 ECDH)
    // ------------------------------------------------------------------
    fun generateX25519KeyPair(): KeyPairBytes {
        val priv = X25519.generatePrivateKey()
        val pub = X25519.publicFromPrivate(priv)
        return KeyPairBytes(priv, pub)
    }

    fun computeX25519SharedSecret(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
        require(privateKey.size == KEY_LENGTH_BYTES) { "X25519 private key must be 32 bytes" }
        require(peerPublicKey.size == KEY_LENGTH_BYTES) { "X25519 public key must be 32 bytes" }

        val shared = try {
            X25519.computeSharedSecret(privateKey, peerPublicKey)
        } catch (e: GeneralSecurityException) {
            throw SecurityVerificationException("Invalid or low-order X25519 peer public key", e)
        }
        // Defend against small-subgroup / low-order public keys yielding all-zero secret
        if (constantTimeEquals(shared, ZERO_32)) {
            shared.wipe()
            throw SecurityVerificationException("Invalid low-order X25519 peer public key")
        }
        return shared
    }

    // ------------------------------------------------------------------
    // Ed25519 (Digital Signatures)
    // ------------------------------------------------------------------
    fun generateEd25519KeyPair(): KeyPairBytes {
        val kp = Ed25519Sign.KeyPair.newKeyPair()
        return KeyPairBytes(kp.privateKey, kp.publicKey)
    }

    fun signEd25519(privateKey: ByteArray, data: ByteArray): ByteArray {
        require(privateKey.size == KEY_LENGTH_BYTES) { "Ed25519 seed/private key must be 32 bytes" }
        val signer = Ed25519Sign(privateKey)
        return signer.sign(data)
    }

    fun verifyEd25519(publicKey: ByteArray, data: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != KEY_LENGTH_BYTES || signature.size != 64) return false
        return try {
            val verifier = Ed25519Verify(publicKey)
            verifier.verify(signature, data)
            true
        } catch (_: GeneralSecurityException) {
            false
        }
    }

    fun createSignedIdentityBundle(
        userId: String,
        x25519PublicKey: ByteArray,
        ed25519KeyPair: KeyPairBytes,
        ratchetPublicKey: ByteArray,
        timestampMs: Long = System.currentTimeMillis()
    ): IdentityBundle {
        val unsigned = IdentityBundle(
            userId = userId,
            x25519PublicKeyB64 = b64Encode(x25519PublicKey),
            ed25519PublicKeyB64 = b64Encode(ed25519KeyPair.publicKey),
            ratchetPublicKeyB64 = b64Encode(ratchetPublicKey),
            timestampMs = timestampMs,
            signatureB64 = ""
        )
        val sig = signEd25519(ed25519KeyPair.privateKey, unsigned.canonicalSigningPayload())
        return unsigned.copy(signatureB64 = b64Encode(sig))
    }

    private val USER_ID_REGEX = Regex("^[A-Za-z0-9_-]{4,64}$")

    fun verifyIdentityBundle(bundle: IdentityBundle): Boolean {
        if (bundle.version != PROTOCOL_VERSION || !USER_ID_REGEX.matches(bundle.userId)) return false
        return try {
            val xPub = bundle.x25519PublicKeyBytes()
            val edPub = bundle.ed25519PublicKeyBytes()
            val rPub = bundle.ratchetPublicKeyBytes()
            val sig = bundle.signatureBytes()
            if (xPub.size != 32 || edPub.size != 32 || rPub.size != 32 || sig.size != 64) return false
            if (b64Encode(xPub) != bundle.x25519PublicKeyB64 ||
                b64Encode(edPub) != bundle.ed25519PublicKeyB64 ||
                b64Encode(rPub) != bundle.ratchetPublicKeyB64 ||
                b64Encode(sig) != bundle.signatureB64
            ) {
                return false
            }
            verifyEd25519(edPub, bundle.canonicalSigningPayload(), sig)
        } catch (_: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------
    // HKDF-SHA256, HMAC-SHA256, SHA-256
    // ------------------------------------------------------------------
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, outputLength: Int = 32): ByteArray {
        val actualSalt = if (salt.isEmpty()) ZERO_32 else salt
        return Hkdf.computeHkdf("HMACSHA256", ikm, actualSalt, info, outputLength)
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun sha512(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(data)

    /**
     * Signal Double Ratchet KDF_RK(rk, dh_out) -> (new_rk, new_ck)
     */
    fun kdfRootKey(rootKey: ByteArray, dhOut: ByteArray): Pair<ByteArray, ByteArray> {
        val derived = hkdfSha256(ikm = dhOut, salt = rootKey, info = INFO_ROOT_RATCHET, outputLength = 64)
        val newRoot = derived.copyOfRange(0, 32)
        val newChain = derived.copyOfRange(32, 64)
        derived.wipe()
        return Pair(newRoot, newChain)
    }

    /**
     * Signal Double Ratchet KDF_CK(ck) -> (new_ck, message_key)
     */
    fun kdfChainKey(chainKey: ByteArray): Pair<ByteArray, ByteArray> {
        val messageKey = hmacSha256(chainKey, DOMAIN_MK_STEP)
        val nextChainKey = hmacSha256(chainKey, DOMAIN_CK_STEP)
        return Pair(nextChainKey, messageKey)
    }

    // ------------------------------------------------------------------
    // AEAD: XChaCha20-Poly1305 (256-bit key, 192-bit nonce, strict AAD)
    // ------------------------------------------------------------------
    fun aeadEncrypt(messageKey: ByteArray, plaintext: ByteArray, associatedData: ByteArray): ByteArray {
        val encKey = hkdfSha256(messageKey, ZERO_32, INFO_MSG_KEY, 32)
        return try {
            val cipher = XChaCha20Poly1305(encKey)
            cipher.encrypt(plaintext, associatedData)
        } finally {
            encKey.wipe()
        }
    }

    fun aeadDecrypt(messageKey: ByteArray, ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
        val encKey = hkdfSha256(messageKey, ZERO_32, INFO_MSG_KEY, 32)
        return try {
            val cipher = XChaCha20Poly1305(encKey)
            cipher.decrypt(ciphertext, associatedData)
        } catch (e: GeneralSecurityException) {
            throw SecurityVerificationException("Ciphertext or header authentication failed", e)
        } finally {
            encKey.wipe()
        }
    }

    // ------------------------------------------------------------------
    // Traffic-Analysis Defense: Fixed-Bucket CSPRNG Padding (256B blocks)
    // Layout: [4-byte big-endian length][plaintext][CSPRNG filler]
    // ------------------------------------------------------------------
    fun padPayload(plaintext: ByteArray, blockSize: Int = PADDING_BLOCK_SIZE): ByteArray {
        if (plaintext.size > MAX_PLAINTEXT_BYTES) {
            throw SecurityVerificationException("Message exceeds maximum allowed size (${plaintext.size} bytes)")
        }
        val rawLen = 4 + plaintext.size
        val paddedLen = ((rawLen + blockSize - 1) / blockSize) * blockSize
        val out = randomBytes(paddedLen)
        ByteBuffer.wrap(out, 0, 4).putInt(plaintext.size)
        System.arraycopy(plaintext, 0, out, 4, plaintext.size)
        return out
    }

    fun unpadPayload(padded: ByteArray): ByteArray {
        if (padded.size < 4 || padded.size % PADDING_BLOCK_SIZE != 0) {
            throw SecurityVerificationException("Invalid padded payload framing")
        }
        val len = ByteBuffer.wrap(padded, 0, 4).int
        if (len < 0 || len > MAX_PLAINTEXT_BYTES || 4 + len > padded.size) {
            throw SecurityVerificationException("Corrupted plaintext length in padded payload")
        }
        return padded.copyOfRange(4, 4 + len)
    }

    // ------------------------------------------------------------------
    // Lexicographic byte-array ordering (for deterministic tie-breaking)
    // ------------------------------------------------------------------
    fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        val min = minOf(a.size, b.size)
        for (i in 0 until min) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }

    // ------------------------------------------------------------------
    // Signal-Style 60-Digit Safety Number (12 groups of 5 digits)
    // ------------------------------------------------------------------
    fun computeSafetyNumber(
        myUserId: String,
        myX25519Pub: ByteArray,
        myEd25519Pub: ByteArray,
        peerUserId: String,
        peerX25519Pub: ByteArray,
        peerEd25519Pub: ByteArray
    ): String {
        val localFp = iterateFingerprint(myUserId, myX25519Pub, myEd25519Pub)
        val remoteFp = iterateFingerprint(peerUserId, peerX25519Pub, peerEd25519Pub)
        val (first, second) = if (localFp <= remoteFp) Pair(localFp, remoteFp) else Pair(remoteFp, localFp)
        val combined = first + second
        return combined.chunked(5).joinToString(" ")
    }

    private fun iterateFingerprint(userId: String, xPub: ByteArray, edPub: ByteArray): String {
        val idBytes = userId.toByteArray(Charsets.UTF_8)
        val material = ByteArray(2 + idBytes.size + xPub.size + edPub.size)
        material[0] = 0x00
        material[1] = 0x02 // version 2
        System.arraycopy(idBytes, 0, material, 2, idBytes.size)
        System.arraycopy(xPub, 0, material, 2 + idBytes.size, xPub.size)
        System.arraycopy(edPub, 0, material, 2 + idBytes.size + xPub.size, edPub.size)

        var digest = sha512(material)
        // Iterative stretching (matches Signal's 5200-round design)
        repeat(5200) {
            val step = ByteArray(digest.size + material.size)
            System.arraycopy(digest, 0, step, 0, digest.size)
            System.arraycopy(material, 0, step, digest.size, material.size)
            digest = sha512(step)
        }

        // Convert 6 × 5-byte chunks into 6 × 5-digit decimal blocks (30 digits per party)
        val sb = StringBuilder(30)
        for (chunk in 0 until 6) {
            val offset = chunk * 5
            var value = 0L
            for (i in 0 until 5) {
                value = (value shl 8) or (digest[offset + i].toLong() and 0xFFL)
            }
            sb.append(String.format(java.util.Locale.US, "%05d", value % 100000L))
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------
    // Delete-request signing (prevents spoofed remote deletions)
    // ------------------------------------------------------------------
    fun canonicalDeletePayload(senderId: String, receiverId: String, messageId: String, timestampMs: Long): ByteArray {
        return "VANISH-DELETE-V2|$senderId|$receiverId|$messageId|$timestampMs".toByteArray(Charsets.UTF_8)
    }

    // ------------------------------------------------------------------
    // Server challenge-response auth signing
    // ------------------------------------------------------------------
    fun canonicalAuthPayload(userId: String, nonce: String, x25519PubB64: String, ed25519PubB64: String): ByteArray {
        return "VANISH-AUTH-V2|$userId|$nonce|$x25519PubB64|$ed25519PubB64".toByteArray(Charsets.UTF_8)
    }
}
