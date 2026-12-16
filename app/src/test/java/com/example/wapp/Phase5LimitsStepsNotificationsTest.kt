package com.example.wapp

import android.app.NotificationManager
import android.content.Context
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.wapp.data.local.LegacyDataMigrator
import com.example.wapp.data.local.WappDatabase
import com.example.wapp.data.local.entity.TransactionEntity
import com.example.wapp.data.repository.LimitRepository
import com.example.wapp.data.repository.LimitRepository.EnforcementMode
import com.example.wapp.data.repository.LimitRepository.LimitEvaluationResult
import com.example.wapp.data.repository.LimitRepository.LimitPeriod
import com.example.wapp.data.repository.WorkflowRepository
import com.example.wapp.security.DisplaySecurityHelper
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
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase5LimitsStepsNotificationsTest {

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
    fun `display security helper preserves Robolectric FLAG_SECURE while LoginActivity renders visibly`() {
        assertFalse(DisplaySecurityHelper.isStreamingVirtualDisplayHost())

        val loginActivity = Robolectric.buildActivity(LoginActivity::class.java).setup().get()
        val signInBtn = loginActivity.findViewById<Button>(R.id.google_sign_in_button)
        assertNotNull(signInBtn)
        assertEquals(View.VISIBLE, signInBtn.visibility)

        val detailActivity = Robolectric.buildActivity(TransactionDetailActivity::class.java).create().get()
        assertEquals(0, detailActivity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
    }

    @Test
    fun `limit repository evaluates per-tx, daily, weekly, monthly limits ignoring failed and cancelled`() = runTest {
        val repo = LimitRepository(inMemoryDb.limitDao(), inMemoryDb.transactionDao())
        val now = 1_750_000_000_000L

        repo.saveLimit(
            businessId = "local",
            transactionType = "Cash In",
            perTransactionMaxPesewas = 200_00L,
            dailyMaxPesewas = 300_00L,
            weeklyMaxPesewas = 500_00L,
            monthlyMaxPesewas = 1_000_00L,
            enforcementMode = EnforcementMode.BLOCK
        )

        // Failed & Cancelled transactions must NOT eat into daily/weekly/monthly quota
        inMemoryDb.transactionDao().insertTransaction(
            TransactionEntity(
                id = UUID.randomUUID().toString(),
                businessId = "local",
                type = "Cash In",
                number = "0244123456",
                amountPesewas = 900_00L,
                description = "Failed Cash In",
                status = TransactionStatus.FAILED,
                timestampMillis = now - 60_000L
            )
        )
        inMemoryDb.transactionDao().insertTransaction(
            TransactionEntity(
                id = UUID.randomUUID().toString(),
                businessId = "local",
                type = "Cash In",
                number = "0244123456",
                amountPesewas = 900_00L,
                description = "Cancelled Cash In",
                status = TransactionStatus.CANCELLED,
                timestampMillis = now - 30_000L
            )
        )

        // Within all limits when only failed/cancelled exist
        val allowed = repo.evaluateTransactionLimit("local", "Cash In", 150_00L, now)
        assertTrue(allowed is LimitEvaluationResult.Allowed)

        // Record successful Cash In of 200 GHS today
        inMemoryDb.transactionDao().insertTransaction(
            TransactionEntity(
                id = UUID.randomUUID().toString(),
                businessId = "local",
                type = "Cash In",
                number = "0244123456",
                amountPesewas = 200_00L,
                description = "Success Cash In",
                status = TransactionStatus.SUCCESS,
                timestampMillis = now - 10_000L
            )
        )

        // Attempting another 150 GHS fits per-tx (200 max) but exceeds Daily (200 + 150 = 350 > 300)
        val blocked = repo.evaluateTransactionLimit("local", "Cash In", 150_00L, now)
        assertTrue(blocked is LimitEvaluationResult.Blocked)
        val breaches = (blocked as LimitEvaluationResult.Blocked).breaches
        assertEquals(1, breaches.size)
        assertEquals(LimitPeriod.DAILY, breaches.first().period)

        // Switching to WARN mode yields Warning instead of Blocked
        repo.saveLimit(
            businessId = "local",
            transactionType = "Cash In",
            perTransactionMaxPesewas = 200_00L,
            dailyMaxPesewas = 300_00L,
            weeklyMaxPesewas = 500_00L,
            monthlyMaxPesewas = 1_000_00L,
            enforcementMode = EnforcementMode.WARN
        )
        val warn = repo.evaluateTransactionLimit("local", "Cash In", 250_00L, now)
        assertTrue(warn is LimitEvaluationResult.Warning)
        val warnPeriods = (warn as LimitEvaluationResult.Warning).breaches.map { it.period }
        assertTrue(warnPeriods.contains(LimitPeriod.PER_TRANSACTION))
        assertTrue(warnPeriods.contains(LimitPeriod.DAILY))
    }

    @Test
    fun `legacy data migrator imports shared preference limits into room limit table`() = runTest {
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putInt("limit_cash_in", 450)
            .putInt("limit_airtime", 50)
            .commit()

        val migrator = LegacyDataMigrator(
            context = context,
            workflowDao = inMemoryDb.workflowDao(),
            transactionDao = inMemoryDb.transactionDao(),
            limitDao = inMemoryDb.limitDao(),
            migrationPrefsName = "test_limit_mig_${System.nanoTime()}"
        )
        migrator.migrateIfNeeded()
        migrator.migrateIfNeeded()

        val cashInRule = inMemoryDb.limitDao().getLimitForType("local", "Cash In")
        assertNotNull(cashInRule)
        assertEquals(45_000L, cashInRule?.perTransactionMaxPesewas)

        val airtimeRule = inMemoryDb.limitDao().getLimitForType("local", "Airtime")
        assertNotNull(airtimeRule)
        assertEquals(5_000L, airtimeRule?.perTransactionMaxPesewas)
    }

    @Test
    fun `limits activity saves decimal GHS limits with BLOCK enforcement`() {
        val activity = Robolectric.buildActivity(LimitsActivity::class.java).setup().get()
        repeat(10) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        activity.findViewById<EditText>(R.id.perTxMaxEdit).setText("150.50")
        activity.findViewById<EditText>(R.id.dailyMaxEdit).setText("500")
        activity.findViewById<EditText>(R.id.weeklyMaxEdit).setText("2000")
        activity.findViewById<EditText>(R.id.monthlyMaxEdit).setText("5000")
        activity.findViewById<RadioButton>(R.id.enforcementBlockRadio).isChecked = true

        activity.findViewById<Button>(R.id.saveLimitRuleButton).performClick()
        repeat(10) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        val saved = runBlocking { app.container.limitRepository.getLimitForType("local", "Cash In") }
        assertEquals(15_050L, saved.perTransactionMaxPesewas)
        assertEquals(50_000L, saved.dailyMaxPesewas)
        assertEquals(200_000L, saved.weeklyMaxPesewas)
        assertEquals(500_000L, saved.monthlyMaxPesewas)
        assertEquals(EnforcementMode.BLOCK.name, saved.enforcementMode)

        val summaryContainer = activity.findViewById<LinearLayout>(R.id.limitsSummaryContainer)
        assertEquals(5, summaryContainer.childCount)
    }

    @Test
    fun `custom ussd activity edits and resets built-in workflows and syncs visual step builder`() {
        val activity = Robolectric.buildActivity(CustomUssdActivity::class.java).setup().get()
        repeat(10) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        val defaultList = activity.findViewById<LinearLayout>(R.id.default_flows_list)
        assertEquals(4, defaultList.childCount)

        // Sorted alphabetically by name ASC: [0]=Airtime, [1]=Cash In, [2]=Cash Out, [3]=Pay Merchant
        val cashInCard = defaultList.getChildAt(1)
        cashInCard.findViewById<MaterialButton>(R.id.delete_button).performClick()
        ShadowLooper.idleMainLooper()

        val stepsEdit = activity.findViewById<EditText>(R.id.steps_edit)
        val visualContainer = activity.findViewById<LinearLayout>(R.id.visual_steps_container)
        assertEquals(6, visualContainer.childCount)

        // Add manual step via visual builder button
        activity.findViewById<Button>(R.id.add_manual_step_btn).performClick()
        assertEquals(7, visualContainer.childCount)
        assertTrue(stepsEdit.text.toString().endsWith("<manual>"))

        // Reorder: Move Step 2 Up
        visualContainer.getChildAt(1).findViewById<MaterialButton>(R.id.visual_step_up_btn).performClick()
        assertTrue(stepsEdit.text.toString().startsWith("1, 3,"))

        // Save customized default flow
        activity.findViewById<Button>(R.id.save_button).performClick()
        repeat(10) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        val resolvedModified = runBlocking {
            app.container.workflowRepository.resolveDefaultTransactionSteps(
                transactionType = "Cash In",
                amount = "20",
                number = "0244123456",
                fallbackSteps = emptyList()
            )
        }
        assertEquals("1", resolvedModified.second.first().value)

        // Built-in default workflow must NOT be deletable via deleteCustomWorkflow
        runBlocking { app.container.workflowRepository.deleteCustomWorkflow("default_cash_in") }
        val stillExists = runBlocking { app.container.workflowRepository.getDefaultWorkflowsOnce() }
        assertEquals(4, stillExists.size)

        // Reload and Reset back to *171# Default
        defaultList.getChildAt(1).performClick()
        ShadowLooper.idleMainLooper()
        val resetBtn = activity.findViewById<Button>(R.id.reset_default_flow_btn)
        assertEquals(View.VISIBLE, resetBtn.visibility)
        resetBtn.performClick()

        val confirmDialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        confirmDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
        repeat(10) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        val expectedOriginal = WorkflowRepository.defaultSystemWorkflows()
            .first { it.id == "default_cash_in" }.stepsString
        assertEquals(expectedOriginal, stepsEdit.text.toString())
    }

    @Test
    fun `notification helper creates channels, posts alerts, and respects toggle preferences`() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowManager = shadowOf(manager)

        // On API 33+, denied permission skips posting safely without crashing
        assertFalse(WappNotificationHelper.hasNotificationPermission(context))
        WappNotificationHelper.notifyTransactionOutcome(
            context = context,
            transactionId = "tx_denied",
            type = "Cash In",
            amountPesewas = 1000L,
            number = "0244123456",
            status = TransactionStatus.SUCCESS
        )
        assertEquals(0, shadowManager.allNotifications.size)

        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(WappNotificationHelper.hasNotificationPermission(context))

        WappNotificationHelper.notifyTransactionOutcome(
            context = context,
            transactionId = "tx_100",
            type = "Cash In",
            amountPesewas = 12500L,
            number = "0244123456",
            status = TransactionStatus.SUCCESS
        )
        assertNotNull(manager.getNotificationChannel(WappNotificationHelper.CHANNEL_TRANSACTIONS))
        assertNotNull(manager.getNotificationChannel(WappNotificationHelper.CHANNEL_ALERTS))
        assertEquals(1, shadowManager.allNotifications.size)

        WappNotificationHelper.notifyLimitBreach(
            context = context,
            type = "Cash Out",
            isBlocked = true,
            summary = "Daily limit exceeded"
        )
        assertEquals(2, shadowManager.allNotifications.size)

        // Disable both notification toggles and ensure no new notifications post
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putBoolean(WappNotificationHelper.KEY_NOTIFY_TX_RESULT, false)
            .putBoolean(WappNotificationHelper.KEY_NOTIFY_LIMIT_BREACH, false)
            .commit()

        WappNotificationHelper.notifyTransactionOutcome(
            context = context,
            transactionId = "tx_101",
            type = "Airtime",
            amountPesewas = 1000L,
            number = "0244123456",
            status = TransactionStatus.FAILED
        )
        WappNotificationHelper.notifyLimitBreach(
            context = context,
            type = "Airtime",
            isBlocked = false,
            summary = "Per-tx exceeded"
        )
        assertEquals(2, shadowManager.allNotifications.size)
    }
}
