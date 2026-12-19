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
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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

    fun isFirebaseAvailable(): Boolean = FirebaseApp.getApps(appContext).isNotEmpty()

    val firestore: FirebaseFirestore? by lazy {
        if (!isFirebaseAvailable()) {
            null
        } else {
            runCatching {
                FirebaseFirestore.getInstance(appContext.getString(R.string.firestore_database_id))
            }.getOrElse { err ->
                Log.w("AppContainer", "Named Firestore unavailable, trying default", err)
                runCatching { FirebaseFirestore.getInstance() }.getOrNull()
            }
        }
    }

    private val firebaseAuth: FirebaseAuth? by lazy {
        if (!isFirebaseAvailable()) null
        else runCatching { Firebase.auth }.getOrNull()
    }

    val authRepository: AuthRepository by lazy {
        AuthRepository(
            db = firestore,
            userDao = database.userDao(),
            sessionPrefs = sessionPrefs,
            auth = firebaseAuth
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

    @Volatile
    private var startupReady = false

    override fun onCreate() {
        super.onCreate()
        ensureFirebaseInitialized()
        container = AppContainer(this)
        registerActivityLifecycleCallbacks(container.appLockManager)
        appScope.launch {
            ensureInitialized()
        }
    }

    private fun ensureFirebaseInitialized() {
        if (FirebaseApp.getApps(this).isNotEmpty()) return
        val fromResources = runCatching { FirebaseApp.initializeApp(this) }.getOrNull()
        if (fromResources != null || FirebaseApp.getApps(this).isNotEmpty()) return

        val appId = BuildConfig.FIREBASE_APP_ID.trim()
        val apiKey = BuildConfig.FIREBASE_API_KEY.trim()
        val projectId = BuildConfig.FIREBASE_PROJECT_ID.trim()
        if (appId.isNotBlank() && apiKey.isNotBlank() && projectId.isNotBlank()) {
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
            runCatching { FirebaseApp.initializeApp(this, builder.build()) }
                .onFailure { Log.w("WappApplication", "Fallback FirebaseApp init failed", it) }
        }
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
