package com.example.vanish

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Ignore
import androidx.room.PrimaryKey

/**
 * Professional Encrypted Message Entity.
 * AUDIT FIX: Optimized to prevent expensive AES-256 decryption on every scroll.
 */
@Entity(tableName = "messages")
data class Message(
    @PrimaryKey val messageId: String,
    val text: String, // Stored as AEAD ciphertext (if fromMe) or exactly as received (if incoming)
    val fromMe: Boolean,
    val creationTime: Long = System.currentTimeMillis(),
    val friendId: String,
    val isBlurred: Boolean? = false,
    val senderPublicKey: String? = null,
    val isEncrypted: Boolean = false, // Explicitly track if incoming text is E2EE ciphertext
    /** When a sent message reached the other phone. */
    val deliveredAt: Long? = null,
    /** When the other person read a sent message, or when we read a received one. */
    val readAt: Long? = null,
    /** What the sender of a received message has been told: one of the RECEIPT values. */
    @ColumnInfo(defaultValue = "2") val receiptState: Int = RECEIPT_DONE,
    /** How this message is covered if [isBlurred]: one of the COVER values of [Contact]. Never changes later. */
    @ColumnInfo(defaultValue = "0") val coverStyle: Int = Contact.COVER_BLUR
) {
    // Non-persistent optimization field moved out of constructor to satisfy Room/KSP requirements
    @Ignore
    var decryptedCache: String? = null

    /** Not confirmed by the relay yet. Filled in from the outbox when the chat is shown. */
    @Ignore
    var isWaiting: Boolean = false

    /** This message without the parts that only the delivery status changes. */
    fun content() = copy(deliveredAt = null, readAt = null, receiptState = RECEIPT_DONE)

    companion object {
        const val RECEIPT_NONE = 0
        const val RECEIPT_DELIVERED = 1
        /** Told that it was read, or the sender's app is too old to understand receipts. */
        const val RECEIPT_DONE = 2
    }
}

/** A receipt that still has to be sent. */
data class OwedReceipt(val messageId: String, val creationTime: Long, val readAt: Long?)
