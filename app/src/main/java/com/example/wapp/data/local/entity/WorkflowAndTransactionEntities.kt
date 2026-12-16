package com.example.wapp.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.wapp.StepType
import com.example.wapp.TransactionStatus
import com.example.wapp.data.local.SyncState

@Entity(
    tableName = "workflows",
    indices = [
        Index(value = ["businessId"]),
        Index(value = ["isSystemDefault"]),
        Index(value = ["syncState"])
    ]
)
data class WorkflowEntity(
    @PrimaryKey val id: String,
    val businessId: String = "local",
    val name: String,
    val ussdCode: String = "*171#",
    val stepsString: String,
    val simSlot: Int = 0,
    val isStepByStep: Boolean = true,
    val isSystemDefault: Boolean = false,
    val transactionType: String = "CUSTOM",
    val expectedPromptRulesJson: String = "",
    val version: Long = 1L,
    val syncState: SyncState = SyncState.LOCAL_ONLY,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "transactions",
    indices = [
        Index(value = ["businessId"]),
        Index(value = ["status"]),
        Index(value = ["timestampMillis"]),
        Index(value = ["type", "number", "amountPesewas", "timestampMillis"]),
        Index(value = ["syncState"])
    ]
)
data class TransactionEntity(
    @PrimaryKey val id: String,
    val businessId: String = "local",
    val operatorUid: String = "local",
    val type: String,
    val number: String,
    val amountPesewas: Long,
    val reference: String = "",
    val simSlot: Int = 0,
    val network: String = "MTN Ghana",
    val description: String,
    val status: TransactionStatus,
    val responseText: String = "",
    val syncState: SyncState = SyncState.LOCAL_ONLY,
    val timestampMillis: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "transaction_responses",
    foreignKeys = [
        ForeignKey(
            entity = TransactionEntity::class,
            parentColumns = ["id"],
            childColumns = ["transactionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["transactionId"]),
        Index(value = ["timestampMillis"])
    ]
)
data class TransactionResponseEntity(
    @PrimaryKey val id: String,
    val transactionId: String,
    val stepIndex: Int,
    val stepType: StepType,
    val promptText: String,
    // Never stores PIN or manual secret values (null for PIN/MANUAL steps)
    val selectionSent: String? = null,
    val timestampMillis: Long = System.currentTimeMillis()
)
