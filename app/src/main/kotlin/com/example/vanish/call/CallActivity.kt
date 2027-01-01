package com.example.vanish.call

import com.example.vanish.ui.ScreenShield
import android.Manifest
import android.annotation.SuppressLint
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.media.AudioManager
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.text.format.DateUtils
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.ImageButton
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.vanish.ContactStorage
import com.example.vanish.ChatActivity
import com.example.vanish.CustomizationStorage
import com.example.vanish.R
import com.example.vanish.CallNotifier
import com.example.vanish.SocketService
import com.example.vanish.databinding.ActivityCallBinding
import com.example.vanish.engine.VanishEngine
import com.example.vanish.ui.Motion
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.RendererCommon
import java.util.Locale

class CallActivity : AppCompatActivity() {

    companion object {
        /** Brings the running call back to the front. */
        fun returnIntent(context: Context): Intent = Intent(context, CallActivity::class.java).setFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        )

        const val EXTRA_IS_INCOMING = "extra_is_incoming"
        const val EXTRA_CALL_ID = "extra_call_id"
        const val EXTRA_PEER_ID = "extra_peer_id"
        const val EXTRA_PEER_NAME = "extra_peer_name"
        const val EXTRA_MEDIA_TYPE = "extra_media_type"
        const val EXTRA_OFFER_SDP = "extra_offer_sdp"
        const val EXTRA_OFFER_TIMESTAMP = "extra_offer_timestamp"
        const val EXTRA_OFFER_SIG = "extra_offer_sig"
        const val EXTRA_SIG_ALREADY_VERIFIED = "extra_sig_already_verified"

        /** "Answer" was pressed on the notification. */
        const val EXTRA_ANSWER = "extra_answer"

