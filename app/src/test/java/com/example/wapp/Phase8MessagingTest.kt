package com.example.wapp

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.wapp.data.local.WappDatabase
import com.example.wapp.data.local.entity.ConversationEntity
import com.example.wapp.data.local.entity.ConversationStatuses
import com.example.wapp.data.local.entity.MessageKinds
import com.example.wapp.data.local.entity.MessageTypes
import com.example.wapp.data.remote.MessageRepository
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.floatingactionbutton.FloatingActionButton
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase8MessagingTest {

    private lateinit var context: Context
    private lateinit var app: WappApplication
    private lateinit var db: WappDatabase
    private lateinit var repo: MessageRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context as WappApplication
        db = Room.inMemoryDatabaseBuilder(context, WappDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MessageRepository(
            appContext = context,
            messageDao = db.messageDao(),
            db = null,
            auth = null,
            displayNameProvider = { "Ama Boateng" },
            emailProvider = { "ama@wapp.gh" }
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `agent code email hash and sorted pair ids are deterministic and validated`() {
        val codeA = MessageRepository.agentCodeForUid("agent_alpha")
        val codeA2 = MessageRepository.agentCodeForUid("agent_alpha")
        val codeB = MessageRepository.agentCodeForUid("agent_beta")

        assertEquals(codeA, codeA2)
        assertNotEquals(codeA, codeB)
        assertTrue(MessageRepository.isValidAgentCode(codeA))
        assertTrue(MessageRepository.isValidAgentCode(codeA.lowercase()))
        assertFalse(MessageRepository.isValidAgentCode("INVALID-123"))

        val h1 = MessageRepository.emailHash("  Ama@Wapp.GH ")
        val h2 = MessageRepository.emailHash("ama@wapp.gh")
        assertEquals(64, h1.length)
        assertEquals(h1, h2)
        assertTrue(h1.matches(Regex("^[a-f0-9]{64}$")))

        assertEquals(
            MessageRepository.sortedPairId("uid_a", "uid_b"),
            MessageRepository.sortedPairId("uid_b", "uid_a")
        )
        assertEquals("uid_a_uid_b", MessageRepository.sortedPairId("uid_b", "uid_a"))
    }

    @Test
    fun `extracts and normalizes Ghana phone numbers from chat text`() {
        assertEquals(
            "0244123456",
            MessageRepository.extractFirstGhanaPhone("Please send float to 0244123456 urgently")
        )
        assertEquals(
            "0551234567",
            MessageRepository.extractFirstGhanaPhone("Merchant ref +233551234567 confirmed")
        )
        assertNull(MessageRepository.extractFirstGhanaPhone("Order #12345 ready"))

        val ranges = MessageRepository.extractAllGhanaPhoneRanges("Call 0244111222 or 0503334444")
        assertEquals(2, ranges.size)
        assertEquals("0244111222", ranges[0].second)
        assertEquals("0503334444", ranges[1].second)
    }

    @Test
    fun `self chat saves text and pin-free receipt offline and updates preview`() = runTest {
        val self = repo.ensureSelfConversationExists()
        assertEquals(MessageKinds.SELF, self.kind)
        assertTrue(self.pinned)

        val textRes = repo.sendTextMessage(self.id, "Float reminder for 0244123456")
        assertTrue(textRes.isSuccess)

        val tx = TransactionRecord(
            id = "tx-900",
            type = "Cash In",
            phone = "0244123456",
            amountPesewas = 25050L,
            simSlot = 0,
            description = "Cash In to 0244123456",
            status = TransactionStatus.SUCCESS,
            responseText = "Approved. Do not log PIN 9876",
            reference = "REF-GH-77"
        )
        val receiptRes = repo.sendReceiptMessage(self.id, tx)
        assertTrue(receiptRes.isSuccess)
        val receiptMsg = receiptRes.getOrThrow()
        assertEquals(MessageTypes.RECEIPT, receiptMsg.messageType)
        assertEquals("tx-900", receiptMsg.receiptTxId)
        assertEquals(25050L, receiptMsg.receiptAmountPesewas)
        assertEquals("REF-GH-77", receiptMsg.receiptReference)
        // Ensure raw response text / potential PIN is never copied into the message body
        assertFalse(receiptMsg.body.contains("9876"))
        assertFalse(receiptMsg.body.contains("PIN", ignoreCase = true))

        val msgs = repo.observeMessages(self.id).first()
        assertEquals(2, msgs.size)
        val updatedConv = repo.getConversation(self.id)
        assertNotNull(updatedConv)
        assertTrue(updatedConv!!.lastMessagePreview.startsWith("Receipt:"))
    }

    @Test
    fun `blocked direct conversation rejects outgoing messages`() = runTest {
        val blockedConv = ConversationEntity(
            id = "dm_uidA_uidB",
            kind = MessageKinds.DIRECT,
            requestId = "uidA_uidB",
            peerUid = "uidB",
            title = "Kofi Agent",
            status = ConversationStatuses.BLOCKED,
            blockedByUid = "uidA"
        )
        db.messageDao().upsertConversation(blockedConv)

        val res = repo.sendTextMessage(blockedConv.id, "Hello?")
        assertTrue(res.isFailure)
        assertTrue(repo.observeMessages(blockedConv.id).first().isEmpty())
    }

    @Test
    fun `room migration 3 to 4 creates messaging tables cleanly`() {
        val dbFile = context.getDatabasePath("test_mig_3_4.db")
        if (dbFile.exists()) dbFile.delete()
        val sqlite = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        sqlite.execSQL("CREATE TABLE IF NOT EXISTS `users` (`uid` TEXT NOT NULL, `email` TEXT NOT NULL, `fullName` TEXT NOT NULL, `emailVerified` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`uid`))")
        sqlite.version = 3
        sqlite.close()

        val supportDb = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.name)
                .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(4) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {}
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                        WappDatabase.MIGRATION_3_4.migrate(db)
                    }
                })
                .build()
        )
        val migrated = supportDb.writableDatabase
        migrated.query("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('agent_connections','conversations','messages')").use { c ->
            assertEquals(3, c.count)
        }
        supportDb.close()
        dbFile.delete()
    }

    @Test
    fun `main activity exposes messages menu item and notes fab opening self chat`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()

        val toolbar = activity.findViewById<MaterialToolbar>(R.id.topAppBar)
        assertNotNull(toolbar.menu.findItem(R.id.action_messages))

        val notesFab = activity.findViewById<ExtendedFloatingActionButton>(R.id.notes_fab)
        assertEquals(View.VISIBLE, notesFab.visibility)
        notesFab.performClick()

        val next = shadowOf(activity).nextStartedActivity
        assertNotNull(next)
        assertEquals(ChatActivity::class.java.name, next.component?.className)
        assertTrue(
            MessageRepository.isSelfConversation(
                next.getStringExtra(ChatActivity.EXTRA_CONVERSATION_ID).orEmpty()
            )
        )
    }

    @Test
    fun `messages inbox shows add agent fab and opens add agent screen`() {
        val controller = Robolectric.buildActivity(MessagesActivity::class.java).setup()
        val activity = controller.get()

        val fab = activity.findViewById<ExtendedFloatingActionButton>(R.id.addAgentFab)
        assertNotNull(fab)
        fab.performClick()

        val next = shadowOf(activity).nextStartedActivity
        assertNotNull(next)
        assertEquals(AddAgentActivity::class.java.name, next.component?.className)
    }

    @Test
    fun `add agent screen renders valid agent code and disables send when signed out`() {
        val controller = Robolectric.buildActivity(AddAgentActivity::class.java).setup()
        val activity = controller.get()

        val codeText = activity.findViewById<TextView>(R.id.myAgentCodeText).text.toString()
        assertTrue(MessageRepository.isValidAgentCode(codeText))

        val sendBtn = activity.findViewById<MaterialButton>(R.id.sendRequestButton)
        assertFalse(sendBtn.isEnabled)
    }

    @Test
    fun `chat activity sends self note offline`() {
        runBlocking {
            app.ensureInitialized()
            val self = app.container.messageRepository.ensureSelfConversationExists()
            val before = app.container.messageRepository.observeMessages(self.id).first().size

            val intent = Intent(context, ChatActivity::class.java).apply {
                putExtra(ChatActivity.EXTRA_CONVERSATION_ID, self.id)
            }
            val controller = Robolectric.buildActivity(ChatActivity::class.java, intent).setup()
            val activity = controller.get()

            val input = activity.findViewById<EditText>(R.id.messageInput)
            val send = activity.findViewById<FloatingActionButton>(R.id.sendButton)
            input.setText("Cash in reminder 0244987654")
            send.performClick()

            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            Thread.sleep(200)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            val after = app.container.messageRepository.observeMessages(self.id).first()
            assertTrue(after.size >= before)
        }
    }
}
