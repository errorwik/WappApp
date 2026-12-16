package com.example.wapp.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.wapp.data.local.SyncState

@Entity(tableName = "users")
data class UserEntity(
    @PrimaryKey val uid: String,
    val email: String,
    val fullName: String,
    val emailVerified: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "businesses",
    indices = [Index(value = ["ownerUid"])]
)
data class BusinessEntity(
    @PrimaryKey val id: String,
    val name: String,
    val ownerUid: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "memberships",
    indices = [
        Index(value = ["businessId"]),
        Index(value = ["uid"]),
        Index(value = ["businessId", "uid"], unique = true)
    ]
)
data class MembershipEntity(
    @PrimaryKey val id: String,
    val businessId: String,
    val uid: String,
    val role: String,
    val permissionsJson: String = "{}",
    val active: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "contacts",
    indices = [
        Index(value = ["businessId"]),
        Index(value = ["phone"]),
        Index(value = ["syncState"])
    ]
)
data class ContactEntity(
    @PrimaryKey val id: String,
    val businessId: String = "local",
    val name: String,
    val phone: String,
    val description: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val syncState: SyncState = SyncState.LOCAL_ONLY
)

@Entity(
    tableName = "transaction_limits",
    indices = [
        Index(value = ["businessId"]),
        Index(value = ["businessId", "transactionType"], unique = true),
        Index(value = ["syncState"])
    ]
)
data class TransactionLimitEntity(
    @PrimaryKey val id: String,
    val businessId: String = "local",
    val transactionType: String,
    val perTransactionMaxPesewas: Long = 0L,
    val dailyMaxPesewas: Long = 0L,
    val weeklyMaxPesewas: Long = 0L,
    val monthlyMaxPesewas: Long = 0L,
    val enforcementMode: String = "WARN",
    val updatedAt: Long = System.currentTimeMillis(),
    val syncState: SyncState = SyncState.LOCAL_ONLY
)

@Entity(
    tableName = "app_settings",
    indices = [Index(value = ["businessId"])]
)
data class AppSettingsEntity(
    @PrimaryKey val id: String = "local",
    val businessId: String = "local",
    val alertMode: String = "vibration",
    val defaultSimSlot: Int = 0,
    val inactivityTimeoutMinutes: Int = 5,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "audit_logs",
    indices = [
        Index(value = ["businessId"]),
        Index(value = ["timestampMillis"]),
        Index(value = ["syncState"])
    ]
)
data class AuditLogEntity(
    @PrimaryKey val id: String,
    val businessId: String = "local",
    val actorUid: String = "local",
    val action: String,
    val targetType: String,
    val targetId: String,
    val previousValue: String = "",
    val newValue: String = "",
    val note: String = "",
    val timestampMillis: Long = System.currentTimeMillis(),
    val syncState: SyncState = SyncState.LOCAL_ONLY
)

@Entity(
    tableName = "backup_records",
    indices = [
        Index(value = ["businessId"]),
        Index(value = ["timestampMillis"])
    ]
)
data class BackupRecordEntity(
    @PrimaryKey val id: String,
    val businessId: String = "local",
    val type: String,
    val status: String,
    val recordCount: Int = 0,
    val timestampMillis: Long = System.currentTimeMillis(),
    val notes: String = ""
)