        private const val HIDE_CONTROLS_AFTER_MS = 4_000L
        private const val ENDED_NOTICE_MS = 1_400L
    }

    private lateinit var binding: ActivityCallBinding

    private var isIncoming: Boolean = false
    private var sigAlreadyVerified: Boolean = false
    private var peerId: String = ""
    private var peerName: String = "Peer"
    private var mediaType: String = "audio"
    private var isVideoCall: Boolean = false
    private var renderersInitialized: Boolean = false
    private var isRingtoneActive: Boolean = false

    private var timerJob: Job? = null
    private var pendingAcceptAfterPermission: Boolean = false
    private var pendingStartAfterPermission: Boolean = false
    private var callEndedHandled: Boolean = false
    /** Assumed until the contact is loaded. */
    private var isPeerHidden = true
    private var wasAnswered: Boolean = false
    /** The call this screen belongs to, so closing it late can't end a newer call. */
    private var ownCallId: String? = null

    private var controlsVisible: Boolean = true
    private var askedPermissionAtMs = 0L
    private var hideControlsJob: Job? = null
    /** Turns the screen off while the phone is held to the ear. */
    private var proximityLock: PowerManager.WakeLock? = null
    private var isProfileOverlayVisible: Boolean = false

    private val endedCallback: (String) -> Unit = { reason ->
        runOnUiThread {
            if (!callEndedHandled) {
                callEndedHandled = true
                stopCallTimer()
                if (isRingtoneActive) {
                    isRingtoneActive = false
                }
                VanishSoundEngine.stopLooping()
                CallNotifier.stopRinging(this)
                if (isIncoming && !wasAnswered && (reason == "timeout" || reason == "cancel")) {
                    CallNotifier.missed(this, peerId, isVideoCall)
                }
                if (isIncoming && !wasAnswered) {
                    finish()
                } else {
                    // Long enough to read why: declined, busy, no answer, not reachable.
                    showStatus(CallManager.statusText.value)
                    lifecycleScope.launch {
                        delay(ENDED_NOTICE_MS)
                        finish()
                    }
                }
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = requiredPermissions().all { perm -> results[perm] == true }
        if (!allGranted) {
            Toast.makeText(this, "Microphone/camera permission required for calls", Toast.LENGTH_SHORT).show()
            isRingtoneActive = false
            VanishSoundEngine.stopLooping()
            CallNotifier.stopRinging(this)
            if (CallManager.state.value == CallManager.CallState.INCOMING_RINGING) {
                CallManager.declineIncomingCall(this)
            }
            finish()
            return@registerForActivityResult
        }

        if (pendingAcceptAfterPermission) {
            pendingAcceptAfterPermission = false
            proceedAcceptIncomingCall()
        } else if (pendingStartAfterPermission) {
            pendingStartAfterPermission = false
            proceedStartOutgoingCall()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        com.example.vanish.ui.VanishTheme.apply(this)
        super.onCreate(savedInstanceState)

        if (CustomizationStorage.isStealthModeEnabled(this)) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (intent.getBooleanExtra(EXTRA_IS_INCOMING, false)) showOverLockScreen()

        binding = ActivityCallBinding.inflate(layoutInflater)
        setContentView(binding.root)

        isIncoming = intent.getBooleanExtra(EXTRA_IS_INCOMING, false)
        sigAlreadyVerified = intent.getBooleanExtra(EXTRA_SIG_ALREADY_VERIFIED, false)
        peerId = intent.getStringExtra(EXTRA_PEER_ID).orEmpty()
        peerName = intent.getStringExtra(EXTRA_PEER_NAME).orEmpty().ifBlank { "Peer" }
        mediaType = intent.getStringExtra(EXTRA_MEDIA_TYPE).orEmpty().ifBlank { "audio" }
        isVideoCall = (mediaType == "video")

        if (peerId.isBlank()) {
            finish()
            return
        }

        volumeControlStream = AudioManager.STREAM_VOICE_CALL
        setupHeaderAndIdentity()
        setupRenderers()
        setupClickListeners()
        setupGesturesAndOverlay()
        setupSystemBars()
        onBackPressedDispatcher.addCallback(this) {
            when {
                isProfileOverlayVisible -> hideProfileOverlay()
                // Back must never hang up. The call goes on in the chat, or, where that can't be shown, in the background.
                CallManager.isCallActive() -> if (mayShowChat()) showInChat() else moveTaskToBack(true)
                else -> finish()
            }
        }

        CallManager.onCallEnded = endedCallback
        lifecycleScope.launch {
            isPeerHidden = ContactStorage.getContacts(this@CallActivity).firstOrNull { it.id == peerId }?.hideEverywhere ?: true
        }

        if (savedInstanceState != null) {
            ownCallId = CallManager.currentCallId()
            if (!CallManager.isCallActive()) {
                finish()
                return
            }
        } else if (isIncoming) {
            if (!showIncomingCall()) return
        } else {
            startOrAskPermission()
        }
        observeCallState()
        if (savedInstanceState == null) answerIfAsked(intent)
    }

    private fun answerIfAsked(intent: Intent) {
        if (intent.getBooleanExtra(EXTRA_ANSWER, false) && CallManager.state.value == CallManager.CallState.INCOMING_RINGING) {
            binding.btnAcceptCall.performClick()
        }
    }

    private fun isRinging() =
        CallManager.state.value == CallManager.CallState.INCOMING_RINGING && CallManager.isCurrentCall(ownCallId)

    /** Returns false if there is nothing to answer any more. */
    private fun showIncomingCall(): Boolean {
        val callId = intent.getStringExtra(EXTRA_CALL_ID).orEmpty()
        if (!CallManager.isCurrentCall(callId)) {
            // Single cryptographic gate: CallManager.prepareIncomingCall verifies offer & DTLS
            // without duplicating synchronous Ed25519 verification in CallActivity.onCreate.
            CallManager.prepareIncomingCall(
                context = this,
                callId = callId,
                peerId = peerId,
                mediaType = mediaType,
                offerSdp = intent.getStringExtra(EXTRA_OFFER_SDP).orEmpty(),
                offerTimestamp = intent.getLongExtra(EXTRA_OFFER_TIMESTAMP, 0L),
                offerSig = intent.getStringExtra(EXTRA_OFFER_SIG).orEmpty()
            )
        }
        if (!CallManager.isCurrentCall(callId)) {
            CallNotifier.stopRinging(this)
            Toast.makeText(this, "This call has ended", Toast.LENGTH_SHORT).show()
            finish()
            return false
        }
        ownCallId = callId
        return true
    }

    private fun startOrAskPermission() {
        if (hasAllRequiredPermissions()) {
            proceedStartOutgoingCall()
        } else {
            pendingStartAfterPermission = true
            askedPermissionAtMs = SystemClock.elapsedRealtime()
            permissionLauncher.launch(requiredPermissions())
        }
    }

    /** This screen is on top already: another call came in, or the user came back through the notification. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val newIntent = intent
        val newPeer = newIntent.getStringExtra(EXTRA_PEER_ID).orEmpty()
        val newCallId = newIntent.getStringExtra(EXTRA_CALL_ID)
        if (newPeer.isBlank()) return
        if (CallManager.isCurrentCall(newCallId)) return answerIfAsked(newIntent)

        if (CallManager.isCallActive()) {
            // Tapped call for someone who is already ringing us: that means "answer", unless it would add a camera.
            val callingBack = !newIntent.getBooleanExtra(EXTRA_IS_INCOMING, false) && CallGlare.mayAnswerForUser(
                chosenMediaType = newIntent.getStringExtra(EXTRA_MEDIA_TYPE).orEmpty(),
                offeredMediaType = if (CallManager.isVideo()) "video" else "audio"
            )
            if (callingBack && newPeer == peerId && CallManager.state.value == CallManager.CallState.INCOMING_RINGING) {
                binding.btnAcceptCall.performClick()
            }
            return
        }
        // Our own call is over, so give the new one a fresh screen.
        callEndedHandled = true
        finish()
        startActivity(Intent(newIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Lets an incoming call ring and be answered on a locked phone. Everything else stays locked. */
    @Suppress("DEPRECATION")
    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
    }

    private fun setupHeaderAndIdentity() {
        binding.tvPeerName.text = peerName
        binding.tvVideoName.text = peerName
        binding.callAura.initial = peerName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "V"

        val lock = AppCompatResources.getDrawable(this, R.drawable.ic_call_lock)?.mutate()
        val lockSize = (16 * resources.displayMetrics.density).toInt()
        lock?.setBounds(0, 0, lockSize, lockSize)
        binding.btnCallInfo.setCompoundDrawablesRelative(lock, null, null, null)

        val (emojis, safetyNumber) = try {
            val engine = VanishEngine.getInstance(this)
            engine.getPeerFourEmojis(peerId) to engine.getSafetyNumber(peerId)
        } catch (_: Exception) {
            null to null
        }
        if (emojis.isNullOrBlank()) {
            binding.tvFourEmojis.visibility = View.GONE
            binding.tvEmojiHint.text = "This call is end-to-end encrypted."
        } else {
            binding.tvFourEmojis.text = emojis
            binding.tvEmojiHint.text = "Compare this number out loud. If it matches, nobody is in between.\n\n${ScreenShield.inRows(safetyNumber.orEmpty())}"
        }
        updateQualityPresetButton(CallManager.currentProfile.value)
    }

    /** Draws behind the system bars and keeps every control clear of them. */
    private fun setupSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.callContent.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            binding.pipContainer.setInsets(bars.top, bars.bottom)
            binding.llOverlayCard.updateLayoutParams<android.view.ViewGroup.MarginLayoutParams> {
                bottomMargin = bars.bottom + (18 * resources.displayMetrics.density).toInt()
            }
            insets
        }
    }

    private fun setupRenderers() {
        if (!isVideoCall || renderersInitialized) return
        val eglContext = CallManager.initEgl(this).eglBaseContext

        binding.remoteVideoView.apply {
            init(eglContext, null)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            setEnableHardwareScaler(true)
            setMirror(false)
        }

        binding.localVideoView.apply {
            init(eglContext)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            setMirror(false) // text held up to the camera can be read, just as the other person sees it
        }

        CallManager.attachRenderers(binding.localVideoView, binding.remoteVideoView)
        renderersInitialized = true
    }

    private fun setupClickListeners() {
        binding.btnAcceptCall.setOnClickListener {
            if (hasAllRequiredPermissions()) {
                proceedAcceptIncomingCall()
            } else {
                pendingAcceptAfterPermission = true
                permissionLauncher.launch(requiredPermissions())
            }
        }

        binding.btnDeclineCall.setOnClickListener {
            callEndedHandled = true
            isRingtoneActive = false
            VanishSoundEngine.stopLooping()
            CallNotifier.stopRinging(this)
            CallManager.declineIncomingCall(this)
            finish()
        }

        binding.btnEndCall.setOnClickListener {
            callEndedHandled = true
            isRingtoneActive = false
            VanishSoundEngine.stopLooping()
            CallNotifier.stopRinging(this)
            CallManager.endCall(this)
            finish()
        }

        binding.btnToggleMute.setOnClickListener {
            CallManager.toggleMute()
        }

        binding.btnToggleSpeaker.setOnClickListener {
            CallManager.toggleSpeaker(this)
        }

        binding.btnToggleCamera.setOnClickListener {
            CallManager.toggleCamera()
        }

        binding.btnCallInfo.setOnClickListener { showProfileOverlay() }

        binding.btnQualityPreset.setOnClickListener {
            val next = when (CallManager.currentProfile.value) {
                CallQualityProfile.ULTRA_WIFI -> CallQualityProfile.EXTREME_4K
                CallQualityProfile.EXTREME_4K -> CallQualityProfile.BALANCED
                CallQualityProfile.BALANCED -> CallQualityProfile.ULTRA_WIFI
            }
            CallManager.setQualityProfile(next)
            updateQualityPresetButton(next)
        }

        binding.viewOverlayScrim.setOnClickListener {
            hideProfileOverlay()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGesturesAndOverlay() {
        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    if (!isConnectedVideo()) return false
                    setControlsVisible(!controlsVisible)
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    if (isVideoCall && CallManager.isCameraEnabled.value) flipCamera()
                }
            }
        )

        binding.viewGestureLayer.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            true
        }
    }

    private fun flipCamera() {
        CallManager.flipCamera()
        binding.viewGestureLayer.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    private fun isConnectedVideo() = isVideoCall && CallManager.state.value == CallManager.CallState.CONNECTED

    /** In a connected video call the controls make room for the picture after a few seconds. */
    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        val views = listOf(binding.llActiveControls, binding.llTopBar, binding.scrimTop, binding.scrimBottom)
        views.forEach { view ->
            view.animate().cancel()
            if (visible && view.visibility != View.VISIBLE && isOverlayPart(view)) {
                view.alpha = 0f
                view.visibility = View.VISIBLE
            }
            view.animate()
                .alpha(if (visible) 1f else 0f)
                .setDuration(if (visible) Motion.SHORT else Motion.MEDIUM)
                // Invisible buttons must not be tappable.
                .withEndAction { if (!visible && !controlsVisible) view.visibility = View.INVISIBLE }
                .start()
        }
        hideControlsJob?.cancel()
        val usesScreenReader = getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true
        if (visible && isConnectedVideo() && !usesScreenReader) {
            hideControlsJob = lifecycleScope.launch {
                delay(HIDE_CONTROLS_AFTER_MS)
                if (isConnectedVideo() && !isProfileOverlayVisible) setControlsVisible(false)
            }
        }
    }

    private fun isOverlayPart(view: View) =
        isConnectedVideo() || (view !== binding.scrimTop && view !== binding.scrimBottom)

    private fun showProfileOverlay() {
        if (isProfileOverlayVisible || isFinishing || isDestroyed) return
        isProfileOverlayVisible = true
        hideControlsJob?.cancel()

        binding.flProfileOverlay.apply {
            animate().cancel()
            alpha = 0f
            visibility = View.VISIBLE
            animate().alpha(1f).setDuration(Motion.SHORT).withEndAction(null).start()
        }
        binding.llOverlayCard.apply {
            animate().cancel()
            translationY = 48f * resources.displayMetrics.density
            animate().translationY(0f).setDuration(Motion.MEDIUM).setInterpolator(DecelerateInterpolator(1.6f)).start()
        }
    }

    private fun hideProfileOverlay() {
        if (!isProfileOverlayVisible) return
        isProfileOverlayVisible = false
        binding.llOverlayCard.animate()
            .translationY(32f * resources.displayMetrics.density)
            .setDuration(Motion.FAST)
            .start()
        binding.flProfileOverlay.animate()
            .alpha(0f)
            .setDuration(Motion.FAST)
            .withEndAction { if (!isProfileOverlayVisible) binding.flProfileOverlay.visibility = View.GONE }
            .start()
        if (isConnectedVideo()) setControlsVisible(true)
    }

    private fun applyPillButtonStyle(
        button: ImageButton,
        active: Boolean,
        activeIconRes: Int,
        inactiveIconRes: Int
    ) {
        button.setBackgroundResource(
            if (active) R.drawable.bg_call_circle_white else R.drawable.bg_call_circle_dark
        )
        button.setImageResource(if (active) activeIconRes else inactiveIconRes)
        ImageViewCompat.setImageTintList(
            button,
            ColorStateList.valueOf(if (active) Color.BLACK else Color.WHITE)
        )
    }

    private fun proceedStartOutgoingCall() {
        // While the permission question was open, a call may have come in, and even ended, on another call screen.
        val callOnOtherScreen = CallManager.isCallActive()
        if (askedPermissionAtMs > 0L && !callOnOtherScreen && CallManager.lastCallEndedElapsedMs > askedPermissionAtMs) {
            finish()
            return
        }
        if (!callOnOtherScreen) CallManager.onCallEnded = endedCallback
        val started = CallManager.startOutgoingCall(
            context = this,
            peerId = peerId,
            mediaType = mediaType,
            profile = CallManager.currentProfile.value
        )
        if (!started) {
            Toast.makeText(this, "You're already in a call", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (callOnOtherScreen) {
            // They were already ringing us, and this answered it there.
            finish()
            return
        }
        ownCallId = CallManager.currentCallId()
    }

    private fun proceedAcceptIncomingCall() {
        isRingtoneActive = false
        VanishSoundEngine.stopLooping()
        CallNotifier.stopRinging(this)
        CallManager.acceptIncomingCall(
            context = this,
            profile = CallManager.currentProfile.value
        )
    }

    private fun observeCallState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    CallManager.state.collect { callState ->
                        updateUiForState(callState)
                    }
                }
                launch {
                    CallManager.statusText.collect { text ->
                        if (CallManager.state.value != CallManager.CallState.CONNECTED) showStatus(text)
                    }
                }
                launch {
                    CallManager.stats.collect { callStats ->
                        updateQualityHud(callStats)
                    }
                }
                launch {
                    CallManager.currentProfile.collect { profile ->
                        updateQualityPresetButton(profile)
                    }
                }
                launch {
                    CallManager.isMuted.collect { muted ->
                        applyPillButtonStyle(
                            button = binding.btnToggleMute,
                            active = !muted,
                            activeIconRes = R.drawable.ic_call_mic_on,
                            inactiveIconRes = R.drawable.ic_call_mic_off
                        )
                        binding.btnToggleMute.contentDescription = if (muted) "Unmute" else "Mute"
                    }
                }
                launch {
                    CallManager.isSpeakerOn.collect { speakerOn ->
                        applyPillButtonStyle(
                            button = binding.btnToggleSpeaker,
                            active = speakerOn,
                            activeIconRes = R.drawable.ic_call_speaker_on,
                            inactiveIconRes = R.drawable.ic_call_speaker_off
                        )
                        binding.btnToggleSpeaker.contentDescription = if (speakerOn) "Turn speaker off" else "Turn speaker on"
                        updateProximity()
                    }
                }
                launch {
                    CallManager.isCameraEnabled.collect { enabled ->
                        applyPillButtonStyle(
                            button = binding.btnToggleCamera,
                            active = enabled,
                            activeIconRes = R.drawable.ic_call_video_on,
                            inactiveIconRes = R.drawable.ic_call_video_off
                        )
                        binding.btnToggleCamera.contentDescription = if (enabled) "Turn camera off" else "Turn camera on"
                        updateUiForState(CallManager.state.value)
                    }
                }
                launch {
                    CallManager.isReconnecting.collect { showTime() }
                }
            }
        }
    }

    private fun isVideoActiveState(state: CallManager.CallState): Boolean {
        return state == CallManager.CallState.OUTGOING_RINGING ||
            state == CallManager.CallState.CONNECTING ||
            state == CallManager.CallState.CONNECTED
    }

    private fun updateUiForState(state: CallManager.CallState) {
        syncMediaType()
        if (isVideoActiveState(state)) {
            wasAnswered = wasAnswered || state != CallManager.CallState.OUTGOING_RINGING
            SocketService.refreshForegroundState(this)
        }
        val ringing = state == CallManager.CallState.INCOMING_RINGING
        val connectedVideo = isConnectedVideo()

        binding.llIncomingControls.visibility = if (ringing) View.VISIBLE else View.GONE
        if (ringing) {
            binding.llActiveControls.visibility = View.GONE
        } else if (!connectedVideo || controlsVisible) {
            binding.llActiveControls.visibility = View.VISIBLE
        }
        binding.btnAcceptCall.setImageResource(if (isVideoCall) R.drawable.ic_call_video_on else R.drawable.ic_call_accept)
        binding.btnToggleCamera.visibility = if (isVideoCall) View.VISIBLE else View.GONE

        // Until the other person can be seen, the screen looks like a voice call with your own preview.
        binding.remoteVideoView.visibility = if (connectedVideo) View.VISIBLE else View.GONE
        binding.llAudioAvatar.visibility = if (connectedVideo) View.GONE else View.VISIBLE
        val showPip = isVideoCall && isVideoActiveState(state) && CallManager.isCameraEnabled.value
        binding.pipContainer.visibility = if (showPip) View.VISIBLE else View.GONE
        binding.localVideoView.visibility = if (showPip) View.VISIBLE else View.GONE

        binding.tvVideoName.visibility = if (connectedVideo) View.VISIBLE else View.GONE
        binding.tvVideoStatus.visibility = if (connectedVideo) View.VISIBLE else View.GONE
        // Your own preview sits top right, so make room for it.
        val sideMargin = (18 * resources.displayMetrics.density).toInt()
        binding.llTopBar.updateLayoutParams<ConstraintLayout.LayoutParams> {
            horizontalBias = if (isVideoCall && !ringing) 0f else 0.5f
            marginStart = sideMargin
            marginEnd = sideMargin
        }

        if (connectedVideo) {
            if (hideControlsJob == null) setControlsVisible(true)
        } else {
            hideControlsJob?.cancel()
            hideControlsJob = null
            controlsVisible = true
            binding.scrimTop.visibility = View.GONE
            binding.scrimBottom.visibility = View.GONE
            listOf(binding.llTopBar, binding.llActiveControls).forEach {
                it.animate().cancel()
                it.alpha = 1f
            }
            binding.llTopBar.visibility = View.VISIBLE
        }

        binding.callAura.mode = when (state) {
            CallManager.CallState.OUTGOING_RINGING, CallManager.CallState.INCOMING_RINGING -> CallAuraView.Mode.RINGING
            CallManager.CallState.CONNECTING -> CallAuraView.Mode.CONNECTING
            CallManager.CallState.CONNECTED -> CallAuraView.Mode.TALKING
            else -> CallAuraView.Mode.STILL
        }
        pulseAccept(ringing)

        if (ringing && !isRingtoneActive) {
            isRingtoneActive = true
            VanishSoundEngine.startIncomingRingtone(this)
        } else if (!ringing && isRingtoneActive) {
            isRingtoneActive = false
            VanishSoundEngine.stopLooping()
        }

        if (state == CallManager.CallState.CONNECTED) startCallTimer() else stopCallTimer()
        updateProximity()
    }

    /** When both people call at once, a video call may continue as a voice call, or their video call may ring here. */
    private fun syncMediaType() {
        if (!CallManager.isCallActive() || CallManager.isVideo() == isVideoCall) return
        isVideoCall = CallManager.isVideo()
        if (isVideoCall) {
            setupRenderers()
        } else {
            Toast.makeText(this, "$peerName called too. Connecting as a voice call.", Toast.LENGTH_LONG).show()
        }
    }

    private var acceptPulse: ObjectAnimator? = null

    private fun pulseAccept(on: Boolean) {
        if (on == (acceptPulse != null)) return
        acceptPulse?.cancel()
        acceptPulse = null
        binding.btnAcceptCall.scaleX = 1f
        binding.btnAcceptCall.scaleY = 1f
        if (!on) return
        acceptPulse = ObjectAnimator.ofPropertyValuesHolder(
            binding.btnAcceptCall,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.09f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.09f)
        ).apply {
            duration = 620L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    @SuppressLint("WakelockTimeout") // released with the call screen at the latest
    private fun updateProximity() {
        val atEar = !isVideoCall && isVideoActiveState(CallManager.state.value) && !CallManager.isSpeakerOn.value &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        val lock = proximityLock ?: run {
            val power = getSystemService(PowerManager::class.java)
            if (!atEar || power?.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) != true) return
            power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "vanish:call").also {
                it.setReferenceCounted(false)
                proximityLock = it
            }
        }
        if (atEar && !lock.isHeld) lock.acquire()
        // Waits until the phone is away from the ear before the screen comes back.
        else if (!atEar && lock.isHeld) lock.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
    }

    private fun showStatus(text: String) {
        binding.tvCallStatus.text = text
        binding.tvVideoStatus.text = text
    }

    private fun showTime() {
        val startedAt = CallManager.connectedAtElapsedMs
        if (CallManager.state.value != CallManager.CallState.CONNECTED || startedAt == 0L) return
        if (CallManager.isReconnecting.value) {
            showStatus("Reconnecting…")
            return
        }
        val seconds = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L) / 1000L
        showStatus(DateUtils.formatElapsedTime(seconds))
    }

    private fun updateQualityHud(stats: CallManager.CallStats) {
        if (CallManager.state.value != CallManager.CallState.CONNECTED) return
        binding.tvQualityHud.text = if (isVideoCall) {
            val resPart = if (stats.width > 0 && stats.height > 0) {
                val label = when {
                    stats.height >= 2160 -> "4K"
                    stats.height >= 1080 -> "1080p"
                    stats.height >= 720 -> "720p"
                    else -> "${stats.height}p"
                }
                if (stats.fps > 0) "$label${stats.fps}" else label
            } else {
                "Video"
            }
            String.format(Locale.US, "%.1f Mbps • %s • %d ms", stats.bitrateMbps, resPart, stats.rttMs)
        } else {
            val kbps = if (stats.audioBitrateKbps > 0.0) stats.audioBitrateKbps else {
                CallManager.currentProfile.value.audioBitrateBps / 1000.0
            }
            String.format(Locale.US, "%.0f kbps Opus • %d ms", kbps, stats.rttMs)
        }
    }

    private fun updateQualityPresetButton(profile: CallQualityProfile) {
        binding.btnQualityPreset.text = when (profile) {
            CallQualityProfile.ULTRA_WIFI -> "Wi-Fi Max"
            CallQualityProfile.EXTREME_4K -> "4K30"
            CallQualityProfile.BALANCED -> "Balanced"
        }
    }

    private fun startCallTimer() {
        if (timerJob?.isActive == true) return
        timerJob = lifecycleScope.launch {
            while (isActive && CallManager.state.value == CallManager.CallState.CONNECTED) {
                showTime()
                delay(1_000L)
            }
        }
    }

    private fun stopCallTimer() {
        timerJob?.cancel()
        timerJob = null
    }

    private fun requiredPermissions(): Array<String> {
        return if (isVideoCall) {
            arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        } else {
            arrayOf(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun hasAllRequiredPermissions(): Boolean {
        return requiredPermissions().all { perm ->
            ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
        }
    }

    /** A hidden chat must not open by itself, unless you opened it before the call. */
    private fun mayShowChat(): Boolean =
        CallManager.state.value != CallManager.CallState.INCOMING_RINGING &&
            getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != true &&
            (!isPeerHidden || ChatActivity.isNewest(peerId))

    /** Puts the chat on top. This screen stays below it and keeps the call. */
    private fun showInChat() {
        val chat = Intent(this, ChatActivity::class.java).putExtra("friendId", peerId).putExtra("friendName", peerName)
        if (ChatActivity.isNewest(peerId)) chat.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        startActivity(chat, ActivityOptions.makeCustomAnimation(this, android.R.anim.fade_in, android.R.anim.fade_out).toBundle())
    }

    override fun onRestart() {
        super.onRestart()
        // The call ended, or went on with a new screen, while this one was covered.
        if (ownCallId != null && !CallManager.isCurrentCall(ownCallId)) finish()
    }

    override fun onStart() {
        super.onStart()
        // The chat may have shown the videos in the meantime.
        if (renderersInitialized && !isFinishing) CallManager.attachRenderers(binding.localVideoView, binding.remoteVideoView)
        // This screen rings by itself and has the same buttons as the notification.
        if (isRinging()) CallNotifier.stopRinging(this)
    }

    override fun onStop() {
        super.onStop()
        // Not while the sensor itself turned the screen off.
        if (getSystemService(PowerManager::class.java)?.isInteractive == true) {
            proximityLock?.takeIf { it.isHeld }?.release()
        }
        if (!isFinishing && !isChangingConfigurations && isRinging()) keepButtonsInReach()
    }

    /** The screen was left while it rings. */
    private fun keepButtonsInReach() {
        val callId = CallManager.currentCallId() ?: return
        val back = returnIntent(this)
            .putExtra(EXTRA_IS_INCOMING, true)
            .putExtra(EXTRA_CALL_ID, callId)
            .putExtra(EXTRA_PEER_ID, peerId)
            .putExtra(EXTRA_PEER_NAME, peerName)
            .putExtra(EXTRA_MEDIA_TYPE, mediaType)
        CallNotifier.ring(this, back, callId, peerId, CallManager.isVideo(), isPeerHidden, isQuiet = true)
    }

    override fun onDestroy() {
        stopCallTimer()
        if (CallManager.onCallEnded === endedCallback) {
            CallManager.onCallEnded = null
        }
        proximityLock?.takeIf { it.isHeld }?.release()
        proximityLock = null
        acceptPulse?.cancel()
        // A newer call may already be ringing on its own screen; leave its sound and connection alone.
        val anotherCallRuns = CallManager.isCallActive() && !CallManager.isCurrentCall(ownCallId)
        if (!isChangingConfigurations && !anotherCallRuns) {
            isRingtoneActive = false
            VanishSoundEngine.stopLooping()
        }
        if (renderersInitialized) {
            CallManager.detachRenderers(binding.localVideoView)
            try {
                binding.remoteVideoView.release()
            } catch (_: Exception) {
            }
            try {
                binding.localVideoView.release()
            } catch (_: Exception) {
            }
            renderersInitialized = false
        }
        if (!isChangingConfigurations && !anotherCallRuns) {
            if (CallManager.isCallActive()) {
                CallManager.endCall(this)
            } else {
                CallManager.release(this)
            }
            com.example.vanish.VanishApp.onCallScreenClosed()
        }
        super.onDestroy()
    }
}
