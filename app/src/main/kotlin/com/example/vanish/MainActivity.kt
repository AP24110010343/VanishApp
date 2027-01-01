package com.example.vanish

import com.example.vanish.ui.ScreenShield
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import android.util.Log
import androidx.core.view.doOnLayout
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.asLiveData
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.vanish.engine.QuantumSafeInvite
import com.example.vanish.engine.VanishEngine
import com.example.vanish.lighttouch.LightTouchActivity
import com.example.vanish.ui.AnimationUtils
import com.example.vanish.ui.Motion
import com.example.vanish.ui.SecureKeyboardHelper
import com.example.vanish.ui.VanishSecureEditText
import com.example.vanish.ui.HeaderStackView
import com.example.vanish.ui.VanishSecureKeyboardView
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.*
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var recentChatsAdapter: RecentChatsAdapter
    private val viewModel: MainViewModel by viewModels()
    private lateinit var recentChatsRecyclerView: RecyclerView
    private lateinit var settingsPanel: View
    private lateinit var scrimView: View
    private lateinit var mainContent: View
    private lateinit var contactsAdapter: ContactAdapter
    private lateinit var etContactSearch: EditText
    private lateinit var panelKeyboard: VanishSecureKeyboardView
    /** Hidden contact revealed in the list by its passkey, until the search changes or the panel closes. */
    private var unlockedContact: Contact? = null
    private lateinit var appBarLayout: AppBarLayout
    private lateinit var headerLeftDot: View
    private lateinit var headerRightDot: View
    
    private var isSettingsPanelOpen = false
    private val panelSpring by lazy { AnimationUtils.createSpringAnimation(settingsPanel, DynamicAnimation.TRANSLATION_X, 0f) }
    private var isLowRamDevice = false

    private val lightTouchLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val peerId = result.data?.getStringExtra(LightTouchActivity.EXTRA_PEER_ID).orEmpty()
            val peerName = result.data?.getStringExtra(LightTouchActivity.EXTRA_PEER_NAME).orEmpty().ifBlank { "Friend" }
            val safetyNumber = result.data?.getStringExtra(LightTouchActivity.EXTRA_SAFETY_NUMBER).orEmpty()
            val fourEmojis = result.data?.getStringExtra(LightTouchActivity.EXTRA_FOUR_EMOJIS).orEmpty()
            // LightTouchActivity already saved the contact; this only tells the user.
            if (peerId.isNotBlank()) {
                lifecycleScope.launch {
                    if (isFinishing || isDestroyed) return@launch
                    if (fourEmojis.isNotBlank()) {
                        showVerifyDialog("Connected with $peerName", fourEmojis, safetyNumber)
                    } else {
                        val message = if (safetyNumber.isNotBlank()) {
                            "Connected with $peerName.\n\nSafety Number:\n$safetyNumber"
                        } else {
                            "Connected with $peerName via Light Touch."
                        }
                        SecureKeyboardHelper.show(MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle("Light Touch Verified!")
                            .setMessage(message)
                            .setPositiveButton("Done", null))
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (CustomizationStorage.isStealthModeEnabled(this)) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        }
        
        installSplashScreen()
        shownTheme = com.example.vanish.ui.VanishTheme.apply(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        isLowRamDevice = (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancelAll()

        setupViews()
        startService(Intent(this, IconTogglerService::class.java))
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(Intent(this, SocketService::class.java))
            else startService(Intent(this, SocketService::class.java))
        } catch (_: RuntimeException) {
        }
        
        setupRecyclerViews()
        setupBackPressed()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                VanishEngine.getInstance(this@MainActivity).inviteFinalizedEvents.collect { event ->
                    viewModel.loadContacts()
                    viewModel.loadRecentChats()
                    if (isFinishing || isDestroyed) return@collect
                    val peerName = event.peerDisplayName.ifBlank { "Vanish Contact" }
                    showVerifyDialog("Connected with $peerName", event.fourEmojis, event.safetyNumber)
                }
            }
        }
    }

    private fun applyScrim(show: Boolean) {
        scrimView.animate().cancel()
        if (show) {
            if (scrimView.visibility != View.VISIBLE) scrimView.alpha = 0f
            scrimView.visibility = View.VISIBLE
            scrimView.animate().alpha(0.6f).setDuration(Motion.SHORT).start()
        } else {
            scrimView.animate().alpha(0f).setDuration(Motion.FAST)
                .withEndAction { scrimView.visibility = View.GONE }.start()
        }

        if (show) {
            scrimView.setOnClickListener { closeSettingsPanel() }
            scrimView.setOnTouchListener(null)
        } else {
            scrimView.setOnClickListener(null)
            scrimView.setOnTouchListener(null)
        }
        
        recentChatsRecyclerView.isEnabled = !show
        recentChatsRecyclerView.isNestedScrollingEnabled = !show
    }

    private var shownTheme = 0

    override fun onResume() {
        super.onResume()
        // A new theme was picked in Settings.
        if (CustomizationStorage.getTheme(this) != shownTheme) {
            recreate()
            return
        }
        // May have been changed in Settings since this screen was created.
        if (CustomizationStorage.isStealthModeEnabled(this)) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        showMyName()
        viewModel.loadRecentChats()
        viewModel.loadContacts()
    }

    private fun setupBackPressed() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (panelKeyboard.isOpen) panelKeyboard.hide()
                else if (isSettingsPanelOpen) closeSettingsPanel()
                else if (com.example.vanish.call.CallManager.isCallActive()) moveTaskToBack(true) // the call screen may be right below
                else { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
            }
        })
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupViews() {
        recentChatsRecyclerView = findViewById(R.id.rv_recent_chats)
        settingsPanel = findViewById(R.id.settings_panel)
        scrimView = findViewById(R.id.scrim_view)
        mainContent = findViewById(R.id.main_content)
        headerLeftDot = findViewById(R.id.iv_header_left)
        headerRightDot = findViewById(R.id.iv_header_right)
        appBarLayout = findViewById(R.id.appbar)
        
        settingsPanel.findViewById<View>(R.id.tv_my_name).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        showMyName()

        val rvContacts = settingsPanel.findViewById<RecyclerView>(R.id.rv_contacts)
        rvContacts.layoutManager = LinearLayoutManager(this)
        contactsAdapter = ContactAdapter(mutableListOf(), { count ->
             val actions = settingsPanel.findViewById<LinearLayout>(R.id.selection_actions)
             actions.visibility = if (count > 0) View.VISIBLE else View.GONE
        }) { contact ->
            closeSettingsPanel()
            launchChatActivity(contact)
        }
        rvContacts.adapter = contactsAdapter
        
        setupContactSearch()
        viewModel.contacts.asLiveData().observe(this) { showMatchingContacts() }
        
        settingsPanel.findViewById<Button>(R.id.btn_delete_contacts).setOnClickListener {
            val selected = contactsAdapter.getSelectedContacts()
            if (selected.isNotEmpty()) confirmDeleteContacts(selected)
        }
        
        settingsPanel.findViewById<Button>(R.id.btn_rename_contact).setOnClickListener {
            val selected = contactsAdapter.getSelectedContacts()
            if (selected.size == 1) {
                panelKeyboard.hide()
                showRenameContactDialog(selected.first())
                contactsAdapter.exitSelectionMode()
                unlockedContact = null
                showMatchingContacts()
            }
        }
        
        settingsPanel.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                settingsPanel.viewTreeObserver.removeOnGlobalLayoutListener(this)
                settingsPanel.translationX = -settingsPanel.width.toFloat()
                settingsPanel.visibility = View.VISIBLE
            }
        })

        headerLeftDot.setOnClickListener { toggleSettingsPanel() }
        settingsPanel.findViewById<View>(R.id.btn_add_contact).setOnClickListener { panelKeyboard.hide(); showAddContactDialog() }
        headerRightDot.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }

        val serverMonitorGraph = findViewById<com.example.vanish.ui.ServerMonitorGraphView>(R.id.view_server_monitor)
        serverMonitorGraph?.setOnClickListener {
            if (SocketHandler.isAuthenticated()) {
                serverMonitorGraph.recordActivityPulse(0.95f)
            }
            showRelayMonitorDialog()
        }
    }

    private fun confirmDeleteContacts(selected: List<Contact>) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_delete_contacts, null)
        view.findViewById<TextView>(R.id.tv_delete_message).text =
            if (selected.size == 1) "Delete ${selected.first().name} and all messages in this chat?"
            else "Delete ${selected.size} contacts and all their messages?"
        val dialog = MaterialAlertDialogBuilder(this).setView(view).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        view.findViewById<Button>(R.id.btn_cancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<Button>(R.id.btn_delete).setOnClickListener {
            viewModel.deleteContacts(selected)
            contactsAdapter.exitSelectionMode()
            unlockedContact = null
            showMatchingContacts()
            dialog.dismiss()
        }
        SecureKeyboardHelper.applyScreenshotBlock(dialog).show()
    }

    private fun showRelayMonitorDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_relay_monitor, null)
        val mode = view.findViewById<TextView>(R.id.tv_relay_mode)
        val calls = view.findViewById<TextView>(R.id.tv_relay_calls)
        val endpoint = view.findViewById<TextView>(R.id.tv_relay_endpoint)
        val errorText = view.findViewById<TextView>(R.id.tv_relay_error)

        val isAuth = SocketHandler.isAuthenticated()
        mode.text = if (CustomizationStorage.isGhostModeEnabled(this)) "Ghost" else "Wake (FCM)"
        calls.text = if (CustomizationStorage.isLanOnlyCallModeEnabled(this)) "LAN" else "P2P"
        val realUrl = VanishEngine.getInstance(this).getServerUrl(SocketHandler.DEFAULT_SERVER_URL)
        val maskedUrl = "••••••••••••••••••••••••••••"
        var urlRevealed = false
        endpoint.text = maskedUrl
        endpoint.setTextIsSelectable(false)
        endpoint.setOnClickListener {
            urlRevealed = !urlRevealed
            endpoint.text = if (urlRevealed) realUrl else maskedUrl
            endpoint.setTextIsSelectable(urlRevealed)
        }

        val lastErr = SocketHandler.getLastAuthError()
        if (!lastErr.isNullOrBlank() && !isAuth) {
            errorText.text = lastErr
            errorText.visibility = View.VISIBLE
        } else {
            errorText.visibility = View.GONE
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(view)
            .create()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))

        view.findViewById<View>(R.id.btn_relay_change).setOnClickListener {
            dialog.dismiss()
            showRelayUrlDialog()
        }
        view.findViewById<View>(R.id.btn_relay_done).setOnClickListener {
            dialog.dismiss()
        }
        SecureKeyboardHelper.applyScreenshotBlock(dialog).show()
        val narrowWidthPx = (292 * resources.displayMetrics.density).toInt()
        dialog.window?.setLayout(narrowWidthPx, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun wrapWithSecureKeyboard(
        contentView: View,
        fields: List<EditText>,
        scrollableContent: Boolean = false,
        startVisible: Boolean = false
    ): Pair<LinearLayout, VanishSecureKeyboardView> {
        val keyboard = VanishSecureKeyboardView(this).apply {
            visibility = if (startVisible) View.VISIBLE else View.GONE
        }
        val contentLp = if (scrollableContent) {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        } else {
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            SecureKeyboardHelper.insetDialogContent(this@MainActivity, contentLp)
            addView(contentView, contentLp)
            addView(
                keyboard,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        fun hideSystemIme(v: View) {
            imm?.hideSoftInputFromWindow(v.windowToken, 0)
        }
        fields.forEach { field ->
            field.showSoftInputOnFocus = false
            field.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) {
                    hideSystemIme(v)
                    keyboard.attachTo(field)
                    keyboard.show()
                }
            }
            field.setOnClickListener { v ->
                hideSystemIme(v)
                keyboard.attachTo(field)
                keyboard.show()
            }
        }
        return wrapper to keyboard
    }

    private fun showHiddenChatUnlockDialog() {
        val density = resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padV = (20 * density).toInt()

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV / 2)
            setBackgroundResource(R.drawable.bg_dialog_frosted)
        }

        val title = TextView(this).apply {
            text = "Hidden Chat"
            setTextColor(Color.WHITE)
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, 0, 0, (16 * density).toInt())
        }

        val input = VanishSecureEditText(this).apply {
            hint = "Enter passkey"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            maxLines = 1
            isSingleLine = true
            setBackgroundResource(R.drawable.bg_edit_text_black)
            setTextColor(Color.WHITE)
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.vanish_light_gray))
            textSize = 15f
            setPadding((16 * density).toInt(), 0, (16 * density).toInt(), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (44 * density).toInt()
            )
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (18 * density).toInt()
            }
        }

        val btnCancel = Button(this).apply {
            text = "Cancel"
            isAllCaps = false
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.vanish_light_gray))
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(0, (42 * density).toInt(), 1f).apply {
                marginEnd = (8 * density).toInt()
            }
        }

        val btnUnlock = Button(this).apply {
            text = "Unlock"
            isAllCaps = false
            setTextColor(Color.BLACK)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = 12f * density
            }
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, (42 * density).toInt(), 1f)
        }

        btnRow.addView(btnCancel)
        btnRow.addView(btnUnlock)
        content.addView(title)
        content.addView(input)
        content.addView(btnRow)

        val (wrappedView, keyboard) = wrapWithSecureKeyboard(
            contentView = content,
            fields = listOf(input),
            scrollableContent = false,
            startVisible = true
        )
        keyboard.attachTo(input)

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(wrappedView)
            .setBackgroundInsetStart(0).setBackgroundInsetEnd(0).setBackgroundInsetTop(0).setBackgroundInsetBottom(0)
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnUnlock.setOnClickListener {
            val entered = input.text?.toString().orEmpty()
            if (entered.isEmpty()) {
                Toast.makeText(this, "No matching hidden chat", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            btnUnlock.isEnabled = false
            lifecycleScope.launch {
                val matched = withContext(Dispatchers.IO) {
                    ContactStorage.getContacts(this@MainActivity).firstOrNull { contact ->
                        val stored = contact.passkey
                        contact.hideEverywhere && !stored.isNullOrBlank() && (
                            SecurityUtils.verifyPasskey(entered, stored) ||
                                SecurityUtils.hashId(entered) == stored
                            )
                    }
                }
                if (isFinishing || isDestroyed) return@launch
                btnUnlock.isEnabled = true
                if (matched != null) {
                    dialog.dismiss()
                    launchChatActivity(matched)
                } else {
                    Toast.makeText(this@MainActivity, "No matching hidden chat", Toast.LENGTH_SHORT).show()
                }
            }
        }

        SecureKeyboardHelper.showDocked(dialog)
        input.requestFocus()
    }

    private fun showRenameContactDialog(contact: Contact) {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_rename_contact, null)
        val etName = dialogView.findViewById<VanishSecureEditText>(R.id.et_contact_name)
        etName.setText(contact.name)
        etName.setSelection(contact.name.length)

        val (wrappedView, keyboard) = wrapWithSecureKeyboard(
            contentView = dialogView,
            fields = listOf(etName),
            scrollableContent = false,
            startVisible = true
        )
        keyboard.attachTo(etName)

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(wrappedView)
            .setBackgroundInsetStart(0).setBackgroundInsetEnd(0).setBackgroundInsetTop(0).setBackgroundInsetBottom(0)
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)

        dialogView.findViewById<Button>(R.id.btn_cancel).setOnClickListener { dialog.dismiss() }
        dialogView.findViewById<Button>(R.id.btn_rename).setOnClickListener {
            val newName = etName.text.toString().trim()
            if (newName.isNotEmpty()) {
                VanishApp.scope.launch {
                    ContactStorage.modifyContact(applicationContext, contact.id) {
                        it.copy(name = newName, isRenamedByUser = true)
                    }
                }
            }
            dialog.dismiss()
        }

        SecureKeyboardHelper.showDocked(dialog)
        etName.requestFocus()
    }

    private fun showMyName() {
        val name = CustomizationStorage.getAgentName(this)?.trim().orEmpty()
        settingsPanel.findViewById<TextView>(R.id.tv_my_name).text = name.ifEmpty { "Set your name" }
    }

    private fun setupContactSearch() {
        etContactSearch = settingsPanel.findViewById(R.id.et_search_contacts)
        panelKeyboard = findViewById(R.id.panel_secure_keyboard)
        etContactSearch.showSoftInputOnFocus = false

        val panelBottomPadding = settingsPanel.paddingBottom
        fun openKeyboard() {
            if (!isSettingsPanelOpen) return
            SecureKeyboardHelper.hideSystemIme(this, etContactSearch)
            panelKeyboard.attachTo(etContactSearch, onHide = {
                settingsPanel.updatePadding(bottom = panelBottomPadding)
            })
            panelKeyboard.show()
            // Shrink the panel so results stay visible above the keyboard.
            panelKeyboard.doOnLayout {
                panelKeyboard.post {
                    if (panelKeyboard.isOpen) {
                        settingsPanel.updatePadding(bottom = panelBottomPadding + panelKeyboard.fullHeight)
                    }
                }
            }
        }
        etContactSearch.setOnClickListener { openKeyboard() }
        etContactSearch.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) openKeyboard() else panelKeyboard.hide()
        }
        etContactSearch.doAfterTextChanged { text ->
            val raw = text?.toString().orEmpty()
            if (raw.contains('\n')) {
                // Enter: tidy the text (which re-runs the search), then also try it as a hidden-chat passkey.
                val query = raw.replace("\n", "").trim()
                etContactSearch.setText(query)
                etContactSearch.setSelection(query.length)
                panelKeyboard.hide()
                if (query.isNotEmpty()) revealHiddenContact(query)
            } else {
                unlockedContact = null
                showMatchingContacts()
            }
        }
    }

    /** Lists the contacts matching the search. A chat only ever opens when its contact is tapped. */
    private fun showMatchingContacts() {
        val query = etContactSearch.text.toString().trim()
        val matches = unlockedContact?.let { listOf(it) }
            ?: viewModel.contacts.value.filter { it.name.contains(query, ignoreCase = true) }
        contactsAdapter.updateData(matches)
    }

    /** If [passkey] unlocks a hidden chat, lists that contact without opening it. */
    private fun revealHiddenContact(passkey: String) {
        lifecycleScope.launch {
            val match = withContext(Dispatchers.IO) {
                try {
                    val hash = SecurityUtils.hashId(passkey)
                    ContactStorage.getContacts(this@MainActivity).firstOrNull { c ->
                        val stored = c.passkey
                        c.hideEverywhere && !stored.isNullOrEmpty() && (
                            SecurityUtils.constantTimeEquals(hash, stored) ||
                                // Older, shorter hashes need their own check
                                (stored.length != hash.length && SecurityUtils.verifyPasskey(passkey, stored))
                            )
                    }
                } catch (e: Exception) {
                    Log.e("Vanish_Search", "Passkey check failed: ${e.javaClass.simpleName}")
                    null
                }
            }
            // The search moved on, or the panel closed, while the passkey was being checked.
            if (!isSettingsPanelOpen || etContactSearch.text.toString() != passkey) return@launch
            if (match != null) {
                etContactSearch.setText("") // don't leave the passkey on screen
                unlockedContact = match
                showMatchingContacts()
            } else if (contactsAdapter.itemCount == 0) {
                Toast.makeText(this@MainActivity, "No contact found", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun toggleSettingsPanel() { if (isSettingsPanelOpen) closeSettingsPanel() else openSettingsPanel() }
    private fun openSettingsPanel() { animateSettingsPanel(0f); isSettingsPanelOpen = true; applyScrim(true) }
    private fun closeSettingsPanel() {
        panelKeyboard.hide()
        contactsAdapter.exitSelectionMode()
        etContactSearch.setText("") // also hides an unlocked contact again
        animateSettingsPanel(-settingsPanel.width.toFloat())
        isSettingsPanelOpen = false
        applyScrim(false)
    }

    private fun animateSettingsPanel(targetX: Float) {
        // Retargets a running animation, so quick open/close taps stay smooth and are never ignored.
        panelSpring.animateToFinalPosition(targetX)
    }

    private fun setupRecyclerViews() {
        recentChatsRecyclerView.layoutManager = LinearLayoutManager(this)
        recentChatsAdapter = RecentChatsAdapter(mutableListOf(), { c, _ -> launchChatActivity(c) }, { c, _ -> showRecentChatContextMenu(c) })
        recentChatsRecyclerView.adapter = recentChatsAdapter
        val btnEmptyAdd = findViewById<View>(R.id.btn_empty_add_contact)
        btnEmptyAdd?.setOnClickListener { showAddContactDialog() }
        if (btnEmptyAdd != null) AnimationUtils.applyIosScaleEffect(btnEmptyAdd)
        val vitalHint = findViewById<View>(R.id.tv_vital_hint)
        val headerStack = findViewById<HeaderStackView>(R.id.header_stack)
        headerStack.onPageChanged = {
            viewModel.setFilter(it)
            recentChatsRecyclerView.scrollToPosition(0)
        }
        Typing.friends.asLiveData().observe(this) { recentChatsAdapter.setTyping(it) }
        viewModel.unread.asLiveData().observe(this) { recentChatsAdapter.setUnread(it) }
        viewModel.pages.asLiveData().observe(this) { headerStack.setPages(it) }
        viewModel.shownPage.asLiveData().observe(this) { (filter, chats) ->
            headerStack.showPage(filter)
            recentChatsAdapter.updateData(chats)
            btnEmptyAdd?.visibility = if (chats.isEmpty() && filter == ChatFilter.TITLE) View.VISIBLE else View.GONE
            vitalHint.visibility = if (chats.isEmpty() && filter != ChatFilter.TITLE) View.VISIBLE else View.GONE
        }
    }

    private fun showRecentChatContextMenu(contact: Contact) {
        val option = if (contact.isPinned) "Remove from Vital" else "Move to Vital"
        val engine = VanishEngine.getInstance(this)
        val safetyNumber = engine.getSafetyNumber(contact.id)
        val options = if (safetyNumber == null) arrayOf(option) else arrayOf(option, "Verify")
        val dialog = MaterialAlertDialogBuilder(this).setItems(options) { _, which ->
            when {
                which == 1 -> showVerifyDialog(contact.name, engine.getFourEmojis(contact.id).orEmpty(), safetyNumber.orEmpty())
                contact.isPinned -> viewModel.unpinContactFromVital(contact)
                else -> viewModel.pinContactToVital(contact)
            }
        }.create()
        SecureKeyboardHelper.applyScreenshotBlock(dialog).show()
    }

    private fun showAddContactDialog() {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_add_contact, null)

        // Tabs
        val slideBackground = dialogView.findViewById<View>(R.id.v_slide_background)
        val btnModeLongDistance = dialogView.findViewById<TextView>(R.id.btn_mode_long_distance)
        val btnModeSecret = dialogView.findViewById<TextView>(R.id.btn_mode_secret)
        val longDistanceSection = dialogView.findViewById<LinearLayout>(R.id.ll_long_distance_section)
        val secretSection = dialogView.findViewById<LinearLayout>(R.id.ll_secret_section)

        // Long Distance controls
        val btnLdShowCreate = dialogView.findViewById<TextView>(R.id.btn_ld_show_create)
        val btnLdShowAccept = dialogView.findViewById<TextView>(R.id.btn_ld_show_accept)
        val llLdCreateSection = dialogView.findViewById<LinearLayout>(R.id.ll_ld_create_section)
        val llLdAcceptSection = dialogView.findViewById<LinearLayout>(R.id.ll_ld_accept_section)
        val etMyDisplayName = dialogView.findViewById<VanishSecureEditText>(R.id.et_my_display_name)
        val btnExpiry10m = dialogView.findViewById<TextView>(R.id.btn_expiry_10m)
        val btnExpiry1h = dialogView.findViewById<TextView>(R.id.btn_expiry_1h)
        val btnExpiry24h = dialogView.findViewById<TextView>(R.id.btn_expiry_24h)
        val etInvitePin = dialogView.findViewById<VanishSecureEditText>(R.id.et_invite_pin)
        val btnCreateInvite = dialogView.findViewById<Button>(R.id.btn_create_invite)
        val tvGeneratedInvite = dialogView.findViewById<TextView>(R.id.tv_generated_invite)
        val btnCopyInvite = dialogView.findViewById<Button>(R.id.btn_copy_invite)
        val etAcceptInvite = dialogView.findViewById<VanishSecureEditText>(R.id.et_accept_invite)
        val btnPasteInvite = dialogView.findViewById<Button>(R.id.btn_paste_invite)
        val btnAcceptInvite = dialogView.findViewById<Button>(R.id.btn_accept_invite)
        val tvInviteStatus = dialogView.findViewById<TextView>(R.id.tv_invite_status)
        val btnRelayUrl = dialogView.findViewById<Button>(R.id.btn_relay_url)

        // Secret (Light Touch) controls
        val btnStartLightTouch = dialogView.findViewById<Button>(R.id.btn_start_light_touch)
        val btnCancel = dialogView.findViewById<Button>(R.id.btn_cancel)

        // Prefill local private nickname
        CustomizationStorage.getAgentName(this)?.takeIf { it.isNotBlank() }?.let {
            etMyDisplayName.setText(it)
        }

        val (wrappedView, secureKeyboard) = wrapWithSecureKeyboard(
            contentView = dialogView,
            fields = listOf(etMyDisplayName, etInvitePin, etAcceptInvite),
            scrollableContent = true,
            startVisible = false
        )

        val dialog = MaterialAlertDialogBuilder(this).setView(wrappedView)
            .setBackgroundInsetStart(0).setBackgroundInsetEnd(0).setBackgroundInsetTop(0).setBackgroundInsetBottom(0)
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)

        val lightGrayColor = ContextCompat.getColor(this, R.color.vanish_light_gray)
        val errorRedColor = ContextCompat.getColor(this, R.color.vanish_error_red)

        fun showStatus(message: String, isError: Boolean = false) {
            tvInviteStatus.visibility = View.VISIBLE
            tvInviteStatus.text = message
            tvInviteStatus.setTextColor(if (isError) errorRedColor else lightGrayColor)
        }

        // Sliding 2-tab pill
        dialogView.post {
            val width = btnModeLongDistance.width
            if (width > 0) {
                val layoutParams = slideBackground.layoutParams
                layoutParams.width = width
                slideBackground.layoutParams = layoutParams
                slideBackground.translationX = btnModeLongDistance.x
            }
        }

        fun switchMode(toSecret: Boolean) {
            longDistanceSection.visibility = if (toSecret) View.GONE else View.VISIBLE
            secretSection.visibility = if (toSecret) View.VISIBLE else View.GONE
            if (toSecret) secureKeyboard.hide()
            btnModeLongDistance.setTextColor(if (toSecret) lightGrayColor else Color.WHITE)
            btnModeSecret.setTextColor(if (toSecret) Color.WHITE else lightGrayColor)
            val targetX = if (toSecret) btnModeSecret.x else btnModeLongDistance.x
            slideBackground.animate().translationX(targetX).setDuration(Motion.MEDIUM).start()
        }

        btnModeLongDistance.setOnClickListener { switchMode(false) }
        btnModeSecret.setOnClickListener { switchMode(true) }

        fun showLongDistanceChoice(showCreate: Boolean) {
            val activeBtn = if (showCreate) btnLdShowCreate else btnLdShowAccept
            val inactiveBtn = if (showCreate) btnLdShowAccept else btnLdShowCreate
            val targetSection = if (showCreate) llLdCreateSection else llLdAcceptSection
            val hiddenSection = if (showCreate) llLdAcceptSection else llLdCreateSection

            activeBtn.setBackgroundResource(R.drawable.bg_segmented_item_selected)
            activeBtn.setTextColor(Color.WHITE)
            inactiveBtn.setBackgroundResource(R.drawable.bg_segmented_container)
            inactiveBtn.setTextColor(lightGrayColor)

            hiddenSection.animate().cancel()
            hiddenSection.visibility = View.GONE

            if (targetSection.visibility != View.VISIBLE) {
                targetSection.alpha = 0f
                targetSection.scaleX = 0.96f
                targetSection.scaleY = 0.96f
                targetSection.visibility = View.VISIBLE
                targetSection.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(Motion.MEDIUM)
                    .start()
            }
        }

        btnLdShowCreate.setOnClickListener { showLongDistanceChoice(true) }
        btnLdShowAccept.setOnClickListener { showLongDistanceChoice(false) }

        // Selectable expiry pills (default 1 hr)
        var selectedExpiryMs = QuantumSafeInvite.EXPIRY_1_HOUR_MS
        var selectedExpiryLabel = "1 hr"
        val expiryButtons = listOf(btnExpiry10m, btnExpiry1h, btnExpiry24h)

        fun selectExpiry(selected: TextView, expiryMs: Long, label: String) {
            selectedExpiryMs = expiryMs
            selectedExpiryLabel = label
            expiryButtons.forEach { pill ->
                val isSelected = pill === selected
                if (isSelected) {
                    pill.setBackgroundResource(R.drawable.bg_segmented_item_selected)
                    pill.setTextColor(Color.WHITE)
                } else {
                    pill.setBackgroundColor(Color.TRANSPARENT)
                    pill.setTextColor(lightGrayColor)
                }
            }
        }

        btnExpiry10m.setOnClickListener {
            selectExpiry(btnExpiry10m, QuantumSafeInvite.EXPIRY_10_MIN_MS, "10 min")
        }
        btnExpiry1h.setOnClickListener {
            selectExpiry(btnExpiry1h, QuantumSafeInvite.EXPIRY_1_HOUR_MS, "1 hr")
        }
        btnExpiry24h.setOnClickListener {
            selectExpiry(btnExpiry24h, QuantumSafeInvite.EXPIRY_24_HOURS_MS, "24 hr")
        }

        var latestStealthCode: String? = null

        fun copyStealthCode(code: String) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("Vanish Invite", code)
            // Keeps the code out of Android's clipboard preview.
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
            clipboard.setPrimaryClip(clip)
        }

        btnCopyInvite.setOnClickListener {
            latestStealthCode?.let { code ->
                copyStealthCode(code)
                Toast.makeText(this, "Invite code copied!", Toast.LENGTH_SHORT).show()
            }
        }

        fun isValidOptionalPin(pin: String): Boolean =
            pin.isEmpty() || (pin.length == 4 && pin.all { it.isDigit() })

        // Create 1-Time Quantum-Safe Invite
        btnCreateInvite.setOnClickListener {
            val pin = etInvitePin.text.toString().trim()
            if (!isValidOptionalPin(pin)) {
                showStatus("PIN must be exactly 4 digits (or leave empty).", isError = true)
                return@setOnClickListener
            }
            if (!SocketHandler.isConnected() || !SocketHandler.isAuthenticated()) {
                showStatus("Connect to relay server first.", isError = true)
                Toast.makeText(this, "Connect to relay server first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val myName = etMyDisplayName.text.toString().trim().ifEmpty { getAgentDisplayName() }
            CustomizationStorage.saveAgentName(this, myName)

            val expiryMs = selectedExpiryMs
            val expiryLabel = selectedExpiryLabel
            btnCreateInvite.isEnabled = false
            showStatus("Creating 1-time invite...")

            lifecycleScope.launch {
                val created = try {
                    withContext(Dispatchers.IO) {
                        VanishEngine.getInstance(this@MainActivity)
                            .createQuantumInvite(myName, expiryMs, pin)
                    }
                } catch (e: Exception) {
                    btnCreateInvite.isEnabled = true
                    showStatus("Failed to create invite: ${e.message ?: "error"}", isError = true)
                    return@launch
                }

                SocketHandler.createInvite(created.lookupId, created.sealedBlob, created.expiresAtMs, created.pinHashB64) { ok, err ->
                    lifecycleScope.launch(Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@launch
                        btnCreateInvite.isEnabled = true
                        if (ok) {
                            latestStealthCode = created.stealthCode
                            tvGeneratedInvite.text = created.stealthCode
                            tvGeneratedInvite.visibility = View.VISIBLE
                            btnCopyInvite.visibility = View.VISIBLE
                            copyStealthCode(created.stealthCode)
                            showStatus(
                                if (err == SocketHandler.INVITE_PIN_WEAK) "Ready & copied! Update your server to protect the PIN."
                                else "Ready & copied! 1-time use • expires in $expiryLabel."
                            )
                            Toast.makeText(this@MainActivity, "Invite created & copied!", Toast.LENGTH_SHORT).show()
                        } else {
                            val msg = friendlyInviteError(err)
                            showStatus(msg, isError = true)
                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }

        // Paste invite & immediately auto-clear clipboard (Fix #5)
        btnPasteInvite.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val pasted = clipboard.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(this)
                ?.toString()
                ?.trim()
                .orEmpty()
            if (pasted.isEmpty()) {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            etAcceptInvite.setText(pasted)
            etAcceptInvite.setSelection(pasted.length)
            clearClipboardSafe(this)
            showStatus("Pasted & clipboard cleared.")
        }

        // Accept 1-Time Quantum-Safe Invite (peek -> decrypt/pin -> atomic consume -> 4-emoji dialog)
        btnAcceptInvite.setOnClickListener {
            val rawInvite = etAcceptInvite.text.toString().trim()
            if (rawInvite.isEmpty()) {
                showStatus("Paste an invite code or link first.", isError = true)
                return@setOnClickListener
            }
            val parsed = QuantumSafeInvite.parseInviteInput(rawInvite)
            if (parsed == null) {
                showStatus("Wrong PIN or damaged code.", isError = true)
                return@setOnClickListener
            }
            val pin = etInvitePin.text.toString().trim()
            if (!isValidOptionalPin(pin)) {
                parsed.inviteSecret.fill(0)
                showStatus("PIN must be exactly 4 digits (or leave empty).", isError = true)
                return@setOnClickListener
            }
            if (!SocketHandler.isConnected() || !SocketHandler.isAuthenticated()) {
                parsed.inviteSecret.fill(0)
                showStatus("Connect to relay server first.", isError = true)
                Toast.makeText(this, "Connect to relay server first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val myName = etMyDisplayName.text.toString().trim().ifEmpty { getAgentDisplayName() }
            CustomizationStorage.saveAgentName(this, myName)

            btnAcceptInvite.isEnabled = false
            btnCreateInvite.isEnabled = false
            showStatus("Checking invite...")

            // Step 1: Preview-safe peek (does NOT burn invite on link previews or errors)
            val pinProof = if (pin.isEmpty()) null else QuantumSafeInvite.derivePinProof(parsed.inviteSecret, pin)
            SocketHandler.peekInvite(parsed.lookupId, pinProof) { sealedBlob, expiresAtMs, peekError ->
                lifecycleScope.launch(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) {
                        parsed.inviteSecret.fill(0)
                        return@launch
                    }
                    if (peekError != null || sealedBlob.isNullOrBlank()) {
                        parsed.inviteSecret.fill(0)
                        btnAcceptInvite.isEnabled = true
                        btnCreateInvite.isEnabled = true
                        val msg = friendlyInviteError(peekError)
                        showStatus(msg, isError = true)
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                        return@launch
                    }

                    showStatus("Verifying quantum-safe handshake...")

                    // Step 2: Decrypt & verify locally without persisting session yet (staged)
                    val accepted = try {
                        withContext(Dispatchers.IO) {
                            VanishEngine.getInstance(this@MainActivity).acceptQuantumInviteStaged(
                                lookupId = parsed.lookupId,
                                inviteSecret = parsed.inviteSecret,
                                optionalPin = pin,
                                expiresAtMs = expiresAtMs,
                                sealedBlob = sealedBlob,
                                myDisplayName = myName
                            )
                        }
                    } catch (e: Exception) {
                        btnAcceptInvite.isEnabled = true
                        btnCreateInvite.isEnabled = true
                        val msg = friendlyInviteError(e.message ?: "decrypt")
                        showStatus(msg, isError = true)
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                        return@launch
                    } finally {
                        parsed.inviteSecret.fill(0)
                    }

                    val stagedPeerId = accepted.pinnedPeer.bundle.userId

                    // Step 3: Atomically consume the invite on the relay, then commit or discard staged session
                    // Not tied to this screen: once accepted the invite is used up, so the contact must be saved.
                    SocketHandler.acceptInviteReliably(parsed.lookupId, accepted.sealedAcceptBlob, pinProof) { ok, acceptErr ->
                        VanishApp.scope.launch(Dispatchers.Main) {
                            val engine = VanishEngine.getInstance(this@MainActivity)
                            if (!ok) {
                                withContext(Dispatchers.IO) {
                                    engine.discardStagedInvite(stagedPeerId)
                                }
                                if (isFinishing || isDestroyed) return@launch
                                btnAcceptInvite.isEnabled = true
                                btnCreateInvite.isEnabled = true
                                val msg = friendlyInviteError(acceptErr)
                                showStatus(msg, isError = true)
                                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                                return@launch
                            }

                            val committed = withContext(Dispatchers.IO) {
                                engine.commitStagedInvite(stagedPeerId)
                            } ?: accepted.pinnedPeer

                            val peerName = accepted.peerDisplayName.ifBlank { "Vanish Contact" }
                            ContactStorage.savePairedContact(
                                applicationContext,
                                id = committed.bundle.userId,
                                name = peerName,
                                publicKey = committed.bundle.ed25519PublicKeyB64
                            )
                            if (isFinishing || isDestroyed) return@launch
                            clearClipboardSafe(this@MainActivity)
                            dialog.dismiss()
                            showVerifyDialog("Connected with $peerName", accepted.fourEmojis, committed.safetyNumber)
                        }
                    }
                }
            }
        }

        // Relay Server URL configuration
        btnRelayUrl.setOnClickListener { showRelayUrlDialog() }

        // Tab 2: Launch Face-to-Face Light Touch
        btnStartLightTouch.setOnClickListener {
            dialog.dismiss()
            Toast.makeText(this, "Launching Light Touch (calibration/demo mode)", Toast.LENGTH_SHORT).show()
            lightTouchLauncher.launch(Intent(this, LightTouchActivity::class.java))
        }

        btnCancel.setOnClickListener { dialog.dismiss() }
        SecureKeyboardHelper.showDocked(dialog)
    }

    /**
     * The emojis are only a quick look: with so few combinations, someone in the middle could find keys that give
     * both sides the same ones. The long number can't be matched that way, so it is what counts.
     */
    private fun showVerifyDialog(title: String, fourEmojis: String, safetyNumber: String) {
        val density = resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padV = (16 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(padH, padV, padH, padV / 2)
        }

        val emojiView = TextView(this).apply {
            text = fourEmojis
            textSize = 36f
            gravity = Gravity.CENTER
            setPadding(0, padV / 2, 0, padV)
            setTextColor(Color.WHITE)
        }

        val helperView = TextView(this).apply {
            text = "Compare this number in person or on a call. If it matches, nobody is in between."
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.vanish_light_gray))
        }

        val numberView = TextView(this).apply {
            text = ScreenShield.inRows(safetyNumber)
            textSize = 18f
            typeface = android.graphics.Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, padV)
            setTextColor(Color.WHITE)
        }

        container.addView(emojiView)
        container.addView(numberView)
        container.addView(helperView)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(container)
            .setCancelable(false)
            .setPositiveButton("Done", null)
            .create()
        SecureKeyboardHelper.applyScreenshotBlock(dialog).show()
    }

    private fun showRelayUrlDialog() {
        val density = resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padV = (12 * density).toInt()

        val container = FrameLayout(this).apply {
            setPadding(padH, padV, padH, 0)
        }
        val currentUrl = VanishEngine.getInstance(this).getServerUrl("")
        val input = VanishSecureEditText(this).apply {
            hint = "https://your-tunnel.trycloudflare.com"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            maxLines = 1
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF9EA5B0.toInt())
            if (currentUrl.isNotBlank()) {
                setText(currentUrl)
                setSelection(currentUrl.length)
            }
        }
        container.addView(input)

        val (wrappedView, keyboard) = wrapWithSecureKeyboard(
            contentView = container,
            fields = listOf(input),
            scrollableContent = false,
            startVisible = true
        )
        keyboard.attachTo(input)

        val urlDialog = MaterialAlertDialogBuilder(this)
            .setTitle("Relay Server URL")
            .setBackgroundInsetStart(0).setBackgroundInsetEnd(0)
            .setMessage("Paste your HTTPS Cloudflare tunnel URL to switch relays without rebuilding.")
            .setView(wrappedView)
            .setPositiveButton("Save", null)
            .setNeutralButton("Reset Default") { _, _ ->
                SocketHandler.updateServerUrl(this, SocketHandler.DEFAULT_SERVER_URL)
                Toast.makeText(this, "Relay URL reset to default — reconnecting...", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .create()
        urlDialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)

        urlDialog.setOnShowListener {
            urlDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = input.text.toString().trim()
                val normalized = normalizeHttpsOrigin(raw)
                if (normalized == null) {
                    Toast.makeText(this, "Enter a valid https:// URL.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                SocketHandler.updateServerUrl(this, normalized)
                Toast.makeText(this, "Relay URL updated — reconnecting...", Toast.LENGTH_SHORT).show()
                urlDialog.dismiss()
            }
            input.requestFocus()
        }
        SecureKeyboardHelper.showDocked(urlDialog)
    }

    private fun normalizeHttpsOrigin(raw: String): String? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true) || trimmed.length <= 8 || trimmed.contains(" ")) {
            return null
        }
        return try {
            val uri = java.net.URI(trimmed)
            val scheme = uri.scheme?.lowercase() ?: return null
            val authority = uri.authority?.takeIf { it.isNotBlank() } ?: return null
            if (scheme != "https") return null
            "https://$authority"
        } catch (_: Exception) {
            null
        }
    }

    private fun clearClipboardSafe(context: Context) {
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                clipboard.clearPrimaryClip()
            } else {
                clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        } catch (_: Exception) {
        }
    }

    private fun friendlyInviteError(raw: String?): String {
        val msg = raw?.lowercase().orEmpty()
        return when {
            "too_many" in msg -> "Too many wrong PINs. Ask for a new invite."
            "pin_required" in msg -> "This invite needs its PIN."
            "used" in msg || "consumed" in msg || "already" in msg -> "Invite already used!"
            "expir" in msg -> "Invite expired — ask for a new one."
            "disconnect" in msg || "unauthenticated" in msg || "connect" in msg || "timeout" in msg || "network" in msg ->
                "Connect to relay server first."
            "not_found" in msg || "not found" in msg || "missing" in msg ->
                "Invite not found or expired — ask for a new one."
            "pin" in msg || "decrypt" in msg || "mac" in msg || "damaged" in msg || "invalid" in msg || "signature" in msg || "auth" in msg ->
                "Wrong PIN or damaged code."
            raw.isNullOrBlank() -> "Invite failed. Please try again."
            else -> raw
        }
    }

    private fun launchChatActivity(contact: Contact) {
        val intent = Intent(this@MainActivity, ChatActivity::class.java).apply {
            putExtra("friendId", contact.id); putExtra("friendName", contact.name)
        }
        startActivity(intent)
    }

    private fun getAgentDisplayName(): String = CustomizationStorage.getAgentName(this) ?: "Vanish User"
}
