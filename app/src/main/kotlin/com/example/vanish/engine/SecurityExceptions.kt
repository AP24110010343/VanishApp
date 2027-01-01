package com.example.vanish.engine

import java.util.Base64

/**
 * Typed exceptions for Vanish Engine v2 security enforcement.
 * Every failure mode is explicit so callers never silently swallow attacks.
 */
sealed class VanishSecurityException(message: String, cause: Throwable? = null) :
    SecurityException(message, cause)

class SecurityVerificationException(message: String, cause: Throwable? = null) :
    VanishSecurityException(message, cause)

class IdentityKeyChangedException(
    val peerId: String,
    val expectedEd25519PubB64: String,
    val receivedEd25519PubB64: String
) : VanishSecurityException(
    "Identity key changed for $peerId — refusing automatic trust to prevent MITM"
)

class ReplayDetectedException(val detail: String) :
    VanishSecurityException("Replay detected: $detail")

class MessageStaleException(val timestampMs: Long) :
    VanishSecurityException("Message timestamp outside allowed window: $timestampMs")

class RatchetLimitException(message: String) :
    VanishSecurityException(message)

/** The message is genuine but could not be saved on this phone. It must be delivered again. */
class MessageStorageException(cause: Throwable) : Exception("Message could not be stored", cause)

class LightTouchException(message: String) :
    VanishSecurityException(message)

enum class TrustState {
    /** Key learned on first contact (no out-of-band check yet). */
    UNVERIFIED_TOFU,

    /** Verified by scanning friend's signed QR code. */
    QR_VERIFIED,

    /** Verified physically face-to-face via Light Touch optical handshake. */
    LIGHT_TOUCH_VERIFIED,

    /** Peer presented a DIFFERENT identity key than pinned — user MUST confirm. */
    KEY_CHANGED
}

enum class AlertSeverity {
    INFO,
    WARNING,
    CRITICAL
}

enum class AlertType {
    KEY_CHANGED,
    REPLAY_REJECTED,
    TAMPER_REJECTED,
    SIGNATURE_INVALID,
    STALE_MESSAGE_REJECTED,
    RATCHET_LIMIT_HIT,
    DELETE_UNAUTHORIZED,
    LIGHT_TOUCH_MITM_DETECTED,
    LIGHT_TOUCH_SLIPPED
}

data class SecurityAlert(
    val id: String = java.util.UUID.randomUUID().toString().take(8),
    val type: AlertType,
    val severity: AlertSeverity,
    val peerId: String?,
    val message: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val candidateBundle: IdentityBundle? = null
)

/**
 * Self-signed identity bundle proving ownership of both the X25519 key-agreement key
 * and the Ed25519 signing key. Prevents a malicious relay server from swapping X25519 keys.
 */
data class IdentityBundle(
    val userId: String,
    val x25519PublicKeyB64: String,
    val ed25519PublicKeyB64: String,
    val ratchetPublicKeyB64: String,
    val timestampMs: Long,
    val signatureB64: String,
    val version: Int = 2
) {
    fun canonicalSigningPayload(): ByteArray {
        val text = "VANISH-IDENTITY-V2|$userId|$x25519PublicKeyB64|$ed25519PublicKeyB64|$ratchetPublicKeyB64|$timestampMs"
        return text.toByteArray(Charsets.UTF_8)
    }

    fun x25519PublicKeyBytes(): ByteArray = Base64.getDecoder().decode(x25519PublicKeyB64)
    fun ed25519PublicKeyBytes(): ByteArray = Base64.getDecoder().decode(ed25519PublicKeyB64)
    fun ratchetPublicKeyBytes(): ByteArray = Base64.getDecoder().decode(ratchetPublicKeyB64)
    fun signatureBytes(): ByteArray = Base64.getDecoder().decode(signatureB64)
}
