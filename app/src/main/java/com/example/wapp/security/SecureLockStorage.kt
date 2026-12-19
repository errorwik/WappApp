package com.example.wapp.security

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface LockStorage {
    fun getStoredPasscode(): PasscodeHasher.HashedPasscode?
    fun savePasscode(hashed: PasscodeHasher.HashedPasscode)
    fun clearPasscode()
    fun isAppLockEnabled(): Boolean
    fun setAppLockEnabled(enabled: Boolean)
    fun isBiometricEnabled(): Boolean
    fun setBiometricEnabled(enabled: Boolean)
    fun getTimeoutMinutes(): Int
    fun setTimeoutMinutes(minutes: Int)
    fun getFailedAttempts(): Int
    fun setFailedAttempts(count: Int)
    fun getLockoutUntilEpochMillis(): Long
    fun setLockoutUntilEpochMillis(epochMillis: Long)
    fun clearLockoutState()
}

/**
 * Encrypts sensitive lock metadata (PBKDF2 salt + hash) using an AndroidKeyStore AES-256-GCM key.
 */
class SecureLockStorage(context: Context) : LockStorage {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun getStoredPasscode(): PasscodeHasher.HashedPasscode? {
        val encoded = prefs.getString(KEY_PASSCODE_BLOB, null) ?: return null
        val decrypted = decryptString(encoded) ?: return null
        val parts = decrypted.split("|")
        if (parts.size != 3) return null
        val iterations = parts[2].toIntOrNull() ?: return null
        return PasscodeHasher.HashedPasscode(
            saltBase64 = parts[0],
            hashBase64 = parts[1],
            iterations = iterations
        )
    }

    override fun savePasscode(hashed: PasscodeHasher.HashedPasscode) {
        val blob = "${hashed.saltBase64}|${hashed.hashBase64}|${hashed.iterations}"
        val encrypted = encryptString(blob)
        prefs.edit().putString(KEY_PASSCODE_BLOB, encrypted).apply()
    }

    override fun clearPasscode() {
        prefs.edit()
            .remove(KEY_PASSCODE_BLOB)
            .remove(KEY_FAILED_ATTEMPTS)
            .remove(KEY_LOCKOUT_UNTIL_MS)
            .putBoolean(KEY_LOCK_ENABLED, false)
            .putBoolean(KEY_BIOMETRIC_ENABLED, false)
            .apply()
    }

    override fun isAppLockEnabled(): Boolean {
        return prefs.getBoolean(KEY_LOCK_ENABLED, false) && getStoredPasscode() != null
    }

    override fun setAppLockEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_LOCK_ENABLED, enabled).apply()
    }

    override fun isBiometricEnabled(): Boolean = prefs.getBoolean(KEY_BIOMETRIC_ENABLED, false)

    override fun setBiometricEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BIOMETRIC_ENABLED, enabled).apply()
    }

    override fun getTimeoutMinutes(): Int = prefs.getInt(KEY_TIMEOUT_MINUTES, DEFAULT_TIMEOUT_MINUTES)

    override fun setTimeoutMinutes(minutes: Int) {
        prefs.edit().putInt(KEY_TIMEOUT_MINUTES, minutes.coerceIn(1, 60)).apply()
    }

    override fun getFailedAttempts(): Int = prefs.getInt(KEY_FAILED_ATTEMPTS, 0).coerceAtLeast(0)

    override fun setFailedAttempts(count: Int) {
        prefs.edit().putInt(KEY_FAILED_ATTEMPTS, count.coerceAtLeast(0)).apply()
    }

    override fun getLockoutUntilEpochMillis(): Long = prefs.getLong(KEY_LOCKOUT_UNTIL_MS, 0L).coerceAtLeast(0L)

    override fun setLockoutUntilEpochMillis(epochMillis: Long) {
        prefs.edit().putLong(KEY_LOCKOUT_UNTIL_MS, epochMillis.coerceAtLeast(0L)).apply()
    }

    override fun clearLockoutState() {
        prefs.edit()
            .remove(KEY_FAILED_ATTEMPTS)
            .remove(KEY_LOCKOUT_UNTIL_MS)
            .apply()
    }

    private fun isRobolectricHost(): Boolean {
        return Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
    }

    private fun getOrCreateAesKey(): SecretKey? {
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing

            val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGen.init(spec)
            keyGen.generateKey()
        } catch (_: Exception) {
            null
        }
    }

    private fun encryptString(plain: String): String {
        val key = getOrCreateAesKey()
        if (key == null) {
            if (isRobolectricHost()) {
                return "PLAIN:" + Base64.getEncoder().encodeToString(plain.toByteArray(Charsets.UTF_8))
            }
            throw IllegalStateException("Secure hardware keystore is unavailable on this device")
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.getEncoder().encodeToString(iv)
        val dataB64 = Base64.getEncoder().encodeToString(cipherBytes)
        return "GCM:$ivB64:$dataB64"
    }

    private fun decryptString(blob: String): String? {
        return try {
            if (blob.startsWith("PLAIN:")) {
                if (!isRobolectricHost()) return null
                val raw = Base64.getDecoder().decode(blob.removePrefix("PLAIN:"))
                return String(raw, Charsets.UTF_8)
            }
            if (!blob.startsWith("GCM:")) return null
            val parts = blob.removePrefix("GCM:").split(":")
            if (parts.size != 2) return null
            val key = getOrCreateAesKey() ?: return null
            val iv = Base64.getDecoder().decode(parts[0])
            val cipherBytes = Base64.getDecoder().decode(parts[1])
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val PREFS_NAME = "wapp_lock_secure"
        const val DEFAULT_TIMEOUT_MINUTES = 5
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "wapp_applock_aes_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_PASSCODE_BLOB = "passcode_blob"
        private const val KEY_LOCK_ENABLED = "lock_enabled"
        private const val KEY_BIOMETRIC_ENABLED = "biometric_enabled"
        private const val KEY_TIMEOUT_MINUTES = "timeout_minutes"
        private const val KEY_FAILED_ATTEMPTS = "failed_attempts"
        private const val KEY_LOCKOUT_UNTIL_MS = "lockout_until_ms"
    }
}
