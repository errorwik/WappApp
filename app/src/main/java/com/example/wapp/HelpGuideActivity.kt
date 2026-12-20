package com.example.wapp

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.wapp.databinding.ActivityHelpGuideBinding
import com.example.wapp.security.DisplaySecurityHelper

class HelpGuideActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHelpGuideBinding
    private lateinit var app: WappApplication

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        DisplaySecurityHelper.applySensitiveWindowFlagIfPhysicalDevice(window)
        super.onCreate(savedInstanceState)
        binding = ActivityHelpGuideBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication

        ViewCompat.setOnApplyWindowInsetsListener(binding.helpGuideRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.topAppBar.setNavigationOnClickListener { finish() }

        binding.openAccessibilityButton.setOnClickListener {
            app.container.appLockManager.suppressNextBackgroundLock()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.openAppInfoButton.setOnClickListener {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            app.container.appLockManager.suppressNextBackgroundLock()
            startActivity(intent)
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

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        app.container.appLockManager.recordUserInteraction()
        return super.dispatchTouchEvent(ev)
    }
}
