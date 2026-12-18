package com.example.wapp.data.local

import android.content.Context
import com.example.wapp.data.remote.BusinessPermissions
import com.example.wapp.data.remote.BusinessRole
import com.example.wapp.data.remote.BusinessSession
import com.google.gson.Gson

/**
 * Lightweight local cache of the currently active authenticated session, business, and RBAC permissions.
 * Supports up to 30 days of offline usage after an online Google Sign-In before requiring re-authentication.
 */
class SessionPreferences(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()

    fun isRememberMeEnabled(): Boolean = prefs.getBoolean(KEY_REMEMBER_ME, true)

    fun setRememberMeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_REMEMBER_ME, enabled).apply()
    }

    fun saveSession(
        session: BusinessSession,
        recordLoginTimestamp: Boolean = true,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        val editor = prefs.edit()
            .putString(KEY_UID, session.uid)
            .putString(KEY_EMAIL, session.email)
            .putString(KEY_FULL_NAME, session.fullName)
            .putBoolean(KEY_EMAIL_VERIFIED, session.emailVerified)
            .putString(KEY_BUSINESS_ID, session.businessId)
            .putString(KEY_BUSINESS_NAME, session.businessName)
            .putString(KEY_OWNER_UID, session.ownerUid)
            .putString(KEY_ROLE, session.role.name)
            .putString(KEY_PERMISSIONS_JSON, gson.toJson(session.permissions))
            .putBoolean(KEY_MEMBER_ACTIVE, session.active)
        if (recordLoginTimestamp) {
            editor.putLong(KEY_LAST_LOGIN_AT, nowMillis)
        }
        editor.apply()
    }

    fun refreshLoginTimestamp(nowMillis: Long = System.currentTimeMillis()) {
        prefs.edit().putLong(KEY_LAST_LOGIN_AT, nowMillis).apply()
    }

    fun getLastLoginAtMillis(): Long = prefs.getLong(KEY_LAST_LOGIN_AT, 0L)

    fun hasValidMonthlyOfflineSession(nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (!isRememberMeEnabled()) return false
        val cached = getCachedSession() ?: return false
        if (!cached.active) return false
        val lastLogin = getLastLoginAtMillis()
        if (lastLogin <= 0L) return false
        val elapsed = nowMillis - lastLogin
        return elapsed in 0L..OFFLINE_SESSION_VALIDITY_MILLIS
    }

    fun isMonthlySessionExpired(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val lastLogin = getLastLoginAtMillis()
        if (lastLogin <= 0L) return false
        val elapsed = nowMillis - lastLogin
        return elapsed > OFFLINE_SESSION_VALIDITY_MILLIS || elapsed < 0L
    }

    fun updateUserDisplayName(fullName: String) {
        prefs.edit().putString(KEY_FULL_NAME, fullName).apply()
    }

    fun getCachedSession(): BusinessSession? {
        val uid = prefs.getString(KEY_UID, null)?.takeIf { it.isNotBlank() } ?: return null
        val businessId = prefs.getString(KEY_BUSINESS_ID, null)?.takeIf { it.isNotBlank() } ?: return null
        val permsJson = prefs.getString(KEY_PERMISSIONS_JSON, null)
        val permissions = try {
            if (permsJson.isNullOrBlank()) BusinessPermissions.OPERATOR_DEFAULTS
            else gson.fromJson(permsJson, BusinessPermissions::class.java)
        } catch (_: Exception) {
            BusinessPermissions.OPERATOR_DEFAULTS
        }
        return BusinessSession(
            uid = uid,
            email = prefs.getString(KEY_EMAIL, "").orEmpty(),
            fullName = prefs.getString(KEY_FULL_NAME, "").orEmpty(),
            emailVerified = prefs.getBoolean(KEY_EMAIL_VERIFIED, false),
            businessId = businessId,
            businessName = prefs.getString(KEY_BUSINESS_NAME, "Workspace").orEmpty(),
            ownerUid = prefs.getString(KEY_OWNER_UID, "").orEmpty(),
            role = BusinessRole.fromString(prefs.getString(KEY_ROLE, null)),
            permissions = permissions,
            active = prefs.getBoolean(KEY_MEMBER_ACTIVE, true)
        )
    }

    fun clearSession() {
        val remember = isRememberMeEnabled()
        prefs.edit().clear().putBoolean(KEY_REMEMBER_ME, remember).apply()
    }

    companion object {
        const val PREFS_NAME = "wapp_session"
        const val OFFLINE_SESSION_VALIDITY_MILLIS = 30L * 24L * 60L * 60L * 1000L
        private const val KEY_UID = "uid"
        private const val KEY_EMAIL = "email"
        private const val KEY_FULL_NAME = "full_name"
        private const val KEY_EMAIL_VERIFIED = "email_verified"
        private const val KEY_BUSINESS_ID = "business_id"
        private const val KEY_BUSINESS_NAME = "business_name"
        private const val KEY_OWNER_UID = "owner_uid"
        private const val KEY_ROLE = "role"
        private const val KEY_PERMISSIONS_JSON = "permissions_json"
        private const val KEY_MEMBER_ACTIVE = "member_active"
        private const val KEY_REMEMBER_ME = "remember_me"
        private const val KEY_LAST_LOGIN_AT = "last_login_at"
    }
}
