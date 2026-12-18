package com.example.wapp.data.repository

import com.example.wapp.TransactionRecord
import com.example.wapp.TransactionStatus

/**
 * Pure pesewas-safe analytics & financial reporting calculator for Wapp Mobile Money transactions.
 */
object ReportsRepository {

    enum class ReportPeriod(val label: String) {
        TODAY("Today"),
        WEEKLY("This Week"),
        MONTHLY("This Month"),
        ALL_TIME("All Time")
    }

    data class TypeBreakdown(
        val type: String,
        val totalCount: Int,
        val successCount: Int,
        val successPesewas: Long
    )

    data class OperatorBreakdown(
        val operatorUid: String,
        val totalCount: Int,
        val successCount: Int,
        val successPesewas: Long
    )

    data class BusinessReportSummary(
        val period: ReportPeriod,
        val generatedAtMillis: Long,
        val totalCount: Int,
        val successCount: Int,
        val failedCount: Int,
        val pendingOrUnknownCount: Int,
        val totalSuccessPesewas: Long,
        val byType: List<TypeBreakdown>,
        val byOperator: List<OperatorBreakdown>,
        val records: List<TransactionRecord>
    )

    fun buildReport(
        allRecords: List<TransactionRecord>,
        period: ReportPeriod,
        nowMillis: Long = System.currentTimeMillis()
    ): BusinessReportSummary {
        val sinceMillis = when (period) {
            ReportPeriod.TODAY -> LimitRepository.startOfDayMillis(nowMillis)
            ReportPeriod.WEEKLY -> LimitRepository.startOfWeekMillis(nowMillis)
            ReportPeriod.MONTHLY -> LimitRepository.startOfMonthMillis(nowMillis)
            ReportPeriod.ALL_TIME -> Long.MIN_VALUE
        }

        val scoped = allRecords.filter { it.timestampMillis >= sinceMillis }
            .sortedByDescending { it.timestampMillis }

        var successCount = 0
        var failedCount = 0
        var pendingOrUnknown = 0
        var totalSuccessPesewas = 0L

        for (tx in scoped) {
            when (tx.status) {
                TransactionStatus.SUCCESS -> {
                    successCount++
                    totalSuccessPesewas += tx.amountPesewas
                }
                TransactionStatus.FAILED, TransactionStatus.CANCELLED -> failedCount++
                TransactionStatus.PENDING, TransactionStatus.PROCESSING, TransactionStatus.UNKNOWN -> pendingOrUnknown++
            }
        }

        val byType = scoped.groupBy { it.type.ifBlank { "Custom" } }
            .map { (type, list) ->
                TypeBreakdown(
                    type = type,
                    totalCount = list.size,
                    successCount = list.count { it.status == TransactionStatus.SUCCESS },
                    successPesewas = list.filter { it.status == TransactionStatus.SUCCESS }
                        .sumOf { it.amountPesewas }
                )
            }
            .sortedByDescending { it.successPesewas }

        val byOperator = scoped.groupBy { it.operatorUid.ifBlank { "local" } }
            .map { (opUid, list) ->
                OperatorBreakdown(
                    operatorUid = opUid,
                    totalCount = list.size,
                    successCount = list.count { it.status == TransactionStatus.SUCCESS },
                    successPesewas = list.filter { it.status == TransactionStatus.SUCCESS }
                        .sumOf { it.amountPesewas }
                )
            }
            .sortedByDescending { it.successPesewas }

        return BusinessReportSummary(
            period = period,
            generatedAtMillis = nowMillis,
            totalCount = scoped.size,
            successCount = successCount,
            failedCount = failedCount,
            pendingOrUnknownCount = pendingOrUnknown,
            totalSuccessPesewas = totalSuccessPesewas,
            byType = byType,
            byOperator = byOperator,
            records = scoped
        )
    }
}
