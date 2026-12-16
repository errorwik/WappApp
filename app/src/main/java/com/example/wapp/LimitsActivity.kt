package com.example.wapp

import android.os.Bundle
import android.view.MotionEvent
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.example.wapp.data.local.entity.TransactionLimitEntity
import com.example.wapp.data.repository.LimitRepository.EnforcementMode
import com.example.wapp.databinding.ActivityLimitsBinding
import com.example.wapp.security.DisplaySecurityHelper
import kotlinx.coroutines.launch

class LimitsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLimitsBinding
    private lateinit var app: WappApplication
    private var selectedType: String = "Cash In"

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        DisplaySecurityHelper.applySensitiveWindowFlagIfPhysicalDevice(window)
        super.onCreate(savedInstanceState)
        binding = ActivityLimitsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.topAppBar.setNavigationOnClickListener { finish() }

        binding.txTypeChipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val checked = checkedIds.firstOrNull() ?: R.id.chipCashIn
            selectedType = when (checked) {
                R.id.chipCashOut -> "Cash Out"
                R.id.chipAirtime -> "Airtime"
                R.id.chipPayMerchant -> "Pay Merchant"
                R.id.chipCustom -> "Custom"
                else -> "Cash In"
            }
            loadSelectedRuleAndSummary()
        }

        binding.saveLimitRuleButton.setOnClickListener { saveCurrentRule() }

        loadSelectedRuleAndSummary()
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        app.container.appLockManager.recordUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    private fun activeBusinessId(): String {
        return app.container.sessionPrefs.getCachedSession()?.businessId ?: "local"
    }

    private fun loadSelectedRuleAndSummary() {
        lifecycleScope.launch {
            app.ensureInitialized()
            val businessId = activeBusinessId()
            val rule = app.container.limitRepository.getLimitForType(businessId, selectedType)
            bindRuleToForm(rule)

            val allRules = app.container.limitRepository.getAllLimitsWithDefaults(businessId)
            renderSummaryList(allRules)
        }
    }

    private fun bindRuleToForm(rule: TransactionLimitEntity) {
        binding.perTxMaxLayout.error = null
        binding.dailyMaxLayout.error = null
        binding.weeklyMaxLayout.error = null
        binding.monthlyMaxLayout.error = null

        binding.perTxMaxEdit.setText(formatPesewasForInput(rule.perTransactionMaxPesewas))
        binding.dailyMaxEdit.setText(formatPesewasForInput(rule.dailyMaxPesewas))
        binding.weeklyMaxEdit.setText(formatPesewasForInput(rule.weeklyMaxPesewas))
        binding.monthlyMaxEdit.setText(formatPesewasForInput(rule.monthlyMaxPesewas))

        if (EnforcementMode.fromString(rule.enforcementMode) == EnforcementMode.BLOCK) {
            binding.enforcementBlockRadio.isChecked = true
        } else {
            binding.enforcementWarnRadio.isChecked = true
        }
    }

    private fun parseOptionalLimitPesewas(raw: String): Long? {
        val cleaned = raw.trim()
        if (cleaned.isEmpty() || cleaned == "0" || cleaned == "0.0" || cleaned == "0.00") {
            return 0L
        }
        return InputValidator.parsePesewas(cleaned)
    }

    private fun formatPesewasForInput(pesewas: Long): String {
        return if (pesewas <= 0L) "0" else InputValidator.formatForUssdInput(pesewas)
    }

    private fun saveCurrentRule() {
        binding.perTxMaxLayout.error = null
        binding.dailyMaxLayout.error = null
        binding.weeklyMaxLayout.error = null
        binding.monthlyMaxLayout.error = null

        val perTx = parseOptionalLimitPesewas(binding.perTxMaxEdit.text?.toString().orEmpty())
        if (perTx == null) {
            binding.perTxMaxLayout.error = getString(R.string.error_limit_amount)
            return
        }
        val daily = parseOptionalLimitPesewas(binding.dailyMaxEdit.text?.toString().orEmpty())
        if (daily == null) {
            binding.dailyMaxLayout.error = getString(R.string.error_limit_amount)
            return
        }
        val weekly = parseOptionalLimitPesewas(binding.weeklyMaxEdit.text?.toString().orEmpty())
        if (weekly == null) {
            binding.weeklyMaxLayout.error = getString(R.string.error_limit_amount)
            return
        }
        val monthly = parseOptionalLimitPesewas(binding.monthlyMaxEdit.text?.toString().orEmpty())
        if (monthly == null) {
            binding.monthlyMaxLayout.error = getString(R.string.error_limit_amount)
            return
        }

        val mode = if (binding.enforcementBlockRadio.isChecked) {
            EnforcementMode.BLOCK
        } else {
            EnforcementMode.WARN
        }

        lifecycleScope.launch {
            app.ensureInitialized()
            app.container.limitRepository.saveLimit(
                businessId = activeBusinessId(),
                transactionType = selectedType,
                perTransactionMaxPesewas = perTx,
                dailyMaxPesewas = daily,
                weeklyMaxPesewas = weekly,
                monthlyMaxPesewas = monthly,
                enforcementMode = mode
            )
            Toast.makeText(
                this@LimitsActivity,
                getString(R.string.limit_rule_saved, selectedType),
                Toast.LENGTH_SHORT
            ).show()
            loadSelectedRuleAndSummary()
        }
    }

    private fun renderSummaryList(rules: List<TransactionLimitEntity>) {
        binding.limitsSummaryContainer.removeAllViews()
        for (rule in rules) {
            val card = layoutInflater.inflate(
                R.layout.item_step_audit,
                binding.limitsSummaryContainer,
                false
            )
            val title = card.findViewById<TextView>(R.id.stepHeaderText)
            val detail = card.findViewById<TextView>(R.id.stepPromptText)

            title.text = "${rule.transactionType} · ${rule.enforcementMode}"
            detail.text = listOf(
                "Tx: ${fmt(rule.perTransactionMaxPesewas)}",
                "Day: ${fmt(rule.dailyMaxPesewas)}",
                "Week: ${fmt(rule.weeklyMaxPesewas)}",
                "Month: ${fmt(rule.monthlyMaxPesewas)}"
            ).joinToString(" | ")

            card.setOnClickListener {
                when (rule.transactionType) {
                    "Cash Out" -> binding.chipCashOut.isChecked = true
                    "Airtime" -> binding.chipAirtime.isChecked = true
                    "Pay Merchant" -> binding.chipPayMerchant.isChecked = true
                    "Custom" -> binding.chipCustom.isChecked = true
                    else -> binding.chipCashIn.isChecked = true
                }
            }
            binding.limitsSummaryContainer.addView(card)
        }
    }

    private fun fmt(pesewas: Long): String {
        return if (pesewas <= 0L) "Off" else "GHS ${InputValidator.formatPesewas(pesewas)}"
    }
}
