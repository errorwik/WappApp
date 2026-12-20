package com.example.wapp

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.example.wapp.security.AppLockManager

object SupportReachoutHelper {

    const val SUPPORT_EMAIL = "ibrahimkosewasiu@gmail.com"
    const val SUPPORT_PHONE = "+233542775342"

    fun emailSupport(context: Context, appLockManager: AppLockManager? = null) {
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("mailto:$SUPPORT_EMAIL")
            putExtra(Intent.EXTRA_EMAIL, arrayOf(SUPPORT_EMAIL))
            putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.support_email_subject))
        }
        try {
            appLockManager?.suppressNextBackgroundLock()
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            copyToClipboard(
                context = context,
                label = "Support Email",
                value = SUPPORT_EMAIL,
                successMessage = context.getString(R.string.support_no_email_app, SUPPORT_EMAIL)
            )
        } catch (_: Exception) {
            copyToClipboard(
                context = context,
                label = "Support Email",
                value = SUPPORT_EMAIL,
                successMessage = context.getString(R.string.support_email_copied)
            )
        }
    }

    fun callSupport(context: Context, appLockManager: AppLockManager? = null) {
        val intent = Intent(Intent.ACTION_DIAL).apply {
            data = Uri.parse("tel:$SUPPORT_PHONE")
        }
        try {
            appLockManager?.suppressNextBackgroundLock()
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            copyToClipboard(
                context = context,
                label = "Support Phone",
                value = SUPPORT_PHONE,
                successMessage = context.getString(R.string.support_no_dialer_app, SUPPORT_PHONE)
            )
        } catch (_: Exception) {
            copyToClipboard(
                context = context,
                label = "Support Phone",
                value = SUPPORT_PHONE,
                successMessage = context.getString(R.string.support_phone_copied)
            )
        }
    }

    fun copyEmail(context: Context) {
        copyToClipboard(
            context = context,
            label = "Support Email",
            value = SUPPORT_EMAIL,
            successMessage = context.getString(R.string.support_email_copied)
        )
    }

    fun copyPhone(context: Context) {
        copyToClipboard(
            context = context,
            label = "Support Phone",
            value = SUPPORT_PHONE,
            successMessage = context.getString(R.string.support_phone_copied)
        )
    }

    private fun copyToClipboard(
        context: Context,
        label: String,
        value: String,
        successMessage: String
    ) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(context, successMessage, Toast.LENGTH_SHORT).show()
    }
}
