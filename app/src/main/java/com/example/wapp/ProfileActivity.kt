package com.example.wapp

import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.example.wapp.data.remote.BusinessRole
import com.example.wapp.data.remote.BusinessSession
import com.example.wapp.data.remote.UserMembershipSummaryDoc
import com.example.wapp.databinding.ActivityProfileBinding
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch

class ProfileActivity : AppCompatActivity() {

    private lateinit var binding: ActivityProfileBinding
    private lateinit var app: WappApplication
    private var activeSession: BusinessSession? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        com.example.wapp.security.DisplaySecurityHelper.applySensitiveWindowFlagIfPhysicalDevice(window)
        super.onCreate(savedInstanceState)
        binding = ActivityProfileBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication

        ViewCompat.setOnApplyWindowInsetsListener(binding.profileRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.topAppBar.setNavigationOnClickListener { finish() }

        binding.saveProfileButton.setOnClickListener { saveDisplayName() }
        binding.manageUsersButton.setOnClickListener {
            val bizId = activeSession?.businessId ?: return@setOnClickListener
            val bizName = activeSession?.businessName ?: "Business"
            startActivity(
                Intent(this, UserManagementActivity::class.java).apply {
                    putExtra(UserManagementActivity.EXTRA_BUSINESS_ID, bizId)
                    putExtra(UserManagementActivity.EXTRA_BUSINESS_NAME, bizName)
                }
            )
        }
        binding.appLockSettingsButton.setOnClickListener {
            startActivity(Intent(this, LockSettingsActivity::class.java))
        }
        binding.syncBackupButton.setOnClickListener {
            startActivity(Intent(this, SyncBackupActivity::class.java))
        }
        binding.addOrJoinBusinessButton.setOnClickListener {
            startActivity(Intent(this, BusinessSetupActivity::class.java))
        }
        binding.signOutButton.setOnClickListener { performSignOut() }

        val hasSession = app.container.authRepository.currentUser() != null ||
            app.container.sessionPrefs.hasValidMonthlyOfflineSession()
        if (!hasSession) {
            redirectToLogin()
            return
        }

        renderSession(app.container.sessionPrefs.getCachedSession())
        if (app.container.authRepository.currentUser() != null) {
            refreshFromRemote()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        app.container.appLockManager.recordUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    private fun refreshFromRemote() {
        lifecycleScope.launch {
            val sessionResult = app.container.businessRepository.loadActiveSession()
            val session = sessionResult.getOrNull() ?: app.container.sessionPrefs.getCachedSession()
            renderSession(session)

            val membershipsResult = app.container.businessRepository.loadUserMemberships()
            renderWorkspaces(membershipsResult.getOrDefault(emptyList()), session?.businessId)
        }
    }

    private fun renderSession(session: BusinessSession?) {
        activeSession = session
        val user = app.container.authRepository.currentUser()
        val email = session?.email?.ifBlank { user?.email.orEmpty() } ?: user?.email.orEmpty()
        val verified = user?.isEmailVerified ?: session?.emailVerified ?: false

        binding.profileEmailText.text = email.ifBlank { "No email" }
        binding.profileVerificationText.text = getString(
            if (verified) R.string.profile_email_verified else R.string.profile_email_unverified
        )
        binding.profileVerificationText.setTextColor(
            ContextCompat.getColor(
                this,
                if (verified) R.color.wapp_status_success else R.color.wapp_status_pending
            )
        )

        if (session != null) {
            binding.profileBusinessRoleText.text =
                "Business: ${session.businessName} · Role: ${session.role.name}" +
                    if (session.active) "" else " (Deactivated)"
            val perms = buildList {
                if (session.permissions.canRunTransactions) add("Transactions")
                if (session.permissions.canEditCustomUssd) add("Custom USSD")
                if (session.permissions.canViewHistory) add("History")
                if (session.permissions.canManageSettings) add("Settings")
            }.joinToString(", ").ifEmpty { "None" }
            binding.profilePermissionsText.text = "Permissions: $perms"
            binding.manageUsersButton.visibility =
                if (session.role == BusinessRole.ADMIN && session.active) View.VISIBLE else View.GONE
            if (binding.fullNameEdit.text.isNullOrBlank()) {
                binding.fullNameEdit.setText(session.fullName)
            }
        } else {
            binding.profileBusinessRoleText.text = "No active business selected"
            binding.profilePermissionsText.text = ""
            binding.manageUsersButton.visibility = View.GONE
        }
    }

    private fun renderWorkspaces(workspaces: List<UserMembershipSummaryDoc>, activeBusinessId: String?) {
        binding.workspacesContainer.removeAllViews()
        for (ws in workspaces) {
            val row = layoutInflater.inflate(
                R.layout.item_user_business,
                binding.workspacesContainer,
                false
            )
            row.findViewById<TextView>(R.id.workspace_name).text = ws.businessName
            row.findViewById<TextView>(R.id.workspace_role).text = "Role: ${ws.role}"
            val btn = row.findViewById<MaterialButton>(R.id.switch_workspace_button)
            if (ws.businessId == activeBusinessId) {
                btn.setText(R.string.btn_active_business)
                btn.isEnabled = false
            } else {
                btn.setText(R.string.btn_switch_business)
                btn.isEnabled = true
                btn.setOnClickListener { switchBusiness(ws.businessId) }
            }
            binding.workspacesContainer.addView(row)
        }
    }

    private fun switchBusiness(businessId: String) {
        lifecycleScope.launch {
            val res = app.container.businessRepository.switchActiveBusiness(businessId)
            if (res.isSuccess) {
                Toast.makeText(this@ProfileActivity, "Switched business", Toast.LENGTH_SHORT).show()
                refreshFromRemote()
            } else {
                Toast.makeText(
                    this@ProfileActivity,
                    res.exceptionOrNull()?.localizedMessage ?: "Unable to switch business",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun saveDisplayName() {
        binding.fullNameInputLayout.error = null
        val name = binding.fullNameEdit.text?.toString()?.trim().orEmpty()
        if (name.length !in 1..100) {
            binding.fullNameInputLayout.error = "Enter 1 to 100 characters"
            return
        }
        lifecycleScope.launch {
            val res = app.container.businessRepository.updateDisplayName(activeSession?.businessId, name)
            if (res.isSuccess) {
                Toast.makeText(this@ProfileActivity, getString(R.string.profile_saved), Toast.LENGTH_SHORT).show()
                refreshFromRemote()
            } else {
                Toast.makeText(
                    this@ProfileActivity,
                    res.exceptionOrNull()?.localizedMessage ?: "Update failed",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun performSignOut() {
        lifecycleScope.launch {
            app.container.messageRepository.stopListeners()
            app.container.appLockManager.clearOnSignOut()
            app.container.authRepository.signOut(this@ProfileActivity)
            redirectToLogin()
        }
    }

    private fun redirectToLogin() {
        startActivity(Intent(this, LoginActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        })
        finish()
    }
}
