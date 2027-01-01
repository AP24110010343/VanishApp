package com.example.vanish

import android.content.Context
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.File
import java.util.UUID

/**
 * Provides a stable per-install device identifier with in-memory caching,
 * synchronized initialization, and fallback storage if the Android Keystore fails.
 */
object DeviceIdManager {

    private const val TAG = "DeviceIdManager"
    private const val PREFS_NAME = "vanish_secure_identity"
    private const val ID_KEY = "user_identity_token"
    private const val FALLBACK_PREFS = "vanish_identity_fallback"

    @Volatile
    private var cachedId: String? = null

    fun getId(context: Context): String {
        cachedId?.let { return it }
        return synchronized(this) {
            cachedId?.let { return it }
            val appContext = context.applicationContext ?: context
            resolveAndPersistId(appContext).also { cachedId = it }
        }
    }

    /**
     * The ID belongs to this install's keys: with a new one, contacts and the relay would no longer know us.
     * So a new ID is created only when there really is none, never because reading it failed.
     */
    private fun resolveAndPersistId(appContext: Context): String {
        val mirror = appContext.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE)
        val hadIdentity = File(appContext.dataDir, "shared_prefs/$PREFS_NAME.xml").exists()
        var failure: Exception? = null
        repeat(3) { attempt ->
            try {
                val prefs = openSecurePrefs(appContext)
                val id = prefs.getString(ID_KEY, null)?.takeIf { it.isNotEmpty() }
                    ?: mirror.getString(ID_KEY, null)?.takeIf { it.isNotEmpty() }
                    ?: generateId()
                if (prefs.getString(ID_KEY, null) != id) prefs.edit().putString(ID_KEY, id).commit()
                // Not a secret (the relay and every contact see it), so a readable copy is safe to keep.
                if (mirror.getString(ID_KEY, null) != id) mirror.edit().putString(ID_KEY, id).commit()
                return id
            } catch (e: Exception) {
                failure = e
                Log.w(TAG, "Identity storage unavailable (attempt ${attempt + 1}): ${e.javaClass.simpleName}")
                Thread.sleep(150L)
            }
        }
        mirror.getString(ID_KEY, null)?.takeIf { it.isNotEmpty() }?.let { return it }
        if (hadIdentity) throw IllegalStateException("Stored identity can't be read", failure)
        return generateId().also { mirror.edit().putString(ID_KEY, it).commit() }
    }

    private fun openSecurePrefs(appContext: Context) = EncryptedSharedPreferences.create(
        appContext,
        PREFS_NAME,
        MasterKey.Builder(appContext).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    private fun generateId(): String = UUID.randomUUID().toString().replace("-", "").take(16)
}
