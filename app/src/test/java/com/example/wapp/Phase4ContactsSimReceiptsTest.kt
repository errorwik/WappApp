package com.example.wapp

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.SearchView
import androidx.recyclerview.widget.RecyclerView
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.wapp.data.local.LegacyDataMigrator
import com.example.wapp.data.local.RecentNumbersStore
import com.example.wapp.data.local.WappDatabase
import com.example.wapp.data.local.entity.ContactEntity
import com.example.wapp.data.local.entity.TransactionResponseEntity
import com.example.wapp.data.remote.BusinessPermissions
import com.example.wapp.data.remote.BusinessRole
import com.example.wapp.data.remote.BusinessSession
import com.example.wapp.data.repository.ContactRepository
import com.example.wapp.data.repository.TransactionRepository
import com.example.wapp.data.repository.TransactionRepository.DateRangeFilter
import com.example.wapp.data.repository.TransactionRepository.StatusFilter
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.chip.Chip
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
class Phase4ContactsSimReceiptsTest {

    private lateinit var context: Context
    private lateinit var app: WappApplication
    private lateinit var inMemoryDb: WappDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context as WappApplication
        context.getSharedPreferences("phones", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("wapp_migration_state", Context.MODE_PRIVATE).edit().clear().commit()
        app.container.sessionPrefs.clearSession()
        app.container.recentNumbersStore.clearAll()

        inMemoryDb = Room.inMemoryDatabaseBuilder(context, WappDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        runBlocking {
            app.ensureInitialized()
            app.container.transactionRepository.clearAll()
            app.container.contactRepository.getContactsOnce("local").forEach {
                app.container.contactRepository.deleteContact(it.id)
            }
        }
    }

    @After
    fun tearDown() {
        inMemoryDb.close()
    }

    @Test
    fun `sim slot helper returns fallback labels and attaches dial extras`() {
        val sims = SimSlotHelper.getAvailableSims(context)
        assertEquals(2, sims.size)
        assertEquals(0, sims[0].slotIndex)
        assertEquals(1, sims[1].slotIndex)

        val intent = SimSlotHelper.buildCallIntent(context, "*171#", simSlot = 1)
        assertEquals(Intent.ACTION_CALL, intent.action)
        assertEquals(Uri.parse("tel:${Uri.encode("*171#")}"), intent.data)
        assertEquals(1, intent.getIntExtra("com.android.phone.extra.slot", -1))
        assertEquals(1, intent.getIntExtra("simSlot", -1))
        assertEquals(1, intent.getIntExtra("slot_id", -1))
    }

    @Test
    fun `contact repository validates, normalizes, deduplicates, and filters`() = runTest {
        val repo = ContactRepository(inMemoryDb.contactDao())

        val badName = repo.saveContact("local", "   ", "0244123456")
        assertTrue(badName is ContactRepository.SaveResult.ValidationError)

        val badPhone = repo.saveContact("local", "Kwame", "123")
        assertTrue(badPhone is ContactRepository.SaveResult.ValidationError)

        val first = repo.saveContact("local", "Kwame Mensah", "+233244123456", "Regular Cash In")
        assertTrue(first is ContactRepository.SaveResult.Success)
        val saved = (first as ContactRepository.SaveResult.Success).contact
        assertEquals("0244123456", saved.phone)

        // Saving same number again updates rather than duplicating
        val duplicatePhone = repo.saveContact("local", "Kwame M.", "0244123456", "VIP")
        assertTrue(duplicatePhone is ContactRepository.SaveResult.Success)

        val merchant = repo.saveContact("local", "Shoprite Merchant", "556677", "Till")
        assertTrue(merchant is ContactRepository.SaveResult.Success)

        val all = repo.getContactsOnce("local")
        assertEquals(2, all.size)
        assertEquals(1, repo.filterContacts(all, "vip").size)
        assertEquals(1, repo.filterContacts(all, "556677").size)
    }

    @Test
    fun `legacy migrator imports saved phones without duplication`() = runTest {
        val gson = Gson()
        context.getSharedPreferences("phones", Context.MODE_PRIVATE)
            .edit()
            .putString("list", gson.toJson(listOf("+233244111222", "bad", "123456")))
            .commit()

        val migrator = LegacyDataMigrator(
            context = context,
            workflowDao = inMemoryDb.workflowDao(),
            transactionDao = inMemoryDb.transactionDao(),
            gson = gson,
            migrationPrefsName = "test_phones_mig_${System.nanoTime()}",
            contactDao = inMemoryDb.contactDao()
        )
        migrator.migrateIfNeeded()
        migrator.migrateIfNeeded()

        val contacts = inMemoryDb.contactDao().getContactsOnce("local")
        assertEquals(2, contacts.size)
        assertTrue(contacts.any { it.phone == "0244111222" })
        assertTrue(contacts.any { it.phone == "123456" })
    }

    @Test
    fun `transaction repository filters by status, date, query and computes summary in pesewas`() {
        val now = 1_750_000_000_000L
        val records = listOf(
            TransactionRecord(
                id = "t1",
                type = "Cash In",
                phone = "0244123456",
                amountPesewas = 12550L,
                description = "Cash In to 0244123456 @ GHS 125.50",
                status = TransactionStatus.SUCCESS,
                responseText = "Successful Financial Transaction Id: TXN99881",
                timestampMillis = now - 60_000L
            ),
            TransactionRecord(
                id = "t2",
                type = "Cash Out",
                phone = "0551234567",
                amountPesewas = 5000L,
                description = "Cash Out failed",
                status = TransactionStatus.FAILED,
                timestampMillis = now - (3L * 24 * 60 * 60 * 1000L)
            ),
            TransactionRecord(
                id = "t3",
                type = "Airtime",
                phone = "0209998888",
                amountPesewas = 2000L,
                description = "Airtime pending",
                status = TransactionStatus.UNKNOWN,
                timestampMillis = now - (15L * 24 * 60 * 60 * 1000L)
            )
        )

        val successOnly = TransactionRepository.filterTransactions(
            records, statusFilter = StatusFilter.SUCCESS, nowMillis = now
        )
        assertEquals(listOf("t1"), successOnly.map { it.id })

        val failedOnly = TransactionRepository.filterTransactions(
            records, statusFilter = StatusFilter.FAILED, nowMillis = now
        )
        assertEquals(listOf("t2"), failedOnly.map { it.id })

        val last7Days = TransactionRepository.filterTransactions(
            records, dateFilter = DateRangeFilter.LAST_7_DAYS, nowMillis = now
        )
        assertEquals(listOf("t1", "t2"), last7Days.map { it.id })

        val queryMatch = TransactionRepository.filterTransactions(
            records, query = "TXN99881", nowMillis = now
        )
        assertEquals(listOf("t1"), queryMatch.map { it.id })

        val summary = TransactionRepository.computeSummary(records)
        assertEquals(3, summary.totalCount)
        assertEquals(1, summary.successCount)
        assertEquals(12550L, summary.totalSuccessPesewas)
    }

    @Test
    fun `receipt generator extracts reference, masks pin steps, and creates valid pdf`() {
        val record = TransactionRecord(
            id = "abcdef12-3456-7890-abcd-ef1234567890",
            type = "Cash In",
            phone = "0244123456",
            amountPesewas = 25075L,
            simSlot = 0,
            description = "Cash In to 0244123456 @ GHS 250.75",
            status = TransactionStatus.SUCCESS,
            responseText = "Cash In of GHS250.75 successful. Financial Transaction Id: 882311094.",
            timestampMillis = 1_750_000_000_000L,
            network = "MTN Ghana"
        )
        val steps = listOf(
            TransactionResponseEntity(
                id = "s1",
                transactionId = record.id,
                stepIndex = 0,
                stepType = StepType.AUTO,
                promptText = "1) Transfer\n3) Cash In",
                selectionSent = "3"
            ),
            TransactionResponseEntity(
                id = "s2",
                transactionId = record.id,
                stepIndex = 5,
                stepType = StepType.PIN,
                promptText = "Enter MM PIN",
                selectionSent = null
            )
        )

        val ref = ReceiptGenerator.extractNetworkReference(record.responseText)
        assertEquals("882311094", ref)

        val plainText = ReceiptGenerator.buildPlainTextReceipt(
            record = record,
            businessName = "Accra Central MoMo",
            operatorLabel = "Ama Agent",
            responses = steps
        )
        assertTrue(plainText.contains("Accra Central MoMo"))
        assertTrue(plainText.contains("GHS 250.75"))
        assertTrue(plainText.contains("882311094"))
        assertTrue(plainText.contains("[Manual entry - not recorded]"))

        val pdfFile = ReceiptGenerator.generatePdfReceipt(
            context = context,
            record = record,
            businessName = "Accra Central MoMo",
            operatorLabel = "Ama Agent",
            responses = steps
        )
        assertTrue(pdfFile.exists())
        val bytes = pdfFile.readBytes()
        assertTrue(bytes.size > 100)
        assertEquals("%PDF", String(bytes.copyOfRange(0, 4)))

        val uri = ReceiptGenerator.getShareablePdfUri(context, pdfFile)
        assertEquals("content", uri.scheme)
    }

    @Test
    fun `contacts activity supports picker selection returning phone number`() = runBlocking {
        app.container.contactRepository.saveContact(
            businessId = "local",
            name = "Kofi Broker",
            rawPhone = "0244888999",
            description = "Agent"
        )

        val launchIntent = Intent(context, ContactsActivity::class.java).apply {
            putExtra(ContactsActivity.EXTRA_PICKER_MODE, true)
        }
        val controller = Robolectric.buildActivity(ContactsActivity::class.java, launchIntent).setup()
        val activity = controller.get()
        repeat(10) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        val recycler = activity.findViewById<RecyclerView>(R.id.contactsRecyclerView)
        assertEquals(1, recycler.adapter?.itemCount)

        recycler.measure(400, 800)
        recycler.layout(0, 0, 400, 800)
        val row = recycler.findViewHolderForAdapterPosition(0)?.itemView
        assertNotNull(row)
        row!!.findViewById<Button>(R.id.contact_use_button).performClick()

        val shadow = shadowOf(activity)
        assertEquals(Activity.RESULT_OK, shadow.resultCode)
        assertEquals("0244888999", shadow.resultIntent.getStringExtra(ContactsActivity.EXTRA_SELECTED_PHONE))
        assertTrue(activity.isFinishing)
    }

    @Test
    fun `history activity filters chips, hides clear for operator, and opens detail receipt`() = runBlocking {
        app.container.sessionPrefs.saveSession(
            BusinessSession(
                uid = "op-1",
                email = "operator@wapp.gh",
                fullName = "Ama Operator",
                emailVerified = true,
                businessId = "local",
                businessName = "Accra Hub",
                ownerUid = "admin-1",
                role = BusinessRole.OPERATOR,
                permissions = BusinessPermissions.OPERATOR_DEFAULTS,
                active = true
            )
        )

        val txSuccess = app.container.transactionRepository.savePendingTransaction(
            type = "Cash In",
            number = "0244123456",
            amountPesewas = 10000L,
            simSlot = 0,
            description = "Cash In to 0244123456 @ GHS 100.00"
        )
        app.container.transactionRepository.updateTransactionStatus(
            txSuccess.id, TransactionStatus.SUCCESS, "Successful TxnId: 777111"
        )

        val txUnknown = app.container.transactionRepository.savePendingTransaction(
            type = "Cash Out",
            number = "0552223334",
            amountPesewas = 5000L,
            simSlot = 1,
            description = "Cash Out from 0552223334 @ GHS 50.00"
        )
        app.container.transactionRepository.updateTransactionStatus(
            txUnknown.id, TransactionStatus.UNKNOWN, "Network response unclear"
        )

        val historyActivity = Robolectric.buildActivity(TransactionHistoryActivity::class.java).setup().get()
        repeat(10) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        // Operator cannot see Clear History menu item
        val toolbar = historyActivity.findViewById<MaterialToolbar>(R.id.topAppBar)
        assertFalse(toolbar.menu.findItem(R.id.action_clear_history).isVisible)

        val recycler = historyActivity.findViewById<RecyclerView>(R.id.transactionRecyclerView)
        assertEquals(2, recycler.adapter?.itemCount)

        // Filter to Success only
        historyActivity.findViewById<Chip>(R.id.chipStatusSuccess).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(1, recycler.adapter?.itemCount)

        // Filter back to All and click first row to open TransactionDetailActivity
        historyActivity.findViewById<Chip>(R.id.chipStatusAll).performClick()
        ShadowLooper.idleMainLooper()
        recycler.measure(400, 800)
        recycler.layout(0, 0, 400, 800)
        recycler.findViewHolderForAdapterPosition(0)?.itemView?.performClick()

        val startedIntent = shadowOf(historyActivity).nextStartedActivity
        assertNotNull(startedIntent)
        assertEquals(TransactionDetailActivity::class.java.name, startedIntent.component?.className)
    }

    @Test
    fun `transaction detail activity allows manual resolution of unknown transaction`() = runBlocking {
        val tx = app.container.transactionRepository.savePendingTransaction(
            type = "Cash In",
            number = "0244123456",
            amountPesewas = 8000L,
            simSlot = 0,
            description = "Cash In to 0244123456 @ GHS 80.00"
        )
        app.container.transactionRepository.updateTransactionStatus(
            tx.id, TransactionStatus.UNKNOWN, "Timed out"
        )
        app.container.transactionRepository.recordPromptStep(
            tx.id, 5, StepType.PIN, "Enter MoMo PIN", "4321"
        )

        val detailIntent = Intent(context, TransactionDetailActivity::class.java).apply {
            putExtra(TransactionDetailActivity.EXTRA_TRANSACTION_ID, tx.id)
        }
        val activity = Robolectric.buildActivity(TransactionDetailActivity::class.java, detailIntent).setup().get()
        repeat(10) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        val resolveContainer = activity.findViewById<LinearLayout>(R.id.manualResolveContainer)
        assertEquals(View.VISIBLE, resolveContainer.visibility)

        // Ensure PIN value was never rendered in steps audit container
        val stepsContainer = activity.findViewById<LinearLayout>(R.id.stepsAuditContainer)
        assertEquals(1, stepsContainer.childCount)
        val header = stepsContainer.getChildAt(0).findViewById<TextView>(R.id.stepHeaderText).text.toString()
        assertFalse(header.contains("4321"))

        // Mark Successful manually
        activity.findViewById<Button>(R.id.markSuccessButton).performClick()
        val dialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
        repeat(10) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        val updated = app.container.transactionRepository.getTransactionById(tx.id)
        assertEquals(TransactionStatus.SUCCESS, updated?.status)
    }

    @Test
    fun `recent numbers store normalizes, deduplicates, sorts newest first, and isolates workspaces`() {
        val store = RecentNumbersStore(context)
        store.clearAll()

        assertEquals(null, store.recordNumber("biz_a", "12")) // invalid
        assertEquals("0244123456", store.recordNumber("biz_a", "+233244123456", "Cash In", nowMillis = 100L))
        assertEquals("0551112223", store.recordNumber("biz_a", "0551112223", "Airtime", nowMillis = 200L))
        // Duplicate increments count & moves to top
        assertEquals("0244123456", store.recordNumber("biz_a", "0244123456", "", nowMillis = 300L))
        // Different workspace stays isolated
        assertEquals("556677", store.recordNumber("biz_b", "556677", "Pay Merchant", nowMillis = 400L))

        val bizA = store.getRecentNumbers("biz_a")
        assertEquals(2, bizA.size)
        assertEquals("0244123456", bizA[0].phone)
        assertEquals(2, bizA[0].useCount)
        assertEquals("Cash In", bizA[0].label)
        assertEquals("0551112223", bizA[1].phone)

        val bizB = store.getRecentNumbers("biz_b")
        assertEquals(listOf("556677"), bizB.map { it.phone })
    }

    @Test
    fun `autocomplete adapter hides recent numbers below 5 digits, recalls at 5th digit, and caps at 6 suggestions`() {
        val store = RecentNumbersStore(context)
        store.clearAll()

        // Record 7 matching recent numbers starting with 02441
        val phones = listOf(
            "0244100001",
            "0244100002",
            "0244100003",
            "0244100004",
            "0244100005",
            "0244100006",
            "0244100007"
        )
        phones.forEachIndexed { idx, p ->
            store.recordNumber("local", p, "Recent $idx", nowMillis = (idx + 1) * 1000L)
        }

        val adapter = ContactAutoCompleteAdapter(context)
        adapter.updateContacts(
            listOf(
                ContactEntity(
                    id = "c1",
                    businessId = "local",
                    name = "Kwame Agent",
                    phone = "0244100007",
                    description = "Merchant",
                    updatedAt = 500L
                )
            )
        )
        adapter.updateRecentNumbers(store.getRecentNumbers("local"))

        // Empty query and < 5 chars must NOT expose recent numbers in the field
        assertEquals(0, adapter.count)

        val latchShort = CountDownLatch(1)
        adapter.filter.filter("0244") { latchShort.countDown() }
        assertTrue(latchShort.await(2, TimeUnit.SECONDS))
        ShadowLooper.idleMainLooper()
        assertEquals(0, adapter.count)

        // Entering the 5th digit triggers lookup and returns selectable matches capped at 6
        val latchFive = CountDownLatch(1)
        adapter.filter.filter("02441") { latchFive.countDown() }
        assertTrue(latchFive.await(2, TimeUnit.SECONDS))
        ShadowLooper.idleMainLooper()

        assertEquals(6, adapter.count)
        assertEquals("0244100007", adapter.getItem(0).phone)
        assertTrue(adapter.getItem(0).isContact)
        assertEquals("Kwame Agent · Merchant", adapter.getItem(0).subtitle)
    }

    @Test
    fun `main activity saves first entered number, enforces threshold 5, and recalls at 5th digit`() {
        val mainActivity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        repeat(6) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        val phoneEdit = mainActivity.findViewById<AutoCompleteTextView>(R.id.phone_edit)
        assertEquals(5, phoneEdit.threshold)

        // First entry of a valid number gets saved immediately
        phoneEdit.setText("+233244777888")
        repeat(6) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        val saved = app.container.recentNumbersStore.getRecentNumbers("local")
        assertTrue(saved.any { it.phone == "0244777888" })

        val adapter = phoneEdit.adapter as ContactAutoCompleteAdapter
        // Clear the field for the next entry: when empty, no recent numbers show in the field
        phoneEdit.setText("")
        val emptyLatch = CountDownLatch(1)
        adapter.filter.filter("") { emptyLatch.countDown() }
        assertTrue(emptyLatch.await(2, TimeUnit.SECONDS))
        ShadowLooper.idleMainLooper()
        assertEquals(0, adapter.count)

        val shortLatch = CountDownLatch(1)
        adapter.filter.filter("0244") { shortLatch.countDown() }
        assertTrue(shortLatch.await(2, TimeUnit.SECONDS))
        ShadowLooper.idleMainLooper()
        assertEquals(0, adapter.count)

        // On 5th digit, popup finds the saved number and converts cleanly to complete the field
        val fiveLatch = CountDownLatch(1)
        adapter.filter.filter("02447") { fiveLatch.countDown() }
        assertTrue(fiveLatch.await(2, TimeUnit.SECONDS))
        ShadowLooper.idleMainLooper()

        assertTrue(adapter.count >= 1)
        assertEquals("0244777888", adapter.getItem(0).phone)
        assertEquals("0244777888", adapter.filter.convertResultToString(adapter.getItem(0)).toString())
    }

    @Test
    fun `search boxes in history and contacts activate input from anywhere in the search box`() {
        val historyActivity = Robolectric.buildActivity(TransactionHistoryActivity::class.java).setup().get()
        val historySearch = historyActivity.findViewById<SearchView>(R.id.searchView)
        assertFalse(historySearch.isIconified)
        historySearch.clearFocus()
        historySearch.performClick()
        val historyInput = historySearch.findViewById<EditText>(androidx.appcompat.R.id.search_src_text)
        assertTrue(historyInput.hasFocus())

        val contactsActivity = Robolectric.buildActivity(ContactsActivity::class.java).setup().get()
        val contactsSearch = contactsActivity.findViewById<SearchView>(R.id.searchView)
        assertFalse(contactsSearch.isIconified)
        contactsSearch.clearFocus()
        contactsSearch.findViewById<View>(androidx.appcompat.R.id.search_plate).performClick()
        val contactsInput = contactsSearch.findViewById<EditText>(androidx.appcompat.R.id.search_src_text)
        assertTrue(contactsInput.hasFocus())
    }

    @Test
    fun `custom ussd picker popup shows modern card list, filters workflows, and launches run confirmation`() = runBlocking {
        app.container.workflowRepository.saveCustomWorkflow(null, "Float Balance", "*171#", "6, <pin>", 0, true)
        app.container.workflowRepository.saveCustomWorkflow(null, "Commission Check", "*171#", "7, 2, <pin>", 1, true)
        app.container.workflowRepository.saveCustomWorkflow(null, "EVD Topup", "*171#", "3, 1, <phoneNumber>, <amount>, <pin>", 0, true)

        val mainActivity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        repeat(6) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        mainActivity.findViewById<Button>(R.id.custom_ussd_button).performClick()
        repeat(8) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)
        assertTrue(dialog.isShowing)

        val recycler = dialog.findViewById<RecyclerView>(R.id.custom_ussd_picker_recycler)
        assertEquals(3, recycler.adapter?.itemCount)

        // Filter via the search edit box inside the popup
        val searchEdit = dialog.findViewById<EditText>(R.id.custom_ussd_picker_search_edit)
        assertEquals(View.VISIBLE, dialog.findViewById<View>(R.id.custom_ussd_picker_search_box).visibility)
        searchEdit.setText("Commission")
        ShadowLooper.idleMainLooper()
        assertEquals(1, recycler.adapter?.itemCount)

        // Measure, layout, and tap the filtered workflow card to run it
        recycler.measure(400, 800)
        recycler.layout(0, 0, 400, 800)
        val holder = recycler.findViewHolderForAdapterPosition(0)
        assertNotNull(holder)
        assertEquals("Commission Check", holder!!.itemView.findViewById<TextView>(R.id.picker_ussd_name).text.toString())
        assertEquals("SIM 2", holder.itemView.findViewById<TextView>(R.id.picker_ussd_sim_badge).text.toString())
        holder.itemView.performClick()
        repeat(8) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        // Confirmation dialog appears after picking workflow
        val confirmDialog = ShadowDialog.getLatestDialog()
        assertNotNull(confirmDialog)
        assertTrue(confirmDialog !== dialog)
        assertTrue(confirmDialog.isShowing)
    }
}
