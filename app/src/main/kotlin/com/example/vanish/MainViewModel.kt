package com.example.vanish

import com.example.vanish.engine.VanishEngine
import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retry
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val stored = MutableStateFlow<List<Contact>>(emptyList())

    private val _contacts = MutableStateFlow<List<Contact>>(emptyList())
    val contacts: StateFlow<List<Contact>> = _contacts.asStateFlow()

    private val _currentFilter = MutableStateFlow(ChatFilter.TITLE)

    /** The page that is shown now, always together with its own chats. */
    val shownPage: StateFlow<Pair<ChatFilter, List<Contact>>> =
        combine(stored, _currentFilter) { all, filter -> filter to filter.pick(all) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, ChatFilter.TITLE to emptyList())

    /** The pages the top bar can slide to. */
    val pages: StateFlow<List<ChatFilter>> = stored.map(ChatFilter::pagesFor)
        .stateIn(viewModelScope, SharingStarted.Eagerly, ChatFilter.pagesFor(emptyList()))

    /** Goes up when the page is shown again: timers stand still while the phone sleeps. */
    private val shownTimes = MutableStateFlow(0)

    /** How many new messages each chat has. Chats without any are left out. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val unread: StateFlow<Map<String, Int>> = combine(
        flow { emitAll(AppDatabase.getDatabase(getApplication()).messageDao().observeUnread()) }, stored, shownTimes
    ) { messages, contacts, _ -> messages to contacts }
        .transformLatest { (messages, contacts) ->
            // Counted again only when something changes or the next message vanishes.
            while (true) {
                val now = System.currentTimeMillis()
                val count = UnreadCount.of(messages, contacts, now)
                emit(count.byChat)
                delay(((count.nextChangeMs ?: break) - now).coerceAtLeast(100))
            }
        }
        .retry(5) {
            Log.w("MainViewModel", "Counting new messages failed: ${it.javaClass.simpleName}")
            delay(1000)
            true
        }
        .catch { emit(emptyMap()) }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    init {
        viewModelScope.launch { ContactStorage.changes.collect { refreshData() } }
    }

    private suspend fun refreshData() = withContext(Dispatchers.IO) {
        val allStored = ContactStorage.getContacts(getApplication())
        
        // 1. Navigation Menu: Alphabetical order
        _contacts.value = allStored
            .filter { !it.hideEverywhere }
            .sortedBy { it.name.lowercase() }

        // 2. The main page's lists
        if (_currentFilter.value !in ChatFilter.pagesFor(allStored)) _currentFilter.value = ChatFilter.TITLE
        stored.value = allStored
    }

    fun loadContacts() = viewModelScope.launch { refreshData() }
    fun loadRecentChats() = viewModelScope.launch {
        shownTimes.update { it + 1 }
        refreshData()
    }

    fun updateInteraction(contactId: String) = viewModelScope.launch(Dispatchers.IO) {
        ContactStorage.updateInteraction(getApplication(), contactId)
        refreshData()
    }

    fun setFilter(filter: ChatFilter) {
        _currentFilter.value = filter
    }

    fun addContact(contact: Contact, onComplete: () -> Unit = {}) {
        viewModelScope.launch {
            ContactStorage.addContact(getApplication(), contact)
            refreshData()
            withContext(Dispatchers.Main) { onComplete() }
        }
    }

    fun removeRecentChat(contact: Contact) {
        viewModelScope.launch {
            ContactStorage.modifyContact(getApplication(), contact.id) { it.copy(hideInRecents = true) }
        }
    }

    fun deleteContacts(contactsToDelete: List<Contact>) {
        // App-wide scope: leaving the screen must not leave messages of a deleted contact behind.
        VanishApp.scope.launch {
            val messageDao = AppDatabase.getDatabase(getApplication()).messageDao()
            contactsToDelete.forEach {
                messageDao.deleteMessagesForFriend(it.id)
                ContactStorage.deleteContact(getApplication(), it.id)
                VanishEngine.getInstance(getApplication()).forgetPeer(it.id)
                MessageNotifier.clear(getApplication(), it.id)
            }
        }
    }

    fun pinContactToVital(contact: Contact) {
        viewModelScope.launch {
            ContactStorage.modifyContact(getApplication(), contact.id) { it.movedToVital() }
        }
    }

    fun unpinContactFromVital(contact: Contact) {
        viewModelScope.launch {
            ContactStorage.modifyContact(getApplication(), contact.id) { it.removedFromVital() }
        }
    }
}
