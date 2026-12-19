package com.example.wapp

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Posts local Android notifications for transaction outcomes, USSD pause reminders,
 * and transaction limit breaches. Respects user settings and Android 13+ POST_NOTIFICATIONS
 * without throwing SecurityException when permission is denied.
 */
object WappNotificationHelper {

    const val CHANNEL_TRANSACTIONS = "wapp_transactions"
    const val CHANNEL_ALERTS = "wapp_alerts"
    const val CHANNEL_MESSAGES = "wapp_messages"

    private const val PREFS_SETTINGS = "settings"
    const val KEY_NOTIFY_TX_RESULT = "notify_tx_result"
    const val KEY_NOTIFY_LIMIT_BREACH = "notify_limit_breach"
    const val KEY_NOTIFY_MESSAGES = "notify_messages"

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isTxResultNotificationsEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .getBoolean(KEY_NOTIFY_TX_RESULT, true)
    }

    fun isLimitNotificationsEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .getBoolean(KEY_NOTIFY_LIMIT_BREACH, true)
    }

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return

        val txChannel = NotificationChannel(
            CHANNEL_TRANSACTIONS,
            context.getString(R.string.notif_channel_tx_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = context.getString(R.string.notif_channel_tx_desc)
        }

        val alertsChannel = NotificationChannel(
            CHANNEL_ALERTS,
            context.getString(R.string.notif_channel_alerts_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.notif_channel_alerts_desc)
        }

        val messagesChannel = NotificationChannel(
            CHANNEL_MESSAGES,
            context.getString(R.string.notif_channel_messages_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = context.getString(R.string.notif_channel_messages_desc)
        }

        manager.createNotificationChannels(listOf(txChannel, alertsChannel, messagesChannel))
    }

    fun notifyTransactionOutcome(
        context: Context,
        transactionId: String,
        type: String,
        amountPesewas: Long,
        number: String,
        status: TransactionStatus
    ) {
        if (!isTxResultNotificationsEnabled(context)) return
        if (!hasNotificationPermission(context)) return
        ensureChannels(context)

        val detailIntent = Intent(context, TransactionDetailActivity::class.java).apply {
            putExtra(TransactionDetailActivity.EXTRA_TRANSACTION_ID, transactionId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            transactionId.hashCode(),
            detailIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val formattedAmount = InputValidator.formatPesewas(amountPesewas)
        val title = "$type · ${status.name}"
        val body = buildString {
            val parts = mutableListOf<String>()
            if (amountPesewas > 0L) parts.add("GHS $formattedAmount")
            if (number.isNotBlank()) parts.add(number)
            if (parts.isEmpty()) {
                append(if (status == TransactionStatus.UNKNOWN) "Verify response in History" else "Completed")
            } else {
                append(parts.joinToString(" · "))
                if (status == TransactionStatus.UNKNOWN) {
                    append(" (Verify status in History)")
                }
            }
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_TRANSACTIONS)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(transactionId.hashCode(), notification)
        } catch (_: SecurityException) {
            // Ignored when permission revoked concurrently
        }
    }

    fun notifyLimitBreach(
        context: Context,
        type: String,
        isBlocked: Boolean,
        summary: String
    ) {
        if (!isLimitNotificationsEnabled(context)) return
        if (!hasNotificationPermission(context)) return
        ensureChannels(context)

        val settingsIntent = Intent(context, LimitsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            type.hashCode(),
            settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (isBlocked) {
            "$type Blocked by Limit"
        } else {
            "$type Limit Exceeded"
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(summary.replace("\n", " · "))
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pendingIntent)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(("limit_$type").hashCode(), notification)
        } catch (_: SecurityException) {
            // Ignored
        }
    }

    fun isMessagesNotificationsEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .getBoolean(KEY_NOTIFY_MESSAGES, true)
    }

    fun notifyIncomingMessage(
        context: Context,
        conversationId: String,
        senderName: String,
        preview: String
    ) {
        if (!isMessagesNotificationsEnabled(context)) return
        if (!hasNotificationPermission(context)) return
        ensureChannels(context)

        val chatIntent = Intent(context, ChatActivity::class.java).apply {
            putExtra(ChatActivity.EXTRA_CONVERSATION_ID, conversationId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            ("msg_$conversationId").hashCode(),
            chatIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_MESSAGES)
            .setSmallIcon(R.drawable.ic_chat)
            .setContentTitle(senderName.ifBlank { context.getString(R.string.messages_title) })
            .setContentText(preview.ifBlank { context.getString(R.string.notif_new_message_body) })
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(("msg_$conversationId").hashCode(), notification)
        } catch (_: SecurityException) {
            // Ignored
        }
    }

    fun notifyAgentRequest(
        context: Context,
        requestId: String,
        senderName: String
    ) {
        if (!isMessagesNotificationsEnabled(context)) return
        if (!hasNotificationPermission(context)) return
        ensureChannels(context)

        val reqIntent = Intent(context, AddAgentActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            ("req_$requestId").hashCode(),
            reqIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_MESSAGES)
            .setSmallIcon(R.drawable.ic_person_add)
            .setContentTitle(context.getString(R.string.notif_agent_request_title))
            .setContentText(context.getString(R.string.notif_agent_request_body, senderName))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(("req_$requestId").hashCode(), notification)
        } catch (_: SecurityException) {
            // Ignored
        }
    }
}
