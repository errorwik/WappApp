package com.example.wapp.data.remote

import android.content.Context
import com.example.wapp.R
import com.example.wapp.data.local.SessionPreferences
import com.example.wapp.data.local.dao.BusinessDao
import com.example.wapp.data.local.dao.MembershipDao
import com.example.wapp.data.local.dao.UserDao
import com.example.wapp.data.local.entity.BusinessEntity
import com.example.wapp.data.local.entity.MembershipEntity
import com.example.wapp.data.local.entity.UserEntity
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.snapshots
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import java.security.MessageDigest

class BusinessRepository(
    private val firestoreDb: FirebaseFirestore?,
    private val userDao: UserDao,
    private val businessDao: BusinessDao,
    private val membershipDao: MembershipDao,
    private val sessionPrefs: SessionPreferences,
    private val firebaseAuth: FirebaseAuth? = runCatching { Firebase.auth }.getOrNull()
) {
    private val gson = Gson()

    private val db: FirebaseFirestore
        get() = firestoreDb ?: throw IllegalStateException("Firebase Firestore is not initialized.")

    private val auth: FirebaseAuth
        get() = firebaseAuth ?: throw IllegalStateException("Firebase Auth is not initialized.")

    constructor(
        context: Context,
        userDao: UserDao,
        businessDao: BusinessDao,
        membershipDao: MembershipDao,
        sessionPrefs: SessionPreferences
    ) : this(
        firestoreDb = runCatching {
            FirebaseFirestore.getInstance(
                context.applicationContext.getString(R.string.firestore_database_id)
            )
        }.getOrNull(),
        userDao = userDao,
        businessDao = businessDao,
        membershipDao = membershipDao,
        sessionPrefs = sessionPrefs
    )

    private fun requireUserId(): String {
        return firebaseAuth?.currentUser?.uid?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("User must be signed in with Google before accessing Firestore.")
    }

    private fun requireVerifiedEmail(): String {
        val user = firebaseAuth?.currentUser
            ?: throw IllegalStateException("User must be signed in before performing this operation.")
        require(user.isEmailVerified) { "Your Google account email must be verified." }
        return user.email?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Authenticated email is missing.")
    }

    suspend fun loadActiveSession(): Result<BusinessSession?> {
        if (firestoreDb == null || firebaseAuth == null) return Result.success(null)
        val uid = firebaseAuth.currentUser?.uid ?: return Result.success(null)
        val userPath = "users/$uid"
        return try {
            val userSnap = db.collection("users").document(uid).get().await()
            val userProfile = userSnap.toObject(
                UserProfileDoc::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            )
            val email = userProfile?.email?.ifBlank { auth.currentUser?.email.orEmpty() }
                ?: auth.currentUser?.email.orEmpty()
            val fullName = userProfile?.fullName?.ifBlank { auth.currentUser?.displayName.orEmpty() }
                ?: auth.currentUser?.displayName.orEmpty().ifBlank { "Agent" }
            val emailVerified = auth.currentUser?.isEmailVerified ?: userProfile?.emailVerified ?: false

            val membershipsSnap = db.collection("users").document(uid)
                .collection("memberships").get().await()
            val summaries = membershipsSnap.toObjects(
                UserMembershipSummaryDoc::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            )
            if (summaries.isEmpty()) {
                sessionPrefs.clearSession()
                return Result.success(null)
            }

            val preferredBizId = userProfile?.activeBusinessId
                ?.takeIf { prefId -> summaries.any { it.businessId == prefId } }
                ?: summaries.first().businessId

            resolveAndPersistSession(
                uid = uid,
                email = email,
                fullName = fullName,
                emailVerified = emailVerified,
                businessId = preferredBizId
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, userPath)
            Result.failure(e)
        }
    }

    suspend fun loadUserMemberships(): Result<List<UserMembershipSummaryDoc>> {
        val uid = auth.currentUser?.uid
            ?: return Result.failure(IllegalStateException("User not signed in"))
        val path = "users/$uid/memberships"
        return try {
            val snap = db.collection("users").document(uid).collection("memberships").get().await()
            Result.success(
                snap.toObjects(
                    UserMembershipSummaryDoc::class.java,
                    DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, path)
            Result.failure(e)
        }
    }

    suspend fun fetchPendingInvites(): Result<List<BusinessInviteDoc>> {
        val user = auth.currentUser
            ?: return Result.failure(IllegalStateException("User not signed in"))
        val email = user.email?.trim()?.lowercase().orEmpty()
        if (email.isBlank() || !user.isEmailVerified) {
            return Result.success(emptyList())
        }
        val path = "invites"
        return try {
            val snap = db.collection(path)
                .whereEqualTo("email", email)
                .whereEqualTo("status", InviteStatus.PENDING.name)
                .get()
                .await()
            Result.success(
                snap.toObjects(
                    BusinessInviteDoc::class.java,
                    DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, path)
            Result.failure(e)
        }
    }

    suspend fun createBusiness(rawName: String): Result<BusinessSession> {
        val docPath = "businesses"
        return try {
            val uid = requireUserId()
            val email = requireVerifiedEmail()
            val bizRef = db.collection(docPath).document()
            val name = rawName.trim()
            require(name.length in 2..100) { "Business name must be 2 to 100 characters." }

            val userSnap = db.collection("users").document(uid).get().await()
            val displayName = userSnap.getString("fullName")?.trim()?.takeIf { it.isNotBlank() }
                ?: auth.currentUser?.displayName?.trim()?.takeIf { it.isNotBlank() }
                ?: email.substringBefore("@")
            val safeDisplayName = displayName.take(100)

            val businessId = bizRef.id
            val batch = db.batch()

            // 1. /businesses/{businessId} (No "id" field in map because @DocumentId is on BusinessDoc)
            batch.set(
                bizRef,
                mapOf(
                    "name" to name,
                    "ownerUid" to uid,
                    "adminUids" to listOf(uid),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )

            // 2. /businesses/{businessId}/members/{uid}
            val memberRef = bizRef.collection("members").document(uid)
            batch.set(
                memberRef,
                mapOf(
                    "businessId" to businessId,
                    "uid" to uid,
                    "email" to email,
                    "displayName" to safeDisplayName,
                    "role" to BusinessRole.ADMIN.name,
                    "permissions" to BusinessPermissions.ADMIN_DEFAULTS.toMap(),
                    "active" to true,
                    "adminUids" to listOf(uid),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )

            // 3. /users/{uid}/memberships/{businessId}
            val userMembershipRef = db.collection("users").document(uid)
                .collection("memberships").document(businessId)
            batch.set(
                userMembershipRef,
                mapOf(
                    "businessId" to businessId,
                    "businessName" to name,
                    "uid" to uid,
                    "role" to BusinessRole.ADMIN.name,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )

            // 4. Update activeBusinessId on /users/{uid}
            val userRef = db.collection("users").document(uid)
            batch.update(
                userRef,
                mapOf(
                    "activeBusinessId" to businessId,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )

            batch.commit().await()

            val session = BusinessSession(
                uid = uid,
                email = email,
                fullName = safeDisplayName,
                emailVerified = true,
                businessId = businessId,
                businessName = name,
                ownerUid = uid,
                role = BusinessRole.ADMIN,
                permissions = BusinessPermissions.ADMIN_DEFAULTS,
                active = true
            )
            cacheSessionLocally(session)
            Result.success(session)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun acceptInvite(invite: BusinessInviteDoc): Result<BusinessSession> {
        val inviteId = invite.id
        val docPath = "invites/$inviteId"
        return try {
            val uid = requireUserId()
            val email = requireVerifiedEmail()
            require(inviteId.isNotBlank() && isValidIdFormat(inviteId)) { "Invalid invitation ID." }
            require(isValidIdFormat(invite.businessId)) { "Invalid business ID." }
            require(invite.email.equals(email, ignoreCase = true)) {
                "Invitation belongs to a different email address."
            }

            val userSnap = db.collection("users").document(uid).get().await()
            val displayName = userSnap.getString("fullName")?.trim()?.takeIf { it.isNotBlank() }
                ?: auth.currentUser?.displayName?.trim()?.takeIf { it.isNotBlank() }
                ?: email.substringBefore("@")
            val safeDisplayName = displayName.take(100)

            val batch = db.batch()
            val inviteRef = db.collection("invites").document(inviteId)
            batch.update(
                inviteRef,
                mapOf(
                    "status" to InviteStatus.ACCEPTED.name,
                    "acceptedByUid" to uid,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )

            val memberRef = db.collection("businesses").document(invite.businessId)
                .collection("members").document(uid)
            batch.set(
                memberRef,
                mapOf(
                    "businessId" to invite.businessId,
                    "uid" to uid,
                    "email" to email,
                    "displayName" to safeDisplayName,
                    "role" to BusinessRole.OPERATOR.name,
                    "permissions" to invite.permissions.toMap(),
                    "active" to true,
                    "adminUids" to invite.adminUids,
                    "inviteId" to inviteId,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )

            val userMembershipRef = db.collection("users").document(uid)
                .collection("memberships").document(invite.businessId)
            batch.set(
                userMembershipRef,
                mapOf(
                    "businessId" to invite.businessId,
                    "businessName" to invite.businessName,
                    "uid" to uid,
                    "role" to BusinessRole.OPERATOR.name,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )

            batch.update(
                db.collection("users").document(uid),
                mapOf(
                    "activeBusinessId" to invite.businessId,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )

            batch.commit().await()

            val resolved = resolveAndPersistSession(
                uid = uid,
                email = email,
                fullName = safeDisplayName,
                emailVerified = true,
                businessId = invite.businessId
            ).getOrThrow() ?: throw IllegalStateException("Joined membership could not be verified.")
            Result.success(resolved)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun switchActiveBusiness(businessId: String): Result<BusinessSession> {
        val uid = auth.currentUser?.uid
            ?: return Result.failure(IllegalStateException("User not signed in"))
        val path = "users/$uid"
        return try {
            require(isValidIdFormat(businessId)) { "Invalid business ID." }
            db.collection("users").document(uid).update(
                mapOf(
                    "activeBusinessId" to businessId,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()

            val userSnap = db.collection("users").document(uid).get().await()
            val email = userSnap.getString("email") ?: auth.currentUser?.email.orEmpty()
            val fullName = userSnap.getString("fullName") ?: auth.currentUser?.displayName.orEmpty().ifBlank { "Agent" }
            val verified = auth.currentUser?.isEmailVerified ?: false

            val sessionResult = resolveAndPersistSession(uid, email, fullName, verified, businessId)
            val session = sessionResult.getOrThrow()
                ?: throw IllegalStateException("Business membership is no longer active.")
            Result.success(session)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun updateDisplayName(businessId: String?, rawName: String): Result<Unit> {
        val uid = auth.currentUser?.uid
            ?: return Result.failure(IllegalStateException("User not signed in"))
        val userPath = "users/$uid"
        return try {
            val cleanName = rawName.trim()
            require(cleanName.length in 1..100) { "Full name must be between 1 and 100 characters." }

            val batch = db.batch()
            batch.update(
                db.collection("users").document(uid),
                mapOf(
                    "fullName" to cleanName,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )
            if (!businessId.isNullOrBlank() && isValidIdFormat(businessId)) {
                val memberRef = db.collection("businesses").document(businessId)
                    .collection("members").document(uid)
                batch.update(
                    memberRef,
                    mapOf(
                        "displayName" to cleanName,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
            }
            batch.commit().await()
            sessionPrefs.updateUserDisplayName(cleanName)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, userPath)
            Result.failure(e)
        }
    }

    fun observeBusinessMembers(businessId: String): Flow<List<BusinessMemberDoc>> = flow {
        val uid = requireUserId()
        require(isValidIdFormat(businessId)) { "Invalid business ID" }
        val path = "businesses/$businessId/members"
        emitAll(
            db.collection("businesses").document(businessId).collection("members")
                .whereArrayContains("adminUids", uid)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        BusinessMemberDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val toLog = firestoreError ?: (error as? Exception)
                    if (toLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(toLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observeBusinessInvites(businessId: String): Flow<List<BusinessInviteDoc>> = flow {
        val uid = requireUserId()
        require(isValidIdFormat(businessId)) { "Invalid business ID" }
        val path = "invites"
        emitAll(
            db.collection("invites")
                .whereEqualTo("businessId", businessId)
                .whereArrayContains("adminUids", uid)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        BusinessInviteDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val toLog = firestoreError ?: (error as? Exception)
                    if (toLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(toLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun createInvite(
        businessId: String,
        businessName: String,
        rawEmail: String,
        permissions: BusinessPermissions
    ): Result<Unit> {
        val path = "invites"
        return try {
            val uid = requireUserId()
            requireVerifiedEmail()
            val email = rawEmail.trim().lowercase()
            require(email.length in 3..254 && EMAIL_REGEX.matches(email)) {
                "Enter a valid email address."
            }
            require(isValidIdFormat(businessId)) { "Invalid business ID." }
            val cleanBizName = businessName.trim()
            require(cleanBizName.length in 2..100) { "Invalid business name." }

            val bizSnap = db.collection("businesses").document(businessId).get().await()
            val bizDoc = bizSnap.toObject(
                BusinessDoc::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            ) ?: throw IllegalStateException("Business not found.")

            val inviteId = deterministicInviteId(businessId, email)
            val inviteRef = db.collection("invites").document(inviteId)
            val payload = mapOf(
                "businessId" to businessId,
                "businessName" to cleanBizName,
                "email" to email,
                "role" to BusinessRole.OPERATOR.name,
                "permissions" to permissions.toMap(),
                "status" to InviteStatus.PENDING.name,
                "invitedByUid" to uid,
                "adminUids" to bizDoc.adminUids,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            inviteRef.set(payload).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun revokeInvite(inviteId: String): Result<Unit> {
        val path = "invites/$inviteId"
        return try {
            requireUserId()
            require(isValidIdFormat(inviteId)) { "Invalid invite ID." }
            db.collection("invites").document(inviteId).update(
                mapOf(
                    "status" to InviteStatus.REVOKED.name,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun updateMemberRoleAndPermissions(
        businessId: String,
        targetUid: String,
        newRole: BusinessRole,
        permissions: BusinessPermissions,
        active: Boolean
    ): Result<Unit> {
        val path = "businesses/$businessId/members/$targetUid"
        return try {
            requireUserId()
            require(isValidIdFormat(businessId) && isValidIdFormat(targetUid)) { "Invalid IDs." }

            val bizRef = db.collection("businesses").document(businessId)
            val bizDoc = bizRef.get().await().toObject(
                BusinessDoc::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            ) ?: throw IllegalStateException("Business not found.")

            if (targetUid == bizDoc.ownerUid && (newRole != BusinessRole.ADMIN || !active)) {
                throw IllegalArgumentException("The business owner must remain an active Admin.")
            }

            val updatedAdmins = bizDoc.adminUids.toMutableSet()
            if (newRole == BusinessRole.ADMIN && active) {
                if (updatedAdmins.size >= 20 && targetUid !in updatedAdmins) {
                    throw IllegalStateException("Maximum of 20 admins per business reached.")
                }
                updatedAdmins.add(targetUid)
            } else if (targetUid != bizDoc.ownerUid) {
                updatedAdmins.remove(targetUid)
            }
            val adminList = updatedAdmins.toList()

            val batch = db.batch()
            if (adminList != bizDoc.adminUids) {
                batch.update(
                    bizRef,
                    mapOf(
                        "adminUids" to adminList,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
                val allMembers = bizRef.collection("members").get().await()
                for (doc in allMembers.documents) {
                    if (doc.id != targetUid) {
                        batch.update(
                            doc.reference,
                            mapOf(
                                "adminUids" to adminList,
                                "updatedAt" to FieldValue.serverTimestamp()
                            )
                        )
                    }
                }
            }

            batch.update(
                bizRef.collection("members").document(targetUid),
                mapOf(
                    "role" to newRole.name,
                    "permissions" to permissions.toMap(),
                    "active" to active,
                    "adminUids" to adminList,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )
            batch.commit().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun removeMember(businessId: String, targetUid: String): Result<Unit> {
        val path = "businesses/$businessId/members/$targetUid"
        return try {
            requireUserId()
            require(isValidIdFormat(businessId) && isValidIdFormat(targetUid)) { "Invalid IDs." }
            db.collection("businesses").document(businessId)
                .collection("members").document(targetUid)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    private suspend fun resolveAndPersistSession(
        uid: String,
        email: String,
        fullName: String,
        emailVerified: Boolean,
        businessId: String
    ): Result<BusinessSession?> {
        val bizSnap = db.collection("businesses").document(businessId).get().await()
        val bizDoc = bizSnap.toObject(
            BusinessDoc::class.java,
            DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
        ) ?: return Result.success(null)

        val memberSnap = db.collection("businesses").document(businessId)
            .collection("members").document(uid).get().await()
        val memberDoc = memberSnap.toObject(
            BusinessMemberDoc::class.java,
            DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
        ) ?: return Result.success(null)

        val session = BusinessSession(
            uid = uid,
            email = email,
            fullName = memberDoc.displayName.ifBlank { fullName },
            emailVerified = emailVerified,
            businessId = businessId,
            businessName = bizDoc.name,
            ownerUid = bizDoc.ownerUid,
            role = memberDoc.resolvedRole(),
            permissions = memberDoc.permissions,
            active = memberDoc.active
        )
        cacheSessionLocally(session)
        return Result.success(session)
    }

    private suspend fun cacheSessionLocally(session: BusinessSession) {
        sessionPrefs.saveSession(session)
        userDao.upsertUser(
            UserEntity(
                uid = session.uid,
                email = session.email,
                fullName = session.fullName,
                emailVerified = session.emailVerified
            )
        )
        businessDao.upsertBusiness(
            BusinessEntity(
                id = session.businessId,
                name = session.businessName,
                ownerUid = session.ownerUid
            )
        )
        membershipDao.upsertMembership(
            MembershipEntity(
                id = "${session.businessId}_${session.uid}",
                businessId = session.businessId,
                uid = session.uid,
                role = session.role.name,
                permissionsJson = gson.toJson(session.permissions),
                active = session.active
            )
        )
    }

    companion object {
        private val ID_REGEX = Regex("^[a-zA-Z0-9_\\-]+$")
        private val EMAIL_REGEX = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

        fun isValidIdFormat(id: String): Boolean = id.length in 1..128 && ID_REGEX.matches(id)

        fun deterministicInviteId(businessId: String, emailLower: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$businessId:${emailLower.trim().lowercase()}".toByteArray(Charsets.UTF_8))
            return "inv_" + digest.take(16).joinToString("") { "%02x".format(it) }
        }
    }
}
