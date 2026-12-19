package com.example.wapp

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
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
import com.example.wapp.data.local.entity.TransactionResponseEntity
import com.example.wapp.databinding.ActivityTransactionDetailBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class TransactionDetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TRANSACTION_ID = "extra_transaction_id"
    }

    private lateinit var binding: ActivityTransactionDetailBinding
    private lateinit var app: WappApplication
    private var transactionId: String = ""
    private var currentRecord: TransactionRecord? = null
    private var currentResponses: List<TransactionResponseEntity> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityTransactionDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication
        transactionId = intent.getStringExtra(EXTRA_TRANSACTION_ID)?.trim().orEmpty()
        if (transactionId.isEmpty()) {
            finish()
            return
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.topAppBar.setNavigationOnClickListener { finish() }

        binding.shareTextReceiptButton.setOnClickListener { shareTextReceipt() }
        binding.sharePdfReceiptButton.setOnClickListener { sharePdfReceipt() }
        binding.markSuccessButton.setOnClickListener {
            confirmManualResolution(TransactionStatus.SUCCESS)
        }
        binding.markFailedButton.setOnClickListener {
            confirmManualResolution(TransactionStatus.FAILED)
        }

        observeDetail()
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        app.container.appLockManager.recordUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    private fun observeDetail() {
        lifecycleScope.launch {
            app.ensureInitialized()
            launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    app.container.transactionRepository.observeTransactionById(transactionId)
                        .collect { record ->
                            if (record != null) {
                                currentRecord = record
                                bindRecord(record)
                            }
                        }
                }
            }
            launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    app.container.transactionRepository.observeResponsesForTransaction(transactionId)
                        .collect { steps ->
                            currentResponses = steps
                            bindSteps(steps)
                        }
                }
            }
        }
    }

    private fun activeBusinessName(): String {
        return app.container.sessionPrefs.getCachedSession()?.businessName
            ?.takeIf { it.isNotBlank() } ?: "Wapp Agent Workspace"
    }

    private fun resolveOperatorLabel(record: TransactionRecord): String {
        val session = app.container.sessionPrefs.getCachedSession()
        return if (session != null && (record.operatorUid == session.uid || record.operatorUid == "local")) {
            session.fullName.ifBlank { session.email.ifBlank { record.operatorUid } }
        } else {
            record.operatorUid.ifBlank { "Agent" }
        }
    }

    private fun bindRecord(record: TransactionRecord) {
        binding.detailTypeText.text = record.type
        binding.detailStatusBadge.text = record.status.name
        val (statusColor, statusBgColor) = when (record.status) {
            TransactionStatus.SUCCESS -> R.color.wapp_status_success to R.color.wapp_status_success_bg
            TransactionStatus.FAILED, TransactionStatus.CANCELLED -> R.color.wapp_status_failed to R.color.wapp_status_failed_bg
            TransactionStatus.PENDING, TransactionStatus.PROCESSING -> R.color.wapp_status_pending to R.color.wapp_status_pending_bg
            TransactionStatus.UNKNOWN -> R.color.wapp_status_unknown to R.color.wapp_status_unknown_bg
        }
        binding.detailStatusBadge.setTextColor(ContextCompat.getColor(this, statusColor))
        binding.detailStatusBadge.backgroundTintList = android.content.res.ColorStateList.valueOf(
            ContextCompat.getColor(this, statusBgColor)
        )

        val isStandard = InputValidator.isStandardTransactionType(record.type.trim())
        if (isStandard || record.amountPesewas > 0L) {
            binding.detailAmountText.text = "GHS ${InputValidator.formatPesewas(record.amountPesewas)}"
            binding.detailAmountText.visibility = View.VISIBLE
        } else {
            binding.detailAmountText.visibility = View.GONE
        }
        binding.detailBusinessText.text = "${getString(R.string.label_receipt_business)}: ${activeBusinessName()}"
        binding.detailReceiptIdText.text = "${getString(R.string.label_receipt_id)}: ${ReceiptGenerator.shortReceiptId(record.id)}"
        if (isStandard || record.phone.isNotBlank()) {
            binding.detailNumberText.text = "${getString(R.string.label_receipt_number)}: ${record.phone.ifBlank { "-" }}"
            binding.detailNumberText.visibility = View.VISIBLE
        } else {
            binding.detailNumberText.visibility = View.GONE
        }
        binding.detailSimText.text = "${getString(R.string.label_receipt_sim)}: SIM ${record.simSlot + 1} · ${record.network.ifBlank { "MTN Ghana" }}"
        binding.detailDateText.text = "${getString(R.string.label_receipt_date)}: ${ReceiptGenerator.formatTimestamp(record.timestampMillis)}"
        binding.detailOperatorText.text = "${getString(R.string.label_receipt_operator)}: ${resolveOperatorLabel(record)}"

        val networkRef = ReceiptGenerator.extractNetworkReference(record.responseText, record.reference)
        if (networkRef.isNotBlank()) {
            binding.detailNetworkRefText.text = "${getString(R.string.label_receipt_ref)}: $networkRef"
            binding.detailNetworkRefText.visibility = View.VISIBLE
        } else {
            binding.detailNetworkRefText.visibility = View.GONE
        }

        binding.detailResponseText.text = if (record.responseText.isNotBlank()) {
            record.responseText
        } else {
            getString(R.string.receipt_no_response)
        }

        val unresolved = record.status == TransactionStatus.UNKNOWN ||
            record.status == TransactionStatus.PENDING ||
            record.status == TransactionStatus.PROCESSING
        binding.manualResolveContainer.visibility = if (unresolved) View.VISIBLE else View.GONE
    }

    private fun bindSteps(steps: List<TransactionResponseEntity>) {
        binding.stepsAuditContainer.removeAllViews()
        if (steps.isEmpty()) {
            binding.emptyStepsText.visibility = View.VISIBLE
            return
        }
        binding.emptyStepsText.visibility = View.GONE
        val inflater = LayoutInflater.from(this)
        steps.forEach { step ->
            val row = inflater.inflate(R.layout.item_step_audit, binding.stepsAuditContainer, false)
            val header = row.findViewById<TextView>(R.id.stepHeaderText)
            val prompt = row.findViewById<TextView>(R.id.stepPromptText)

            val selectionDisplay = when (step.stepType) {
                StepType.PIN, StepType.MANUAL, StepType.REFERENCE -> getString(R.string.receipt_pin_masked)
                StepType.AUTO -> "Sent: ${step.selectionSent ?: "-"}"
            }
            header.text = "Step ${step.stepIndex + 1} (${step.stepType.name}) · $selectionDisplay"
            prompt.text = step.promptText.ifBlank { "-" }
            binding.stepsAuditContainer.addView(row)
        }
    }

    private fun confirmManualResolution(targetStatus: TransactionStatus) {
        AlertDialog.Builder(this)
            .setTitle(R.string.manual_resolve_confirm_title)
            .setMessage(getString(R.string.manual_resolve_confirm_msg, targetStatus.name))
            .setPositiveButton(R.string.yes) { _, _ ->
                lifecycleScope.launch {
                    app.container.transactionRepository.markManualResolution(
                        transactionId = transactionId,
                        newStatus = targetStatus
                    )
                    Toast.makeText(
                        this@TransactionDetailActivity,
                        getString(R.string.manual_resolve_updated, targetStatus.name),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun shareTextReceipt() {
        val record = currentRecord ?: return
        val text = ReceiptGenerator.buildPlainTextReceipt(
            record = record,
            businessName = activeBusinessName(),
            operatorLabel = resolveOperatorLabel(record),
            responses = currentResponses
        )
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Wapp Receipt ${ReceiptGenerator.shortReceiptId(record.id)}")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        app.container.appLockManager.suppressNextBackgroundLock()
        startActivity(Intent.createChooser(shareIntent, getString(R.string.receipt_share_chooser)))
    }

    private fun sharePdfReceipt() {
        val record = currentRecord ?: return
        val businessName = activeBusinessName()
        val operatorLabel = resolveOperatorLabel(record)
        val steps = currentResponses

        lifecycleScope.launch {
            try {
                val uri = withContext(Dispatchers.IO) {
                    val file = ReceiptGenerator.generatePdfReceipt(
                        context = this@TransactionDetailActivity,
                        record = record,
                        businessName = businessName,
                        operatorLabel = operatorLabel,
                        responses = steps
                    )
                    ReceiptGenerator.getShareablePdfUri(this@TransactionDetailActivity, file)
                }
                val pdfIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/pdf"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "Wapp Receipt ${ReceiptGenerator.shortReceiptId(record.id)}")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                app.container.appLockManager.suppressNextBackgroundLock()
                startActivity(Intent.createChooser(pdfIntent, getString(R.string.receipt_share_chooser)))
            } catch (e: Exception) {
                Toast.makeText(
                    this@TransactionDetailActivity,
                    "${getString(R.string.receipt_pdf_error)}: ${e.message}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
}
