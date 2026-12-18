package com.example.wapp.data.remote

import android.content.Context
import com.example.wapp.R
import com.example.wapp.TransactionStatus
import com.example.wapp.data.local.SessionPreferences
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
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.tasks.await
import java.util.UUID

/**
 * Bidirectional Room <-> Firestore cloud synchronization repository scoped to the user's active
 * Business workspace. Enforces RBAC permissions, preserves server createdAt, resolves conflicts
 * by newest clientUpdatedAtMillis, and never writes PINs or passcodes.
 */
class CloudSyncRepository(
    private val db: FirebaseFirestore?,
    private val transactionDao: TransactionDao,
    private val workflowDao: WorkflowDao,
    private val contactDao: ContactDao,
    private val limitDao: LimitDao,
    private val auditLogDao: AuditLogDao,
    private val backupRecordDao: BackupRecordDao,
    private val sessionPrefs: SessionPreferences,
    private val auth: FirebaseAuth? = runCatching { Firebase.auth }.getOrNull()
) {
    constructor(
        context: Context,
        transactionDao: TransactionDao,
        workflowDao: WorkflowDao,
        contactDao: ContactDao,
        limitDao: LimitDao,
        auditLogDao: AuditLogDao,
        backupRecordDao: BackupRecordDao,
        sessionPrefs: SessionPreferences
    ) : this(
        db = runCatching {
            FirebaseFirestore.getInstance(
                context.applicationContext.getString(R.string.firestore_database_id)
            )
        }.getOrNull(),
        transactionDao = transactionDao,
        workflowDao = workflowDao,
        contactDao = contactDao,
        limitDao = limitDao,
        auditLogDao = auditLogDao,
        backupRecordDao = backupRecordDao,
        sessionPrefs = sessionPrefs
    )

    data class PendingSyncCounts(
        val pendingTransactions: Int,
        val pendingWorkflows: Int,
        val pendingContacts: Int,
        val pendingLimits: Int,
        val pendingAuditLogs: Int
    ) {
        val totalPending: Int
            get() = pendingTransactions + pendingWorkflows + pendingContacts + pendingLimits + pendingAuditLogs
    }

    data class SyncSummary(
        val pushedCount: Int,
        val pulledCount: Int,
        val syncedAtMillis: Long,
        val details: String
    )

    suspend fun getPendingSyncCounts(businessId: String): PendingSyncCounts = coroutineScope {
        val txDeferred = async { transactionDao.getUnsyncedTransactions(businessId).size }
        val wfDeferred = async { workflowDao.getUnsyncedWorkflows().size }
        val contactDeferred = async { contactDao.getUnsyncedContacts(businessId).size }
        val limitDeferred = async { limitDao.getUnsyncedLimits(businessId).size }
        val auditDeferred = async { auditLogDao.getUnsyncedAuditLogs(businessId).size }
        PendingSyncCounts(
            pendingTransactions = txDeferred.await(),
            pendingWorkflows = wfDeferred.await(),
            pendingContacts = contactDeferred.await(),
            pendingLimits = limitDeferred.await(),
            pendingAuditLogs = auditDeferred.await()
        )
    }

    suspend fun syncBusinessNow(): Result<SyncSummary> {
        val firestore = db
            ?: return Result.failure(IllegalStateException("Firebase is not initialized for cloud sync."))
        val uid = auth?.currentUser?.uid?.takeIf { it.isNotBlank() }
            ?: return Result.failure(IllegalStateException("Sign in with Google to sync to cloud."))
        val session = sessionPrefs.getCachedSession()
            ?: return Result.failure(IllegalStateException("Join or create a Business before syncing."))
        if (!session.active) {
            return Result.failure(IllegalStateException("Your business access is currently deactivated."))
        }
        val businessId = session.businessId
        if (!BusinessRepository.isValidIdFormat(businessId)) {
            return Result.failure(IllegalArgumentException("Invalid business ID for sync."))
        }

        val bizRef = firestore.collection("businesses").document(businessId)
        val isAdmin = session.role == BusinessRole.ADMIN
        var pushed = 0
        var pulled = 0

        return try {
            // 1. Push & Pull Transactions
            val unsyncedTxs = transactionDao.getUnsyncedTransactions(businessId)
            for (tx in unsyncedTxs) {
                val txOperatorUid = if (tx.operatorUid == "local" || tx.operatorUid.isBlank()) uid else tx.operatorUid
                if (!isAdmin && txOperatorUid != uid) continue
                val txId = if (BusinessRepository.isValidIdFormat(tx.id)) tx.id else continue

                val docRef = bizRef.collection("transactions").document(txId)
                val snap = docRef.get().await()
                val updateMap = hashMapOf<String, Any>(
                    "businessId" to businessId,
                    "operatorUid" to txOperatorUid,
                    "type" to tx.type.ifBlank { "Custom" }.take(60),
                    "number" to tx.number.take(40),
                    "amountPesewas" to tx.amountPesewas.coerceAtLeast(0L),
                    "simSlot" to tx.simSlot.coerceIn(0, 1),
                    "network" to tx.network.ifBlank { "MTN Ghana" }.take(40),
                    "description" to tx.description.take(300),
                    "status" to tx.status.name,
                    "responseText" to tx.responseText.take(1000),
                    "timestampMillis" to tx.timestampMillis.coerceAtLeast(1L),
                    "clientUpdatedAtMillis" to tx.updatedAt.coerceAtLeast(1L),
                    "updatedAt" to FieldValue.serverTimestamp()
                ).apply {
                    if (tx.reference.isNotBlank()) {
                        put("reference", tx.reference.take(80))
                    }
                }

                if (snap.exists()) {
                    val cloudUpdated = (snap.get("clientUpdatedAtMillis") as? Number)?.toLong() ?: 0L
                    if (tx.updatedAt >= cloudUpdated) {
                        // Preserve immutable businessId, operatorUid, createdAt on update
                        val partial = HashMap(updateMap).apply {
                            remove("businessId")
                            remove("operatorUid")
                        }
                        docRef.update(partial).await()
                        pushed++
                    }
                } else {
                    val createMap = HashMap(updateMap).apply {
                        put("createdAt", FieldValue.serverTimestamp())
                    }
                    docRef.set(createMap).await()
                    pushed++
                }
                transactionDao.markSyncedForBusiness(tx.id, businessId, SyncState.SYNCED)
            }

            if (isAdmin || session.permissions.canViewHistory) {
                val remoteTxs = bizRef.collection("transactions").get().await()
                val localMap = transactionDao.getAllTransactionsOnce().associateBy { it.id }
                val merged = mutableListOf<TransactionEntity>()
                for (doc in remoteTxs.documents) {
                    val data = doc.data ?: continue
                    val remoteUpdated = (data["clientUpdatedAtMillis"] as? Number)?.toLong() ?: 0L
                    val local = localMap[doc.id]
                    if (local == null || (remoteUpdated > local.updatedAt && local.syncState == SyncState.SYNCED)) {
                        val statusStr = data["status"] as? String
                        val status = TransactionStatus.entries.firstOrNull { it.name == statusStr }
                            ?: TransactionStatus.UNKNOWN
                        merged.add(
                            TransactionEntity(
                                id = doc.id,
                                businessId = businessId,
                                operatorUid = (data["operatorUid"] as? String).orEmpty().ifBlank { uid },
                                type = (data["type"] as? String).orEmpty().ifBlank { "Custom" },
                                number = (data["number"] as? String).orEmpty(),
                                amountPesewas = (data["amountPesewas"] as? Number)?.toLong() ?: 0L,
                                reference = (data["reference"] as? String).orEmpty(),
                                simSlot = ((data["simSlot"] as? Number)?.toInt() ?: 0).coerceIn(0, 1),
                                network = (data["network"] as? String).orEmpty().ifBlank { "MTN Ghana" },
                                description = (data["description"] as? String).orEmpty(),
                                status = status,
                                responseText = (data["responseText"] as? String).orEmpty(),
                                syncState = SyncState.SYNCED,
                                timestampMillis = (data["timestampMillis"] as? Number)?.toLong()
                                    ?: System.currentTimeMillis(),
                                updatedAt = remoteUpdated.coerceAtLeast(1L)
                            )
                        )
                        pulled++
                    }
                }
                if (merged.isNotEmpty()) {
                    transactionDao.upsertTransactions(merged)
                }
            }

            // 2. Push & Pull Workflows
            if (isAdmin || session.permissions.canEditCustomUssd) {
                for (wf in workflowDao.getUnsyncedWorkflows()) {
                    val wfId = if (BusinessRepository.isValidIdFormat(wf.id)) wf.id else continue
                    val docRef = bizRef.collection("workflows").document(wfId)
                    val snap = docRef.get().await()
                    val payload = mapOf(
                        "businessId" to businessId,
                        "name" to wf.name.ifBlank { "Workflow" }.take(100),
                        "ussdCode" to wf.ussdCode.ifBlank { "*171#" }.take(32),
                        "stepsString" to wf.stepsString.ifBlank { "1" }.take(500),
                        "simSlot" to wf.simSlot.coerceIn(0, 1),
                        "stepByStep" to wf.isStepByStep,
                        "systemDefault" to wf.isSystemDefault,
                        "transactionType" to wf.transactionType.ifBlank { "CUSTOM" }.take(40),
                        "version" to wf.version.coerceAtLeast(1L),
                        "clientUpdatedAtMillis" to wf.updatedAt.coerceAtLeast(1L),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    if (snap.exists()) {
                        val cloudUpdated = (snap.get("clientUpdatedAtMillis") as? Number)?.toLong() ?: 0L
                        if (wf.updatedAt >= cloudUpdated) {
                            docRef.update(payload).await()
                            pushed++
                        }
                    } else {
                        docRef.set(payload + ("createdAt" to FieldValue.serverTimestamp())).await()
                        pushed++
                    }
                    workflowDao.updateSyncState(wf.id, SyncState.SYNCED)
                }
            }

            val remoteWorkflows = bizRef.collection("workflows").get().await()
            val localWorkflowMap = workflowDao.getAllWorkflowsOnce().associateBy { it.id }
            val mergedWorkflows = mutableListOf<WorkflowEntity>()
            for (doc in remoteWorkflows.documents) {
                val data = doc.data ?: continue
                val remoteUpdated = (data["clientUpdatedAtMillis"] as? Number)?.toLong() ?: 0L
                val local = localWorkflowMap[doc.id]
                if (local == null || remoteUpdated > local.updatedAt) {
                    mergedWorkflows.add(
                        WorkflowEntity(
                            id = doc.id,
                            businessId = businessId,
                            name = (data["name"] as? String).orEmpty().ifBlank { "Workflow" },
                            ussdCode = (data["ussdCode"] as? String).orEmpty().ifBlank { "*171#" },
                            stepsString = (data["stepsString"] as? String).orEmpty(),
                            simSlot = ((data["simSlot"] as? Number)?.toInt() ?: 0).coerceIn(0, 1),
                            isStepByStep = data["stepByStep"] as? Boolean ?: true,
                            isSystemDefault = data["systemDefault"] as? Boolean ?: false,
                            transactionType = (data["transactionType"] as? String).orEmpty().ifBlank { "CUSTOM" },
                            version = (data["version"] as? Number)?.toLong() ?: 1L,
                            syncState = SyncState.SYNCED,
                            createdAt = local?.createdAt ?: remoteUpdated.coerceAtLeast(1L),
                            updatedAt = remoteUpdated.coerceAtLeast(1L)
                        )
                    )
                    pulled++
                }
            }
            if (mergedWorkflows.isNotEmpty()) {
                workflowDao.upsertWorkflows(mergedWorkflows)
            }

            // 3. Push & Pull Contacts
            for (c in contactDao.getUnsyncedContacts(businessId)) {
                val cId = if (BusinessRepository.isValidIdFormat(c.id)) c.id else continue
                val docRef = bizRef.collection("contacts").document(cId)
                val snap = docRef.get().await()
                val payload = mapOf(
                    "businessId" to businessId,
                    "name" to c.name.ifBlank { "Contact" }.take(80),
                    "phone" to c.phone.take(32),
                    "description" to c.description.take(200),
                    "clientUpdatedAtMillis" to c.updatedAt.coerceAtLeast(1L),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                if (snap.exists()) {
                    val cloudUpdated = (snap.get("clientUpdatedAtMillis") as? Number)?.toLong() ?: 0L
                    if (c.updatedAt >= cloudUpdated) {
                        docRef.update(payload).await()
                        pushed++
                    }
                } else {
                    docRef.set(payload + ("createdAt" to FieldValue.serverTimestamp())).await()
                    pushed++
                }
                contactDao.markSyncedForBusiness(c.id, businessId, SyncState.SYNCED)
            }

            val remoteContacts = bizRef.collection("contacts").get().await()
            val localContactMap = contactDao.getContactsOnce(businessId).associateBy { it.id }
            val mergedContacts = mutableListOf<ContactEntity>()
            for (doc in remoteContacts.documents) {
                val data = doc.data ?: continue
                val remoteUpdated = (data["clientUpdatedAtMillis"] as? Number)?.toLong() ?: 0L
                val local = localContactMap[doc.id]
                if (local == null || remoteUpdated > local.updatedAt) {
                    mergedContacts.add(
                        ContactEntity(
                            id = doc.id,
                            businessId = businessId,
                            name = (data["name"] as? String).orEmpty(),
                            phone = (data["phone"] as? String).orEmpty(),
                            description = (data["description"] as? String).orEmpty(),
                            createdAt = local?.createdAt ?: remoteUpdated.coerceAtLeast(1L),
                            updatedAt = remoteUpdated.coerceAtLeast(1L),
                            syncState = SyncState.SYNCED
                        )
                    )
                    pulled++
                }
            }
            if (mergedContacts.isNotEmpty()) {
                contactDao.upsertContacts(mergedContacts)
            }

            // 4. Push & Pull Limits
            if (isAdmin || session.permissions.canManageSettings) {
                for (lim in limitDao.getUnsyncedLimits(businessId)) {
                    val canonical = LimitRepository.normalizeTypeKey(lim.transactionType)
                    val limId = LimitRepository.deterministicId(businessId, canonical)
                    if (!BusinessRepository.isValidIdFormat(limId)) continue
                    val docRef = bizRef.collection("limits").document(limId)
                    val snap = docRef.get().await()
                    val payload = mapOf(
                        "businessId" to businessId,
                        "transactionType" to canonical,
                        "perTransactionMaxPesewas" to lim.perTransactionMaxPesewas.coerceAtLeast(0L),
                        "dailyMaxPesewas" to lim.dailyMaxPesewas.coerceAtLeast(0L),
                        "weeklyMaxPesewas" to lim.weeklyMaxPesewas.coerceAtLeast(0L),
                        "monthlyMaxPesewas" to lim.monthlyMaxPesewas.coerceAtLeast(0L),
                        "enforcementMode" to LimitRepository.EnforcementMode.fromString(lim.enforcementMode).name,
                        "clientUpdatedAtMillis" to lim.updatedAt.coerceAtLeast(1L),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    if (snap.exists()) {
                        val cloudUpdated = (snap.get("clientUpdatedAtMillis") as? Number)?.toLong() ?: 0L
                        if (lim.updatedAt >= cloudUpdated) {
                            docRef.update(payload).await()
                            pushed++
                        }
                    } else {
                        docRef.set(payload + ("createdAt" to FieldValue.serverTimestamp())).await()
                        pushed++
                    }
                    limitDao.markSyncedForBusiness(lim.id, businessId, SyncState.SYNCED)
                }
            }

            val remoteLimits = bizRef.collection("limits").get().await()
            val localLimitsMap = limitDao.getLimitsOnce(businessId).associateBy { it.transactionType }
            val mergedLimits = mutableListOf<TransactionLimitEntity>()
            for (doc in remoteLimits.documents) {
                val data = doc.data ?: continue
                val canonical = LimitRepository.normalizeTypeKey((data["transactionType"] as? String).orEmpty())
                val remoteUpdated = (data["clientUpdatedAtMillis"] as? Number)?.toLong() ?: 0L
                val local = localLimitsMap[canonical]
                if (local == null || remoteUpdated > local.updatedAt) {
                    mergedLimits.add(
                        TransactionLimitEntity(
                            id = local?.id ?: doc.id,
                            businessId = businessId,
                            transactionType = canonical,
                            perTransactionMaxPesewas = (data["perTransactionMaxPesewas"] as? Number)?.toLong() ?: 0L,
                            dailyMaxPesewas = (data["dailyMaxPesewas"] as? Number)?.toLong() ?: 0L,
                            weeklyMaxPesewas = (data["weeklyMaxPesewas"] as? Number)?.toLong() ?: 0L,
                            monthlyMaxPesewas = (data["monthlyMaxPesewas"] as? Number)?.toLong() ?: 0L,
                            enforcementMode = LimitRepository.EnforcementMode.fromString(data["enforcementMode"] as? String).name,
                            updatedAt = remoteUpdated.coerceAtLeast(1L),
                            syncState = SyncState.SYNCED
                        )
                    )
                    pulled++
                }
            }
            if (mergedLimits.isNotEmpty()) {
                limitDao.upsertLimits(mergedLimits)
            }

            // 5. Log Audit Entry & Push Pending Audit Logs
            val now = System.currentTimeMillis()
            val details = "Pushed $pushed, pulled $pulled records"
            val syncAudit = AuditLogEntity(
                id = UUID.randomUUID().toString(),
                businessId = businessId,
                actorUid = uid,
                action = "CLOUD_SYNC",
                targetType = "BUSINESS",
                targetId = businessId,
                newValue = details,
                note = "Manual sync completed",
                timestampMillis = now,
                syncState = SyncState.WAITING
            )
            auditLogDao.insertAuditLog(syncAudit)

            for (log in auditLogDao.getUnsyncedAuditLogs(businessId)) {
                if (!BusinessRepository.isValidIdFormat(log.id)) continue
                val logActorUid = if (log.actorUid == "local" || log.actorUid.isBlank()) uid else log.actorUid
                if (logActorUid != uid) continue
                val logRef = bizRef.collection("auditLogs").document(log.id)
                if (!logRef.get().await().exists()) {
                    logRef.set(
                        mapOf(
                            "businessId" to businessId,
                            "actorUid" to uid,
                            "action" to log.action.take(80),
                            "targetType" to log.targetType.take(60),
                            "targetId" to log.targetId.take(128),
                            "previousValue" to log.previousValue.take(500),
                            "newValue" to log.newValue.take(500),
                            "note" to log.note.take(300),
                            "timestampMillis" to log.timestampMillis.coerceAtLeast(1L),
                            "createdAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                }
                auditLogDao.markSyncedForBusiness(log.id, businessId, SyncState.SYNCED)
            }

            backupRecordDao.insertBackup(
                BackupRecordEntity(
                    id = UUID.randomUUID().toString(),
                    businessId = businessId,
                    type = "CLOUD_SYNC",
                    status = "SUCCESS",
                    recordCount = pushed + pulled,
                    timestampMillis = now,
                    notes = details
                )
            )

            Result.success(
                SyncSummary(
                    pushedCount = pushed,
                    pulledCount = pulled,
                    syncedAtMillis = now,
                    details = details
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "businesses/$businessId")
            backupRecordDao.insertBackup(
                BackupRecordEntity(
                    id = UUID.randomUUID().toString(),
                    businessId = businessId,
                    type = "CLOUD_SYNC",
                    status = "FAILED",
                    recordCount = 0,
                    timestampMillis = System.currentTimeMillis(),
                    notes = e.localizedMessage?.take(180) ?: "Sync failed"
                )
            )
            Result.failure(e)
        }
    }
}
