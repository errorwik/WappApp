package com.example.wapp.data.local

import android.content.Context
import com.example.wapp.InputValidator
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class RecentNumberEntry(
    val phone: String,
    val label: String = "",
    val lastUsedMillis: Long = System.currentTimeMillis(),
    val useCount: Int = 1
)

/**
 * Fast, scalable offline store for numbers entered by the operator on the home screen.
 * Keeps an in-memory sorted index per businessId for sub-millisecond reads/writes on the UI
 * thread while persisting JSON snapshots asynchronously on a single-threaded IO dispatcher.
 */
class RecentNumbersStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()
    private val listType = object : TypeToken<List<RecentNumberEntry>>() {}.type
    private val stateByBusiness = mutableMapOf<String, MutableStateFlow<List<RecentNumberEntry>>>()
    private val mapByBusiness = mutableMapOf<String, LinkedHashMap<String, RecentNumberEntry>>()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val ioDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val ioScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    @Synchronized
    private fun ensureLoadedLocked(businessId: String): Pair<LinkedHashMap<String, RecentNumberEntry>, MutableStateFlow<List<RecentNumberEntry>>> {
        val key = businessId.ifBlank { "local" }
        val existingMap = mapByBusiness[key]
        val existingFlow = stateByBusiness[key]
        if (existingMap != null && existingFlow != null) {
            return existingMap to existingFlow
        }

        val initialList = readFromPrefs(key)
            .sortedByDescending { it.lastUsedMillis }
            .take(MAX_STORED_PER_BUSINESS)
        val linked = LinkedHashMap<String, RecentNumberEntry>(initialList.size + 16)
        for (entry in initialList) {
            linked.putIfAbsent(entry.phone, entry)
        }
        val sortedSnapshot = linked.values.toList()
        val flow = MutableStateFlow(sortedSnapshot)
        mapByBusiness[key] = linked
        stateByBusiness[key] = flow
        return linked to flow
    }

    fun observeRecentNumbers(businessId: String): Flow<List<RecentNumberEntry>> {
        return ensureLoadedLocked(businessId).second.asStateFlow()
    }

    fun getRecentNumbers(businessId: String): List<RecentNumberEntry> {
        return ensureLoadedLocked(businessId).second.value
    }

    /**
     * Normalizes and records an inputted Ghana phone or Merchant ID.
     * Mutates the in-memory index in O(1) amortized time and schedules background disk persistence.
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
        val (map, flow) = ensureLoadedLocked(key)

        val cleanLabel = label.trim()
        val existing = map.remove(normalized)
        val updatedEntry = if (existing != null) {
            existing.copy(
                label = cleanLabel.ifBlank { existing.label },
                lastUsedMillis = maxOf(nowMillis, existing.lastUsedMillis),
                useCount = existing.useCount + 1
            )
        } else {
            RecentNumberEntry(
                phone = normalized,
                label = cleanLabel,
                lastUsedMillis = nowMillis,
                useCount = 1
            )
        }

        // Fast rebuild sorted list: usually inserted at head when nowMillis is newest
        val currentList = ArrayList<RecentNumberEntry>(map.size + 1)
        currentList.add(updatedEntry)
        currentList.addAll(map.values)
        if (currentList.size > 1 && updatedEntry.lastUsedMillis < currentList[1].lastUsedMillis) {
            currentList.sortByDescending { it.lastUsedMillis }
        }
        val trimmed = if (currentList.size > MAX_STORED_PER_BUSINESS) {
            currentList.subList(0, MAX_STORED_PER_BUSINESS).toList()
        } else {
            currentList
        }

        map.clear()
        for (entry in trimmed) {
            map[entry.phone] = entry
        }
        flow.value = trimmed

        ioScope.launch {
            writeToPrefs(key, trimmed)
        }
        return normalized
    }

    @Synchronized
    fun clear(businessId: String) {
        val key = businessId.ifBlank { "local" }
        val (map, flow) = ensureLoadedLocked(key)
        map.clear()
        flow.value = emptyList()
        ioScope.launch {
            prefs.edit().remove(storageKey(key)).apply()
        }
    }

    @Synchronized
    fun clearAll() {
        mapByBusiness.values.forEach { it.clear() }
        stateByBusiness.values.forEach { it.value = emptyList() }
        prefs.edit().clear().apply()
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
        const val MAX_STORED_PER_BUSINESS = 500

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
