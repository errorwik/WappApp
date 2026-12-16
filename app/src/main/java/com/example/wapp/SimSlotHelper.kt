package com.example.wapp

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

/**
 * Resolves dual-SIM metadata (SubscriptionManager + TelecomManager PhoneAccountHandle)
 * and builds USSD dial intents compatible with Samsung One UI (e.g., Samsung A15) and
 * standard Android multi-SIM implementations.
 *
 * Gracefully falls back to manual SIM 1 (Slot 0) / SIM 2 (Slot 1) when READ_PHONE_STATE
 * is denied or on single-SIM / emulator devices.
 */
object SimSlotHelper {

    data class SimSlotInfo(
        val slotIndex: Int,
        val radioLabel: String,
        val carrierName: String,
        val subscriptionId: Int = -1,
        val phoneAccountHandle: PhoneAccountHandle? = null,
        val isDetectedActive: Boolean = false
    )

    fun hasReadPhoneStatePermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun getAvailableSims(context: Context): List<SimSlotInfo> {
        val defaultSlot0 = SimSlotInfo(
            slotIndex = 0,
            radioLabel = context.getString(R.string.sim_slot_1),
            carrierName = "MTN Ghana"
        )
        val defaultSlot1 = SimSlotInfo(
            slotIndex = 1,
            radioLabel = context.getString(R.string.sim_slot_2),
            carrierName = "SIM 2"
        )

        if (!hasReadPhoneStatePermission(context)) {
            return listOf(defaultSlot0, defaultSlot1)
        }

        val activeSubs: List<SubscriptionInfo> = try {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            @Suppress("DEPRECATION")
            sm?.activeSubscriptionInfoList.orEmpty()
        } catch (_: SecurityException) {
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }

        val callAccounts: List<PhoneAccountHandle> = try {
            val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            tm?.callCapablePhoneAccounts.orEmpty()
        } catch (_: SecurityException) {
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }

        val slot0Sub = activeSubs.firstOrNull { it.simSlotIndex == 0 }
        val slot1Sub = activeSubs.firstOrNull { it.simSlotIndex == 1 }

        return listOf(
            buildSlotInfo(context, 0, defaultSlot0, slot0Sub, callAccounts),
            buildSlotInfo(context, 1, defaultSlot1, slot1Sub, callAccounts)
        )
    }

    private fun buildSlotInfo(
        context: Context,
        slotIndex: Int,
        fallback: SimSlotInfo,
        subInfo: SubscriptionInfo?,
        callAccounts: List<PhoneAccountHandle>
    ): SimSlotInfo {
        if (subInfo == null) {
            val fallbackHandle = callAccounts.getOrNull(slotIndex)
            return fallback.copy(phoneAccountHandle = fallbackHandle)
        }

        val rawCarrier = subInfo.carrierName?.toString()?.trim().orEmpty()
        val rawDisplay = subInfo.displayName?.toString()?.trim().orEmpty()
        val effectiveName = when {
            rawCarrier.isNotBlank() -> rawCarrier
            rawDisplay.isNotBlank() -> rawDisplay
            else -> "Slot $slotIndex"
        }

        val handle = resolvePhoneAccountHandle(context, subInfo.subscriptionId, slotIndex, callAccounts)
        return SimSlotInfo(
            slotIndex = slotIndex,
            radioLabel = "SIM ${slotIndex + 1} · $effectiveName",
            carrierName = effectiveName,
            subscriptionId = subInfo.subscriptionId,
            phoneAccountHandle = handle,
            isDetectedActive = true
        )
    }

    private fun resolvePhoneAccountHandle(
        context: Context,
        subscriptionId: Int,
        slotIndex: Int,
        callAccounts: List<PhoneAccountHandle>
    ): PhoneAccountHandle? {
        if (callAccounts.isEmpty()) return null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val telephony = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            if (telephony != null) {
                for (handle in callAccounts) {
                    try {
                        if (telephony.getSubscriptionId(handle) == subscriptionId) {
                            return handle
                        }
                    } catch (_: SecurityException) {
                        // Ignore and fall back below
                    } catch (_: Exception) {
                        // Ignore and fall back below
                    }
                }
            }
        }

        val idMatch = callAccounts.firstOrNull { handle ->
            handle.id.contains(subscriptionId.toString())
        }
        return idMatch ?: callAccounts.getOrNull(slotIndex)
    }

    fun resolveNetworkLabel(context: Context, simSlot: Int): String {
        val slot = simSlot.coerceIn(0, 1)
        val info = getAvailableSims(context).firstOrNull { it.slotIndex == slot }
        return info?.carrierName?.takeIf { it.isNotBlank() } ?: "MTN Ghana"
    }

    fun resolveSimLabel(context: Context, simSlot: Int): String {
        val slot = simSlot.coerceIn(0, 1)
        return getAvailableSims(context).firstOrNull { it.slotIndex == slot }?.radioLabel
            ?: context.getString(if (slot == 1) R.string.sim_slot_2 else R.string.sim_slot_1)
    }

    fun buildCallIntent(context: Context, dialCode: String, simSlot: Int): Intent {
        val normalizedSlot = simSlot.coerceIn(0, 1)
        val simInfo = getAvailableSims(context).firstOrNull { it.slotIndex == normalizedSlot }

        return Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(dialCode)}")).apply {
            putExtra("com.android.phone.extra.slot", normalizedSlot)
            putExtra("simSlot", normalizedSlot)
            putExtra("slot_id", normalizedSlot)
            if (simInfo != null) {
                if (simInfo.subscriptionId >= 0) {
                    putExtra("subscription", simInfo.subscriptionId)
                    putExtra("android.telephony.extra.SUBSCRIPTION_INDEX", simInfo.subscriptionId)
                }
                if (simInfo.phoneAccountHandle != null) {
                    putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, simInfo.phoneAccountHandle)
                }
            }
        }
    }
}
