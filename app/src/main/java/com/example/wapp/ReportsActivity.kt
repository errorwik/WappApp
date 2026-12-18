package com.example.wapp

import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.wapp.data.repository.ReportsRepository
import com.example.wapp.databinding.ActivityReportsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class ReportsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityReportsBinding
    private lateinit var app: WappApplication

    private var allTransactions: List<TransactionRecord> = emptyList()
    private var currentPeriod: ReportsRepository.ReportPeriod = ReportsRepository.ReportPeriod.TODAY
    private var currentSummary: ReportsRepository.BusinessReportSummary =
        ReportsRepository.buildReport(emptyList(), ReportsRepository.ReportPeriod.TODAY)
    private var reportJob: kotlinx.coroutines.Job? = null

    private val saveCsvLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val recordsToExport = currentSummary.records
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                ReportExportGenerator.writeCsvToUri(this@ReportsActivity, uri, recordsToExport)
            }
            result.onSuccess { count ->
                Toast.makeText(
                    this@ReportsActivity,
                    getString(R.string.export_csv_saved, count),
                    Toast.LENGTH_SHORT
                ).show()
            }.onFailure { err ->
                Toast.makeText(
                    this@ReportsActivity,
                    getString(R.string.export_error, err.localizedMessage ?: "CSV write error"),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        com.example.wapp.security.DisplaySecurityHelper.applySensitiveWindowFlagIfPhysicalDevice(window)
        super.onCreate(savedInstanceState)
        binding = ActivityReportsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication

        ViewCompat.setOnApplyWindowInsetsListener(binding.reportsRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.topAppBar.setNavigationOnClickListener { finish() }
        setupPeriodChips()
        setupExportButtons()
        observeTransactions()
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        app.container.appLockManager.recordUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    private fun setupPeriodChips() {
        binding.periodChipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: R.id.chip_period_today
            currentPeriod = when (checkedId) {
                R.id.chip_period_week -> ReportsRepository.ReportPeriod.WEEKLY
                R.id.chip_period_month -> ReportsRepository.ReportPeriod.MONTHLY
                R.id.chip_period_all -> ReportsRepository.ReportPeriod.ALL_TIME
                else -> ReportsRepository.ReportPeriod.TODAY
            }
            renderReport()
        }
    }

    private fun setupExportButtons() {
        binding.exportCsvButton.setOnClickListener {
            val slug = currentPeriod.name.lowercase(Locale.US)
            app.container.appLockManager.suppressNextBackgroundLock()
            saveCsvLauncher.launch("wapp_report_${slug}_${System.currentTimeMillis()}.csv")
        }

        binding.shareCsvButton.setOnClickListener {
            val records = currentSummary.records
            val slug = currentPeriod.name.lowercase(Locale.US)
            lifecycleScope.launch {
                val shareUri = withContext(Dispatchers.IO) {
                    val file = ReportExportGenerator.writeCsvToCacheFile(
                        this@ReportsActivity,
                        records,
                        "wapp_report_$slug"
                    )
                    ReportExportGenerator.getShareableUri(this@ReportsActivity, file)
                }
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/csv"
                    putExtra(Intent.EXTRA_STREAM, shareUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                app.container.appLockManager.suppressNextBackgroundLock()
                startActivity(Intent.createChooser(shareIntent, getString(R.string.share_report_chooser)))
            }
        }

        binding.exportPdfButton.setOnClickListener {
            val summary = currentSummary
            val businessName = app.container.sessionPrefs.getCachedSession()?.businessName
                ?: "Wapp Agent Workspace"
            lifecycleScope.launch {
                val result = runCatching {
                    withContext(Dispatchers.IO) {
                        val file = ReportExportGenerator.generateSummaryPdf(
                            this@ReportsActivity,
                            businessName,
                            summary
                        )
                        ReportExportGenerator.getShareableUri(this@ReportsActivity, file)
                    }
                }
                result.onSuccess { uri ->
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/pdf"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    app.container.appLockManager.suppressNextBackgroundLock()
                    startActivity(Intent.createChooser(shareIntent, getString(R.string.share_report_chooser)))
                }.onFailure { err ->
                    Toast.makeText(
                        this@ReportsActivity,
                        getString(R.string.export_error, err.localizedMessage ?: "PDF error"),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun observeTransactions() {
        lifecycleScope.launch {
            app.ensureInitialized()
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.container.transactionRepository.observeTransactions().collect { records ->
                    allTransactions = records
                    renderReport()
                }
            }
        }
    }

    private fun renderReport() {
        val snapshot = allTransactions
        val period = currentPeriod
        reportJob?.cancel()
        if (snapshot.size <= 150) {
            bindReportSummary(ReportsRepository.buildReport(snapshot, period))
            return
        }
        reportJob = lifecycleScope.launch {
            val summary = withContext(Dispatchers.Default) {
                ReportsRepository.buildReport(snapshot, period)
            }
            bindReportSummary(summary)
        }
    }

    private fun bindReportSummary(summary: ReportsRepository.BusinessReportSummary) {
        currentSummary = summary

        binding.reportVolumeText.text =
            "GHS ${InputValidator.formatPesewas(summary.totalSuccessPesewas)}"
        binding.reportCountsText.text = getString(
            R.string.report_kpi_counts_format,
            summary.totalCount,
            summary.successCount,
            summary.failedCount,
            summary.pendingOrUnknownCount
        )

        binding.emptyReportText.visibility =
            if (summary.byType.isEmpty()) View.VISIBLE else View.GONE

        binding.byTypeContainer.removeAllViews()
        for (row in summary.byType) {
            val view = layoutInflater.inflate(
                R.layout.item_step_audit,
                binding.byTypeContainer,
                false
            )
            view.findViewById<TextView>(R.id.stepHeaderText).text =
                "${row.type} · GHS ${InputValidator.formatPesewas(row.successPesewas)}"
            view.findViewById<TextView>(R.id.stepPromptText).text =
                "${row.successCount} successful of ${row.totalCount} total"
            binding.byTypeContainer.addView(view)
        }

        binding.byOperatorContainer.removeAllViews()
        if (summary.byOperator.isEmpty()) {
            val emptyRow = layoutInflater.inflate(
                R.layout.item_step_audit,
                binding.byOperatorContainer,
                false
            )
            emptyRow.findViewById<TextView>(R.id.stepHeaderText).text =
                getString(R.string.empty_report_period)
            emptyRow.findViewById<TextView>(R.id.stepPromptText).visibility = View.GONE
            binding.byOperatorContainer.addView(emptyRow)
        } else {
            for (op in summary.byOperator) {
                val view = layoutInflater.inflate(
                    R.layout.item_step_audit,
                    binding.byOperatorContainer,
                    false
                )
                val opLabel = if (op.operatorUid == "local") "Local Operator" else "UID: ${op.operatorUid.take(12)}"
                view.findViewById<TextView>(R.id.stepHeaderText).text =
                    "$opLabel · GHS ${InputValidator.formatPesewas(op.successPesewas)}"
                view.findViewById<TextView>(R.id.stepPromptText).text =
                    "${op.successCount} successful of ${op.totalCount} total"
                binding.byOperatorContainer.addView(view)
            }
        }
    }
}
