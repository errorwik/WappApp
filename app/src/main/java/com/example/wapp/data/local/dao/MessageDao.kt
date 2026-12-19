package com.example.wapp.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.example.wapp.data.local.entity.AgentConnectionEntity
import com.example.wapp.data.local.entity.ConversationEntity
import com.example.wapp.data.local.entity.MessageEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface MessageDao {

    // --- Conversations ---

    @Query("SELECT * FROM conversations ORDER BY pinned DESC, lastMessageAtMillis DESC, title ASC")
    fun observeConversations(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :conversationId LIMIT 1")
    fun observeConversationById(conversationId: String): Flow<ConversationEntity?>

    @Query("SELECT * FROM conversations WHERE id = :conversationId LIMIT 1")
    suspend fun getConversationById(conversationId: String): ConversationEntity?

    @Query("SELECT * FROM conversations WHERE kind = 'DIRECT'")
    suspend fun getDirectConversationsOnce(): List<ConversationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConversation(conversation: ConversationEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConversations(conversations: List<ConversationEntity>)

    @Query(
        "UPDATE conversations SET lastSenderUid = :senderUid, lastMessagePreview = :preview, " +
            "lastMessageAtMillis = :sentAtMillis, updatedAtMillis = :updatedAt WHERE id = :conversationId"
    )
    suspend fun updateConversationPreview(
        conversationId: String,
        senderUid: String,
        preview: String,
        sentAtMillis: Long,
        updatedAt: Long
    )

    @Query("UPDATE conversations SET unreadCount = :unreadCount, updatedAtMillis = :updatedAt WHERE id = :conversationId")
    suspend fun updateConversationUnreadCount(
        conversationId: String,
        unreadCount: Int,
        updatedAt: Long
    )

    @Query("UPDATE conversations SET status = :status, blockedByUid = :blockedByUid, updatedAtMillis = :updatedAt WHERE requestId = :requestId")
    suspend fun updateDirectConversationStatus(
        requestId: String,
        status: String,
        blockedByUid: String,
        updatedAt: Long
    )

    @Query("SELECT COALESCE(SUM(unreadCount), 0) FROM conversations")
    fun observeTotalUnreadCount(): Flow<Int>

    @Query("DELETE FROM conversations WHERE id = :conversationId")
    suspend fun deleteConversation(conversationId: String)

    // --- Messages ---

    @Query(
        "SELECT * FROM (" +
            "SELECT * FROM messages WHERE conversationId = :conversationId " +
            "ORDER BY clientSentAtMillis DESC LIMIT :limit" +
            ") ORDER BY clientSentAtMillis ASC"
    )
    fun observeMessages(conversationId: String, limit: Int): Flow<List<MessageEntity>>

    @Query(
        "SELECT * FROM messages WHERE conversationId = :conversationId " +
            "ORDER BY clientSentAtMillis ASC"
    )
    suspend fun getMessagesOnce(conversationId: String): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE id = :messageId LIMIT 1")
    suspend fun getMessageById(messageId: String): MessageEntity?

    @Query("SELECT COUNT(*) FROM messages WHERE conversationId = :conversationId")
    suspend fun countMessages(conversationId: String): Int

    @Query(
        "SELECT COUNT(*) FROM messages WHERE conversationId = :conversationId " +
            "AND senderUid != :currentUid AND isRead = 0"
    )
    suspend fun countUnreadInConversation(conversationId: String, currentUid: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessage(message: MessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessages(messages: List<MessageEntity>)

    @Query("UPDATE messages SET syncState = :syncState, updatedAtMillis = :updatedAt WHERE id = :messageId")
    suspend fun updateMessageSyncState(messageId: String, syncState: String, updatedAt: Long)

    @Query("UPDATE messages SET isRead = 1, updatedAtMillis = :updatedAt WHERE conversationId = :conversationId AND isRead = 0")
    suspend fun markConversationMessagesRead(conversationId: String, updatedAt: Long)

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId AND senderUid != :currentUid AND isRead = 0")
    suspend fun getUnreadIncomingMessages(conversationId: String, currentUid: String): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE syncState = 'WAITING' ORDER BY clientSentAtMillis ASC LIMIT :limit")
    suspend fun getPendingMessages(limit: Int = 50): List<MessageEntity>

    @Query("DELETE FROM messages WHERE conversationId = :conversationId")
    suspend fun deleteMessagesForConversation(conversationId: String)

    @Query("DELETE FROM messages WHERE id = :messageId")
    suspend fun deleteMessageById(messageId: String)

    // --- Agent Connections ---

    @Query("SELECT * FROM agent_connections ORDER BY CASE status WHEN 'PENDING' THEN 0 WHEN 'ACCEPTED' THEN 1 WHEN 'BLOCKED' THEN 2 ELSE 3 END, updatedAtMillis DESC")
    fun observeConnections(): Flow<List<AgentConnectionEntity>>

    @Query("SELECT * FROM agent_connections WHERE requestId = :requestId LIMIT 1")
    suspend fun getConnectionById(requestId: String): AgentConnectionEntity?

    @Query("SELECT COUNT(*) FROM agent_connections WHERE status = 'PENDING' AND incoming = 1")
    fun observePendingIncomingRequestCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConnection(connection: AgentConnectionEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConnections(connections: List<AgentConnectionEntity>)

    @Query("DELETE FROM agent_connections WHERE requestId = :requestId")
    suspend fun deleteConnection(requestId: String)
}
