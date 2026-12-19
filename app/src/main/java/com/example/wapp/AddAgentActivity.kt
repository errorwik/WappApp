package com.example.wapp

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.wapp.data.local.entity.AgentConnectionEntity
import com.example.wapp.data.local.entity.ConnectionStatuses
import com.example.wapp.data.remote.MessageRepository
import com.example.wapp.databinding.ActivityAddAgentBinding
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch

class AddAgentActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAddAgentBinding
    private lateinit var app: WappApplication
    private lateinit var myCode: String

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        com.example.wapp.security.DisplaySecurityHelper.applySensitiveWindowFlagIfPhysicalDevice(window)
        super.onCreate(savedInstanceState)
        binding = ActivityAddAgentBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication

        ViewCompat.setOnApplyWindowInsetsListener(binding.addAgentRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.topAppBar.setNavigationOnClickListener { finish() }

        myCode = app.container.messageRepository.myAgentCode()
        binding.myAgentCodeText.text = myCode

        val signedIn = app.container.messageRepository.currentUid() != null
        binding.signInRequiredBanner.visibility = if (signedIn) View.GONE else View.VISIBLE
        binding.sendRequestButton.isEnabled = signedIn
        binding.agentCodeEdit.isEnabled = signedIn

        binding.copyCodeButton.setOnClickListener { copyAgentCode() }
        binding.shareCodeButton.setOnClickListener { shareAgentCode() }
        binding.sendRequestButton.setOnClickListener { submitRequest() }
        binding.agentCodeEdit.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitRequest()
                true
            } else {
                false
            }
        }

        lifecycleScope.launch {
            if (signedIn) {
                app.container.messageRepository.publishAgentDirectoryProfile()
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.container.messageRepository.startInboxListeners()
                app.container.messageRepository.observeConnections().collect { list ->
                    renderConnections(list)
                }
            }
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        app.container.appLockManager.recordUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    private fun copyAgentCode() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("Wapp Agent Code", myCode))
        Toast.makeText(this, getString(R.string.agent_code_copied), Toast.LENGTH_SHORT).show()
    }

    private fun shareAgentCode() {
        app.container.appLockManager.suppressNextBackgroundLock()
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, getString(R.string.agent_code_share_text, myCode))
        }
        startActivity(Intent.createChooser(sendIntent, getString(R.string.btn_share_code)))
    }

    private fun submitRequest() {
        binding.agentCodeInputLayout.error = null
        val raw = binding.agentCodeEdit.text?.toString().orEmpty().trim()
        if (raw.isEmpty()) {
            binding.agentCodeInputLayout.error = getString(R.string.add_agent_input_hint)
            return
        }
        binding.sendRequestButton.isEnabled = false
        lifecycleScope.launch {
            val res = app.container.messageRepository.sendConnectionRequest(raw)
            binding.sendRequestButton.isEnabled = true
            if (res.isSuccess) {
                val peerName = res.getOrThrow().peerName
                binding.agentCodeEdit.text?.clear()
                Toast.makeText(
                    this@AddAgentActivity,
                    getString(R.string.agent_request_sent, peerName),
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                val err = res.exceptionOrNull()?.localizedMessage ?: "Unable to send request"
                binding.agentCodeInputLayout.error = err
            }
        }
    }

    private fun renderConnections(list: List<AgentConnectionEntity>) {
        binding.requestsContainer.removeAllViews()
        if (list.isEmpty()) {
            binding.emptyRequestsText.visibility = View.VISIBLE
            return
        }
        binding.emptyRequestsText.visibility = View.GONE
        val myUid = app.container.messageRepository.currentUid()

        for (item in list) {
            val row = layoutInflater.inflate(
                R.layout.item_agent_request,
                binding.requestsContainer,
                false
            )
            val initials = row.findViewById<TextView>(R.id.requestAvatarInitials)
            val name = row.findViewById<TextView>(R.id.requestPeerName)
            val subtitle = row.findViewById<TextView>(R.id.requestSubtitle)
            val badge = row.findViewById<TextView>(R.id.requestStatusBadge)
            val actionsRow = row.findViewById<View>(R.id.requestActionsRow)
            val primaryBtn = row.findViewById<MaterialButton>(R.id.primaryActionButton)
            val secondaryBtn = row.findViewById<MaterialButton>(R.id.secondaryActionButton)

            val parts = item.peerName.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            initials.text = when {
                parts.isEmpty() -> "WA"
                parts.size == 1 -> parts[0].take(2).uppercase()
                else -> "${parts[0].first()}${parts[1].first()}".uppercase()
            }
            name.text = item.peerName
            subtitle.text = buildString {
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
            badge.text = item.status
            when (item.status) {
                ConnectionStatuses.ACCEPTED -> {
                    badge.setBackgroundColor(ContextCompat.getColor(this, R.color.wapp_status_success_bg))
                    badge.setTextColor(ContextCompat.getColor(this, R.color.wapp_status_success))
                }
                ConnectionStatuses.BLOCKED -> {
                    badge.setBackgroundColor(ContextCompat.getColor(this, R.color.wapp_status_failed_bg))
                    badge.setTextColor(ContextCompat.getColor(this, R.color.wapp_status_failed))
                }
                else -> {
                    badge.setBackgroundResource(R.drawable.bg_privacy_banner)
                    badge.setTextColor(ContextCompat.getColor(this, R.color.wapp_blue_accent))
                }
            }

            when {
                item.status == ConnectionStatuses.PENDING && item.incoming -> {
                    actionsRow.visibility = View.VISIBLE
                    primaryBtn.setText(R.string.btn_accept)
                    secondaryBtn.visibility = View.VISIBLE
                    secondaryBtn.setText(R.string.btn_decline)
                    primaryBtn.setOnClickListener {
                        lifecycleScope.launch {
                            val res = app.container.messageRepository.acceptRequest(item.requestId)
                            Toast.makeText(
                                this@AddAgentActivity,
                                if (res.isSuccess) getString(R.string.agent_request_accepted, item.peerName)
                                else res.exceptionOrNull()?.localizedMessage ?: "Failed",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    secondaryBtn.setOnClickListener {
                        lifecycleScope.launch {
                            app.container.messageRepository.declineOrCancelRequest(item.requestId)
                        }
                    }
                }
                item.status == ConnectionStatuses.PENDING -> {
                    actionsRow.visibility = View.VISIBLE
                    primaryBtn.setText(R.string.btn_cancel_request)
                    secondaryBtn.visibility = View.GONE
                    primaryBtn.setOnClickListener {
                        lifecycleScope.launch {
                            app.container.messageRepository.declineOrCancelRequest(item.requestId)
                        }
                    }
                }
                item.status == ConnectionStatuses.ACCEPTED -> {
                    actionsRow.visibility = View.VISIBLE
                    primaryBtn.setText(R.string.menu_messages)
                    secondaryBtn.visibility = View.VISIBLE
                    secondaryBtn.setText(R.string.btn_block_agent)
                    primaryBtn.setOnClickListener {
                        startActivity(
                            Intent(this, ChatActivity::class.java).apply {
                                putExtra(
                                    ChatActivity.EXTRA_CONVERSATION_ID,
                                    MessageRepository.directConversationId(item.requestId)
                                )
                            }
                        )
                    }
                    secondaryBtn.setOnClickListener {
                        lifecycleScope.launch {
                            val res = app.container.messageRepository.blockPeer(item.requestId)
                            if (res.isSuccess) {
                                Toast.makeText(
                                    this@AddAgentActivity,
                                    getString(R.string.agent_blocked_toast),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                }
                item.status == ConnectionStatuses.BLOCKED && item.blockedByUid == myUid -> {
                    actionsRow.visibility = View.VISIBLE
                    primaryBtn.setText(R.string.btn_unblock_agent)
                    secondaryBtn.visibility = View.GONE
                    primaryBtn.setOnClickListener {
                        lifecycleScope.launch {
                            app.container.messageRepository.unblockPeer(item.requestId)
                        }
                    }
                }
                else -> {
                    actionsRow.visibility = View.GONE
                }
            }

            binding.requestsContainer.addView(row)
        }
    }
}
