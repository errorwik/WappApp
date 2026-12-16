package com.example.wapp

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.example.wapp.data.remote.AuthOutcome
import com.example.wapp.databinding.ActivityLoginBinding
import kotlinx.coroutines.launch

class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private lateinit var app: WappApplication
    private var isBusy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        com.example.wapp.security.DisplaySecurityHelper.applySensitiveWindowFlagIfPhysicalDevice(window)
        super.onCreate(savedInstanceState)
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication

        ViewCompat.setOnApplyWindowInsetsListener(binding.loginRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.rememberDeviceCheck.isChecked = app.container.sessionPrefs.isRememberMeEnabled()
        binding.rememberDeviceCheck.setOnCheckedChangeListener { _, isChecked ->
            app.container.sessionPrefs.setRememberMeEnabled(isChecked)
        }

        binding.googleSignInButton.setOnClickListener {
            if (!isBusy) startInteractiveSignIn()
        }

        checkExistingOrAutoSignIn()
    }

    private fun checkExistingOrAutoSignIn() {
        setLoading(true, getString(R.string.login_checking_session))
        lifecycleScope.launch {
            app.ensureInitialized()
            val user = try {
                app.container.authRepository.attemptAutoSignIn(this@LoginActivity)
            } catch (_: Throwable) {
                null
            }
            if (user != null) {
                routeAuthenticatedUser()
            } else {
                setLoading(false, null)
            }
        }
    }

    private fun startInteractiveSignIn() {
        setLoading(true, null)
        lifecycleScope.launch {
            app.ensureInitialized()
            when (val outcome = app.container.authRepository.signInWithGoogle(this@LoginActivity)) {
                is AuthOutcome.Success -> routeAuthenticatedUser()
                AuthOutcome.Cancelled -> setLoading(false, getString(R.string.login_cancelled))
                is AuthOutcome.Error -> setLoading(false, outcome.message)
            }
        }
    }

    private suspend fun routeAuthenticatedUser() {
        val result = app.container.businessRepository.loadActiveSession()
        if (result.isFailure) {
            // Allow cached offline session if user already set up a business earlier
            val cached = app.container.sessionPrefs.getCachedSession()
            val uid = app.container.authRepository.currentUser()?.uid
            if (cached != null && cached.uid == uid) {
                openMain()
                return
            }
            val msg = result.exceptionOrNull()?.localizedMessage ?: "Failed to load workspace"
            setLoading(false, msg)
            return
        }

        val session = result.getOrNull()
        if (session == null) {
            startActivity(Intent(this, BusinessSetupActivity::class.java))
            finish()
        } else if (!session.active) {
            setLoading(false, getString(R.string.member_deactivated_notice))
        } else {
            openMain()
        }
    }

    private fun openMain() {
        val target = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        startActivity(target)
        finish()
    }

    private fun setLoading(loading: Boolean, message: String?) {
        isBusy = loading
        binding.googleSignInButton.isEnabled = !loading
        binding.loginProgress.visibility = if (loading) View.VISIBLE else View.GONE
        if (message.isNullOrBlank()) {
            binding.loginStatusText.visibility = View.GONE
        } else {
            binding.loginStatusText.text = message
            binding.loginStatusText.setTextColor(
                getColor(if (loading) R.color.wapp_text_secondary else R.color.wapp_status_failed)
            )
            binding.loginStatusText.visibility = View.VISIBLE
        }
    }
}
