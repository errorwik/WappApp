package com.example.wapp

import android.os.Bundle
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.example.wapp.data.local.entity.AppSettingsEntity
import com.example.wapp.databinding.ActivityLockSettingsBinding
import com.example.wapp.security.PasscodeHasher
import kotlinx.coroutines.launch

class LockSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLockSettingsBinding
    private lateinit var app: WappApplication

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        super.onCreate(savedInstanceState)
        binding = ActivityLockSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication

        ViewCompat.setOnApplyWindowInsetsListener(binding.lockSettingsRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.topAppBar.setNavigationOnClickListener { finish() }

        loadCurrentSettings()

        binding.saveLockSettingsButton.setOnClickListener { saveSettings() }
        binding.testLockNowButton.setOnClickListener {
            if (!app.container.appLockManager.isEnabled()) {
                Toast.makeText(this, getString(R.string.lock_require_passcode_first), Toast.LENGTH_SHORT).show()
            } else {
                app.container.appLockManager.lockNow(this)
            }
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        app.container.appLockManager.recordUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    private fun loadCurrentSettings() {
        val manager = app.container.appLockManager
        binding.enableLockSwitch.isChecked = manager.isEnabled()
        val bioAvailable = BiometricManager.from(this).canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.BIOMETRIC_WEAK
        ) == BiometricManager.BIOMETRIC_SUCCESS
        binding.enableBiometricSwitch.isEnabled = bioAvailable
        binding.enableBiometricSwitch.isChecked = bioAvailable && manager.isBiometricEnabled()

        when (manager.getTimeoutMinutes()) {
            1 -> binding.timeout1.isChecked = true
            2 -> binding.timeout2.isChecked = true
            15 -> binding.timeout15.isChecked = true
            30 -> binding.timeout30.isChecked = true
            else -> binding.timeout5.isChecked = true
        }
    }

    private fun saveSettings() {
        binding.newPasscodeLayout.error = null
        binding.confirmPasscodeLayout.error = null

        val manager = app.container.appLockManager
        val enableLock = binding.enableLockSwitch.isChecked
        val enableBio = binding.enableBiometricSwitch.isChecked
        val newPasscode = binding.newPasscodeEdit.text?.toString().orEmpty()
        val confirmPasscode = binding.confirmPasscodeEdit.text?.toString().orEmpty()

        val timeoutMinutes = when {
            binding.timeout1.isChecked -> 1
            binding.timeout2.isChecked -> 2
            binding.timeout15.isChecked -> 15
            binding.timeout30.isChecked -> 30
            else -> 5
        }

        if (newPasscode.isNotEmpty() || confirmPasscode.isNotEmpty()) {
            if (!PasscodeHasher.isValidFormat(newPasscode)) {
                binding.newPasscodeLayout.error = getString(R.string.error_passcode_format)
                return
            }
            if (newPasscode != confirmPasscode) {
                binding.confirmPasscodeLayout.error = "Passcodes do not match"
                return
            }
            manager.configurePasscode(
                newPasscode = newPasscode,
                enableLock = enableLock,
                enableBiometric = enableBio,
                timeoutMinutes = timeoutMinutes
            )
        } else {
            if (enableLock && !manager.hasPasscode()) {
                binding.newPasscodeLayout.error = getString(R.string.lock_require_passcode_first)
                return
            }
            manager.updateSettings(
                enableLock = enableLock,
                enableBiometric = enableBio,
                timeoutMinutes = timeoutMinutes
            )
        }

        lifecycleScope.launch {
            val dao = app.container.database.appSettingsDao()
            val existing = dao.getLocalSettings() ?: AppSettingsEntity()
            dao.upsertSettings(
                existing.copy(
                    inactivityTimeoutMinutes = timeoutMinutes,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }

        Toast.makeText(this, getString(R.string.lock_settings_saved), Toast.LENGTH_SHORT).show()
        finish()
    }
}
