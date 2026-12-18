package com.example.wapp

import android.app.Application
import android.content.Context
import com.example.wapp.data.backup.BackupManager
import com.example.wapp.data.local.LegacyDataMigrator
import com.example.wapp.data.local.RecentNumbersStore
import com.example.wapp.data.local.SessionPreferences
import com.example.wapp.data.local.WappDatabase
import com.example.wapp.data.remote.AuthRepository
import com.example.wapp.data.remote.BusinessRepository
import com.example.wapp.data.remote.CloudSyncRepository
import com.example.wapp.data.repository.ContactRepository
import com.example.wapp.data.repository.LimitRepository
import com.example.wapp.data.repository.TransactionRepository
import com.example.wapp.data.repository.WorkflowRepository
import com.example.wapp.security.AppLockManager
import com.example.wapp.security.SecureLockStorage
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val database: WappDatabase = WappDatabase.getInstance(appContext)
    val workflowRepository = WorkflowRepository(database.workflowDao())
    val contactRepository = ContactRepository(database.contactDao())
    val limitRepository = LimitRepository(database.limitDao(), database.transactionDao())
    val transactionRepository = TransactionRepository(
        database.transactionDao(),
        database.transactionResponseDao()
    )
    val legacyDataMigrator = LegacyDataMigrator(
        context = appContext,
        workflowDao = database.workflowDao(),
        transactionDao = database.transactionDao(),
        contactDao = database.contactDao(),
        limitDao = database.limitDao()
    )

    val sessionPrefs = SessionPreferences(appContext)
    val recentNumbersStore = RecentNumbersStore(appContext)
    val lockStorage = SecureLockStorage(appContext)
    val appLockManager = AppLockManager(
        storage = lockStorage,
        ussdSessionActiveProvider = { UssdAccessibilityService.isSessionActive() }
    )

    val firestore: FirebaseFirestore by lazy {
        FirebaseFirestore.getInstance(appContext.getString(R.string.firestore_database_id))
    }

    val authRepository: AuthRepository by lazy {
        AuthRepository(
            db = firestore,
            userDao = database.userDao(),
            sessionPrefs = sessionPrefs
        )
    }

    val businessRepository: BusinessRepository by lazy {
        BusinessRepository(
            db = firestore,
            userDao = database.userDao(),
            businessDao = database.businessDao(),
            membershipDao = database.membershipDao(),
            sessionPrefs = sessionPrefs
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

    val cloudSyncRepository: CloudSyncRepository by lazy {
        CloudSyncRepository(
            db = firestore,
            transactionDao = database.transactionDao(),
            workflowDao = database.workflowDao(),
            contactDao = database.contactDao(),
            limitDao = database.limitDao(),
            auditLogDao = database.auditLogDao(),
            backupRecordDao = database.backupRecordDao(),
            sessionPrefs = sessionPrefs
        )
    }
}

class WappApplication : Application() {

    lateinit var container: AppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initMutex = Mutex()

    @Volatile
    private var startupReady = false

    override fun onCreate() {
        super.onCreate()
        runCatching { com.google.firebase.FirebaseApp.initializeApp(this) }
        container = AppContainer(this)
        registerActivityLifecycleCallbacks(container.appLockManager)
        appScope.launch {
            ensureInitialized()
        }
    }

    suspend fun ensureInitialized() {
        if (startupReady) return
        initMutex.withLock {
            if (!startupReady) {
                container.legacyDataMigrator.migrateIfNeeded()
                // Section 7: If app restarts mid-transaction, mark any in-flight transaction UNKNOWN
                container.transactionRepository.markStaleInFlightTransactionsAsUnknown()
                startupReady = true
            }
        }
    }
}
