package com.example.vanish

import androidx.room.*
import com.example.vanish.engine.Receipt
import kotlinx.coroutines.flow.Flow

/**
 * Professional-Grade Message DAO.
 * Implements forensic safety by managing ciphertext persistence and automatic data vanishing.
 */
@Dao
interface MessageDao {
    @Query("SELECT * FROM messages WHERE friendId = :friendId ORDER BY creationTime ASC, rowid ASC")
    fun getMessagesForFriend(friendId: String): Flow<List<Message>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: Message)

    /**
     * Keeps only the [keep] most recently stored messages of one chat.
     * Ordered by arrival (rowid), not by the sender's clock: a peer whose clock runs slow
     * must not have their new messages deleted the moment they arrive.
     */
    @Query("DELETE FROM messages WHERE friendId = :friendId AND rowid NOT IN (SELECT rowid FROM messages WHERE friendId = :friendId ORDER BY rowid DESC LIMIT :keep)")
    suspend fun deleteAllButNewest(friendId: String, keep: Int)

    /** Stores a message and applies the chat's limit in one step. A [maxMessages] of 0 means no limit. */
    @Transaction
    suspend fun insertWithLimit(message: Message, maxMessages: Int) {
        insertMessage(message)
        if (maxMessages > 0) deleteAllButNewest(message.friendId, maxMessages)
    }

    /** A sender picks its own message IDs, so an incoming message may never replace a stored one. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfNew(message: Message)

    @Transaction
    suspend fun insertIncoming(message: Message, maxMessages: Int) {
        insertIfNew(message)
        if (maxMessages > 0) deleteAllButNewest(message.friendId, maxMessages)
    }

    /** Saves a message together with its packet, so neither can exist without the other. */
    @Transaction
    suspend fun insertOutgoing(entry: OutboxEntry, bubble: Message?, maxMessages: Int) {
        insertOutbox(entry)
        if (bubble != null) insertWithLimit(bubble, maxMessages)
    }

    @Query("DELETE FROM messages WHERE messageId = :messageId")
    suspend fun deleteMessageRow(messageId: String)

    /** Deletes a message, and stops it from being sent if it is still waiting. */
    @Transaction
    suspend fun deleteMessage(messageId: String) {
        deleteMessageRow(messageId)
        deleteOutbox(messageId)
    }

    /** A contact may only delete messages they sent themselves. */
    @Query("DELETE FROM messages WHERE messageId = :messageId AND friendId = :senderId AND fromMe = 0")
    suspend fun deleteReceived(messageId: String, senderId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOutbox(entry: OutboxEntry)

    @Query("SELECT messageId FROM outbox WHERE friendId = :friendId ORDER BY createdAt ASC, rowid ASC")
    suspend fun outboxIds(friendId: String): List<String>

    @Query("SELECT messageId FROM outbox WHERE friendId = :friendId")
    fun observeOutboxIds(friendId: String): Flow<List<String>>

    @Query("SELECT * FROM outbox WHERE messageId = :messageId")
    suspend fun outboxEntry(messageId: String): OutboxEntry?

    @Query("SELECT DISTINCT friendId FROM outbox")
    suspend fun friendsWithOutbox(): List<String>

    @Query("DELETE FROM outbox WHERE messageId = :messageId")
    suspend fun deleteOutbox(messageId: String)

    /** The relay took the message. [delivered] means the other phone confirmed it right away. */
    @Transaction
    suspend fun confirmSent(messageId: String, delivered: Boolean, now: Long) {
        if (delivered) markDelivered(messageId, now, now)
        deleteOutbox(messageId)
    }

    // The other phone's clock may be wrong: a time is never before the message was written, nor in the future.
    @Query("UPDATE messages SET deliveredAt = MAX(creationTime, MIN(:time, :now)) WHERE messageId = :messageId AND fromMe = 1 AND deliveredAt IS NULL")
    suspend fun markDelivered(messageId: String, time: Long, now: Long)

    @Query("UPDATE messages SET readAt = MAX(creationTime, COALESCE(deliveredAt, 0), MIN(:time, :now)) WHERE messageId = :messageId AND fromMe = 1 AND readAt IS NULL")
    suspend fun markReadByFriend(messageId: String, time: Long, now: Long)

    @Query("SELECT COUNT(*) FROM messages WHERE messageId = :messageId AND friendId = :friendId AND fromMe = 1")
    suspend fun isSentTo(messageId: String, friendId: String): Int

    /** Applies receipts from [friendId], who can only report on messages that were sent to them. */
    @Transaction
    suspend fun applyReceipts(friendId: String, receipts: List<Receipt>, now: Long) {
        for (receipt in receipts) {
            if (isSentTo(receipt.messageId, friendId) == 0) continue
            markDelivered(receipt.messageId, receipt.deliveredAt, now)
            receipt.readAt?.let { markReadByFriend(receipt.messageId, it, now) }
        }
    }

    /** Marks everything received in this chat as read. Returns how many messages were new. */
    @Query("UPDATE messages SET readAt = :now WHERE friendId = :friendId AND fromMe = 0 AND readAt IS NULL")
    suspend fun markRead(friendId: String, now: Long): Int

    @Query("SELECT friendId, creationTime FROM messages WHERE fromMe = 0 AND readAt IS NULL")
    fun observeUnread(): Flow<List<UnreadMessage>>

    @Query("SELECT * FROM messages WHERE friendId = :friendId AND fromMe = 0 AND readAt IS NULL ORDER BY rowid DESC LIMIT :limit")
    suspend fun newestUnread(friendId: String, limit: Int): List<Message>

    @Query("SELECT messageId, creationTime, readAt FROM messages WHERE friendId = :friendId AND fromMe = 0 AND receiptState < CASE WHEN readAt IS NULL THEN 1 ELSE 2 END ORDER BY rowid ASC LIMIT :limit")
    suspend fun owedReceipts(friendId: String, limit: Int): List<OwedReceipt>

    @Query("SELECT DISTINCT friendId FROM messages WHERE fromMe = 0 AND receiptState < CASE WHEN readAt IS NULL THEN 1 ELSE 2 END")
    suspend fun friendsOwedReceipts(): List<String>

    @Query("UPDATE messages SET receiptState = :state WHERE messageId IN (:messageIds) AND fromMe = 0")
    suspend fun setReceiptState(messageIds: List<String>, state: Int)

    /** Saves a receipt packet and what it reports in one step, so nothing is lost or sent twice. */
    @Transaction
    suspend fun insertReceiptPacket(entry: OutboxEntry, receipts: List<OwedReceipt>) {
        insertOutbox(entry)
        val (read, delivered) = receipts.partition { it.readAt != null }
        setReceiptState(read.map { it.messageId }, Message.RECEIPT_DONE)
        setReceiptState(delivered.map { it.messageId }, Message.RECEIPT_DELIVERED)
    }

    @Query("DELETE FROM outbox WHERE friendId = :friendId")
    suspend fun deleteOutboxForFriend(friendId: String)

    @Query("DELETE FROM outbox WHERE createdAt < :cutoff")
    suspend fun deleteOldOutbox(cutoff: Long)

    /** Applies one chat's vanish timer. */
    @Query("DELETE FROM messages WHERE friendId = :friendId AND creationTime <= :cutoff")
    suspend fun deleteExpired(friendId: String, cutoff: Long)

    @Query("DELETE FROM messages WHERE friendId = :friendId")
    suspend fun deleteMessageRowsForFriend(friendId: String)

    @Transaction
    suspend fun deleteMessagesForFriend(friendId: String) {
        deleteMessageRowsForFriend(friendId)
        deleteOutboxForFriend(friendId)
    }

    /**
     * Professional Pillar: The "Vanish" wipe.
     * Automatically deletes messages older than the specified expiry time.
     */
    @Query("DELETE FROM messages WHERE creationTime < :expiryTime")
    suspend fun autoDeleteOldMessages(expiryTime: Long)

    @Query("SELECT COUNT(*) FROM messages WHERE friendId = :friendId")
    suspend fun getMessageCount(friendId: String): Int
}
