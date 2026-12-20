package com.example.wapp

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.example.wapp.data.local.entity.AppSettingsEntity
import com.example.wapp.data.repository.LimitRepository.EnforcementMode
import com.example.wapp.databinding.ActivitySettingsBinding
import com.example.wapp.security.DisplaySecurityHelper
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var app: WappApplication

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        DisplaySecurityHelper.applySensitiveWindowFlagIfPhysicalDevice(window)
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.topAppBar.setNavigationOnClickListener { finish() }

        refreshSimLabels()
        loadSettings()
        binding.saveButton.setOnClickListener { saveSettings() }
        binding.advancedLimitsButton.setOnClickListener {
            startActivity(Intent(this, LimitsActivity::class.java))
        }
        binding.appLockSettingsButton.setOnClickListener {
            startActivity(Intent(this, LockSettingsActivity::class.java))
        }
        binding.helpGuideButton.setOnClickListener {
            startActivity(Intent(this, HelpGuideActivity::class.java))
        }
        binding.supportCard.supportEmailBtn.setOnClickListener {
            SupportReachoutHelper.emailSupport(this, app.container.appLockManager)
        }
        binding.supportCard.supportCallBtn.setOnClickListener {
            SupportReachoutHelper.callSupport(this, app.container.appLockManager)
        }
        binding.supportCard.supportCopyEmailBtn.setOnClickListener {
            SupportReachoutHelper.copyEmail(this)
        }
        binding.supportCard.supportCopyPhoneBtn.setOnClickListener {
            SupportReachoutHelper.copyPhone(this)
        }
    }

    override fun onResume() {
        super.onResume()
        loadSettings()
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        app.container.appLockManager.recordUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    private fun refreshSimLabels() {
        val sims = SimSlotHelper.getAvailableSims(this)
        sims.getOrNull(0)?.let { binding.defaultSim0.text = it.radioLabel }
        sims.getOrNull(1)?.let { binding.defaultSim1.text = it.radioLabel }
    }

    private fun activeBusinessId(): String {
        return app.container.sessionPrefs.getCachedSession()?.businessId ?: "local"
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        binding.cashInLimit.editText?.setText(prefs.getInt("limit_cash_in", 0).toString())
        binding.cashOutLimit.editText?.setText(prefs.getInt("limit_cash_out", 0).toString())
        binding.airtimeLimit.editText?.setText(prefs.getInt("limit_airtime", 0).toString())
        binding.payMerchantLimit.editText?.setText(prefs.getInt("limit_pay_merchant", 0).toString())
        binding.customLimit.editText?.setText(prefs.getInt("limit_custom", 0).toString())

        when (prefs.getString("alert_mode", "vibration")) {
            "sound" -> binding.alertSound.isChecked = true
            "both" -> binding.alertBoth.isChecked = true
            else -> binding.alertVibration.isChecked = true
        }

        binding.notifyTxResultSwitch.isChecked =
            prefs.getBoolean(WappNotificationHelper.KEY_NOTIFY_TX_RESULT, true)
        binding.notifyLimitBreachSwitch.isChecked =
            prefs.getBoolean(WappNotificationHelper.KEY_NOTIFY_LIMIT_BREACH, true)

        val fallbackSim = prefs.getInt("default_sim_slot", 0)
        if (fallbackSim == 1) {
            binding.defaultSim1.isChecked = true
        } else {
            binding.defaultSim0.isChecked = true
        }

        lifecycleScope.launch {
            app.ensureInitialized()
            val roomSettings = app.container.database.appSettingsDao().getLocalSettings()
            if (roomSettings != null) {
                if (roomSettings.defaultSimSlot == 1) {
                    binding.defaultSim1.isChecked = true
                } else {
                    binding.defaultSim0.isChecked = true
                }
            }
            val limits = app.container.limitRepository.getAllLimitsWithDefaults(activeBusinessId())
                .associateBy { it.transactionType }
            limits["Cash In"]?.let {
                binding.cashInLimit.editText?.setText((it.perTransactionMaxPesewas / 100L).toString())
            }
            limits["Cash Out"]?.let {
                binding.cashOutLimit.editText?.setText((it.perTransactionMaxPesewas / 100L).toString())
            }
            limits["Airtime"]?.let {
                binding.airtimeLimit.editText?.setText((it.perTransactionMaxPesewas / 100L).toString())
            }
            limits["Pay Merchant"]?.let {
                binding.payMerchantLimit.editText?.setText((it.perTransactionMaxPesewas / 100L).toString())
            }
            limits["Custom"]?.let {
                binding.customLimit.editText?.setText((it.perTransactionMaxPesewas / 100L).toString())
            }
        }
    }

    private fun saveSettings() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val alertMode = when {
            binding.alertSound.isChecked -> "sound"
            binding.alertBoth.isChecked -> "both"
            else -> "vibration"
        }
        val defaultSimSlot = if (binding.defaultSim1.isChecked) 1 else 0

        val cashInCedis = binding.cashInLimit.editText?.text?.toString()?.toIntOrNull() ?: 0
        val cashOutCedis = binding.cashOutLimit.editText?.text?.toString()?.toIntOrNull() ?: 0
        val airtimeCedis = binding.airtimeLimit.editText?.text?.toString()?.toIntOrNull() ?: 0
        val payMerchantCedis = binding.payMerchantLimit.editText?.text?.toString()?.toIntOrNull() ?: 0
        val customCedis = binding.customLimit.editText?.text?.toString()?.toIntOrNull() ?: 0

        prefs.edit()
            .putInt("limit_cash_in", cashInCedis)
            .putInt("limit_cash_out", cashOutCedis)
            .putInt("limit_airtime", airtimeCedis)
            .putInt("limit_pay_merchant", payMerchantCedis)
            .putInt("limit_custom", customCedis)
            .putString("alert_mode", alertMode)
            .putInt("default_sim_slot", defaultSimSlot)
            .putBoolean(WappNotificationHelper.KEY_NOTIFY_TX_RESULT, binding.notifyTxResultSwitch.isChecked)
            .putBoolean(WappNotificationHelper.KEY_NOTIFY_LIMIT_BREACH, binding.notifyLimitBreachSwitch.isChecked)
            .apply()

        lifecycleScope.launch {
            app.ensureInitialized()
            val businessId = activeBusinessId()
            val dao = app.container.database.appSettingsDao()
            val existing = dao.getLocalSettings()
            val updated = (existing ?: AppSettingsEntity()).copy(
                id = "local",
                businessId = businessId,
                alertMode = alertMode,
                defaultSimSlot = defaultSimSlot,
                updatedAt = System.currentTimeMillis()
            )
            dao.upsertSettings(updated)

            // Sync quick per-transaction limits into Room while preserving daily/weekly/monthly/mode
            val limitPairs = listOf(
                "Cash In" to cashInCedis,
                "Cash Out" to cashOutCedis,
                "Airtime" to airtimeCedis,
                "Pay Merchant" to payMerchantCedis,
                "Custom" to customCedis
            )
            for ((txType, cedis) in limitPairs) {
                val existingRule = app.container.limitRepository.getLimitForType(businessId, txType)
                app.container.limitRepository.saveLimit(
                    businessId = businessId,
                    transactionType = txType,
                    perTransactionMaxPesewas = cedis.coerceAtLeast(0).toLong() * 100L,
                    dailyMaxPesewas = existingRule.dailyMaxPesewas,
                    weeklyMaxPesewas = existingRule.weeklyMaxPesewas,
                    monthlyMaxPesewas = existingRule.monthlyMaxPesewas,
                    enforcementMode = EnforcementMode.fromString(existingRule.enforcementMode)
                )
            }

            Toast.makeText(this@SettingsActivity, getString(R.string.settings_saved), Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
