package com.example.wapp

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.util.UUID

enum class TransactionStatus {
    PENDING,
    PROCESSING,
    SUCCESS,
    FAILED,
    CANCELLED,
    UNKNOWN
}

data class TransactionRecord(
    val id: String = UUID.randomUUID().toString(),
    val type: String = "",
    val phone: String = "",
    val amountPesewas: Long = 0L,
    val simSlot: Int = 0,
    val description: String = "",
    val status: TransactionStatus = TransactionStatus.PENDING,
    val responseText: String = "",
    val timestampMillis: Long = System.currentTimeMillis(),
    val businessId: String = "local",
    val operatorUid: String = "local",
    val reference: String = "",
    val network: String = "MTN Ghana",
    val updatedAt: Long = timestampMillis
)

object TransactionStore {
    private const val PREFS_NAME = "transactions"
    private const val KEY_LIST = "list"
    private const val DUPLICATE_WINDOW_MILLIS = 10 * 60 * 1000L

    private val gson = Gson()

    @Synchronized
    fun savePendingTransaction(
        context: Context,
        type: String,
        phone: String,
        amountPesewas: Long,
        simSlot: Int,
        description: String
    ): TransactionRecord {
        val record = TransactionRecord(
            id = UUID.randomUUID().toString(),
            type = type,
            phone = phone,
            amountPesewas = amountPesewas,
            simSlot = simSlot,
            description = description,
            status = TransactionStatus.PENDING,
            timestampMillis = System.currentTimeMillis()
        )
        val list = getTransactionsMutable(context)
        list.add(0, record)
        saveList(context, list)
        return record
    }

    @Synchronized
    fun saveTransaction(
        context: Context,
        description: String,
        type: String,
        status: TransactionStatus
    ) {
        val record = TransactionRecord(
            id = UUID.randomUUID().toString(),
            type = type,
            description = description,
            status = status,
            timestampMillis = System.currentTimeMillis()
        )
        val list = getTransactionsMutable(context)
        list.add(0, record)
        saveList(context, list)
    }

    @Synchronized
    fun updateTransactionStatus(
        context: Context,
        transactionId: String,
        status: TransactionStatus,
        responseText: String? = null
    ) {
        val list = getTransactionsMutable(context)
        val index = list.indexOfFirst { it.id == transactionId }
        if (index >= 0) {
            val current = list[index]
            list[index] = current.copy(
                status = status,
                responseText = responseText ?: current.responseText
            )
            saveList(context, list)
        }
    }

    @Synchronized
    fun appendResponseToLastTransaction(context: Context, response: String) {
        val list = getTransactionsMutable(context)
        if (list.isNotEmpty()) {
            val first = list[0]
            val classified = InputValidator.classifyUssdResponse(response)
            list[0] = first.copy(
                responseText = response,
                status = if (first.status == TransactionStatus.PENDING ||
                    first.status == TransactionStatus.PROCESSING
                ) {
                    classified
                } else {
                    first.status
                }
            )
            saveList(context, list)
        }
    }

    @Synchronized
    fun hasRecentDuplicate(
        context: Context,
        type: String,
        phone: String,
        amountPesewas: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        val list = getTransactionsMutable(context)
        return list.any { record ->
            record.type == type &&
                record.phone == phone &&
                record.amountPesewas == amountPesewas &&
                (nowMillis - record.timestampMillis) in 0..DUPLICATE_WINDOW_MILLIS
        }
    }

    @Synchronized
    fun getTransactions(context: Context): List<TransactionRecord> {
        return getTransactionsMutable(context)
    }

    @Synchronized
    fun clearTransactions(context: Context) {
        saveList(context, emptyList())
    }

    private fun getTransactionsMutable(context: Context): MutableList<TransactionRecord> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(KEY_LIST, "[]")
        val type = object : TypeToken<MutableList<TransactionRecord>>() {}.type
        return gson.fromJson(json, type) ?: mutableListOf()
    }

    private fun saveList(context: Context, list: List<TransactionRecord>) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_LIST, gson.toJson(list)).apply()
    }
}
