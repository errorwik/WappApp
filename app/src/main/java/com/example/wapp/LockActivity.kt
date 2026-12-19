package com.example.wapp

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.example.wapp.databinding.ActivityLockBinding
import kotlinx.coroutines.launch

class LockActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLockBinding
    private lateinit var app: WappApplication
    private val uiHandler = Handler(Looper.getMainLooper())
    private val lockoutTicker = object : Runnable {
        override fun run() {
            val remaining = app.container.appLockManager.remainingLockoutSeconds()
            if (remaining > 0L) {
                renderLockoutState(remaining)
                uiHandler.postDelayed(this, 1_000L)
            } else {
                clearLockoutState()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        com.example.wapp.security.DisplaySecurityHelper.applySensitiveWindowFlagIfPhysicalDevice(window)
        super.onCreate(savedInstanceState)
        binding = ActivityLockBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication

        ViewCompat.setOnApplyWindowInsetsListener(binding.lockRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // Prevent Back button from bypassing App Lock
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                moveTaskToBack(true)
            }
        })

        binding.unlockButton.setOnClickListener { unlockWithPasscode() }
        binding.forgotPasscodeButton.setOnClickListener { confirmForgotPasscode() }

        val canUseBiometric = app.container.appLockManager.isBiometricEnabled() && isBiometricAvailable()
        if (canUseBiometric) {
            binding.biometricButton.visibility = View.VISIBLE
            binding.biometricButton.setOnClickListener { showBiometricPrompt() }
            showBiometricPrompt()
        } else {
            binding.biometricButton.visibility = View.GONE
        }

        syncLockoutUi()
    }

    override fun onResume() {
        super.onResume()
        syncLockoutUi()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(lockoutTicker)
        super.onDestroy()
    }

    private fun syncLockoutUi() {
        uiHandler.removeCallbacks(lockoutTicker)
        val remaining = app.container.appLockManager.remainingLockoutSeconds()
        if (remaining > 0L) {
            renderLockoutState(remaining)
            uiHandler.postDelayed(lockoutTicker, 1_000L)
        } else {
            clearLockoutState()
        }
    }

    private fun renderLockoutState(remainingSeconds: Long) {
        binding.unlockButton.isEnabled = false
        binding.passcodeEdit.isEnabled = false
        val formatted = formatCooldown(remainingSeconds)
        binding.passcodeInputLayout.error = getString(R.string.error_passcode_locked_out, formatted)
    }

    private fun clearLockoutState() {
        binding.unlockButton.isEnabled = true
        binding.passcodeEdit.isEnabled = true
        if (binding.passcodeInputLayout.error?.toString()?.startsWith("Too many attempts") == true) {
            binding.passcodeInputLayout.error = null
        }
    }

    private fun formatCooldown(totalSeconds: Long): String {
        val mins = totalSeconds / 60L
        val secs = totalSeconds % 60L
        return if (mins > 0L) {
            "${mins}m ${secs}s"
        } else {
            "${secs}s"
        }
    }

    private fun unlockWithPasscode() {
        val lockManager = app.container.appLockManager
        if (lockManager.isInLockout()) {
            syncLockoutUi()
            return
        }
        binding.passcodeInputLayout.error = null
        val candidate = binding.passcodeEdit.text?.toString().orEmpty()
        if (lockManager.unlockWithPasscode(candidate)) {
            finish()
        } else {
            binding.passcodeEdit.text?.clear()
            val remainingLockout = lockManager.remainingLockoutSeconds()
            if (remainingLockout > 0L) {
                syncLockoutUi()
            } else {
                val left = lockManager.remainingAttemptsBeforeLockout()
                binding.passcodeInputLayout.error = if (left in 1..3) {
                    getString(R.string.error_passcode_attempts_remaining, left)
                } else {
                    getString(R.string.error_passcode_invalid)
                }
            }
        }
    }

    private fun isBiometricAvailable(): Boolean {
        val manager = BiometricManager.from(this)
        val result = manager.canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.BIOMETRIC_WEAK
        )
        return result == BiometricManager.BIOMETRIC_SUCCESS
    }

    private fun showBiometricPrompt() {
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    app.container.appLockManager.unlockWithBiometric()
                    finish()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON &&
                        errorCode != BiometricPrompt.ERROR_USER_CANCELED
                    ) {
                        Toast.makeText(this@LockActivity, errString, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.biometric_prompt_title))
            .setSubtitle(getString(R.string.biometric_prompt_subtitle))
            .setNegativeButtonText(getString(R.string.biometric_prompt_negative))
            .setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.BIOMETRIC_WEAK
            )
            .build()

        prompt.authenticate(promptInfo)
    }

    private fun confirmForgotPasscode() {
        AlertDialog.Builder(this)
            .setTitle(R.string.forgot_passcode_title)
            .setMessage(R.string.forgot_passcode_message)
            .setPositiveButton(R.string.btn_sign_out) { _, _ ->
                lifecycleScope.launch {
                    app.container.messageRepository.stopListeners()
                    app.container.appLockManager.clearOnSignOut()
                    app.container.authRepository.signOut(this@LockActivity)
                    startActivity(Intent(this@LockActivity, LoginActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    })
                    finish()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
