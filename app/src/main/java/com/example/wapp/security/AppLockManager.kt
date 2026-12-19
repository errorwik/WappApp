package com.example.wapp.security

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import com.example.wapp.LockActivity
import com.example.wapp.LoginActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Coordinates App Lock timeout, background/inactivity detection, and deferred locking during USSD sessions.
 *
 * Critical Rules:
 * - USSD sessions and background events do NOT reset the inactivity timer.
 * - If timeout expires during an active USSD session, lock immediately once the session finishes.
 */
class AppLockManager(
    private val storage: LockStorage,
    private val ussdSessionActiveProvider: () -> Boolean,
    private val elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClockProvider: () -> Long = { System.currentTimeMillis() }
) : Application.ActivityLifecycleCallbacks {

    private var startedActivityCount = 0
    private var lastUserInteractionMs: Long = elapsedRealtimeProvider()
    private var pendingLockAfterUssd = false
    private var suppressNextBackgroundLock = false
    private var currentForegroundActivity: Activity? = null

    private val _isLocked = MutableStateFlow(storage.isAppLockEnabled())
    val isLocked: StateFlow<Boolean> = _isLocked.asStateFlow()

    fun isEnabled(): Boolean = storage.isAppLockEnabled()

    fun hasPasscode(): Boolean = storage.getStoredPasscode() != null

    fun isBiometricEnabled(): Boolean = storage.isBiometricEnabled()

    fun getTimeoutMinutes(): Int = storage.getTimeoutMinutes()

    fun configurePasscode(
        newPasscode: String,
        enableLock: Boolean = true,
        enableBiometric: Boolean = storage.isBiometricEnabled(),
        timeoutMinutes: Int = storage.getTimeoutMinutes()
    ) {
        val hashed = PasscodeHasher.hash(newPasscode)
        storage.savePasscode(hashed)
        storage.setAppLockEnabled(enableLock)
        storage.setBiometricEnabled(enableBiometric)
        storage.setTimeoutMinutes(timeoutMinutes)
        storage.clearLockoutState()
        lastUserInteractionMs = elapsedRealtimeProvider()
        pendingLockAfterUssd = false
        _isLocked.value = false
    }

    fun updateSettings(
        enableLock: Boolean,
        enableBiometric: Boolean,
        timeoutMinutes: Int
    ) {
        storage.setAppLockEnabled(enableLock && hasPasscode())
        storage.setBiometricEnabled(enableBiometric)
        storage.setTimeoutMinutes(timeoutMinutes)
        if (!storage.isAppLockEnabled()) {
            _isLocked.value = false
            pendingLockAfterUssd = false
        }
    }

    fun disableLock() {
        storage.setAppLockEnabled(false)
        _isLocked.value = false
        pendingLockAfterUssd = false
    }

    fun clearOnSignOut() {
        storage.clearPasscode()
        storage.clearLockoutState()
        _isLocked.value = false
        pendingLockAfterUssd = false
        suppressNextBackgroundLock = false
    }

    /**
     * Marks an imminent in-app system sheet/picker/OAuth launch so returning immediately
     * from the system chooser does not falsely interrupt the user with the lock screen.
     * Inactivity timeout still applies if the user stays away past timeoutMinutes.
     */
    fun suppressNextBackgroundLock() {
        if (storage.isAppLockEnabled()) {
            suppressNextBackgroundLock = true
        }
    }

    /**
     * Records active user interaction.
     * Deliberately ignored when locked OR when a USSD session is active so USSD activity never resets the timer.
     */
    fun recordUserInteraction() {
        if (_isLocked.value) return
        if (ussdSessionActiveProvider()) return
        lastUserInteractionMs = elapsedRealtimeProvider()
    }

    fun evaluateTimeoutOnActivityResume(isExemptScreen: Boolean): Boolean {
        if (isExemptScreen || !storage.isAppLockEnabled()) return false

        val expired = hasTimedOut()
        if (_isLocked.value || expired || pendingLockAfterUssd) {
            if (ussdSessionActiveProvider()) {
                pendingLockAfterUssd = true
                return false
            }
            _isLocked.value = true
            pendingLockAfterUssd = false
            return true
        }
        return false
    }

    fun onUssdSessionFinished() {
        if (!storage.isAppLockEnabled()) return
        if (pendingLockAfterUssd || hasTimedOut()) {
            pendingLockAfterUssd = false
            _isLocked.value = true
            val activity = currentForegroundActivity
            if (activity != null && !isLockExemptActivity(activity)) {
                launchLockScreen(activity)
            }
        }
    }

    fun lockNow(activity: Activity? = currentForegroundActivity) {
        if (!storage.isAppLockEnabled()) return
        if (ussdSessionActiveProvider()) {
            pendingLockAfterUssd = true
            return
        }
        _isLocked.value = true
        pendingLockAfterUssd = false
        if (activity != null && !isLockExemptActivity(activity)) {
            launchLockScreen(activity)
        }
    }

    fun getFailedAttempts(): Int = storage.getFailedAttempts()

    fun remainingAttemptsBeforeLockout(): Int =
        (MAX_FAILED_ATTEMPTS - storage.getFailedAttempts()).coerceAtLeast(0)

    fun remainingLockoutSeconds(): Long {
        val lockoutUntil = storage.getLockoutUntilEpochMillis()
        if (lockoutUntil <= 0L) return 0L
        val remainingMs = lockoutUntil - wallClockProvider()
        return if (remainingMs > 0L) (remainingMs + 999L) / 1000L else 0L
    }

    fun isInLockout(): Boolean = remainingLockoutSeconds() > 0L

    fun unlockWithPasscode(candidate: String): Boolean {
        if (isInLockout()) return false
        val stored = storage.getStoredPasscode() ?: return false
        val ok = PasscodeHasher.verify(candidate, stored)
        if (ok) {
            storage.clearLockoutState()
            _isLocked.value = false
            pendingLockAfterUssd = false
            lastUserInteractionMs = elapsedRealtimeProvider()
        } else {
            val attempts = storage.getFailedAttempts() + 1
            storage.setFailedAttempts(attempts)
            if (attempts >= MAX_FAILED_ATTEMPTS) {
                val cooldownMs = cooldownMillisForAttemptCount(attempts)
                storage.setLockoutUntilEpochMillis(wallClockProvider() + cooldownMs)
            }
        }
        return ok
    }

    fun unlockWithBiometric() {
        storage.clearLockoutState()
        _isLocked.value = false
        pendingLockAfterUssd = false
        lastUserInteractionMs = elapsedRealtimeProvider()
    }

    private fun cooldownMillisForAttemptCount(attempts: Int): Long {
        return when {
            attempts <= MAX_FAILED_ATTEMPTS -> 30_000L
            attempts == MAX_FAILED_ATTEMPTS + 1 -> 60_000L
            attempts == MAX_FAILED_ATTEMPTS + 2 -> 300_000L
            else -> 900_000L
        }
    }

    private fun hasTimedOut(): Boolean {
        val timeoutMs = storage.getTimeoutMinutes().toLong() * 60_000L
        return (elapsedRealtimeProvider() - lastUserInteractionMs) >= timeoutMs
    }

    private fun isLockExemptActivity(activity: Activity): Boolean {
        return activity is LockActivity || activity is LoginActivity
    }

    private fun launchLockScreen(activity: Activity) {
        val intent = Intent(activity, LockActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        activity.startActivity(intent)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}

    override fun onActivityStarted(activity: Activity) {
        startedActivityCount++
    }

    override fun onActivityResumed(activity: Activity) {
        currentForegroundActivity = activity
        suppressNextBackgroundLock = false
        val exempt = isLockExemptActivity(activity)
        if (evaluateTimeoutOnActivityResume(exempt)) {
            launchLockScreen(activity)
        }
    }

    override fun onActivityPaused(activity: Activity) {
        if (currentForegroundActivity === activity) {
            currentForegroundActivity = null
        }
    }

    override fun onActivityStopped(activity: Activity) {
        startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
        if (startedActivityCount == 0 &&
            storage.isAppLockEnabled() &&
            !activity.isChangingConfigurations
        ) {
            val closingRoot = activity.isTaskRoot && activity.isFinishing
            if (ussdSessionActiveProvider()) {
                // Background events do NOT interrupt active USSD or reset lastUserInteractionMs.
            } else if (suppressNextBackgroundLock && !closingRoot) {
                suppressNextBackgroundLock = false
            } else {
                _isLocked.value = true
                pendingLockAfterUssd = false
            }
        }
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

    override fun onActivityDestroyed(activity: Activity) {}

    companion object {
        const val MAX_FAILED_ATTEMPTS = 5
    }
}
