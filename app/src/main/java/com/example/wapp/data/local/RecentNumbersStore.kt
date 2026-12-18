package com.example.wapp.data.local

import android.content.Context
import com.example.wapp.InputValidator
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

data class RecentNumberEntry(
    val phone: String,
    val label: String = "",
    val lastUsedMillis: Long = System.currentTimeMillis(),
    val useCount: Int = 1
)

/**
 * Local offline store for numbers entered by the operator on the home screen.
 * Scoped per businessId so workspaces remain isolated even offline.
 */
class RecentNumbersStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()
    private val listType = object : TypeToken<List<RecentNumberEntry>>() {}.type
    private val stateByBusiness = mutableMapOf<String, MutableStateFlow<List<RecentNumberEntry>>>()

    @Synchronized
    private fun flowFor(businessId: String): MutableStateFlow<List<RecentNumberEntry>> {
        val key = businessId.ifBlank { "local" }
        return stateByBusiness.getOrPut(key) {
            MutableStateFlow(readFromPrefs(key))
        }
    }

    fun observeRecentNumbers(businessId: String): Flow<List<RecentNumberEntry>> {
        return flowFor(businessId).map { it.sortedByDescending { entry -> entry.lastUsedMillis } }
    }

    fun getRecentNumbers(businessId: String): List<RecentNumberEntry> {
        return flowFor(businessId).value.sortedByDescending { it.lastUsedMillis }
    }

    /**
     * Normalizes and records an inputted Ghana phone or Merchant ID.
     * Returns the normalized number if valid and saved, or null if invalid.
     */
    @Synchronized
    fun recordNumber(
        businessId: String,
        rawNumber: String,
        label: String = "",
        nowMillis: Long = System.currentTimeMillis()
    ): String? {
        val normalized = normalizeSupportedNumber(rawNumber) ?: return null
        val key = businessId.ifBlank { "local" }
        val current = readFromPrefs(key).toMutableList()

        val existingIndex = current.indexOfFirst { it.phone == normalized }
        val updatedEntry = if (existingIndex >= 0) {
            val existing = current.removeAt(existingIndex)
            existing.copy(
                label = label.trim().ifBlank { existing.label },
                lastUsedMillis = nowMillis,
                useCount = existing.useCount + 1
            )
        } else {
            RecentNumberEntry(
                phone = normalized,
                label = label.trim(),
                lastUsedMillis = nowMillis,
                useCount = 1
            )
        }

        current.add(0, updatedEntry)
        val trimmed = current
            .sortedByDescending { it.lastUsedMillis }
            .take(MAX_STORED_PER_BUSINESS)

        writeToPrefs(key, trimmed)
        flowFor(key).value = trimmed
        return normalized
    }

    @Synchronized
    fun clear(businessId: String) {
        val key = businessId.ifBlank { "local" }
        prefs.edit().remove(storageKey(key)).apply()
        flowFor(key).value = emptyList()
    }

    @Synchronized
    fun clearAll() {
        prefs.edit().clear().apply()
        stateByBusiness.values.forEach { it.value = emptyList() }
    }

    private fun readFromPrefs(businessId: String): List<RecentNumberEntry> {
        val json = prefs.getString(storageKey(businessId), null) ?: return emptyList()
        return try {
            val parsed: List<RecentNumberEntry>? = gson.fromJson(json, listType)
            parsed?.filter { it.phone.isNotBlank() } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun writeToPrefs(businessId: String, entries: List<RecentNumberEntry>) {
        prefs.edit().putString(storageKey(businessId), gson.toJson(entries)).apply()
    }

    private fun storageKey(businessId: String): String = "recent_$businessId"

    companion object {
        const val PREFS_NAME = "wapp_recent_numbers"
        const val MAX_STORED_PER_BUSINESS = 30

        fun normalizeSupportedNumber(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val ghana = InputValidator.validateGhanaPhone(trimmed)
            if (ghana.isValid) return ghana.normalizedForUssd
            val merchant = InputValidator.validateMerchantNumber(trimmed)
            if (merchant.isValid) return merchant.normalizedForUssd
            return null
        }
    }
}
