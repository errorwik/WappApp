package com.example.wapp

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.wapp.data.backup.BackupManager
import com.example.wapp.data.local.RecentNumbersStore
import com.example.wapp.data.local.WappDatabase
import com.example.wapp.data.local.entity.ContactEntity
import com.example.wapp.data.remote.GoogleDriveBackupService
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GoogleDriveSyncTest {

    private lateinit var context: Context
    private lateinit var inMemoryDb: WappDatabase
    private lateinit var backupManager: BackupManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("wapp_drive_sync_meta", Context.MODE_PRIVATE).edit().clear().commit()
        inMemoryDb = Room.inMemoryDatabaseBuilder(context, WappDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        backupManager = BackupManager(
            workflowDao = inMemoryDb.workflowDao(),
            contactDao = inMemoryDb.contactDao(),
            limitDao = inMemoryDb.limitDao(),
            transactionDao = inMemoryDb.transactionDao(),
            backupRecordDao = inMemoryDb.backupRecordDao(),
            auditLogDao = inMemoryDb.auditLogDao()
        )
    }

    @After
    fun tearDown() {
        inMemoryDb.close()
    }

    @Test
    fun `google drive service creates folder, uploads compact backup without storing tokens, updates on re-sync, and restores`() = runTest {
        val contactId = UUID.randomUUID().toString()
        inMemoryDb.contactDao().upsertContact(
            ContactEntity(
                id = contactId,
                businessId = "biz_123",
                name = "Kofi Merchant",
                phone = "0244999000",
                description = "Wholesale",
                createdAt = 1000L,
                updatedAt = 2000L
            )
        )

        var storedFolderId: String? = null
        var storedFileId: String? = null
        var storedFileName: String? = null
        var storedPayloadJson: String = ""
        val methodsSeen = mutableListOf<String>()

        val fakeTransport = object : GoogleDriveBackupService.DriveHttpTransport {
            override fun execute(
                request: GoogleDriveBackupService.DriveHttpRequest
            ): GoogleDriveBackupService.DriveHttpResponse {
                methodsSeen.add("${request.method} ${request.url.substringBefore("?")}")
                assertTrue(request.url.startsWith("https://"))
                assertEquals("ya29.test-ephemeral-token", request.accessToken)

                return when {
                    request.method == "GET" && request.url.contains("/files?q=") &&
                        java.net.URLDecoder.decode(request.url, "UTF-8")
                            .contains("mimeType = 'application/vnd.google-apps.folder'") -> {
                        val filesJson = if (storedFolderId != null) {
                            """{"files":[{"id":"$storedFolderId","name":"Wapp Backups"}]}"""
                        } else {
                            """{"files":[]}"""
                        }
                        GoogleDriveBackupService.DriveHttpResponse(200, filesJson)
                    }
                    request.method == "POST" && request.url.contains("/drive/v3/files") && request.jsonBody != null -> {
                        storedFolderId = "folder_wapp_1"
                        GoogleDriveBackupService.DriveHttpResponse(
                            200,
                            """{"id":"$storedFolderId","name":"Wapp Backups"}"""
                        )
                    }
                    request.method == "GET" && request.url.contains("/files?q=") && storedFolderId != null -> {
                        val filesJson = if (storedFileId != null) {
                            """{"files":[{"id":"$storedFileId","name":"$storedFileName","modifiedTime":"2026-12-18T09:00:00Z","size":"${storedPayloadJson.length}"}]}"""
                        } else {
                            """{"files":[]}"""
                        }
                        GoogleDriveBackupService.DriveHttpResponse(200, filesJson)
                    }
                    request.method == "POST" && request.url.contains("/upload/drive/v3/files") -> {
                        storedFileId = "file_backup_1"
                        storedFileName = GoogleDriveBackupService.buildBackupFileName("biz_123", "Accra Hub")
                        storedPayloadJson = request.multipartPayloadJson.orEmpty()
                        GoogleDriveBackupService.DriveHttpResponse(
                            200,
                            """{"id":"$storedFileId","name":"$storedFileName"}"""
                        )
                    }
                    request.method == "PATCH" && request.url.contains("/upload/drive/v3/files/$storedFileId") -> {
                        storedPayloadJson = request.multipartPayloadJson.orEmpty()
                        GoogleDriveBackupService.DriveHttpResponse(
                            200,
                            """{"id":"$storedFileId","name":"$storedFileName"}"""
                        )
                    }
                    request.method == "GET" && request.url.contains("/drive/v3/about") -> {
                        GoogleDriveBackupService.DriveHttpResponse(
                            200,
                            """{"user":{"emailAddress":"agent@gmail.com","displayName":"Agent"}}"""
                        )
                    }
                    request.method == "GET" && request.url.contains("/drive/v3/files/$storedFileId?alt=media") -> {
                        GoogleDriveBackupService.DriveHttpResponse(200, storedPayloadJson)
                    }
                    else -> GoogleDriveBackupService.DriveHttpResponse(404, """{"error":{"message":"Not found"}}""")
                }
            }
        }

        val driveService = GoogleDriveBackupService(
            appContext = context,
            backupManager = backupManager,
            transport = fakeTransport
        )

        // 1. First sync creates folder and uploads file
        val firstSync = driveService.syncWorkspaceToDrive(
            accessToken = "ya29.test-ephemeral-token",
            businessId = "biz_123",
            businessName = "Accra Hub",
            actorUid = "uid_1"
        )
        assertTrue(firstSync.isSuccess)
        val summary = firstSync.getOrThrow()
        assertEquals("agent@gmail.com", summary.accountEmail)
        assertEquals(1, summary.recordCount)
        assertFalse(storedPayloadJson.contains("passcodeHash"))
        assertFalse(storedPayloadJson.contains("ya29.test-ephemeral-token"))

        // Verify token is never stored in SharedPreferences metadata
        val prefsAll = context.getSharedPreferences("wapp_drive_sync_meta", Context.MODE_PRIVATE).all.toString()
        assertFalse(prefsAll.contains("ya29.test-ephemeral-token"))
        val meta = driveService.getLastDriveSyncMetadata("biz_123")
        assertNotNull(meta)
        assertEquals("agent@gmail.com", meta?.accountEmail)

        // 2. Second sync updates existing file via PATCH rather than creating duplicate
        val secondSync = driveService.syncWorkspaceToDrive(
            accessToken = "ya29.test-ephemeral-token",
            businessId = "biz_123",
            businessName = "Accra Hub",
            actorUid = "uid_1"
        )
        assertTrue(secondSync.isSuccess)
        assertTrue(methodsSeen.any { it.startsWith("PATCH ") })

        // 3. Delete contact locally, list backups, and restore from Google Drive
        inMemoryDb.contactDao().deleteById(contactId)
        assertEquals(0, inMemoryDb.contactDao().getContactsOnce("biz_123").size)

        val listed = driveService.listBackupFiles("ya29.test-ephemeral-token").getOrThrow()
        assertEquals(1, listed.size)

        val restored = driveService.restoreFromDriveFile(
            accessToken = "ya29.test-ephemeral-token",
            file = listed.first(),
            targetBusinessId = "biz_123",
            actorUid = "uid_1"
        )
        assertTrue(restored is BackupManager.RestoreResult.Success)
        assertEquals(1, inMemoryDb.contactDao().getContactsOnce("biz_123").size)

        val history = inMemoryDb.backupRecordDao().getBackupsOnce()
        assertTrue(history.any { it.type == "DRIVE_SYNC" && it.status == "SUCCESS" })
        assertTrue(history.any { it.type == "DRIVE_RESTORE" && it.status == "SUCCESS" })
    }

    @Test
    fun `google drive service surfaces auth errors safely and sync activity has drive controls`() = runTest {
        val errorTransport = object : GoogleDriveBackupService.DriveHttpTransport {
            override fun execute(
                request: GoogleDriveBackupService.DriveHttpRequest
            ): GoogleDriveBackupService.DriveHttpResponse {
                return GoogleDriveBackupService.DriveHttpResponse(
                    401,
                    """{"error":{"code":401,"message":"Invalid Credentials"}}"""
                )
            }
        }
        val driveService = GoogleDriveBackupService(
            appContext = context,
            backupManager = backupManager,
            transport = errorTransport
        )
        val res = driveService.syncWorkspaceToDrive("expired-token", "local", "Local", "local")
        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull()?.message?.contains("expired", ignoreCase = true) == true)

        val syncActivity = Robolectric.buildActivity(SyncBackupActivity::class.java).setup().get()
        assertNotNull(syncActivity.findViewById<android.view.View>(R.id.drive_backup_button))
        assertNotNull(syncActivity.findViewById<android.view.View>(R.id.drive_restore_button))
    }

    @Test
    fun `recent numbers store and autocomplete scale cleanly to 500 entries`() {
        val store = RecentNumbersStore(context)
        store.clearAll()

        for (i in 1..500) {
            val suffix = i.toString().padStart(6, '0')
            store.recordNumber("scale_biz", "0244$suffix", "Customer $i", nowMillis = i.toLong())
        }
        val recent = store.getRecentNumbers("scale_biz")
        assertEquals(500, recent.size)

        val adapter = ContactAutoCompleteAdapter(context)
        adapter.setMergedSuggestions(ContactAutoCompleteAdapter.buildMergedSuggestions(emptyList(), recent))
        assertEquals(0, adapter.count)

        val latch = CountDownLatch(1)
        val startNanos = System.nanoTime()
        adapter.filter.filter("024400") { latch.countDown() }
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        assertTrue("500-entry filter should be fast, took ${elapsedMs}ms", elapsedMs < 500L)
        assertTrue(adapter.count in 1..ContactAutoCompleteAdapter.MAX_SUGGESTIONS)
    }
}
