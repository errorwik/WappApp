package com.example.wapp.data.local

import android.content.Context
import com.example.wapp.CustomUssd
import com.example.wapp.InputValidator
import com.example.wapp.TransactionRecord
import com.example.wapp.data.local.dao.ContactDao
import com.example.wapp.data.local.dao.LimitDao
import com.example.wapp.data.local.dao.TransactionDao
import com.example.wapp.data.local.dao.WorkflowDao
import com.example.wapp.data.local.entity.ContactEntity
import com.example.wapp.data.local.entity.TransactionEntity
import com.example.wapp.data.local.entity.TransactionLimitEntity
import com.example.wapp.data.local.entity.WorkflowEntity
import com.example.wapp.data.repository.LimitRepository
import com.example.wapp.data.repository.WorkflowRepository
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.util.UUID

/**
 * Performs a one-time idempotent migration of legacy SharedPreferences data
 * ("customs" workflows, "transactions" history, "phones" numbers, and "settings" limits) into
 * Room without losing any entry, and seeds the default editable *171# workflows.
 */
class LegacyDataMigrator(
    private val context: Context,
    private val workflowDao: WorkflowDao,
    private val transactionDao: TransactionDao,
    private val gson: Gson = Gson(),
    private val migrationPrefsName: String = MIGRATION_PREFS,
    private val contactDao: ContactDao? = null,
    private val limitDao: LimitDao? = null
) {
    companion object {
        private const val MIGRATION_PREFS = "wapp_migration_state"
        private const val KEY_WORKFLOWS_MIGRATED = "workflows_migrated_v1"
        private const val KEY_TRANSACTIONS_MIGRATED = "transactions_migrated_v1"
        private const val KEY_CONTACTS_MIGRATED = "contacts_migrated_v1"
        private const val KEY_LIMITS_MIGRATED = "limits_migrated_v1"
    }

    suspend fun migrateIfNeeded() {
        val migrationPrefs = context.getSharedPreferences(migrationPrefsName, Context.MODE_PRIVATE)

        // Seed editable default *171# workflows (idempotent via IGNORE)
        workflowDao.insertIfAbsent(WorkflowRepository.defaultSystemWorkflows())

        if (!migrationPrefs.getBoolean(KEY_WORKFLOWS_MIGRATED, false)) {
            migrateSavedCustomWorkflows()
            migrationPrefs.edit().putBoolean(KEY_WORKFLOWS_MIGRATED, true).apply()
        }

        if (!migrationPrefs.getBoolean(KEY_TRANSACTIONS_MIGRATED, false)) {
            migrateLegacyTransactions()
            migrationPrefs.edit().putBoolean(KEY_TRANSACTIONS_MIGRATED, true).apply()
        }

        if (contactDao != null && !migrationPrefs.getBoolean(KEY_CONTACTS_MIGRATED, false)) {
            migrateLegacyPhones(contactDao)
            migrationPrefs.edit().putBoolean(KEY_CONTACTS_MIGRATED, true).apply()
        }

        if (limitDao != null && !migrationPrefs.getBoolean(KEY_LIMITS_MIGRATED, false)) {
            migrateLegacyLimits(limitDao)
            migrationPrefs.edit().putBoolean(KEY_LIMITS_MIGRATED, true).apply()
        }
    }

    private suspend fun migrateSavedCustomWorkflows() {
        val prefs = context.getSharedPreferences("customs", Context.MODE_PRIVATE)
        val rawJson = prefs.getString("list", null) ?: return
        val customs = try {
            CustomUssd.fromJsonList(gson, rawJson)
        } catch (_: Exception) {
            mutableListOf()
        }
        if (customs.isEmpty()) return

        val now = System.currentTimeMillis()
        val entities = customs.map { item ->
            WorkflowEntity(
                id = item.stableId(),
                name = item.name,
                ussdCode = item.effectiveUssdCode(),
                stepsString = item.effectiveStepsString(),
                simSlot = item.sim.coerceIn(0, 1),
                isStepByStep = item.isStepByStep,
                isSystemDefault = false,
                transactionType = "CUSTOM",
                syncState = SyncState.LOCAL_ONLY,
                createdAt = now,
                updatedAt = now
            )
        }
        workflowDao.insertIfAbsent(entities)
    }

    private suspend fun migrateLegacyTransactions() {
        val prefs = context.getSharedPreferences("transactions", Context.MODE_PRIVATE)
        val rawJson = prefs.getString("list", null) ?: return
        val type = object : TypeToken<List<TransactionRecord>>() {}.type
        val legacy: List<TransactionRecord> = try {
            gson.fromJson(rawJson, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        if (legacy.isEmpty()) return

        val entities = legacy.map { record ->
            TransactionEntity(
                id = record.id,
                businessId = record.businessId,
                operatorUid = record.operatorUid,
                type = record.type,
                number = record.phone,
                amountPesewas = record.amountPesewas,
                reference = record.reference,
                simSlot = record.simSlot,
                network = record.network,
                description = record.description,
                status = record.status,
                responseText = record.responseText,
                syncState = SyncState.LOCAL_ONLY,
                timestampMillis = record.timestampMillis,
                updatedAt = record.updatedAt
            )
        }
        transactionDao.insertIfAbsent(entities)
    }

    private suspend fun migrateLegacyPhones(dao: ContactDao) {
        val prefs = context.getSharedPreferences("phones", Context.MODE_PRIVATE)
        val rawJson = prefs.getString("list", null) ?: return
        val type = object : TypeToken<Set<String>>() {}.type
        val saved: Set<String> = try {
            gson.fromJson(rawJson, type) ?: emptySet()
        } catch (_: Exception) {
            emptySet()
        }
        if (saved.isEmpty()) return

        val now = System.currentTimeMillis()
        for (rawNumber in saved) {
            val phoneResult = InputValidator.validateGhanaPhone(rawNumber)
            val merchantResult = InputValidator.validateMerchantNumber(rawNumber)
            val normalized = when {
                phoneResult.isValid -> phoneResult.normalizedForUssd
                merchantResult.isValid -> merchantResult.normalizedForUssd
                else -> continue
            }
            val existing = dao.getContactByPhone("local", normalized)
            if (existing == null) {
                dao.upsertContact(
                    ContactEntity(
                        id = UUID.randomUUID().toString(),
                        businessId = "local",
                        name = "Saved Number",
                        phone = normalized,
                        description = "Migrated recent number",
                        createdAt = now,
                        updatedAt = now,
                        syncState = SyncState.LOCAL_ONLY
                    )
                )
            }
        }
    }

    private suspend fun migrateLegacyLimits(dao: LimitDao) {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val mapping = listOf(
            "Cash In" to "limit_cash_in",
            "Cash Out" to "limit_cash_out",
            "Airtime" to "limit_airtime",
            "Pay Merchant" to "limit_pay_merchant",
            "Custom" to "limit_custom"
        )
        val now = System.currentTimeMillis()
        val toInsert = mapping.mapNotNull { (txType, key) ->
            val legacyCedis = prefs.getInt(key, 0)
            if (legacyCedis <= 0) {
                null
            } else {
                TransactionLimitEntity(
                    id = LimitRepository.deterministicId("local", txType),
                    businessId = "local",
                    transactionType = txType,
                    perTransactionMaxPesewas = legacyCedis.toLong() * 100L,
                    enforcementMode = LimitRepository.EnforcementMode.WARN.name,
                    updatedAt = now,
                    syncState = SyncState.LOCAL_ONLY
                )
            }
        }
        if (toInsert.isNotEmpty()) {
            dao.insertIfAbsent(toInsert)
        }
    }
}
