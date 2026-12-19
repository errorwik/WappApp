package com.example.wapp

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
