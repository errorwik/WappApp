package com.example.wapp

import android.app.Application
import android.content.Context
import android.util.Log
import com.example.wapp.data.backup.BackupManager
import com.example.wapp.data.local.LegacyDataMigrator
import com.example.wapp.data.local.RecentNumbersStore
import com.example.wapp.data.local.SessionPreferences
import com.example.wapp.data.local.WappDatabase
import com.example.wapp.data.remote.AuthRepository
import com.example.wapp.data.remote.BusinessRepository
import com.example.wapp.data.remote.CloudSyncRepository
import com.example.wapp.data.remote.GoogleDriveBackupService
import com.example.wapp.data.remote.MessageRepository
import com.example.wapp.data.repository.ContactRepository
import com.example.wapp.data.repository.LimitRepository
import com.example.wapp.data.repository.TransactionRepository
import com.example.wapp.data.repository.WorkflowRepository
import com.example.wapp.security.AppLockManager
import com.example.wapp.security.SecureLockStorage
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val database: WappDatabase by lazy { WappDatabase.getInstance(appContext) }
    val workflowRepository: WorkflowRepository by lazy { WorkflowRepository(database.workflowDao()) }
    val contactRepository: ContactRepository by lazy { ContactRepository(database.contactDao()) }
    val limitRepository: LimitRepository by lazy { LimitRepository(database.limitDao(), database.transactionDao()) }
    val transactionRepository: TransactionRepository by lazy {
        TransactionRepository(
            database.transactionDao(),
            database.transactionResponseDao()
        )
    }
    val legacyDataMigrator: LegacyDataMigrator by lazy {
        LegacyDataMigrator(
            context = appContext,
            workflowDao = database.workflowDao(),
            transactionDao = database.transactionDao(),
            contactDao = database.contactDao(),
            limitDao = database.limitDao()
        )
    }

    val sessionPrefs: SessionPreferences by lazy { SessionPreferences(appContext) }
    val recentNumbersStore: RecentNumbersStore by lazy { RecentNumbersStore(appContext) }
    val lockStorage: SecureLockStorage by lazy { SecureLockStorage(appContext) }
    val appLockManager: AppLockManager by lazy {
        AppLockManager(
            storage = lockStorage,
            ussdSessionActiveProvider = { UssdAccessibilityService.isSessionActive() }
        )
    }

    @Volatile
    private var lastFirebaseInitError: String? = null

    fun ensureFirebaseApp(): FirebaseApp? {
        FirebaseApp.getApps(appContext).firstOrNull()?.let {
            lastFirebaseInitError = null
            return it
        }
        val fromResources = runCatching { FirebaseApp.initializeApp(appContext) }
            .onFailure { Log.w("AppContainer", "FirebaseApp.initializeApp(context) failed", it) }
            .getOrNull()
        if (fromResources != null) {
            lastFirebaseInitError = null
            return fromResources
        }
        FirebaseApp.getApps(appContext).firstOrNull()?.let {
            lastFirebaseInitError = null
            return it
        }

        val options = buildFirebaseOptionsFromResources(appContext)
            ?: buildFirebaseOptionsFromBuildConfig()
        if (options == null) {
            lastFirebaseInitError =
                "Firebase is not initialized. Place google-services.json inside app/ and rebuild."
            Log.e("AppContainer", lastFirebaseInitError!!)
            return null
        }
        return runCatching {
            FirebaseApp.initializeApp(appContext, options)
        }.onSuccess {
            lastFirebaseInitError = null
        }.onFailure { err ->
            lastFirebaseInitError = "Firebase initialization failed: ${err.localizedMessage ?: err.javaClass.simpleName}"
            Log.e("AppContainer", lastFirebaseInitError!!, err)
        }.getOrNull()
    }

    private fun buildFirebaseOptionsFromResources(context: Context): FirebaseOptions? {
        fun resString(name: String): String? {
            val id = context.resources.getIdentifier(name, "string", context.packageName)
            if (id == 0) return null
            return runCatching { context.getString(id).trim() }.getOrNull()?.takeIf { it.isNotBlank() }
        }
        val appId = resString("google_app_id") ?: return null
        val apiKey = resString("google_api_key") ?: return null
        val projectId = resString("project_id") ?: return null
        val builder = FirebaseOptions.Builder()
            .setApplicationId(appId)
            .setApiKey(apiKey)
            .setProjectId(projectId)
        resString("gcm_defaultSenderId")?.let { builder.setGcmSenderId(it) }
        resString("google_storage_bucket")?.let { builder.setStorageBucket(it) }
        return builder.build()
    }

    private fun buildFirebaseOptionsFromBuildConfig(): FirebaseOptions? {
        val appId = BuildConfig.FIREBASE_APP_ID.trim()
        val apiKey = BuildConfig.FIREBASE_API_KEY.trim()
        val projectId = BuildConfig.FIREBASE_PROJECT_ID.trim()
        if (appId.isBlank() || apiKey.isBlank() || projectId.isBlank()) return null
        val builder = FirebaseOptions.Builder()
            .setApplicationId(appId)
            .setApiKey(apiKey)
            .setProjectId(projectId)
        BuildConfig.FIREBASE_GCM_SENDER_ID.trim().takeIf { it.isNotBlank() }?.let {
            builder.setGcmSenderId(it)
        }
        BuildConfig.FIREBASE_STORAGE_BUCKET.trim().takeIf { it.isNotBlank() }?.let {
            builder.setStorageBucket(it)
        }
        return builder.build()
    }

    fun isFirebaseAvailable(): Boolean = ensureFirebaseApp() != null

    val firestore: FirebaseFirestore?
        get() {
            cachedFirestore?.let { return it }
            val firebaseApp = ensureFirebaseApp() ?: return null
            val resolved = runCatching {
                FirebaseFirestore.getInstance(firebaseApp, appContext.getString(R.string.firestore_database_id))
            }.getOrElse { err ->
                Log.w("AppContainer", "Named Firestore unavailable, trying default", err)
                runCatching { FirebaseFirestore.getInstance(firebaseApp) }
                    .onFailure { Log.e("AppContainer", "Default Firestore init failed", it) }
                    .getOrNull()
            }
            if (resolved != null) {
                cachedFirestore = resolved
            }
            return resolved
        }

    @Volatile
    private var cachedFirestore: FirebaseFirestore? = null

    @Volatile
    private var cachedAuth: FirebaseAuth? = null

    private val firebaseAuth: FirebaseAuth?
        get() {
            cachedAuth?.let { return it }
            val firebaseApp = ensureFirebaseApp() ?: return null
            val resolved = runCatching {
                FirebaseAuth.getInstance(firebaseApp)
            }.onFailure { err ->
                lastFirebaseInitError = "Firebase Auth initialization failed: ${err.localizedMessage ?: err.javaClass.simpleName}"
                Log.e("AppContainer", lastFirebaseInitError!!, err)
            }.getOrNull()
            if (resolved != null) {
                cachedAuth = resolved
            }
            return resolved
        }

    val authRepository: AuthRepository by lazy {
        AuthRepository(
            db = firestore,
            userDao = database.userDao(),
            sessionPrefs = sessionPrefs,
            auth = firebaseAuth,
            initErrorProvider = { lastFirebaseInitError }
        )
    }

    val businessRepository: BusinessRepository by lazy {
        BusinessRepository(
            firestoreDb = firestore,
            userDao = database.userDao(),
            businessDao = database.businessDao(),
            membershipDao = database.membershipDao(),
            sessionPrefs = sessionPrefs,
            firebaseAuth = firebaseAuth
        )
    }

    val backupManager: BackupManager by lazy {
        BackupManager(
            workflowDao = database.workflowDao(),
            contactDao = database.contactDao(),
            limitDao = database.limitDao(),
            transactionDao = database.transactionDao(),
            backupRecordDao = database.backupRecordDao(),
            auditLogDao = database.auditLogDao()
        )
    }

    val googleDriveBackupService: GoogleDriveBackupService by lazy {
        GoogleDriveBackupService(
            appContext = appContext,
            backupManager = backupManager
        )
    }

    val cloudSyncRepository: CloudSyncRepository by lazy {
        CloudSyncRepository(
            db = firestore,
            transactionDao = database.transactionDao(),
            workflowDao = database.workflowDao(),
            contactDao = database.contactDao(),
            limitDao = database.limitDao(),
            auditLogDao = database.auditLogDao(),
            backupRecordDao = database.backupRecordDao(),
            sessionPrefs = sessionPrefs,
            auth = firebaseAuth
        )
    }

    val messageRepository: MessageRepository by lazy {
        MessageRepository(
            appContext = appContext,
            messageDao = database.messageDao(),
            db = firestore,
            auth = firebaseAuth,
            displayNameProvider = {
                sessionPrefs.getCachedSession()?.fullName?.takeIf { it.isNotBlank() }
                    ?: firebaseAuth?.currentUser?.displayName.orEmpty()
            },
            emailProvider = {
                sessionPrefs.getCachedSession()?.email?.takeIf { it.isNotBlank() }
                    ?: firebaseAuth?.currentUser?.email.orEmpty()
            }
        )
    }
}

