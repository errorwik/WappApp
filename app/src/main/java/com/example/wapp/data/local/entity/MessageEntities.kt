package com.example.wapp.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

object MessageKinds {
    const val SELF = "SELF"
    const val DIRECT = "DIRECT"
}

object MessageTypes {
    const val TEXT = "TEXT"
    const val RECEIPT = "RECEIPT"
}

object MessageSyncStates {
    const val WAITING = "WAITING"
    const val SYNCED = "SYNCED"
    const val FAILED = "FAILED"
}

object ConnectionStatuses {
    const val PENDING = "PENDING"
    const val ACCEPTED = "ACCEPTED"
    const val DECLINED = "DECLINED"
    const val BLOCKED = "BLOCKED"
}

object ConversationStatuses {
    const val ACTIVE = "ACTIVE"
    const val BLOCKED = "BLOCKED"
}

@Entity(
    tableName = "agent_connections",
    indices = [
        Index(value = ["peerUid"]),
        Index(value = ["status"])
    ]
)
data class AgentConnectionEntity(
    @PrimaryKey val requestId: String,
    val fromUid: String,
    val toUid: String,
    val peerUid: String,
    val peerName: String,
    val peerCode: String = "",
    val status: String,
    val blockedByUid: String = "",
    val incoming: Boolean = false,
    val updatedAtMillis: Long = System.currentTimeMillis(),
    val syncState: String = MessageSyncStates.SYNCED
)

@Entity(
    tableName = "conversations",
    indices = [
        Index(value = ["kind"]),
        Index(value = ["pinned"]),
        Index(value = ["lastMessageAtMillis"])
    ]
)
data class ConversationEntity(
    @PrimaryKey val id: String,
    val kind: String,
    val requestId: String = "",
    val peerUid: String = "",
    val title: String,
    val subtitle: String = "",
    val peerCode: String = "",
    val lastSenderUid: String = "",
    val lastMessagePreview: String = "",
    val lastMessageAtMillis: Long = 0L,
    val unreadCount: Int = 0,
    val pinned: Boolean = false,
    val status: String = ConversationStatuses.ACTIVE,
    val blockedByUid: String = "",
    val updatedAtMillis: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "messages",
    indices = [
        Index(value = ["conversationId"]),
        Index(value = ["conversationId", "clientSentAtMillis"]),
        Index(value = ["syncState"])
    ]
)
data class MessageEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val senderUid: String,
    val messageType: String = MessageTypes.TEXT,
    val body: String,
    val receiptTxId: String = "",
    val receiptType: String = "",
    val receiptNumber: String = "",
    val receiptAmountPesewas: Long = 0L,
    val receiptStatus: String = "",
    val receiptReference: String = "",
    val clientSentAtMillis: Long,
    val isRead: Boolean = false,
    val readByPeer: Boolean = false,
    val syncState: String = MessageSyncStates.WAITING,
    val createdAtMillis: Long = clientSentAtMillis,
    val updatedAtMillis: Long = clientSentAtMillis
)
