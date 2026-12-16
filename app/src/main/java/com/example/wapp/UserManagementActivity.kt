package com.example.wapp

import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.wapp.data.remote.BusinessInviteDoc
import com.example.wapp.data.remote.BusinessMemberDoc
import com.example.wapp.data.remote.BusinessPermissions
import com.example.wapp.data.remote.BusinessRole
import com.example.wapp.data.remote.InviteStatus
import com.example.wapp.databinding.ActivityUserManagementBinding
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

class UserManagementActivity : AppCompatActivity() {

    private lateinit var binding: ActivityUserManagementBinding
    private lateinit var app: WappApplication
    private lateinit var businessId: String
    private lateinit var businessName: String

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        super.onCreate(savedInstanceState)
        binding = ActivityUserManagementBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication

        ViewCompat.setOnApplyWindowInsetsListener(binding.userMgmtRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val session = app.container.sessionPrefs.getCachedSession()
        val currentUser = app.container.authRepository.currentUser()
        if (currentUser == null || session == null || session.role != BusinessRole.ADMIN || !session.active) {
            Toast.makeText(this, getString(R.string.admin_required_error), Toast.LENGTH_LONG).show()
            finish()
            return
        }

        businessId = intent.getStringExtra(EXTRA_BUSINESS_ID) ?: session.businessId
        businessName = intent.getStringExtra(EXTRA_BUSINESS_NAME) ?: session.businessName
        binding.topAppBar.subtitle = businessName
        binding.topAppBar.setNavigationOnClickListener { finish() }

        binding.sendInviteButton.setOnClickListener { sendInvite() }

        observeTeam(session.ownerUid)
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        app.container.appLockManager.recordUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    private fun observeTeam(ownerUid: String) {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    app.container.businessRepository.observeBusinessMembers(businessId)
                        .catch { error ->
                            val firestoreError = generateSequence(error) { it.cause }
                                .filterIsInstance<FirebaseFirestoreException>()
                                .firstOrNull()
                            if (firestoreError == null && error is CancellationException) throw error
                            showError((firestoreError ?: error).localizedMessage ?: "Failed to load members")
                        }
                        .collect { members ->
                            renderMembers(members, ownerUid)
                        }
                }
                launch {
                    app.container.businessRepository.observeBusinessInvites(businessId)
                        .catch { error ->
                            val firestoreError = generateSequence(error) { it.cause }
                                .filterIsInstance<FirebaseFirestoreException>()
                                .firstOrNull()
                            if (firestoreError == null && error is CancellationException) throw error
                            showError((firestoreError ?: error).localizedMessage ?: "Failed to load invites")
                        }
                        .collect { invites ->
                            renderInvites(invites.filter { it.resolvedStatus() == InviteStatus.PENDING })
                        }
                }
            }
        }
    }

    private fun sendInvite() {
        binding.inviteEmailInputLayout.error = null
        showError(null)
        val email = binding.inviteEmailEdit.text?.toString()?.trim()?.lowercase().orEmpty()
        if (!android.util.Patterns.EMAIL_ADDRESS.matcher(email).matches()) {
            binding.inviteEmailInputLayout.error = "Enter a valid operator email"
            return
        }

        val permissions = BusinessPermissions(
            canRunTransactions = binding.permRunTxCheck.isChecked,
            canEditCustomUssd = binding.permEditCustomCheck.isChecked,
            canViewHistory = binding.permViewHistoryCheck.isChecked,
            canManageSettings = binding.permManageSettingsCheck.isChecked
        )

        binding.sendInviteButton.isEnabled = false
        lifecycleScope.launch {
            val res = app.container.businessRepository.createInvite(
                businessId = businessId,
                businessName = businessName,
                rawEmail = email,
                permissions = permissions
            )
            binding.sendInviteButton.isEnabled = true
            if (res.isSuccess) {
                binding.inviteEmailEdit.text?.clear()
                Toast.makeText(this@UserManagementActivity, "Invitation sent to $email", Toast.LENGTH_SHORT).show()
            } else {
                showError(res.exceptionOrNull()?.localizedMessage ?: "Failed to send invite")
            }
        }
    }

    private fun renderMembers(members: List<BusinessMemberDoc>, ownerUid: String) {
        binding.membersContainer.removeAllViews()
        for (member in members.sortedBy { it.displayName.lowercase() }) {
            val row = layoutInflater.inflate(
                R.layout.item_business_member,
                binding.membersContainer,
                false
            )
            val isOwner = member.uid == ownerUid
            val roleLabel = member.resolvedRole().name + if (isOwner) " (Owner)" else ""
            row.findViewById<TextView>(R.id.member_name_role).text = "${member.displayName} · $roleLabel"
            row.findViewById<TextView>(R.id.member_email_status).text =
                "${member.email} · ${if (member.active) "Active" else "Deactivated"}"
            val permsText = buildList {
                if (member.permissions.canRunTransactions) add("Transactions")
                if (member.permissions.canEditCustomUssd) add("Custom USSD")
                if (member.permissions.canViewHistory) add("History")
                if (member.permissions.canManageSettings) add("Settings")
            }.joinToString(", ").ifEmpty { "None" }
            row.findViewById<TextView>(R.id.member_permissions).text = "Permissions: $permsText"

            val editBtn = row.findViewById<MaterialButton>(R.id.edit_member_button)
            val removeBtn = row.findViewById<MaterialButton>(R.id.remove_member_button)

            editBtn.setOnClickListener { showEditMemberDialog(member, isOwner) }
            if (isOwner) {
                removeBtn.visibility = View.GONE
            } else {
                removeBtn.visibility = View.VISIBLE
                removeBtn.setOnClickListener {
                    AlertDialog.Builder(this)
                        .setTitle("Remove Member")
                        .setMessage("Remove ${member.displayName} from $businessName?")
                        .setPositiveButton(R.string.btn_remove_member) { _, _ ->
                            lifecycleScope.launch {
                                val res = app.container.businessRepository.removeMember(businessId, member.uid)
                                if (res.isFailure) {
                                    showError(res.exceptionOrNull()?.localizedMessage ?: "Remove failed")
                                }
                            }
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
            }
            binding.membersContainer.addView(row)
        }
    }

    private fun showEditMemberDialog(member: BusinessMemberDoc, isOwner: Boolean) {
        val pad = resources.getDimensionPixelSize(R.dimen.wapp_spacing_md)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val roleGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val adminRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Admin"
            isChecked = member.resolvedRole() == BusinessRole.ADMIN
            isEnabled = !isOwner
        }
        val operatorRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Operator"
            isChecked = member.resolvedRole() == BusinessRole.OPERATOR
            isEnabled = !isOwner
        }
        roleGroup.addView(adminRadio)
        roleGroup.addView(operatorRadio)
        container.addView(roleGroup)

        val runTx = MaterialCheckBox(this).apply {
            text = getString(R.string.perm_run_tx)
            isChecked = member.permissions.canRunTransactions
        }
        val editCustom = MaterialCheckBox(this).apply {
            text = getString(R.string.perm_edit_custom)
            isChecked = member.permissions.canEditCustomUssd
        }
        val viewHistory = MaterialCheckBox(this).apply {
            text = getString(R.string.perm_view_history)
            isChecked = member.permissions.canViewHistory
        }
        val manageSettings = MaterialCheckBox(this).apply {
            text = getString(R.string.perm_manage_settings)
            isChecked = member.permissions.canManageSettings
        }
        val activeCheck = MaterialCheckBox(this).apply {
            text = "Active Member"
            isChecked = member.active
            isEnabled = !isOwner
        }

        container.addView(runTx)
        container.addView(editCustom)
        container.addView(viewHistory)
        container.addView(manageSettings)
        container.addView(activeCheck)

        AlertDialog.Builder(this)
            .setTitle("Edit ${member.displayName}")
            .setView(container)
            .setPositiveButton(R.string.action_ok) { _, _ ->
                val chosenRole = if (adminRadio.isChecked) BusinessRole.ADMIN else BusinessRole.OPERATOR
                val newPerms = BusinessPermissions(
                    canRunTransactions = runTx.isChecked,
                    canEditCustomUssd = editCustom.isChecked,
                    canViewHistory = viewHistory.isChecked,
                    canManageSettings = manageSettings.isChecked
                )
                lifecycleScope.launch {
                    val res = app.container.businessRepository.updateMemberRoleAndPermissions(
                        businessId = businessId,
                        targetUid = member.uid,
                        newRole = chosenRole,
                        permissions = newPerms,
                        active = activeCheck.isChecked
                    )
                    if (res.isFailure) {
                        showError(res.exceptionOrNull()?.localizedMessage ?: "Failed to update role")
                    } else {
                        Toast.makeText(this@UserManagementActivity, "Member updated", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun renderInvites(invites: List<BusinessInviteDoc>) {
        binding.sentInvitesContainer.removeAllViews()
        binding.emptySentInvitesText.visibility = if (invites.isEmpty()) View.VISIBLE else View.GONE
        for (invite in invites) {
            val row = layoutInflater.inflate(
                R.layout.item_sent_invite,
                binding.sentInvitesContainer,
                false
            )
            row.findViewById<TextView>(R.id.sent_invite_email).text = invite.email
            row.findViewById<TextView>(R.id.sent_invite_status).text = "Status: ${invite.status}"
            row.findViewById<MaterialButton>(R.id.revoke_invite_button).setOnClickListener {
                lifecycleScope.launch {
                    val res = app.container.businessRepository.revokeInvite(invite.id)
                    if (res.isFailure) {
                        showError(res.exceptionOrNull()?.localizedMessage ?: "Failed to revoke invite")
                    }
                }
            }
            binding.sentInvitesContainer.addView(row)
        }
    }

    private fun showError(msg: String?) {
        if (msg.isNullOrBlank()) {
            binding.userMgmtErrorText.visibility = View.GONE
        } else {
            binding.userMgmtErrorText.text = msg
            binding.userMgmtErrorText.visibility = View.VISIBLE
        }
    }

    companion object {
        const val EXTRA_BUSINESS_ID = "extra_business_id"
        const val EXTRA_BUSINESS_NAME = "extra_business_name"
    }
}
