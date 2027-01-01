package com.example.vanish

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

object CustomizationStorage {
    private const val PREFS_NAME = "vanish_customization"
    private const val KEY_WORDS = "random_words"
    private const val KEY_THEME = "app_theme" // 0: Dark, 1: Light, 2-6: Experimental
    private const val KEY_STEALTH_MODE = "stealth_mode"
    private const val KEY_BIOMETRIC_LOCK = "biometric_lock"
    private const val KEY_CONTACT_BIOMETRICS = "contact_biometrics"
    private const val KEY_NOTIFICATIONS = "notifications_on"
    private const val KEY_FORCE_READ = "force_read"
    private const val KEY_AGENT_NAME = "agent_name"
    private const val KEY_GHOST_MODE = "ghost_mode_enabled"
    private const val KEY_BACKUP_SERVER_URL = "backup_server_url"
    private const val KEY_LAN_ONLY_CALLS = "lan_only_calls"
    private const val KEY_CUSTOM_SOUNDS = "custom_sounds"
    private const val KEY_BATTERY_PROMPT_SHOWN = "battery_prompt_shown"

    private val gson = Gson()
    private val stringListType = object : TypeToken<List<String>>() {}.type

    private val defaultWords = listOf(
        "apple", "banana", "cherry", "date", "elderberry", "fig", "grape", "honeydew",
        "kiwi", "lemon", "mango", "nectarine", "orange", "papaya", "quince", "raspberry",
        "strawberry", "tangerine", "ugli", "vanilla", "watermelon", "xigua", "yuzu", "zucchini"
    )

    fun getRandomWords(context: Context): List<String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(KEY_WORDS, null) ?: return defaultWords
        return try {
            gson.fromJson<List<String>>(json, stringListType)?.filter { it.isNotBlank() }?.ifEmpty { null } ?: defaultWords
        } catch (e: Exception) {
            defaultWords
        }
    }

    fun saveRandomWords(context: Context, words: List<String>) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val json = gson.toJson(words)
        prefs.edit().putString(KEY_WORDS, json).apply()
    }

    fun getTheme(context: Context): Int {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt(KEY_THEME, 0)
    }

    fun saveTheme(context: Context, theme: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putInt(KEY_THEME, theme).apply()
    }

    fun isStealthModeEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_STEALTH_MODE, true)
    }

    fun saveStealthMode(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_STEALTH_MODE, enabled).apply()
    }

    fun isBiometricLockEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_BIOMETRIC_LOCK, false)
    }

    fun saveBiometricLock(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_BIOMETRIC_LOCK, enabled).apply()
    }

    fun isContactBiometricsEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_CONTACT_BIOMETRICS, false)
    }

    fun saveContactBiometrics(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_CONTACT_BIOMETRICS, enabled).apply()
    }

    /** Makes messages hard to read and to photograph. */
    fun isForceReadOn(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_FORCE_READ, false)
    }

    fun saveForceRead(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_FORCE_READ, on).apply()
    }

    /** For the whole app. Each chat also has its own switch. */
    fun areNotificationsOn(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_NOTIFICATIONS, true)
    }

    fun saveNotificationsOn(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_NOTIFICATIONS, on).apply()
    }

    fun getAgentName(context: Context): String? {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_AGENT_NAME, null)
    }

    fun saveAgentName(context: Context, name: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_AGENT_NAME, name).apply()
    }

    fun isGhostModeEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_GHOST_MODE, true)
    }

    fun saveGhostMode(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_GHOST_MODE, enabled).apply()
    }

    fun getBackupServerUrl(context: Context): String? {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_BACKUP_SERVER_URL, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    fun saveBackupServerUrl(context: Context, url: String?) {
        val cleaned = url?.trim()?.takeIf { it.isNotEmpty() }
        val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        if (cleaned == null) {
            editor.remove(KEY_BACKUP_SERVER_URL)
        } else {
            editor.putString(KEY_BACKUP_SERVER_URL, cleaned)
        }
        editor.apply()
    }

    fun isLanOnlyCallModeEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_LAN_ONLY_CALLS, false)
    }

    fun saveLanOnlyCallModeEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_LAN_ONLY_CALLS, enabled).apply()
    }

    fun isCustomSoundsEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_CUSTOM_SOUNDS, true)
    }

    fun saveCustomSoundsEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_CUSTOM_SOUNDS, enabled).apply()
    }

    fun wasBatteryPromptShown(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_BATTERY_PROMPT_SHOWN, false)
    }

    fun markBatteryPromptShown(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_BATTERY_PROMPT_SHOWN, true).apply()
    }

    /** "Restore defaults": keeps the user's name and never weakens the locks. */
    fun resetPreferences(context: Context) {
        val name = getAgentName(context)
        val appLock = isBiometricLockEnabled(context)
        val chatLock = isContactBiometricsEnabled(context)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear()
            .putString(KEY_AGENT_NAME, name)
            .putBoolean(KEY_BIOMETRIC_LOCK, appLock)
            .putBoolean(KEY_CONTACT_BIOMETRICS, chatLock)
            .putBoolean(KEY_BATTERY_PROMPT_SHOWN, true)
            .apply()
    }

    /** Erases everything. Only for the panic wipe. */
    fun reset(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
