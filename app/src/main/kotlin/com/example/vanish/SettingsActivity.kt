package com.example.vanish

import com.example.vanish.ui.SecureKeyboardHelper
import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.transition.TransitionManager
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.vanish.ui.DeviceAuth
import com.example.vanish.call.VanishSoundEngine
import com.example.vanish.databinding.ActivitySettingsBinding
import com.example.vanish.engine.GhostBurstManager
import com.example.vanish.engine.GhostBurstProtocol
import com.example.vanish.engine.VanishEngine
import com.example.vanish.ui.VanishSecureEditText
import com.example.vanish.ui.VanishSecureKeyboardView
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.system.exitProcess

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private var currentWords = mutableListOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        shownTheme = com.example.vanish.ui.VanishTheme.apply(this)
        
        applySecurityFlags()
        
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        )
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.vanishSecureKeyboard.isOpen) {
                    binding.vanishSecureKeyboard.hide()
                    return
                }
                finish()
            }
        })

        setupToolbar()
        loadSettings()
        setupListeners()
        setupSecureKeyboard()
        setupRevealLogic()
    }

    private var isLoadingSettings = false
    private var shownTheme = 0

    override fun onResume() {
        super.onResume()
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        )
        applySecurityFlags()
        hideSystemIme()
    }

    override fun onPause() {
        binding.vanishSecureKeyboard.hide(immediate = true)
        super.onPause()
        val agentName = binding.etAgentName.text?.toString()?.trim().orEmpty()
        val previous = CustomizationStorage.getAgentName(this) ?: ""
        if (agentName != previous) {
            CustomizationStorage.saveAgentName(this, agentName)
            if (agentName.isNotEmpty()) {
                val appCtx = applicationContext
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    try {
                        val engine = VanishEngine.getInstance(appCtx)
                        val payload = com.example.vanish.engine.GhostBurstProtocol.wrapProfileNamePayload(agentName)
                        val contacts = ContactStorage.getContacts(appCtx)
                        for (c in contacts) {
                            if (engine.hasSession(c.id)) {
                                try {
                                    val msgId = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
                                    val env = engine.encryptOutgoingMessage(c.id, payload, msgId, false)
                                    val bundle = if (engine.shouldIncludeSenderBundle(c.id)) engine.getMyIdentityBundle() else null
                                    Outbox.enqueue(appCtx, env, bundle)
                                } catch (_: Exception) {
                                    // Skip unreachable/unsynced peer
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // Best-effort profile broadcast
                    }
                }
            }
        }
    }

    private fun applySecurityFlags() {
        if (CustomizationStorage.isStealthModeEnabled(this)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener { finish() }
    }


    private fun loadSettings() {
        isLoadingSettings = true
        currentWords = CustomizationStorage.getRandomWords(this).toMutableList()
        refreshChips()

        binding.etAgentName.setText(CustomizationStorage.getAgentName(this) ?: "")
        binding.swStealthMode.isChecked = CustomizationStorage.isStealthModeEnabled(this)
        binding.swBiometricLock.isChecked = CustomizationStorage.isBiometricLockEnabled(this)
        binding.swContactBiometrics.isChecked = CustomizationStorage.isContactBiometricsEnabled(this)
        binding.swForceRead.isChecked = CustomizationStorage.isForceReadOn(this)
        binding.swNotifications.isChecked = CustomizationStorage.areNotificationsOn(this)
        binding.swGhostMode.isChecked = CustomizationStorage.isGhostModeEnabled(this)
        binding.swLanOnlyCalls.isChecked = CustomizationStorage.isLanOnlyCallModeEnabled(this)
        binding.swCustomSounds.isChecked = CustomizationStorage.isCustomSoundsEnabled(this)

        val currentTheme = CustomizationStorage.getTheme(this)
        when (currentTheme) {
            0 -> {
                binding.toggleGroupTheme.check(R.id.btn_theme_dark)
                binding.extremeThemesContainer.visibility = View.GONE
            }
            1 -> {
                binding.toggleGroupTheme.check(R.id.btn_theme_deep)
                binding.extremeThemesContainer.visibility = View.VISIBLE
            }
            else -> {
                binding.toggleGroupTheme.check(R.id.btn_theme_deep)
                binding.extremeThemesContainer.visibility = View.VISIBLE
                when (currentTheme) {
                    2 -> binding.toggleGroupExtremeTheme.check(R.id.btn_theme_vibrating)
                    3 -> binding.toggleGroupExtremeTheme.check(R.id.btn_theme_low_contrast)
                    4 -> binding.toggleGroupExtremeTheme.check(R.id.btn_theme_colorblind)
                    5 -> binding.toggleGroupExtremeTheme.check(R.id.btn_theme_neon)
                    6 -> binding.toggleGroupExtremeTheme.check(R.id.btn_theme_pastel)
                }
            }
        }
        isLoadingSettings = false
    }

    private fun hideSystemIme(target: View? = currentFocus) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val token = target?.windowToken ?: window.decorView.windowToken
        imm.hideSoftInputFromWindow(token, 0)
    }

    private fun setupSecureKeyboard() {
        bindSecureInput(binding.etAgentName)
        bindSecureInput(binding.etAddWord)
    }

    private fun bindSecureInput(editText: VanishSecureEditText) {
        editText.showSoftInputOnFocus = false
        val openKeyboard = {
            hideSystemIme(editText)
            binding.vanishSecureKeyboard.attachTo(editText)
            binding.vanishSecureKeyboard.show()
        }
        editText.setOnClickListener { openKeyboard() }
        editText.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                openKeyboard()
            }
        }
    }

    private fun setupRevealLogic() {
        binding.wordsFlowContainer.visibility = View.GONE
        binding.wordsHeaderLayout.setOnClickListener {
            TransitionManager.beginDelayedTransition(binding.settingsRootLayout)
            if (binding.wordsFlowContainer.visibility == View.GONE) {
                binding.wordsFlowContainer.visibility = View.VISIBLE
                binding.ivChevronArrow.animate().rotation(180f).setDuration(com.example.vanish.ui.Motion.MEDIUM).start()
            } else {
                if (binding.etAddWord.hasFocus()) {
                    binding.vanishSecureKeyboard.hide()
                    binding.etAddWord.clearFocus()
                }
                binding.wordsFlowContainer.visibility = View.GONE
                binding.ivChevronArrow.animate().rotation(0f).setDuration(com.example.vanish.ui.Motion.MEDIUM).start()
            }
        }

        binding.advancedContentContainer.visibility = View.GONE
        binding.advancedHeaderLayout.setOnClickListener {
            TransitionManager.beginDelayedTransition(binding.settingsRootLayout)
            if (binding.advancedContentContainer.visibility == View.GONE) {
                binding.advancedContentContainer.visibility = View.VISIBLE
                binding.ivAdvancedChevron.animate().rotation(180f).setDuration(com.example.vanish.ui.Motion.MEDIUM).start()
            } else {
                binding.advancedContentContainer.visibility = View.GONE
                binding.ivAdvancedChevron.animate().rotation(0f).setDuration(com.example.vanish.ui.Motion.MEDIUM).start()
            }
        }
    }

    private fun refreshChips() {
        binding.chipGroupWords.removeAllViews()
        currentWords.forEach { word ->
            val chip = Chip(this).apply {
                text = word
                setChipBackgroundColorResource(R.color.vanish_tag_bg)
                setChipStrokeColorResource(R.color.vanish_electric_blue)
                setChipStrokeWidthResource(R.dimen.chip_stroke_width)
                setTextColor(resources.getColor(R.color.vanish_white, null))
                isCloseIconVisible = true
                setCloseIconTintResource(R.color.vanish_white)
                setOnCloseIconClickListener {
                    if (currentWords.size <= 1) {
                        Toast.makeText(this@SettingsActivity, "Keep at least one privacy word", Toast.LENGTH_SHORT).show()
                        return@setOnCloseIconClickListener
                    }
                    currentWords.remove(word)
                    CustomizationStorage.saveRandomWords(this@SettingsActivity, currentWords)
                    refreshChips()
                }
            }
            binding.chipGroupWords.addView(chip)
        }
    }

    /** Turning a lock on needs a working screen lock; turning it off needs the owner. */
    private fun changeLock(switch: android.widget.CompoundButton, enable: Boolean, save: () -> Unit) {
        fun revert() {
            isLoadingSettings = true
            switch.isChecked = !enable
            isLoadingSettings = false
        }
        when {
            !DeviceAuth.isAvailable(this) -> { DeviceAuth.showSetupHint(this); revert() }
            enable -> save()
            else -> DeviceAuth.prompt(this, "Turn off lock", "Confirm it's you", onError = { revert() }) { save() }
        }
    }

    private fun setupListeners() {
        binding.etAddWord.setOnEditorActionListener { v, _, _ ->
            addWord(v.text.toString())
            true
        }

        // Enter on the private keyboard inserts a newline: treat it as "add".
        binding.etAddWord.doAfterTextChanged { text ->
            val raw = text?.toString().orEmpty()
            if ('\n' in raw) {
                val word = raw.replace("\n", " ").trim()
                binding.etAddWord.setText(word)
                binding.etAddWord.setSelection(word.length)
                addWord(word)
            }
        }

        val inputLayout = binding.etAddWord.parent.parent as? com.google.android.material.textfield.TextInputLayout
        inputLayout?.setEndIconOnClickListener {
            addWord(binding.etAddWord.text.toString())
        }

        binding.btnPanicWipe.setOnClickListener { showPanicWipeConfirmation() }
        binding.btnRestoreHidden.setOnClickListener { restoreHiddenChatsWithAuth() }
        binding.btnReset.setOnClickListener { resetSettings() }
        binding.btnGhostBurst.setOnClickListener { openGhostBurstDialog() }
        binding.btnRelayUrls.setOnClickListener { openRelayUrlsDialog() }
        binding.btnPreviewSounds.setOnClickListener { openSoundPreviewDialog() }

        binding.swStealthMode.setOnCheckedChangeListener { _, isChecked ->
            if (!isLoadingSettings) {
                CustomizationStorage.saveStealthMode(this, isChecked)
                applySecurityFlags()
            }
        }

        binding.swBiometricLock.setOnCheckedChangeListener { _, isChecked ->
            if (!isLoadingSettings) {
                changeLock(binding.swBiometricLock, isChecked) {
                    if (isChecked) VanishEngine.getInstance(this).unlockSession() // don't lock out the current visit
                    CustomizationStorage.saveBiometricLock(this, isChecked)
                }
            }
        }

        binding.swContactBiometrics.setOnCheckedChangeListener { _, isChecked ->
            if (!isLoadingSettings) {
                changeLock(binding.swContactBiometrics, isChecked) {
                    CustomizationStorage.saveContactBiometrics(this, isChecked)
                }
            }
        }

        binding.swForceRead.setOnCheckedChangeListener { _, isChecked ->
            if (!isLoadingSettings) {
                CustomizationStorage.saveForceRead(this, isChecked)
            }
        }

        binding.swNotifications.setOnCheckedChangeListener { _, isChecked ->
            if (!isLoadingSettings) {
                CustomizationStorage.saveNotificationsOn(this, isChecked)
            }
        }

        binding.swGhostMode.setOnCheckedChangeListener { _, isChecked ->
            if (!isLoadingSettings) {
                CustomizationStorage.saveGhostMode(this, isChecked)
                if (!isChecked) {
                    GhostBurstManager.getInstance(this).stopAll()
                }
                SocketHandler.syncFcmWakeRegistration(this)
                val msg = if (isChecked) {
                    "Ghost Mode ON — zero Google pings"
                } else {
                    "Wake Mode ON — background pings enabled"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }

        binding.swLanOnlyCalls.setOnCheckedChangeListener { buttonView, isChecked ->
            if (!isLoadingSettings) {
                CustomizationStorage.saveLanOnlyCallModeEnabled(this, isChecked)
                if (isChecked && buttonView.isPressed) {
                    Toast.makeText(
                        this,
                        "LAN-Only mode: same Wi-Fi only, zero external STUN server",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        binding.swCustomSounds.setOnCheckedChangeListener { _, isChecked ->
            if (!isLoadingSettings) {
                CustomizationStorage.saveCustomSoundsEnabled(this, isChecked)
                if (!isChecked) {
                    VanishSoundEngine.stopLooping()
                }
            }
        }

        binding.toggleGroupTheme.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                if (checkedId == R.id.btn_theme_dark) {
                    TransitionManager.beginDelayedTransition(binding.settingsRootLayout)
                    binding.extremeThemesContainer.visibility = View.GONE
                    binding.toggleGroupExtremeTheme.clearChecked()
                } else if (checkedId == R.id.btn_theme_deep) {
                    TransitionManager.beginDelayedTransition(binding.settingsRootLayout)
                    binding.extremeThemesContainer.visibility = View.VISIBLE
                }
                if (!isLoadingSettings) {
                    persistThemeSelection()
                }
            }
        }

        binding.toggleGroupExtremeTheme.addOnButtonCheckedListener { _, _, _ ->
            if (!isLoadingSettings) {
                persistThemeSelection()
            }
        }
    }

    private val showTheme = Runnable {
        if (!isFinishing && CustomizationStorage.getTheme(this) != shownTheme) recreate()
    }

    private fun persistThemeSelection() {
        val selectedTheme = when {
            binding.toggleGroupTheme.checkedButtonId == R.id.btn_theme_dark -> 0
            binding.toggleGroupTheme.checkedButtonId == R.id.btn_theme_deep -> {
                when (binding.toggleGroupExtremeTheme.checkedButtonId) {
                    R.id.btn_theme_vibrating -> 2
                    R.id.btn_theme_low_contrast -> 3
                    R.id.btn_theme_colorblind -> 4
                    R.id.btn_theme_neon -> 5
                    R.id.btn_theme_pastel -> 6
                    else -> 1
                }
            }
            else -> 0
        }
        CustomizationStorage.saveTheme(this, selectedTheme)
        // Shown at once. Posted, because going from one theme to another reports two changes.
        binding.root.removeCallbacks(showTheme)
        binding.root.post(showTheme)
    }

    private fun addWord(input: String) {
        val word = input.trim()
        if (word.isNotEmpty() && !currentWords.contains(word)) {
            currentWords.add(word)
            CustomizationStorage.saveRandomWords(this, currentWords)
            refreshChips()
            binding.etAddWord.text?.clear()
        }
    }

    private fun openGhostBurstDialog() {
        if (!CustomizationStorage.isGhostModeEnabled(this)) {
            Toast.makeText(this, "Turn ON Ghost Mode first for cover traffic.", Toast.LENGTH_SHORT).show()
            return
        }

        lifecycleScope.launch {
            val contacts = ContactStorage.getContacts(this@SettingsActivity)
            if (isFinishing || isDestroyed) return@launch
            if (contacts.isEmpty()) {
                Toast.makeText(this@SettingsActivity, "Add a contact first.", Toast.LENGTH_SHORT).show()
                return@launch
            }
            showGhostBurstPickerDialog(contacts)
        }
    }

    private fun showGhostBurstPickerDialog(contacts: List<Contact>) {
        val manager = GhostBurstManager.getInstance(this)
        val durations = GhostBurstProtocol.Duration.values()
        val paces = GhostBurstProtocol.Pace.values()

        val dp = resources.displayMetrics.density
        val pad = (20 * dp).toInt()
        val smallGap = (6 * dp).toInt()
        val sectionGap = (14 * dp).toInt()
        val white = ContextCompat.getColor(this, R.color.vanish_white)
        val grey = ContextCompat.getColor(this, R.color.vanish_grey)
        val accent = ContextCompat.getColor(this, R.color.vanish_electric_blue)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * dp).toInt(), pad, smallGap)
        }

        fun makeLabel(text: String, topMargin: Int = 0) = TextView(this).apply {
            this.text = text
            setTextColor(grey)
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, topMargin, 0, smallGap)
            }
        }

        fun makeSpinner(items: List<String>): Spinner {
            val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, items).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            return Spinner(this).apply {
                this.adapter = adapter
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
        }

        val contactSpinner = makeSpinner(contacts.map { it.name })
        val durationSpinner = makeSpinner(durations.map { it.label })
        val paceSpinner = makeSpinner(paces.map { it.label }).apply {
            setSelection(1.coerceAtMost(paces.lastIndex)) // Default ~2s
        }

        val estimateText = TextView(this).apply {
            setTextColor(accent)
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, sectionGap, 0, smallGap)
            }
        }

        val statusText = TextView(this).apply {
            setTextColor(white)
            textSize = 12f
        }

        container.addView(makeLabel("Peer"))
        container.addView(contactSpinner)
        container.addView(makeLabel("Duration", topMargin = sectionGap))
        container.addView(durationSpinner)
        container.addView(makeLabel("Pace", topMargin = sectionGap))
        container.addView(paceSpinner)
        container.addView(estimateText)
        container.addView(statusText)

        var dialogRef: AlertDialog? = null

        fun updateSummary() {
            val peer = contacts[contactSpinner.selectedItemPosition]
            val duration = durations[durationSpinner.selectedItemPosition]
            val pace = paces[paceSpinner.selectedItemPosition]
            val estBytes = GhostBurstProtocol.estimateBytes(duration, pace)
            val estMb = estBytes / (1024.0 * 1024.0)
            estimateText.text = String.format(Locale.US, "Wire estimate: ~%.2f MB", estMb)

            val active = manager.isBurstActive(peer.id)
            val paused = manager.isBurstPaused(peer.id)
            statusText.text = when {
                active && paused -> "Status: Paused (peer offline)"
                active -> "Status: Active for ${peer.name}"
                else -> "Status: Idle"
            }
            dialogRef?.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = active
        }

        val listener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                (view as? TextView)?.setTextColor(white)
                updateSummary()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        contactSpinner.onItemSelectedListener = listener
        durationSpinner.onItemSelectedListener = listener
        paceSpinner.onItemSelectedListener = listener

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Ghost Burst (Cover Traffic)")
            .setView(container)
            .setPositiveButton("Start", null)
            .setNegativeButton("Stop", null)
            .setNeutralButton("Close", null)
            .create()

        dialogRef = dialog
        dialog.setOnShowListener {
            updateSummary()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val peer = contacts[contactSpinner.selectedItemPosition]
                val duration = durations[durationSpinner.selectedItemPosition]
                val pace = paces[paceSpinner.selectedItemPosition]
                val result = manager.startBurst(peer.id, duration, pace)
                result.onSuccess {
                    Toast.makeText(
                        this,
                        "Ghost Burst started for ${peer.name} (${duration.label}, ${pace.label})",
                        Toast.LENGTH_SHORT
                    ).show()
                    updateSummary()
                }.onFailure { err ->
                    Toast.makeText(
                        this,
                        err.message ?: "Failed to start Ghost Burst",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                val peer = contacts[contactSpinner.selectedItemPosition]
                manager.stopBurst(peer.id)
                Toast.makeText(this, "Ghost Burst stopped for ${peer.name}", Toast.LENGTH_SHORT).show()
                updateSummary()
            }
        }
        SecureKeyboardHelper.applyScreenshotBlock(dialog).show()
    }

    private fun openSoundPreviewDialog() {
        val sounds = listOf(
            "Incoming Ringtone (Glyph Pulse)" to R.raw.vanish_ringtone,
            "Message Notification (Glass Pop)" to R.raw.vanish_msg_pop,
            "Outgoing Dial Tone (Sonar Tick)" to R.raw.vanish_call_dial,
            "Call Connected (Encrypted Chime)" to R.raw.vanish_call_connect,
            "Call Ended (Soft Closure)" to R.raw.vanish_call_end
        )

        val dp = resources.displayMetrics.density
        val padH = (20 * dp).toInt()
        val padV = (14 * dp).toInt()
        val white = ContextCompat.getColor(this, R.color.vanish_white)
        val selectableAttr = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, selectableAttr, true)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (8 * dp).toInt(), 0, (4 * dp).toInt())
        }

        sounds.forEach { (label, resId) ->
            val row = TextView(this).apply {
                text = label
                setTextColor(white)
                textSize = 15f
                setPadding(padH, padV, padH, padV)
                setBackgroundResource(selectableAttr.resourceId)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    VanishSoundEngine.previewSound(this@SettingsActivity, resId)
                }
            }
            container.addView(row)
        }

        SecureKeyboardHelper.show(MaterialAlertDialogBuilder(this)
            .setTitle("Vanish Sound Pack")
            .setView(container)
            .setPositiveButton("Close", null)
            .setOnDismissListener {
                VanishSoundEngine.stopLooping()
            })
    }

    private fun openRelayUrlsDialog() {
        val defaultPrimary = SocketHandler.DEFAULT_SERVER_URL
        val currentPrimary = VanishEngine.getInstance(this).getServerUrl(defaultPrimary)
        val currentBackup = CustomizationStorage.getBackupServerUrl(this).orEmpty()

        val dp = resources.displayMetrics.density
        val pad = (20 * dp).toInt()
        val gap = (12 * dp).toInt()
        val white = ContextCompat.getColor(this, R.color.vanish_white)
        val accent = ContextCompat.getColor(this, R.color.vanish_electric_blue)

        val rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * dp).toInt(), pad, gap)
        }

        val dialogKeyboard = VanishSecureKeyboardView(this).apply {
            visibility = View.GONE
        }

        val tilPrimary = TextInputLayout(this).apply {
            hint = "Primary Relay URL (https://...)"
            boxStrokeColor = accent
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 0, 0, gap)
            }
        }
        val etPrimary = VanishSecureEditText(this).apply {
            setText(currentPrimary)
            setTextColor(white)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            showSoftInputOnFocus = false
        }
        tilPrimary.addView(etPrimary)

        val tilBackup = TextInputLayout(this).apply {
            hint = "Backup Relay URL (optional, https://...)"
            boxStrokeColor = accent
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val etBackup = VanishSecureEditText(this).apply {
            setText(currentBackup)
            setTextColor(white)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            showSoftInputOnFocus = false
        }
        tilBackup.addView(etBackup)

        fun bindDialogInput(input: VanishSecureEditText) {
            val openKb = {
                hideSystemIme(input)
                dialogKeyboard.attachTo(input)
                dialogKeyboard.show()
            }
            input.setOnClickListener { openKb() }
            input.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) openKb()
            }
        }
        bindDialogInput(etPrimary)
        bindDialogInput(etBackup)

        container.addView(tilPrimary)
        container.addView(tilBackup)
        rootContainer.addView(container)
        rootContainer.addView(dialogKeyboard)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Relay Server URLs")
            .setBackgroundInsetStart(0).setBackgroundInsetEnd(0)
            .setView(rootContainer)
            .setPositiveButton("Save", null)
            .setNeutralButton("Reset Default") { _, _ ->
                dialogKeyboard.hide()
                CustomizationStorage.saveBackupServerUrl(this, null)
                SocketHandler.clearServerUrl(this)
                Toast.makeText(this, "Reset to default relay", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { dialogKeyboard.hide(immediate = true) }
            .create()

        dialog.setOnShowListener {
            dialog.window?.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            )
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val primary = etPrimary.text?.toString()?.trim().orEmpty()
                val backup = etBackup.text?.toString()?.trim().orEmpty()

                tilPrimary.error = null
                tilBackup.error = null

                val normalizedPrimary = SocketHandler.normalizeHttpsOrigin(primary)
                if (normalizedPrimary == null) {
                    tilPrimary.error = "Invalid HTTPS relay URL"
                    Toast.makeText(this, "Primary URL must be a valid https:// origin", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val normalizedBackup = if (backup.isNotEmpty()) {
                    SocketHandler.normalizeHttpsOrigin(backup) ?: run {
                        tilBackup.error = "Invalid HTTPS backup URL"
                        return@setOnClickListener
                    }
                } else {
                    null
                }

                dialogKeyboard.hide()
                CustomizationStorage.saveBackupServerUrl(this, normalizedBackup)
                SocketHandler.updateServerUrl(this, normalizedPrimary)
                Toast.makeText(this, "Relay URLs updated", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        }
        com.example.vanish.ui.SecureKeyboardHelper.showDocked(dialog)
    }

    private fun showPanicWipeConfirmation() {
        SecureKeyboardHelper.show(MaterialAlertDialogBuilder(this)
            .setTitle("NUCLEAR OPTION")
            .setMessage("Purge all chats and identity data immediately?")
            .setPositiveButton("PURGE") { _, _ -> performPanicWipe() }
            .setNegativeButton("Cancel", null))
    }

    private fun performPanicWipe() {
        // Not tied to this screen: once started it must finish.
        VanishApp.scope.launch { VanishApp.wipeEverything(applicationContext) }
    }

    private fun restoreHiddenChatsWithAuth() {
        if (isFinishing || isDestroyed) return
        val doRestore: () -> Unit = {
            if (!isFinishing && !isDestroyed) {
                lifecycleScope.launch {
                    val count = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        ContactStorage.restoreHiddenContacts(this@SettingsActivity)
                    }
                    if (!isFinishing && !isDestroyed) {
                        val msg = if (count > 0) {
                            "Restored $count hidden chat(s) — all messages kept safe"
                        } else {
                            "No hidden chats found"
                        }
                        Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        if (!DeviceAuth.isAvailable(this)) {
            DeviceAuth.showSetupHint(this)
            return
        }
        DeviceAuth.prompt(this, "Restore Hidden Chats", "Verify to unhide chats (all messages stay safe)") { doRestore() }
    }

    private fun resetSettings() {
        SecureKeyboardHelper.show(MaterialAlertDialogBuilder(this)
            .setTitle("Restore defaults?")
            .setMessage("Resets theme, words, sounds, privacy options and relay addresses. Your name, locks, contacts and chats are kept.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Restore") { _, _ -> applyDefaultSettings() })
    }

    private fun applyDefaultSettings() {
        CustomizationStorage.resetPreferences(this)
        SocketHandler.clearServerUrl(this)
        SocketHandler.syncFcmWakeRegistration(this)
        loadSettings()
        applySecurityFlags()
        Toast.makeText(this, "System Defaults Restored", Toast.LENGTH_SHORT).show()
    }
}
