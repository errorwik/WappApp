package com.example.wapp

import android.content.Context
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase1RobolectricTest {

    private lateinit var context: Context
    private lateinit var app: WappApplication

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context as WappApplication
        context.getSharedPreferences("customs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("transactions", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("wapp_migration_state", Context.MODE_PRIVATE).edit().clear().commit()
        UssdAccessibilityService.reset()
        runBlocking {
            app.ensureInitialized()
            app.container.workflowRepository.getCustomWorkflowsOnce().forEach {
                app.container.workflowRepository.deleteCustomWorkflow(it.stableId())
            }
            app.container.transactionRepository.clearAll()
        }
    }

    @Test
    fun `ussd view model step sequences match specification`() {
        val vm = UssdViewModel()

        val cashIn = vm.getCashInSteps("100", "0244123456")
        assertEquals(listOf("3", "1", "0244123456", "0244123456", "100"), cashIn.take(5).map { it.value })
        assertEquals(StepType.PIN, cashIn.last().type)

        val cashOut = vm.getCashOutSteps("100", "0244123456")
        assertEquals(listOf("2", "1", "0244123456", "0244123456", "100"), cashOut.take(5).map { it.value })
        assertEquals(StepType.PIN, cashOut.last().type)

        val airtime = vm.getAirtimeSteps("10", "0244123456")
        assertEquals(listOf("5", "1", "5", "10", "0244123456", "0244123456"), airtime.take(6).map { it.value })
        assertEquals(StepType.PIN, airtime.last().type)

        val merchant = vm.getPayMerchantSteps("50", "123456")
        assertEquals(listOf("1", "1", "123456", "123456", "50"), merchant.take(5).map { it.value })
        assertEquals(StepType.REFERENCE, merchant[5].type)
        assertEquals(StepType.PIN, merchant[6].type)
    }

    @Test
    fun `main activity keeps views and restricts phone input to numbers and plus`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertNotNull(activity.findViewById(R.id.amount_edit))
        assertNotNull(activity.findViewById(R.id.phone_edit))
        assertNotNull(activity.findViewById(R.id.cash_in_button))
        assertNotNull(activity.findViewById(R.id.cash_out_button))
        assertNotNull(activity.findViewById(R.id.airtime_button))
        assertNotNull(activity.findViewById(R.id.pay_merchant_button))
        assertNotNull(activity.findViewById(R.id.custom_ussd_button))
        assertNotNull(activity.findViewById(R.id.create_custom_button))

        val phoneEdit = activity.findViewById<EditText>(R.id.phone_edit)
        assertEquals(
            android.text.InputType.TYPE_CLASS_PHONE,
            phoneEdit.inputType and android.text.InputType.TYPE_MASK_CLASS
        )
        phoneEdit.setText("+233244123456")
        assertEquals("+233244123456", phoneEdit.text.toString())

        // DigitsKeyListener should reject alphabetic characters
        val listener = phoneEdit.keyListener as android.text.InputFilter
        val filtered = listener.filter("abc0244xyz", 0, 10, android.text.SpannableStringBuilder(), 0, 0)
        assertEquals("0244", filtered?.toString() ?: "")
    }

    @Test
    fun `custom ussd handles backwards selection and stale editing id on delete`() = runBlocking {
        app.container.workflowRepository.saveCustomWorkflow(
            id = "id-1",
            name = "First",
            ussdCode = "*171#",
            stepsString = "1, 1, <phoneNumber>",
            sim = 0,
            isStepByStep = true
        )
        Thread.sleep(10)
        app.container.workflowRepository.saveCustomWorkflow(
            id = "id-2",
            name = "Second",
            ussdCode = "*171#",
            stepsString = "3, 1, <amount>",
            sim = 0,
            isStepByStep = true
        )

        val activity = Robolectric.buildActivity(CustomUssdActivity::class.java).setup().get()
        repeat(10) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(25)
        }

        val stepsEdit = activity.findViewById<EditText>(R.id.steps_edit)
        stepsEdit.setText("3, 1, ")
        stepsEdit.setSelection(6, 3) // backwards selection: start > end
        activity.insertPlaceholder("<phoneNumber>")
        assertTrue(stepsEdit.text.toString().contains("<phoneNumber>"))

        val savedList = activity.findViewById<LinearLayout>(R.id.saved_ussd_list)
        assertEquals(2, savedList.childCount)

        // Second is newest (ordered by updatedAt DESC -> child 0); First is child 1
        val secondItemView = savedList.getChildAt(0)
        val firstItemView = savedList.getChildAt(1)
        secondItemView.performClick()

        firstItemView.findViewById<Button>(R.id.delete_button).performClick()
        val confirmDialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        confirmDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
        repeat(10) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(25)
        }

        // Update Second without overwriting or crashing
        activity.findViewById<EditText>(R.id.name_edit).setText("Second Updated")
        activity.findViewById<Button>(R.id.save_button).performClick()
        repeat(10) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(25)
        }

        val updatedList = app.container.workflowRepository.getCustomWorkflowsOnce()
        assertEquals(1, updatedList.size)
        assertEquals("id-2", updatedList[0].stableId())
        assertEquals("Second Updated", updatedList[0].name)
    }

    @Test
    fun `transaction repository detects 10 minute duplicate`() = runBlocking {
        val repo = app.container.transactionRepository
        repo.savePendingTransaction(
            type = "Cash In",
            number = "0244123456",
            amountPesewas = 10000L,
            simSlot = 0,
            description = "Cash In to 0244123456 @ GHS 100.00"
        )
        assertTrue(
            repo.hasRecentDuplicate(
                type = "Cash In",
                number = "0244123456",
                amountPesewas = 10000L
            )
        )
        assertFalse(
            repo.hasRecentDuplicate(
                type = "Cash Out",
                number = "0244123456",
                amountPesewas = 10000L
            )
        )
    }
}
