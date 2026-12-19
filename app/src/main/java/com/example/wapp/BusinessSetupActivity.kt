package com.example.wapp

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.example.wapp.data.remote.BusinessInviteDoc
import com.example.wapp.databinding.ActivityBusinessSetupBinding
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch

class BusinessSetupActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBusinessSetupBinding
    private lateinit var app: WappApplication

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        com.example.wapp.security.DisplaySecurityHelper.applySensitiveWindowFlagIfPhysicalDevice(window)
        super.onCreate(savedInstanceState)
        binding = ActivityBusinessSetupBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication

        ViewCompat.setOnApplyWindowInsetsListener(binding.businessSetupRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val currentUser = app.container.authRepository.currentUser()
        if (currentUser == null) {
            redirectToLogin()
            return
        }

        val verifiedBadge = if (currentUser.isEmailVerified) {
            getString(R.string.profile_email_verified)
        } else {
            getString(R.string.profile_email_unverified)
        }
        binding.accountSummaryText.text = "${currentUser.email.orEmpty()} ($verifiedBadge)"

        binding.refreshInvitesButton.setOnClickListener { loadPendingInvites() }
        binding.createBusinessButton.setOnClickListener { createBusiness() }
        binding.signOutButton.setOnClickListener { signOut() }

        loadPendingInvites()
    }

    private fun loadPendingInvites() {
        setBusy(true, null)
        lifecycleScope.launch {
            val result = app.container.businessRepository.fetchPendingInvites()
            setBusy(false, result.exceptionOrNull()?.localizedMessage)
            renderInvites(result.getOrDefault(emptyList()))
        }
    }

    private fun renderInvites(invites: List<BusinessInviteDoc>) {
        binding.pendingInvitesContainer.removeAllViews()
        binding.emptyInvitesText.visibility = if (invites.isEmpty()) View.VISIBLE else View.GONE
        for (invite in invites) {
            val row = layoutInflater.inflate(
                R.layout.item_invite_pending,
                binding.pendingInvitesContainer,
                false
            )
            row.findViewById<TextView>(R.id.invite_business_name).text = invite.businessName
            row.findViewById<TextView>(R.id.invite_details).text = "Role: ${invite.role}"
            row.findViewById<MaterialButton>(R.id.accept_invite_button).setOnClickListener {
                acceptInvite(invite)
            }
            binding.pendingInvitesContainer.addView(row)
        }
    }

    private fun acceptInvite(invite: BusinessInviteDoc) {
        val currentUser = app.container.authRepository.currentUser()
        if (currentUser?.isEmailVerified != true) {
            showError(getString(R.string.error_email_unverified))
            return
        }
        setBusy(true, null)
        lifecycleScope.launch {
            val result = app.container.businessRepository.acceptInvite(invite)
            if (result.isSuccess) {
                Toast.makeText(this@BusinessSetupActivity, "Joined ${invite.businessName}", Toast.LENGTH_SHORT).show()
                openMain()
            } else {
                setBusy(false, result.exceptionOrNull()?.localizedMessage ?: "Failed to accept invitation")
            }
        }
    }

    private fun createBusiness() {
        binding.businessNameInputLayout.error = null
        val currentUser = app.container.authRepository.currentUser()
        if (currentUser?.isEmailVerified != true) {
            showError(getString(R.string.error_email_unverified))
            return
        }
        val name = binding.businessNameEdit.text?.toString()?.trim().orEmpty()
        if (name.length !in 2..100) {
            binding.businessNameInputLayout.error = getString(R.string.error_business_name)
            return
        }
        setBusy(true, null)
        lifecycleScope.launch {
            val result = app.container.businessRepository.createBusiness(name)
            if (result.isSuccess) {
                Toast.makeText(this@BusinessSetupActivity, "Business created", Toast.LENGTH_SHORT).show()
                openMain()
            } else {
                setBusy(false, result.exceptionOrNull()?.localizedMessage ?: "Failed to create business")
            }
        }
    }

    private fun signOut() {
        lifecycleScope.launch {
            app.container.messageRepository.stopListeners()
            app.container.appLockManager.clearOnSignOut()
            app.container.authRepository.signOut(this@BusinessSetupActivity)
            redirectToLogin()
        }
    }

    private fun openMain() {
        startActivity(Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        })
        finish()
    }

    private fun redirectToLogin() {
        startActivity(Intent(this, LoginActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        })
        finish()
    }

    private fun setBusy(busy: Boolean, error: String?) {
        binding.setupProgress.visibility = if (busy) View.VISIBLE else View.GONE
        binding.createBusinessButton.isEnabled = !busy
        binding.refreshInvitesButton.isEnabled = !busy
        showError(error)
    }

    private fun showError(error: String?) {
        if (error.isNullOrBlank()) {
            binding.setupErrorText.visibility = View.GONE
        } else {
            binding.setupErrorText.text = error
            binding.setupErrorText.visibility = View.VISIBLE
        }
    }
}
