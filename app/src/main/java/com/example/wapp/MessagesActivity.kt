package com.example.wapp

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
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
import com.example.wapp.data.local.entity.AgentConnectionEntity
import com.example.wapp.data.local.entity.ConnectionStatuses
import com.example.wapp.data.local.entity.ConversationEntity
import com.example.wapp.data.local.entity.ConversationStatuses
import com.example.wapp.data.local.entity.MessageKinds
import com.example.wapp.databinding.ActivityMessagesBinding
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MessagesActivity : AppCompatActivity() {

    private enum class InboxFilter { ALL, TEAM, REQUESTS }

    private lateinit var binding: ActivityMessagesBinding
    private lateinit var app: WappApplication
    private lateinit var conversationsAdapter: ConversationsAdapter
    private lateinit var requestsAdapter: RequestsAdapter

    private var currentFilter: InboxFilter = InboxFilter.ALL
    private var currentQuery: String = ""
    private var latestConversations: List<ConversationEntity> = emptyList()
    private var latestConnections: List<AgentConnectionEntity> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        com.example.wapp.security.DisplaySecurityHelper.applySensitiveWindowFlagIfPhysicalDevice(window)
        super.onCreate(savedInstanceState)
        binding = ActivityMessagesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication

        ViewCompat.setOnApplyWindowInsetsListener(binding.messagesRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.topAppBar.setNavigationOnClickListener { finish() }

        conversationsAdapter = ConversationsAdapter { conv ->
            startActivity(
                Intent(this, ChatActivity::class.java).apply {
                    putExtra(ChatActivity.EXTRA_CONVERSATION_ID, conv.id)
                }
            )
        }
        requestsAdapter = RequestsAdapter(
            myUidProvider = { app.container.messageRepository.currentUid() },
            onPrimaryAction = { req -> handleRequestPrimary(req) },
            onSecondaryAction = { req -> handleRequestSecondary(req) }
        )

        binding.conversationsRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.conversationsRecyclerView.adapter = conversationsAdapter

        SearchViewHelper.enableFullBoxClick(binding.searchView)
        binding.searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                currentQuery = query.orEmpty()
                renderList()
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                currentQuery = newText.orEmpty()
                renderList()
                return true
            }
        })

        binding.filterChipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            currentFilter = when (checkedIds.firstOrNull()) {
                R.id.chipTeam -> InboxFilter.TEAM
                R.id.chipRequests -> InboxFilter.REQUESTS
                else -> InboxFilter.ALL
            }
            renderList()
        }

        val openAddAgent = View.OnClickListener {
            startActivity(Intent(this, AddAgentActivity::class.java))
        }
        binding.addAgentFab.setOnClickListener(openAddAgent)
        binding.emptyAddAgentButton.setOnClickListener(openAddAgent)

        lifecycleScope.launch {
            app.ensureInitialized()
            app.container.messageRepository.ensureSelfConversationExists()
            app.container.messageRepository.flushPendingMessages()
            if (app.container.messageRepository.currentUid() != null) {
                app.container.messageRepository.publishAgentDirectoryProfile()
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.container.messageRepository.startInboxListeners()
                combine(
                    app.container.messageRepository.observeConversations(),
                    app.container.messageRepository.observeConnections()
                ) { conversations, connections ->
                    conversations to connections
                }.collect { (conversations, connections) ->
                    latestConversations = conversations
                    latestConnections = connections
                    updateRequestsChipLabel(connections)
                    renderList()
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

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        app.container.appLockManager.recordUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    private fun updateRequestsChipLabel(connections: List<AgentConnectionEntity>) {
        val pendingIncoming = connections.count {
            it.status == ConnectionStatuses.PENDING && it.incoming
        }
        binding.chipRequests.text = if (pendingIncoming > 0) {
            getString(R.string.filter_msgs_requests_count, pendingIncoming)
        } else {
            getString(R.string.filter_msgs_requests)
        }
    }

    private fun renderList() {
        val q = currentQuery.trim().lowercase(Locale.US)
        if (currentFilter == InboxFilter.REQUESTS) {
            val filtered = latestConnections.filter { conn ->
                q.isEmpty() ||
                    conn.peerName.lowercase(Locale.US).contains(q) ||
                    conn.peerCode.lowercase(Locale.US).contains(q) ||
                    conn.status.lowercase(Locale.US).contains(q)
            }
            if (binding.conversationsRecyclerView.adapter !== requestsAdapter) {
                binding.conversationsRecyclerView.adapter = requestsAdapter
            }
            requestsAdapter.submitList(filtered)
            showEmpty(filtered.isEmpty(), R.string.empty_requests, showAddButton = true)
            return
        }

        val filtered = latestConversations.filter { conv ->
            val matchesTab = when (currentFilter) {
                InboxFilter.ALL -> true
                InboxFilter.TEAM -> conv.kind == MessageKinds.DIRECT
                InboxFilter.REQUESTS -> false
            }
            val matchesQuery = q.isEmpty() ||
                conv.title.lowercase(Locale.US).contains(q) ||
                conv.peerCode.lowercase(Locale.US).contains(q) ||
                conv.lastMessagePreview.lowercase(Locale.US).contains(q)
            matchesTab && matchesQuery
        }
        if (binding.conversationsRecyclerView.adapter !== conversationsAdapter) {
            binding.conversationsRecyclerView.adapter = conversationsAdapter
        }
        conversationsAdapter.submitList(filtered)
        showEmpty(
            filtered.isEmpty(),
            if (currentFilter == InboxFilter.TEAM) R.string.empty_messages_team else R.string.empty_requests,
            showAddButton = currentFilter == InboxFilter.TEAM
        )
    }

    private fun showEmpty(isEmpty: Boolean, messageRes: Int, showAddButton: Boolean) {
        binding.emptyStateLayout.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.conversationsRecyclerView.visibility = if (isEmpty) View.GONE else View.VISIBLE
        if (isEmpty) {
            binding.emptyStateText.setText(messageRes)
            binding.emptyAddAgentButton.visibility = if (showAddButton) View.VISIBLE else View.GONE
        }
    }

    private fun handleRequestPrimary(req: AgentConnectionEntity) {
        val myUid = app.container.messageRepository.currentUid()
        lifecycleScope.launch {
            when {
                req.status == ConnectionStatuses.PENDING && req.incoming -> {
                    val res = app.container.messageRepository.acceptRequest(req.requestId)
                    toastResult(res, getString(R.string.agent_request_accepted, req.peerName))
                }
                req.status == ConnectionStatuses.ACCEPTED -> {
                    startActivity(
                        Intent(this@MessagesActivity, ChatActivity::class.java).apply {
                            putExtra(
                                ChatActivity.EXTRA_CONVERSATION_ID,
                                com.example.wapp.data.remote.MessageRepository.directConversationId(req.requestId)
                            )
                        }
                    )
                }
                req.status == ConnectionStatuses.BLOCKED && req.blockedByUid == myUid -> {
                    val res = app.container.messageRepository.unblockPeer(req.requestId)
                    toastResult(res, getString(R.string.agent_unblocked_toast))
                }
                req.status == ConnectionStatuses.PENDING && !req.incoming -> {
                    val res = app.container.messageRepository.declineOrCancelRequest(req.requestId)
                    toastResult(res, getString(R.string.agent_request_declined))
                }
            }
        }
    }

    private fun handleRequestSecondary(req: AgentConnectionEntity) {
        lifecycleScope.launch {
            when {
                req.status == ConnectionStatuses.PENDING -> {
                    val res = app.container.messageRepository.declineOrCancelRequest(req.requestId)
                    toastResult(res, getString(R.string.agent_request_declined))
                }
                req.status == ConnectionStatuses.ACCEPTED -> {
                    val res = app.container.messageRepository.blockPeer(req.requestId)
                    toastResult(res, getString(R.string.agent_blocked_toast))
                }
            }
        }
    }

    private fun toastResult(res: Result<Unit>, successMsg: String) {
        val text = if (res.isSuccess) {
            successMsg
        } else {
            res.exceptionOrNull()?.localizedMessage ?: "Action failed"
        }
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private class ConversationsAdapter(
        private val onClick: (ConversationEntity) -> Unit
    ) : ListAdapter<ConversationEntity, ConversationsAdapter.VH>(DIFF) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_conversation, parent, false)
            return VH(view, onClick)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(getItem(position))
        }

        class VH(itemView: View, private val onClick: (ConversationEntity) -> Unit) :
            RecyclerView.ViewHolder(itemView) {
            private val avatarContainer: FrameLayout = itemView.findViewById(R.id.avatarContainer)
            private val avatarIcon: ImageView = itemView.findViewById(R.id.avatarIcon)
            private val avatarInitials: TextView = itemView.findViewById(R.id.avatarInitials)
            private val titleText: TextView = itemView.findViewById(R.id.titleText)
            private val timeText: TextView = itemView.findViewById(R.id.timeText)
            private val previewText: TextView = itemView.findViewById(R.id.previewText)
            private val statusTag: TextView = itemView.findViewById(R.id.statusTag)
            private val unreadBadge: TextView = itemView.findViewById(R.id.unreadBadge)

            fun bind(item: ConversationEntity) {
                val ctx = itemView.context
                val isSelf = item.kind == MessageKinds.SELF
                titleText.text = item.title
                previewText.text = item.lastMessagePreview.ifBlank {
                    ctx.getString(R.string.self_chat_empty_preview)
                }
                timeText.text = formatTimestamp(item.lastMessageAtMillis)

                if (isSelf) {
                    avatarContainer.setBackgroundResource(R.drawable.bg_avatar_amber)
                    avatarIcon.visibility = View.VISIBLE
                    avatarInitials.visibility = View.GONE
                    statusTag.visibility = View.VISIBLE
                    statusTag.text = "Notes"
                    statusTag.setBackgroundResource(R.drawable.bg_privacy_banner)
                    statusTag.setTextColor(ContextCompat.getColor(ctx, R.color.wapp_blue_accent))
                } else {
                    avatarContainer.setBackgroundResource(R.drawable.bg_avatar_blue)
                    avatarIcon.visibility = View.GONE
                    avatarInitials.visibility = View.VISIBLE
                    avatarInitials.text = initials(item.title)
                    if (item.status == ConversationStatuses.BLOCKED) {
                        statusTag.visibility = View.VISIBLE
                        statusTag.text = ctx.getString(R.string.chat_status_blocked)
                        statusTag.setBackgroundColor(ContextCompat.getColor(ctx, R.color.wapp_status_failed_bg))
                        statusTag.setTextColor(ContextCompat.getColor(ctx, R.color.wapp_status_failed))
                    } else {
                        statusTag.visibility = View.GONE
                    }
                }

                if (item.unreadCount > 0) {
                    unreadBadge.visibility = View.VISIBLE
                    unreadBadge.text = if (item.unreadCount > 99) "99+" else item.unreadCount.toString()
                } else {
                    unreadBadge.visibility = View.GONE
                }

                itemView.setOnClickListener { onClick(item) }
            }
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<ConversationEntity>() {
                override fun areItemsTheSame(a: ConversationEntity, b: ConversationEntity) = a.id == b.id
                override fun areContentsTheSame(a: ConversationEntity, b: ConversationEntity) = a == b
            }

            fun initials(name: String): String {
                val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                return when {
                    parts.isEmpty() -> "WA"
                    parts.size == 1 -> parts[0].take(2).uppercase(Locale.US)
                    else -> "${parts[0].first()}${parts[1].first()}".uppercase(Locale.US)
                }
            }

            private fun formatTimestamp(millis: Long): String {
                if (millis <= 0L) return ""
                val calNow = Calendar.getInstance()
                val calMsg = Calendar.getInstance().apply { timeInMillis = millis }
                val pattern = if (
                    calNow.get(Calendar.YEAR) == calMsg.get(Calendar.YEAR) &&
                    calNow.get(Calendar.DAY_OF_YEAR) == calMsg.get(Calendar.DAY_OF_YEAR)
                ) {
                    "HH:mm"
                } else {
                    "MMM d"
                }
                return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(millis))
            }
        }
    }

    internal class RequestsAdapter(
        private val myUidProvider: () -> String?,
        private val onPrimaryAction: (AgentConnectionEntity) -> Unit,
        private val onSecondaryAction: (AgentConnectionEntity) -> Unit
    ) : ListAdapter<AgentConnectionEntity, RequestsAdapter.VH>(DIFF) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_agent_request, parent, false)
            return VH(view, myUidProvider, onPrimaryAction, onSecondaryAction)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(getItem(position))
        }

        class VH(
            itemView: View,
            private val myUidProvider: () -> String?,
            private val onPrimaryAction: (AgentConnectionEntity) -> Unit,
            private val onSecondaryAction: (AgentConnectionEntity) -> Unit
        ) : RecyclerView.ViewHolder(itemView) {
            private val initialsText: TextView = itemView.findViewById(R.id.requestAvatarInitials)
            private val peerNameText: TextView = itemView.findViewById(R.id.requestPeerName)
            private val subtitleText: TextView = itemView.findViewById(R.id.requestSubtitle)
            private val statusBadge: TextView = itemView.findViewById(R.id.requestStatusBadge)
            private val actionsRow: View = itemView.findViewById(R.id.requestActionsRow)
            private val primaryBtn: MaterialButton = itemView.findViewById(R.id.primaryActionButton)
            private val secondaryBtn: MaterialButton = itemView.findViewById(R.id.secondaryActionButton)

            fun bind(item: AgentConnectionEntity) {
                val ctx = itemView.context
                initialsText.text = ConversationsAdapter.initials(item.peerName)
                peerNameText.text = item.peerName
                subtitleText.text = buildString {
                    if (item.peerCode.isNotBlank()) append(item.peerCode).append(" · ")
                    append(
                        when {
                            item.status == ConnectionStatuses.PENDING && item.incoming -> "Wants to connect"
                            item.status == ConnectionStatuses.PENDING -> "Request sent"
                            item.status == ConnectionStatuses.ACCEPTED -> "Connected · Private"
                            item.status == ConnectionStatuses.BLOCKED -> "Messaging locked"
                            else -> "Declined"
                        }
                    )
                }
                statusBadge.text = item.status
                when (item.status) {
                    ConnectionStatuses.ACCEPTED -> {
                        statusBadge.setBackgroundColor(ContextCompat.getColor(ctx, R.color.wapp_status_success_bg))
                        statusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.wapp_status_success))
                    }
                    ConnectionStatuses.BLOCKED -> {
                        statusBadge.setBackgroundColor(ContextCompat.getColor(ctx, R.color.wapp_status_failed_bg))
                        statusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.wapp_status_failed))
                    }
                    else -> {
                        statusBadge.setBackgroundResource(R.drawable.bg_privacy_banner)
                        statusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.wapp_blue_accent))
                    }
                }

                when {
                    item.status == ConnectionStatuses.PENDING && item.incoming -> {
                        actionsRow.visibility = View.VISIBLE
                        primaryBtn.visibility = View.VISIBLE
                        secondaryBtn.visibility = View.VISIBLE
                        primaryBtn.setText(R.string.btn_accept)
                        secondaryBtn.setText(R.string.btn_decline)
                    }
                    item.status == ConnectionStatuses.PENDING -> {
                        actionsRow.visibility = View.VISIBLE
                        primaryBtn.visibility = View.VISIBLE
                        secondaryBtn.visibility = View.GONE
                        primaryBtn.setText(R.string.btn_cancel_request)
                    }
                    item.status == ConnectionStatuses.ACCEPTED -> {
                        actionsRow.visibility = View.VISIBLE
                        primaryBtn.visibility = View.VISIBLE
                        secondaryBtn.visibility = View.VISIBLE
                        primaryBtn.setText(R.string.menu_messages)
                        secondaryBtn.setText(R.string.btn_block_agent)
                    }
                    item.status == ConnectionStatuses.BLOCKED && item.blockedByUid == myUidProvider() -> {
                        actionsRow.visibility = View.VISIBLE
                        primaryBtn.visibility = View.VISIBLE
                        secondaryBtn.visibility = View.GONE
                        primaryBtn.setText(R.string.btn_unblock_agent)
                    }
                    else -> {
                        actionsRow.visibility = View.GONE
                    }
                }

                primaryBtn.setOnClickListener { onPrimaryAction(item) }
                secondaryBtn.setOnClickListener { onSecondaryAction(item) }
            }
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<AgentConnectionEntity>() {
                override fun areItemsTheSame(a: AgentConnectionEntity, b: AgentConnectionEntity) =
                    a.requestId == b.requestId
                override fun areContentsTheSame(a: AgentConnectionEntity, b: AgentConnectionEntity) =
                    a == b
            }
        }
    }
}
