package com.example.wapp.data.repository

import com.example.wapp.ContactAutoCompleteAdapter
import com.example.wapp.ReceiptGenerator
import com.example.wapp.StepType
import com.example.wapp.TransactionRecord
import com.example.wapp.TransactionStatus
import com.example.wapp.data.local.SyncState
import com.example.wapp.data.local.dao.TransactionDao
import com.example.wapp.data.local.dao.TransactionResponseDao
import com.example.wapp.data.local.entity.TransactionEntity
import com.example.wapp.data.local.entity.TransactionResponseEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.Calendar
import java.util.UUID

class TransactionRepository(
    private val transactionDao: TransactionDao,
    private val transactionResponseDao: TransactionResponseDao
) {
    enum class StatusFilter {
        ALL,
        SUCCESS,
        FAILED,
        PENDING_OR_UNKNOWN
    }

    enum class DateRangeFilter {
        ALL_TIME,
        TODAY,
        LAST_7_DAYS,
        LAST_30_DAYS
    }

    data class TransactionSummary(
        val totalCount: Int,
        val successCount: Int,
        val totalSuccessPesewas: Long
    )

    sealed class DoubleTransferAssessment {
        data object Clear : DoubleTransferAssessment()
        data class BlockedUnresolved(val existing: TransactionRecord) : DoubleTransferAssessment()
        data class WarnAlreadySucceeded(val existing: TransactionRecord) : DoubleTransferAssessment()
    }

    companion object {
        const val DUPLICATE_WINDOW_MILLIS = 10 * 60 * 1000L
        const val UNRESOLVED_BLOCK_WINDOW_MILLIS = 30 * 60 * 1000L
        const val SUCCESS_WARNING_WINDOW_MILLIS = 15 * 60 * 1000L
        private const val DAY_MILLIS = 24L * 60L * 60L * 1000L

        fun startOfDayMillis(nowMillis: Long): Long {
            val cal = Calendar.getInstance().apply {
                timeInMillis = nowMillis
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            return cal.timeInMillis
        }

        fun filterTransactions(
            records: List<TransactionRecord>,
            query: String = "",
            statusFilter: StatusFilter = StatusFilter.ALL,
            dateFilter: DateRangeFilter = DateRangeFilter.ALL_TIME,
            nowMillis: Long = System.currentTimeMillis()
        ): List<TransactionRecord> {
            val q = query.trim().lowercase()
            val minTimestamp = when (dateFilter) {
                DateRangeFilter.ALL_TIME -> Long.MIN_VALUE
                DateRangeFilter.TODAY -> startOfDayMillis(nowMillis)
                DateRangeFilter.LAST_7_DAYS -> nowMillis - (7L * DAY_MILLIS)
                DateRangeFilter.LAST_30_DAYS -> nowMillis - (30L * DAY_MILLIS)
            }

            return records.filter { item ->
                val matchesStatus = when (statusFilter) {
                    StatusFilter.ALL -> true
                    StatusFilter.SUCCESS -> item.status == TransactionStatus.SUCCESS
                    StatusFilter.FAILED -> item.status == TransactionStatus.FAILED ||
                        item.status == TransactionStatus.CANCELLED
                    StatusFilter.PENDING_OR_UNKNOWN -> item.status == TransactionStatus.PENDING ||
                        item.status == TransactionStatus.PROCESSING ||
                        item.status == TransactionStatus.UNKNOWN
                }

                val matchesDate = item.timestampMillis >= minTimestamp

                val matchesQuery = if (q.isEmpty()) {
                    true
                } else {
                    item.description.lowercase().contains(q) ||
                        item.type.lowercase().contains(q) ||
                        item.phone.lowercase().contains(q) ||
                        item.reference.lowercase().contains(q) ||
                        item.responseText.lowercase().contains(q) ||
                        item.status.name.lowercase().contains(q)
                }

                matchesStatus && matchesDate && matchesQuery
            }
        }

        fun computeSummary(records: List<TransactionRecord>): TransactionSummary {
            var successCount = 0
            var totalSuccessPesewas = 0L
            for (record in records) {
                if (record.status == TransactionStatus.SUCCESS) {
                    successCount++
                    totalSuccessPesewas += record.amountPesewas
                }
            }
            return TransactionSummary(
                totalCount = records.size,
                successCount = successCount,
                totalSuccessPesewas = totalSuccessPesewas
            )
        }
    }

    fun observeTransactions(): Flow<List<TransactionRecord>> {
        return transactionDao.observeAllTransactions().map { entities ->
            entities.map { it.toRecord() }
        }
    }

    fun observeTransactionById(transactionId: String): Flow<TransactionRecord?> {
        return transactionDao.observeById(transactionId).map { it?.toRecord() }
    }

    fun observeResponsesForTransaction(transactionId: String): Flow<List<TransactionResponseEntity>> {
        return transactionResponseDao.observeResponsesForTransaction(transactionId)
    }

    suspend fun getTransactionsOnce(): List<TransactionRecord> {
        return transactionDao.getAllTransactionsOnce().map { it.toRecord() }
    }

    suspend fun getTransactionById(transactionId: String): TransactionRecord? {
        return transactionDao.getById(transactionId)?.toRecord()
    }

    suspend fun savePendingTransaction(
        type: String,
        number: String,
        amountPesewas: Long,
        simSlot: Int,
        description: String,
        businessId: String = "local",
        operatorUid: String = "local",
        reference: String = "",
        network: String = "MTN Ghana"
    ): TransactionRecord {
        val now = System.currentTimeMillis()
        val entity = TransactionEntity(
            id = UUID.randomUUID().toString(),
            businessId = businessId,
            operatorUid = operatorUid,
            type = type,
            number = number,
            amountPesewas = amountPesewas,
            reference = reference,
            simSlot = simSlot,
            network = network,
            description = description,
            status = TransactionStatus.PENDING,
            syncState = SyncState.LOCAL_ONLY,
            timestampMillis = now,
            updatedAt = now
        )
        transactionDao.insertTransaction(entity)
        return entity.toRecord()
    }

    suspend fun updateTransactionStatus(
        transactionId: String,
        status: TransactionStatus,
        responseText: String? = null
    ) {
        val extractedRef = if (!responseText.isNullOrBlank()) {
            ReceiptGenerator.extractNetworkReference(responseText)
        } else {
            ""
        }
        transactionDao.updateStatus(
            id = transactionId,
            status = status,
            responseText = responseText,
            reference = extractedRef,
            updatedAt = System.currentTimeMillis()
        )
    }

    suspend fun markManualResolution(
        transactionId: String,
        newStatus: TransactionStatus,
        note: String = "Verified manually by agent"
    ) {
        val existing = transactionDao.getById(transactionId) ?: return
        val combinedResponse = if (existing.responseText.isBlank()) {
            "[$note]"
        } else {
            "${existing.responseText}\n[$note]"
        }
        val extractedRef = ReceiptGenerator.extractNetworkReference(combinedResponse, existing.reference)
        transactionDao.updateStatus(
            id = transactionId,
            status = newStatus,
            responseText = combinedResponse,
            reference = extractedRef,
            updatedAt = System.currentTimeMillis()
        )
    }

    suspend fun recordPromptStep(
        transactionId: String,
        stepIndex: Int,
        stepType: StepType,
        promptText: String,
        selectionSent: String?
    ) {
        // Product Rule 1: Never store PIN or manual secret entries
        val safeSelection = when (stepType) {
            StepType.PIN, StepType.MANUAL, StepType.REFERENCE -> null
            StepType.AUTO -> selectionSent
        }
        transactionResponseDao.insertResponse(
            TransactionResponseEntity(
                id = UUID.randomUUID().toString(),
                transactionId = transactionId,
                stepIndex = stepIndex,
                stepType = stepType,
                promptText = promptText,
                selectionSent = safeSelection,
                timestampMillis = System.currentTimeMillis()
            )
        )
    }

    suspend fun getResponsesForTransaction(transactionId: String): List<TransactionResponseEntity> {
        return transactionResponseDao.getResponsesForTransaction(transactionId)
    }

    suspend fun hasRecentDuplicate(
        type: String,
        number: String,
        amountPesewas: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        val since = nowMillis - DUPLICATE_WINDOW_MILLIS
        return transactionDao.countRecentDuplicates(type, number, amountPesewas, since) > 0
    }

    /**
     * Multi-layer double-transfer protection:
     * 1. Blocks if an identical (normalized number + amount) transfer is still PENDING, PROCESSING,
     *    or UNKNOWN (e.g. USSD went off before a confirmation arrived) within 30 minutes.
     * 2. Strongly warns if an identical transfer already SUCCEEDED within 15 minutes.
     * 3. Explicitly FAILED or CANCELLED attempts never block retries.
     */
    suspend fun assessDoubleTransferRisk(
        type: String,
        number: String,
        amountPesewas: Long,
        businessId: String = "local",
        nowMillis: Long = System.currentTimeMillis()
    ): DoubleTransferAssessment {
        val targetPhone = ContactAutoCompleteAdapter.normalizeKey(number)
        val candidates = transactionDao.getRecentNonFailedMatchingAmount(
            amountPesewas = amountPesewas,
            sinceMillis = nowMillis - UNRESOLVED_BLOCK_WINDOW_MILLIS
        ).filter { entity ->
            val sameWorkspace = entity.businessId == businessId ||
                businessId == "local" ||
                entity.businessId == "local"
            val sameRecipient = if (targetPhone.isBlank() && entity.number.isBlank()) {
                entity.type.equals(type, ignoreCase = true)
            } else {
                ContactAutoCompleteAdapter.normalizeKey(entity.number) == targetPhone
            }
            sameWorkspace && sameRecipient
        }

        val unresolved = candidates.firstOrNull {
            it.status == TransactionStatus.PENDING ||
                it.status == TransactionStatus.PROCESSING ||
                it.status == TransactionStatus.UNKNOWN
        }
        if (unresolved != null) {
            return DoubleTransferAssessment.BlockedUnresolved(unresolved.toRecord())
        }

        val recentSuccess = candidates.firstOrNull {
            it.status == TransactionStatus.SUCCESS &&
                (nowMillis - it.timestampMillis) <= SUCCESS_WARNING_WINDOW_MILLIS
        }
        if (recentSuccess != null) {
            return DoubleTransferAssessment.WarnAlreadySucceeded(recentSuccess.toRecord())
        }

        return DoubleTransferAssessment.Clear
    }

    suspend fun markStaleInFlightTransactionsAsUnknown(): Int {
        return transactionDao.markInFlightAsUnknown()
    }

    suspend fun clearAll() {
        transactionDao.deleteAll()
    }

    private fun TransactionEntity.toRecord(): TransactionRecord {
        return TransactionRecord(
            id = id,
            type = type,
            phone = number,
            amountPesewas = amountPesewas,
            simSlot = simSlot,
            description = description,
            status = status,
            responseText = responseText,
            timestampMillis = timestampMillis,
            businessId = businessId,
            operatorUid = operatorUid,
            reference = reference,
            network = network,
            updatedAt = updatedAt
        )
    }
}
