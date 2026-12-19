package com.example.wapp

import android.content.Context
import android.widget.LinearLayout
import android.widget.TextView
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.wapp.data.backup.BackupManager
import com.example.wapp.data.local.WappDatabase
import com.example.wapp.data.local.entity.ContactEntity
import com.example.wapp.data.local.entity.TransactionEntity
import com.example.wapp.data.local.entity.TransactionLimitEntity
import com.example.wapp.data.local.entity.WorkflowEntity
import com.example.wapp.data.repository.LimitRepository
import com.example.wapp.data.repository.ReportsRepository
import com.example.wapp.data.repository.ReportsRepository.ReportPeriod
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase6SyncReportsExportsTest {

    private lateinit var context: Context
    private lateinit var app: WappApplication
    private lateinit var inMemoryDb: WappDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context as WappApplication
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("wapp_migration_state", Context.MODE_PRIVATE).edit().clear().commit()
        app.container.sessionPrefs.clearSession()

        runCatching {
            val cacheField = androidx.core.content.FileProvider::class.java.getDeclaredField("sCache")
            cacheField.isAccessible = true
            (cacheField.get(null) as? MutableMap<*, *>)?.clear()
        }

        inMemoryDb = Room.inMemoryDatabaseBuilder(context, WappDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        runBlocking {
            app.ensureInitialized()
            app.container.transactionRepository.clearAll()
        }
    }

    @After
    fun tearDown() {
        inMemoryDb.close()
    }

    @Test
    fun `reports repository filters periods accurately and computes pesewas-safe KPIs and breakdowns`() {
        val now = 1_750_000_000_000L // Mid-month timestamp
        val startOfDay = LimitRepository.startOfDayMillis(now)
        val threeDaysAgo = now - (3L * 24 * 60 * 60 * 1000)
        val fortyDaysAgo = now - (40L * 24 * 60 * 60 * 1000)

        val records = listOf(
            TransactionRecord(
                id = "tx1",
                type = "Cash In",
                phone = "0244123456",
                amountPesewas = 150_50L,
                status = TransactionStatus.SUCCESS,
                operatorUid = "op_alice",
                timestampMillis = startOfDay + 60_000L
            ),
            TransactionRecord(
                id = "tx2",
                type = "Cash In",
                phone = "0244000000",
                amountPesewas = 999_00L,
                status = TransactionStatus.FAILED,
                operatorUid = "op_alice",
                timestampMillis = startOfDay + 120_000L
            ),
            TransactionRecord(
                id = "tx3",
                type = "Cash Out",
                phone = "0544111222",
                amountPesewas = 45_25L,
                status = TransactionStatus.UNKNOWN,
                operatorUid = "op_bob",
                timestampMillis = startOfDay + 180_000L
            ),
            TransactionRecord(
                id = "tx4",
                type = "Airtime",
                phone = "0244888999",
                amountPesewas = 20_00L,
                status = TransactionStatus.SUCCESS,
                operatorUid = "op_bob",
                timestampMillis = threeDaysAgo
            ),
            TransactionRecord(
                id = "tx5",
                type = "Pay Merchant",
                phone = "123456",
                amountPesewas = 500_00L,
                status = TransactionStatus.SUCCESS,
                operatorUid = "op_alice",
                timestampMillis = fortyDaysAgo
            )
        )

        val todayReport = ReportsRepository.buildReport(records, ReportPeriod.TODAY, now)
        assertEquals(3, todayReport.totalCount)
        assertEquals(1, todayReport.successCount)
        assertEquals(1, todayReport.failedCount)
        assertEquals(1, todayReport.pendingOrUnknownCount)
        assertEquals(150_50L, todayReport.totalSuccessPesewas)
        assertEquals(2, todayReport.byType.size)
        assertEquals("Cash In", todayReport.byType.first().type)

        val allTimeReport = ReportsRepository.buildReport(records, ReportPeriod.ALL_TIME, now)
        assertEquals(5, allTimeReport.totalCount)
        assertEquals(3, allTimeReport.successCount)
        assertEquals(150_50L + 20_00L + 500_00L, allTimeReport.totalSuccessPesewas)
        assertEquals(2, allTimeReport.byOperator.size)
        assertEquals("op_alice", allTimeReport.byOperator.first().operatorUid)
        assertEquals(650_50L, allTimeReport.byOperator.first().successPesewas)
    }

    @Test
    fun `report export generator escapes RFC 4180 CSV without PINs and builds valid A4 PDF`() {
        val records = listOf(
            TransactionRecord(
                id = "tx-csv-1",
                type = "Cash In",
                phone = "0244123456",
                amountPesewas = 123_45L,
                simSlot = 0,
                description = "Payment, \"Agent\" note\nline2",
                status = TransactionStatus.SUCCESS,
                responseText = "Ref: MTN-9988, OK",
                timestampMillis = 1_750_000_000_000L,
                operatorUid = "op_1",
                reference = "MTN-9988",
                network = "MTN Ghana"
            )
        )

        val csv = ReportExportGenerator.buildCsv(records)
        assertTrue(csv.startsWith("id,timestamp,type,number,amount_ghs,status,sim_slot,network,reference,operator_uid,description,response_text"))
        assertTrue(csv.contains("123.45"))
        assertTrue(csv.contains("\"Payment, \"\"Agent\"\" note line2\""))
        assertTrue(csv.contains("\"Ref: MTN-9988, OK\""))
        assertFalse(csv.lowercase().contains("pinhash"))
        assertFalse(csv.lowercase().contains("passcode"))

        val summary = ReportsRepository.buildReport(records, ReportPeriod.ALL_TIME, 1_750_000_000_000L)
        val pdfFile = ReportExportGenerator.generateSummaryPdf(context, "Accra Test MoMo", summary)
        assertTrue(pdfFile.exists())
        assertTrue(pdfFile.length() > 100L)
        val header = pdfFile.inputStream().use { stream ->
            val buf = ByteArray(4)
            stream.read(buf)
            String(buf, Charsets.US_ASCII)
        }
        assertEquals("%PDF", header)

        val uri = ReportExportGenerator.getShareableUri(context, pdfFile)
        assertNotNull(uri)
        assertTrue(uri.toString().contains("fileprovider"))
    }

    @Test
    fun `backup manager exports clean JSON snapshot, logs history, merges newest updatedAt idempotently, and rejects invalid versions`() = runTest {
        val manager = BackupManager(
            workflowDao = inMemoryDb.workflowDao(),
            contactDao = inMemoryDb.contactDao(),
            limitDao = inMemoryDb.limitDao(),
            transactionDao = inMemoryDb.transactionDao(),
            backupRecordDao = inMemoryDb.backupRecordDao(),
            auditLogDao = inMemoryDb.auditLogDao()
        )

        val wfId = UUID.randomUUID().toString()
        val contactId = UUID.randomUUID().toString()
        val txId = UUID.randomUUID().toString()

        inMemoryDb.workflowDao().upsertWorkflow(
            WorkflowEntity(
                id = wfId,
                businessId = "local",
                name = "Agent Float",
                ussdCode = "*171#",
                stepsString = "1, 2, <amount>, <pin>",
                simSlot = 0,
                isStepByStep = true,
                isSystemDefault = false,
                transactionType = "CUSTOM",
                updatedAt = 2000L
            )
        )
        inMemoryDb.contactDao().upsertContact(
            ContactEntity(
                id = contactId,
                businessId = "local",
                name = "Ama Boateng",
                phone = "0244555666",
                description = "VIP",
                createdAt = 1000L,
                updatedAt = 2000L
            )
        )
        inMemoryDb.limitDao().upsertLimit(
            TransactionLimitEntity(
                id = LimitRepository.deterministicId("local", "Cash In"),
                businessId = "local",
                transactionType = "Cash In",
                perTransactionMaxPesewas = 500_00L,
                dailyMaxPesewas = 1000_00L,
                updatedAt = 2000L
            )
        )
        inMemoryDb.transactionDao().insertTransaction(
            TransactionEntity(
                id = txId,
                businessId = "local",
                type = "Cash In",
                number = "0244555666",
                amountPesewas = 250_00L,
                description = "Deposit",
                status = TransactionStatus.SUCCESS,
                timestampMillis = 1500L,
                updatedAt = 2000L
            )
        )

        val export = manager.createSnapshot("local", "uid_1")
        assertEquals(4, export.totalRecords)
        assertFalse(export.json.contains("passcodeHash"))
        assertFalse(export.json.contains("salt"))

        val history = inMemoryDb.backupRecordDao().getBackupsOnce()
        assertEquals(1, history.size)
        assertEquals("JSON_EXPORT", history.first().type)

        // Advance local contact updatedAt to 5000L and restore older snapshot (updatedAt = 2000L)
        // Newer local contact must NOT be overwritten; restore idempotently skips older records
        inMemoryDb.contactDao().upsertContact(
            ContactEntity(
                id = contactId,
                businessId = "local",
                name = "Ama Newer",
                phone = "0244555666",
                description = "Newer Note",
                createdAt = 1000L,
                updatedAt = 5000L
            )
        )

        val restoreResult = manager.restoreFromJson(export.json, "local", "uid_1")
        assertTrue(restoreResult is BackupManager.RestoreResult.Success)
        val ok = restoreResult as BackupManager.RestoreResult.Success
        assertEquals(0, ok.contactsRestored)
        assertEquals("Ama Newer", inMemoryDb.contactDao().getContactById(contactId)?.name)

        // Invalid schema version and malformed JSON rejected safely
        val badVer = manager.restoreFromJson("""{"schemaVersion": 99}""", "local", "uid_1")
        assertTrue(badVer is BackupManager.RestoreResult.Error)

        val badJson = manager.restoreFromJson("not valid json", "local", "uid_1")
        assertTrue(badJson is BackupManager.RestoreResult.Error)
    }

    @Test
    fun `reports activity renders KPIs across period chips and sync backup activity triggers local backup cleanly`() {
        val now = System.currentTimeMillis()
        runBlocking {
            app.container.database.transactionDao().insertTransaction(
                TransactionEntity(
                    id = UUID.randomUUID().toString(),
                    businessId = "local",
                    type = "Cash In",
                    number = "0244123456",
                    amountPesewas = 100_00L,
                    description = "Today Cash In",
                    status = TransactionStatus.SUCCESS,
                    timestampMillis = now
                )
            )
            app.container.database.transactionDao().insertTransaction(
                TransactionEntity(
                    id = UUID.randomUUID().toString(),
                    businessId = "local",
                    type = "Cash Out",
                    number = "0544123456",
                    amountPesewas = 250_00L,
                    description = "Old Cash Out",
                    status = TransactionStatus.SUCCESS,
                    timestampMillis = now - (45L * 24 * 60 * 60 * 1000)
                )
            )
        }

        val reportsActivity = Robolectric.buildActivity(ReportsActivity::class.java).setup().get()
        repeat(10) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        val volumeText = reportsActivity.findViewById<TextView>(R.id.report_volume_text)
        assertEquals("GHS 100.00", volumeText.text.toString())

        reportsActivity.findViewById<Chip>(R.id.chip_period_all).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals("GHS 350.00", volumeText.text.toString())

        val byTypeContainer = reportsActivity.findViewById<LinearLayout>(R.id.by_type_container)
        assertEquals(2, byTypeContainer.childCount)

        // Verify SyncBackupActivity launches and updates backup/audit records on share backup
        val syncActivity = Robolectric.buildActivity(SyncBackupActivity::class.java).setup().get()
        repeat(10) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        val pendingText = syncActivity.findViewById<TextView>(R.id.sync_pending_text)
        assertTrue(pendingText.text.toString().contains("2 tx"))

        syncActivity.findViewById<MaterialButton>(R.id.share_json_backup_button).performClick()
        repeat(15) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(25)
        }

        val backupHistory = syncActivity.findViewById<LinearLayout>(R.id.backup_history_container)
        assertTrue(backupHistory.childCount >= 1)
        val launchedShare = shadowOf(syncActivity).nextStartedActivity
        assertNotNull(launchedShare)
    }

    @Test
    fun `navigation menu items open ReportsActivity and SyncBackupActivity cleanly`() {
        val mainActivity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        ShadowLooper.idleMainLooper()

        val mainToolbar = mainActivity.findViewById<MaterialToolbar>(R.id.topAppBar)
        mainToolbar.menu.performIdentifierAction(R.id.action_reports, 0)
        ShadowLooper.idleMainLooper()
        assertEquals(
            ReportsActivity::class.java.name,
            shadowOf(mainActivity).nextStartedActivity?.component?.className
        )

        mainToolbar.menu.performIdentifierAction(R.id.action_sync_backup, 0)
        ShadowLooper.idleMainLooper()
        assertEquals(
            SyncBackupActivity::class.java.name,
            shadowOf(mainActivity).nextStartedActivity?.component?.className
        )

        val historyActivity = Robolectric.buildActivity(TransactionHistoryActivity::class.java).setup().get()
        ShadowLooper.idleMainLooper()
        val historyToolbar = historyActivity.findViewById<MaterialToolbar>(R.id.topAppBar)
        historyToolbar.menu.performIdentifierAction(R.id.action_open_reports, 0)
        ShadowLooper.idleMainLooper()
        assertEquals(
            ReportsActivity::class.java.name,
            shadowOf(historyActivity).nextStartedActivity?.component?.className
        )
    }

    @Test
    fun `csv export neutralizes spreadsheet formula prefixes while keeping phone numbers readable`() {
        assertEquals("'=CMD|' /C calc'!A0", ReportExportGenerator.escapeCsv("=CMD|' /C calc'!A0"))
        assertEquals("'@SUM(1+1)", ReportExportGenerator.escapeCsv("@SUM(1+1)"))
        assertEquals("'+1+1", ReportExportGenerator.escapeCsv("+1+1"))
        assertEquals("'-2+3", ReportExportGenerator.escapeCsv("-2+3"))
        assertEquals("'\tformula", ReportExportGenerator.escapeCsv("\tformula"))
        assertEquals("+233244123456", ReportExportGenerator.escapeCsv("+233244123456"))
        assertEquals("123.45", ReportExportGenerator.escapeCsv("123.45"))
    }

    @Test
    fun `backup manager bounded stream reader rejects oversized input without reading past limit`() {
        val manager = BackupManager(
            workflowDao = inMemoryDb.workflowDao(),
            contactDao = inMemoryDb.contactDao(),
            limitDao = inMemoryDb.limitDao(),
            transactionDao = inMemoryDb.transactionDao(),
            backupRecordDao = inMemoryDb.backupRecordDao(),
            auditLogDao = inMemoryDb.auditLogDao()
        )
        val ok = manager.readTextWithLimit(java.io.StringReader("{\"ok\":true}"), 32)
        assertEquals("{\"ok\":true}", ok)

        val oversized = manager.readTextWithLimit(java.io.StringReader("x".repeat(64)), 32)
        assertEquals(null, oversized)
    }
}
