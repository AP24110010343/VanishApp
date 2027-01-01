package com.example.vanish

import android.content.Context
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

object SecurityUtils {

    private const val LEGACY_ITERATIONS = 10_000
    private const val HARDENED_ITERATIONS = 310_000
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_PREFS_SECURE = "vanish_security_salts_secure"
    private const val SALT_PREFS_LEGACY = "vanish_security_salts"
    private const val ID_SALT_KEY = "id_salt"

    /**
     * Hardened metadata/passkey hashing using PBKDF2-HMAC-SHA256 with 310,000 iterations
     * and a Keystore-encrypted 256-bit persistent salt (migrates legacy salt if present).
     */
    fun hashId(id: String): String {
        val salt = getPersistentSalt()
        val chars = id.toCharArray()
        return try {
            val spec = PBEKeySpec(chars, salt, HARDENED_ITERATIONS, KEY_LENGTH_BITS)
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val hash = factory.generateSecret(spec).encoded
            spec.clearPassword()
            hash.joinToString("") { "%02x".format(it) }.take(32)
        } finally {
            chars.fill('\u0000')
        }
    }

    /**
     * Constant-time string comparison to prevent timing side-channel attacks on passkeys.
     */
    fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
    }

    /**
     * Verifies a candidate passkey against either a hardened hash (32 hex chars) or
     * a legacy 10k-iteration hash (16 hex chars) for smooth backward compatibility.
     */
    fun verifyPasskey(candidate: String, storedHash: String): Boolean {
        if (storedHash.length == 32) {
            return constantTimeEquals(hashId(candidate), storedHash)
        }
        // Legacy fallback verification (16 hex chars)
        val salt = getPersistentSalt()
        val candidateChars = candidate.toCharArray()
        val spec = PBEKeySpec(candidateChars, salt, LEGACY_ITERATIONS, KEY_LENGTH_BITS)
        val legacyHash = try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            factory.generateSecret(spec).encoded
                .joinToString("") { "%02x".format(it) }.take(16)
        } finally {
            spec.clearPassword()
            candidateChars.fill('\u0000')
        }
        return constantTimeEquals(legacyHash, storedHash)
    }

    private fun getPersistentSalt(): ByteArray {
        val context = VanishApp.getContext()
        val securePrefs = try {
            val masterKey = MasterKey.Builder(context, MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                SALT_PREFS_SECURE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            throw SecurityException("Keystore-backed salt storage unavailable", e)
        }

        var saltBase64 = securePrefs.getString(ID_SALT_KEY, null)
        if (saltBase64 == null) {
            // One-time migration from legacy plaintext prefs if present
            val legacyPrefs = context.getSharedPreferences(SALT_PREFS_LEGACY, Context.MODE_PRIVATE)
            saltBase64 = legacyPrefs.getString(ID_SALT_KEY, null)
            if (saltBase64 != null) {
                val committed = securePrefs.edit().putString(ID_SALT_KEY, saltBase64).commit()
                if (!committed) {
                    throw SecurityException("Failed to persist migrated security salt")
                }
                legacyPrefs.edit().remove(ID_SALT_KEY).commit()
            } else {
                val salt = ByteArray(32)
                SecureRandom().nextBytes(salt)
                saltBase64 = Base64.encodeToString(salt, Base64.NO_WRAP)
                salt.fill(0)
                val committed = securePrefs.edit().putString(ID_SALT_KEY, saltBase64).commit()
                if (!committed) {
                    throw SecurityException("Failed to persist new security salt")
                }
            }
        }
        return Base64.decode(saltBase64, Base64.DEFAULT)
    }
}
