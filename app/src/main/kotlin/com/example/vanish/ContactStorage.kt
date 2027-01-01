package com.example.vanish

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.example.vanish.engine.QuantumSafeInvite
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

object ContactStorage {
    private const val TAG = "ContactStorage"
    private const val PREFS_NAME = "vanish_secure_contacts"
    private const val CONTACTS_KEY = "contacts"

    @Volatile
    private var cachedPrefs: SharedPreferences? = null
    private val prefsLock = Any()
    private val mutex = Mutex()

    private val _changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Emits after every stored change, so lists refresh no matter who made it. */
    val changes: SharedFlow<Unit> = _changes.asSharedFlow()

    private val gson = Gson()
    private val contactsListType = object : TypeToken<List<Contact>>() {}.type

    private fun getSecurePrefs(context: Context): SharedPreferences {
        cachedPrefs?.let { return it }
        return synchronized(prefsLock) {
            cachedPrefs?.let { return it }
            val appContext = context.applicationContext ?: context
            val masterKey = MasterKey.Builder(appContext, MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            ).also { cachedPrefs = it }
        }
    }

    private fun readContacts(context: Context): List<Contact> {
        val json = getSecurePrefs(context).getString(CONTACTS_KEY, null) ?: return emptyList()
        return try {
            gson.fromJson<List<Contact>>(json, contactsListType) ?: emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to deserialize contacts", e)
            emptyList()
        }
    }

    private fun saveContacts(context: Context, contacts: List<Contact>) {
        val json = gson.toJson(contacts)
        getSecurePrefs(context).edit().putString(CONTACTS_KEY, json).apply()
        _changes.tryEmit(Unit)
    }

    suspend fun getContacts(context: Context): List<Contact> = mutex.withLock {
        withContext(Dispatchers.IO) { readContacts(context) }
    }

    /** Adds a contact after pairing, or refreshes the existing one without undoing a name the user chose. */
    suspend fun savePairedContact(context: Context, id: String, name: String, publicKey: String?) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val name = QuantumSafeInvite.sanitizeDisplayName(name)
            val contacts = readContacts(context).toMutableList()
            val index = contacts.indexOfFirst { it.id == id }
            val now = System.currentTimeMillis()
            if (index == -1) {
                contacts.add(0, Contact(
                    name = name.ifBlank { "New Contact" },
                    id = id,
                    symbolId = (1..6).random(),
                    publicKey = publicKey,
                    lastInteractionTime = now
                ))
            } else {
                val existing = contacts[index]
                contacts[index] = existing.copy(
                    name = if (existing.isRenamedByUser || name.isBlank()) existing.name else name,
                    isUnknown = false,
                    publicKey = publicKey ?: existing.publicKey,
                    lastInteractionTime = now
                )
            }
            saveContacts(context, contacts)
        }
    }

    suspend fun addContact(context: Context, contact: Contact) = mutex.withLock {
        val contacts = readContacts(context).toMutableList()
        if (contacts.none { it.id == contact.id }) {
            contacts.add(0, contact.copy(lastInteractionTime = System.currentTimeMillis()))
            saveContacts(context, contacts)
        }
    }

    suspend fun updateInteraction(context: Context, contactId: String) = mutex.withLock {
        val contacts = readContacts(context).toMutableList()
        val index = contacts.indexOfFirst { it.id == contactId }
        if (index != -1) {
            contacts[index] = contacts[index].copy(lastInteractionTime = System.currentTimeMillis())
            saveContacts(context, contacts)
        }
    }

    suspend fun updateContact(context: Context, oldContact: Contact, newContact: Contact) = mutex.withLock {
        val contacts = readContacts(context).toMutableList()
        val index = contacts.indexOfFirst { it.id == oldContact.id }
        if (index != -1) {
            contacts[index] = newContact
            saveContacts(context, contacts)
        }
    }

    /**
     * Atomically applies [change] to the latest stored copy of a contact and waits until it is on disk.
     * Only the fields touched by [change] are altered, so concurrent key/name updates are never reverted.
     *
     * @return the stored contact, or null if it does not exist or could not be written.
     */
    suspend fun modifyContact(context: Context, contactId: String, change: (Contact) -> Contact): Contact? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val contacts = readContacts(context).toMutableList()
            val index = contacts.indexOfFirst { it.id == contactId }
            if (index == -1) return@withContext null
            val updated = change(contacts[index])
            if (updated == contacts[index]) return@withContext updated
            contacts[index] = updated
            val written = getSecurePrefs(context).edit()
                .putString(CONTACTS_KEY, gson.toJson(contacts))
                .commit()
            if (written) _changes.tryEmit(Unit)
            if (written) updated else null
        }
    }

    suspend fun updateContactKey(context: Context, friendId: String, newKey: String) = mutex.withLock {
        val contacts = readContacts(context).toMutableList()
        val index = contacts.indexOfFirst { it.id == friendId }
        if (index != -1) {
            contacts[index] = contacts[index].copy(publicKey = newKey)
            saveContacts(context, contacts)
        }
    }

    /**
     * Updates a peer's display name from an encrypted profile-name broadcast ONLY if
     * the local user has not manually renamed this contact. A stranger can't name themselves, or they could
     * pose as someone the user knows.
     */
    suspend fun updateContactNameIfNotRenamed(context: Context, friendId: String, newName: String): Boolean = mutex.withLock {
        val clean = QuantumSafeInvite.sanitizeDisplayName(newName).take(24)
        if (clean.isEmpty()) return@withLock false
        val contacts = readContacts(context).toMutableList()
        val index = contacts.indexOfFirst { it.id == friendId }
        if (index == -1) return@withLock false
        val existing = contacts[index]
        if (existing.isUnknown || existing.isRenamedByUser || existing.name == clean) return@withLock false
        contacts[index] = existing.copy(name = clean)
        saveContacts(context, contacts)
        true
    }

    suspend fun deleteContact(context: Context, contactId: String) = mutex.withLock {
        val contacts = readContacts(context).toMutableList()
        if (contacts.removeAll { it.id == contactId }) {
            saveContacts(context, contacts)
        }
    }

    /** Restores all hidden (`hideEverywhere = true`) contacts without deleting any messages. */
    suspend fun restoreHiddenContacts(context: Context): Int = mutex.withLock {
        val contacts = readContacts(context).toMutableList()
        var restored = 0
        for (i in contacts.indices) {
            if (contacts[i].hideEverywhere) {
                contacts[i] = contacts[i].copy(hideEverywhere = false, passkey = null)
                restored++
            }
        }
        if (restored > 0) {
            saveContacts(context, contacts)
        }
        restored
    }
}
