package com.example.wapp

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.wapp.data.local.LegacyDataMigrator
import com.example.wapp.data.local.WappDatabase
import com.example.wapp.data.repository.TransactionRepository
import com.example.wapp.data.repository.WorkflowRepository
import com.google.gson.Gson
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RoomMigrationAndRepoTest {

    private lateinit var context: Context
    private lateinit var db: WappDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("customs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("transactions", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("wapp_migration_state", Context.MODE_PRIVATE).edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(context, WappDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `legacy data migrator imports customs and transactions once without data loss`() = runTest {
        val gson = Gson()
        val legacyCustoms = listOf(
            CustomUssd(
                id = "legacy-1",
                name = "Agent Float",
                stepsString = "*171#,6,1,<pin>",
                sim = 1,
                isStepByStep = true,
                ussdCode = null
            )
        )
        context.getSharedPreferences("customs", Context.MODE_PRIVATE)
            .edit().putString("list", gson.toJson(legacyCustoms)).commit()

        val legacyTx = listOf(
            TransactionRecord(
                id = "tx-legacy-1",
                type = "Cash In",
                phone = "0244123456",
                amountPesewas = 15000L,
                simSlot = 0,
                description = "Legacy Cash In",
                status = TransactionStatus.SUCCESS,
                responseText = "Successful",
                timestampMillis = 1_700_000_000_000L
            )
        )
        context.getSharedPreferences("transactions", Context.MODE_PRIVATE)
            .edit().putString("list", gson.toJson(legacyTx)).commit()

        val prefsName = "test_migration_state_${System.nanoTime()}"
        val migrator = LegacyDataMigrator(
            context = context,
            workflowDao = db.workflowDao(),
            transactionDao = db.transactionDao(),
            gson = gson,
            migrationPrefsName = prefsName
        )
        migrator.migrateIfNeeded()
        // Running twice must not duplicate or overwrite
        migrator.migrateIfNeeded()

        val workflowRepo = WorkflowRepository(db.workflowDao())
        val customWorkflows = workflowRepo.getCustomWorkflowsOnce()
        assertEquals(1, customWorkflows.size)
        assertEquals("legacy-1", customWorkflows[0].stableId())
        assertEquals("*171#", customWorkflows[0].effectiveUssdCode())
        assertEquals("6, 1, <pin>", customWorkflows[0].effectiveStepsString())

        val defaults = db.workflowDao().getDefaultWorkflowByType("Cash In")
        assertEquals("3, 1, <phoneNumber>, <phoneNumber>, <amount>, <pin>", defaults?.stepsString)

        val txRepo = TransactionRepository(db.transactionDao(), db.transactionResponseDao())
        val transactions = txRepo.getTransactionsOnce()
        assertEquals(1, transactions.size)
        assertEquals("tx-legacy-1", transactions[0].id)
        assertEquals(15000L, transactions[0].amountPesewas)
    }

    @Test
    fun `in flight transactions become unknown on startup recovery and pin never saved`() = runTest {
        val txRepo = TransactionRepository(db.transactionDao(), db.transactionResponseDao())

        val pending = txRepo.savePendingTransaction(
            type = "Cash In",
            number = "0244123456",
            amountPesewas = 10000L,
            simSlot = 0,
            description = "Pending Cash In"
        )
        val processing = txRepo.savePendingTransaction(
            type = "Cash Out",
            number = "0244123456",
            amountPesewas = 5000L,
            simSlot = 0,
            description = "Processing Cash Out"
        )
        txRepo.updateTransactionStatus(processing.id, TransactionStatus.PROCESSING)

        val completed = txRepo.savePendingTransaction(
            type = "Airtime",
            number = "0244123456",
            amountPesewas = 1000L,
            simSlot = 0,
            description = "Done Airtime"
        )
        txRepo.updateTransactionStatus(completed.id, TransactionStatus.SUCCESS, "Successful")

        // Record step responses including PIN — selectionSent must be null for PIN
        txRepo.recordPromptStep(pending.id, 0, StepType.AUTO, "Enter menu", "3")
        txRepo.recordPromptStep(pending.id, 5, StepType.PIN, "Enter MM PIN", "1234")

        val responses = txRepo.getResponsesForTransaction(pending.id)
        assertEquals(2, responses.size)
        assertEquals("3", responses[0].selectionSent)
        assertNull(responses[1].selectionSent)

        // Simulate app restart mid-transaction
        val recoveredCount = txRepo.markStaleInFlightTransactionsAsUnknown()
        assertEquals(2, recoveredCount)

        val all = txRepo.getTransactionsOnce().associateBy { it.id }
        assertEquals(TransactionStatus.UNKNOWN, all[pending.id]?.status)
        assertEquals(TransactionStatus.UNKNOWN, all[processing.id]?.status)
        assertEquals(TransactionStatus.SUCCESS, all[completed.id]?.status)
    }

    @Test
    fun `real migration 1 to 2 preserves workflows without destructive recreation`() {
        val dbFile = context.getDatabasePath("migration_test.db")
        dbFile.parentFile?.mkdirs()
        if (dbFile.exists()) dbFile.delete()

        // Create a v1 workflows table manually
        val sqlite = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        sqlite.execSQL(
            """
            CREATE TABLE IF NOT EXISTS workflows (
                id TEXT NOT NULL PRIMARY KEY,
                businessId TEXT NOT NULL,
                name TEXT NOT NULL,
                ussdCode TEXT NOT NULL,
                stepsString TEXT NOT NULL,
                simSlot INTEGER NOT NULL,
                isStepByStep INTEGER NOT NULL,
                isSystemDefault INTEGER NOT NULL,
                transactionType TEXT NOT NULL,
                version INTEGER NOT NULL,
                syncState TEXT NOT NULL,
                createdAt INTEGER NOT NULL,
                updatedAt INTEGER NOT NULL
            )
            """.trimIndent()
        )
        sqlite.execSQL(
            """
            INSERT INTO workflows VALUES (
                'wf-v1', 'local', 'Saved V1 Flow', '*171#', '3, 1, <pin>',
                0, 1, 0, 'CUSTOM', 1, 'LOCAL_ONLY', 1000, 1000
            )
            """.trimIndent()
        )
        sqlite.execSQL("PRAGMA user_version = 1")
        sqlite.close()

        // Run MIGRATION_1_2 directly via SupportSQLiteOpenHelper / Room migration path
        val writable = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)
        val supportDb = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory()
        // Use Room's Migration.migrate on SQLiteDatabase via SupportSQLiteDatabase wrapper
        val helper = supportDb.create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.path)
                .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(2) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {}
                    override fun onUpgrade(
                        db: androidx.sqlite.db.SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int
                    ) {
                        WappDatabase.MIGRATION_1_2.migrate(db)
                    }
                })
                .build()
        )
        writable.close()

        val migratedDb = helper.writableDatabase
        val cursor = migratedDb.query("SELECT id, name, expectedPromptRulesJson FROM workflows WHERE id = 'wf-v1'")
        assertTrue(cursor.moveToFirst())
        assertEquals("wf-v1", cursor.getString(0))
        assertEquals("Saved V1 Flow", cursor.getString(1))
        assertEquals("", cursor.getString(2))
        cursor.close()
        helper.close()
        dbFile.delete()
    }

    @Test
    fun `defensive migration 2 to 3 repairs missing tables and columns without crash or data loss`() {
        val dbFile = context.getDatabasePath("migration_v2_v3_test.db")
        dbFile.parentFile?.mkdirs()
        if (dbFile.exists()) dbFile.delete()

        val sqlite = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        // Simulate an older v2 schema missing app_settings.defaultSimSlot and newer tables
        sqlite.execSQL(
            """
            CREATE TABLE IF NOT EXISTS workflows (
                id TEXT NOT NULL PRIMARY KEY,
                businessId TEXT NOT NULL,
                name TEXT NOT NULL,
                ussdCode TEXT NOT NULL,
                stepsString TEXT NOT NULL,
                simSlot INTEGER NOT NULL,
                isStepByStep INTEGER NOT NULL,
                isSystemDefault INTEGER NOT NULL,
                transactionType TEXT NOT NULL,
                version INTEGER NOT NULL,
                syncState TEXT NOT NULL,
                createdAt INTEGER NOT NULL,
                updatedAt INTEGER NOT NULL
            )
            """.trimIndent()
        )
        sqlite.execSQL(
            """
            CREATE TABLE IF NOT EXISTS app_settings (
                id TEXT NOT NULL PRIMARY KEY,
                businessId TEXT NOT NULL,
                alertMode TEXT NOT NULL,
                inactivityTimeoutMinutes INTEGER NOT NULL,
                updatedAt INTEGER NOT NULL
            )
            """.trimIndent()
        )
        sqlite.execSQL(
            """
            INSERT INTO workflows VALUES (
                'wf-v2', 'local', 'Existing V2 Flow', '*171#', '3, 1, <pin>',
                0, 1, 0, 'CUSTOM', 1, 'LOCAL_ONLY', 1000, 1000
            )
            """.trimIndent()
        )
        sqlite.execSQL("PRAGMA user_version = 2")
        sqlite.close()

        val supportDb = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory()
        val helper = supportDb.create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.path)
                .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(3) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {}
                    override fun onUpgrade(
                        db: androidx.sqlite.db.SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int
                    ) {
                        WappDatabase.MIGRATION_2_3.migrate(db)
                    }
                })
                .build()
        )

        val migratedDb = helper.writableDatabase
        val wfCursor = migratedDb.query("SELECT id, name, expectedPromptRulesJson FROM workflows WHERE id = 'wf-v2'")
        assertTrue(wfCursor.moveToFirst())
        assertEquals("Existing V2 Flow", wfCursor.getString(1))
        wfCursor.close()

        val backupCursor = migratedDb.query("SELECT name FROM sqlite_master WHERE type='table' AND name='backup_records'")
        assertTrue(backupCursor.moveToFirst())
        backupCursor.close()

        helper.close()
        dbFile.delete()
    }
}
