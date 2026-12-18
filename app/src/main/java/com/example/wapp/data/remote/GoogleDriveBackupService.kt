package com.example.wapp.data.remote

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.wapp.data.backup.BackupManager
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Google Drive sync & restore service using minimum-privilege `drive.file` scope
 * via Android `AuthorizationClient` and Drive REST v3 over HTTPS.
 * Access tokens are held only in memory for the active call and are never written to disk or logs.
 */
class GoogleDriveBackupService(
    private val appContext: Context,
    private val backupManager: BackupManager,
    private val transport: DriveHttpTransport = OkHttpDriveHttpTransport()
) {
    private val gson = Gson()
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    sealed class DriveAuthStep {
        data class Authorized(val accessToken: String) : DriveAuthStep()
        data class ResolutionRequired(val pendingIntent: PendingIntent) : DriveAuthStep()
        data class Error(val message: String) : DriveAuthStep()
    }

    data class DriveBackupFile(
        val id: String,
        val name: String,
        val modifiedTime: String = "",
        val sizeBytes: Long = 0L
    )

    data class DriveSyncMetadata(
        val accountEmail: String = "",
        val lastFileName: String = "",
        val lastSyncedAtMillis: Long = 0L,
        val lastRecordCount: Int = 0
    )

    data class DriveUploadSummary(
        val fileId: String,
        val fileName: String,
        val accountEmail: String,
        val recordCount: Int,
        val syncedAtMillis: Long
    )

    interface DriveHttpTransport {
        fun execute(request: DriveHttpRequest): DriveHttpResponse
    }

    data class DriveHttpRequest(
        val method: String,
        val url: String,
        val accessToken: String,
        val contentType: String? = null,
        val jsonBody: String? = null,
        val multipartMetadataJson: String? = null,
        val multipartPayloadJson: String? = null
    )

    data class DriveHttpResponse(
        val code: Int,
        val body: String
    ) {
        val isSuccessful: Boolean get() = code in 200..299
    }

    private class OkHttpDriveHttpTransport : DriveHttpTransport {
        private val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .build()

        override fun execute(request: DriveHttpRequest): DriveHttpResponse {
            require(request.url.startsWith("https://")) { "Only HTTPS endpoints are permitted" }
            val builder = Request.Builder()
                .url(request.url)
                .header("Authorization", "Bearer ${request.accessToken}")

            val requestBody = when {
                request.multipartMetadataJson != null && request.multipartPayloadJson != null -> {
                    val boundary = "wapp_drive_${UUID.randomUUID()}"
                    MultipartBody.Builder(boundary)
                        .setType("multipart/related".toMediaType())
                        .addPart(
                            request.multipartMetadataJson.toRequestBody(
                                "application/json; charset=utf-8".toMediaType()
                            )
                        )
                        .addPart(
                            request.multipartPayloadJson.toRequestBody(
                                "application/json; charset=utf-8".toMediaType()
                            )
                        )
                        .build()
                }
                request.jsonBody != null -> {
                    request.jsonBody.toRequestBody(
                        (request.contentType ?: "application/json; charset=utf-8").toMediaType()
                    )
                }
                else -> null
            }

            when (request.method.uppercase()) {
                "GET" -> builder.get()
                "POST" -> builder.post(requestBody ?: ByteArray(0).toRequestBody(null))
                "PATCH" -> builder.patch(requestBody ?: ByteArray(0).toRequestBody(null))
                else -> throw IllegalArgumentException("Unsupported HTTP method: ${request.method}")
            }

            client.newCall(builder.build()).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                return DriveHttpResponse(response.code, raw)
            }
        }
    }

    fun isNetworkOnline(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun getLastDriveSyncMetadata(businessId: String): DriveSyncMetadata? {
        val key = businessId.ifBlank { "local" }
        val ts = prefs.getLong("${KEY_PREFIX_LAST_SYNC}_$key", 0L)
        if (ts <= 0L) return null
        return DriveSyncMetadata(
            accountEmail = prefs.getString("${KEY_PREFIX_EMAIL}_$key", "").orEmpty(),
            lastFileName = prefs.getString("${KEY_PREFIX_FILE}_$key", "").orEmpty(),
            lastSyncedAtMillis = ts,
            lastRecordCount = prefs.getInt("${KEY_PREFIX_COUNT}_$key", 0)
        )
    }

    private fun saveDriveSyncMetadata(
        businessId: String,
        accountEmail: String,
        fileName: String,
        recordCount: Int,
        syncedAtMillis: Long
    ) {
        val key = businessId.ifBlank { "local" }
        prefs.edit()
            .putString("${KEY_PREFIX_EMAIL}_$key", accountEmail)
            .putString("${KEY_PREFIX_FILE}_$key", fileName)
            .putLong("${KEY_PREFIX_LAST_SYNC}_$key", syncedAtMillis)
            .putInt("${KEY_PREFIX_COUNT}_$key", recordCount)
            .apply()
    }

    suspend fun authorizeDriveAccess(activity: Activity): DriveAuthStep {
        if (!isNetworkOnline()) {
            return DriveAuthStep.Error("No internet connection. Connect to sync with Google Drive.")
        }
        return try {
            val request = AuthorizationRequest.builder()
                .setRequestedScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
                .build()
            val result = Identity.getAuthorizationClient(activity).authorize(request).await()
            if (result.hasResolution()) {
                val pendingIntent = result.pendingIntent
                if (pendingIntent != null) {
                    DriveAuthStep.ResolutionRequired(pendingIntent)
                } else {
                    DriveAuthStep.Error("Google Drive authorization requires user consent, but no consent prompt was returned.")
                }
            } else {
                val token = result.accessToken
                if (token.isNullOrBlank()) {
                    DriveAuthStep.Error("Google Drive access token was empty. Please try again.")
                } else {
                    DriveAuthStep.Authorized(token)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DriveAuthStep.Error(e.localizedMessage ?: "Google Drive authorization failed")
        }
    }

    fun extractTokenFromConsentResult(context: Context, data: Intent?): Result<String> {
        if (data == null) {
            return Result.failure(IllegalStateException("Google Drive authorization was cancelled."))
        }
        return try {
            val authResult = Identity.getAuthorizationClient(context)
                .getAuthorizationResultFromIntent(data)
            val token = authResult.accessToken
            if (token.isNullOrBlank()) {
                Result.failure(IllegalStateException("No Google Drive access token received."))
            } else {
                Result.success(token)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun syncWorkspaceToDrive(
        accessToken: String,
        businessId: String,
        businessName: String,
        actorUid: String = "local"
    ): Result<DriveUploadSummary> = withContext(Dispatchers.IO) {
        try {
            require(accessToken.isNotBlank()) { "Missing Google Drive authorization token" }
            val export = backupManager.buildSnapshotPayload(
                businessId = businessId,
                actorUid = actorUid,
                compact = true
            )
            val folderId = findOrCreateBackupFolder(accessToken)
            val fileName = buildBackupFileName(businessId, businessName)
            val existingFileId = findFileIdByNameInFolder(accessToken, folderId, fileName)

            val metadataMap = if (existingFileId == null) {
                mapOf(
                    "name" to fileName,
                    "mimeType" to "application/json",
                    "parents" to listOf(folderId),
                    "description" to "Wapp MoMo workspace backup (PINs and passcodes excluded)"
                )
            } else {
                mapOf(
                    "name" to fileName,
                    "mimeType" to "application/json",
                    "description" to "Wapp MoMo workspace backup (PINs and passcodes excluded)"
                )
            }
            val metadataJson = gson.toJson(metadataMap)

            val uploadUrl = if (existingFileId == null) {
                "$DRIVE_UPLOAD_API/files?uploadType=multipart&fields=id,name,modifiedTime,size"
            } else {
                "$DRIVE_UPLOAD_API/files/$existingFileId?uploadType=multipart&fields=id,name,modifiedTime,size"
            }
            val uploadResp = transport.execute(
                DriveHttpRequest(
                    method = if (existingFileId == null) "POST" else "PATCH",
                    url = uploadUrl,
                    accessToken = accessToken,
                    multipartMetadataJson = metadataJson,
                    multipartPayloadJson = export.json
                )
            )
            if (!uploadResp.isSuccessful) {
                val msg = extractApiError(uploadResp)
                backupManager.recordBackupEvent(
                    businessId = businessId,
                    type = "DRIVE_SYNC",
                    status = "FAILED",
                    recordCount = 0,
                    notes = msg,
                    actorUid = actorUid
                )
                return@withContext Result.failure(IllegalStateException(msg))
            }

            val uploaded = runCatching {
                gson.fromJson(uploadResp.body, DriveFileDto::class.java)
            }.getOrNull()
            val fileId = uploaded?.id?.takeIf { it.isNotBlank() } ?: existingFileId.orEmpty()
            val resolvedName = uploaded?.name?.takeIf { it.isNotBlank() } ?: fileName
            val accountEmail = fetchDriveAccountEmail(accessToken)
            val now = System.currentTimeMillis()

            saveDriveSyncMetadata(
                businessId = businessId,
                accountEmail = accountEmail,
                fileName = resolvedName,
                recordCount = export.totalRecords,
                syncedAtMillis = now
            )

            backupManager.recordBackupEvent(
                businessId = businessId,
                type = "DRIVE_SYNC",
                status = "SUCCESS",
                recordCount = export.totalRecords,
                notes = "$resolvedName (${export.transactionCount} tx, ${export.workflowCount} flows, ${export.contactCount} contacts)",
                actorUid = actorUid,
                auditAction = "DRIVE_BACKUP_SYNCED",
                auditTargetId = resolvedName
            )

            Result.success(
                DriveUploadSummary(
                    fileId = fileId,
                    fileName = resolvedName,
                    accountEmail = accountEmail,
                    recordCount = export.totalRecords,
                    syncedAtMillis = now
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching {
                backupManager.recordBackupEvent(
                    businessId = businessId,
                    type = "DRIVE_SYNC",
                    status = "FAILED",
                    recordCount = 0,
                    notes = e.localizedMessage ?: "Google Drive sync failed",
                    actorUid = actorUid
                )
            }
            Result.failure(e)
        }
    }

    suspend fun listBackupFiles(accessToken: String): Result<List<DriveBackupFile>> =
        withContext(Dispatchers.IO) {
            try {
                require(accessToken.isNotBlank()) { "Missing Google Drive authorization token" }
                val folderId = findFolderId(accessToken) ?: return@withContext Result.success(emptyList())
                val query = "'$folderId' in parents and trashed = false and mimeType != '$FOLDER_MIME_TYPE'"
                val encodedQ = URLEncoder.encode(query, "UTF-8")
                val url =
                    "$DRIVE_API/files?q=$encodedQ&spaces=drive&orderBy=modifiedTime%20desc&pageSize=20&fields=files(id,name,modifiedTime,size)"
                val resp = transport.execute(
                    DriveHttpRequest(
                        method = "GET",
                        url = url,
                        accessToken = accessToken
                    )
                )
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException(extractApiError(resp)))
                }
                val parsed = gson.fromJson(resp.body, DriveFileListDto::class.java)
                val files = parsed?.files.orEmpty()
                    .filter { it.id.isNotBlank() && it.name.isNotBlank() }
                    .map {
                        DriveBackupFile(
                            id = it.id,
                            name = it.name,
                            modifiedTime = it.modifiedTime.orEmpty(),
                            sizeBytes = it.size?.toLongOrNull() ?: 0L
                        )
                    }
                Result.success(files)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun restoreFromDriveFile(
        accessToken: String,
        file: DriveBackupFile,
        targetBusinessId: String,
        actorUid: String = "local"
    ): BackupManager.RestoreResult = withContext(Dispatchers.IO) {
        try {
            require(accessToken.isNotBlank()) { "Missing Google Drive authorization token" }
            if (file.sizeBytes > BackupManager.MAX_BACKUP_JSON_CHARS) {
                return@withContext BackupManager.RestoreResult.Error("Backup file exceeds maximum supported size")
            }
            val safeId = file.id.trim()
            require(SAFE_DRIVE_ID_REGEX.matches(safeId)) { "Invalid Google Drive file identifier" }
            val url = "$DRIVE_API/files/$safeId?alt=media"
            val resp = transport.execute(
                DriveHttpRequest(
                    method = "GET",
                    url = url,
                    accessToken = accessToken
                )
            )
            if (!resp.isSuccessful) {
                return@withContext BackupManager.RestoreResult.Error(extractApiError(resp))
            }
            val result = backupManager.restoreFromJson(resp.body, targetBusinessId, actorUid)
            if (result is BackupManager.RestoreResult.Success) {
                backupManager.recordBackupEvent(
                    businessId = targetBusinessId,
                    type = "DRIVE_RESTORE",
                    status = "SUCCESS",
                    recordCount = result.restoredTotal,
                    notes = "Restored ${file.name}",
                    actorUid = actorUid,
                    auditAction = "DRIVE_BACKUP_RESTORED",
                    auditTargetId = file.name
                )
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            BackupManager.RestoreResult.Error(e.localizedMessage ?: "Failed to download Google Drive backup")
        }
    }

    private fun findFolderId(accessToken: String): String? {
        val query = "name = '$FOLDER_NAME' and mimeType = '$FOLDER_MIME_TYPE' and trashed = false"
        val encodedQ = URLEncoder.encode(query, "UTF-8")
        val url = "$DRIVE_API/files?q=$encodedQ&spaces=drive&pageSize=1&fields=files(id,name)"
        val resp = transport.execute(DriveHttpRequest(method = "GET", url = url, accessToken = accessToken))
        if (!resp.isSuccessful) {
            throw IllegalStateException(extractApiError(resp))
        }
        val list = gson.fromJson(resp.body, DriveFileListDto::class.java)
        return list?.files?.firstOrNull()?.id?.takeIf { it.isNotBlank() }
    }

    private fun findOrCreateBackupFolder(accessToken: String): String {
        findFolderId(accessToken)?.let { return it }
        val payload = gson.toJson(
            mapOf(
                "name" to FOLDER_NAME,
                "mimeType" to FOLDER_MIME_TYPE
            )
        )
        val resp = transport.execute(
            DriveHttpRequest(
                method = "POST",
                url = "$DRIVE_API/files?fields=id,name",
                accessToken = accessToken,
                jsonBody = payload
            )
        )
        if (!resp.isSuccessful) {
            throw IllegalStateException(extractApiError(resp))
        }
        val created = gson.fromJson(resp.body, DriveFileDto::class.java)
        return created?.id?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Google Drive did not return folder ID")
    }

    private fun findFileIdByNameInFolder(
        accessToken: String,
        folderId: String,
        fileName: String
    ): String? {
        val escapedName = fileName.replace("'", "\\'")
        val query = "name = '$escapedName' and '$folderId' in parents and trashed = false"
        val encodedQ = URLEncoder.encode(query, "UTF-8")
        val url = "$DRIVE_API/files?q=$encodedQ&spaces=drive&pageSize=1&fields=files(id,name)"
        val resp = transport.execute(DriveHttpRequest(method = "GET", url = url, accessToken = accessToken))
        if (!resp.isSuccessful) {
            throw IllegalStateException(extractApiError(resp))
        }
        val list = gson.fromJson(resp.body, DriveFileListDto::class.java)
        return list?.files?.firstOrNull()?.id?.takeIf { it.isNotBlank() }
    }

    private fun fetchDriveAccountEmail(accessToken: String): String {
        val resp = transport.execute(
            DriveHttpRequest(
                method = "GET",
                url = "$DRIVE_API/about?fields=user(emailAddress,displayName)",
                accessToken = accessToken
            )
        )
        if (!resp.isSuccessful) return ""
        val about = runCatching { gson.fromJson(resp.body, DriveAboutDto::class.java) }.getOrNull()
        return about?.user?.emailAddress.orEmpty()
    }

    private fun extractApiError(response: DriveHttpResponse): String {
        val parsedMsg = runCatching {
            gson.fromJson(response.body, DriveErrorEnvelope::class.java)?.error?.message
        }.getOrNull()
        return when (response.code) {
            401 -> "Google Drive session expired. Please tap again to authorize."
            403 -> parsedMsg ?: "Google Drive permission denied. Allow Drive backup access and retry."
            404 -> "Backup file not found on Google Drive."
            else -> parsedMsg ?: "Google Drive request failed (HTTP ${response.code})"
        }
    }

    private data class DriveFileListDto(
        val files: List<DriveFileDto>? = null
    )

    private data class DriveFileDto(
        val id: String = "",
        val name: String = "",
        val modifiedTime: String? = null,
        val size: String? = null
    )

    private data class DriveAboutDto(
        val user: DriveUserDto? = null
    )

    private data class DriveUserDto(
        val emailAddress: String? = null,
        val displayName: String? = null
    )

    private data class DriveErrorEnvelope(
        val error: DriveErrorDetail? = null
    )

    private data class DriveErrorDetail(
        val code: Int? = null,
        val message: String? = null
    )

    companion object {
        const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
        const val FOLDER_NAME = "Wapp Backups"
        private const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
        private const val DRIVE_API = "https://www.googleapis.com/drive/v3"
        private const val DRIVE_UPLOAD_API = "https://www.googleapis.com/upload/drive/v3"
        private const val PREFS_NAME = "wapp_drive_sync_meta"
        private const val KEY_PREFIX_EMAIL = "email"
        private const val KEY_PREFIX_FILE = "file"
        private const val KEY_PREFIX_LAST_SYNC = "last_sync"
        private const val KEY_PREFIX_COUNT = "count"
        private val SAFE_DRIVE_ID_REGEX = Regex("^[a-zA-Z0-9_\\-]+$")

        fun buildBackupFileName(businessId: String, businessName: String = ""): String {
            val slug = businessName.trim().lowercase()
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
                .take(24)
            val bizPart = businessId.trim().replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(32)
                .ifBlank { "local" }
            return if (slug.isNotBlank()) {
                "wapp_backup_${slug}_${bizPart}.json"
            } else {
                "wapp_backup_${bizPart}.json"
            }
        }
    }
}
