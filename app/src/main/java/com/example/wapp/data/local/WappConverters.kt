package com.example.wapp.data.local

import androidx.room.TypeConverter
import com.example.wapp.StepType
import com.example.wapp.TransactionStatus

class WappConverters {
    @TypeConverter
    fun fromTransactionStatus(value: TransactionStatus): String = value.name

    @TypeConverter
    fun toTransactionStatus(value: String): TransactionStatus {
        return runCatching { TransactionStatus.valueOf(value) }.getOrDefault(TransactionStatus.UNKNOWN)
    }

    @TypeConverter
    fun fromStepType(value: StepType): String = value.name

    @TypeConverter
    fun toStepType(value: String): StepType {
        return runCatching { StepType.valueOf(value) }.getOrDefault(StepType.MANUAL)
    }

    @TypeConverter
    fun fromSyncState(value: SyncState): String = value.name

    @TypeConverter
    fun toSyncState(value: String): SyncState {
        return runCatching { SyncState.valueOf(value) }.getOrDefault(SyncState.LOCAL_ONLY)
    }
}
