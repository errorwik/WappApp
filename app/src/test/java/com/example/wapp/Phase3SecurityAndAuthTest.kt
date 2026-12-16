package com.example.wapp

import android.content.Context
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import com.example.wapp.data.local.SessionPreferences
import com.example.wapp.data.remote.BusinessPermissions
import com.example.wapp.data.remote.BusinessRepository
import com.example.wapp.data.remote.BusinessRole
import com.example.wapp.data.remote.BusinessSession
import com.example.wapp.security.AppLockManager
import com.example.wapp.security.LockStorage
import com.example.wapp.security.PasscodeHasher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase3SecurityAndAuthTest {

    private lateinit var context: Context
    private lateinit var app: WappApplication

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context as WappApplication
        app.container.appLockManager.clearOnSignOut()
        app.container.sessionPrefs.clearSession()
    }

    @Test
    fun `passcode hasher validates format, uses unique salts, and verifies correctly`() {
        assertFalse(PasscodeHasher.isValidFormat("123"))
        assertFalse(PasscodeHasher.isValidFormat("123456789"))
        assertFalse(PasscodeHasher.isValidFormat("12ab"))
        assertTrue(PasscodeHasher.isValidFormat("2580"))
        assertTrue(PasscodeHasher.isValidFormat("258013"))

        val h1 = PasscodeHasher.hash("2580")
        val h2 = PasscodeHasher.hash("2580")
        assertNotEquals(h1.saltBase64, h2.saltBase64)
        assertNotEquals(h1.hashBase64, h2.hashBase64)

        assertTrue(PasscodeHasher.verify("2580", h1))
        assertTrue(PasscodeHasher.verify("2580", h2))
        assertFalse(PasscodeHasher.verify("2581", h1))
        assertFalse(PasscodeHasher.verify("", h1))
    }

    @Test
    fun `app lock timeout ignores ussd activity and locks immediately after ussd finishes`() {
        var fakeElapsedMs = 1_000_000L
        var ussdActive = false
        val storage = InMemoryLockStorage()
        val manager = AppLockManager(
            storage = storage,
            ussdSessionActiveProvider = { ussdActive },
            elapsedRealtimeProvider = { fakeElapsedMs }
        )

        manager.configurePasscode("2580", enableLock = true, enableBiometric = false, timeoutMinutes = 5)
        assertFalse(manager.isLocked.value)

        // Advance 4 minutes (< 5 min): should NOT lock
        fakeElapsedMs += 4 * 60_000L
        assertFalse(manager.evaluateTimeoutOnActivityResume(isExemptScreen = false))

        // Start USSD session and advance 2 more minutes (total 6 min >= 5 min)
        ussdActive = true
        fakeElapsedMs += 2 * 60_000L

        // Interactions during USSD must NOT reset timer
        manager.recordUserInteraction()

        // Must NOT interrupt active USSD session, but marks pending lock
        assertFalse(manager.evaluateTimeoutOnActivityResume(isExemptScreen = false))
        assertFalse(manager.isLocked.value)

        // When USSD session finishes, App Lock triggers immediately
        ussdActive = false
        manager.onUssdSessionFinished()
        assertTrue(manager.isLocked.value)

        // Wrong passcode stays locked; right passcode unlocks
        assertFalse(manager.unlockWithPasscode("0000"))
        assertTrue(manager.isLocked.value)
        assertTrue(manager.unlockWithPasscode("2580"))
        assertFalse(manager.isLocked.value)
    }

    @Test
    fun `business repository deterministic invite ids match rules id regex`() {
        val inviteId = BusinessRepository.deterministicInviteId("biz_123", "Operator@Example.com ")
        assertTrue(BusinessRepository.isValidIdFormat(inviteId))
        assertEquals(
            inviteId,
            BusinessRepository.deterministicInviteId("biz_123", "operator@example.com")
        )
        assertFalse(BusinessRepository.isValidIdFormat("bad@email.com"))
    }

    @Test
    fun `session preferences persists active business role and clears on sign out`() {
        val prefs = SessionPreferences(context)
        prefs.setRememberMeEnabled(false)

        val session = BusinessSession(
            uid = "u1",
            email = "agent@wapp.gh",
            fullName = "Kwame Agent",
            emailVerified = true,
            businessId = "biz_1",
            businessName = "Accra Central",
            ownerUid = "u1",
            role = BusinessRole.ADMIN,
            permissions = BusinessPermissions.ADMIN_DEFAULTS,
            active = true
        )
        prefs.saveSession(session)

        val loaded = prefs.getCachedSession()
        assertNotNull(loaded)
        assertEquals("Accra Central", loaded?.businessName)
        assertEquals(BusinessRole.ADMIN, loaded?.role)
        assertTrue(loaded?.permissions?.canManageSettings == true)

        prefs.clearSession()
        assertNull(prefs.getCachedSession())
        assertFalse(prefs.isRememberMeEnabled())
    }

    @Test
    fun `lock activity blocks back button, sets FLAG_SECURE, and unlocks with valid passcode`() {
        app.container.appLockManager.configurePasscode(
            newPasscode = "1357",
            enableLock = true,
            enableBiometric = false,
            timeoutMinutes = 5
        )
        app.container.appLockManager.lockNow(null)
        assertTrue(app.container.appLockManager.isLocked.value)

        val lockActivity = Robolectric.buildActivity(LockActivity::class.java).setup().get()
        val flags = lockActivity.window.attributes.flags
        assertTrue((flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)

        // Pressing Back must NOT bypass LockActivity
        lockActivity.onBackPressedDispatcher.onBackPressed()
        assertFalse(lockActivity.isFinishing)
        assertTrue(app.container.appLockManager.isLocked.value)

        // Wrong passcode keeps it locked
        val passcodeEdit = lockActivity.findViewById<EditText>(R.id.passcode_edit)
        val unlockBtn = lockActivity.findViewById<Button>(R.id.unlock_button)
        passcodeEdit.setText("9999")
        unlockBtn.performClick()
        assertTrue(app.container.appLockManager.isLocked.value)
        assertFalse(lockActivity.isFinishing)

        // Correct passcode unlocks and finishes LockActivity
        passcodeEdit.setText("1357")
        unlockBtn.performClick()
        assertFalse(app.container.appLockManager.isLocked.value)
        assertTrue(lockActivity.isFinishing)
    }

    private class InMemoryLockStorage : LockStorage {
        private var passcode: PasscodeHasher.HashedPasscode? = null
        private var lockEnabled = false
        private var biometricEnabled = false
        private var timeoutMinutes = 5

        override fun getStoredPasscode(): PasscodeHasher.HashedPasscode? = passcode
        override fun savePasscode(hashed: PasscodeHasher.HashedPasscode) {
            passcode = hashed
        }

        override fun clearPasscode() {
            passcode = null
            lockEnabled = false
            biometricEnabled = false
        }

        override fun isAppLockEnabled(): Boolean = lockEnabled && passcode != null
        override fun setAppLockEnabled(enabled: Boolean) {
            lockEnabled = enabled
        }

        override fun isBiometricEnabled(): Boolean = biometricEnabled
        override fun setBiometricEnabled(enabled: Boolean) {
            biometricEnabled = enabled
        }

        override fun getTimeoutMinutes(): Int = timeoutMinutes
        override fun setTimeoutMinutes(minutes: Int) {
            timeoutMinutes = minutes
        }
    }
}
