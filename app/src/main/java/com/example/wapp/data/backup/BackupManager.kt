package com.example.wapp.data.backup

import android.content.Context
import android.net.Uri
import com.example.wapp.TransactionStatus
import com.example.wapp.data.local.SyncState
import com.example.wapp.data.local.dao.AuditLogDao
import com.example.wapp.data.local.dao.BackupRecordDao
import com.example.wapp.data.local.dao.ContactDao
import com.example.wapp.data.local.dao.LimitDao
import com.example.wapp.data.local.dao.TransactionDao
import com.example.wapp.data.local.dao.WorkflowDao
import com.example.wapp.data.local.entity.AuditLogEntity
import com.example.wapp.data.local.entity.BackupRecordEntity
import com.example.wapp.data.local.entity.ContactEntity
import com.example.wapp.data.local.entity.TransactionEntity
import com.example.wapp.data.local.entity.TransactionLimitEntity
import com.example.wapp.data.local.entity.WorkflowEntity
import com.example.wapp.data.repository.LimitRepository
import com.google.gson.GsonBuilder
import java.io.File
import java.util.UUID

/**
 * Versioned local JSON snapshot backup & restore manager.
 * Strictly excludes all MoMo PINs, App Lock passcodes, salts, and auth credentials.
 */
class BackupManager(
    private val workflowDao: WorkflowDao,
    private val contactDao: ContactDao,
    private val limitDao: LimitDao,
    private val transactionDao: TransactionDao,
    private val backupRecordDao: BackupRecordDao,
    private val auditLogDao: AuditLogDao? = null
) {
    private val gson = GsonBuilder().setPrettyPrinting().create()
    private val compactGson = GsonBuilder().create()

    data class BackupSnapshot(
        val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
        val exportedAtMillis: Long = System.currentTimeMillis(),
        val businessId: String = "local",
        val workflows: List<WorkflowBackupDto> = emptyList(),
        val contacts: List<ContactBackupDto> = emptyList(),
        val limits: List<LimitBackupDto> = emptyList(),
        val transactions: List<TransactionBackupDto> = emptyList()
    )

    data class WorkflowBackupDto(
        val id: String = "",
        val businessId: String = "local",
        val name: String = "",
        val ussdCode: String = "*171#",
        val stepsString: String = "",
        val simSlot: Int = 0,
        val isStepByStep: Boolean = true,
        val isSystemDefault: Boolean = false,
        val transactionType: String = "CUSTOM",
        val version: Long = 1L,
        val createdAt: Long = 0L,
        val updatedAt: Long = 0L
    )

    data class ContactBackupDto(
        val id: String = "",
        val businessId: String = "local",
        val name: String = "",
        val phone: String = "",
        val description: String = "",
        val createdAt: Long = 0L,
        val updatedAt: Long = 0L
    )

    data class LimitBackupDto(
        val id: String = "",
        val businessId: String = "local",
        val transactionType: String = "",
        val perTransactionMaxPesewas: Long = 0L,
        val dailyMaxPesewas: Long = 0L,
        val weeklyMaxPesewas: Long = 0L,
        val monthlyMaxPesewas: Long = 0L,
        val enforcementMode: String = "WARN",
        val updatedAt: Long = 0L
    )

    data class TransactionBackupDto(
        val id: String = "",
        val businessId: String = "local",
        val operatorUid: String = "local",
        val type: String = "",
        val number: String = "",
        val amountPesewas: Long = 0L,
        val reference: String = "",
        val simSlot: Int = 0,
        val network: String = "MTN Ghana",
        val description: String = "",
        val status: String = TransactionStatus.UNKNOWN.name,
        val responseText: String = "",
        val timestampMillis: Long = 0L,
        val updatedAt: Long = 0L
    )

    data class BackupExportResult(
        val json: String,
        val totalRecords: Int,
        val workflowCount: Int,
        val contactCount: Int,
        val limitCount: Int,
        val transactionCount: Int
    )

    sealed class RestoreResult {
        data class Success(
            val restoredTotal: Int,
            val workflowsRestored: Int,
            val contactsRestored: Int,
            val limitsRestored: Int,
            val transactionsRestored: Int
        ) : RestoreResult()

        data class Error(val message: String) : RestoreResult()
    }

    suspend fun buildSnapshotPayload(
        businessId: String,
        actorUid: String = "local",
        compact: Boolean = false
    ): BackupExportResult {
        val now = System.currentTimeMillis()
        val workflows = workflowDao.getAllWorkflowsOnce().map {
            WorkflowBackupDto(
                id = it.id,
                businessId = it.businessId,
                name = it.name,
                ussdCode = it.ussdCode,
                stepsString = it.stepsString,
                simSlot = it.simSlot,
                isStepByStep = it.isStepByStep,
                isSystemDefault = it.isSystemDefault,
                transactionType = it.transactionType,
                version = it.version,
                createdAt = it.createdAt,
                updatedAt = it.updatedAt
            )
        }
        val contacts = contactDao.getContactsOnce(businessId).map {
            ContactBackupDto(
                id = it.id,
                businessId = it.businessId,
                name = it.name,
                phone = it.phone,
                description = it.description,
                createdAt = it.createdAt,
                updatedAt = it.updatedAt
            )
        }
        val limits = limitDao.getLimitsOnce(businessId).map {
            LimitBackupDto(
                id = it.id,
                businessId = it.businessId,
                transactionType = it.transactionType,
                perTransactionMaxPesewas = it.perTransactionMaxPesewas,
                dailyMaxPesewas = it.dailyMaxPesewas,
                weeklyMaxPesewas = it.weeklyMaxPesewas,
                monthlyMaxPesewas = it.monthlyMaxPesewas,
                enforcementMode = it.enforcementMode,
                updatedAt = it.updatedAt
            )
        }
        val transactions = transactionDao.getAllTransactionsOnce().map {
            TransactionBackupDto(
                id = it.id,
                businessId = it.businessId,
                operatorUid = it.operatorUid,
                type = it.type,
                number = it.number,
                amountPesewas = it.amountPesewas,
                reference = it.reference,
                simSlot = it.simSlot,
                network = it.network,
                description = it.description,
                status = it.status.name,
                responseText = it.responseText,
                timestampMillis = it.timestampMillis,
                updatedAt = it.updatedAt
            )
        }

        val snapshot = BackupSnapshot(
            schemaVersion = CURRENT_SCHEMA_VERSION,
            exportedAtMillis = now,
            businessId = businessId,
            workflows = workflows,
            contacts = contacts,
            limits = limits,
            transactions = transactions
        )
        val json = (if (compact) compactGson else gson).toJson(snapshot)
        val total = workflows.size + contacts.size + limits.size + transactions.size
        return BackupExportResult(
            json = json,
            totalRecords = total,
            workflowCount = workflows.size,
            contactCount = contacts.size,
            limitCount = limits.size,
            transactionCount = transactions.size
        )
    }

    suspend fun recordBackupEvent(
        businessId: String,
        type: String,
        status: String,
        recordCount: Int,
        notes: String,
        actorUid: String = "local",
        auditAction: String? = null,
        auditTargetId: String = "json_v$CURRENT_SCHEMA_VERSION"
    ) {
        val now = System.currentTimeMillis()
        backupRecordDao.insertBackup(
            BackupRecordEntity(
                id = UUID.randomUUID().toString(),
                businessId = businessId,
                type = type,
                status = status,
                recordCount = recordCount,
                timestampMillis = now,
                notes = notes.take(300)
            )
        )
        if (!auditAction.isNullOrBlank()) {
            auditLogDao?.insertAuditLog(
                AuditLogEntity(
                    id = UUID.randomUUID().toString(),
                    businessId = businessId,
                    actorUid = actorUid,
                    action = auditAction,
                    targetType = "BACKUP",
                    targetId = auditTargetId,
                    newValue = "$recordCount records",
                    note = notes.take(300),
                    timestampMillis = now,
                    syncState = SyncState.WAITING
                )
            )
        }
    }

    suspend fun createSnapshot(businessId: String, actorUid: String = "local"): BackupExportResult {
        val export = buildSnapshotPayload(businessId, actorUid, compact = false)
        recordBackupEvent(
            businessId = businessId,
            type = "JSON_EXPORT",
            status = "SUCCESS",
            recordCount = export.totalRecords,
            notes = "${export.transactionCount} tx, ${export.workflowCount} flows, ${export.contactCount} contacts, ${export.limitCount} limits",
            actorUid = actorUid,
            auditAction = "BACKUP_EXPORTED"
        )
        return export
    }

    suspend fun writeSnapshotToCacheFile(
        context: Context,
        businessId: String,
        actorUid: String = "local"
    ): Pair<File, BackupExportResult> {
        val export = createSnapshot(businessId, actorUid)
        com.example.wapp.ReceiptGenerator.pruneReceiptCache(context)
        val dir = File(context.cacheDir, "receipts").apply { mkdirs() }
        val file = File(dir, "wapp_backup_${System.currentTimeMillis()}.json")
        file.writeText(export.json, Charsets.UTF_8)
        return file to export
    }

    suspend fun writeSnapshotToUri(
        context: Context,
        uri: Uri,
        businessId: String,
        actorUid: String = "local"
    ): Result<BackupExportResult> {
        return try {
            val export = createSnapshot(businessId, actorUid)
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(export.json.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: return Result.failure(IllegalStateException("Could not open backup output stream"))
            Result.success(export)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun restoreFromUri(
        context: Context,
        uri: Uri,
        targetBusinessId: String,
        actorUid: String = "local"
    ): RestoreResult {
        return try {
            val stream = context.contentResolver.openInputStream(uri)
                ?: return RestoreResult.Error("Unable to read selected backup file")
            val json = stream.bufferedReader(Charsets.UTF_8).use {
                readTextWithLimit(it, MAX_BACKUP_JSON_CHARS)
            } ?: return RestoreResult.Error("Backup file exceeds maximum supported size")
            restoreFromJson(json, targetBusinessId, actorUid)
        } catch (e: Exception) {
            RestoreResult.Error(e.localizedMessage ?: "Failed to read backup file")
        }
    }

    internal fun readTextWithLimit(reader: java.io.Reader, maxChars: Int): String? {
        val sb = StringBuilder()
        val buf = CharArray(8192)
        while (true) {
            val read = reader.read(buf)
            if (read == -1) break
            if (sb.length + read > maxChars) return null
            sb.append(buf, 0, read)
        }
        return sb.toString()
    }

    suspend fun restoreFromJson(
        rawJson: String,
        targetBusinessId: String,
        actorUid: String = "local"
    ): RestoreResult {
        if (rawJson.length > MAX_BACKUP_JSON_CHARS) {
            return RestoreResult.Error("Backup file exceeds maximum supported size")
        }
        val snapshot = try {
            gson.fromJson(rawJson, BackupSnapshot::class.java)
        } catch (e: Exception) {
            return RestoreResult.Error("Invalid backup JSON format")
        } ?: return RestoreResult.Error("Backup file is empty or unreadable")

        if (snapshot.schemaVersion !in 1..CURRENT_SCHEMA_VERSION) {
            return RestoreResult.Error("Unsupported backup schema version: ${snapshot.schemaVersion}")
        }

        val now = System.currentTimeMillis()
        var wfCount = 0
        var contactCount = 0
        var limitCount = 0
        var txCount = 0

        // Workflows: preserve newest updatedAt
        val existingWorkflows = workflowDao.getAllWorkflowsOnce().associateBy { it.id }
        val toUpsertWorkflows = mutableListOf<WorkflowEntity>()
        for (dto in snapshot.workflows.orEmpty()) {
            if (dto.id.isBlank() || dto.name.isBlank() || dto.stepsString.isBlank()) continue
            val prev = existingWorkflows[dto.id]
            val dtoUpdated = dto.updatedAt.takeIf { it > 0L } ?: now
            if (prev == null || dtoUpdated >= prev.updatedAt) {
                toUpsertWorkflows.add(
                    WorkflowEntity(
                        id = dto.id,
                        businessId = targetBusinessId,
                        name = dto.name.take(100),
                        ussdCode = dto.ussdCode.ifBlank { "*171#" }.take(32),
                        stepsString = dto.stepsString.take(500),
                        simSlot = dto.simSlot.coerceIn(0, 1),
                        isStepByStep = dto.isStepByStep,
                        isSystemDefault = dto.isSystemDefault,
                        transactionType = dto.transactionType.ifBlank { "CUSTOM" }.take(40),
                        version = dto.version.coerceAtLeast(1L),
                        syncState = SyncState.WAITING,
                        createdAt = dto.createdAt.takeIf { it > 0L } ?: now,
                        updatedAt = dtoUpdated
                    )
                )
                wfCount++
            }
        }
        if (toUpsertWorkflows.isNotEmpty()) {
            workflowDao.upsertWorkflows(toUpsertWorkflows)
        }

        // Contacts
        val existingContacts = contactDao.getContactsOnce(targetBusinessId).associateBy { it.id }
        val toUpsertContacts = mutableListOf<ContactEntity>()
        for (dto in snapshot.contacts.orEmpty()) {
            if (dto.id.isBlank() || dto.name.isBlank() || dto.phone.length < 3) continue
            val prev = existingContacts[dto.id]
            val dtoUpdated = dto.updatedAt.takeIf { it > 0L } ?: now
            if (prev == null || dtoUpdated >= prev.updatedAt) {
                toUpsertContacts.add(
                    ContactEntity(
                        id = dto.id,
                        businessId = targetBusinessId,
                        name = dto.name.take(80),
                        phone = dto.phone.take(32),
                        description = dto.description.take(200),
                        createdAt = dto.createdAt.takeIf { it > 0L } ?: now,
                        updatedAt = dtoUpdated,
                        syncState = SyncState.WAITING
                    )
                )
                contactCount++
            }
        }
        if (toUpsertContacts.isNotEmpty()) {
            contactDao.upsertContacts(toUpsertContacts)
        }

        // Limits
        val existingLimits = limitDao.getLimitsOnce(targetBusinessId).associateBy { it.transactionType }
        val toUpsertLimits = mutableListOf<TransactionLimitEntity>()
        for (dto in snapshot.limits.orEmpty()) {
            if (dto.transactionType.isBlank()) continue
            val canonicalType = LimitRepository.normalizeTypeKey(dto.transactionType)
            val prev = existingLimits[canonicalType]
            val dtoUpdated = dto.updatedAt.takeIf { it > 0L } ?: now
            if (prev == null || dtoUpdated >= prev.updatedAt) {
                toUpsertLimits.add(
                    TransactionLimitEntity(
                        id = prev?.id ?: LimitRepository.deterministicId(targetBusinessId, canonicalType),
                        businessId = targetBusinessId,
                        transactionType = canonicalType,
                        perTransactionMaxPesewas = dto.perTransactionMaxPesewas.coerceAtLeast(0L),
                        dailyMaxPesewas = dto.dailyMaxPesewas.coerceAtLeast(0L),
                        weeklyMaxPesewas = dto.weeklyMaxPesewas.coerceAtLeast(0L),
                        monthlyMaxPesewas = dto.monthlyMaxPesewas.coerceAtLeast(0L),
                        enforcementMode = LimitRepository.EnforcementMode.fromString(dto.enforcementMode).name,
                        updatedAt = dtoUpdated,
                        syncState = SyncState.WAITING
                    )
                )
                limitCount++
            }
        }
        if (toUpsertLimits.isNotEmpty()) {
            limitDao.upsertLimits(toUpsertLimits)
        }

        // Transactions
        val existingTxs = transactionDao.getAllTransactionsOnce().associateBy { it.id }
        val toUpsertTxs = mutableListOf<TransactionEntity>()
        for (dto in snapshot.transactions.orEmpty()) {
            if (dto.id.isBlank() || dto.type.isBlank() || dto.amountPesewas < 0L) continue
            val prev = existingTxs[dto.id]
            val dtoUpdated = dto.updatedAt.takeIf { it > 0L } ?: now
            if (prev == null || dtoUpdated >= prev.updatedAt) {
                val parsedStatus = TransactionStatus.entries.firstOrNull {
                    it.name.equals(dto.status, ignoreCase = true)
                } ?: TransactionStatus.UNKNOWN
                toUpsertTxs.add(
                    TransactionEntity(
                        id = dto.id,
                        businessId = targetBusinessId,
                        operatorUid = dto.operatorUid.ifBlank { actorUid },
                        type = dto.type.take(60),
                        number = dto.number.take(40),
                        amountPesewas = dto.amountPesewas.coerceAtLeast(0L),
                        reference = dto.reference.take(80),
                        simSlot = dto.simSlot.coerceIn(0, 1),
                        network = dto.network.ifBlank { "MTN Ghana" }.take(40),
                        description = dto.description.take(300),
                        status = parsedStatus,
                        responseText = dto.responseText.take(1000),
                        syncState = SyncState.WAITING,
                        timestampMillis = dto.timestampMillis.takeIf { it > 0L } ?: now,
                        updatedAt = dtoUpdated
                    )
                )
                txCount++
            }
        }
        if (toUpsertTxs.isNotEmpty()) {
            transactionDao.upsertTransactions(toUpsertTxs)
        }

        val totalRestored = wfCount + contactCount + limitCount + txCount
        backupRecordDao.insertBackup(
            BackupRecordEntity(
                id = UUID.randomUUID().toString(),
                businessId = targetBusinessId,
                type = "JSON_RESTORE",
                status = "SUCCESS",
                recordCount = totalRestored,
                timestampMillis = now,
                notes = "$txCount tx, $wfCount flows, $contactCount contacts, $limitCount limits"
            )
        )
        auditLogDao?.insertAuditLog(
            AuditLogEntity(
                id = UUID.randomUUID().toString(),
                businessId = targetBusinessId,
                actorUid = actorUid,
                action = "BACKUP_RESTORED",
                targetType = "BACKUP",
                targetId = "json_v${snapshot.schemaVersion}",
                newValue = "$totalRestored records",
                note = "Restored from JSON snapshot",
                timestampMillis = now,
                syncState = SyncState.WAITING
            )
        )

        return RestoreResult.Success(
            restoredTotal = totalRestored,
            workflowsRestored = wfCount,
            contactsRestored = contactCount,
            limitsRestored = limitCount,
            transactionsRestored = txCount
        )
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
        const val MAX_BACKUP_JSON_CHARS = 20 * 1024 * 1024
    }
}
