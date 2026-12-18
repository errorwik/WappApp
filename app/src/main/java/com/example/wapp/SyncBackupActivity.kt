package com.example.wapp

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.wapp.data.backup.BackupManager
import com.example.wapp.data.local.entity.AuditLogEntity
import com.example.wapp.data.local.entity.BackupRecordEntity
import com.example.wapp.data.remote.GoogleDriveBackupService
import com.example.wapp.databinding.ActivitySyncBackupBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SyncBackupActivity : AppCompatActivity() {

    private enum class PendingDriveAction {
        BACKUP,
        RESTORE
    }

    private lateinit var binding: ActivitySyncBackupBinding
    private lateinit var app: WappApplication
    private var pendingDriveAction: PendingDriveAction? = null

    private val driveAuthLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val action = pendingDriveAction ?: return@registerForActivityResult
        pendingDriveAction = null
        val tokenResult = app.container.googleDriveBackupService
            .extractTokenFromConsentResult(this, result.data)
        tokenResult.onSuccess { token ->
            executeDriveActionWithToken(action, token)
        }.onFailure { err ->
            setDriveBusy(false)
            showDriveStatus(
                getString(R.string.drive_sync_failed_format, err.localizedMessage ?: "Authorization cancelled"),
                isError = true
            )
        }
    }

    private val saveJsonLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val (businessId, actorUid) = activeIds()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                app.container.backupManager.writeSnapshotToUri(
                    this@SyncBackupActivity,
                    uri,
                    businessId,
                    actorUid
                )
            }
            result.onSuccess { export ->
                Toast.makeText(
                    this@SyncBackupActivity,
                    getString(R.string.backup_saved_format, export.totalRecords),
                    Toast.LENGTH_SHORT
                ).show()
                refreshPendingCounts()
            }.onFailure { err ->
                Toast.makeText(
                    this@SyncBackupActivity,
                    getString(R.string.export_error, err.localizedMessage ?: "Backup failed"),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private val openJsonLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        confirmRestore(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        com.example.wapp.security.DisplaySecurityHelper.applySensitiveWindowFlagIfPhysicalDevice(window)
        super.onCreate(savedInstanceState)
        binding = ActivitySyncBackupBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication

        ViewCompat.setOnApplyWindowInsetsListener(binding.syncBackupRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.topAppBar.setNavigationOnClickListener { finish() }

        setupActions()
        renderWorkspaceHeader()
        renderDriveMetadata()
        refreshPendingCounts()
        observeHistoryAndAuditLogs()
    }

    override fun onResume() {
        super.onResume()
        renderWorkspaceHeader()
        renderDriveMetadata()
        refreshPendingCounts()
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        app.container.appLockManager.recordUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    private fun activeIds(): Pair<String, String> {
        val session = app.container.sessionPrefs.getCachedSession()
        val businessId = session?.businessId ?: "local"
        val actorUid = session?.uid ?: "local"
        return businessId to actorUid
    }

    private fun activeBusinessName(): String {
        return app.container.sessionPrefs.getCachedSession()?.businessName ?: "Local Workspace"
    }

    private fun renderWorkspaceHeader() {
        val session = app.container.sessionPrefs.getCachedSession()
        if (session != null) {
            binding.syncWorkspaceText.text =
                "Workspace: ${session.businessName} (${session.role.name})"
        } else {
            binding.syncWorkspaceText.text = getString(R.string.sync_workspace_local)
        }
    }

    private fun renderDriveMetadata() {
        val (businessId, _) = activeIds()
        val meta = app.container.googleDriveBackupService.getLastDriveSyncMetadata(businessId)
        if (meta == null) {
            binding.driveLastSyncText.text = getString(R.string.drive_status_not_synced)
        } else {
            val formattedTime = ReceiptGenerator.formatTimestamp(meta.lastSyncedAtMillis)
            val accountSuffix = if (meta.accountEmail.isNotBlank()) " · ${meta.accountEmail}" else ""
            binding.driveLastSyncText.text = getString(
                R.string.drive_status_last_synced,
                formattedTime,
                meta.lastRecordCount,
                accountSuffix
            )
        }
    }

    private fun refreshPendingCounts() {
        val (businessId, _) = activeIds()
        lifecycleScope.launch {
            app.ensureInitialized()
            val counts = withContext(Dispatchers.IO) {
                app.container.cloudSyncRepository.getPendingSyncCounts(businessId)
            }
            binding.syncPendingText.text = getString(
                R.string.sync_pending_format,
                counts.pendingTransactions,
                counts.pendingWorkflows,
                counts.pendingContacts,
                counts.pendingLimits,
                counts.pendingAuditLogs
            )
        }
    }

    private fun setupActions() {
        binding.driveBackupButton.setOnClickListener {
            startDriveAction(PendingDriveAction.BACKUP)
        }

        binding.driveRestoreButton.setOnClickListener {
            startDriveAction(PendingDriveAction.RESTORE)
        }

        binding.syncNowButton.setOnClickListener {
            binding.syncNowButton.isEnabled = false
            binding.syncStatusBannerText.visibility = View.VISIBLE
            binding.syncStatusBannerText.setTextColor(
                ContextCompat.getColor(this, R.color.wapp_text_secondary)
            )
            binding.syncStatusBannerText.text = getString(R.string.sync_in_progress)

            lifecycleScope.launch {
                app.ensureInitialized()
                val res = withContext(Dispatchers.IO) {
                    app.container.cloudSyncRepository.syncBusinessNow()
                }
                binding.syncNowButton.isEnabled = true
                res.onSuccess { summary ->
                    val msg = getString(
                        R.string.sync_success_format,
                        summary.pushedCount,
                        summary.pulledCount
                    )
                    binding.syncStatusBannerText.setTextColor(
                        ContextCompat.getColor(this@SyncBackupActivity, R.color.wapp_status_success)
                    )
                    binding.syncStatusBannerText.text = msg
                    Toast.makeText(this@SyncBackupActivity, msg, Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    val msg = getString(
                        R.string.sync_failed_format,
                        err.localizedMessage ?: "Unable to sync"
                    )
                    binding.syncStatusBannerText.setTextColor(
                        ContextCompat.getColor(this@SyncBackupActivity, R.color.wapp_status_failed)
                    )
                    binding.syncStatusBannerText.text = msg
                    Toast.makeText(this@SyncBackupActivity, msg, Toast.LENGTH_LONG).show()
                }
                refreshPendingCounts()
            }
        }

        binding.exportJsonBackupButton.setOnClickListener {
            app.container.appLockManager.suppressNextBackgroundLock()
            saveJsonLauncher.launch("wapp_backup_${System.currentTimeMillis()}.json")
        }

        binding.shareJsonBackupButton.setOnClickListener {
            val (businessId, actorUid) = activeIds()
            lifecycleScope.launch {
                app.ensureInitialized()
                val result = runCatching {
                    withContext(Dispatchers.IO) {
                        val (file, export) = app.container.backupManager.writeSnapshotToCacheFile(
                            this@SyncBackupActivity,
                            businessId,
                            actorUid
                        )
                        ReportExportGenerator.getShareableUri(this@SyncBackupActivity, file) to export
                    }
                }
                result.onSuccess { (uri, export) ->
                    Toast.makeText(
                        this@SyncBackupActivity,
                        getString(R.string.backup_saved_format, export.totalRecords),
                        Toast.LENGTH_SHORT
                    ).show()
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/json"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    app.container.appLockManager.suppressNextBackgroundLock()
                    startActivity(
                        Intent.createChooser(shareIntent, getString(R.string.btn_share_json_backup))
                    )
                    refreshPendingCounts()
                }.onFailure { err ->
                    Toast.makeText(
                        this@SyncBackupActivity,
                        getString(R.string.export_error, err.localizedMessage ?: "Share failed"),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        binding.restoreJsonBackupButton.setOnClickListener {
            app.container.appLockManager.suppressNextBackgroundLock()
            openJsonLauncher.launch(arrayOf("application/json", "*/*"))
        }
    }

    private fun startDriveAction(action: PendingDriveAction) {
        setDriveBusy(true)
        showDriveStatus(
            getString(
                if (action == PendingDriveAction.BACKUP) {
                    R.string.drive_sync_in_progress
                } else {
                    R.string.drive_loading_backups
                }
            ),
            isError = false,
            isNeutral = true
        )
        lifecycleScope.launch {
            app.ensureInitialized()
            when (val step = app.container.googleDriveBackupService.authorizeDriveAccess(this@SyncBackupActivity)) {
                is GoogleDriveBackupService.DriveAuthStep.Authorized -> {
                    executeDriveActionWithToken(action, step.accessToken)
                }
                is GoogleDriveBackupService.DriveAuthStep.ResolutionRequired -> {
                    pendingDriveAction = action
                    app.container.appLockManager.suppressNextBackgroundLock()
                    driveAuthLauncher.launch(
                        IntentSenderRequest.Builder(step.pendingIntent.intentSender).build()
                    )
                }
                is GoogleDriveBackupService.DriveAuthStep.Error -> {
                    setDriveBusy(false)
                    showDriveStatus(
                        getString(R.string.drive_sync_failed_format, step.message),
                        isError = true
                    )
                }
            }
        }
    }

    private fun executeDriveActionWithToken(action: PendingDriveAction, accessToken: String) {
        val (businessId, actorUid) = activeIds()
        val businessName = activeBusinessName()
        lifecycleScope.launch {
            app.ensureInitialized()
            when (action) {
                PendingDriveAction.BACKUP -> {
                    val res = app.container.googleDriveBackupService.syncWorkspaceToDrive(
                        accessToken = accessToken,
                        businessId = businessId,
                        businessName = businessName,
                        actorUid = actorUid
                    )
                    setDriveBusy(false)
                    res.onSuccess { summary ->
                        val msg = getString(
                            R.string.drive_sync_success_format,
                            summary.recordCount,
                            summary.fileName
                        )
                        showDriveStatus(msg, isError = false)
                        renderDriveMetadata()
                        refreshPendingCounts()
                        Toast.makeText(this@SyncBackupActivity, msg, Toast.LENGTH_SHORT).show()
                    }.onFailure { err ->
                        val msg = getString(
                            R.string.drive_sync_failed_format,
                            err.localizedMessage ?: "Google Drive sync failed"
                        )
                        showDriveStatus(msg, isError = true)
                        Toast.makeText(this@SyncBackupActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
                PendingDriveAction.RESTORE -> {
                    val listRes = app.container.googleDriveBackupService.listBackupFiles(accessToken)
                    setDriveBusy(false)
                    listRes.onSuccess { files ->
                        if (files.isEmpty()) {
                            val msg = getString(R.string.drive_no_backups_found)
                            showDriveStatus(msg, isError = false, isNeutral = true)
                            Toast.makeText(this@SyncBackupActivity, msg, Toast.LENGTH_LONG).show()
                        } else {
                            showDriveBackupChooser(accessToken, files)
                        }
                    }.onFailure { err ->
                        val msg = getString(
                            R.string.drive_sync_failed_format,
                            err.localizedMessage ?: "Could not read Google Drive backups"
                        )
                        showDriveStatus(msg, isError = true)
                        Toast.makeText(this@SyncBackupActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun showDriveBackupChooser(
        accessToken: String,
        files: List<GoogleDriveBackupService.DriveBackupFile>
    ) {
        if (files.size == 1) {
            confirmDriveRestore(accessToken, files.first())
            return
        }
        val labels = files.map { f ->
            val modified = f.modifiedTime.take(19).replace("T", " ")
            if (modified.isNotBlank()) "${f.name}\n$modified" else f.name
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(R.string.drive_select_backup_title)
            .setItems(labels) { _, which ->
                confirmDriveRestore(accessToken, files[which])
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmDriveRestore(
        accessToken: String,
        file: GoogleDriveBackupService.DriveBackupFile
    ) {
        AlertDialog.Builder(this)
            .setTitle(R.string.drive_restore_confirm_title)
            .setMessage(getString(R.string.drive_restore_confirm_message, file.name))
            .setPositiveButton(R.string.yes) { _, _ ->
                setDriveBusy(true)
                showDriveStatus(getString(R.string.drive_restoring_backup), isError = false, isNeutral = true)
                val (businessId, actorUid) = activeIds()
                lifecycleScope.launch {
                    app.ensureInitialized()
                    val res = app.container.googleDriveBackupService.restoreFromDriveFile(
                        accessToken = accessToken,
                        file = file,
                        targetBusinessId = businessId,
                        actorUid = actorUid
                    )
                    setDriveBusy(false)
                    when (res) {
                        is BackupManager.RestoreResult.Success -> {
                            val msg = getString(
                                R.string.restore_success_format,
                                res.restoredTotal,
                                res.transactionsRestored,
                                res.workflowsRestored,
                                res.contactsRestored,
                                res.limitsRestored
                            )
                            showDriveStatus(msg, isError = false)
                            Toast.makeText(this@SyncBackupActivity, msg, Toast.LENGTH_LONG).show()
                            refreshPendingCounts()
                        }
                        is BackupManager.RestoreResult.Error -> {
                            val msg = getString(R.string.drive_sync_failed_format, res.message)
                            showDriveStatus(msg, isError = true)
                            Toast.makeText(this@SyncBackupActivity, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNegativeButton(R.string.no, null)
            .show()
    }

    private fun setDriveBusy(busy: Boolean) {
        binding.driveBackupButton.isEnabled = !busy
        binding.driveRestoreButton.isEnabled = !busy
    }

    private fun showDriveStatus(message: String, isError: Boolean, isNeutral: Boolean = false) {
        binding.driveStatusBannerText.visibility = View.VISIBLE
        binding.driveStatusBannerText.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    isError -> R.color.wapp_status_failed
                    isNeutral -> R.color.wapp_text_secondary
                    else -> R.color.wapp_status_success
                }
            )
        )
        binding.driveStatusBannerText.text = message
    }

    private fun confirmRestore(uri: Uri) {
        AlertDialog.Builder(this)
            .setTitle(R.string.restore_confirm_title)
            .setMessage(R.string.restore_confirm_message)
            .setPositiveButton(R.string.yes) { _, _ ->
                val (businessId, actorUid) = activeIds()
                lifecycleScope.launch {
                    app.ensureInitialized()
                    val res = withContext(Dispatchers.IO) {
                        app.container.backupManager.restoreFromUri(
                            this@SyncBackupActivity,
                            uri,
                            businessId,
                            actorUid
                        )
                    }
                    when (res) {
                        is BackupManager.RestoreResult.Success -> {
                            val msg = getString(
                                R.string.restore_success_format,
                                res.restoredTotal,
                                res.transactionsRestored,
                                res.workflowsRestored,
                                res.contactsRestored,
                                res.limitsRestored
                            )
                            Toast.makeText(this@SyncBackupActivity, msg, Toast.LENGTH_LONG).show()
                            refreshPendingCounts()
                        }
                        is BackupManager.RestoreResult.Error -> {
                            Toast.makeText(
                                this@SyncBackupActivity,
                                res.message,
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
            .setNegativeButton(R.string.no, null)
            .show()
    }

    private fun observeHistoryAndAuditLogs() {
        val (businessId, _) = activeIds()
        lifecycleScope.launch {
            app.ensureInitialized()
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    app.container.database.backupRecordDao().observeBackups().collect { records ->
                        renderBackupHistory(records)
                    }
                }
                launch {
                    app.container.database.auditLogDao().observeAuditLogs(businessId).collect { logs ->
                        renderAuditLogs(logs)
                    }
                }
            }
        }
    }

    private fun renderBackupHistory(records: List<BackupRecordEntity>) {
        binding.emptyBackupHistoryText.visibility =
            if (records.isEmpty()) View.VISIBLE else View.GONE
        binding.backupHistoryContainer.removeAllViews()
        for (rec in records.take(15)) {
            val view = layoutInflater.inflate(
                R.layout.item_step_audit,
                binding.backupHistoryContainer,
                false
            )
            view.findViewById<TextView>(R.id.stepHeaderText).text =
                "${rec.type} · ${rec.status} (${rec.recordCount} records)"
            view.findViewById<TextView>(R.id.stepPromptText).text =
                "${ReceiptGenerator.formatTimestamp(rec.timestampMillis)} · ${rec.notes}"
            binding.backupHistoryContainer.addView(view)
        }
    }

    private fun renderAuditLogs(logs: List<AuditLogEntity>) {
        binding.emptyAuditLogsText.visibility =
            if (logs.isEmpty()) View.VISIBLE else View.GONE
        binding.auditLogsContainer.removeAllViews()
        for (log in logs.take(15)) {
            val view = layoutInflater.inflate(
                R.layout.item_step_audit,
                binding.auditLogsContainer,
                false
            )
            view.findViewById<TextView>(R.id.stepHeaderText).text =
                "${log.action} · ${log.targetType}"
            val detail = listOf(
                ReceiptGenerator.formatTimestamp(log.timestampMillis),
                log.newValue,
                log.note
            ).filter { it.isNotBlank() }.joinToString(" · ")
            view.findViewById<TextView>(R.id.stepPromptText).text = detail
            binding.auditLogsContainer.addView(view)
        }
    }
}
