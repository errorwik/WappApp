package com.example.wapp

import android.content.Intent
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.wapp.data.local.entity.ConversationEntity
import com.example.wapp.data.local.entity.ConversationStatuses
import com.example.wapp.data.local.entity.MessageEntity
import com.example.wapp.data.local.entity.MessageKinds
import com.example.wapp.data.local.entity.MessageSyncStates
import com.example.wapp.data.local.entity.MessageTypes
import com.example.wapp.data.remote.MessageRepository
import com.example.wapp.databinding.ActivityChatBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChatActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CONVERSATION_ID = "extra_conversation_id"
    }

    private lateinit var binding: ActivityChatBinding
    private lateinit var app: WappApplication
    private lateinit var adapter: ChatAdapter
    private var conversationId: String = MessageRepository.SELF_LOCAL_ID
    private var currentConversation: ConversationEntity? = null
    private var currentMessages: List<MessageEntity> = emptyList()
    private var isSelfChat: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        com.example.wapp.security.DisplaySecurityHelper.applySensitiveWindowFlagIfPhysicalDevice(window)
        super.onCreate(savedInstanceState)
        binding = ActivityChatBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication

        ViewCompat.setOnApplyWindowInsetsListener(binding.chatRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val requestedId = intent.getStringExtra(EXTRA_CONVERSATION_ID)?.trim().orEmpty()
        conversationId = requestedId.ifEmpty { app.container.messageRepository.activeSelfConversationId() }
        isSelfChat = MessageRepository.isSelfConversation(conversationId)

        binding.topAppBar.setNavigationOnClickListener { finish() }
        binding.topAppBar.inflateMenu(R.menu.menu_chat)
        com.example.wapp.ui.ToolbarMenuHelper.styleToolbarMenu(this, binding.topAppBar)
        binding.topAppBar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_clear_notes -> {
                    confirmClearSelfNotes()
                    true
                }
                R.id.action_block_agent -> {
                    confirmBlockAgent()
                    true
                }
                R.id.action_unblock_agent -> {
                    unblockCurrentAgent()
                    true
                }
                else -> false
            }
        }

        val myUid = app.container.messageRepository.currentUid() ?: "local"
        adapter = ChatAdapter(
            myUid = myUid,
            onUsePhoneInCashIn = { phone -> openMainWithPhone(phone) },
            onViewReceipt = { txId -> openReceiptDetail(txId) },
            onLongPressMessage = { msg -> confirmDeleteMessage(msg) }
        )

        val lm = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.messagesRecyclerView.layoutManager = lm
        binding.messagesRecyclerView.adapter = adapter

        binding.sendButton.setOnClickListener { sendCurrentText() }
        binding.attachReceiptButton.setOnClickListener { openReceiptPickerSheet() }
        binding.messageInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendCurrentText()
                true
            } else {
                false
            }
        }
        binding.loadOlderButton.setOnClickListener { loadOlder() }

        lifecycleScope.launch {
            app.ensureInitialized()
            if (isSelfChat) {
                val self = app.container.messageRepository.ensureSelfConversationExists()
                conversationId = self.id
            }
            app.container.messageRepository.flushPendingMessages()
            app.container.messageRepository.markConversationRead(conversationId)
            observeThread()
        }
    }

    private fun observeThread() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.container.messageRepository.startMessageListener(conversationId)
                launch {
                    app.container.messageRepository.observeConversation(conversationId).collect { conv ->
                        currentConversation = conv
                        renderHeaderAndLockState(conv)
                    }
                }
                launch {
                    app.container.messageRepository.observeMessages(conversationId, 100).collect { msgs ->
                        val hadCount = currentMessages.size
                        currentMessages = msgs
                        adapter.submitList(msgs) {
                            if (msgs.size > hadCount && msgs.isNotEmpty()) {
                                binding.messagesRecyclerView.scrollToPosition(msgs.lastIndex)
                            }
                        }
                        renderEmptyState(msgs.isEmpty())
                        if (!isSelfChat && msgs.any { !it.isRead && it.senderUid != (app.container.messageRepository.currentUid() ?: "local") }) {
                            app.container.messageRepository.markConversationRead(conversationId)
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch {
            app.ensureInitialized()
            app.container.messageRepository.flushPendingMessages()
        }
    }

    override fun onStop() {
        app.container.messageRepository.stopMessageListener()
        super.onStop()
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        app.container.appLockManager.recordUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    private fun renderHeaderAndLockState(conv: ConversationEntity?) {
        val myUid = app.container.messageRepository.currentUid()
        if (isSelfChat) {
            binding.topAppBar.title = getString(R.string.self_chat_title)
            binding.topAppBar.subtitle = getString(
                if (myUid != null) R.string.self_chat_subtitle_synced else R.string.self_chat_subtitle_offline
            )
            binding.blockedBanner.visibility = View.GONE
            binding.composerContainer.visibility = View.VISIBLE
            binding.topAppBar.menu.findItem(R.id.action_clear_notes)?.isVisible = true
            binding.topAppBar.menu.findItem(R.id.action_block_agent)?.isVisible = false
            binding.topAppBar.menu.findItem(R.id.action_unblock_agent)?.isVisible = false
            return
        }

        binding.topAppBar.title = conv?.title?.ifBlank { getString(R.string.messages_title) }
            ?: getString(R.string.messages_title)
        val isBlocked = conv?.status == ConversationStatuses.BLOCKED
        binding.topAppBar.subtitle = getString(
            if (isBlocked) R.string.chat_status_blocked else R.string.chat_status_connected
        )
        binding.blockedBanner.visibility = if (isBlocked) View.VISIBLE else View.GONE
        binding.composerContainer.visibility = if (isBlocked) View.GONE else View.VISIBLE
        binding.topAppBar.menu.findItem(R.id.action_clear_notes)?.isVisible = false
        binding.topAppBar.menu.findItem(R.id.action_block_agent)?.isVisible = !isBlocked
        binding.topAppBar.menu.findItem(R.id.action_unblock_agent)?.isVisible =
            isBlocked && conv.blockedByUid == myUid
    }

    private fun renderEmptyState(isEmpty: Boolean) {
        binding.emptyChatLayout.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.loadOlderButton.visibility =
            if (!isSelfChat && currentMessages.size >= MessageRepository.DEFAULT_PAGE_SIZE) {
                View.VISIBLE
            } else {
                View.GONE
            }
        if (isEmpty) {
            binding.emptyChatIcon.setImageResource(
                if (isSelfChat) R.drawable.ic_bookmark else R.drawable.ic_lock_shield
            )
            binding.emptyChatText.setText(
                if (isSelfChat) R.string.chat_empty_self else R.string.chat_empty_direct
            )
        }
    }

    private fun sendCurrentText() {
        val text = binding.messageInput.text?.toString().orEmpty()
        if (text.isBlank()) return
        binding.messageInput.text?.clear()
        lifecycleScope.launch {
            val res = app.container.messageRepository.sendTextMessage(conversationId, text)
            if (res.isFailure) {
                Toast.makeText(
                    this@ChatActivity,
                    res.exceptionOrNull()?.localizedMessage ?: "Unable to send message",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun loadOlder() {
        val oldest = currentMessages.firstOrNull()?.clientSentAtMillis ?: return
        lifecycleScope.launch {
            val res = app.container.messageRepository.loadOlderMessages(conversationId, oldest)
            if (res.getOrDefault(0) == 0) {
                binding.loadOlderButton.visibility = View.GONE
            }
        }
    }

    private fun openReceiptPickerSheet() {
        lifecycleScope.launch {
            val recent = app.container.transactionRepository.getTransactionsOnce().take(30)
            val sheet = BottomSheetDialog(this@ChatActivity)
            val sheetView = layoutInflater.inflate(R.layout.dialog_pick_receipt, null)
            val recycler = sheetView.findViewById<RecyclerView>(R.id.receiptPickerRecyclerView)
            val emptyText = sheetView.findViewById<TextView>(R.id.emptyPickerText)

            if (recent.isEmpty()) {
                recycler.visibility = View.GONE
                emptyText.visibility = View.VISIBLE
            } else {
                recycler.layoutManager = LinearLayoutManager(this@ChatActivity)
                recycler.adapter = ReceiptPickerAdapter(recent) { selectedTx ->
                    sheet.dismiss()
                    lifecycleScope.launch {
                        val res = app.container.messageRepository.sendReceiptMessage(conversationId, selectedTx)
                        if (res.isFailure) {
                            Toast.makeText(
                                this@ChatActivity,
                                res.exceptionOrNull()?.localizedMessage ?: "Could not share receipt",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
            sheet.setContentView(sheetView)
            sheet.show()
        }
    }

    private fun openMainWithPhone(phone: String) {
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                putExtra(ContactsActivity.EXTRA_SELECTED_PHONE, phone)
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        )
    }

    private fun openReceiptDetail(txId: String) {
        if (txId.isBlank()) return
        startActivity(
            Intent(this, TransactionDetailActivity::class.java).apply {
                putExtra(TransactionDetailActivity.EXTRA_TRANSACTION_ID, txId)
            }
        )
    }

    private fun confirmDeleteMessage(msg: MessageEntity) {
        val myUid = app.container.messageRepository.currentUid() ?: "local"
        if (!isSelfChat && msg.senderUid != myUid) return
        AlertDialog.Builder(this)
            .setTitle(R.string.btn_delete_message)
            .setMessage("Delete this message?")
            .setPositiveButton(R.string.btn_delete_message) { _, _ ->
                lifecycleScope.launch {
                    app.container.messageRepository.deleteMessage(conversationId, msg.id)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmClearSelfNotes() {
        AlertDialog.Builder(this)
            .setTitle(R.string.confirm_clear_notes_title)
            .setMessage(R.string.confirm_clear_notes_msg)
            .setPositiveButton(R.string.btn_clear_self_notes) { _, _ ->
                lifecycleScope.launch {
                    val dao = app.container.database.messageDao()
                    dao.deleteMessagesForConversation(conversationId)
                    dao.updateConversationPreview(
                        conversationId = conversationId,
                        senderUid = app.container.messageRepository.currentUid() ?: "local",
                        preview = getString(R.string.self_chat_empty_preview),
                        sentAtMillis = 0L,
                        updatedAt = System.currentTimeMillis()
                    )
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmBlockAgent() {
        val reqId = currentConversation?.requestId?.takeIf { it.isNotBlank() } ?: return
        val name = currentConversation?.title?.ifBlank { "this agent" } ?: "this agent"
        AlertDialog.Builder(this)
            .setTitle(R.string.confirm_block_title)
            .setMessage(getString(R.string.confirm_block_msg, name))
            .setPositiveButton(R.string.btn_block_agent) { _, _ ->
                lifecycleScope.launch {
                    val res = app.container.messageRepository.blockPeer(reqId)
                    Toast.makeText(
                        this@ChatActivity,
                        if (res.isSuccess) getString(R.string.agent_blocked_toast)
                        else res.exceptionOrNull()?.localizedMessage ?: "Failed to block agent",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun unblockCurrentAgent() {
        val reqId = currentConversation?.requestId?.takeIf { it.isNotBlank() } ?: return
        lifecycleScope.launch {
            val res = app.container.messageRepository.unblockPeer(reqId)
            Toast.makeText(
                this@ChatActivity,
                if (res.isSuccess) getString(R.string.agent_unblocked_toast)
                else res.exceptionOrNull()?.localizedMessage ?: "Failed to unblock",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private class ChatAdapter(
        private val myUid: String,
        private val onUsePhoneInCashIn: (String) -> Unit,
        private val onViewReceipt: (String) -> Unit,
        private val onLongPressMessage: (MessageEntity) -> Unit
    ) : ListAdapter<MessageEntity, RecyclerView.ViewHolder>(DIFF) {

        override fun getItemViewType(position: Int): Int {
            return if (getItem(position).messageType == MessageTypes.RECEIPT) TYPE_RECEIPT else TYPE_TEXT
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == TYPE_RECEIPT) {
                ReceiptVH(
                    inflater.inflate(R.layout.item_message_receipt, parent, false),
                    myUid,
                    onUsePhoneInCashIn,
                    onViewReceipt,
                    onLongPressMessage
                )
            } else {
                TextVH(
                    inflater.inflate(R.layout.item_message_text, parent, false),
                    myUid,
                    onUsePhoneInCashIn,
                    onLongPressMessage
                )
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val item = getItem(position)
            if (holder is ReceiptVH) holder.bind(item)
            else if (holder is TextVH) holder.bind(item)
        }

        class TextVH(
            itemView: View,
            private val myUid: String,
            private val onUsePhoneInCashIn: (String) -> Unit,
            private val onLongPressMessage: (MessageEntity) -> Unit
        ) : RecyclerView.ViewHolder(itemView) {
            private val root: LinearLayout = itemView.findViewById(R.id.messageRowRoot)
            private val bubble: LinearLayout = itemView.findViewById(R.id.bubbleContainer)
            private val bodyText: TextView = itemView.findViewById(R.id.messageBodyText)
            private val useBtn: MaterialButton = itemView.findViewById(R.id.useInCashInButton)
            private val timeText: TextView = itemView.findViewById(R.id.messageTimeText)
            private val statusIcon: ImageView = itemView.findViewById(R.id.messageStatusIcon)

            fun bind(msg: MessageEntity) {
                val ctx = itemView.context
                val isMine = msg.senderUid == myUid || msg.senderUid == "local"
                val maxBubblePx = (ctx.resources.displayMetrics.widthPixels * 0.72f).toInt()
                bodyText.maxWidth = maxBubblePx

                root.gravity = if (isMine) Gravity.END else Gravity.START
                bubble.setBackgroundResource(
                    if (isMine) R.drawable.bg_msg_bubble_out else R.drawable.bg_msg_bubble_in
                )

                val phoneRanges = MessageRepository.extractAllGhanaPhoneRanges(msg.body)
                if (phoneRanges.isNotEmpty()) {
                    val spannable = SpannableString(msg.body)
                    val linkColor = ContextCompat.getColor(ctx, R.color.wapp_blue_accent)
                    for ((range, normalized) in phoneRanges) {
                        spannable.setSpan(
                            object : ClickableSpan() {
                                override fun onClick(widget: View) {
                                    onUsePhoneInCashIn(normalized)
                                }

                                override fun updateDrawState(ds: TextPaint) {
                                    super.updateDrawState(ds)
                                    ds.color = linkColor
                                    ds.isUnderlineText = true
                                }
                            },
                            range.first,
                            range.last + 1,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                    bodyText.text = spannable
                    bodyText.movementMethod = LinkMovementMethod.getInstance()
                    useBtn.visibility = View.VISIBLE
                    val firstPhone = phoneRanges.first().second
                    useBtn.setOnClickListener { onUsePhoneInCashIn(firstPhone) }
                } else {
                    bodyText.text = msg.body
                    bodyText.movementMethod = null
                    useBtn.visibility = View.GONE
                }

                timeText.text = formatTime(msg.clientSentAtMillis)
                bindStatusIcon(statusIcon, isMine, msg)
                bubble.setOnLongClickListener {
                    onLongPressMessage(msg)
                    true
                }
            }
        }

        class ReceiptVH(
            itemView: View,
            private val myUid: String,
            private val onUsePhoneInCashIn: (String) -> Unit,
            private val onViewReceipt: (String) -> Unit,
            private val onLongPressMessage: (MessageEntity) -> Unit
        ) : RecyclerView.ViewHolder(itemView) {
            private val root: LinearLayout = itemView.findViewById(R.id.receiptRowRoot)
            private val card: LinearLayout = itemView.findViewById(R.id.receiptBubbleContainer)
            private val titleText: TextView = itemView.findViewById(R.id.receiptTitleText)
            private val statusChip: TextView = itemView.findViewById(R.id.receiptStatusChip)
            private val amountText: TextView = itemView.findViewById(R.id.receiptAmountText)
            private val detailsText: TextView = itemView.findViewById(R.id.receiptDetailsText)
            private val viewBtn: MaterialButton = itemView.findViewById(R.id.viewReceiptButton)
            private val useBtn: MaterialButton = itemView.findViewById(R.id.useNumberButton)
            private val timeText: TextView = itemView.findViewById(R.id.receiptTimeText)
            private val syncIcon: ImageView = itemView.findViewById(R.id.receiptSyncIcon)

            fun bind(msg: MessageEntity) {
                val ctx = itemView.context
                val isMine = msg.senderUid == myUid || msg.senderUid == "local"
                root.gravity = if (isMine) Gravity.END else Gravity.START

                titleText.text = msg.receiptType.ifBlank { "MoMo Receipt" }
                val status = msg.receiptStatus.ifBlank { "RECORDED" }
                statusChip.text = status
                when (status) {
                    TransactionStatus.SUCCESS.name -> {
                        statusChip.setBackgroundColor(ContextCompat.getColor(ctx, R.color.wapp_status_success_bg))
                        statusChip.setTextColor(ContextCompat.getColor(ctx, R.color.wapp_status_success))
                    }
                    TransactionStatus.FAILED.name, TransactionStatus.CANCELLED.name -> {
                        statusChip.setBackgroundColor(ContextCompat.getColor(ctx, R.color.wapp_status_failed_bg))
                        statusChip.setTextColor(ContextCompat.getColor(ctx, R.color.wapp_status_failed))
                    }
                    else -> {
                        statusChip.setBackgroundColor(ContextCompat.getColor(ctx, R.color.wapp_status_pending_bg))
                        statusChip.setTextColor(ContextCompat.getColor(ctx, R.color.wapp_status_pending))
                    }
                }
                amountText.text = "GHS ${InputValidator.formatPesewas(msg.receiptAmountPesewas)}"
                detailsText.text = buildString {
                    if (msg.receiptNumber.isNotBlank()) append("Number: ${msg.receiptNumber}")
                    if (msg.receiptReference.isNotBlank()) {
                        if (isNotEmpty()) append("\n")
                        append("Ref: ${msg.receiptReference}")
                    }
                    if (isEmpty()) append(msg.body)
                }

                viewBtn.visibility = if (msg.receiptTxId.isNotBlank()) View.VISIBLE else View.GONE
                viewBtn.setOnClickListener { onViewReceipt(msg.receiptTxId) }

                val usablePhone = MessageRepository.extractFirstGhanaPhone(msg.receiptNumber)
                if (usablePhone != null) {
                    useBtn.visibility = View.VISIBLE
                    useBtn.setOnClickListener { onUsePhoneInCashIn(usablePhone) }
                } else {
                    useBtn.visibility = View.GONE
                }

                timeText.text = formatTime(msg.clientSentAtMillis)
                bindStatusIcon(syncIcon, isMine, msg)
                card.setOnLongClickListener {
                    onLongPressMessage(msg)
                    true
                }
            }
        }

        companion object {
            private const val TYPE_TEXT = 1
            private const val TYPE_RECEIPT = 2

            private val DIFF = object : DiffUtil.ItemCallback<MessageEntity>() {
                override fun areItemsTheSame(a: MessageEntity, b: MessageEntity) = a.id == b.id
                override fun areContentsTheSame(a: MessageEntity, b: MessageEntity) = a == b
            }

            private fun formatTime(millis: Long): String {
                return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(millis))
            }

            private fun bindStatusIcon(icon: ImageView, isMine: Boolean, msg: MessageEntity) {
                if (!isMine) {
                    icon.visibility = View.GONE
                    return
                }
                icon.visibility = View.VISIBLE
                when {
                    msg.syncState == MessageSyncStates.WAITING -> icon.setImageResource(R.drawable.ic_schedule)
                    msg.readByPeer -> icon.setImageResource(R.drawable.ic_done_all)
                    else -> icon.setImageResource(R.drawable.ic_check)
                }
            }
        }
    }

    private class ReceiptPickerAdapter(
        private val items: List<TransactionRecord>,
        private val onPick: (TransactionRecord) -> Unit
    ) : RecyclerView.Adapter<ReceiptPickerAdapter.VH>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_message_receipt, parent, false)
            return VH(view, onPick)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(items[position])
        }

        override fun getItemCount(): Int = items.size

        class VH(itemView: View, private val onPick: (TransactionRecord) -> Unit) :
            RecyclerView.ViewHolder(itemView) {
            private val titleText: TextView = itemView.findViewById(R.id.receiptTitleText)
            private val statusChip: TextView = itemView.findViewById(R.id.receiptStatusChip)
            private val amountText: TextView = itemView.findViewById(R.id.receiptAmountText)
            private val detailsText: TextView = itemView.findViewById(R.id.receiptDetailsText)
            private val viewBtn: MaterialButton = itemView.findViewById(R.id.viewReceiptButton)
            private val useBtn: MaterialButton = itemView.findViewById(R.id.useNumberButton)
            private val timeText: TextView = itemView.findViewById(R.id.receiptTimeText)
            private val syncIcon: ImageView = itemView.findViewById(R.id.receiptSyncIcon)

            fun bind(tx: TransactionRecord) {
                titleText.text = tx.type
                statusChip.text = tx.status.name
                amountText.text = "GHS ${InputValidator.formatPesewas(tx.amountPesewas)}"
                detailsText.text = buildString {
                    append(tx.phone.ifBlank { "-" })
                    if (tx.reference.isNotBlank()) append(" · Ref: ${tx.reference}")
                }
                viewBtn.text = itemView.context.getString(R.string.btn_attach_receipt)
                useBtn.visibility = View.GONE
                syncIcon.visibility = View.GONE
                timeText.text = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
                    .format(Date(tx.timestampMillis))
                viewBtn.setOnClickListener { onPick(tx) }
                itemView.setOnClickListener { onPick(tx) }
            }
        }
    }
}
