package com.example.vanish

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

object HiddenRecentsStorage {
    private const val PREFS_NAME = "VanishHiddenRecents"
    private const val HIDDEN_RECENTS_KEY = "hidden_recents"

    private val gson = Gson()
    private val stringSetType = object : TypeToken<MutableSet<String>>() {}.type

    // THE FIX: Use a lazy delegate to safely get the initialized singleton instance.
    private val cryptoManager: CryptoManager by lazy { CryptoManager.getInstance() }

    fun getHiddenRecents(context: Context): MutableSet<String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val encryptedJson = prefs.getString(HIDDEN_RECENTS_KEY, null)
        return if (encryptedJson != null) {
            try {
                val json = cryptoManager.decrypt(encryptedJson)
                if (json.isNotEmpty()) {
                    gson.fromJson(json, stringSetType) ?: mutableSetOf()
                } else {
                    mutableSetOf()
                }
            } catch (e: Exception) {
                // If decryption fails (e.g., after an app reinstall with new keys),
                // treat it as no data existing.
                mutableSetOf()
            }
        } else {
            mutableSetOf()
        }
    }

    fun saveHiddenRecents(context: Context, hiddenRecents: Set<String>) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        val json = gson.toJson(hiddenRecents)
        val encryptedJson = cryptoManager.encrypt(json)
        editor.putString(HIDDEN_RECENTS_KEY, encryptedJson)
        editor.apply()
    }
}
