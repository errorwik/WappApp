package com.example.wapp

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.example.wapp.data.local.entity.AppSettingsEntity
import com.example.wapp.databinding.ActivitySettingsBinding
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var app: WappApplication

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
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
        binding.appLockSettingsButton.setOnClickListener {
            startActivity(Intent(this, LockSettingsActivity::class.java))
        }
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

        val fallbackSim = prefs.getInt("default_sim_slot", 0)
        if (fallbackSim == 1) {
            binding.defaultSim1.isChecked = true
        } else {
            binding.defaultSim0.isChecked = true
        }

        lifecycleScope.launch {
            val roomSettings = app.container.database.appSettingsDao().getLocalSettings()
            if (roomSettings != null) {
                if (roomSettings.defaultSimSlot == 1) {
                    binding.defaultSim1.isChecked = true
                } else {
                    binding.defaultSim0.isChecked = true
                }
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

        prefs.edit()
            .putInt("limit_cash_in", binding.cashInLimit.editText?.text?.toString()?.toIntOrNull() ?: 0)
            .putInt("limit_cash_out", binding.cashOutLimit.editText?.text?.toString()?.toIntOrNull() ?: 0)
            .putInt("limit_airtime", binding.airtimeLimit.editText?.text?.toString()?.toIntOrNull() ?: 0)
            .putInt("limit_pay_merchant", binding.payMerchantLimit.editText?.text?.toString()?.toIntOrNull() ?: 0)
            .putInt("limit_custom", binding.customLimit.editText?.text?.toString()?.toIntOrNull() ?: 0)
            .putString("alert_mode", alertMode)
            .putInt("default_sim_slot", defaultSimSlot)
            .apply()

        lifecycleScope.launch {
            val dao = app.container.database.appSettingsDao()
            val existing = dao.getLocalSettings()
            val session = app.container.sessionPrefs.getCachedSession()
            val updated = (existing ?: AppSettingsEntity()).copy(
                id = "local",
                businessId = session?.businessId ?: existing?.businessId ?: "local",
                alertMode = alertMode,
                defaultSimSlot = defaultSimSlot,
                updatedAt = System.currentTimeMillis()
            )
            dao.upsertSettings(updated)
            Toast.makeText(this@SettingsActivity, getString(R.string.settings_saved), Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
