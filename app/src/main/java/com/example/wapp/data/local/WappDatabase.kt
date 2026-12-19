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
import com.example.wapp.data.local.dao.MessageDao
import com.example.wapp.data.local.dao.TransactionDao
import com.example.wapp.data.local.dao.TransactionResponseDao
import com.example.wapp.data.local.dao.UserDao
import com.example.wapp.data.local.dao.WorkflowDao
import com.example.wapp.data.local.entity.AgentConnectionEntity
import com.example.wapp.data.local.entity.AppSettingsEntity
import com.example.wapp.data.local.entity.AuditLogEntity
import com.example.wapp.data.local.entity.BackupRecordEntity
import com.example.wapp.data.local.entity.BusinessEntity
import com.example.wapp.data.local.entity.ContactEntity
import com.example.wapp.data.local.entity.ConversationEntity
import com.example.wapp.data.local.entity.MembershipEntity
import com.example.wapp.data.local.entity.MessageEntity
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
        BackupRecordEntity::class,
        AgentConnectionEntity::class,
        ConversationEntity::class,
        MessageEntity::class
    ],
    version = 4,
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
    abstract fun messageDao(): MessageDao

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

        /**
         * Defensive migration from v2 to v3 ensuring all phase tables, columns, and indices exist
         * even if an earlier dev build wrote v2 before newer entities were added.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `users` (`uid` TEXT NOT NULL, `email` TEXT NOT NULL, `fullName` TEXT NOT NULL, `emailVerified` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`uid`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `businesses` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `ownerUid` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_businesses_ownerUid` ON `businesses` (`ownerUid`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `memberships` (`id` TEXT NOT NULL, `businessId` TEXT NOT NULL, `uid` TEXT NOT NULL, `role` TEXT NOT NULL, `permissionsJson` TEXT NOT NULL, `active` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memberships_businessId` ON `memberships` (`businessId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memberships_uid` ON `memberships` (`uid`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_memberships_businessId_uid` ON `memberships` (`businessId`, `uid`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `workflows` (`id` TEXT NOT NULL, `businessId` TEXT NOT NULL, `name` TEXT NOT NULL, `ussdCode` TEXT NOT NULL, `stepsString` TEXT NOT NULL, `simSlot` INTEGER NOT NULL, `isStepByStep` INTEGER NOT NULL, `isSystemDefault` INTEGER NOT NULL, `transactionType` TEXT NOT NULL, `expectedPromptRulesJson` TEXT NOT NULL, `version` INTEGER NOT NULL, `syncState` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                ensureColumn(db, "workflows", "expectedPromptRulesJson", "TEXT NOT NULL DEFAULT ''")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_workflows_businessId` ON `workflows` (`businessId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_workflows_isSystemDefault` ON `workflows` (`isSystemDefault`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_workflows_syncState` ON `workflows` (`syncState`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `transactions` (`id` TEXT NOT NULL, `businessId` TEXT NOT NULL, `operatorUid` TEXT NOT NULL, `type` TEXT NOT NULL, `number` TEXT NOT NULL, `amountPesewas` INTEGER NOT NULL, `reference` TEXT NOT NULL, `simSlot` INTEGER NOT NULL, `network` TEXT NOT NULL, `description` TEXT NOT NULL, `status` TEXT NOT NULL, `responseText` TEXT NOT NULL, `syncState` TEXT NOT NULL, `timestampMillis` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_businessId` ON `transactions` (`businessId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_status` ON `transactions` (`status`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_timestampMillis` ON `transactions` (`timestampMillis`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_type_number_amountPesewas_timestampMillis` ON `transactions` (`type`, `number`, `amountPesewas`, `timestampMillis`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_syncState` ON `transactions` (`syncState`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `transaction_responses` (`id` TEXT NOT NULL, `transactionId` TEXT NOT NULL, `stepIndex` INTEGER NOT NULL, `stepType` TEXT NOT NULL, `promptText` TEXT NOT NULL, `selectionSent` TEXT, `timestampMillis` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`transactionId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_responses_transactionId` ON `transaction_responses` (`transactionId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_responses_timestampMillis` ON `transaction_responses` (`timestampMillis`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `contacts` (`id` TEXT NOT NULL, `businessId` TEXT NOT NULL, `name` TEXT NOT NULL, `phone` TEXT NOT NULL, `description` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `syncState` TEXT NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_contacts_businessId` ON `contacts` (`businessId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_contacts_phone` ON `contacts` (`phone`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_contacts_syncState` ON `contacts` (`syncState`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `transaction_limits` (`id` TEXT NOT NULL, `businessId` TEXT NOT NULL, `transactionType` TEXT NOT NULL, `perTransactionMaxPesewas` INTEGER NOT NULL, `dailyMaxPesewas` INTEGER NOT NULL, `weeklyMaxPesewas` INTEGER NOT NULL, `monthlyMaxPesewas` INTEGER NOT NULL, `enforcementMode` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, `syncState` TEXT NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_limits_businessId` ON `transaction_limits` (`businessId`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_transaction_limits_businessId_transactionType` ON `transaction_limits` (`businessId`, `transactionType`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_limits_syncState` ON `transaction_limits` (`syncState`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `app_settings` (`id` TEXT NOT NULL, `businessId` TEXT NOT NULL, `alertMode` TEXT NOT NULL, `defaultSimSlot` INTEGER NOT NULL, `inactivityTimeoutMinutes` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                ensureColumn(db, "app_settings", "defaultSimSlot", "INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_app_settings_businessId` ON `app_settings` (`businessId`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `audit_logs` (`id` TEXT NOT NULL, `businessId` TEXT NOT NULL, `actorUid` TEXT NOT NULL, `action` TEXT NOT NULL, `targetType` TEXT NOT NULL, `targetId` TEXT NOT NULL, `previousValue` TEXT NOT NULL, `newValue` TEXT NOT NULL, `note` TEXT NOT NULL, `timestampMillis` INTEGER NOT NULL, `syncState` TEXT NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_audit_logs_businessId` ON `audit_logs` (`businessId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_audit_logs_timestampMillis` ON `audit_logs` (`timestampMillis`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_audit_logs_syncState` ON `audit_logs` (`syncState`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `backup_records` (`id` TEXT NOT NULL, `businessId` TEXT NOT NULL, `type` TEXT NOT NULL, `status` TEXT NOT NULL, `recordCount` INTEGER NOT NULL, `timestampMillis` INTEGER NOT NULL, `notes` TEXT NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_backup_records_businessId` ON `backup_records` (`businessId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_backup_records_timestampMillis` ON `backup_records` (`timestampMillis`)")
            }

            private fun ensureColumn(
                db: SupportSQLiteDatabase,
                table: String,
                column: String,
                definition: String
            ) {
                db.query("PRAGMA table_info(`$table`)").use { cursor ->
                    val nameIdx = cursor.getColumnIndex("name")
                    while (cursor.moveToNext()) {
                        if (nameIdx >= 0 && cursor.getString(nameIdx) == column) {
                            return
                        }
                    }
                }
                db.execSQL("ALTER TABLE `$table` ADD COLUMN `$column` $definition")
            }
        }

        /**
         * Adds agent messaging tables: agent_connections, conversations, and messages.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `agent_connections` (`requestId` TEXT NOT NULL, `fromUid` TEXT NOT NULL, `toUid` TEXT NOT NULL, `peerUid` TEXT NOT NULL, `peerName` TEXT NOT NULL, `peerCode` TEXT NOT NULL, `status` TEXT NOT NULL, `blockedByUid` TEXT NOT NULL, `incoming` INTEGER NOT NULL, `updatedAtMillis` INTEGER NOT NULL, `syncState` TEXT NOT NULL, PRIMARY KEY(`requestId`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_agent_connections_peerUid` ON `agent_connections` (`peerUid`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_agent_connections_status` ON `agent_connections` (`status`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `conversations` (`id` TEXT NOT NULL, `kind` TEXT NOT NULL, `requestId` TEXT NOT NULL, `peerUid` TEXT NOT NULL, `title` TEXT NOT NULL, `subtitle` TEXT NOT NULL, `peerCode` TEXT NOT NULL, `lastSenderUid` TEXT NOT NULL, `lastMessagePreview` TEXT NOT NULL, `lastMessageAtMillis` INTEGER NOT NULL, `unreadCount` INTEGER NOT NULL, `pinned` INTEGER NOT NULL, `status` TEXT NOT NULL, `blockedByUid` TEXT NOT NULL, `updatedAtMillis` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_conversations_kind` ON `conversations` (`kind`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_conversations_pinned` ON `conversations` (`pinned`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_conversations_lastMessageAtMillis` ON `conversations` (`lastMessageAtMillis`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `messages` (`id` TEXT NOT NULL, `conversationId` TEXT NOT NULL, `senderUid` TEXT NOT NULL, `messageType` TEXT NOT NULL, `body` TEXT NOT NULL, `receiptTxId` TEXT NOT NULL, `receiptType` TEXT NOT NULL, `receiptNumber` TEXT NOT NULL, `receiptAmountPesewas` INTEGER NOT NULL, `receiptStatus` TEXT NOT NULL, `receiptReference` TEXT NOT NULL, `clientSentAtMillis` INTEGER NOT NULL, `isRead` INTEGER NOT NULL, `readByPeer` INTEGER NOT NULL, `syncState` TEXT NOT NULL, `createdAtMillis` INTEGER NOT NULL, `updatedAtMillis` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_conversationId` ON `messages` (`conversationId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_conversationId_clientSentAtMillis` ON `messages` (`conversationId`, `clientSentAtMillis`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_syncState` ON `messages` (`syncState`)")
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
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    .fallbackToDestructiveMigration(true)
                    .fallbackToDestructiveMigrationOnDowngrade(true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
