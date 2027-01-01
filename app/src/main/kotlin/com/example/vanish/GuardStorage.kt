package com.example.vanish

import android.content.Context
import android.util.Log

/** Keeps what [GuardWatch] learned: ten encrypted numbers that never leave the phone. */
object GuardStorage {
    private const val PREFS = "vanish_guard"
    private const val KEY = "habits"

    fun load(context: Context): String? = try {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            ?.let { CryptoManager.getInstance().decrypt(it) }
    } catch (e: Exception) {
        Log.w("GuardStorage", "Habits unreadable, learning again: ${e.javaClass.simpleName}")
        null
    }

    fun save(context: Context, habits: String) {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY, CryptoManager.getInstance().encrypt(habits)).apply()
        } catch (e: Exception) {
            Log.w("GuardStorage", "Habits not saved: ${e.javaClass.simpleName}")
        }
    }
}
