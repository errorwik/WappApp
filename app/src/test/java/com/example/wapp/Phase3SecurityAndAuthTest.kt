package com.example.wapp

import android.content.Context
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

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

    @Test
    fun `session preferences supports 30-day offline validity and detects expiration after 30 days`() {
        val prefs = SessionPreferences(context)
        prefs.setRememberMeEnabled(true)

        val dayZero = 1_750_000_000_000L
        val session = BusinessSession(
            uid = "u_monthly",
            email = "agent@wapp.gh",
            fullName = "Ama Agent",
            emailVerified = true,
            businessId = "biz_monthly",
            businessName = "Accra Hub",
            ownerUid = "u_monthly",
            role = BusinessRole.ADMIN,
            permissions = BusinessPermissions.ADMIN_DEFAULTS,
            active = true
        )
        prefs.saveSession(session, recordLoginTimestamp = true, nowMillis = dayZero)

        assertTrue(prefs.hasValidMonthlyOfflineSession(dayZero))
        assertTrue(prefs.hasValidMonthlyOfflineSession(dayZero + 29L * 24 * 60 * 60 * 1000L))
        assertFalse(prefs.isMonthlySessionExpired(dayZero + 29L * 24 * 60 * 60 * 1000L))

        val day31 = dayZero + 31L * 24 * 60 * 60 * 1000L
        assertFalse(prefs.hasValidMonthlyOfflineSession(day31))
        assertTrue(prefs.isMonthlySessionExpired(day31))

        prefs.setRememberMeEnabled(false)
        assertFalse(prefs.hasValidMonthlyOfflineSession(dayZero))
    }

    @Test
    fun `login activity launches main offline within 30 days and shows expired message after 30 days`() {
        val prefs = app.container.sessionPrefs
        prefs.setRememberMeEnabled(true)
        val session = BusinessSession(
            uid = "u_offline",
            email = "offline@wapp.gh",
            fullName = "Kofi Agent",
            emailVerified = true,
            businessId = "biz_offline",
            businessName = "Kumasi Hub",
            ownerUid = "u_offline",
            role = BusinessRole.ADMIN,
            permissions = BusinessPermissions.ADMIN_DEFAULTS,
            active = true
        )

        // Within 30 days -> opens MainActivity immediately offline
        prefs.saveSession(session, recordLoginTimestamp = true, nowMillis = System.currentTimeMillis() - 10_000L)
        val validLoginActivity = Robolectric.buildActivity(LoginActivity::class.java).setup().get()
        ShadowLooper.idleMainLooper()
        val launchedMain = shadowOf(validLoginActivity).nextStartedActivity
        assertNotNull(launchedMain)
        assertEquals(MainActivity::class.java.name, launchedMain.component?.className)
        assertTrue(validLoginActivity.isFinishing)

        // Expired (31 days ago) -> stays on LoginActivity and displays expired prompt
        val expiredTime = System.currentTimeMillis() - (31L * 24 * 60 * 60 * 1000L)
        prefs.saveSession(session, recordLoginTimestamp = true, nowMillis = expiredTime)
        val expiredLoginActivity = Robolectric.buildActivity(LoginActivity::class.java).setup().get()
        repeat(8) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        assertFalse(expiredLoginActivity.isFinishing)
        val statusText = expiredLoginActivity.findViewById<TextView>(R.id.login_status_text)
        assertEquals(context.getString(R.string.login_session_expired), statusText.text.toString())
    }

    @Test
    fun `fresh cold start of login activity and uninitialized firebase repositories never crash`() = kotlinx.coroutines.runBlocking {
        // 1. Fresh install cold start on LoginActivity (no cached session)
        app.container.sessionPrefs.clearSession()
        val freshLogin = Robolectric.buildActivity(LoginActivity::class.java).setup().get()
        repeat(10) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(25)
        }
        assertFalse(freshLogin.isFinishing)
        assertNotNull(freshLogin.findViewById(R.id.google_sign_in_button))

        // 2. Repositories with null Firebase handles (missing google-services.json) never throw
        val db = app.container.database
        val authRepo = com.example.wapp.data.remote.AuthRepository(
            db = null,
            userDao = db.userDao(),
            sessionPrefs = app.container.sessionPrefs,
            auth = null
        )
        assertNull(authRepo.currentUser())
        assertNull(authRepo.attemptAutoSignIn(freshLogin))
        val signInOutcome = authRepo.signInWithGoogle(freshLogin)
        assertTrue(signInOutcome is com.example.wapp.data.remote.AuthOutcome.Error)

        val bizRepo = com.example.wapp.data.remote.BusinessRepository(
            firestoreDb = null,
            userDao = db.userDao(),
            businessDao = db.businessDao(),
            membershipDao = db.membershipDao(),
            sessionPrefs = app.container.sessionPrefs,
            firebaseAuth = null
        )
        assertNull(bizRepo.loadActiveSession().getOrNull())
        assertTrue(BuildConfig.DEFAULT_WEB_CLIENT_ID.isNotBlank())
        assertTrue(BuildConfig.FIREBASE_APP_ID.isNotBlank())
    }

    @Test
    fun `firebase app auth and firestore initialize cleanly on startup`() {
        val apps = com.google.firebase.FirebaseApp.getApps(app)
        assertTrue("Expected FirebaseApp to be initialized, got $apps", apps.isNotEmpty())
        assertTrue("Expected AppContainer.isFirebaseAvailable() to be true", app.container.isFirebaseAvailable())
        val authErr = runCatching { com.google.firebase.auth.FirebaseAuth.getInstance() }.exceptionOrNull()
        assertNull("FirebaseAuth.getInstance() threw: $authErr", authErr)
        assertNotNull("Expected AppContainer.firestore to be non-null", app.container.firestore)
        val authField = app.container.authRepository.javaClass.getDeclaredField("auth").apply { isAccessible = true }
        assertNotNull("Expected AuthRepository.auth to be non-null", authField.get(app.container.authRepository))
    }

    @Test
    fun `app lock locks immediately on cold restart and when closing and reopening app`() {
        val storage = InMemoryLockStorage()
        var ussdActive = false
        val manager1 = AppLockManager(
            storage = storage,
            ussdSessionActiveProvider = { ussdActive }
        )
        manager1.configurePasscode("2580", enableLock = true, enableBiometric = false, timeoutMinutes = 5)
        assertFalse(manager1.isLocked.value)

        // 1. Cold restart: a new AppLockManager instance with App Lock enabled starts locked
        val managerAfterKill = AppLockManager(
            storage = storage,
            ussdSessionActiveProvider = { ussdActive }
        )
        assertTrue(managerAfterKill.isLocked.value)
        assertTrue(managerAfterKill.evaluateTimeoutOnActivityResume(isExemptScreen = false))

        // 2. Warm close / background -> reopen immediately asks for lock
        val dummyActivity = Robolectric.buildActivity(MainActivity::class.java).create().get()
        assertTrue(managerAfterKill.unlockWithPasscode("2580"))
        assertFalse(managerAfterKill.isLocked.value)

        managerAfterKill.onActivityStarted(dummyActivity)
        managerAfterKill.onActivityResumed(dummyActivity)
        assertFalse(managerAfterKill.isLocked.value)

        // Transient external flow (e.g. file picker) suppresses one background stop
        managerAfterKill.suppressNextBackgroundLock()
        managerAfterKill.onActivityPaused(dummyActivity)
        managerAfterKill.onActivityStopped(dummyActivity)
        assertFalse(managerAfterKill.isLocked.value)

        // Normal resume then closing/leaving the app locks immediately on reopen
        managerAfterKill.onActivityStarted(dummyActivity)
        managerAfterKill.onActivityResumed(dummyActivity)
        managerAfterKill.onActivityPaused(dummyActivity)
        managerAfterKill.onActivityStopped(dummyActivity)
        assertTrue(managerAfterKill.isLocked.value)
        assertTrue(managerAfterKill.evaluateTimeoutOnActivityResume(isExemptScreen = false))
    }

    @Test
    fun `app lock enforces escalating cooldown after 5 failed attempts and persists across restart`() {
        val storage = InMemoryLockStorage()
        var nowWallMs = 1_750_000_000_000L
        val manager = AppLockManager(
            storage = storage,
            ussdSessionActiveProvider = { false },
            wallClockProvider = { nowWallMs }
        )
        manager.configurePasscode("2580", enableLock = true, enableBiometric = false, timeoutMinutes = 5)
        manager.lockNow(null)

        // First 4 failed attempts keep decrementing remaining attempts without lockout
        repeat(4) { attempt ->
            assertFalse(manager.unlockWithPasscode("0000"))
            assertFalse(manager.isInLockout())
            assertEquals(AppLockManager.MAX_FAILED_ATTEMPTS - (attempt + 1), manager.remainingAttemptsBeforeLockout())
        }

        // 5th failed attempt triggers 30s cooldown
        assertFalse(manager.unlockWithPasscode("0000"))
        assertTrue(manager.isInLockout())
        assertEquals(30L, manager.remainingLockoutSeconds())

        // Even the valid passcode is rejected while locked out
        assertFalse(manager.unlockWithPasscode("2580"))
        assertTrue(manager.isLocked.value)

        // Lockout survives creating a brand new AppLockManager instance (simulated app kill/restart)
        val restarted = AppLockManager(
            storage = storage,
            ussdSessionActiveProvider = { false },
            wallClockProvider = { nowWallMs }
        )
        assertTrue(restarted.isInLockout())
        assertEquals(30L, restarted.remainingLockoutSeconds())

        // After 30s, next wrong attempt escalates cooldown to 60s
        nowWallMs += 30_000L
        assertFalse(restarted.isInLockout())
        assertFalse(restarted.unlockWithPasscode("1111"))
        assertTrue(restarted.isInLockout())
        assertEquals(60L, restarted.remainingLockoutSeconds())

        // After 60s, valid passcode unlocks and clears failed-attempt counter
        nowWallMs += 60_000L
        assertTrue(restarted.unlockWithPasscode("2580"))
        assertFalse(restarted.isLocked.value)
        assertEquals(0, restarted.getFailedAttempts())
        assertFalse(restarted.isInLockout())
    }

    @Test
    fun `lock activity disables unlock button and shows cooldown message after 5 wrong passcodes`() {
        app.container.appLockManager.configurePasscode(
            newPasscode = "1357",
            enableLock = true,
            enableBiometric = false,
            timeoutMinutes = 5
        )
        app.container.appLockManager.lockNow(null)

        val lockActivity = Robolectric.buildActivity(LockActivity::class.java).setup().get()
        val passcodeEdit = lockActivity.findViewById<EditText>(R.id.passcode_edit)
        val unlockBtn = lockActivity.findViewById<Button>(R.id.unlock_button)

        repeat(AppLockManager.MAX_FAILED_ATTEMPTS) {
            passcodeEdit.setText("9999")
            unlockBtn.performClick()
        }

        assertTrue(app.container.appLockManager.isInLockout())
        assertFalse(unlockBtn.isEnabled)
        assertFalse(passcodeEdit.isEnabled)
    }

    private class InMemoryLockStorage : LockStorage {
        private var passcode: PasscodeHasher.HashedPasscode? = null
        private var lockEnabled = false
        private var biometricEnabled = false
        private var timeoutMinutes = 5
        private var failedAttempts = 0
        private var lockoutUntilMs = 0L

        override fun getStoredPasscode(): PasscodeHasher.HashedPasscode? = passcode
        override fun savePasscode(hashed: PasscodeHasher.HashedPasscode) {
            passcode = hashed
        }

        override fun clearPasscode() {
            passcode = null
            lockEnabled = false
            biometricEnabled = false
            failedAttempts = 0
            lockoutUntilMs = 0L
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

        override fun getFailedAttempts(): Int = failedAttempts
        override fun setFailedAttempts(count: Int) {
            failedAttempts = count.coerceAtLeast(0)
        }

        override fun getLockoutUntilEpochMillis(): Long = lockoutUntilMs
        override fun setLockoutUntilEpochMillis(epochMillis: Long) {
            lockoutUntilMs = epochMillis.coerceAtLeast(0L)
        }

        override fun clearLockoutState() {
            failedAttempts = 0
            lockoutUntilMs = 0L
        }
    }
}
