package com.example.wapp.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.wapp.data.local.dao.AppSettingsDao
import com.example.wapp.data.local.dao.AuditLogDao
import com.example.wapp.data.local.dao.BackupRecordDao
import com.example.wapp.data.local.dao.BusinessDao
import com.example.wapp.data.local.dao.ContactDao
import com.example.wapp.data.local.dao.LimitDao
import com.example.wapp.data.local.dao.MembershipDao
import com.example.wapp.data.local.dao.TransactionDao
import com.example.wapp.data.local.dao.TransactionResponseDao
import com.example.wapp.data.local.dao.UserDao
import com.example.wapp.data.local.dao.WorkflowDao
import com.example.wapp.data.local.entity.AppSettingsEntity
import com.example.wapp.data.local.entity.AuditLogEntity
import com.example.wapp.data.local.entity.BackupRecordEntity
import com.example.wapp.data.local.entity.BusinessEntity
import com.example.wapp.data.local.entity.ContactEntity
import com.example.wapp.data.local.entity.MembershipEntity
import com.example.wapp.data.local.entity.TransactionEntity
import com.example.wapp.data.local.entity.TransactionLimitEntity
import com.example.wapp.data.local.entity.TransactionResponseEntity
import com.example.wapp.data.local.entity.UserEntity
import com.example.wapp.data.local.entity.WorkflowEntity

@Database(
    entities = [
        UserEntity::class,
        BusinessEntity::class,
        MembershipEntity::class,
        WorkflowEntity::class,
        TransactionEntity::class,
        TransactionResponseEntity::class,
        ContactEntity::class,
        TransactionLimitEntity::class,
        AppSettingsEntity::class,
        AuditLogEntity::class,
        BackupRecordEntity::class
    ],
    version = 2,
    exportSchema = true
)
@TypeConverters(WappConverters::class)
abstract class WappDatabase : RoomDatabase() {

    abstract fun workflowDao(): WorkflowDao
    abstract fun transactionDao(): TransactionDao
    abstract fun transactionResponseDao(): TransactionResponseDao
    abstract fun contactDao(): ContactDao
    abstract fun limitDao(): LimitDao
    abstract fun appSettingsDao(): AppSettingsDao
    abstract fun userDao(): UserDao
    abstract fun businessDao(): BusinessDao
    abstract fun membershipDao(): MembershipDao
    abstract fun auditLogDao(): AuditLogDao
    abstract fun backupRecordDao(): BackupRecordDao

    companion object {
        const val DATABASE_NAME = "wapp.db"

        /**
         * Real schema migration from v1 to v2 adding expectedPromptRulesJson to workflows
         * without destructive recreation.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE workflows ADD COLUMN expectedPromptRulesJson TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        @Volatile
        private var INSTANCE: WappDatabase? = null

        fun getInstance(context: Context): WappDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    WappDatabase::class.java,
                    DATABASE_NAME
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
