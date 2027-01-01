package com.example.vanish

import com.example.vanish.ui.ScreenShield
import android.animation.ValueAnimator
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.media.AudioManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import com.example.vanish.call.CallActivity
import com.example.vanish.call.CallBarMode
import com.example.vanish.call.CallBarView
import com.example.vanish.call.CallManager
import com.example.vanish.engine.EncryptedMediaHelper
import com.example.vanish.engine.GhostBurstManager
import com.example.vanish.engine.CoverMark
import com.example.vanish.engine.GhostBurstProtocol
import com.example.vanish.engine.IdentityKeyChangedException
import com.example.vanish.engine.TrustState
import com.example.vanish.engine.VanishEngine
import android.view.GestureDetector
import android.view.Gravity
import android.view.LayoutInflater
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricPrompt
import androidx.biometric.BiometricManager
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.ViewGroupCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.lifecycle.asLiveData
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import com.example.vanish.ui.AnimationUtils
import com.example.vanish.ui.AppLock
import com.example.vanish.ui.DeviceAuth
import com.example.vanish.ui.ChatImageCache
import com.example.vanish.ui.ChatMessageItemAnimator
import com.example.vanish.ui.CircularSlider
import com.example.vanish.ui.DrawingOverlayView
import com.example.vanish.ui.MagicDotMenuView
import com.example.vanish.ui.Motion
import com.example.vanish.ui.ForceRead
import com.example.vanish.ui.MessageBubbleLayout
import com.example.vanish.ui.MessageCover
import com.example.vanish.ui.MessageInfoDialog
import com.example.vanish.ui.MessageSwipeHelper
import com.example.vanish.ui.PrivacyCoverMenu
import com.example.vanish.ui.CoverRules
import com.example.vanish.ui.ReplyMessageHelper
import com.example.vanish.ui.SecureKeyboardHelper
import com.example.vanish.ui.VerticalVanishSwitch
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.transition.platform.MaterialArcMotion
import com.google.android.material.transition.platform.MaterialContainerTransform
import com.google.android.material.transition.platform.MaterialContainerTransformSharedElementCallback
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executor
import kotlin.math.abs

class ChatActivity : AppCompatActivity() {

    companion object {
        var activeFriendId: String? = null
        /** Chat whose settings panel is open, so its limits aren't applied while still being adjusted. */
        @Volatile var settingsOpenFriendId: String? = null
        /** The chats that exist now, in the order they were opened. */
        private val opened = LinkedHashMap<Int, String>()
        /** The chat opened last is the one Android brings back to the front. */
        fun isNewest(friendId: String): Boolean = opened.values.lastOrNull() == friendId
        private const val CALL_ENDED_NOTICE_MS = 1_400L
        private const val PICKER_UNLOCKED_MS = 120_000L
        /** Only the delivery status of a row changed. */
        private const val STATUS_CHANGED = "status"
        private const val COVER_CHANGED = "cover"
        private const val COVER_ON_SCROLL = "cover on scroll"
        private const val COVER_NOW = "cover now"
        /** How many rows the list glides at most on the way to the original of a reply. */
        private const val GLIDE_ROWS = 12
        private const val GLIDE_MS_PER_INCH = 45f
    }

    private val messages = mutableListOf<Message>()
    private lateinit var adapter: ChatAdapter
    private var maxMessages = 0
    private var vanishRate = 0
    private val handler = Handler(Looper.getMainLooper())
    private var friendName: String? = null
    private lateinit var friendId: String
    private var contact: Contact? = null
    private lateinit var toolbarTitle: TextView
    private var privacyMode = false
    /** Ahead of [contact] while a new choice is still being saved. */
    @Volatile
    private var coverStyle = Contact.COVER_BLUR
    private val cover: MessageCover get() = MessageCover.of(privacyMode, coverStyle)
    private var myDeviceId: String = ""
    private var isLowRamDevice = false
    private var dynamicWords = listOf<String>()
    private var isForceRead = false
    private val forceReadMine by lazy { ForceRead(this, com.example.vanish.ui.VanishTheme.color(this, R.attr.vanishMineColor)) }
    private val forceReadTheirs by lazy { ForceRead(this, com.example.vanish.ui.VanishTheme.color(this, R.attr.vanishRaisedColor)) }
    private lateinit var database: AppDatabase
    private var isDbReady = false

    // Chat lock. Nothing is shown until the contact is loaded, because only then do we know if it is locked.
    private var isAuthenticated = false
    private var isContactLoaded = false
    private var isInForeground = false
    private var isAuthPromptShowing = false

    // Guard: while a locked chat is open, it asks again as soon as someone else seems to be using it.
    private val guard = GuardWatch()
    private var isGuardLoaded = false
    private var isGuardAlarm = false
    private var lastTouchMs = 0L
    private val swipeStart = FloatArray(2)
    private var swipeStartMs = 0L
    private val leftOpenCheck = object : Runnable {
        override fun run() {
            if (!isGuarding()) return
            val leftMs = lastTouchMs + GuardWatch.AWAY_MS - SystemClock.uptimeMillis()
            if (leftMs <= 0) askAgain() else handler.postDelayed(this, leftMs)
        }
    }
    private var imageDialog: android.app.Dialog? = null
    private var infoDialog: MessageInfoDialog? = null
    /** Swiped away, but not yet gone from the database. */
    private val deletingIds = HashSet<String>()
    /** Decrypted text of the messages on screen, so rows aren't decrypted again on every update or scroll. */
    private val plaintextById = java.util.concurrent.ConcurrentHashMap<String, String>()

    private lateinit var settingsContainer: View
    private lateinit var rvMessages: RecyclerView
    private var isSettingsVisible = false
    private var isShowingSaved = false
    
