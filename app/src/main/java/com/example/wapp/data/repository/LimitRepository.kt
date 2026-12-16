package com.example.wapp.data.repository

import com.example.wapp.InputValidator
import com.example.wapp.data.local.SyncState
import com.example.wapp.data.local.dao.LimitDao
import com.example.wapp.data.local.dao.TransactionDao
import com.example.wapp.data.local.entity.TransactionLimitEntity
import kotlinx.coroutines.flow.Flow
import java.util.Calendar

class LimitRepository(
    private val limitDao: LimitDao,
    private val transactionDao: TransactionDao
) {
    enum class LimitPeriod {
        PER_TRANSACTION,
        DAILY,
        WEEKLY,
        MONTHLY
    }

    enum class EnforcementMode {
        WARN,
        BLOCK;

        companion object {
            fun fromString(raw: String?): EnforcementMode {
                return if (raw.equals("BLOCK", ignoreCase = true)) BLOCK else WARN
            }
        }
    }

    data class LimitBreach(
        val period: LimitPeriod,
        val configuredMaxPesewas: Long,
        val projectedPesewas: Long
    )

    sealed class LimitEvaluationResult {
        data object Allowed : LimitEvaluationResult()
        data class Warning(val breaches: List<LimitBreach>) : LimitEvaluationResult()
        data class Blocked(val breaches: List<LimitBreach>) : LimitEvaluationResult()
    }

    fun observeLimits(businessId: String): Flow<List<TransactionLimitEntity>> {
        return limitDao.observeLimits(businessId)
    }

    suspend fun getLimitForType(businessId: String, transactionType: String): TransactionLimitEntity {
        val canonicalType = normalizeTypeKey(transactionType)
        return limitDao.getLimitForType(businessId, canonicalType)
            ?: defaultEntity(businessId, canonicalType)
    }

    suspend fun getAllLimitsWithDefaults(businessId: String): List<TransactionLimitEntity> {
        val saved = limitDao.getLimitsOnce(businessId).associateBy { it.transactionType }
        return SUPPORTED_TYPES.map { type ->
            saved[type] ?: defaultEntity(businessId, type)
        }
    }

    suspend fun saveLimit(
        businessId: String,
        transactionType: String,
        perTransactionMaxPesewas: Long,
        dailyMaxPesewas: Long,
        weeklyMaxPesewas: Long,
        monthlyMaxPesewas: Long,
        enforcementMode: EnforcementMode
    ): TransactionLimitEntity {
        val canonical = normalizeTypeKey(transactionType)
        val existing = limitDao.getLimitForType(businessId, canonical)
        val entity = TransactionLimitEntity(
            id = existing?.id ?: deterministicId(businessId, canonical),
            businessId = businessId,
            transactionType = canonical,
            perTransactionMaxPesewas = perTransactionMaxPesewas.coerceAtLeast(0L),
            dailyMaxPesewas = dailyMaxPesewas.coerceAtLeast(0L),
            weeklyMaxPesewas = weeklyMaxPesewas.coerceAtLeast(0L),
            monthlyMaxPesewas = monthlyMaxPesewas.coerceAtLeast(0L),
            enforcementMode = enforcementMode.name,
            updatedAt = System.currentTimeMillis(),
            syncState = SyncState.LOCAL_ONLY
        )
        limitDao.upsertLimit(entity)
        return entity
    }

    suspend fun evaluateTransactionLimit(
        businessId: String,
        transactionType: String,
        amountPesewas: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): LimitEvaluationResult {
        val canonical = normalizeTypeKey(transactionType)
        val limit = limitDao.getLimitForType(businessId, canonical) ?: return LimitEvaluationResult.Allowed
        val breaches = mutableListOf<LimitBreach>()

        if (limit.perTransactionMaxPesewas > 0L && amountPesewas > limit.perTransactionMaxPesewas) {
            breaches.add(
                LimitBreach(
                    period = LimitPeriod.PER_TRANSACTION,
                    configuredMaxPesewas = limit.perTransactionMaxPesewas,
                    projectedPesewas = amountPesewas
                )
            )
        }

        if (limit.dailyMaxPesewas > 0L) {
            val spentToday = transactionDao.sumAmountForTypeSince(
                businessId = businessId,
                type = canonical,
                sinceMillis = startOfDayMillis(nowMillis)
            )
            val projected = spentToday + amountPesewas
            if (projected > limit.dailyMaxPesewas) {
                breaches.add(
                    LimitBreach(
                        period = LimitPeriod.DAILY,
                        configuredMaxPesewas = limit.dailyMaxPesewas,
                        projectedPesewas = projected
                    )
                )
            }
        }

        if (limit.weeklyMaxPesewas > 0L) {
            val spentWeek = transactionDao.sumAmountForTypeSince(
                businessId = businessId,
                type = canonical,
                sinceMillis = startOfWeekMillis(nowMillis)
            )
            val projected = spentWeek + amountPesewas
            if (projected > limit.weeklyMaxPesewas) {
                breaches.add(
                    LimitBreach(
                        period = LimitPeriod.WEEKLY,
                        configuredMaxPesewas = limit.weeklyMaxPesewas,
                        projectedPesewas = projected
                    )
                )
            }
        }

        if (limit.monthlyMaxPesewas > 0L) {
            val spentMonth = transactionDao.sumAmountForTypeSince(
                businessId = businessId,
                type = canonical,
                sinceMillis = startOfMonthMillis(nowMillis)
            )
            val projected = spentMonth + amountPesewas
            if (projected > limit.monthlyMaxPesewas) {
                breaches.add(
                    LimitBreach(
                        period = LimitPeriod.MONTHLY,
                        configuredMaxPesewas = limit.monthlyMaxPesewas,
                        projectedPesewas = projected
                    )
                )
            }
        }

        if (breaches.isEmpty()) return LimitEvaluationResult.Allowed

        return when (EnforcementMode.fromString(limit.enforcementMode)) {
            EnforcementMode.BLOCK -> LimitEvaluationResult.Blocked(breaches)
            EnforcementMode.WARN -> LimitEvaluationResult.Warning(breaches)
        }
    }

    companion object {
        val SUPPORTED_TYPES = listOf(
            "Cash In",
            "Cash Out",
            "Airtime",
            "Pay Merchant",
            "Custom"
        )

        fun normalizeTypeKey(rawType: String): String {
            return SUPPORTED_TYPES.firstOrNull { it.equals(rawType.trim(), ignoreCase = true) }
                ?: "Custom"
        }

        fun deterministicId(businessId: String, transactionType: String): String {
            val slug = normalizeTypeKey(transactionType).lowercase().replace(" ", "_")
            return "${businessId}_limit_$slug"
        }

        fun defaultEntity(businessId: String, transactionType: String): TransactionLimitEntity {
            val canonical = normalizeTypeKey(transactionType)
            return TransactionLimitEntity(
                id = deterministicId(businessId, canonical),
                businessId = businessId,
                transactionType = canonical,
                perTransactionMaxPesewas = 0L,
                dailyMaxPesewas = 0L,
                weeklyMaxPesewas = 0L,
                monthlyMaxPesewas = 0L,
                enforcementMode = EnforcementMode.WARN.name
            )
        }

        fun formatBreachSummary(breaches: List<LimitBreach>): String {
            return breaches.joinToString("\n") { breach ->
                val label = when (breach.period) {
                    LimitPeriod.PER_TRANSACTION -> "Per-transaction"
                    LimitPeriod.DAILY -> "Daily"
                    LimitPeriod.WEEKLY -> "Weekly"
                    LimitPeriod.MONTHLY -> "Monthly"
                }
                "$label limit: GHS ${InputValidator.formatPesewas(breach.projectedPesewas)} / max GHS ${InputValidator.formatPesewas(breach.configuredMaxPesewas)}"
            }
        }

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

        fun startOfWeekMillis(nowMillis: Long): Long {
            val cal = Calendar.getInstance().apply {
                timeInMillis = nowMillis
                firstDayOfWeek = Calendar.MONDAY
                set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (timeInMillis > nowMillis) {
                    add(Calendar.WEEK_OF_YEAR, -1)
                }
            }
            return cal.timeInMillis
        }

        fun startOfMonthMillis(nowMillis: Long): Long {
            val cal = Calendar.getInstance().apply {
                timeInMillis = nowMillis
                set(Calendar.DAY_OF_MONTH, 1)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            return cal.timeInMillis
        }
    }
}