class WappApplication : Application() {

    lateinit var container: AppContainer
        private set

    private val appExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("WappApplication", "Unhandled startup coroutine error", throwable)
    }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + appExceptionHandler)
    private val initMutex = Mutex()
    private val backgroundSyncMutex = Mutex()

    @Volatile
    private var startupReady = false

    @Volatile
    private var lastBackgroundSyncAtMs = 0L

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.ensureFirebaseApp()
        registerActivityLifecycleCallbacks(container.appLockManager)
        appScope.launch {
            ensureInitialized()
        }
    }

    /**
     * Runs non-blocking profile, active session, message queue, and workspace sync in the background
     * without delaying login or screen transitions.
     */
    fun triggerBackgroundSync(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastBackgroundSyncAtMs < BACKGROUND_SYNC_COOLDOWN_MS) {
            return
        }
        appScope.launch {
            if (!backgroundSyncMutex.tryLock()) return@launch
            try {
                lastBackgroundSyncAtMs = System.currentTimeMillis()
                ensureInitialized()
                val user = runCatching { container.authRepository.currentUser() }.getOrNull()
                    ?: return@launch
                coroutineScope {
                    val profileJob = async {
                        runCatching { container.authRepository.syncUserProfile(user) }
                    }
                    val sessionJob = async {
                        runCatching { container.businessRepository.loadActiveSession() }
                    }
                    profileJob.await()
                    sessionJob.await()
                }
                runCatching { container.messageRepository.startInboxListeners() }
                runCatching { container.messageRepository.flushPendingMessages() }
                val cached = container.sessionPrefs.getCachedSession()
                if (cached != null && cached.active && cached.uid == user.uid) {
                    runCatching { container.cloudSyncRepository.syncBusinessNow() }
                }
            } finally {
                backgroundSyncMutex.unlock()
            }
        }
    }

    companion object {
        private const val BACKGROUND_SYNC_COOLDOWN_MS = 20_000L
    }

    suspend fun ensureInitialized() {
        if (startupReady) return
        initMutex.withLock {
            if (!startupReady) {
                runCatching {
                    container.legacyDataMigrator.migrateIfNeeded()
                }.onFailure { err ->
                    Log.e("WappApplication", "Legacy migration failed during startup", err)
                }
                runCatching {
                    // Section 7: If app restarts mid-transaction, mark any in-flight transaction UNKNOWN
                    container.transactionRepository.markStaleInFlightTransactionsAsUnknown()
                }.onFailure { err ->
                    Log.e("WappApplication", "In-flight recovery failed during startup", err)
                }
                runCatching {
                    ReceiptGenerator.pruneReceiptCache(this)
                }
                startupReady = true
            }
        }
    }
}
