package com.example.wapp.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.example.wapp.TransactionStatus
import com.example.wapp.data.local.SyncState
import com.example.wapp.data.local.entity.AppSettingsEntity
import com.example.wapp.data.local.entity.AuditLogEntity
import com.example.wapp.data.local.entity.BackupRecordEntity
import com.example.wapp.data.local.entity.BusinessEntity
import com.example.wapp.data.local.entity.ContactEntity
import com.example.wapp.data.local.entity.MembershipEntity
import com.example.wapp.data.local.entity.TransactionEntity
import com.example.wapp.data.local.entity.TransactionLimitEntity
import com.example.wapp.data.local.entity.TransactionResponseEntity
import com.example.wapp.data.local.entity.UserEntity
import com.example.wapp.data.local.entity.WorkflowEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface WorkflowDao {
    @Query("SELECT * FROM workflows WHERE isSystemDefault = 0 ORDER BY updatedAt DESC")
    fun observeCustomWorkflows(): Flow<List<WorkflowEntity>>

    @Query("SELECT * FROM workflows WHERE isSystemDefault = 1 ORDER BY name ASC")
    fun observeDefaultWorkflows(): Flow<List<WorkflowEntity>>

    @Query("SELECT * FROM workflows WHERE isSystemDefault = 0 ORDER BY updatedAt DESC")
    suspend fun getCustomWorkflowsOnce(): List<WorkflowEntity>

    @Query("SELECT * FROM workflows WHERE id = :id LIMIT 1")
    suspend fun getWorkflowById(id: String): WorkflowEntity?

    @Query("SELECT * FROM workflows WHERE transactionType = :transactionType AND isSystemDefault = 1 LIMIT 1")
    suspend fun getDefaultWorkflowByType(transactionType: String): WorkflowEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertWorkflow(workflow: WorkflowEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(workflows: List<WorkflowEntity>)

    @Update
    suspend fun updateWorkflow(workflow: WorkflowEntity)

    @Query("SELECT * FROM workflows ORDER BY updatedAt DESC")
    suspend fun getAllWorkflowsOnce(): List<WorkflowEntity>

    @Query("SELECT * FROM workflows WHERE syncState != 'SYNCED'")
    suspend fun getUnsyncedWorkflows(): List<WorkflowEntity>

    @Query("UPDATE workflows SET syncState = :syncState WHERE id = :id")
    suspend fun updateSyncState(id: String, syncState: SyncState)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertWorkflows(workflows: List<WorkflowEntity>)

    @Query("DELETE FROM workflows WHERE id = :id")
    suspend fun deleteWorkflowById(id: String)
}

@Dao
interface TransactionDao {
    @Query("SELECT * FROM transactions ORDER BY timestampMillis DESC")
    fun observeAllTransactions(): Flow<List<TransactionEntity>>

    @Query("SELECT * FROM transactions ORDER BY timestampMillis DESC")
    suspend fun getAllTransactionsOnce(): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE id = :id LIMIT 1")
    fun observeById(id: String): Flow<TransactionEntity?>

    @Query("SELECT * FROM transactions WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): TransactionEntity?

    @Query(
        """
        SELECT COUNT(*) FROM transactions
        WHERE type = :type
          AND number = :number
          AND amountPesewas = :amountPesewas
          AND timestampMillis >= :sinceMillis
        """
    )
    suspend fun countRecentDuplicates(
        type: String,
        number: String,
        amountPesewas: Long,
        sinceMillis: Long
    ): Int

    @Query(
        """
        SELECT * FROM transactions
        WHERE amountPesewas = :amountPesewas
          AND timestampMillis >= :sinceMillis
          AND status NOT IN ('FAILED', 'CANCELLED')
        ORDER BY timestampMillis DESC
        """
    )
    suspend fun getRecentNonFailedMatchingAmount(
        amountPesewas: Long,
        sinceMillis: Long
    ): List<TransactionEntity>

    @Query(
        """
        SELECT COALESCE(SUM(amountPesewas), 0) FROM transactions
        WHERE businessId = :businessId
          AND type = :type
          AND timestampMillis >= :sinceMillis
          AND status NOT IN ('FAILED', 'CANCELLED')
        """
    )
    suspend fun sumAmountForTypeSince(
        businessId: String,
        type: String,
        sinceMillis: Long
    ): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTransaction(transaction: TransactionEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(transactions: List<TransactionEntity>)

    @Query(
        """
        UPDATE transactions
        SET status = :status,
            responseText = COALESCE(:responseText, responseText),
            reference = CASE WHEN :reference != '' THEN :reference ELSE reference END,
            syncState = CASE WHEN syncState = 'SYNCED' THEN 'WAITING' ELSE syncState END,
            updatedAt = :updatedAt
        WHERE id = :id
        """
    )
    suspend fun updateStatus(
        id: String,
        status: TransactionStatus,
        responseText: String?,
        reference: String = "",
        updatedAt: Long = System.currentTimeMillis()
    )

    @Query(
        """
        UPDATE transactions
        SET status = 'UNKNOWN',
            responseText = CASE
                WHEN responseText = '' THEN :note
                ELSE responseText || '\n' || :note
            END,
            updatedAt = :updatedAt
        WHERE status IN ('PENDING', 'PROCESSING')
        """
    )
    suspend fun markInFlightAsUnknown(
        note: String = "App restarted mid-transaction. Verify status before retrying.",
        updatedAt: Long = System.currentTimeMillis()
    ): Int

    @Query("SELECT * FROM transactions WHERE businessId = :businessId ORDER BY timestampMillis DESC")
    suspend fun getTransactionsForBusinessOnce(businessId: String): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE (businessId = :businessId OR businessId = 'local') AND syncState != 'SYNCED'")
    suspend fun getUnsyncedTransactions(businessId: String): List<TransactionEntity>

    @Query("UPDATE transactions SET syncState = :syncState WHERE id = :id")
    suspend fun updateSyncState(id: String, syncState: SyncState)

    @Query("UPDATE transactions SET syncState = :syncState, businessId = :businessId WHERE id = :id")
    suspend fun markSyncedForBusiness(id: String, businessId: String, syncState: SyncState = SyncState.SYNCED)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTransactions(transactions: List<TransactionEntity>)

    @Query("DELETE FROM transactions")
    suspend fun deleteAll()
}

@Dao
interface TransactionResponseDao {
    @Query("SELECT * FROM transaction_responses WHERE transactionId = :transactionId ORDER BY stepIndex ASC, timestampMillis ASC")
    fun observeResponsesForTransaction(transactionId: String): Flow<List<TransactionResponseEntity>>

    @Query("SELECT * FROM transaction_responses WHERE transactionId = :transactionId ORDER BY stepIndex ASC, timestampMillis ASC")
    suspend fun getResponsesForTransaction(transactionId: String): List<TransactionResponseEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertResponse(response: TransactionResponseEntity)
}

@Dao
interface AppSettingsDao {
    @Query("SELECT * FROM app_settings WHERE id = 'local' LIMIT 1")
    fun observeLocalSettings(): Flow<AppSettingsEntity?>

    @Query("SELECT * FROM app_settings WHERE id = 'local' LIMIT 1")
    suspend fun getLocalSettings(): AppSettingsEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSettings(settings: AppSettingsEntity)
}

@Dao
interface UserDao {
    @Query("SELECT * FROM users WHERE uid = :uid LIMIT 1")
    suspend fun getUser(uid: String): UserEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertUser(user: UserEntity)

    @Query("DELETE FROM users")
    suspend fun clearAll()
}

@Dao
interface BusinessDao {
    @Query("SELECT * FROM businesses WHERE id = :id LIMIT 1")
    suspend fun getBusiness(id: String): BusinessEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBusiness(business: BusinessEntity)

    @Query("DELETE FROM businesses")
    suspend fun clearAll()
}

@Dao
interface MembershipDao {
    @Query("SELECT * FROM memberships WHERE uid = :uid ORDER BY updatedAt DESC")
    suspend fun getMembershipsForUser(uid: String): List<MembershipEntity>

    @Query("SELECT * FROM memberships WHERE businessId = :businessId AND uid = :uid LIMIT 1")
    suspend fun getMembership(businessId: String, uid: String): MembershipEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMembership(membership: MembershipEntity)

    @Query("DELETE FROM memberships WHERE businessId = :businessId AND uid = :uid")
    suspend fun deleteMembership(businessId: String, uid: String)

    @Query("DELETE FROM memberships")
    suspend fun clearAll()
}

@Dao
interface ContactDao {
    @Query("SELECT * FROM contacts WHERE businessId = :businessId ORDER BY name COLLATE NOCASE ASC, updatedAt DESC")
    fun observeContacts(businessId: String): Flow<List<ContactEntity>>

    @Query("SELECT * FROM contacts WHERE businessId = :businessId ORDER BY name COLLATE NOCASE ASC, updatedAt DESC")
    suspend fun getContactsOnce(businessId: String): List<ContactEntity>

    @Query("SELECT * FROM contacts WHERE id = :id LIMIT 1")
    suspend fun getContactById(id: String): ContactEntity?

    @Query("SELECT * FROM contacts WHERE businessId = :businessId AND phone = :phone LIMIT 1")
    suspend fun getContactByPhone(businessId: String, phone: String): ContactEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertContact(contact: ContactEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(contacts: List<ContactEntity>)

    @Query("DELETE FROM contacts WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("SELECT * FROM contacts WHERE (businessId = :businessId OR businessId = 'local') AND syncState != 'SYNCED'")
    suspend fun getUnsyncedContacts(businessId: String): List<ContactEntity>

    @Query("UPDATE contacts SET syncState = :syncState, businessId = :businessId WHERE id = :id")
    suspend fun markSyncedForBusiness(id: String, businessId: String, syncState: SyncState = SyncState.SYNCED)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertContacts(contacts: List<ContactEntity>)
}

@Dao
interface LimitDao {
    @Query("SELECT * FROM transaction_limits WHERE businessId = :businessId ORDER BY transactionType ASC")
    fun observeLimits(businessId: String): Flow<List<TransactionLimitEntity>>

    @Query("SELECT * FROM transaction_limits WHERE businessId = :businessId ORDER BY transactionType ASC")
    suspend fun getLimitsOnce(businessId: String): List<TransactionLimitEntity>

    @Query("SELECT * FROM transaction_limits WHERE businessId = :businessId AND transactionType = :transactionType LIMIT 1")
    suspend fun getLimitForType(businessId: String, transactionType: String): TransactionLimitEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLimit(limit: TransactionLimitEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLimits(limits: List<TransactionLimitEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(limits: List<TransactionLimitEntity>)

    @Query("SELECT * FROM transaction_limits WHERE (businessId = :businessId OR businessId = 'local') AND syncState != 'SYNCED'")
    suspend fun getUnsyncedLimits(businessId: String): List<TransactionLimitEntity>

    @Query("UPDATE transaction_limits SET syncState = :syncState, businessId = :businessId WHERE id = :id")
    suspend fun markSyncedForBusiness(id: String, businessId: String, syncState: SyncState = SyncState.SYNCED)

    @Query("DELETE FROM transaction_limits WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface AuditLogDao {
    @Query("SELECT * FROM audit_logs WHERE businessId = :businessId ORDER BY timestampMillis DESC LIMIT 100")
    fun observeAuditLogs(businessId: String): Flow<List<AuditLogEntity>>

    @Query("SELECT * FROM audit_logs WHERE (businessId = :businessId OR businessId = 'local') AND syncState != 'SYNCED'")
    suspend fun getUnsyncedAuditLogs(businessId: String): List<AuditLogEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAuditLog(log: AuditLogEntity)

    @Query("UPDATE audit_logs SET syncState = :syncState, businessId = :businessId WHERE id = :id")
    suspend fun markSyncedForBusiness(id: String, businessId: String, syncState: SyncState = SyncState.SYNCED)
}

@Dao
interface BackupRecordDao {
    @Query("SELECT * FROM backup_records ORDER BY timestampMillis DESC LIMIT 50")
    fun observeBackups(): Flow<List<BackupRecordEntity>>

    @Query("SELECT * FROM backup_records ORDER BY timestampMillis DESC LIMIT 50")
    suspend fun getBackupsOnce(): List<BackupRecordEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBackup(record: BackupRecordEntity)
}

