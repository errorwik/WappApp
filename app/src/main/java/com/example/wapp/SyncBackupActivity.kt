package com.example.wapp

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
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
import com.example.wapp.databinding.ActivitySyncBackupBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SyncBackupActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySyncBackupBinding
    private lateinit var app: WappApplication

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
        refreshPendingCounts()
        observeHistoryAndAuditLogs()
    }

    override fun onResume() {
        super.onResume()
        renderWorkspaceHeader()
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

    private fun renderWorkspaceHeader() {
        val session = app.container.sessionPrefs.getCachedSession()
        if (session != null) {
            binding.syncWorkspaceText.text =
                "Workspace: ${session.businessName} (${session.role.name})"
        } else {
            binding.syncWorkspaceText.text = getString(R.string.sync_workspace_local)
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
            openJsonLauncher.launch(arrayOf("application/json", "*/*"))
        }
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
