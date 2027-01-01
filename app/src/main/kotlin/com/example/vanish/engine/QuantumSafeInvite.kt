package com.example.vanish.engine

import com.example.vanish.engine.RatchetPrimitives.b64Decode
import com.example.vanish.engine.RatchetPrimitives.b64Encode
import com.example.vanish.engine.RatchetPrimitives.compareUnsigned
import com.example.vanish.engine.RatchetPrimitives.hkdfSha256
import com.example.vanish.engine.RatchetPrimitives.sha256
import com.example.vanish.engine.RatchetPrimitives.wipe
import com.google.gson.Gson
import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
import java.security.SecureRandom
import java.util.Base64

/**
 * Pure-JVM Hybrid Post-Quantum One-Time Invite Engine (X25519 + NIST ML-KEM-768).
 *
 * Security properties:
 * - Zero-knowledge server storage: invite and accept payloads are sealed client-side
 *   with XChaCha20-Poly1305 AEAD keyed from HKDF-SHA256(inviteSecret, optionalPin, info).
 * - Hybrid post-quantum key agreement: final Double Ratchet root key binds BOTH
 *   classical X25519 ECDH and NIST FIPS 203 ML-KEM-768 KEM shared secrets.
 * - Optional 4-digit PIN adds an out-of-band secret factor against link interception.
 * - Stealth invite code (`<lookupId>.<secretB64Url>`) contains zero app branding and
 *   parser also accepts preview-bot-proof `#`-fragment URLs (`https://.../<id>#<secret>`).
 * - Strict AAD binds lookupId (and expiresAtMs for invite blobs) to prevent blob swapping.
 * - Symmetric 4-emoji Short Auth String (24-bit, 64 distinct emojis) for quick voice checks.
 */
object QuantumSafeInvite {

    const val EXPIRY_10_MIN_MS = 10L * 60L * 1000L
    const val EXPIRY_1_HOUR_MS = 60L * 60L * 1000L
    const val EXPIRY_24_HOURS_MS = 24L * 60L * 60L * 1000L

    const val LOOKUP_ID_LENGTH = 12
    const val INVITE_SECRET_BYTES = 16
    const val INVITE_SECRET_B64URL_LENGTH = 22
    const val MAX_DISPLAY_NAME_LENGTH = 64

    const val ML_KEM_768_PUB_BYTES = 1184
    const val ML_KEM_768_PRIV_BYTES = 2400
    const val ML_KEM_768_CIPHERTEXT_BYTES = 1088
    const val ML_KEM_768_SHARED_SECRET_BYTES = 32

    private const val LOOKUP_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private val LOOKUP_ID_REGEX = Regex("^[A-Za-z0-9]{$LOOKUP_ID_LENGTH}$")
    private val SECRET_B64URL_REGEX = Regex("^[A-Za-z0-9_-]{$INVITE_SECRET_B64URL_LENGTH}$")
    private val PIN_REGEX = Regex("^[0-9]{4}$")

    private val INFO_INVITE_KEY = "Vanish-v2-Invite-Key".toByteArray(Charsets.UTF_8)
    private val INFO_PIN_PROOF = "Vanish-v2-Invite-Pin-Proof".toByteArray(Charsets.UTF_8)
    private val INFO_HYBRID_ROOT_KEY = "Vanish-v2-PQ-Hybrid-RootKey".toByteArray(Charsets.UTF_8)
    private val SAS_DOMAIN_PREFIX = "VANISH-SAS-EMOJI-V2".toByteArray(Charsets.UTF_8)

    private val secureRandom = SecureRandom()
    private val gson = Gson()
    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()
    private val urlDecoder = Base64.getUrlDecoder()

    /**
     * 64 distinct, visually unmistakable, easy-to-read-aloud emojis (6 bits per emoji -> 24 bits total).
     */
    internal val SAS_EMOJIS: List<String> = listOf(
        "🔐", "🌙", "🔥", "🐢", "🔑", "⭐", "🍃", "🌊",
        "⚡", "🌈", "🎯", "🦋", "🍎", "🚀", "🎈", "🌵",
        "🐬", "🌻", "🎸", "🦉", "💎", "🍀", "🏔", "🪐",
        "🦊", "🐙", "🍓", "🔔", "🧭", "🧊", "🦅", "🌸",
        "🍉", "🎭", "🐸", "🌋", "🛡️", "🎲", "🍄", "🐋",
        "🐝", "🍒", "⚓", "🎺", "🍋", "🦒", "🧩", "🌴",
        "🐧", "🍇", "🎧", "🌞", "🦚", "🥕", "🛸", "🐚",
        "🐺", "🍍", "🎻", "🌀", "🦀", "🍿", "⛵", "🌺"
    )

