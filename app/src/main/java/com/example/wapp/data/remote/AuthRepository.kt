package com.example.wapp.data.remote

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import com.example.wapp.BuildConfig
import com.example.wapp.data.local.SessionPreferences
import com.example.wapp.data.local.dao.UserDao
import com.example.wapp.data.local.entity.UserEntity
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.Companion.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

sealed interface AuthOutcome {
    data class Success(val user: FirebaseUser) : AuthOutcome
    data object Cancelled : AuthOutcome
    data class Error(val message: String) : AuthOutcome
}

private tailrec fun Context?.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

class AuthRepository(
    private val db: FirebaseFirestore?,
    private val userDao: UserDao,
    private val sessionPrefs: SessionPreferences,
    private val auth: FirebaseAuth? = runCatching { Firebase.auth }.getOrNull(),
    private val initErrorProvider: (() -> String?)? = null
) {
    fun currentUser(): FirebaseUser? = auth?.currentUser

    suspend fun persistLocalUser(user: FirebaseUser) {
        val email = user.email?.trim()?.lowercase().orEmpty()
        if (email.isBlank()) return
        val name = user.displayName?.trim()?.takeIf { it.isNotBlank() }
            ?: email.substringBefore("@").ifBlank { "Agent" }
        runCatching {
            userDao.upsertUser(
                UserEntity(
                    uid = user.uid,
                    email = email,
                    fullName = name.take(100),
                    emailVerified = user.isEmailVerified
                )
            )
        }
    }

    private fun resolveDefaultWebClientId(context: Context): String? {
        val resId = context.resources.getIdentifier(
            "default_web_client_id",
            "string",
            context.packageName
        )
        if (resId != 0) {
            val fromRes = runCatching { context.getString(resId).trim() }.getOrNull()
            if (!fromRes.isNullOrBlank()) return fromRes
        }
        return BuildConfig.DEFAULT_WEB_CLIENT_ID.trim().takeIf { it.isNotBlank() }
    }

    suspend fun attemptAutoSignIn(context: Context): FirebaseUser? {
        val firebaseAuth = auth ?: return null
        firebaseAuth.currentUser?.let { existing ->
            if (sessionPrefs.isRememberMeEnabled() && !sessionPrefs.hasValidMonthlyOfflineSession()) {
                sessionPrefs.refreshLoginTimestamp()
            }
            return existing
        }
        if (db == null) return null
        if (!sessionPrefs.isRememberMeEnabled()) return null
        val activity = context.findActivity() ?: return null
        val clientId = resolveDefaultWebClientId(context) ?: return null

        val credentialManager = CredentialManager.create(context)
        val googleIdOption = GetGoogleIdOption.Builder()
            .setFilterByAuthorizedAccounts(true)
            .setServerClientId(clientId)
            .setAutoSelectEnabled(true)
            .build()
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(googleIdOption)
            .build()

        return try {
            val cred = credentialManager.getCredential(activity, request).credential
            if (cred is CustomCredential && cred.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                val token = GoogleIdTokenCredential.createFrom(cred.data).idToken
                firebaseAuth.signInWithCredential(GoogleAuthProvider.getCredential(token, null)).await()
                val signedIn = firebaseAuth.currentUser
                if (signedIn != null) {
                    persistLocalUser(signedIn)
                    sessionPrefs.refreshLoginTimestamp()
                }
                signedIn
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun signInWithGoogle(context: Context): AuthOutcome {
        val firebaseAuth = auth
            ?: return AuthOutcome.Error(
                initErrorProvider?.invoke()
                    ?: "Firebase is not initialized. Place google-services.json inside app/ and rebuild."
            )
        if (db == null) {
            return AuthOutcome.Error(
                initErrorProvider?.invoke()
                    ?: "Firestore is unavailable. Place google-services.json inside app/ and rebuild."
            )
        }
        val activity = context.findActivity()
            ?: return AuthOutcome.Error("Unable to launch Google Sign-In without an Activity context")
        val clientId = resolveDefaultWebClientId(context)
            ?: return AuthOutcome.Error(
                "Google Sign-In configuration missing: place google-services.json (with Web Client ID) in app/"
            )

        val credentialManager = CredentialManager.create(context)
        val signInOption = GetSignInWithGoogleOption.Builder(serverClientId = clientId).build()
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(signInOption)
            .build()

        return try {
            val cred = credentialManager.getCredential(activity, request).credential
            if (cred is CustomCredential && cred.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                val token = GoogleIdTokenCredential.createFrom(cred.data).idToken
                firebaseAuth.signInWithCredential(GoogleAuthProvider.getCredential(token, null)).await()
                val user = firebaseAuth.currentUser
                    ?: return AuthOutcome.Error("Sign-in succeeded but user session is unavailable")
                persistLocalUser(user)
                sessionPrefs.refreshLoginTimestamp()
                AuthOutcome.Success(user)
            } else {
                AuthOutcome.Error("Unexpected credential type")
            }
        } catch (e: GetCredentialCancellationException) {
            Log.w(TAG, "Google Sign-In flow cancelled or dismissed: ${e.message}", e)
            AuthOutcome.Cancelled
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Google Sign-In failed", e)
            AuthOutcome.Error(e.localizedMessage ?: "Sign in failed")
        }
    }

    suspend fun syncUserProfile(user: FirebaseUser): Result<UserProfileDoc> {
        val firestore = db
            ?: return Result.failure(IllegalStateException("Firestore is not initialized"))
        val docPath = "users/${user.uid}"
        return try {
            val email = user.email?.trim()?.lowercase().orEmpty()
            require(email.isNotBlank()) { "Authenticated Google account must have an email address" }
            val fallbackName = user.displayName?.trim()?.takeIf { it.isNotBlank() }
                ?: email.substringBefore("@").ifBlank { "Agent" }
            val trimmedName = fallbackName.take(100)

            val docRef = firestore.collection("users").document(user.uid)
            val existingSnap = docRef.get().await()
            if (existingSnap.exists()) {
                val existing = existingSnap.toObject(
                    UserProfileDoc::class.java,
                    DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                )
                val resolvedName = existing?.fullName?.takeIf { it.isNotBlank() } ?: trimmedName
                val needsRemoteUpdate = existing == null ||
                    existing.fullName.isBlank() ||
                    existing.emailVerified != user.isEmailVerified
                if (needsRemoteUpdate) {
                    val updatePayload = mutableMapOf<String, Any>(
                        "emailVerified" to user.isEmailVerified,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    if (existing?.fullName.isNullOrBlank()) {
                        updatePayload["fullName"] = resolvedName
                    }
                    docRef.update(updatePayload).await()
                }
                val profile = (existing ?: UserProfileDoc(uid = user.uid, email = email))
                    .copy(fullName = resolvedName, emailVerified = user.isEmailVerified)
                userDao.upsertUser(
                    UserEntity(
                        uid = user.uid,
                        email = profile.email.ifBlank { email },
                        fullName = resolvedName,
                        emailVerified = user.isEmailVerified
                    )
                )
                Result.success(profile)
            } else {
                val createPayload = mapOf(
                    "uid" to user.uid,
                    "email" to email,
                    "fullName" to trimmedName,
                    "emailVerified" to user.isEmailVerified,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.set(createPayload).await()
                val profile = UserProfileDoc(
                    uid = user.uid,
                    email = email,
                    fullName = trimmedName,
                    emailVerified = user.isEmailVerified
                )
                userDao.upsertUser(
                    UserEntity(
                        uid = user.uid,
                        email = email,
                        fullName = trimmedName,
                        emailVerified = user.isEmailVerified
                    )
                )
                Result.success(profile)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun signOut(context: Context) {
        withContext(NonCancellable) {
            try {
                CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest())
            } catch (e: Exception) {
                Log.w(TAG, "Failed to clear credential state: ${e.message}")
            } finally {
                sessionPrefs.clearSession()
                auth?.signOut()
            }
        }
    }

    private companion object {
        const val TAG = "Auth"
    }
}
