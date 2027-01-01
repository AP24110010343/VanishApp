package com.example.vanish

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

object MessageStorage {

    private const val PREFS_NAME = "vanish_messages"

    fun saveMessages(context: Context, friendId: String, messages: List<Message>) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val json = Gson().toJson(messages)
        prefs.edit().putString(friendId, json).apply()
    }

    fun getMessages(context: Context, friendId: String): List<Message> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(friendId, null)
        val type = object : TypeToken<List<Message>>() {}.type
        return try {
            if (json != null) {
                Gson().fromJson(json, type)
            } else {
                emptyList()
            }
        } catch (e: Exception) {
            // Data is corrupt or incompatible, delete it and start fresh.
            prefs.edit().remove(friendId).apply()
            emptyList()
        }
    }
}
