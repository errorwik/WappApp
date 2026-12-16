package com.example.wapp.security

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Pure-Kotlin salted PBKDF2-HMAC-SHA256 slow hash helper for the local app unlock passcode.
 * Never logs or persists plaintext passcodes.
 */
object PasscodeHasher {

    private const val ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val ITERATIONS = 120_000
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_BYTES = 16

    data class HashedPasscode(
        val saltBase64: String,
        val hashBase64: String,
        val iterations: Int = ITERATIONS
    )

    fun isValidFormat(passcode: String): Boolean {
        return passcode.length in 4..8 && passcode.all { it.isDigit() }
    }

    fun hash(passcode: String, saltBytes: ByteArray = generateSalt()): HashedPasscode {
        require(isValidFormat(passcode)) { "Passcode must be 4 to 8 digits." }
        val derived = derive(passcode.toCharArray(), saltBytes, ITERATIONS)
        return HashedPasscode(
            saltBase64 = Base64.getEncoder().encodeToString(saltBytes),
            hashBase64 = Base64.getEncoder().encodeToString(derived),
            iterations = ITERATIONS
        )
    }

    fun verify(candidate: String, stored: HashedPasscode): Boolean {
        if (!isValidFormat(candidate)) return false
        return try {
            val salt = Base64.getDecoder().decode(stored.saltBase64)
            val expected = Base64.getDecoder().decode(stored.hashBase64)
            val actual = derive(candidate.toCharArray(), salt, stored.iterations)
            MessageDigest.isEqual(expected, actual)
        } catch (_: Exception) {
            false
        }
    }

    private fun generateSalt(): ByteArray {
        val salt = ByteArray(SALT_BYTES)
        SecureRandom().nextBytes(salt)
        return salt
    }

    private fun derive(chars: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(chars, salt, iterations, KEY_LENGTH_BITS)
        return try {
            SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
