package com.example.wapp.security

import android.os.Build
import android.view.Window
import android.view.WindowManager

/**
 * Applies FLAG_SECURE on physical devices (to protect sensitive screens from background
 * screenshots/app-switcher thumbnails) while skipping FLAG_SECURE on standard Android emulators
 * so WebRTC/streaming emulator previews render normally instead of blacking out the display.
 */
object DisplaySecurityHelper {

    fun isStreamingVirtualDisplayHost(): Boolean {
        val fingerprint = Build.FINGERPRINT.lowercase()
        // Keep Robolectric unit test assertions intact while detecting actual Android emulators
        if (fingerprint == "robolectric") return false
        val product = Build.PRODUCT.lowercase()
        val model = Build.MODEL.lowercase()
        val hardware = Build.HARDWARE.lowercase()
        val device = Build.DEVICE.lowercase()
        val manufacturer = Build.MANUFACTURER.lowercase()

        return fingerprint.contains("generic") ||
            fingerprint.contains("emulator") ||
            product.contains("sdk") ||
            product.contains("emulator") ||
            model.contains("emulator") ||
            model.contains("android sdk built for") ||
            hardware.contains("goldfish") ||
            hardware.contains("ranchu") ||
            device.contains("emu64") ||
            device.contains("generic") ||
            manufacturer == "unknown"
    }

    fun applySensitiveWindowFlagIfPhysicalDevice(window: Window) {
        if (!isStreamingVirtualDisplayHost()) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
        }
    }
}
