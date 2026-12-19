package com.example.wapp

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.widget.Button
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.wapp.data.backup.BackupManager
import com.example.wapp.data.local.WappDatabase
import com.example.wapp.data.repository.ReportsRepository
import com.example.wapp.data.repository.TransactionRepository
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase7HardeningRegressionTest {

    private lateinit var context: Context
    private lateinit var app: WappApplication
    private lateinit var inMemoryDb: WappDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context as WappApplication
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
    fun `manifest permissions, backup flags, and app metadata meet Play policy and hardening standards`() {
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS or PackageManager.GET_ACTIVITIES or PackageManager.GET_PROVIDERS
        )

        val appLabel = context.getString(R.string.app_name)
        assertTrue(appLabel.length <= 30)
        assertFalse(appLabel.contains("free", ignoreCase = true))

        val requested = pkgInfo.requestedPermissions?.toSet() ?: emptySet()
        assertFalse(requested.contains(Manifest.permission.READ_EXTERNAL_STORAGE))
        assertFalse(requested.contains(Manifest.permission.WRITE_EXTERNAL_STORAGE))
        assertFalse(requested.contains(Manifest.permission.READ_MEDIA_IMAGES))
        assertFalse(requested.contains(Manifest.permission.READ_MEDIA_VIDEO))
        assertTrue(requested.contains(Manifest.permission.CALL_PHONE))
        assertTrue(requested.contains(Manifest.permission.READ_PHONE_STATE))

        val appFlags = context.applicationInfo.flags
        assertEquals(0, appFlags and android.content.pm.ApplicationInfo.FLAG_ALLOW_BACKUP)

        val activityNames = pkgInfo.activities?.map { it.name }?.toSet() ?: emptySet()
        assertTrue(activityNames.contains(LoginActivity::class.java.name))
        assertTrue(activityNames.contains(MainActivity::class.java.name))
        assertTrue(activityNames.contains(ReportsActivity::class.java.name))
        assertTrue(activityNames.contains(SyncBackupActivity::class.java.name))
        assertTrue(activityNames.contains(HelpGuideActivity::class.java.name))
        assertTrue(activityNames.contains(LimitsActivity::class.java.name))
    }

    @Test
    fun `help guide activity launches from MainActivity and SettingsActivity and opens system setup screens`() {
        val main = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        ShadowLooper.idleMainLooper()
        main.findViewById<MaterialToolbar>(R.id.topAppBar).menu.performIdentifierAction(R.id.action_help_guide, 0)
        ShadowLooper.idleMainLooper()
        assertEquals(HelpGuideActivity::class.java.name, shadowOf(main).nextStartedActivity?.component?.className)

        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        ShadowLooper.idleMainLooper()
        settings.findViewById<MaterialButton>(R.id.helpGuideButton).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(HelpGuideActivity::class.java.name, shadowOf(settings).nextStartedActivity?.component?.className)

        val guide = Robolectric.buildActivity(HelpGuideActivity::class.java).setup().get()
        ShadowLooper.idleMainLooper()

        guide.findViewById<Button>(R.id.open_accessibility_button).performClick()
        val accIntent = shadowOf(guide).nextStartedActivity
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, accIntent?.action)

        guide.findViewById<Button>(R.id.open_app_info_button).performClick()
        val appInfoIntent = shadowOf(guide).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, appInfoIntent?.action)
        assertTrue(appInfoIntent?.dataString?.contains(context.packageName) == true)
    }

    @Test
    fun `end to end offline agent pipeline preserves pesewas precision and strips PINs across receipt, CSV, PDF, and JSON backup`() = runTest {
        val txRepo = TransactionRepository(inMemoryDb.transactionDao(), inMemoryDb.transactionResponseDao())
        val backupManager = BackupManager(
            workflowDao = inMemoryDb.workflowDao(),
            contactDao = inMemoryDb.contactDao(),
            limitDao = inMemoryDb.limitDao(),
            transactionDao = inMemoryDb.transactionDao(),
            backupRecordDao = inMemoryDb.backupRecordDao(),
            auditLogDao = inMemoryDb.auditLogDao()
        )

        val pending = txRepo.savePendingTransaction(
            type = "Cash In",
            number = "0244123456",
            amountPesewas = 345_75L,
            simSlot = 0,
            description = "Cash In to 0244123456 @ GHS 345.75"
        )
        // Simulate step audit at PIN step with fake sensitive value passed — must NEVER persist
        txRepo.recordPromptStep(pending.id, 4, StepType.PIN, "Enter MoMo PIN", "9876")
        txRepo.updateTransactionStatus(
            pending.id,
            TransactionStatus.SUCCESS,
            "Cash In successful. Financial Transaction Id: MTN554433"
        )

        val savedTx = txRepo.getTransactionById(pending.id)!!
        val steps = txRepo.getResponsesForTransaction(pending.id)
        assertEquals(TransactionStatus.SUCCESS, savedTx.status)
        assertEquals(345_75L, savedTx.amountPesewas)
        assertFalse(steps.any { it.selectionSent == "9876" })

        val plainReceipt = ReceiptGenerator.buildPlainTextReceipt(savedTx, "Accra MoMo", "Agent 1", steps)
        assertFalse(plainReceipt.contains("9876"))
        assertTrue(plainReceipt.contains("GHS 345.75"))

        val report = ReportsRepository.buildReport(listOf(savedTx), ReportsRepository.ReportPeriod.ALL_TIME)
        assertEquals(345_75L, report.totalSuccessPesewas)

        val csv = ReportExportGenerator.buildCsv(report.records)
        assertFalse(csv.contains("9876"))
        assertTrue(csv.contains("345.75"))

        val pdf = ReportExportGenerator.generateSummaryPdf(context, "Accra MoMo", report)
        assertTrue(pdf.exists())
        assertNotNull(ReportExportGenerator.getShareableUri(context, pdf))

        val snapshot = backupManager.createSnapshot("local", "agent_1")
        assertFalse(snapshot.json.contains("9876"))
        assertTrue(snapshot.json.contains("34575"))

        // Clear DB and restore cleanly from JSON backup
        inMemoryDb.transactionDao().deleteAll()
        assertEquals(0, inMemoryDb.transactionDao().getAllTransactionsOnce().size)

        val restored = backupManager.restoreFromJson(snapshot.json, "local", "agent_1")
        assertTrue(restored is BackupManager.RestoreResult.Success)
        val restoredTxs = inMemoryDb.transactionDao().getAllTransactionsOnce()
        assertEquals(1, restoredTxs.size)
        assertEquals(345_75L, restoredTxs.first().amountPesewas)
        assertEquals(TransactionStatus.SUCCESS, restoredTxs.first().status)
    }

    @Test
    fun `provider response matcher resolves unresolved transaction from mobile money sms notification`() {
        ProviderResponseMatcher.clear()
        val now = 1_750_000_000_000L
        ProviderResponseMatcher.registerPendingVerification(
            transactionId = "tx-unknown-1",
            type = "Cash In",
            number = "0244123456",
            amountPesewas = 100_00L,
            nowMillis = now
        )

        // Own app notifications must never self-match
        val selfIgnored = ProviderResponseMatcher.matchNotificationToPending(
            title = "Wapp",
            body = "Cash In successful Financial Transaction Id: 111",
            sourcePackage = "com.example.wapp",
            ownPackage = "com.example.wapp",
            nowMillis = now + 5_000L
        )
        assertEquals(null, selfIgnored)

        // Carrier SMS notification using +233 format still matches 0244123456 and extracts reference
        val outcome = ProviderResponseMatcher.matchNotificationToPending(
            title = "MobileMoney",
            body = "Cash In of GHS100.00 to 233244123456 confirmed. Financial Transaction Id: 88990011",
            sourcePackage = "com.google.android.apps.messaging",
            ownPackage = "com.example.wapp",
            nowMillis = now + 8_000L
        )
        assertNotNull(outcome)
        assertEquals("tx-unknown-1", outcome!!.transactionId)
        assertEquals(TransactionStatus.SUCCESS, outcome.status)
        assertEquals("88990011", outcome.referenceId)
        assertFalse(ProviderResponseMatcher.hasPendingVerifications(now + 9_000L))
    }

    @Test
    fun `double transfer assessment blocks unresolved USSD, warns on success, and allows retries after failure`() = runBlocking {
        val txRepo = TransactionRepository(inMemoryDb.transactionDao(), inMemoryDb.transactionResponseDao())
        val now = System.currentTimeMillis()

        // Explicitly FAILED attempt should NOT block retry
        val failedTx = txRepo.savePendingTransaction(
            type = "Cash In",
            number = "0244123456",
            amountPesewas = 150_00L,
            simSlot = 0,
            description = "Failed Cash In"
        )
        txRepo.updateTransactionStatus(failedTx.id, TransactionStatus.FAILED, "Invalid PIN")
        assertTrue(
            txRepo.assessDoubleTransferRisk("Cash In", "0244123456", 150_00L, nowMillis = now)
                is TransactionRepository.DoubleTransferAssessment.Clear
        )

        // Unresolved (UNKNOWN after USSD closed unexpectedly) must BLOCK retry even if entered as +233...
        val unknownTx = txRepo.savePendingTransaction(
            type = "Cash In",
            number = "0244123456",
            amountPesewas = 150_00L,
            simSlot = 0,
            description = "Cash In to 0244123456 @ GHS 150.00"
        )
        txRepo.updateTransactionStatus(unknownTx.id, TransactionStatus.UNKNOWN, "USSD closed unexpectedly")

        val blocked = txRepo.assessDoubleTransferRisk("Cash In", "+233244123456", 150_00L, nowMillis = now)
        assertTrue(blocked is TransactionRepository.DoubleTransferAssessment.BlockedUnresolved)
        assertEquals(unknownTx.id, (blocked as TransactionRepository.DoubleTransferAssessment.BlockedUnresolved).existing.id)

        // Once resolved as SUCCESS (via SMS notification or manual verification), warns before repeating
        txRepo.updateTransactionStatus(
            unknownTx.id,
            TransactionStatus.SUCCESS,
            "Cash In successful. Financial Transaction Id: MTN12345"
        )
        val warned = txRepo.assessDoubleTransferRisk("Cash In", "0244123456", 150_00L, nowMillis = now)
        assertTrue(warned is TransactionRepository.DoubleTransferAssessment.WarnAlreadySucceeded)
        assertEquals("MTN12345", (warned as TransactionRepository.DoubleTransferAssessment.WarnAlreadySucceeded).existing.reference)
    }

    @Test
    fun `main activity blocks double transfer when previous USSD ended UNKNOWN and routes to receipt verification`() = runBlocking {
        val unresolved = app.container.transactionRepository.savePendingTransaction(
            type = "Cash In",
            number = "0244123456",
            amountPesewas = 100_00L,
            simSlot = 0,
            description = "Cash In to 0244123456 @ GHS 100.00"
        )
        app.container.transactionRepository.updateTransactionStatus(
            unresolved.id,
            TransactionStatus.UNKNOWN,
            "USSD closed after PIN"
        )

        val main = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        repeat(6) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        main.findViewById<android.widget.EditText>(R.id.amount_edit).setText("100")
        main.findViewById<android.widget.EditText>(R.id.phone_edit).setText("0244123456")
        main.findViewById<Button>(R.id.cash_in_button).performClick()

        repeat(8) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(25)
        }

        val dialog = ShadowDialog.getLatestDialog() as? androidx.appcompat.app.AlertDialog
        assertNotNull(dialog)
        val openReceiptBtn = dialog!!.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
        assertEquals(context.getString(R.string.btn_open_receipt_verify), openReceiptBtn.text.toString())
        openReceiptBtn.performClick()
        ShadowLooper.idleMainLooper()

        val startedIntent = shadowOf(main).nextStartedActivity
        assertNotNull(startedIntent)
        assertEquals(TransactionDetailActivity::class.java.name, startedIntent.component?.className)
        assertEquals(unresolved.id, startedIntent.getStringExtra(TransactionDetailActivity.EXTRA_TRANSACTION_ID))
    }

    @Test
    fun `receipt cache pruning deletes expired files and enforces max retention count`() {
        val receiptsDir = java.io.File(context.cacheDir, "receipts").apply { mkdirs() }
        receiptsDir.listFiles()?.forEach { it.delete() }

        val now = 2_000_000_000_000L
        val oldFile = java.io.File(receiptsDir, "old_receipt.pdf").apply {
            writeText("old")
            setLastModified(now - (48L * 60L * 60L * 1000L))
        }
        val keepFiles = (1..4).map { idx ->
            java.io.File(receiptsDir, "fresh_$idx.pdf").apply {
                writeText("fresh $idx")
                setLastModified(now - (idx * 60_000L))
            }
        }

        val deleted = ReceiptGenerator.pruneReceiptCache(
            context = context,
            maxAgeMillis = 24L * 60L * 60L * 1000L,
            maxKeepFiles = 2,
            nowMillis = now
        )
        assertEquals(3, deleted)
        assertFalse(oldFile.exists())
        assertTrue(keepFiles[0].exists())
        assertTrue(keepFiles[1].exists())
        assertFalse(keepFiles[2].exists())
        assertFalse(keepFiles[3].exists())
    }
}