    data class ParsedInvite(
        val lookupId: String,
        val inviteSecret: ByteArray
    ) {
        fun wipeSecret() = inviteSecret.wipe()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ParsedInvite) return false
            return lookupId == other.lookupId && inviteSecret.contentEquals(other.inviteSecret)
        }

        override fun hashCode(): Int {
            var result = lookupId.hashCode()
            result = 31 * result + inviteSecret.contentHashCode()
            return result
        }
    }

    data class MlKemEncapsulation(
        val ciphertext: ByteArray,
        val sharedSecret: ByteArray
    ) {
        fun wipeSecret() = sharedSecret.wipe()
    }

    data class InvitePayload(
        val displayName: String,
        val bundle: IdentityBundle,
        val mlKemPubB64: String
    )

    data class AcceptPayload(
        val displayName: String,
        val bundle: IdentityBundle,
        val mlKemCiphertextB64: String
    )

    // ------------------------------------------------------------------
    // ML-KEM-768 (FIPS 203) via BouncyCastle 1.80 pure-Java API
    // ------------------------------------------------------------------
    fun generateMlKem768KeyPair(): RatchetPrimitives.KeyPairBytes {
        val generator = MLKEMKeyPairGenerator()
        generator.init(MLKEMKeyGenerationParameters(secureRandom, MLKEMParameters.ml_kem_768))
        val pair = generator.generateKeyPair()
        val pub = pair.public as MLKEMPublicKeyParameters
        val priv = pair.private as MLKEMPrivateKeyParameters
        val pubBytes = pub.encoded
        val privBytes = priv.encoded
        if (pubBytes.size != ML_KEM_768_PUB_BYTES || privBytes.size != ML_KEM_768_PRIV_BYTES) {
            privBytes.wipe()
            throw SecurityVerificationException("Unexpected ML-KEM-768 key size")
        }
        return RatchetPrimitives.KeyPairBytes(privateKey = privBytes, publicKey = pubBytes)
    }

    fun mlKem768Encapsulate(peerPubBytes: ByteArray): MlKemEncapsulation {
        if (peerPubBytes.size != ML_KEM_768_PUB_BYTES) {
            throw SecurityVerificationException("Invalid ML-KEM-768 public key length: ${peerPubBytes.size}")
        }
        val pubParams = try {
            MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, peerPubBytes)
        } catch (e: Exception) {
            throw SecurityVerificationException("Invalid ML-KEM-768 public key encoding", e)
        }
        val generator = MLKEMGenerator(secureRandom)
        val enc = generator.generateEncapsulated(pubParams)
        return try {
            val ct = enc.encapsulation.copyOf()
            val secret = enc.secret.copyOf()
            if (ct.size != ML_KEM_768_CIPHERTEXT_BYTES || secret.size != ML_KEM_768_SHARED_SECRET_BYTES) {
                secret.wipe()
                throw SecurityVerificationException("Unexpected ML-KEM-768 encapsulation output length")
            }
            MlKemEncapsulation(ciphertext = ct, sharedSecret = secret)
        } finally {
            try {
                enc.destroy()
            } catch (_: Exception) {
                // Best-effort destruction on JCE/BC implementations
            }
        }
    }

    fun mlKem768Decapsulate(myPrivBytes: ByteArray, ctBytes: ByteArray): ByteArray {
        if (myPrivBytes.size != ML_KEM_768_PRIV_BYTES) {
            throw SecurityVerificationException("Invalid ML-KEM-768 private key length: ${myPrivBytes.size}")
        }
        if (ctBytes.size != ML_KEM_768_CIPHERTEXT_BYTES) {
            throw SecurityVerificationException("Invalid ML-KEM-768 ciphertext length: ${ctBytes.size}")
        }
        val privParams = try {
            MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_768, myPrivBytes)
        } catch (e: Exception) {
            throw SecurityVerificationException("Invalid ML-KEM-768 private key encoding", e)
        }
        val extractor = MLKEMExtractor(privParams)
        val secret = extractor.extractSecret(ctBytes)
        if (secret.size != ML_KEM_768_SHARED_SECRET_BYTES) {
            secret.wipe()
            throw SecurityVerificationException("Unexpected ML-KEM-768 shared secret length: ${secret.size}")
        }
        return secret
    }

    // ------------------------------------------------------------------
    // Stealth Invite Format & Parser (zero branding + `#`-fragment URL)
    // ------------------------------------------------------------------
    fun generateLookupId(): String {
        val sb = StringBuilder(LOOKUP_ID_LENGTH)
        repeat(LOOKUP_ID_LENGTH) {
            sb.append(LOOKUP_ALPHABET[secureRandom.nextInt(LOOKUP_ALPHABET.length)])
        }
        return sb.toString()
    }

    fun generateInviteSecret(): ByteArray = RatchetPrimitives.randomBytes(INVITE_SECRET_BYTES)

    fun encodeInviteSecret(inviteSecret: ByteArray): String {
        require(inviteSecret.size == INVITE_SECRET_BYTES) { "Invite secret must be $INVITE_SECRET_BYTES bytes" }
        return urlEncoder.encodeToString(inviteSecret)
    }

    fun formatStealthCode(lookupId: String, inviteSecret: ByteArray): String {
        require(LOOKUP_ID_REGEX.matches(lookupId)) { "Lookup ID must be $LOOKUP_ID_LENGTH alphanumeric characters" }
        return "$lookupId.${encodeInviteSecret(inviteSecret)}"
    }

    /**
     * Parses either:
     * - Canonical stealth code: `<lookupId>.<secretB64Url>`
     * - Fragment URL: `https://example.com/<lookupId>#<secretB64Url>` (or `https://...#<lookupId>.<secretB64Url>`)
     */
    fun parseInviteInput(raw: String): ParsedInvite? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null

        val lookupId: String
        val secretPart: String

        if (trimmed.contains('#')) {
            val hashParts = trimmed.split('#')
            if (hashParts.size != 2) return null
            val beforeHash = hashParts[0]
            val fragment = hashParts[1]
            if (fragment.contains('.')) {
                val dotParts = fragment.split('.')
                if (dotParts.size != 2) return null
                lookupId = dotParts[0]
                secretPart = dotParts[1]
            } else {
                val pathWithoutQuery = beforeHash.substringBefore('?').trimEnd('/')
                lookupId = pathWithoutQuery.substringAfterLast('/')
                secretPart = fragment
            }
        } else {
            val dotParts = trimmed.split('.')
            if (dotParts.size != 2) return null
            lookupId = dotParts[0]
            secretPart = dotParts[1]
        }

        if (!LOOKUP_ID_REGEX.matches(lookupId)) return null
        if (!SECRET_B64URL_REGEX.matches(secretPart)) return null

        return try {
            val secret = urlDecoder.decode(secretPart)
            if (secret.size != INVITE_SECRET_BYTES) {
                secret.wipe()
                return null
            }
            if (urlEncoder.encodeToString(secret) != secretPart) {
                secret.wipe()
                return null
            }
            ParsedInvite(lookupId = lookupId, inviteSecret = secret)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    // ------------------------------------------------------------------
    // Optional 4-digit PIN & Invite Key Derivation
    // ------------------------------------------------------------------
    fun isValidPin(pin: String): Boolean = pin.isEmpty() || PIN_REGEX.matches(pin)

    fun normalizePin(pin: String): String {
        val trimmed = pin.trim()
        if (!isValidPin(trimmed)) {
            throw IllegalArgumentException("PIN must be empty or exactly 4 digits")
        }
        return trimmed
    }

    /** Invisible characters, and ones that reverse text, could make one name look like another. */
    private val DECEPTIVE_CHARS =
        Regex("[\\p{Cntrl}\\u00AD\\u061C\\u200B\\u200E\\u200F\\u2028-\\u202E\\u2060-\\u206F\\uFEFF]+")

    fun sanitizeDisplayName(displayName: String): String =
        displayName.replace(Regex("[\\r\\n\\t]+"), " ").replace(DECEPTIVE_CHARS, "").trim().take(MAX_DISPLAY_NAME_LENGTH)

    fun deriveInviteKey(inviteSecret: ByteArray, optionalPin: String = ""): ByteArray {
        require(inviteSecret.size == INVITE_SECRET_BYTES) { "Invite secret must be $INVITE_SECRET_BYTES bytes" }
        val normalizedPin = normalizePin(optionalPin)
        val pinBytes = normalizedPin.toByteArray(Charsets.UTF_8)
        return try {
            hkdfSha256(
                ikm = inviteSecret,
                salt = pinBytes,
                info = INFO_INVITE_KEY,
                outputLength = 32
            )
        } finally {
            pinBytes.wipe()
        }
    }

    /**
     * Shows the relay that we know the PIN. Four digits can be guessed in an instant by anyone holding the link
     * and the sealed blob, so the relay gives the blob only for this proof and allows a few tries. It also
     * depends on the secret in the link, which the relay never sees, so the relay can't work out the PIN.
     */
    fun derivePinProof(inviteSecret: ByteArray, pin: String): String {
        require(inviteSecret.size == INVITE_SECRET_BYTES) { "Invite secret must be $INVITE_SECRET_BYTES bytes" }
        require(PIN_REGEX.matches(pin)) { "PIN must be exactly 4 digits" }
        return b64Encode(hkdfSha256(inviteSecret, pin.toByteArray(Charsets.UTF_8), INFO_PIN_PROOF, 32))
    }

    /** What the relay stores to check [derivePinProof]. */
    fun hashPinProof(pinProofB64: String): String = b64Encode(sha256(b64Decode(pinProofB64)))

    // ------------------------------------------------------------------
    // Zero-Knowledge Invite Blob (XChaCha20-Poly1305 AEAD)
    // ------------------------------------------------------------------
    fun sealInvitePayload(
        lookupId: String,
        inviteSecret: ByteArray,
        optionalPin: String,
        expiresAtMs: Long,
        payload: InvitePayload
    ): String {
        require(LOOKUP_ID_REGEX.matches(lookupId)) { "Invalid lookupId format" }
        require(expiresAtMs > 0L) { "expiresAtMs must be positive" }
        if (!RatchetPrimitives.verifyIdentityBundle(payload.bundle)) {
            throw SecurityVerificationException("Cannot seal invite with invalid identity bundle signature")
        }
        val mlKemPubBytes = decodeCanonicalB64(payload.mlKemPubB64, ML_KEM_768_PUB_BYTES, "ML-KEM-768 public key")
        mlKemPubBytes.wipe()

        val cleanPayload = payload.copy(displayName = sanitizeDisplayName(payload.displayName))
        val key = deriveInviteKey(inviteSecret, optionalPin)
        val aad = inviteAad(lookupId, expiresAtMs)
        val plaintext = gson.toJson(cleanPayload).toByteArray(Charsets.UTF_8)
        return try {
            b64Encode(RatchetPrimitives.aeadEncrypt(key, plaintext, aad))
        } finally {
            key.wipe()
            plaintext.wipe()
        }
    }

    fun openInvitePayload(
        lookupId: String,
        inviteSecret: ByteArray,
        optionalPin: String,
        expiresAtMs: Long,
        sealedBlob: String
    ): InvitePayload {
        if (!LOOKUP_ID_REGEX.matches(lookupId)) {
            throw SecurityVerificationException("Invalid invite lookupId")
        }
        if (inviteSecret.size != INVITE_SECRET_BYTES) {
            throw SecurityVerificationException("Invalid invite secret length")
        }
        val ciphertext = try {
            b64Decode(sealedBlob.trim())
        } catch (e: Exception) {
            throw SecurityVerificationException("Malformed sealed invite blob", e)
        }
        val key = try {
            deriveInviteKey(inviteSecret, optionalPin)
        } catch (e: IllegalArgumentException) {
            throw SecurityVerificationException(e.message ?: "Invalid PIN format", e)
        }
        val aad = inviteAad(lookupId, expiresAtMs)
        var plaintext: ByteArray? = null
        return try {
            plaintext = RatchetPrimitives.aeadDecrypt(key, ciphertext, aad)
            val parsed = gson.fromJson(String(plaintext, Charsets.UTF_8), InvitePayload::class.java)
                ?: throw SecurityVerificationException("Empty invite payload")
            if (!RatchetPrimitives.verifyIdentityBundle(parsed.bundle)) {
                throw SecurityVerificationException("Invite identity bundle signature verification failed")
            }
            decodeCanonicalB64(parsed.mlKemPubB64, ML_KEM_768_PUB_BYTES, "ML-KEM-768 public key")
            parsed.copy(displayName = sanitizeDisplayName(parsed.displayName))
        } catch (e: SecurityVerificationException) {
            throw e
        } catch (e: Exception) {
            throw SecurityVerificationException("Failed to decode invite payload", e)
        } finally {
            key.wipe()
            plaintext?.wipe()
        }
    }

    // ------------------------------------------------------------------
    // Zero-Knowledge Accept Blob (XChaCha20-Poly1305 AEAD)
    // ------------------------------------------------------------------
    fun sealAcceptPayload(
        lookupId: String,
        inviteSecret: ByteArray,
        optionalPin: String,
        payload: AcceptPayload
    ): String {
        require(LOOKUP_ID_REGEX.matches(lookupId)) { "Invalid lookupId format" }
        if (!RatchetPrimitives.verifyIdentityBundle(payload.bundle)) {
            throw SecurityVerificationException("Cannot seal accept payload with invalid identity bundle signature")
        }
        decodeCanonicalB64(payload.mlKemCiphertextB64, ML_KEM_768_CIPHERTEXT_BYTES, "ML-KEM-768 ciphertext")

        val cleanPayload = payload.copy(displayName = sanitizeDisplayName(payload.displayName))
        val key = deriveInviteKey(inviteSecret, optionalPin)
        val aad = acceptAad(lookupId)
        val plaintext = gson.toJson(cleanPayload).toByteArray(Charsets.UTF_8)
        return try {
            b64Encode(RatchetPrimitives.aeadEncrypt(key, plaintext, aad))
        } finally {
            key.wipe()
            plaintext.wipe()
        }
    }

    fun openAcceptPayload(
        lookupId: String,
        inviteSecret: ByteArray,
        optionalPin: String,
        sealedAcceptBlob: String
    ): AcceptPayload {
        if (!LOOKUP_ID_REGEX.matches(lookupId)) {
            throw SecurityVerificationException("Invalid invite lookupId")
        }
        if (inviteSecret.size != INVITE_SECRET_BYTES) {
            throw SecurityVerificationException("Invalid invite secret length")
        }
        val ciphertext = try {
            b64Decode(sealedAcceptBlob.trim())
        } catch (e: Exception) {
            throw SecurityVerificationException("Malformed sealed accept blob", e)
        }
        val key = try {
            deriveInviteKey(inviteSecret, optionalPin)
        } catch (e: IllegalArgumentException) {
            throw SecurityVerificationException(e.message ?: "Invalid PIN format", e)
        }
        val aad = acceptAad(lookupId)
        var plaintext: ByteArray? = null
        return try {
            plaintext = RatchetPrimitives.aeadDecrypt(key, ciphertext, aad)
            val parsed = gson.fromJson(String(plaintext, Charsets.UTF_8), AcceptPayload::class.java)
                ?: throw SecurityVerificationException("Empty accept payload")
            if (!RatchetPrimitives.verifyIdentityBundle(parsed.bundle)) {
                throw SecurityVerificationException("Accept identity bundle signature verification failed")
            }
            decodeCanonicalB64(parsed.mlKemCiphertextB64, ML_KEM_768_CIPHERTEXT_BYTES, "ML-KEM-768 ciphertext")
            parsed.copy(displayName = sanitizeDisplayName(parsed.displayName))
        } catch (e: SecurityVerificationException) {
            throw e
        } catch (e: Exception) {
            throw SecurityVerificationException("Failed to decode accept payload", e)
        } finally {
            key.wipe()
            plaintext?.wipe()
        }
    }

    // ------------------------------------------------------------------
    // Hybrid Post-Quantum Root Key Derivation (X25519 + ML-KEM-768)
    // ------------------------------------------------------------------
    fun deriveHybridRootKey(
        x25519DhSecret: ByteArray,
        mlKemSharedSecret: ByteArray,
        myEd25519Pub: ByteArray,
        peerEd25519Pub: ByteArray
    ): ByteArray {
        require(x25519DhSecret.size == RatchetPrimitives.KEY_LENGTH_BYTES) {
            "X25519 DH secret must be 32 bytes"
        }
        require(mlKemSharedSecret.size == ML_KEM_768_SHARED_SECRET_BYTES) {
            "ML-KEM-768 shared secret must be 32 bytes"
        }
        require(myEd25519Pub.size == RatchetPrimitives.KEY_LENGTH_BYTES && peerEd25519Pub.size == RatchetPrimitives.KEY_LENGTH_BYTES) {
            "Ed25519 public keys must be 32 bytes"
        }

        val ikm = ByteArray(x25519DhSecret.size + mlKemSharedSecret.size)
        System.arraycopy(x25519DhSecret, 0, ikm, 0, x25519DhSecret.size)
        System.arraycopy(mlKemSharedSecret, 0, ikm, x25519DhSecret.size, mlKemSharedSecret.size)

        val (first, second) = if (compareUnsigned(myEd25519Pub, peerEd25519Pub) <= 0) {
            myEd25519Pub to peerEd25519Pub
        } else {
            peerEd25519Pub to myEd25519Pub
        }
        val combinedEd = ByteArray(first.size + second.size)
        System.arraycopy(first, 0, combinedEd, 0, first.size)
        System.arraycopy(second, 0, combinedEd, first.size, second.size)
        val salt = sha256(combinedEd)

        return try {
            hkdfSha256(
                ikm = ikm,
                salt = salt,
                info = INFO_HYBRID_ROOT_KEY,
                outputLength = 32
            )
        } finally {
            ikm.wipe()
            combinedEd.wipe()
            salt.wipe()
        }
    }

    // ------------------------------------------------------------------
    // 4-Emoji Short Auth String (symmetric across both devices)
    // ------------------------------------------------------------------
    fun computeFourEmojis(
        myUserId: String,
        myX25519Pub: ByteArray,
        myEd25519Pub: ByteArray,
        peerUserId: String,
        peerX25519Pub: ByteArray,
        peerEd25519Pub: ByteArray
    ): String {
        val partyA = hashPartyIdentity(myUserId, myX25519Pub, myEd25519Pub)
        val partyB = hashPartyIdentity(peerUserId, peerX25519Pub, peerEd25519Pub)
        val (first, second) = if (compareUnsigned(partyA, partyB) <= 0) partyA to partyB else partyB to partyA

        val material = ByteArray(SAS_DOMAIN_PREFIX.size + first.size + second.size)
        System.arraycopy(SAS_DOMAIN_PREFIX, 0, material, 0, SAS_DOMAIN_PREFIX.size)
        System.arraycopy(first, 0, material, SAS_DOMAIN_PREFIX.size, first.size)
        System.arraycopy(second, 0, material, SAS_DOMAIN_PREFIX.size + first.size, second.size)

        val digest = sha256(material)
        val i0 = digest[0].toInt() and 0x3F
        val i1 = digest[1].toInt() and 0x3F
        val i2 = digest[2].toInt() and 0x3F
        val i3 = digest[3].toInt() and 0x3F
        return "${SAS_EMOJIS[i0]} ${SAS_EMOJIS[i1]} ${SAS_EMOJIS[i2]} ${SAS_EMOJIS[i3]}"
    }

    private fun hashPartyIdentity(userId: String, xPub: ByteArray, edPub: ByteArray): ByteArray {
        require(xPub.size == RatchetPrimitives.KEY_LENGTH_BYTES && edPub.size == RatchetPrimitives.KEY_LENGTH_BYTES) {
            "Identity keys must be 32 bytes"
        }
        val idBytes = userId.toByteArray(Charsets.UTF_8)
        val idLen = idBytes.size
        val material = ByteArray(4 + idLen + xPub.size + edPub.size)
        material[0] = ((idLen ushr 24) and 0xFF).toByte()
        material[1] = ((idLen ushr 16) and 0xFF).toByte()
        material[2] = ((idLen ushr 8) and 0xFF).toByte()
        material[3] = (idLen and 0xFF).toByte()
        System.arraycopy(idBytes, 0, material, 4, idLen)
        System.arraycopy(xPub, 0, material, 4 + idLen, xPub.size)
        System.arraycopy(edPub, 0, material, 4 + idLen + xPub.size, edPub.size)
        return sha256(material)
    }

    private fun inviteAad(lookupId: String, expiresAtMs: Long): ByteArray =
        "INVITE|$lookupId|$expiresAtMs".toByteArray(Charsets.UTF_8)

    private fun acceptAad(lookupId: String): ByteArray =
        "ACCEPT|$lookupId".toByteArray(Charsets.UTF_8)

    private fun decodeCanonicalB64(b64: String, expectedBytes: Int, label: String): ByteArray {
        val decoded = try {
            b64Decode(b64)
        } catch (e: Exception) {
            throw SecurityVerificationException("Malformed Base64 for $label", e)
        }
        if (decoded.size != expectedBytes || b64Encode(decoded) != b64) {
            decoded.wipe()
            throw SecurityVerificationException("Invalid $label encoding or length")
        }
        return decoded
    }
}