    private var tempMaxMessages = 0
    private var tempVanishRate = 0
    private var currentTabIsMaxMessages = true
    // Bumped whenever a passkey is submitted or hidden chat is switched off, so a slow hash can't undo a newer choice.
    @Volatile private var passkeyRequest = 0
    private var isSavingPasskey = false
    private var pendingReplySnippet: String? = null
    private var pendingReplySender: String? = null
    private var pendingReplyId: String? = null
    private var isPendingReplyCovered = false
    /** The list is moving to the original of a reply, which is not the user scrolling. */
    private var isJumping = false
    private lateinit var fabScrollToBottom: FloatingActionButton
    private val coverAgain = Runnable { adapter.coverGently() }
    private var pickerLaunchedAtMs = 0L
    private var messagesObserverRegistered = false
    private lateinit var coverMenu: PrivacyCoverMenu
    private val settingsSpring by lazy {
        AnimationUtils.createSpringAnimation(settingsContainer, DynamicAnimation.TRANSLATION_Y, 0f).apply {
            addEndListener { _, canceled, _, _ ->
                if (!canceled && !isSettingsVisible) settingsContainer.visibility = View.GONE
            }
        }
    }

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            handlePickedImage(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        com.example.vanish.ui.VanishTheme.apply(this)
        
        if (CustomizationStorage.isStealthModeEnabled(this)) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        }
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        )

        window.requestFeature(Window.FEATURE_ACTIVITY_TRANSITIONS)
        
        val transform = MaterialContainerTransform().apply {
            addTarget(R.id.chat_root_layout)
            duration = Motion.SCREEN_ENTER
            interpolator = AnimationUtils.IOS_INTERPOLATOR
            pathMotion = MaterialArcMotion()
            fitMode = MaterialContainerTransform.FIT_MODE_AUTO
            fadeMode = MaterialContainerTransform.FADE_MODE_THROUGH
            drawingViewId = android.R.id.content
            startContainerColor = com.example.vanish.ui.VanishTheme.color(this@ChatActivity, R.attr.vanishCardColor)
            endContainerColor = com.example.vanish.ui.VanishTheme.color(this@ChatActivity, R.attr.vanishSurfaceColor)
            scrimColor = Color.TRANSPARENT
        }
        
        window.sharedElementEnterTransition = transform
        window.sharedElementReturnTransition = transform
        setEnterSharedElementCallback(MaterialContainerTransformSharedElementCallback())
        setExitSharedElementCallback(MaterialContainerTransformSharedElementCallback())

        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)
        
        lifecycleScope.launch {
            try {
                database = AppDatabase.getDatabase(this@ChatActivity)
                isDbReady = true
                if (isAuthenticated) startConversation()
            } catch (e: Exception) {
                Log.e("Vanish_Security", "Database failure: ${e.message}")
                finish() 
            }
        }
        dynamicWords = CustomizationStorage.getRandomWords(this)
        isForceRead = CustomizationStorage.isForceReadOn(this)
        
        val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        isLowRamDevice = activityManager.isLowRamDevice
        myDeviceId = DeviceIdManager.getId(this)
        
        friendId = intent.getStringExtra("friendId") ?: ""
        
        opened[System.identityHashCode(this)] = friendId
        val transitionName = "chat_item_$friendId"
        val rootLayout = findViewById<View>(R.id.chat_root_layout)
        rootLayout.transitionName = transitionName
        
        if (rootLayout is ViewGroup) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) rootLayout.isTransitionGroup = true
            else ViewGroupCompat.setTransitionGroup(rootLayout, true)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val kb = findViewById<com.example.vanish.ui.VanishSecureKeyboardView>(R.id.vanish_secure_keyboard)
                when {
                    !isAuthenticated -> leave()
                    coverMenu.isOpen -> coverMenu.close()
                    kb != null && kb.isOpen -> kb.hide()
                    isSettingsVisible -> toggleSettings()
                    else -> leave()
                }
            }
        })

        friendName = intent.getStringExtra("friendName")

        val btnBack = findViewById<ImageButton>(R.id.btn_back)
        val magicDotMenu = findViewById<MagicDotMenuView>(R.id.magic_dot_menu)
        toolbarTitle = findViewById(R.id.tv_agent_name)
        toolbarTitle.text = friendName ?: friendId
        toolbarTitle.setOnLongClickListener { if (isAuthenticated) showRenameDialog(); true }
        
        btnBack.setOnClickListener { if (isSettingsVisible && isAuthenticated) toggleSettings() else leave() }
        magicDotMenu.onVoiceCall = { launchOutgoingCall("audio") }
        magicDotMenu.onVideoCall = { launchOutgoingCall("video") }
        magicDotMenu.onSettings = { if (isAuthenticated) toggleSettings() else checkAuthRequirement() }

        AnimationUtils.applyIosScaleEffect(btnBack)
        setupCallBar()

        rvMessages = findViewById(R.id.rv_messages)
        fabScrollToBottom = findViewById(R.id.fab_scroll_to_bottom)
        fabScrollToBottom.backgroundTintList =
            ColorStateList.valueOf(com.example.vanish.ui.VanishTheme.color(this, R.attr.vanishRaisedColor))
        fabScrollToBottom.setOnClickListener { if (messages.isNotEmpty()) scrollTo(messages.size - 1) { fabScrollToBottom.hide() } }
        adapter = ChatAdapter(messages, contact)
        rvMessages.layoutManager = LinearLayoutManager(this)
        rvMessages.adapter = adapter
        rvMessages.itemAnimator = ChatMessageItemAnimator()
        rvMessages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                // Only the user's finger: the keyboard and new messages also move the list.
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) adapter.coverForScroll()
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (fabScrollToBottom.isShown && !isJumping && !recyclerView.canScrollVertically(1)) fabScrollToBottom.hide()
                if (isJumping || dy >= 0 || recyclerView.height == 0 || recyclerView.scrollState == RecyclerView.SCROLL_STATE_IDLE) return
                watch { scrolledBack(-dy.toFloat() / recyclerView.height, SystemClock.uptimeMillis()) }
            }
        })

        lifecycleScope.launch {
            contact = ContactStorage.getContacts(this@ChatActivity).find { it.id == friendId }
            adapter.setContact(contact)
            contact?.let {
                maxMessages = it.maxMessages
                vanishRate = it.vanishRate
                privacyMode = it.forcePrivacy
                coverStyle = it.privacyStyle
                updateBlurToggleUi()
                tempMaxMessages = it.maxMessages
                tempVanishRate = it.vanishRate
            }
            isContactLoaded = true
            checkAuthRequirement()
        }

        fabScrollToBottom.visibility = View.GONE

        val replyBar = findViewById<View>(R.id.ll_reply_preview)
        val replySenderView = findViewById<TextView>(R.id.tv_reply_sender)
        val replyTextView = findViewById<TextView>(R.id.tv_reply_preview)

        findViewById<View>(R.id.btn_cancel_reply).setOnClickListener {
            pendingReplySnippet = null
            pendingReplySender = null
            pendingReplyId = null
            replySenderView.text = ""
            replyTextView.text = ""
            replyBar.visibility = View.GONE
        }

        MessageSwipeHelper(
            list = rvMessages,
            canSwipe = { isAuthenticated && infoDialog?.isShowing != true },
            isFromMe = { position ->
                if (position in 0 until adapter.itemCount) adapter.getMessageAt(position).fromMe else false
            },
            onReply = { position ->
                if (position in 0 until adapter.itemCount) {
                    val message = adapter.getMessageAt(position)
                    val raw = message.decryptedCache
                        ?: VanishEngine.getInstance(this@ChatActivity).decryptStoredMessage(message)
                    val clean = ReplyMessageHelper.buildSnippet(raw)
                    val who = if (message.fromMe) "You" else (friendName ?: "Peer")
                    pendingReplySnippet = clean
                    pendingReplySender = who
                    pendingReplyId = message.messageId
                    isPendingReplyCovered = message.isBlurred == true
                    replySenderView.visibility = View.GONE
                    replyTextView.text = if (adapter.isCovered(message)) ReplyMessageHelper.HIDDEN_QUOTE else clean
                    if (replyBar.visibility != View.VISIBLE) {
                        replyBar.alpha = 0f
                        replyBar.translationY = 12f
                        replyBar.visibility = View.VISIBLE
                        replyBar.animate()
                            .alpha(1f)
                            .translationY(0f)
                            .setDuration(180L)
                            .start()
                    }
                    hideSystemIme()
                    val inputBox = findViewById<EditText>(R.id.et_message)
                    inputBox.requestFocus()
                    findViewById<com.example.vanish.ui.VanishSecureKeyboardView>(R.id.vanish_secure_keyboard).show()
                }
            },
            onDelete = { position ->
                if (position in 0 until adapter.itemCount) {
                    val message = adapter.getMessageAt(position)
                    ChatImageCache.evict(message.messageId)
                    deletingIds.add(message.messageId)
                    adapter.removeMessage(position)
                    deleteForGood(message)
                }
            }
        )

        val input = findViewById<EditText>(R.id.et_message)
        val secureKeyboard = findViewById<com.example.vanish.ui.VanishSecureKeyboardView>(R.id.vanish_secure_keyboard)
        input.showSoftInputOnFocus = false
        secureKeyboard.attachTo(input)
        secureKeyboard.onRhythm = { gapMs, heldMs -> if (!isSettingsVisible) watch { letter(gapMs, heldMs) } }
        // While the keyboard or a longer draft takes room, the messages move up with it instead of being covered.
        rvMessages.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            val lost = (oldBottom - oldTop) - (bottom - top)
            if (lost > 0 && oldBottom > oldTop) rvMessages.scrollBy(0, lost)
        }
        input.setOnClickListener {
            hideSystemIme()
            secureKeyboard.show()
            rvMessages.post {
                if (messages.isNotEmpty()) rvMessages.scrollToPosition(messages.size - 1)
            }
        }
        input.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                hideSystemIme()
                secureKeyboard.show()
                rvMessages.post {
                    if (messages.isNotEmpty()) rvMessages.scrollToPosition(messages.size - 1)
                }
            }
        }
        val btnSend = findViewById<ImageView>(R.id.iv_send)
        val btnAttachImage = findViewById<ImageButton>(R.id.btn_attach_image)
        btnAttachImage.setOnClickListener {
            if (!isAuthenticated) {
                checkAuthRequirement()
                return@setOnClickListener
            }
            lifecycleScope.launch {
                val engine = VanishEngine.getInstance(this@ChatActivity)
                val hasSession = withContext(Dispatchers.IO) { engine.hasSession(friendId) }
                if (!hasSession) {
                    if (!SocketHandler.isConnected() || !SocketHandler.isAuthenticated()) {
                        Toast.makeText(this@ChatActivity, "Connect to relay server first.", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@ChatActivity, "Identity key missing. Syncing...", Toast.LENGTH_SHORT).show()
                        fetchAndSaveFriendKey(friendId, btnAttachImage)
                    }
                } else {
                    pickerLaunchedAtMs = SystemClock.elapsedRealtime()
                    pickImageLauncher.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                }
            }
        }
        AnimationUtils.applyIosScaleEffect(btnAttachImage)

        btnSend.setOnClickListener {
            if (!isAuthenticated) {
                checkAuthRequirement()
                return@setOnClickListener
            }
            val text = input.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener

            btnSend.isEnabled = false
            // Re-fetch contact/session state off the Main thread to use Double Ratchet v2
            lifecycleScope.launch {
                val engine = VanishEngine.getInstance(this@ChatActivity)
                val hasSession = withContext(Dispatchers.IO) { engine.hasSession(friendId) }
                if (!hasSession) {
                    if (!SocketHandler.isConnected() || !SocketHandler.isAuthenticated()) {
                        btnSend.isEnabled = true
                        Toast.makeText(this@ChatActivity, "Connect to relay server first.", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@ChatActivity, "Identity key missing. Syncing...", Toast.LENGTH_SHORT).show()
                        fetchAndSaveFriendKey(friendId, btnSend)
                    }
                } else {
                    sendEncryptedMessage(text, input, btnSend)
                }
            }
        }

        val blurToggleButton = findViewById<ImageButton>(R.id.btn_blur_toggle)
        blurToggleButton.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            setCover(cover.next())
        }
        // Long press: the name of every type. Tapping a name picks it directly.
        coverMenu = PrivacyCoverMenu(
            anchor = blurToggleButton,
            overlay = findViewById(R.id.chat_root_layout),
            current = { cover },
            onSelected = ::setCover
        )

        input.doAfterTextChanged { text ->
            val hasText = text?.isNotBlank() == true
            Typing.textChanged(this, friendId, hasText)
            listOf<View>(blurToggleButton, btnSend).forEach { actionView ->
                if (hasText) {
                    if (actionView.visibility != View.VISIBLE) {
                        actionView.animate().cancel()
                        actionView.alpha = 0f
                        actionView.scaleX = 0.8f
                        actionView.scaleY = 0.8f
                        actionView.visibility = View.VISIBLE
                        actionView.animate()
                            .alpha(if (actionView === blurToggleButton && !privacyMode) 0.75f else 1f)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(Motion.FAST)
                            .start()
                    }
                } else {
                    actionView.animate().cancel()
                    actionView.visibility = View.GONE
                    coverMenu.close()
                }
            }
        }
        
        setupIntegratedSettings()
        applyThemeToUi()
    }
    
    /** Shows a running call with this person in the top bar, see [CallBarView]. */
    private fun setupCallBar() {
        val bar = findViewById<CallBarView>(R.id.call_bar)
        bar.header = findViewById(R.id.dynamic_chat_header)
        bar.setName(friendName ?: friendId)
        bar.onOpenCall = ::openCall
        bar.onBack = { if (isSettingsVisible && isAuthenticated) toggleSettings() else leave() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    combine(CallManager.state, CallManager.isCameraEnabled) { state, isCameraOn -> state to isCameraOn }
                        .collectLatest { (state, isCameraOn) ->
                            val wasShown = bar.mode != CallBarMode.NONE
                            val mode = CallBarMode.of(state, CallManager.isVideo(), CallManager.currentPeerId() == friendId, wasShown)
                            if (mode != CallBarMode.NONE && !wasShown) findViewById<MagicDotMenuView>(R.id.magic_dot_menu).collapse()
                            bar.setName(toolbarTitle.text)
                            bar.show(mode, isCameraOn)
                            volumeControlStream =
                                if (mode == CallBarMode.NONE) AudioManager.USE_DEFAULT_STREAM_TYPE else AudioManager.STREAM_VOICE_CALL
                            if (mode == CallBarMode.ENDED) {
                                delay(CALL_ENDED_NOTICE_MS)
                                bar.show(CallBarMode.NONE, isCameraOn)
                                volumeControlStream = AudioManager.USE_DEFAULT_STREAM_TYPE
                            }
                        }
                } finally {
                    bar.stop()
                }
            }
        }
    }

    private fun openCall() {
        if (!CallManager.isCallActive()) return
        startActivity(
            CallActivity.returnIntent(this),
            android.app.ActivityOptions.makeCustomAnimation(this, android.R.anim.fade_in, android.R.anim.fade_out).toBundle()
        )
    }

    /** During a call its screen may be right below this one, but leaving a chat always leads to the chat list. */
    private fun leave() {
        if (!CallManager.isCallActive()) return finishAfterTransition()
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        finish()
    }

    private fun launchOutgoingCall(mediaType: String) {
        if (CallManager.isCallActive() && CallManager.state.value != CallManager.CallState.INCOMING_RINGING) {
            Toast.makeText(this, "You're already in a call", Toast.LENGTH_SHORT).show()
            return openCall()
        }
        lifecycleScope.launch {
            val engine = VanishEngine.getInstance(this@ChatActivity)
            val hasSession = withContext(Dispatchers.IO) { engine.hasSession(friendId) }
            if (!hasSession) {
                Toast.makeText(this@ChatActivity, "Secure session not ready.", Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (!SocketHandler.isAuthenticated()) {
                Toast.makeText(this@ChatActivity, "Connecting to relay server...", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val callIntent = Intent(this@ChatActivity, CallActivity::class.java).apply {
                putExtra(CallActivity.EXTRA_IS_INCOMING, false)
                putExtra(CallActivity.EXTRA_PEER_ID, friendId)
                putExtra(CallActivity.EXTRA_PEER_NAME, friendName ?: friendId)
                putExtra(CallActivity.EXTRA_MEDIA_TYPE, mediaType)
            }
            startActivity(callIntent)
        }
    }

    private fun handlePickedImage(uri: Uri) {
        val btnAttachImage = findViewById<ImageButton>(R.id.btn_attach_image)
        val input = findViewById<EditText>(R.id.et_message)
        btnAttachImage.isEnabled = false

        // App-wide scope: leaving the chat right after picking a photo must not drop it.
        VanishApp.scope.launch {
            try {
                val engine = VanishEngine.getInstance(this@ChatActivity)
                if (!engine.hasSession(friendId)) {
                    withContext(Dispatchers.Main) {
                        btnAttachImage.isEnabled = true
                        Toast.makeText(this@ChatActivity, "Secure session not ready.", Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }
                val compressedJpeg = EncryptedMediaHelper.compressAndStripExif(applicationContext, uri)
                val b64 = EncryptedMediaHelper.encodeBase64(compressedJpeg)
                if (!EncryptedMediaHelper.isPayloadSizeSafe(b64)) {
                    withContext(Dispatchers.Main) {
                        btnAttachImage.isEnabled = true
                        Toast.makeText(this@ChatActivity, "Image too large after compression.", Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }
                val wrapped = GhostBurstProtocol.wrapImagePayload(b64)
                withContext(Dispatchers.Main) {
                    sendEncryptedMessage(wrapped, input, btnAttachImage)
                }
            } catch (e: Exception) {
                Log.e("Vanish_Media", "Image compress/send failed: ${e.message}")
                withContext(Dispatchers.Main) {
                    btnAttachImage.isEnabled = true
                    Toast.makeText(this@ChatActivity, e.message ?: "Failed to attach image", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showEncryptedImageDialog(context: Context, payloadText: String) {
        val b64 = GhostBurstProtocol.extractImageB64(payloadText) ?: return
        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                EncryptedMediaHelper.decodeImageBytes(b64)
            }
            if (isFinishing || isDestroyed || !isAuthenticated) return@launch
            if (bitmap == null) {
                Toast.makeText(context, "Unable to decode encrypted photo.", Toast.LENGTH_SHORT).show()
                return@launch
            }

            val density = context.resources.displayMetrics.density
            fun dp(v: Float): Int = (v * density).toInt()

            val dialog = android.app.Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
            dialog.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.BLACK))
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                if (CustomizationStorage.isStealthModeEnabled(context)) {
                    setFlags(
                        WindowManager.LayoutParams.FLAG_SECURE,
                        WindowManager.LayoutParams.FLAG_SECURE
                    )
                }
            }

            val root = FrameLayout(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setBackgroundColor(Color.BLACK)
            }

            val imageView = ImageView(context).apply {
                setImageBitmap(bitmap)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(Color.BLACK)
            }
            root.addView(
                imageView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )

            val drawingOverlay = DrawingOverlayView(context).apply {
                setDrawingEnabled(false)
            }
            root.addView(
                drawingOverlay,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )

            fun makeCircleBg(fillColor: Int, strokeColor: Int = Color.TRANSPARENT, strokeWidthDp: Float = 0f): GradientDrawable {
                return GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(fillColor)
                    if (strokeWidthDp > 0f) {
                        setStroke(dp(strokeWidthDp), strokeColor)
                    }
                }
            }

            val btnClose = ImageButton(context).apply {
                setImageResource(R.drawable.ic_viewer_close)
                background = makeCircleBg(0x66000000)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                contentDescription = null
                setOnClickListener { dialog.dismiss() }
            }
            val closeParams = FrameLayout.LayoutParams(dp(40f), dp(40f)).apply {
                gravity = Gravity.TOP or Gravity.START
                setMargins(dp(16f), dp(16f), 0, 0)
            }
            root.addView(btnClose, closeParams)

            val topRightRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val btnUndo = ImageButton(context).apply {
                setImageResource(R.drawable.ic_draw_undo)
                background = makeCircleBg(0x66000000)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                contentDescription = null
                visibility = View.GONE
                setOnClickListener { drawingOverlay.undo() }
            }
            topRightRow.addView(
                btnUndo,
                LinearLayout.LayoutParams(dp(40f), dp(40f)).apply {
                    marginEnd = dp(10f)
                }
            )

            var isDrawing = false
            val btnPencil = ImageButton(context).apply {
                setImageResource(R.drawable.ic_draw_pencil)
                background = makeCircleBg(0x66000000)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                contentDescription = null
            }
            topRightRow.addView(btnPencil, LinearLayout.LayoutParams(dp(40f), dp(40f)))

            val topRightParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                setMargins(0, dp(16f), dp(16f), 0)
            }
            root.addView(topRightRow, topRightParams)

            val btnSendDoodle = ImageButton(context).apply {
                setImageResource(R.drawable.ic_send)
                background = makeCircleBg(0xFFFFFFFF.toInt())
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                imageTintList = ColorStateList.valueOf(0xFF111215.toInt())
                elevation = dp(6f).toFloat()
                contentDescription = "Send edited image"
                visibility = View.GONE
            }
            val sendDoodleParams = FrameLayout.LayoutParams(dp(48f), dp(48f)).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                setMargins(0, 0, dp(20f), dp(22f))
            }
            root.addView(btnSendDoodle, sendDoodleParams)

            drawingOverlay.onStrokeCountChanged = { count ->
                val hasStrokes = count > 0
                btnUndo.visibility = if (hasStrokes) View.VISIBLE else View.GONE
                if (hasStrokes && btnSendDoodle.visibility != View.VISIBLE) {
                    btnSendDoodle.alpha = 0f
                    btnSendDoodle.scaleX = 0.75f
                    btnSendDoodle.scaleY = 0.75f
                    btnSendDoodle.visibility = View.VISIBLE
                    btnSendDoodle.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(150L)
                        .start()
                } else if (!hasStrokes) {
                    btnSendDoodle.visibility = View.GONE
                }
            }

            btnSendDoodle.setOnClickListener {
                if (!drawingOverlay.hasStrokes()) return@setOnClickListener
                val viewW = imageView.width.coerceAtLeast(1)
                val viewH = imageView.height.coerceAtLeast(1)
                val composite = android.graphics.Bitmap.createBitmap(
                    viewW,
                    viewH,
                    android.graphics.Bitmap.Config.ARGB_8888
                )
                val canvas = android.graphics.Canvas(composite)
                canvas.drawColor(Color.BLACK)
                imageView.draw(canvas)
                drawingOverlay.draw(canvas)

                btnSendDoodle.isEnabled = false
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val compressed = EncryptedMediaHelper.compressBitmapUnderCap(composite)
                        if (!composite.isRecycled) composite.recycle()
                        val outB64 = EncryptedMediaHelper.encodeBase64(compressed)
                        if (!EncryptedMediaHelper.isPayloadSizeSafe(outB64)) {
                            withContext(Dispatchers.Main) {
                                btnSendDoodle.isEnabled = true
                                Toast.makeText(context, "Image too large to send.", Toast.LENGTH_SHORT).show()
                            }
                            return@launch
                        }
                        val wrapped = GhostBurstProtocol.wrapImagePayload(outB64)
                        withContext(Dispatchers.Main) {
                            dialog.dismiss()
                            sendEncryptedMessage(
                                wrapped,
                                findViewById(R.id.et_message),
                                findViewById(R.id.btn_attach_image)
                            )
                        }
                    } catch (e: Exception) {
                        if (!composite.isRecycled) composite.recycle()
                        withContext(Dispatchers.Main) {
                            btnSendDoodle.isEnabled = true
                            Toast.makeText(context, e.message ?: "Failed to send image", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }

            val paletteColors = intArrayOf(
                0xFFF5F7FA.toInt(), // Crisp Ivory White
                0xFFFF5A5F.toInt(), // Electric Coral
                0xFFB6F059.toInt()  // Acid Lime
            )
            var selectedColorIndex = 0
            drawingOverlay.setStrokeColor(paletteColors[selectedColorIndex])

            val palettePill = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(99f).toFloat()
                    setColor(0x99181A1F.toInt())
                }
                visibility = View.GONE
            }

            val dotViews = mutableListOf<View>()
            fun refreshPaletteSelection() {
                dotViews.forEachIndexed { idx, dot ->
                    val isSelected = idx == selectedColorIndex
                    dot.background = if (isSelected) {
                        makeCircleBg(paletteColors[idx], Color.WHITE, 2.2f)
                    } else {
                        makeCircleBg(paletteColors[idx])
                    }
                    dot.animate()
                        .scaleX(if (isSelected) 1.18f else 1f)
                        .scaleY(if (isSelected) 1.18f else 1f)
                        .setDuration(120L)
                        .start()
                }
            }

            paletteColors.forEachIndexed { index, color ->
                val dot = View(context).apply {
                    setOnClickListener {
                        selectedColorIndex = index
                        drawingOverlay.setStrokeColor(color)
                        refreshPaletteSelection()
                    }
                }
                val lp = LinearLayout.LayoutParams(dp(28f), dp(28f)).apply {
                    if (index < paletteColors.lastIndex) marginEnd = dp(14f)
                }
                dotViews.add(dot)
                palettePill.addView(dot, lp)
            }
            refreshPaletteSelection()

            val paletteParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(28f)
            }
            root.addView(palettePill, paletteParams)

            btnPencil.setOnClickListener {
                isDrawing = !isDrawing
                drawingOverlay.setDrawingEnabled(isDrawing)
                btnPencil.background = if (isDrawing) {
                    makeCircleBg(0x992C2C2E.toInt(), Color.WHITE, 1.5f)
                } else {
                    makeCircleBg(0x66000000)
                }
                btnPencil.imageTintList = ColorStateList.valueOf(
                    if (isDrawing) paletteColors[selectedColorIndex] else Color.WHITE
                )
                palettePill.visibility = if (isDrawing) View.VISIBLE else View.GONE
            }

            ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                (btnClose.layoutParams as FrameLayout.LayoutParams).apply {
                    topMargin = bars.top + dp(16f)
                    leftMargin = bars.left + dp(16f)
                }
                (topRightRow.layoutParams as FrameLayout.LayoutParams).apply {
                    topMargin = bars.top + dp(16f)
                    rightMargin = bars.right + dp(16f)
                }
                (palettePill.layoutParams as FrameLayout.LayoutParams).apply {
                    bottomMargin = bars.bottom + dp(28f)
                }
                root.requestLayout()
                insets
            }

            dialog.setOnDismissListener {
                imageView.setImageDrawable(null)
                if (imageDialog === dialog) imageDialog = null
            }
            dialog.setContentView(root)
            imageDialog = dialog
            ScreenShield.protect(dialog)
            dialog.show()
        }
    }

    private fun sendEncryptedMessage(text: String, input: EditText, viewToEnable: View) {
        val replyQuote = pendingReplySnippet
        val replySender = pendingReplySender ?: ""
        val isImagePayload = GhostBurstProtocol.isImagePayload(text)
        val wireText = if (replyQuote != null && !isImagePayload) {
            // The quote would show what the other message covers, unless this one is covered too.
            val quote = if (isPendingReplyCovered && !privacyMode) ReplyMessageHelper.HIDDEN_QUOTE else replyQuote
            ReplyMessageHelper.formatOutgoingReply(replySender, quote, text, pendingReplyId)
        } else {
            text
        }
        // Uploaded photos appear directly in chat (no hidden privacy placeholder)
        val effectiveBlur = if (isImagePayload) false else privacyMode
        // Fixed now: pressing the eye button later only changes the messages after this one.
        val sentCover = if (effectiveBlur) coverStyle else Contact.COVER_BLUR

        pendingReplySnippet = null
        pendingReplySender = null
        pendingReplyId = null
        runOnUiThread {
            findViewById<TextView>(R.id.tv_reply_sender)?.text = ""
            findViewById<TextView>(R.id.tv_reply_preview)?.text = ""
            findViewById<View>(R.id.ll_reply_preview)?.visibility = View.GONE
        }

        val newId = UUID.randomUUID().toString().replace("-", "").take(16)
        val engine = VanishEngine.getInstance(this)
        val appContext = applicationContext
        val peerId = friendId
        val limit = maxMessages
        // Clear the box right away, so anything typed while this message is being encrypted is kept.
        if (!isImagePayload) input.setText("")
        viewToEnable.isEnabled = true

        fun reportNotSent(reason: String) {
            VanishApp.scope.launch(Dispatchers.Main) {
                Toast.makeText(appContext, "Not sent: $reason", Toast.LENGTH_SHORT).show()
                if (!isImagePayload && !isDestroyed && input.text.isNullOrEmpty()) {
                    input.setText(text)
                    input.setSelection(input.text.length)
                }
            }
        }

        // App-wide scope: once encrypted, a message must be stored and sent even if the chat is closed.
        VanishApp.scope.launch {
            try {
                // Double Ratchet v2 wire envelope (XChaCha20-Poly1305 + 256B padding + strict AAD)
                val envelope = engine.encryptOutgoingMessage(
                    peerId, CoverMark.add(wireText, sentCover == Contact.COVER_WORD), newId, effectiveBlur
                )
                val bundleToSend = if (engine.shouldIncludeSenderBundle(peerId)) {
                    engine.getMyIdentityBundle()
                } else {
                    null
                }
                // Hardware-backed Tink AEAD for local Room storage bound to row metadata AAD
                val sentMsg = Message(
                    text = engine.encryptForLocalStorage(wireText, peerId, newId, true),
                    fromMe = true,
                    messageId = newId,
                    creationTime = envelope.timestampMs,
                    isBlurred = effectiveBlur,
                    coverStyle = sentCover,
                    friendId = peerId,
                    senderPublicKey = envelope.senderEd25519PubB64,
                    isEncrypted = true
                )
                // Offline or not, the message is safe from here on: the outbox sends it as soon as it can.
                Outbox.enqueue(appContext, envelope, bundleToSend, sentMsg, limit)
            } catch (e: Exception) {
                Log.e("Vanish_Security", "Send failed: ${e.javaClass.simpleName}")
                reportNotSent(e.message ?: "encryption error")
                return@launch
            }
            // Only moves the chat up in the list. If it fails, the message still counts as sent.
            runCatching { ContactStorage.updateInteraction(appContext, peerId) }
        }
    }

    private fun fetchAndSaveFriendKey(friendId: String, viewToEnable: View) {
        SocketHandler.fetchIdentityBundle(friendId) { bundle ->
            lifecycleScope.launch {
                if (bundle == null) {
                    viewToEnable.isEnabled = true
                    Toast.makeText(this@ChatActivity, "Failed to fetch signed identity bundle.", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val engine = VanishEngine.getInstance(this@ChatActivity)
                try {
                    val pinned = withContext(Dispatchers.IO) {
                        val p = engine.pairWithBundle(bundle, trustLevel = TrustState.UNVERIFIED_TOFU)
                        ContactStorage.updateContactKey(this@ChatActivity, friendId, bundle.ed25519PublicKeyB64)
                        p
                    }
                    contact = ContactStorage.getContacts(this@ChatActivity).find { it.id == friendId }
                    adapter.setContact(contact)
                    viewToEnable.isEnabled = true
                    Toast.makeText(this@ChatActivity, "Paired (Safety # ready). You can send.", Toast.LENGTH_SHORT).show()
                } catch (e: IdentityKeyChangedException) {
                    viewToEnable.isEnabled = true
                    if (isFinishing || isDestroyed) return@launch
                    SecureKeyboardHelper.show(MaterialAlertDialogBuilder(this@ChatActivity)
                        .setTitle("Security Alert: Key Changed")
                        .setMessage("The identity key for ${friendName ?: friendId} changed. This could mean they reinstalled Vanish or someone is attempting a MITM attack. Only approve if you verified them in person.")
                        .setNegativeButton("Block", null)
                        .setPositiveButton("Approve New Key") { _, _ ->
                            lifecycleScope.launch(Dispatchers.IO) {
                                engine.approveKeyChange(bundle, TrustState.UNVERIFIED_TOFU)
                                ContactStorage.updateContactKey(this@ChatActivity, friendId, bundle.ed25519PublicKeyB64)
                            }
                        })
                } catch (e: Exception) {
                    viewToEnable.isEnabled = true
                    Toast.makeText(this@ChatActivity, "Rejected invalid identity bundle.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun isLockedChat() =
        contact?.biometricLock == true && CustomizationStorage.isContactBiometricsEnabled(this)

    private fun checkAuthRequirement() {
        if (!isContactLoaded || AppLock.isLocked(this)) return
        if (isAuthenticated || !isLockedChat()) {
            onUnlocked()
            return
        }
        setContentHidden(true)
        if (!isInForeground || isAuthPromptShowing) return
        if (!DeviceAuth.isAvailable(this)) {
            DeviceAuth.showSetupHint(this)
            finishAfterTransition()
            return
        }
        isAuthPromptShowing = true
        DeviceAuth.prompt(
            activity = this,
            title = "Guard",
            subtitle = if (isGuardAlarm) "Still you?" else "Confirm it's you",
            onError = { code ->
                isAuthPromptShowing = false
                // Cancelled by the system because we left the screen: ask again on return.
                if (code != BiometricPrompt.ERROR_CANCELED || isInForeground) finishAfterTransition()
            }
        ) {
            isAuthPromptShowing = false
            guard.verified(afterAlarm = isGuardAlarm)
            isGuardAlarm = false
            onUnlocked()
        }
    }

    private fun onUnlocked() {
        isAuthenticated = true
        setContentHidden(false)
        startConversation()
        startGuard()
    }

    private fun isGuarding() = isAuthenticated && isInForeground && isLockedChat()

    private fun startGuard() {
        if (!isGuarding()) return
        lastTouchMs = SystemClock.uptimeMillis()
        handler.removeCallbacks(leftOpenCheck)
        handler.postDelayed(leftOpenCheck, GuardWatch.AWAY_MS)
        if (isGuardLoaded) return
        lifecycleScope.launch {
            val habits = withContext(Dispatchers.IO) { GuardStorage.load(applicationContext) }
            if (isGuardLoaded) return@launch
            if (habits != null) guard.load(habits)
            isGuardLoaded = true
        }
    }

    private inline fun watch(isSuspicious: GuardWatch.() -> Boolean) {
        // Asked a moment later, so the touch that gave it away is finished first.
        if (isGuardLoaded && isGuarding() && guard.isSuspicious()) handler.post { askAgain() }
    }

    /** Covers the chat and asks for the fingerprint. Whatever was typed stays in the message box. */
    private fun askAgain() {
        if (!isGuarding()) return
        isGuardAlarm = true
        isAuthenticated = false
        activeFriendId = null // messages that arrive now are announced again
        findViewById<com.example.vanish.ui.VanishSecureKeyboardView>(R.id.vanish_secure_keyboard)?.hide(immediate = true)
        coverMenu.close(immediate = true)
        checkAuthRequirement()
    }

    /** Otherwise whoever holds an open chat could simply switch its guard off. */
    private fun confirmGuardOff(switch: VerticalVanishSwitch) {
        if (isAuthPromptShowing) return
        isAuthPromptShowing = true
        DeviceAuth.prompt(
            activity = this,
            title = "Turn off Guard",
            subtitle = "Confirm it's you",
            onError = {
                isAuthPromptShowing = false
                if (isInForeground && !isAuthenticated) checkAuthRequirement()
            }
        ) {
            isAuthPromptShowing = false
            switch.isChecked = false
            saveChatSetting { it.copy(biometricLock = false) }
            onUnlocked()
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        lastTouchMs = event.eventTime
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val area = android.graphics.Rect()
                val isInList = ::rvMessages.isInitialized && rvMessages.getGlobalVisibleRect(area) &&
                    area.contains(event.x.toInt(), event.y.toInt())
                swipeStartMs = if (isInList && !isSettingsVisible) event.eventTime else 0L
                swipeStart[0] = event.x
                swipeStart[1] = event.y
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> swipeStartMs = 0L
            MotionEvent.ACTION_UP -> if (swipeStartMs != 0L) {
                val down = abs(event.y - swipeStart[1])
                if (down > 2 * abs(event.x - swipeStart[0])) {
                    watch { swipe(event.eventTime - swipeStartMs, down / resources.displayMetrics.density) }
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    /** Hides everything private: messages, composer, settings panel and an open photo. */
    private fun setContentHidden(hidden: Boolean) {
        findViewById<View>(R.id.chat_vault_container).visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        findViewById<View>(R.id.ll_input).visibility = when {
            hidden -> View.INVISIBLE
            isSettingsVisible -> View.GONE
            else -> View.VISIBLE
        }
        if (hidden) {
            imageDialog?.dismiss()
            infoDialog?.dismiss()
            ChatImageCache.clear()
        }
    }

    /** Off the main thread, so the message can leave the screen smoothly, and finished even if the chat is closed. */
    private fun deleteForGood(message: Message) {
        val dao = database.messageDao()
        val peerId = friendId
        VanishApp.scope.launch {
            try {
                dao.deleteMessage(message.messageId)
                if (message.fromMe) SocketHandler.deleteMessage(peerId, message.messageId)
            } catch (e: Exception) {
                Log.e("Vanish_Security", "Deleting failed: ${e.javaClass.simpleName}")
                runOnUiThread { deletingIds.remove(message.messageId) } // shown again with the next update
            }
        }
    }

    /** Tells the sender their messages were read, but only while they really are on screen. */
    private fun markChatRead() {
        if (!isInForeground || !isAuthenticated || !isDbReady) return
        val app = applicationContext
        val peerId = friendId
        val dao = database.messageDao()
        MessageNotifier.clear(app, peerId)
        VanishApp.scope.launch {
            try {
                if (dao.markRead(peerId, System.currentTimeMillis()) > 0) Receipts.send(app, peerId)
            } catch (e: Exception) {
                Log.e("Vanish_Receipts", "Marking as read failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /** Takes the user from a reply to the message it answers. */
    private fun jumpToOriginal(replyId: String, reply: ReplyMessageHelper.ParsedReply) {
        if (!isAuthenticated || isJumping) return
        val replyAt = messages.indexOfFirst { it.messageId == replyId }
        if (replyAt < 0) return
        val engine = VanishEngine.getInstance(this)
        val target = ReplyMessageHelper.findOriginal(reply, replyAt, messages.map { it.messageId }) { at ->
            messages[at].decryptedCache ?: engine.decryptStoredMessage(messages[at]).also { messages[at].decryptedCache = it }
        }
        if (target < 0) {
            Toast.makeText(this, "That message is gone", Toast.LENGTH_SHORT).show()
            return
        }
        val targetId = messages[target].messageId
        scrollTo(target) {
            // Asked again, because messages may have come or gone on the way.
            val at = messages.indexOfFirst { it.messageId == targetId }
            (rvMessages.findViewHolderForAdapterPosition(at) as? ChatAdapter.MessageViewHolder)?.flash()
            if (rvMessages.canScrollVertically(1)) fabScrollToBottom.show()
        }
    }

    /** Brings a message to the middle of the list. From far away it jumps most of the way, so it always arrives quickly. */
    private fun scrollTo(position: Int, onArrived: () -> Unit) {
        val layout = rvMessages.layoutManager as? LinearLayoutManager ?: return
        rvMessages.stopScroll()
        adapter.coverAll()
        isJumping = true
        val first = layout.findFirstVisibleItemPosition()
        val last = layout.findLastVisibleItemPosition()
        if (position < first - GLIDE_ROWS) layout.scrollToPositionWithOffset(position + GLIDE_ROWS, 0)
        else if (position > last + GLIDE_ROWS) layout.scrollToPositionWithOffset(position - GLIDE_ROWS, 0)
        rvMessages.post {
            if (position !in messages.indices) {
                isJumping = false
                return@post
            }
            val scroller = object : LinearSmoothScroller(this) {
                override fun calculateDtToFit(viewStart: Int, viewEnd: Int, boxStart: Int, boxEnd: Int, snap: Int): Int =
                    // A message taller than the list shows its beginning.
                    if (viewEnd - viewStart > boxEnd - boxStart) boxStart - viewStart
                    else (boxStart + boxEnd) / 2 - (viewStart + viewEnd) / 2

                override fun calculateSpeedPerPixel(metrics: DisplayMetrics): Float = GLIDE_MS_PER_INCH / metrics.densityDpi

                override fun onStop() {
                    super.onStop()
                    rvMessages.post {
                        isJumping = false
                        if (!isDestroyed) onArrived()
                    }
                }
            }
            scroller.targetPosition = position
            layout.startSmoothScroll(scroller)
        }
    }

    /** Shows when a sent message was delivered and read, or when a received one came in. */
    private fun showMessageInfo(messageId: String, bubble: View, text: CharSequence, photo: android.graphics.Bitmap?) {
        val message = messages.firstOrNull { it.messageId == messageId } ?: return
        if (isFinishing || isDestroyed || !isInForeground || !isAuthenticated || infoDialog?.isShowing == true) return
        bubble.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
        infoDialog = MessageInfoDialog(this, findViewById(R.id.chat_root_layout), bubble, message, text, photo,
            if (!isForceRead) null else if (message.fromMe) forceReadMine else forceReadTheirs).apply {
            bind(message)
            show()
        }
    }

    private fun startConversation() {
        if (!isAuthenticated || !isDbReady) return
        if (isInForeground) activeFriendId = friendId
        enforceMessageLimit()
        markChatRead()
        if (messagesObserverRegistered) {
            scheduleVanishTasks()
            return
        }
        messagesObserverRegistered = true
        val engine = VanishEngine.getInstance(this)
        val decryptedMessages = database.messageDao().getMessagesForFriend(friendId).map { stored ->
            stored.forEach { message ->
                message.decryptedCache = plaintextById.getOrPut(message.messageId) { engine.decryptStoredMessage(message) }
            }
            plaintextById.keys.retainAll(stored.mapTo(HashSet()) { it.messageId })
            stored
        }.combine(database.messageDao().observeOutboxIds(friendId)) { stored, waiting ->
            // Copies, because the list on screen still holds the previous objects.
            stored.map { message ->
                message.copy().also {
                    it.decryptedCache = message.decryptedCache
                    it.isWaiting = message.messageId in waiting
                }
            }
        }.flowOn(Dispatchers.Default)
        decryptedMessages.asLiveData().observe(this) { storedMessages ->
            // A swiped message may still be in the database for a moment. It must not flash back.
            deletingIds.retainAll(storedMessages.mapTo(HashSet()) { it.messageId })
            val fetchedMessages = storedMessages.filter { it.messageId !in deletingIds }
            val oldSize = messages.size
            val wasAtBottom = !rvMessages.canScrollVertically(1)
            val addedNew = fetchedMessages.size > oldSize
            val newestFromMe = fetchedMessages.lastOrNull()?.fromMe == true
            val diffResult = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = messages.size
                override fun getNewListSize() = fetchedMessages.size
                override fun areItemsTheSame(oldPos: Int, newPos: Int) = messages[oldPos].messageId == fetchedMessages[newPos].messageId
                override fun areContentsTheSame(oldPos: Int, newPos: Int) =
                    messages[oldPos] == fetchedMessages[newPos] && messages[oldPos].isWaiting == fetchedMessages[newPos].isWaiting
                override fun getChangePayload(oldPos: Int, newPos: Int): Any? =
                    if (messages[oldPos].content() == fetchedMessages[newPos].content()) STATUS_CHANGED else null
            })
            // Drop decrypted images of messages that were trimmed, vanished or remotely deleted.
            val remainingIds = fetchedMessages.mapTo(HashSet()) { it.messageId }
            messages.forEach { if (it.messageId !in remainingIds) ChatImageCache.evict(it.messageId) }
            messages.clear()
            messages.addAll(fetchedMessages)
            diffResult.dispatchUpdatesTo(adapter)
            if (messages.any { !it.fromMe && it.readAt == null }) markChatRead()
            infoDialog?.takeIf { it.isShowing }?.let { dialog ->
                val shown = messages.firstOrNull { it.messageId == dialog.messageId }
                if (shown != null) dialog.bind(shown) else dialog.dismiss() // deleted or vanished meanwhile
            }
            if (messages.isNotEmpty() && (oldSize == 0 || (addedNew && (newestFromMe || wasAtBottom)) || wasAtBottom)) {
                val targetPos = messages.size - 1
                rvMessages.post {
                    if (oldSize == 0) rvMessages.scrollToPosition(targetPos)
                    else rvMessages.smoothScrollToPosition(targetPos)
                }
            }
            scheduleVanishTasks()
        }
    }

    /** Deletes the oldest messages beyond this chat's limit (0 = no limit). */
    private fun enforceMessageLimit() {
        val limit = maxMessages
        if (limit <= 0 || !isDbReady) return
        lifecycleScope.launch {
            withContext(NonCancellable) {
                try {
                    database.messageDao().deleteAllButNewest(friendId, limit)
                } catch (e: Exception) {
                    Log.e("Vanish_Settings", "Applying message limit failed", e)
                }
            }
        }
    }

    private val deleteExpiredMessages = Runnable {
        lifecycleScope.launch {
            try {
                if (isDbReady && vanishRate > 0) {
                    database.messageDao().deleteExpired(friendId, System.currentTimeMillis() - vanishRate * 1000L)
                }
            } catch (e: Exception) {
                Log.e("Vanish_Settings", "Deleting expired messages failed", e)
            }
        }
    }

    /** One timer for the next message to expire. Deleting it updates the list, which sets the next timer. */
    private fun scheduleVanishTasks() {
        handler.removeCallbacks(deleteExpiredMessages)
        val oldest = messages.minOfOrNull { it.creationTime } ?: return
        if (vanishRate <= 0) return
        val waitMs = oldest + vanishRate * 1000L - System.currentTimeMillis()
        handler.postDelayed(deleteExpiredMessages, waitMs.coerceAtLeast(0L))
    }

    private fun setupIntegratedSettings() {
        settingsContainer = findViewById(R.id.settings_view_container)
        val circularSlider = findViewById<CircularSlider>(R.id.circular_slider)
        val btnMaxMessages = findViewById<TextView>(R.id.btn_max_messages)
        val btnVanishRate = findViewById<TextView>(R.id.btn_vanish_rate)
        
        val swForcePrivacy = findViewById<VerticalVanishSwitch>(R.id.sw_force_privacy)
        val swRecents = findViewById<VerticalVanishSwitch>(R.id.sw_recents)
        val swBiometricLock = findViewById<VerticalVanishSwitch>(R.id.sw_biometric_lock)
        
        val cardForcePrivacy = findViewById<View>(R.id.card_force_privacy)
        val cardRecents = findViewById<View>(R.id.card_recents)
        val cardBiometricLock = findViewById<View>(R.id.card_biometric_lock)
        
        val swGhostMode = findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.sw_hide_everywhere)
        val ghostCardContainer = findViewById<View>(R.id.ghost_card_container)
        val ghostPage2 = findViewById<View>(R.id.ghost_mode_page_2)
        val etPasskey = findViewById<EditText>(R.id.et_passkey)
        val secureKeyboard = findViewById<com.example.vanish.ui.VanishSecureKeyboardView>(R.id.vanish_secure_keyboard)
        SecureKeyboardHelper.bindInputs(secureKeyboard, this, etPasskey)
        com.example.vanish.ui.KeyboardLift(findViewById(R.id.settings_view_container), ghostCardContainer, etPasskey, secureKeyboard)
        etPasskey.imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
            android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            etPasskey.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        val tvPasskeyMask = findViewById<TextView>(R.id.tv_passkey_mask)

        circularSlider.onValueChanged = { newValue ->
            if (currentTabIsMaxMessages) tempMaxMessages = newValue else tempVanishRate = newValue
        }
        // Save once per drag, on release. New limits only start deleting messages when the panel
        // closes (see toggleSettings), so an overshoot can still be corrected.
        circularSlider.onValueCommitted = { newValue ->
            if (currentTabIsMaxMessages) saveChatSetting { it.copy(maxMessages = newValue) }
            else saveChatSetting { it.copy(vanishRate = newValue) }
        }

        btnMaxMessages.setOnClickListener {
            currentTabIsMaxMessages = true
            btnMaxMessages.setBackgroundResource(R.drawable.bg_segmented_item_selected)
            btnVanishRate.setBackgroundResource(android.R.color.transparent)
            circularSlider.value = tempMaxMessages
        }

        btnVanishRate.setOnClickListener {
            currentTabIsMaxMessages = false
            btnVanishRate.setBackgroundResource(R.drawable.bg_segmented_item_selected)
            btnMaxMessages.setBackgroundResource(android.R.color.transparent)
            circularSlider.value = tempVanishRate
        }

        ghostCardContainer.setOnClickListener {
            when {
                // The passkey page has no switch: a stray tap must not turn hidden chat off.
                ghostPage2.visibility == View.VISIBLE -> showGhostPage(1)
                swGhostMode.isChecked -> {
                    swGhostMode.isChecked = false
                    passkeyRequest++
                    isSavingPasskey = false
                    etPasskey.setText("")
                    saveChatSetting { it.copy(hideEverywhere = false, passkey = null) }
                }
                else -> {
                    // Saved once a passkey is entered; without one the chat could never be reopened.
                    swGhostMode.isChecked = true
                    showGhostPage(2)
                    tvPasskeyMask.performClick()
                }
            }
        }

        // The switch handles its own touches, so both it and its card have to save.
        fun bindSavedSwitch(
            card: View,
            switch: VerticalVanishSwitch,
            allow: (Boolean) -> Boolean = { true },
            change: (Contact, Boolean) -> Contact
        ) {
            fun save(checked: Boolean) {
                if (allow(checked)) saveChatSetting { change(it, checked) } else switch.isChecked = !checked
            }
            switch.onCheckedChangeListener = { checked -> save(checked) }
            card.setOnClickListener {
                val checked = !switch.isChecked
                switch.isChecked = checked
                save(checked)
            }
        }
        bindSavedSwitch(cardForcePrivacy, swForcePrivacy) { c, on -> c.copy(forcePrivacy = on) }
        bindSavedSwitch(cardRecents, swRecents) { c, on -> c.copy(hideInRecents = !on) }
        bindSavedSwitch(cardBiometricLock, swBiometricLock, allow = { on ->
            when {
                !on -> {
                    confirmGuardOff(swBiometricLock)
                    false
                }
                !DeviceAuth.isAvailable(this) -> {
                    DeviceAuth.showSetupHint(this)
                    false
                }
                else -> {
                    // A chat's guard only works while Guard is on in Settings.
                    CustomizationStorage.saveContactBiometrics(this, true)
                    true
                }
            }
        }) { c, on -> c.copy(biometricLock = on) }

        val swNotifications = findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.sw_notifications)
        swNotifications.setOnCheckedChangeListener { _, on ->
            if (isShowingSaved) return@setOnCheckedChangeListener
            saveChatSetting { it.copy(notificationsOff = !on) }
            if (on && !CustomizationStorage.areNotificationsOn(this)) {
                Toast.makeText(this, "Notifications are off in Settings", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<View>(R.id.card_notifications).setOnClickListener { swNotifications.toggle() }
        
        val ghostGestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (abs(velocityX) > abs(velocityY)) {
                    if (velocityX < 0) showGhostPage(2) else showGhostPage(1)
                    return true
                }
                return false
            }
        })
        ghostCardContainer.setOnTouchListener { v, event ->
            if (ghostGestureDetector.onTouchEvent(event)) return@setOnTouchListener true
            if (event.action == MotionEvent.ACTION_UP) { v.performClick(); return@setOnTouchListener true }
            true
        }

        tvPasskeyMask.setOnClickListener {
            tvPasskeyMask.visibility = View.GONE
            etPasskey.visibility = View.VISIBLE
            etPasskey.requestFocus()
            secureKeyboard.attachTo(etPasskey)
            hideSystemIme()
            secureKeyboard.show()
        }

        // Enter on the private keyboard inserts a newline: treat it as "done".
        etPasskey.doAfterTextChanged { text ->
            val raw = text?.toString().orEmpty()
            if (raw.contains('\n')) {
                val clean = raw.replace("\n", "")
                etPasskey.setText(clean)
                etPasskey.setSelection(clean.length)
                if (clean.isNotBlank()) {
                    secureKeyboard.hide()
                    commitPasskey()
                }
            }
        }
    }

    private fun showGhostPage(page: Int) {
        val first = page == 1
        findViewById<View>(R.id.ghost_mode_page_1).visibility = if (first) View.VISIBLE else View.GONE
        findViewById<View>(R.id.ghost_mode_page_2).visibility = if (first) View.GONE else View.VISIBLE
        findViewById<View>(R.id.dot_1).setBackgroundResource(if (first) R.drawable.dot_white else R.drawable.dot_grey)
        findViewById<View>(R.id.dot_2).setBackgroundResource(if (first) R.drawable.dot_grey else R.drawable.dot_white)
    }

    /** Persists one settings change immediately. */
    private fun saveChatSetting(change: (Contact) -> Contact) =
        persistSetting { ContactStorage.modifyContact(applicationContext, friendId, change) }

    /** Runs [write] to completion even if the screen is closed mid-save, then refreshes the chat. */
    private fun persistSetting(onSaved: () -> Unit = {}, write: suspend () -> Contact?) {
        lifecycleScope.launch {
            val updated = withContext(NonCancellable) {
                try {
                    write()
                } catch (e: Exception) {
                    Log.e("Vanish_Settings", "Saving chat settings failed", e)
                    null
                }
            }
            if (isFinishing || isDestroyed) return@launch
            if (updated == null) {
                Toast.makeText(this@ChatActivity, "Couldn't save this setting. Try again.", Toast.LENGTH_SHORT).show()
                coverStyle = contact?.privacyStyle ?: Contact.COVER_BLUR
                updateBlurToggleUi()
                showSavedSettings()
                return@launch
            }
            val privacyChanged = contact?.forcePrivacy != updated.forcePrivacy
            contact = updated
            if (privacyChanged) privacyMode = updated.forcePrivacy
            updateBlurToggleUi()
            adapter.setContact(updated)
            updateNotificationCard(updated)
            startGuard() // it may just have been switched on
            onSaved()
        }
    }

    /** Hashes and saves a typed passkey, which is also what switches hidden chat on. */
    private fun commitPasskey() {
        val etPasskey = findViewById<EditText>(R.id.et_passkey)
        val swGhostMode = findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.sw_hide_everywhere)
        val typed = etPasskey.text.toString().trim()
        if (typed.isEmpty() || !swGhostMode.isChecked) return
        etPasskey.setText("")
        etPasskey.visibility = View.GONE
        findViewById<View>(R.id.tv_passkey_mask).visibility = View.VISIBLE

        val request = ++passkeyRequest
        isSavingPasskey = true
        persistSetting(onSaved = {
            if (request == passkeyRequest) {
                swGhostMode.isChecked = true
                Toast.makeText(this, "Passkey saved. Chat is hidden.", Toast.LENGTH_SHORT).show()
            }
        }) {
            try {
                val hash = withContext(Dispatchers.Default) { SecurityUtils.hashId(typed) }
                ContactStorage.modifyContact(applicationContext, friendId) {
                    if (request == passkeyRequest) it.copy(hideEverywhere = true, passkey = hash) else it
                }
            } finally {
                if (request == passkeyRequest) isSavingPasskey = false
            }
        }
    }

    /** Resets the panel's controls to what is actually stored. */
    private fun showSavedSettings() {
        val c = contact ?: return
        tempMaxMessages = c.maxMessages
        tempVanishRate = c.vanishRate
        findViewById<CircularSlider>(R.id.circular_slider).value = if (currentTabIsMaxMessages) c.maxMessages else c.vanishRate
        findViewById<VerticalVanishSwitch>(R.id.sw_force_privacy).isChecked = c.forcePrivacy
        findViewById<VerticalVanishSwitch>(R.id.sw_recents).isChecked = !c.hideInRecents
        findViewById<VerticalVanishSwitch>(R.id.sw_biometric_lock).isChecked = isLockedChat()
        isShowingSaved = true
        findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.sw_notifications).isChecked = !c.notificationsOff
        isShowingSaved = false
        updateNotificationCard(c)
        findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.sw_hide_everywhere).isChecked = c.hideEverywhere
        showGhostPage(if (c.hideEverywhere) 2 else 1)
    }

    /** A hidden chat never notifies, so there is nothing to switch. */
    private fun updateNotificationCard(c: Contact) {
        findViewById<View>(R.id.card_notifications).visibility = if (c.hideEverywhere) View.GONE else View.VISIBLE
    }

    private fun toggleSettings() {
        val vaultContainer = findViewById<View>(R.id.chat_vault_container)
        val containerHeight = vaultContainer.height.toFloat()
        if (containerHeight <= 0) { vaultContainer.post { toggleSettings() }; return }
        
        isSettingsVisible = !isSettingsVisible
        settingsOpenFriendId = if (isSettingsVisible) friendId else null
        if (isSettingsVisible) {
            findViewById<com.example.vanish.ui.VanishSecureKeyboardView>(R.id.vanish_secure_keyboard)?.hide()
            hideSystemIme()
            // Continue from the current position if it was still sliding shut.
            if (settingsContainer.visibility != View.VISIBLE) settingsContainer.translationY = -containerHeight
            settingsContainer.visibility = View.VISIBLE
            settingsSpring.animateToFinalPosition(0f)
            findViewById<View>(R.id.ll_input).visibility = View.GONE
            
            showSavedSettings()
        } else {
            val hiddenChatPending = findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.sw_hide_everywhere).isChecked &&
                contact?.passkey.isNullOrEmpty() && !isSavingPasskey
            if (findViewById<EditText>(R.id.et_passkey).text.isNullOrBlank()) {
                if (hiddenChatPending) Toast.makeText(this, "Hidden chat is off: no passkey was set.", Toast.LENGTH_SHORT).show()
            } else {
                commitPasskey()
            }
            maxMessages = tempMaxMessages
            enforceMessageLimit()
            if (vanishRate != tempVanishRate) {
                vanishRate = tempVanishRate
                scheduleVanishTasks()
            }
            val secureKeyboard = findViewById<com.example.vanish.ui.VanishSecureKeyboardView>(R.id.vanish_secure_keyboard)
            val messageInput = findViewById<EditText>(R.id.et_message)
            secureKeyboard?.attachTo(messageInput)
            secureKeyboard?.hide()
            hideSystemIme()
            findViewById<View>(R.id.ll_input).visibility = View.VISIBLE
            settingsSpring.animateToFinalPosition(-containerHeight)
        }
    }

    /** Sets the cover for the next messages in this chat. Messages already sent keep theirs. */
    private fun setCover(new: MessageCover) {
        privacyMode = new != MessageCover.OFF
        val style = new.styleOr(coverStyle)
        val styleChanged = style != coverStyle
        coverStyle = style
        updateBlurToggleUi()
        // Reads the latest choice when it runs, so quick taps can't save an older one last.
        if (styleChanged) saveChatSetting { it.copy(privacyStyle = coverStyle) }
    }

    private fun updateBlurToggleUi() {
        val blurBtn = findViewById<ImageButton>(R.id.btn_blur_toggle) ?: return
        blurBtn.setImageResource(cover.iconRes)
        blurBtn.contentDescription = "Message cover: ${cover.label}. Tap for the next type, hold to see all names"
        blurBtn.alpha = if (privacyMode) 1.0f else 0.75f
        val tint = com.example.vanish.ui.VanishTheme.color(this, R.attr.vanishOnSurfaceColor)
        blurBtn.imageTintList = ColorStateList.valueOf(tint)
    }

    private fun applyThemeToUi() {
        val primaryText = com.example.vanish.ui.VanishTheme.color(this, R.attr.vanishOnSurfaceColor)
        val unifiedIconTint = 0xFFE6E9EF.toInt()
        val mutedHint = 0xFF6B727D.toInt()

        toolbarTitle.setTextColor(primaryText)

        val messageInput = findViewById<EditText>(R.id.et_message)
        messageInput.setTextColor(primaryText)
        messageInput.setHintTextColor(mutedHint)

        findViewById<ImageButton>(R.id.btn_back)?.imageTintList = ColorStateList.valueOf(unifiedIconTint)

        findViewById<ImageView>(R.id.iv_send)?.imageTintList = ColorStateList.valueOf(Color.WHITE)
        findViewById<ImageButton>(R.id.btn_attach_image)?.imageTintList = ColorStateList.valueOf(unifiedIconTint)

        updateBlurToggleUi()
    }

    private fun hideSystemIme() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val token = currentFocus?.windowToken ?: window?.decorView?.windowToken
        if (token != null) {
            imm.hideSoftInputFromWindow(token, 0)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemIme()
        }
    }

    private fun showRenameDialog() { 
        val dialogView = layoutInflater.inflate(R.layout.dialog_rename_in_chat, null)
        val etName = dialogView.findViewById<EditText>(R.id.et_contact_name)
        val etId = dialogView.findViewById<EditText>(R.id.et_contact_id)
        listOf(etName, etId).forEach { field ->
            field.imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                field.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
        }
        etName.setText(friendName)
        etId.setText(friendId)
        etId.isEnabled = false
        etId.isFocusable = false
        val (dialogRoot, _) = SecureKeyboardHelper.createDialogRootWithKeyboard(this, dialogView, etName)
        val dialog = MaterialAlertDialogBuilder(this).setView(dialogRoot)
            .setBackgroundInsetStart(0).setBackgroundInsetEnd(0).setBackgroundInsetTop(0).setBackgroundInsetBottom(0)
            .create()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
            if (CustomizationStorage.isStealthModeEnabled(this@ChatActivity)) {
                setFlags(
                    WindowManager.LayoutParams.FLAG_SECURE,
                    WindowManager.LayoutParams.FLAG_SECURE
                )
            }
        }
        dialogView.findViewById<Button>(R.id.btn_rename).setOnClickListener {
            val newName = etName.text.toString().trim()
            val newId = etId.text.toString().trim()
            if (newName.isNotEmpty() && newId.isNotEmpty()) {
                if (contact != null) {
                    saveChatSetting { it.copy(name = newName, isRenamedByUser = true) }
                    this.friendName = newName; this.friendId = newId; toolbarTitle.text = newName
                }
                dialog.dismiss()
            } else Toast.makeText(this, "Name and ID cannot be empty", Toast.LENGTH_SHORT).show()
        }
        dialogView.findViewById<Button>(R.id.btn_cancel).setOnClickListener { dialog.dismiss() }
        SecureKeyboardHelper.showDocked(dialog)
    }

    override fun onResume() {
        super.onResume()
        isInForeground = true
        // Choosing a photo doesn't lock the chat again, unless it took so long that someone else may hold the phone.
        if (pickerLaunchedAtMs != 0L) {
            if (SystemClock.elapsedRealtime() - pickerLaunchedAtMs > PICKER_UNLOCKED_MS) isAuthenticated = false
            pickerLaunchedAtMs = 0L
        }
        dynamicWords = CustomizationStorage.getRandomWords(this) // may have been edited in Settings
        if (isForceRead != CustomizationStorage.isForceReadOn(this)) {
            isForceRead = !isForceRead
            if (::adapter.isInitialized) adapter.notifyDataSetChanged()
        }
        if (isSettingsVisible) settingsOpenFriendId = friendId
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        )
        hideSystemIme()
        checkAuthRequirement()
    }

    override fun onStop() {
        super.onStop()
        isAuthPromptShowing = false
    }

    override fun onPause() {
        super.onPause()
        isInForeground = false
        activeFriendId = null
        settingsOpenFriendId = null
        findViewById<com.example.vanish.ui.VanishSecureKeyboardView>(R.id.vanish_secure_keyboard)?.hide(immediate = true)
        coverMenu.close(immediate = true)
        infoDialog?.dismiss()
        hideSystemIme()
        if (pickerLaunchedAtMs == 0L) isAuthenticated = false
        if (isLockedChat()) setContentHidden(true)
        handler.removeCallbacksAndMessages(null)
        if (::adapter.isInitialized) adapter.coverAll()
        if (isGuardLoaded && guard.isChanged) {
            val app = applicationContext
            val habits = guard.save()
            VanishApp.scope.launch { GuardStorage.save(app, habits) }
        }
    }

    override fun onDestroy() {
        opened.remove(System.identityHashCode(this))
        handler.removeCallbacksAndMessages(null)
        imageDialog?.dismiss()
        infoDialog?.dismiss()
        ChatImageCache.clear()
        plaintextById.clear()
        if (::rvMessages.isInitialized) {
            rvMessages.adapter = null
        }
        super.onDestroy()
    }

    inner class ChatAdapter(private val messages: MutableList<Message>, private var contact: Contact?) : RecyclerView.Adapter<ChatAdapter.MessageViewHolder>() {
        private val expandedMessageIds = mutableSetOf<String>()
        /** The covered message that was tapped. Only one is readable at a time. */
        private var shownId: String? = null
        private val coverFades = mapOf<Any, Long>(
            COVER_CHANGED to CoverRules.FADE_MS, COVER_ON_SCROLL to CoverRules.SCROLL_FADE_MS, COVER_NOW to 0L
        )

        fun isCovered(message: Message) = message.isBlurred == true || contact?.forcePrivacy == true

        /** At once, without the fade of a tap. */
        fun coverAll() = show(null, COVER_NOW)

        fun coverForScroll() {
            val at = messages.indexOfFirst { it.messageId == shownId }
            val row = rvMessages.findViewHolderForAdapterPosition(at)?.itemView
            if (row == null || CoverRules.isCoveredByScroll(row.height, rvMessages.height)) show(null, COVER_ON_SCROLL)
        }

        private fun tapCovered(message: Message, text: String) {
            show(CoverRules.afterTap(shownId, message.messageId))
            if (shownId != null) handler.postDelayed(coverAgain, CoverRules.shownMs(text))
        }

        /** Time is up. */
        fun coverGently() = show(null)

        private fun show(messageId: String?, change: String = COVER_CHANGED) {
            handler.removeCallbacks(coverAgain)
            val before = shownId
            if (before == messageId) return
            shownId = messageId
            messages.forEachIndexed { at, message ->
                if (message.messageId == before || message.messageId == messageId) notifyItemChanged(at, change)
            }
        }

        private val timeFormat = ThreadLocal.withInitial { SimpleDateFormat("h:mm a", Locale.getDefault()) }
        fun setContact(c: Contact?) {
            // These two change nothing about the messages in the list.
            val sameLook = c != null &&
                contact?.copy(privacyStyle = c.privacyStyle, notificationsOff = c.notificationsOff) == c
            contact = c
            if (!sameLook) notifyDataSetChanged()
        }
        fun getMessageAt(position: Int) = messages[position]
        fun removeMessage(position: Int) {
            if (position in messages.indices) {
                val removed = messages.removeAt(position)
                expandedMessageIds.remove(removed.messageId)
                notifyItemRemoved(position)
            }
        }
        override fun getItemViewType(pos: Int) = if (messages[pos].fromMe) 2 else 1
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MessageViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(if (viewType == 2) R.layout.item_message_right else R.layout.item_message_left, parent, false)
            return MessageViewHolder(view)
        }
        override fun onBindViewHolder(holder: MessageViewHolder, pos: Int) { holder.bind(messages[pos]) }
        override fun onBindViewHolder(holder: MessageViewHolder, pos: Int, payloads: MutableList<Any>) {
            if (payloads.isEmpty() || payloads.any { it != STATUS_CHANGED && it !in coverFades }) return holder.bind(messages[pos])
            if (STATUS_CHANGED in payloads) holder.bindStatus(messages[pos])
            // If several came together, the quickest counts.
            payloads.mapNotNull { coverFades[it] }.minOrNull()?.let { holder.bindCover(messages[pos], it) }
        }
        override fun getItemCount() = messages.size

        inner class MessageViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val bubbleContainer: MessageBubbleLayout = itemView.findViewById(R.id.bubble_container)
            private val replyQuoteLayout: View = itemView.findViewById(R.id.ll_reply_quote)
            private val replySenderText: TextView = itemView.findViewById(R.id.tv_reply_sender)
            private val replyQuoteText: TextView = itemView.findViewById(R.id.tv_reply_quote)
            private val messageImage: ImageView = itemView.findViewById(R.id.iv_message_image)
            private val messageText: TextView = itemView.findViewById(R.id.messageText)
            private val textColors = messageText.textColors
            private val quoteColors = replyQuoteText.textColors
            private val timestampText: TextView? = itemView.findViewById(R.id.timestampText)
            val privacyDot: ImageView = itemView.findViewById(R.id.privacy_dot_indicator)

            /** Covers or uncovers the text of the message in this row. */
            private var setCovered: ((covered: Boolean, fadeMs: Long) -> Unit)? = null

            fun flash() = bubbleContainer.flash()

            fun bindCover(message: Message, fadeMs: Long) = setCovered?.invoke(message.messageId != shownId, fadeMs)

            private fun showTextInfo(message: Message, text: String) =
                showMessageInfo(message.messageId, bubbleContainer, text, null)

            /** A message that has not left the phone yet keeps fading from left to right. */
            fun bindStatus(message: Message) = bubbleContainer.setSending(message.messageId, message.fromMe && message.isWaiting)

            fun bind(message: Message) {
                val originalText = message.decryptedCache ?: VanishEngine.getInstance(itemView.context)
                    .decryptStoredMessage(message)
                    .also { decrypted ->
                        message.decryptedCache = decrypted
                    }

                val isImage = GhostBurstProtocol.isImagePayload(originalText)
                val parsedReply = if (!isImage) ReplyMessageHelper.parse(originalText) else null
                val displayText = if (isImage) "" else (parsedReply?.body ?: originalText)

                // Reset recycled view state cleanly
                privacyDot.visibility = View.GONE
                privacyDot.alpha = 0f
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    bubbleContainer.setBlurred(false)
                }
                bubbleContainer.endFlash()
                setCovered = null
                messageText.animate().cancel()
                messageText.alpha = 1f
                itemView.setOnClickListener(null)
                bubbleContainer.setOnClickListener(null)
                messageImage.setOnClickListener(null)
                replyQuoteLayout.setOnClickListener(null)
                listOf(bubbleContainer, messageImage, replyQuoteLayout).forEach {
                    it.setOnLongClickListener(null)
                    it.isLongClickable = false
                }
                messageImage.tag = null
                timestampText?.visibility = View.GONE
                bindStatus(message)

                val look = if (!isForceRead) null else if (message.fromMe) forceReadMine else forceReadTheirs
                bubbleContainer.setForceRead(look)
                if (look != null) {
                    messageText.setTextColor(look.ink)
                    replyQuoteText.setTextColor(look.ink)
                } else {
                    messageText.setTextColor(textColors)
                    replyQuoteText.setTextColor(quoteColors)
                }
                replyQuoteLayout.background?.mutate()?.alpha = if (look != null) 0 else 255

                // WhatsApp-style merged reply card inside bubble (minimal: no "You" header)
                if (parsedReply != null) {
                    replyQuoteLayout.visibility = View.VISIBLE
                    replySenderText.visibility = View.GONE
                    replyQuoteText.text = parsedReply.quote
                } else {
                    replyQuoteLayout.visibility = View.GONE
                }

                // Direct inline image display (no "Photo • Tap to view" placeholder)
                if (isImage) {
                    messageText.visibility = View.GONE
                    messageImage.visibility = View.VISIBLE
                    val b64 = GhostBurstProtocol.extractImageB64(originalText)
                    bubbleContainer.setFramed(b64 == null)
                    if (b64 != null) {
                        val cached = ChatImageCache.getCached(message.messageId)
                        if (cached != null && !cached.isRecycled) {
                            messageImage.setImageBitmap(cached)
                        } else {
                            messageImage.setImageDrawable(null)
                            messageImage.tag = message.messageId
                            val imageViewRef = java.lang.ref.WeakReference(messageImage)
                            val targetMsgId = message.messageId
                            ChatImageCache.loadAsync(targetMsgId, b64, maxPx = 720) { bmp ->
                                val target = imageViewRef.get() ?: return@loadAsync
                                if (target.tag != targetMsgId) return@loadAsync
                                if (bmp != null && !bmp.isRecycled) target.setImageBitmap(bmp)
                                else bubbleContainer.setFramed(true) // a damaged photo still needs something to tap
                            }
                        }
                    } else {
                        messageImage.setImageDrawable(null)
                    }
                    bubbleContainer.setOnClickListener {
                        showEncryptedImageDialog(itemView.context, originalText)
                    }
                    messageImage.setOnClickListener {
                        showEncryptedImageDialog(itemView.context, originalText)
                    }
                    val showInfo = View.OnLongClickListener {
                        val photo = ChatImageCache.getCached(message.messageId)?.takeIf { !it.isRecycled }
                        showMessageInfo(message.messageId, bubbleContainer, "Photo", photo)
                        true
                    }
                    bubbleContainer.setOnLongClickListener(showInfo)
                    messageImage.setOnLongClickListener(showInfo)
                    return
                }

                // Regular or reply text message
                bubbleContainer.setFramed(true)
                messageImage.visibility = View.GONE
                messageImage.setImageDrawable(null)
                messageText.visibility = View.VISIBLE

                val isLongText = displayText.length > 220 || displayText.count { it == '\n' } > 5
                val isExpanded = expandedMessageIds.contains(message.messageId)

                val renderedText: CharSequence = if (isLongText && !isExpanded) {
                    val newlineCut = displayText.split('\n').take(5).joinToString("\n")
                    val base = if (newlineCut.length < displayText.length) newlineCut else displayText
                    val preview = if (base.length > 220) base.substring(0, 220).trimEnd() else base.trimEnd()
                    val suffix = "… Read more"
                    android.text.SpannableString(preview + suffix).apply {
                        setSpan(
                            android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                            preview.length + 2,
                            length,
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        setSpan(
                            android.text.style.ForegroundColorSpan(0xFFF0F2FF.toInt()),
                            preview.length + 2,
                            length,
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                } else if (isLongText && isExpanded) {
                    val suffix = "\nShow less"
                    android.text.SpannableString(displayText + suffix).apply {
                        setSpan(
                            android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                            displayText.length + 1,
                            length,
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        setSpan(
                            android.text.style.ForegroundColorSpan(0xFFF0F2FF.toInt()),
                            displayText.length + 1,
                            length,
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                } else {
                    displayText
                }

                messageText.text = renderedText

                val isCovered = isCovered(message)
                // Details never show more than the chat does at that moment.
                val showInfo = View.OnLongClickListener {
                    showTextInfo(message, if (isCovered && message.messageId != shownId) "••••••••" else displayText)
                    true
                }
                bubbleContainer.setOnLongClickListener(showInfo)
                if (parsedReply != null) {
                    replyQuoteLayout.setOnClickListener {
                        if (isCovered && message.messageId != shownId) tapCovered(message, displayText)
                        else jumpToOriginal(message.messageId, parsedReply)
                    }
                    replyQuoteLayout.setOnLongClickListener(showInfo)
                }

                if (isCovered) {
                    // A message sent without a cover is only covered by the chat's switch, which always blurs.
                    val style = if (message.isBlurred == true) message.coverStyle else Contact.COVER_BLUR
                    val canBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !isLowRamDevice
                    if (style == Contact.COVER_WORD) {
                        privacyDot.visibility = View.VISIBLE
                        privacyDot.alpha = 1f
                    }
                    setCovered = { covered, fadeMs ->
                        // A quoted reply reveals just as much as the message itself.
                        if (parsedReply != null) replyQuoteText.text = if (covered) "••••••" else parsedReply.quote
                        messageText.text = when {
                            !covered -> displayText
                            style == Contact.COVER_WORD ->
                                if (dynamicWords.isEmpty()) "vanish"
                                else dynamicWords[Math.floorMod(message.messageId.hashCode(), dynamicWords.size)]
                            canBlur -> renderedText
                            else -> "••••••••"
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            bubbleContainer.setBlurred(covered && canBlur && style != Contact.COVER_WORD, fadeMs)
                        }
                        // Without a blur the words are swapped at once, and only the new ones fade in.
                        messageText.animate().cancel()
                        messageText.alpha = 1f
                        if (fadeMs > 0 && (style == Contact.COVER_WORD || !canBlur)) {
                            messageText.alpha = 0f
                            messageText.animate().alpha(1f).setDuration(fadeMs).start()
                        }
                    }
                    setCovered?.invoke(message.messageId != shownId, 0L)
                    bubbleContainer.setOnClickListener { tapCovered(message, displayText) }
                } else if (isLongText) {
                    bubbleContainer.setOnClickListener {
                        if (expandedMessageIds.contains(message.messageId)) {
                            expandedMessageIds.remove(message.messageId)
                        } else {
                            expandedMessageIds.add(message.messageId)
                        }
                        val pos = bindingAdapterPosition
                        if (pos != RecyclerView.NO_POSITION) notifyItemChanged(pos)
                    }
                } else if (message.fromMe) {
                    bubbleContainer.setOnClickListener { showTextInfo(message, displayText) }
                }
            }
        }
    }
}
