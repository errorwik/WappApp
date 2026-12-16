package com.example.wapp.data.remote

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class BusinessRole {
    ADMIN,
    OPERATOR;

    companion object {
        fun fromString(raw: String?): BusinessRole {
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: OPERATOR
        }
    }
}

enum class InviteStatus {
    PENDING,
    ACCEPTED,
    REVOKED;

    companion object {
        fun fromString(raw: String?): InviteStatus {
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: PENDING
        }
    }
}

@Keep
@IgnoreExtraProperties
data class BusinessPermissions(
    val canRunTransactions: Boolean = true,
    val canEditCustomUssd: Boolean = false,
    val canViewHistory: Boolean = true,
    val canManageSettings: Boolean = false
) {
    fun toMap(): Map<String, Any> = mapOf(
        "canRunTransactions" to canRunTransactions,
        "canEditCustomUssd" to canEditCustomUssd,
        "canViewHistory" to canViewHistory,
        "canManageSettings" to canManageSettings
    )

    companion object {
        val ADMIN_DEFAULTS = BusinessPermissions(
            canRunTransactions = true,
            canEditCustomUssd = true,
            canViewHistory = true,
            canManageSettings = true
        )

        val OPERATOR_DEFAULTS = BusinessPermissions(
            canRunTransactions = true,
            canEditCustomUssd = false,
            canViewHistory = true,
            canManageSettings = false
        )
    }
}

@Keep
@IgnoreExtraProperties
data class UserProfileDoc(
    val uid: String = "",
    val email: String = "",
    val fullName: String = "",
    val emailVerified: Boolean = false,
    val activeBusinessId: String? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class UserMembershipSummaryDoc(
    val businessId: String = "",
    val businessName: String = "",
    val uid: String = "",
    val role: String = BusinessRole.OPERATOR.name,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class BusinessDoc(
    @DocumentId val id: String = "",
    val name: String = "",
    val ownerUid: String = "",
    val adminUids: List<String> = emptyList(),
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class BusinessMemberDoc(
    val businessId: String = "",
    val uid: String = "",
    val email: String = "",
    val displayName: String = "",
    val role: String = BusinessRole.OPERATOR.name,
    val permissions: BusinessPermissions = BusinessPermissions.OPERATOR_DEFAULTS,
    val active: Boolean = true,
    val adminUids: List<String> = emptyList(),
    val inviteId: String? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun resolvedRole(): BusinessRole = BusinessRole.fromString(role)
}

@Keep
@IgnoreExtraProperties
data class BusinessInviteDoc(
    @DocumentId val id: String = "",
    val businessId: String = "",
    val businessName: String = "",
    val email: String = "",
    val role: String = BusinessRole.OPERATOR.name,
    val permissions: BusinessPermissions = BusinessPermissions.OPERATOR_DEFAULTS,
    val status: String = InviteStatus.PENDING.name,
    val invitedByUid: String = "",
    val adminUids: List<String> = emptyList(),
    val acceptedByUid: String? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun resolvedStatus(): InviteStatus = InviteStatus.fromString(status)
}

data class BusinessSession(
    val uid: String,
    val email: String,
    val fullName: String,
    val emailVerified: Boolean,
    val businessId: String,
    val businessName: String,
    val ownerUid: String,
    val role: BusinessRole,
    val permissions: BusinessPermissions,
    val active: Boolean
)
