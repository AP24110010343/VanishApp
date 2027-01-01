package com.example.vanish

/**
 * Professional Contact Entity.
 * 
 * AUDIT FIX: Added forcePrivacy and publicKey (E2EE Directory) to allow global chat obfuscation
 * and secure key exchange via Oracle Server.
 */
data class Contact(
    val name: String,
    val id: String,
    val symbolId: Int,
    val maxMessages: Int = 0,
    val vanishRate: Int = 0,
    val hideInRecents: Boolean = false,
    val hideEverywhere: Boolean = false,
    val passkey: String? = null,
    val salt: String? = null,
    val privacyStyle: Int = 0, // cover for new messages: one of the COVER values
    val forcePrivacy: Boolean = false, // Global toggle for chat privacy
    var isCalling: Boolean = false,
    val isPinned: Boolean = false, // For Vital filter
    val isUnknown: Boolean = false, // For Unknown filter
    val biometricLock: Boolean = false, // Individual biometric lock per chat
    val publicKey: String? = null, // ADDED: For E2EE key lookup via Oracle Server
    val lastInteractionTime: Long = 0L, // NEW: For WhatsApp-style sorting
    val isRenamedByUser: Boolean = false, // If true, incoming profile name updates never overwrite it
    val understandsSignals: Boolean = false, // Their app knows receipts and typing signals
    val notificationsOff: Boolean = false // Contacts saved by older versions don't have it, which reads as false
) {
    companion object {
        /** Values of [privacyStyle] and [Message.coverStyle]. */
        const val COVER_BLUR = 0
        const val COVER_WORD = 1
    }
}
