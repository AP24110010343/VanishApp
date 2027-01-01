package com.example.vanish.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.example.vanish.CustomizationStorage
import com.example.vanish.DeviceIdManager
import com.example.vanish.SocketHandler
import com.example.vanish.CallNotifier
import com.example.vanish.engine.VanishEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Hardened WebRTC P2P calling engine using `io.getstream:stream-webrtc-android:1.3.10`.
 *
 * Security invariants:
 *  - Every signaling message (offer, answer, ICE, control) is Ed25519-signed and verified
 *    via [VanishEngine] before being applied.
 *  - Every SDP must carry a valid SHA-256 DTLS fingerprint (`a=fingerprint:sha-256 ...`).
 *  - Pre-answer IP-leak protection: [prepareIncomingCall] verifies the offer and enters
 *    [CallState.INCOMING_RINGING] WITHOUT creating a [PeerConnection] or gathering/sending
 *    any ICE candidates until [acceptIncomingCall] is explicitly invoked by the user.
 *  - Zero logging of SDPs, ICE candidates, IP addresses, signatures, or peer identifiers.
 */
object CallManager {

    private const val TAG = "Vanish_Call"
    private const val RING_TIMEOUT_MS = 35_000L
    private const val CONNECT_TIMEOUT_MS = 30_000L
    private const val SIGNAL_RETRY_MS = 2_000L
    private const val OFFER_RETRY_MS = 2_500L
    private const val BUSY_GRACE_MS = 1_500L
    /** How long a dropped connection may take to come back, for example when leaving Wi-Fi. */
    private const val RECONNECT_WINDOW_MS = 25_000L
    /** The other phone may be asleep, or this one still connecting. */
    private val RETRYABLE_CALL_ERRORS = setOf("user_offline", "not_authenticated", "unauthenticated", "rate_limited", "timeout")
    private const val STATS_POLL_INTERVAL_MS = 1_000L
    private const val MAX_BUFFERED_ICE = 64

    enum class CallState {
        IDLE,
        OUTGOING_RINGING,
        INCOMING_RINGING,
        CONNECTING,
        CONNECTED,
        ENDED
    }

    data class CallStats(
        val bitrateMbps: Double = 0.0,
        val width: Int = 0,
        val height: Int = 0,
        val fps: Int = 0,
        val rttMs: Int = 0,
        val packetLossPct: Double = 0.0,
        val audioBitrateKbps: Double = 0.0
    )

    private val _state = MutableStateFlow(CallState.IDLE)
    val state: StateFlow<CallState> = _state.asStateFlow()

    private val _stats = MutableStateFlow(CallStats())
    val stats: StateFlow<CallStats> = _stats.asStateFlow()

    private val _statusText = MutableStateFlow("Encrypted P2P")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private val _currentProfile = MutableStateFlow(CallQualityProfile.ULTRA_WIFI)
    val currentProfile: StateFlow<CallQualityProfile> = _currentProfile.asStateFlow()

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    private val _isSpeakerOn = MutableStateFlow(false)
    val isSpeakerOn: StateFlow<Boolean> = _isSpeakerOn.asStateFlow()

    private val _isCameraEnabled = MutableStateFlow(true)
    val isCameraEnabled: StateFlow<Boolean> = _isCameraEnabled.asStateFlow()

    @Volatile
    var onCallEnded: ((reason: String) -> Unit)? = null

    private val DEFAULT_ICE_SERVERS: List<PeerConnection.IceServer> = listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
    )

    var customIceServers: List<PeerConnection.IceServer> = DEFAULT_ICE_SERVERS

    /** When the latest call ended, or 0. */
    var lastCallEndedElapsedMs: Long = 0L
        private set

    /** When this call was first connected, or 0. Survives the call screen being rebuilt. */
    @Volatile
    var connectedAtElapsedMs: Long = 0L
        private set

    private val _isReconnecting = MutableStateFlow(false)
    /** The call was connected and is trying to get its connection back. */
    val isReconnecting: StateFlow<Boolean> = _isReconnecting.asStateFlow()

    fun isVideoCallActive(): Boolean = isCallActive() && isVideoCall

    fun currentCallId(): String? = activeCallId

    fun currentPeerId(): String? = activePeerId

    fun isCallActive(): Boolean {
        val current = _state.value
        return current != CallState.IDLE && current != CallState.ENDED
    }

    // ------------------------------------------------------------------
    // Internal state
    // ------------------------------------------------------------------
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val stateLock = Any()
    private val factoryInitialized = AtomicBoolean(false)
    private val listenersRegistered = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var activeCallId: String? = null

    @Volatile
    private var activePeerId: String? = null

    @Volatile
    private var activeMediaType: String = "audio"

    @Volatile
    private var isVideoCall: Boolean = false

    @Volatile
    private var isOutgoing: Boolean = false

    // Pending incoming offer (stored strictly before PeerConnection creation)
    private var pendingOfferSdp: String? = null
    private var pendingOfferTimestamp: Long = 0L
    private var pendingOfferSig: String? = null

    /** An offer whose signature has been checked. */
    data class IncomingOffer(
        val callId: String,
        val peerId: String,
        val mediaType: String,
        val timestamp: Long,
        val sdp: String,
        val signatureB64: String
    )

    // Everything below is only touched on the main thread, so call decisions can't race each other.
    /** Ringing through the notification; the call screen has not taken over yet. */
    private var waitingOffer: IncomingOffer? = null
    private var waitingOfferJob: Job? = null
    /** The other person's call that lost against ours. A fallback in case ours can't get through. */
    private var crossingOffer: IncomingOffer? = null
    /** After a switch, the ID the call screen still knows this call by. */
    private var switchedFromCallId: String? = null
    private var localOfferSdp: String? = null
    private var offerMayHaveArrived = false
    private var offerTimedOut = false
    /** They turned our call down as busy, so their own crossing call is the only one that can still connect. */
    private var peerSaidBusy = false
    /** The relay handed our offer over, so the other phone can use our network addresses. */
    private var offerHandedOver = false
    private var restartingConnection = false
    private val answerGate = CallAnswerGate()
    private var callStartedElapsedMs = 0L
    private var offerRetryJob: Job? = null
    private var connectTimeoutJob: Job? = null
    private var lastPeerSignalAt = 0L
    private val heldLocalIce = mutableListOf<IceCandidate>()
    /** Verified network addresses for calls that are not active yet, by call ID. */
    private val earlyIce = LinkedHashMap<String, MutableList<IceCandidate>>()
    private val seenOffers = LinkedHashSet<String>()
    private val finishedCalls = LinkedHashSet<String>()

    @Volatile
    private var remoteDescriptionSet: Boolean = false
    private val pendingRemoteIceCandidates = mutableListOf<IceCandidate>()

    // WebRTC resources
    @Volatile
    private var eglBase: EglBase? = null
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var remoteVideoTrack: VideoTrack? = null
    private var videoCapturer: CameraVideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null

    @Volatile
    private var localRenderer: VideoSink? = null

    @Volatile
    private var remoteRenderer: VideoSink? = null

    // AudioManager restore state
    private var isAudioSetForCall = false
    private var audioFocusRequest: AudioFocusRequest? = null

    // Background jobs
    private var ringTimeoutJob: Job? = null
    private var statsJob: Job? = null
    private var iceFailureGraceJob: Job? = null

    // Stats delta accumulators
    private val statsLock = Any()
    private var lastVideoBytesSent: Long = 0L
    private var lastVideoBytesReceived: Long = 0L
    private var lastAudioBytesSent: Long = 0L
    private var lastAudioBytesReceived: Long = 0L
    private var lastPacketsLost: Long = 0L
    private var lastPacketsReceived: Long = 0L
    private var lastStatsTimeMs: Long = 0L

    // ------------------------------------------------------------------
    // Socket signaling listeners
    // ------------------------------------------------------------------
    // Signals arrive on the socket's thread. Handling them on the main thread keeps them in order and free of races.
    private val callAnswerListener: (JSONObject) -> Unit = { data ->
        scope.launch { handleIncomingAnswer(data) }
    }

    private val callIceListener: (JSONObject) -> Unit = { data ->
        scope.launch { handleIncomingIce(data) }
    }

    private val callControlListener: (JSONObject) -> Unit = { data ->
        scope.launch { handleIncomingControl(data) }
    }

    // ------------------------------------------------------------------
    // EGL & Renderer lifecycle
    // ------------------------------------------------------------------
    @Synchronized
    fun initEgl(context: Context): EglBase {
        appContext = context.applicationContext
        return eglBase ?: EglBase.create().also { eglBase = it }
    }

    /** Moves both videos here, away from the screen that showed them before. */
    fun attachRenderers(localView: VideoSink, remoteView: VideoSink) {
        synchronized(stateLock) {
            localRenderer?.let { old -> localVideoTrack?.removeSink(old) }
            remoteRenderer?.let { old -> remoteVideoTrack?.removeSink(old) }

            localRenderer = localView
            remoteRenderer = remoteView

            localVideoTrack?.addSink(localView)
            remoteVideoTrack?.addSink(remoteView)
        }
    }

    /** Does nothing if another screen shows the videos by now. */
    fun detachRenderers(localView: VideoSink) {
        synchronized(stateLock) {
            if (localRenderer !== localView) return
            localRenderer?.let { old -> localVideoTrack?.removeSink(old) }
            remoteRenderer?.let { old -> remoteVideoTrack?.removeSink(old) }
            localRenderer = null
            remoteRenderer = null
        }
    }

    // ------------------------------------------------------------------
    // Public Call Control API
    // ------------------------------------------------------------------
    fun startOutgoingCall(
        context: Context,
        peerId: String,
        mediaType: String,
        profile: CallQualityProfile = CallQualityProfile.ULTRA_WIFI
    ): Boolean {
        val safeCtx = context.applicationContext
        listen(safeCtx)
        val normalizedMedia = if (mediaType == "video") "video" else "audio"

        // They are already calling us: pick up instead of calling back.
        waitingOffer?.takeIf { it.peerId == peerId && !isCallActive() }?.let { takeWaitingOffer(safeCtx, it) }
        if (_state.value == CallState.INCOMING_RINGING && activePeerId == peerId) {
            if (CallGlare.mayAnswerForUser(normalizedMedia, activeMediaType)) acceptIncomingCall(safeCtx, profile)
            return true
        }
        if (isCallActive()) {
            Log.w(TAG, "Ignoring outgoing call request while call is active")
            return false
        }
        // Someone else is ringing, but the user chose to call this person instead.
        waitingOffer?.let { other ->
            sendSignedControl(safeCtx, other.callId, other.peerId, "busy")
            missWaitingCall(safeCtx)
        }

        val effectiveProfile = resolveEffectiveProfile(safeCtx, profile)
        val callId = CallSignalingCrypto.generateCallId()

        synchronized(stateLock) {
            resetSessionFieldsLocked()
            activeCallId = callId
            activePeerId = peerId
            activeMediaType = normalizedMedia
            isVideoCall = (normalizedMedia == "video")
            isOutgoing = true
            answerGate.callPlaced()
            callStartedElapsedMs = SystemClock.elapsedRealtime()
            _currentProfile.value = effectiveProfile
            _isMuted.value = false
            _isCameraEnabled.value = isVideoCall
            _isSpeakerOn.value = isVideoCall
            _stats.value = CallStats()
            _statusText.value = "Calling…"
            _state.value = CallState.OUTGOING_RINGING
        }

        configureAudioForCall(safeCtx, speakerOn = isVideoCall)
        VanishSoundEngine.startOutgoingDialTone(safeCtx)
        startRingTimeout(safeCtx, isOutgoingCall = true)

        val pc = createAndSetupPeerConnection(safeCtx, effectiveProfile)
        if (pc == null) {
            finishCallLocally("setup_failed", "Call setup failed")
            return true
        }

        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(
                MediaConstraints.KeyValuePair(
                    "OfferToReceiveVideo",
                    if (isVideoCall) "true" else "false"
                )
            )
        }

        pc.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(sessionDescription: SessionDescription?) {
                if (sessionDescription == null || activeCallId != callId) return
                val tunedSdp = CallQualityProfile.tuneSdp(
                    sessionDescription.description,
                    _currentProfile.value,
                    normalizedMedia == "video"
                )
                if (!CallSignalingCrypto.hasValidDtlsFingerprint(tunedSdp)) {
                    failCall(callId, "security_error", "Missing DTLS fingerprint")
                    return
                }
                val tunedOffer = SessionDescription(SessionDescription.Type.OFFER, tunedSdp)
                pc.setLocalDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        // On the main thread, so an offer can never go out for a call that was just given up.
                        scope.launch {
                            if (activeCallId != callId) return@launch
                            localOfferSdp = tunedSdp
                            sendSignedOffer(safeCtx, callId, peerId, normalizedMedia, tunedSdp)
                        }
                    }

                    override fun onSetFailure(error: String?) {
                        Log.e(TAG, "Failed to set local offer SDP")
                        failCall(callId, "sdp_error", "Failed to start call")
                    }
                }, tunedOffer)
            }

            override fun onCreateFailure(error: String?) {
                Log.e(TAG, "Failed to create offer SDP")
                failCall(callId, "sdp_error", "Failed to start call")
            }
        }, constraints)
        return true
    }

    // ------------------------------------------------------------------
    // Incoming offers, and both people calling at once (see CallGlare)
    // ------------------------------------------------------------------
    /** Receives call signals from now on, even before a call screen exists. */
    fun listen(context: Context) {
        appContext = context.applicationContext
        registerSocketListeners()
    }

    fun hasWaitingCall(): Boolean = waitingOffer != null

    /** True if [callId] is the call going on now, also after it was merged with the other person's call. */
    fun isVideo(): Boolean = isVideoCall

    fun isCurrentCall(callId: String?): Boolean =
        callId != null && activeCallId != null && (callId == activeCallId || callId == switchedFromCallId)

    /** Main thread only. The caller must have checked the offer's signature. Says whether to ring or reply busy. */
    fun onVerifiedOffer(context: Context, offer: IncomingOffer): CallGlare.Decision {
        val ctx = context.applicationContext
        appContext = ctx
        if (offer.callId == activeCallId && offer.peerId == activePeerId && !isOutgoing &&
            _state.value == CallState.CONNECTED && offer.timestamp > lastPeerSignalAt
        ) {
            answerRestart(ctx, offer)
            return CallGlare.Decision.IGNORE
        }
        if (offer.callId in finishedCalls || offer.callId in seenOffers ||
            CallReplayGuard.getInstance(ctx).hasSeen(offer.callId)
        ) {
            return CallGlare.Decision.IGNORE
        }
        remember(seenOffers, offer.callId)

        val decision = CallGlare.decide(currentForGlare(), offer.callId, offer.peerId, offer.mediaType, offer.timestamp)
        Log.i(TAG, "Incoming offer: $decision")
        when (decision) {
            CallGlare.Decision.RING -> holdOffer(ctx, offer)
            CallGlare.Decision.REPLACE_AND_RING -> {
                if (isCallActive()) finishCallLocally("end", "Call ended")
                holdOffer(ctx, offer)
            }
            CallGlare.Decision.KEEP_MINE -> {
                crossingOffer = offer
                if (peerSaidBusy) fallBackToCrossingOffer(ctx) else repeatOfferInCaseItGotLost(ctx)
            }
            CallGlare.Decision.ANSWER_NOW -> switchTo(ctx, offer, answerNow = true)
            CallGlare.Decision.BUSY, CallGlare.Decision.IGNORE -> Unit
        }
        return decision
    }

    private fun currentForGlare(): CallGlare.Current? {
        val callId = activeCallId
        val peerId = activePeerId
        if (isCallActive() && callId != null && peerId != null) {
            val phase = when (_state.value) {
                CallState.OUTGOING_RINGING -> CallGlare.Phase.CALLING
                CallState.INCOMING_RINGING -> CallGlare.Phase.RINGING
                else -> CallGlare.Phase.IN_CALL
            }
            return CallGlare.Current(phase, callId, peerId, activeMediaType, offerMayHaveArrived, lastPeerSignalAt)
        }
        return waitingOffer?.let {
            CallGlare.Current(CallGlare.Phase.RINGING, it.callId, it.peerId, it.mediaType, lastPeerSignalAt = it.timestamp)
        }
    }

    private fun holdOffer(ctx: Context, offer: IncomingOffer) {
        clearWaitingOffer()
        waitingOffer = offer
        waitingOfferJob = scope.launch {
            delay(RING_TIMEOUT_MS)
            if (waitingOffer?.callId == offer.callId) missWaitingCall(ctx)
        }
    }

    private fun clearWaitingOffer() {
        waitingOfferJob?.cancel()
        waitingOfferJob = null
        waitingOffer = null
    }

    /** The caller gave up, or time ran out, before the call screen opened. */
    private fun missWaitingCall(ctx: Context) {
        val offer = waitingOffer ?: return
        remember(finishedCalls, offer.callId)
        clearWaitingOffer()
        CallNotifier.stopRinging(ctx)
        CallNotifier.missed(ctx, offer.peerId, offer.mediaType == "video")
    }

    private fun takeWaitingOffer(ctx: Context, offer: IncomingOffer) {
        CallNotifier.stopRinging(ctx)
        prepareIncomingCall(
            ctx, offer.callId, offer.peerId, offer.mediaType, offer.sdp, offer.timestamp, offer.signatureB64
        )
    }

    /**
     * Gives up our own unanswered call for [offer] from the same person. The microphone and camera keep running and
     * the call screen stays open, so to the user it is one call that got picked up.
     */
    private fun switchTo(ctx: Context, offer: IncomingOffer, answerNow: Boolean): Boolean {
        val oldCallId = activeCallId ?: return false
        val peerId = activePeerId ?: return false
        if (!CallReplayGuard.getInstance(ctx).checkAndRecord(offer.callId)) return false

        cancelRingTimeout()
        // Stops our old call from ringing over there if it arrived before they started theirs.
        if (offerMayHaveArrived) sendSignedControl(ctx, oldCallId, peerId, "cancel")
        remember(finishedCalls, oldCallId)

        val oldConnection = synchronized(stateLock) {
            remoteRenderer?.let { remoteVideoTrack?.removeSink(it) }
            remoteVideoTrack = null
            peerConnection.also { peerConnection = null }
        }
        val mediaChanged = activeMediaType != offer.mediaType
        synchronized(stateLock) {
            resetSessionFieldsLocked()
            activeCallId = offer.callId
            activePeerId = offer.peerId
            activeMediaType = offer.mediaType
            isVideoCall = offer.mediaType == "video"
            isOutgoing = false
            switchedFromCallId = oldCallId
            lastPeerSignalAt = offer.timestamp
            pendingOfferSdp = offer.sdp
            pendingOfferTimestamp = offer.timestamp
            pendingOfferSig = offer.signatureB64
            pendingRemoteIceCandidates.addAll(earlyIce.remove(offer.callId).orEmpty())
        }
        try {
            oldConnection?.close()
            oldConnection?.dispose()
        } catch (_: Exception) {
        }
        VanishSoundEngine.stopLooping()
        if (!isVideoCall) {
            releaseLocalVideo()
            _isCameraEnabled.value = false
        }

        if (answerNow) {
            _statusText.value = "Connecting…"
            _state.value = CallState.CONNECTING
            answerActiveOffer(ctx, _currentProfile.value, speakerOn = if (mediaChanged) false else _isSpeakerOn.value)
        } else {
            // They want video but we chose voice, so the user decides.
            _isCameraEnabled.value = isVideoCall
            _statusText.value = if (isVideoCall) "Incoming video call" else "Incoming voice call"
            _state.value = CallState.INCOMING_RINGING
            startRingTimeout(ctx, isOutgoingCall = false)
        }
        return true
    }

    /** Our call can't get through, but theirs reached us: use that one. Also covers older app versions. */
    private fun fallBackToCrossingOffer(ctx: Context): Boolean {
        val offer = crossingOffer ?: return false
        crossingOffer = null
        if (_state.value != CallState.OUTGOING_RINGING || offer.callId in finishedCalls) return false
        return switchTo(ctx, offer, CallGlare.mayAnswerForUser(activeMediaType, offer.mediaType))
    }

    /** They are waiting for our offer to answer it. The same call ID is ignored if it did arrive. */
    private fun repeatOfferInCaseItGotLost(ctx: Context) {
        val callId = activeCallId ?: return
        if (!offerHandedOver) return // the normal retries are still running
        offerRetryJob?.cancel()
        offerRetryJob = scope.launch {
            repeat(2) {
                delay(4_000L)
                val sdp = localOfferSdp
                val peerId = activePeerId
                if (activeCallId != callId || _state.value != CallState.OUTGOING_RINGING || sdp == null || peerId == null) {
                    return@launch
                }
                SocketHandler.sendCallOffer(signedOffer(ctx, callId, peerId, activeMediaType, sdp), null)
            }
        }
    }

    /**
     * After the network path is lost for good, the caller renegotiates it under the same call ID. Only done when
     * the call would end anyway, because older app versions answer this with "busy".
     */
    private fun restartConnection() {
        val ctx = appContext ?: return
        val callId = activeCallId ?: return
        val peerId = activePeerId ?: return
        val pc = synchronized(stateLock) { peerConnection } ?: return
        if (!isOutgoing || restartingConnection) return
        restartingConnection = true
        val withVideo = isVideoCall
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", if (withVideo) "true" else "false"))
        }
        pc.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(sessionDescription: SessionDescription?) {
                if (sessionDescription == null || activeCallId != callId) return
                val sdp = CallQualityProfile.tuneSdp(sessionDescription.description, _currentProfile.value, withVideo)
                pc.setLocalDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        scope.launch { sendRestartOffer(ctx, callId, peerId, sdp) }
                    }
                }, SessionDescription(SessionDescription.Type.OFFER, sdp))
            }
        }, constraints)
    }

    /** Repeats until this phone is back online too; the reconnect window ends it otherwise. */
    private fun sendRestartOffer(ctx: Context, callId: String, peerId: String, sdp: String) {
        if (activeCallId != callId || !restartingConnection || !_isReconnecting.value) return
        SocketHandler.sendCallOffer(signedOffer(ctx, callId, peerId, activeMediaType, sdp)) { ok, _ ->
            if (!ok) scope.launch {
                delay(OFFER_RETRY_MS)
                // By now it also lists the network addresses found in the meantime.
                val latest = synchronized(stateLock) { peerConnection }?.localDescription?.description ?: sdp
                sendRestartOffer(ctx, callId, peerId, latest)
            }
        }
    }

    private fun answerRestart(ctx: Context, offer: IncomingOffer) {
        val pc = synchronized(stateLock) { peerConnection } ?: return
        val withVideo = isVideoCall
        lastPeerSignalAt = offer.timestamp
        val sdp = CallQualityProfile.tuneSdp(offer.sdp, _currentProfile.value, withVideo)
        pc.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                if (activeCallId != offer.callId) return
                pc.createAnswer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(sessionDescription: SessionDescription?) {
                        if (sessionDescription == null || activeCallId != offer.callId) return
                        val answer = CallQualityProfile.tuneSdp(
                            sessionDescription.description, _currentProfile.value, withVideo
                        )
                        pc.setLocalDescription(object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                scope.launch {
                                    if (activeCallId == offer.callId) {
                                        sendSignedAnswer(ctx, offer.callId, offer.peerId, answer)
                                    }
                                }
                            }
                        }, SessionDescription(SessionDescription.Type.ANSWER, answer))
                    }
                }, MediaConstraints())
            }
        }, SessionDescription(SessionDescription.Type.OFFER, sdp))
    }

    private fun remember(set: LinkedHashSet<String>, callId: String) {
        set.add(callId)
        while (set.size > 64) set.remove(set.first())
    }

    /** Ends the call from a background callback, unless it has already been replaced by another one. */
    private fun failCall(callId: String, reason: String, message: String, tellPeer: Boolean = false) {
        scope.launch {
            if (activeCallId != callId) return@launch
            val ctx = appContext
            val peerId = activePeerId
            if (tellPeer && ctx != null && peerId != null) sendSignedControl(ctx, callId, peerId, "end")
            finishCallLocally(reason, message)
        }
    }

    /**
     * CRITICAL SECURITY (Pre-Answer IP-Leak Protection):
     * Verifies the incoming offer's Ed25519 signature and DTLS SHA-256 fingerprint,
     * records pending call metadata, enters [CallState.INCOMING_RINGING], and starts
     * the 35-second ring timeout. Does NOT create a [PeerConnection] or gather/send
     * any ICE candidates until [acceptIncomingCall] is called.
     */
    fun prepareIncomingCall(
        context: Context,
        callId: String,
        peerId: String,
        mediaType: String,
        offerSdp: String,
        offerTimestamp: Long,
        offerSig: String
    ) {
        val safeCtx = context.applicationContext
        listen(safeCtx)

        if (callId in finishedCalls) {
            Log.i(TAG, "The caller already hung up")
            return
        }

        val myId = DeviceIdManager.getId(safeCtx)
        val engine = VanishEngine.getInstance(safeCtx)

        // Verify signature + DTLS fingerprint strictly before accepting state transition
        val validOffer = engine.verifyCallOffer(
            callId = callId,
            from = peerId,
            to = myId,
            mediaType = mediaType,
            timestamp = offerTimestamp,
            sdp = offerSdp,
            signatureB64 = offerSig
        ) && CallSignalingCrypto.hasValidDtlsFingerprint(offerSdp)

        if (!validOffer) {
            Log.w(TAG, "Rejected invalid or unverified incoming call offer")
            return
        }

        if (isCallActive()) {
            // Busy auto-reply is owned by SocketService to avoid duplicate signed packets
            return
        }

        // Persistent SHA-256 TTL replay cache blocks replayed offers even across app restarts
        if (!CallReplayGuard.getInstance(safeCtx).checkAndRecord(callId)) {
            Log.w(TAG, "Rejected replayed call offer")
            return
        }
        remember(seenOffers, callId)
        if (waitingOffer?.callId == callId) clearWaitingOffer()

        val normalizedMedia = if (mediaType == "video") "video" else "audio"

        synchronized(stateLock) {
            resetSessionFieldsLocked()
            activeCallId = callId
            activePeerId = peerId
            activeMediaType = normalizedMedia
            isVideoCall = (normalizedMedia == "video")
            isOutgoing = false
            lastPeerSignalAt = offerTimestamp
            pendingOfferSdp = offerSdp
            pendingOfferTimestamp = offerTimestamp
            pendingOfferSig = offerSig
            pendingRemoteIceCandidates.addAll(earlyIce.remove(callId).orEmpty())
            _isMuted.value = false
            _isCameraEnabled.value = isVideoCall
            _isSpeakerOn.value = isVideoCall
            _stats.value = CallStats()
            _statusText.value = if (isVideoCall) "Incoming video call" else "Incoming voice call"
            _state.value = CallState.INCOMING_RINGING
        }

        startRingTimeout(safeCtx, isOutgoingCall = false)
    }

    /**
     * Accepts the pending incoming call. Only NOW is the [PeerConnection] created,
     * local media started, remote offer applied, answer created/signed/sent, and
     * any buffered ICE candidates flushed.
     */
    fun acceptIncomingCall(
        context: Context,
        profile: CallQualityProfile = CallQualityProfile.ULTRA_WIFI
    ) {
        val safeCtx = context.applicationContext
        appContext = safeCtx

        synchronized(stateLock) {
            if (_state.value != CallState.INCOMING_RINGING) {
                Log.w(TAG, "acceptIncomingCall ignored — not in INCOMING_RINGING state")
                return
            }
            _statusText.value = "Connecting…"
            _state.value = CallState.CONNECTING
        }

        cancelRingTimeout()
        VanishSoundEngine.stopLooping()
        answerActiveOffer(safeCtx, resolveEffectiveProfile(safeCtx, profile), speakerOn = isVideoCall)
    }

    /** Builds our side of the connection for the active call's offer and sends the answer. */
    private fun answerActiveOffer(safeCtx: Context, effectiveProfile: CallQualityProfile, speakerOn: Boolean) {
        val callId = activeCallId ?: return
        val peerId = activePeerId ?: return
        val rawOfferSdp = pendingOfferSdp ?: return
        val withVideo = isVideoCall
        _currentProfile.value = effectiveProfile
        startConnectTimeout(callId)
        configureAudioForCall(safeCtx, speakerOn)

        val pc = createAndSetupPeerConnection(safeCtx, effectiveProfile)
        if (pc == null) {
            failCall(callId, "setup_failed", "Call setup failed", tellPeer = true)
            return
        }

        val tunedRemoteOfferSdp = CallQualityProfile.tuneSdp(rawOfferSdp, effectiveProfile, withVideo)
        val remoteOffer = SessionDescription(SessionDescription.Type.OFFER, tunedRemoteOfferSdp)

        pc.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                // WebRTC's own thread must never wait for our lock.
                scope.launch {
                    if (activeCallId != callId) return@launch
                    remoteDescriptionSet = true
                    flushBufferedIceCandidates(pc)
                }
                if (activeCallId != callId) return

                val answerConstraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                    mandatory.add(
                        MediaConstraints.KeyValuePair(
                            "OfferToReceiveVideo",
                            if (withVideo) "true" else "false"
                        )
                    )
                }

                pc.createAnswer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(sessionDescription: SessionDescription?) {
                        if (sessionDescription == null || activeCallId != callId) return
                        val tunedAnswerSdp = CallQualityProfile.tuneSdp(
                            sessionDescription.description,
                            _currentProfile.value,
                            withVideo
                        )
                        if (!CallSignalingCrypto.hasValidDtlsFingerprint(tunedAnswerSdp)) {
                            failCall(callId, "security_error", "Missing DTLS fingerprint", tellPeer = true)
                            return
                        }
                        val tunedAnswer = SessionDescription(SessionDescription.Type.ANSWER, tunedAnswerSdp)
                        pc.setLocalDescription(object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                scope.launch {
                                    if (activeCallId == callId) sendSignedAnswer(safeCtx, callId, peerId, tunedAnswerSdp)
                                }
                            }

                            override fun onSetFailure(error: String?) {
                                Log.e(TAG, "Failed to set local answer SDP")
                                failCall(callId, "sdp_error", "Failed to answer call", tellPeer = true)
                            }
                        }, tunedAnswer)
                    }

                    override fun onCreateFailure(error: String?) {
                        Log.e(TAG, "Failed to create answer SDP")
                        failCall(callId, "sdp_error", "Failed to answer call", tellPeer = true)
                    }
                }, answerConstraints)
            }

            override fun onSetFailure(error: String?) {
                Log.e(TAG, "Failed to set remote offer SDP")
                failCall(callId, "sdp_error", "Failed to answer call", tellPeer = true)
            }
        }, remoteOffer)
    }

    fun declineIncomingCall(context: Context) {
        val safeCtx = context.applicationContext
        val callId = activeCallId
        val peerId = activePeerId
        if (callId != null && peerId != null) {
            sendSignedControl(safeCtx, callId, peerId, "reject")
        }
        finishCallLocally("rejected", "Call declined")
    }

    /** Declines from the notification, whether or not the call screen has opened. Main thread only. */
    fun declineRinging(context: Context, callId: String) {
        val ctx = context.applicationContext
        appContext = ctx
        val waiting = waitingOffer
        if (waiting?.callId == callId) {
            remember(finishedCalls, callId)
            clearWaitingOffer()
            CallReplayGuard.getInstance(ctx).checkAndRecord(callId)
            sendSignedControl(ctx, callId, waiting.peerId, "reject")
        } else if (isCurrentCall(callId) && _state.value == CallState.INCOMING_RINGING) {
            declineIncomingCall(ctx)
        }
    }

    fun endCall(context: Context, action: String = "end") {
        val safeCtx = context.applicationContext
        val callId = activeCallId
        val peerId = activePeerId
        val currentState = _state.value
        val effectiveAction = if (
            action == "end" &&
            isOutgoing &&
            currentState == CallState.OUTGOING_RINGING
        ) {
            "cancel"
        } else if (action in CallSignalingCrypto.ALLOWED_CALL_ACTIONS) {
            action
        } else {
            "end"
        }

        if (callId != null && peerId != null && currentState != CallState.IDLE && currentState != CallState.ENDED) {
            sendSignedControl(safeCtx, callId, peerId, effectiveAction)
        }
        finishCallLocally(effectiveAction, "Call ended")
    }

    fun toggleMute() {
        val newMuted = !_isMuted.value
        _isMuted.value = newMuted
        val track = synchronized(stateLock) { localAudioTrack }
        track?.setEnabled(!newMuted)
    }

    fun toggleSpeaker(context: Context) {
        val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return
        val newSpeaker = !_isSpeakerOn.value
        _isSpeakerOn.value = newSpeaker
        applySpeakerRouting(audioManager, newSpeaker)
    }

    fun toggleCamera() {
        if (!isVideoCall) return
        val newEnabled = !_isCameraEnabled.value
        _isCameraEnabled.value = newEnabled
        val track = synchronized(stateLock) { localVideoTrack }
        track?.setEnabled(newEnabled)
    }

    fun flipCamera() {
        if (!isVideoCall) return
        val capturer = synchronized(stateLock) { videoCapturer }
        capturer?.switchCamera(null)
    }

    fun setQualityProfile(profile: CallQualityProfile) {
        _currentProfile.value = profile
        applyQualityProfileToSenders(profile)
        if (isVideoCall) {
            try {
                val capturer = synchronized(stateLock) { videoCapturer }
                capturer?.changeCaptureFormat(profile.width, profile.height, profile.fps)
            } catch (_: Exception) {
                Log.w(TAG, "Unable to change camera capture format dynamically")
            }
        }
    }

    fun release(context: Context? = null, keepEndedState: Boolean = false) {
        cancelRingTimeout()
        stopStatsPolling()
        iceFailureGraceJob?.cancel()
        iceFailureGraceJob = null
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        offerRetryJob?.cancel()
        offerRetryJob = null
        activeCallId?.let { remember(finishedCalls, it) }

        val ctxToUse = context?.applicationContext ?: appContext
        restoreAudioState(ctxToUse)

        val oldCapturer: CameraVideoCapturer?
        val oldLocalTrack: VideoTrack?
        val oldRemoteTrack: VideoTrack?
        val oldAudioTrack: AudioTrack?
        val oldVideoSource: VideoSource?
        val oldAudioSource: AudioSource?
        val oldHelper: SurfaceTextureHelper?
        val oldPc: PeerConnection?

        synchronized(stateLock) {
            oldCapturer = videoCapturer
            oldLocalTrack = localVideoTrack
            oldRemoteTrack = remoteVideoTrack
            oldAudioTrack = localAudioTrack
            oldVideoSource = videoSource
            oldAudioSource = audioSource
            oldHelper = surfaceTextureHelper
            oldPc = peerConnection

            localRenderer?.let { r -> oldLocalTrack?.removeSink(r) }
            remoteRenderer?.let { r -> oldRemoteTrack?.removeSink(r) }
            localRenderer = null
            remoteRenderer = null

            videoCapturer = null
            localVideoTrack = null
            remoteVideoTrack = null
            localAudioTrack = null
            videoSource = null
            audioSource = null
            surfaceTextureHelper = null
            peerConnection = null

            resetSessionFieldsLocked()
            _stats.value = CallStats()
            _isMuted.value = false
            _isSpeakerOn.value = false
            _isCameraEnabled.value = true
            if (!keepEndedState) {
                _state.value = CallState.IDLE
            }
        }

        try {
            oldPc?.close()
            oldPc?.dispose()
        } catch (_: Exception) {
        }
        try {
            oldCapturer?.stopCapture()
        } catch (_: Exception) {
        }
        try {
            oldCapturer?.dispose()
        } catch (_: Exception) {
        }
        try {
            oldLocalTrack?.dispose()
        } catch (_: Exception) {
        }
        try {
            oldAudioTrack?.dispose()
        } catch (_: Exception) {
        }
        try {
            oldVideoSource?.dispose()
        } catch (_: Exception) {
        }
        try {
            oldAudioSource?.dispose()
        } catch (_: Exception) {
        }
        try {
            oldHelper?.dispose()
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------
    // Internal PeerConnection & Media Setup
    // ------------------------------------------------------------------
    private fun ensureFactory(context: Context): PeerConnectionFactory {
        peerConnectionFactory?.let { return it }

        val egl = initEgl(context)
        if (factoryInitialized.compareAndSet(false, true)) {
            val initOptions = PeerConnectionFactory.InitializationOptions.builder(context)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
            PeerConnectionFactory.initialize(initOptions)
        }

        val encoderFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)

        return PeerConnectionFactory.builder()
            .setOptions(PeerConnectionFactory.Options())
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
            .also { peerConnectionFactory = it }
    }

    private fun createAndSetupPeerConnection(
        context: Context,
        profile: CallQualityProfile
    ): PeerConnection? {
        return try {
            val factory = ensureFactory(context)
            val egl = initEgl(context)
            val currentCallId = activeCallId ?: return null
            val currentPeerId = activePeerId ?: return null

            val hasCustomTurnOverride = customIceServers !== DEFAULT_ICE_SERVERS
            val effectiveIceServers = if (
                CustomizationStorage.isLanOnlyCallModeEnabled(context) && !hasCustomTurnOverride
            ) {
                emptyList()
            } else {
                customIceServers
            }
            val rtcConfig = PeerConnection.RTCConfiguration(effectiveIceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                iceTransportsType = PeerConnection.IceTransportsType.ALL
            }

            val pc = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                override fun onIceCandidate(candidate: IceCandidate?) {
                    if (candidate == null) return
                    scope.launch {
                        if (activeCallId != currentCallId) return@launch
                        // Until the other phone has the offer it would only throw these away.
                        if (isOutgoing && !offerHandedOver) heldLocalIce.add(candidate)
                        else sendSignedIce(context, currentCallId, currentPeerId, candidate)
                    }
                }

                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}

                override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                    if (activeCallId != currentCallId || newState == null) return
                    Log.i(TAG, "PeerConnection state=$newState")
                    scope.launch {
                        if (activeCallId != currentCallId) return@launch
                        // Their first checks can get here before their answer does.
                        if (answerGate.isWaiting) return@launch
                        when (newState) {
                            PeerConnection.PeerConnectionState.CONNECTING -> {
                                if (_state.value != CallState.CONNECTED) {
                                    _state.value = CallState.CONNECTING
                                    _statusText.value = "Connecting…"
                                }
                            }

                            PeerConnection.PeerConnectionState.CONNECTED -> {
                                iceFailureGraceJob?.cancel()
                                iceFailureGraceJob = null
                                restartingConnection = false
                                _isReconnecting.value = false
                                cancelRingTimeout()
                                connectTimeoutJob?.cancel()
                                VanishSoundEngine.stopLooping()
                                // Also reached after a short network drop, which needs no new "connected" sound.
                                if (_state.value != CallState.CONNECTED) VanishSoundEngine.playCallConnected(context)
                                if (connectedAtElapsedMs == 0L) connectedAtElapsedMs = SystemClock.elapsedRealtime()
                                _state.value = CallState.CONNECTED
                                _statusText.value = "Connected"
                                applyQualityProfileToSenders(_currentProfile.value)
                                startStatsPolling()
                            }

                            PeerConnection.PeerConnectionState.FAILED -> {
                                scheduleFailureGraceDisconnect("connection_failed", "Connection lost")
                            }

                            PeerConnection.PeerConnectionState.DISCONNECTED -> {
                                // Often recovers by itself within seconds.
                                if (_state.value == CallState.CONNECTED) _isReconnecting.value = true
                                _statusText.value = "Reconnecting…"
                            }

                            PeerConnection.PeerConnectionState.CLOSED -> {
                                iceFailureGraceJob?.cancel()
                                iceFailureGraceJob = null
                                stopStatsPolling()
                            }

                            else -> Unit
                        }
                    }
                }

                override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                    if (activeCallId != currentCallId || newState == null) return
                    Log.i(TAG, "ICE state=$newState")
                    scope.launch {
                        if (activeCallId != currentCallId) return@launch
                        // Their first checks can get here before their answer does.
                        if (answerGate.isWaiting) return@launch
                        when (newState) {
                            PeerConnection.IceConnectionState.CONNECTED,
                            PeerConnection.IceConnectionState.COMPLETED -> {
                                iceFailureGraceJob?.cancel()
                                iceFailureGraceJob = null
                            }
                            PeerConnection.IceConnectionState.FAILED -> {
                                scheduleFailureGraceDisconnect("ice_failed", "Connection failed")
                            }
                            else -> Unit
                        }
                    }
                }

                override fun onIceConnectionReceivingChange(receiving: Boolean) {}
                override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {}
                override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}
                override fun onAddStream(stream: MediaStream?) {}
                override fun onRemoveStream(stream: MediaStream?) {}
                override fun onDataChannel(dataChannel: DataChannel?) {}
                override fun onRenegotiationNeeded() {}

                override fun onTrack(transceiver: RtpTransceiver?) {
                    val track = transceiver?.receiver?.track() ?: return
                    if (track is VideoTrack) {
                        scope.launch {
                            if (activeCallId != currentCallId) return@launch
                            synchronized(stateLock) {
                                remoteRenderer?.let { old -> remoteVideoTrack?.removeSink(old) }
                                remoteVideoTrack = track
                                remoteRenderer?.let { renderer -> track.addSink(renderer) }
                            }
                        }
                    }
                }

                override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                    val track = receiver?.track() ?: return
                    if (track is VideoTrack) {
                        scope.launch {
                            if (activeCallId != currentCallId) return@launch
                            synchronized(stateLock) {
                                remoteRenderer?.let { old -> remoteVideoTrack?.removeSink(old) }
                                remoteVideoTrack = track
                                remoteRenderer?.let { renderer -> track.addSink(renderer) }
                            }
                        }
                    }
                }
            }) ?: return null

            synchronized(stateLock) {
                peerConnection = pc
            }

            // Audio track with echo cancellation / noise suppression / auto gain
            val audioConstraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
            }
            // After switching to the other person's call the microphone and camera are already running.
            val aTrack = synchronized(stateLock) { localAudioTrack } ?: run {
                val aSource = factory.createAudioSource(audioConstraints)
                factory.createAudioTrack("vanish_audio_0", aSource).also { track ->
                    synchronized(stateLock) {
                        audioSource = aSource
                        localAudioTrack = track
                    }
                }
            }
            aTrack.setEnabled(!_isMuted.value)
            pc.addTrack(aTrack, listOf("vanish_stream"))

            // Video track when video call
            val runningVideo = synchronized(stateLock) { localVideoTrack }
            if (isVideoCall && runningVideo != null) {
                pc.addTrack(runningVideo, listOf("vanish_stream"))
            } else if (isVideoCall) {
                val capturer = createCameraCapturer(context)
                if (capturer != null) {
                    val helper = SurfaceTextureHelper.create("VanishCaptureThread", egl.eglBaseContext)
                    val vSource = factory.createVideoSource(capturer.isScreencast)
                    // Known to release() before anything below can fail with the camera open.
                    synchronized(stateLock) {
                        videoCapturer = capturer
                        surfaceTextureHelper = helper
                        videoSource = vSource
                    }
                    capturer.initialize(helper, context, vSource.capturerObserver)

                    val (capW, capH, capFps) = selectBestCaptureFormat(
                        context = context,
                        preferFront = true,
                        targetWidth = profile.width,
                        targetHeight = profile.height,
                        targetFps = profile.fps
                    )
                    capturer.startCapture(capW, capH, capFps)

                    val vTrack = factory.createVideoTrack("vanish_video_0", vSource).apply {
                        setEnabled(_isCameraEnabled.value)
                    }
                    synchronized(stateLock) {
                        localVideoTrack = vTrack
                        localRenderer?.let { renderer -> vTrack.addSink(renderer) }
                    }
                    pc.addTrack(vTrack, listOf("vanish_stream"))
                } else {
                    Log.w(TAG, "No camera available for video call")
                }
            }

            applyQualityProfileToSenders(profile)
            pc
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize PeerConnection")
            null
        }
    }

    private fun createCameraCapturer(context: Context): CameraVideoCapturer? {
        val enumerator = Camera2Enumerator(context)
        val deviceNames = enumerator.deviceNames
        val frontName = deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
        val backName = deviceNames.firstOrNull { enumerator.isBackFacing(it) }
        val chosen = frontName ?: backName ?: return null
        return enumerator.createCapturer(chosen, null)
    }

    private fun selectBestCaptureFormat(
        context: Context,
        preferFront: Boolean,
        targetWidth: Int,
        targetHeight: Int,
        targetFps: Int
    ): Triple<Int, Int, Int> {
        return try {
            val enumerator = Camera2Enumerator(context)
            val names = enumerator.deviceNames
            val chosen = if (preferFront) {
                names.firstOrNull { enumerator.isFrontFacing(it) } ?: names.firstOrNull()
            } else {
                names.firstOrNull { enumerator.isBackFacing(it) } ?: names.firstOrNull()
            } ?: return Triple(targetWidth, targetHeight, targetFps)

            val formats = enumerator.getSupportedFormats(chosen)
            if (formats.isNullOrEmpty()) return Triple(targetWidth, targetHeight, targetFps)

            val targetArea = targetWidth.toLong() * targetHeight.toLong()
            val best = formats.minByOrNull { fmt ->
                val areaDiff = abs(fmt.width.toLong() * fmt.height.toLong() - targetArea)
                val maxFps = fmt.framerate.max / 1000
                val fpsDiff = abs(maxFps - targetFps).toLong() * 50_000L
                areaDiff + fpsDiff
            } ?: return Triple(targetWidth, targetHeight, targetFps)

            val bestFps = (best.framerate.max / 1000).coerceAtLeast(15).coerceAtMost(targetFps)
            Triple(best.width, best.height, bestFps)
        } catch (_: Exception) {
            Triple(targetWidth, targetHeight, targetFps)
        }
    }

    private fun applyQualityProfileToSenders(profile: CallQualityProfile) {
        val pc = synchronized(stateLock) { peerConnection } ?: return
        for (sender in pc.senders) {
            val kind = sender.track()?.kind() ?: continue
            val params = sender.parameters ?: continue
            val encodings = params.encodings ?: continue
            if (encodings.isEmpty()) continue

            if (kind == MediaStreamTrack.VIDEO_TRACK_KIND) {
                params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                for (encoding in encodings) {
                    encoding.maxBitrateBps = profile.maxBitrateKbps * 1000
                    encoding.minBitrateBps = profile.minBitrateKbps * 1000
                    encoding.maxFramerate = profile.fps
                }
                sender.parameters = params
            } else if (kind == MediaStreamTrack.AUDIO_TRACK_KIND) {
                for (encoding in encodings) {
                    encoding.maxBitrateBps = profile.audioBitrateBps
                }
                sender.parameters = params
            }
        }
    }

    // ------------------------------------------------------------------
    // Signaling Send Helpers (Exact keys matching server.js)
    // ------------------------------------------------------------------
    /** Sends a signal again after a short network drop. Repeats are harmless: the other phone acts on each once. */
    private fun sendWithRetries(
        attempts: Int,
        stillWanted: () -> Boolean,
        send: ((Boolean, String?) -> Unit) -> Unit,
        onFailed: () -> Unit = {}
    ) {
        send { ok, error ->
            if (!ok) scope.launch {
                if (!stillWanted()) return@launch
                if (attempts <= 1 || error !in RETRYABLE_CALL_ERRORS) {
                    onFailed()
                } else {
                    delay(SIGNAL_RETRY_MS)
                    if (stillWanted()) sendWithRetries(attempts - 1, stillWanted, send, onFailed)
                }
            }
        }
    }

    private fun signedOffer(
        context: Context,
        callId: String,
        peerId: String,
        mediaType: String,
        sdp: String
    ): JSONObject {
        val timestamp = System.currentTimeMillis()
        val sig = VanishEngine.getInstance(context).signCallOffer(callId, peerId, mediaType, timestamp, sdp)
        return JSONObject().apply {
            put("callId", callId)
            put("from", DeviceIdManager.getId(context))
            put("to", peerId)
            put("mediaType", mediaType)
            put("timestamp", timestamp)
            put("sdp", sdp)
            put("signatureB64", sig)
        }
    }

    /**
     * Sends the offer, and keeps trying while the other phone is being woken up by the relay's push.
     * Repeats carry the same call ID, so an offer that did arrive is never handled twice.
     */
    private fun sendSignedOffer(
        context: Context,
        callId: String,
        peerId: String,
        mediaType: String,
        sdp: String
    ) {
        offerMayHaveArrived = true
        SocketHandler.sendCallOffer(signedOffer(context, callId, peerId, mediaType, sdp)) { ok, error ->
            scope.launch {
                if (activeCallId != callId || _state.value != CallState.OUTGOING_RINGING) return@launch
                if (ok) {
                    offerWasDelivered(context, callId, peerId)
                    if (crossingOffer != null) repeatOfferInCaseItGotLost(context)
                    return@launch
                }
                if (error == "timeout") offerTimedOut = true
                offerMayHaveArrived = offerTimedOut
                // If ours may have arrived they could be answering it right now, so then ours stays.
                if (!offerMayHaveArrived && fallBackToCrossingOffer(context)) return@launch

                val waited = SystemClock.elapsedRealtime() - callStartedElapsedMs
                if (error in RETRYABLE_CALL_ERRORS && waited < RING_TIMEOUT_MS - 5_000L) {
                    offerRetryJob?.cancel()
                    offerRetryJob = scope.launch {
                        delay(OFFER_RETRY_MS)
                        if (activeCallId == callId && _state.value == CallState.OUTGOING_RINGING) {
                            sendSignedOffer(context, callId, peerId, mediaType, sdp)
                        }
                    }
                } else if (!fallBackToCrossingOffer(context)) {
                    if (offerMayHaveArrived) sendSignedControl(context, callId, peerId, "cancel")
                    finishCallLocally("signaling_failed", when (error) {
                        "invalid_timestamp" -> "Check this phone's date and time"
                        "user_offline" -> "Not reachable right now"
                        else -> "Unable to reach peer"
                    })
                }
            }
        }
    }

    private fun offerWasDelivered(context: Context, callId: String, peerId: String) {
        offerHandedOver = true
        _statusText.value = "Ringing…"
        heldLocalIce.forEach { sendSignedIce(context, callId, peerId, it) }
        heldLocalIce.clear()
    }

    private fun sendSignedAnswer(
        context: Context,
        callId: String,
        peerId: String,
        sdp: String
    ) {
        val myId = DeviceIdManager.getId(context)
        val timestamp = System.currentTimeMillis()
        val sig = VanishEngine.getInstance(context).signCallAnswer(callId, peerId, timestamp, sdp)
        val payload = JSONObject().apply {
            put("callId", callId)
            put("from", myId)
            put("to", peerId)
            put("timestamp", timestamp)
            put("sdp", sdp)
            put("signatureB64", sig)
        }
        sendWithRetries(
            attempts = 8,
            stillWanted = {
                activeCallId == callId && (_state.value == CallState.CONNECTING || _isReconnecting.value)
            },
            send = { SocketHandler.sendCallAnswer(payload, it) },
            onFailed = {
                // While reconnecting, its own time limit decides.
                if (_state.value == CallState.CONNECTING) {
                    failCall(callId, "signaling_failed", "Couldn't connect", tellPeer = true)
                }
            }
        )
    }

    private fun sendSignedIce(
        context: Context,
        callId: String,
        peerId: String,
        candidate: IceCandidate
    ) {
        val myId = DeviceIdManager.getId(context)
        val timestamp = System.currentTimeMillis()
        val candidateJson = JSONObject().apply {
            put("sdpMid", candidate.sdpMid ?: "")
            put("sdpMLineIndex", candidate.sdpMLineIndex)
            put("sdp", candidate.sdp)
        }.toString()
        val sig = VanishEngine.getInstance(context).signCallIce(callId, peerId, timestamp, candidateJson)
        val payload = JSONObject().apply {
            put("callId", callId)
            put("from", myId)
            put("to", peerId)
            put("timestamp", timestamp)
            put("candidate", candidateJson)
            put("signatureB64", sig)
        }
        sendWithRetries(
            attempts = 8,
            stillWanted = { activeCallId == callId },
            send = { SocketHandler.sendCallIce(payload, it) }
        )
    }

    private fun sendSignedControl(
        context: Context,
        callId: String,
        peerId: String,
        action: String
    ) {
        val myId = DeviceIdManager.getId(context)
        val timestamp = System.currentTimeMillis()
        val sig = VanishEngine.getInstance(context).signCallControl(callId, peerId, action, timestamp)
        val payload = JSONObject().apply {
            put("callId", callId)
            put("from", myId)
            put("to", peerId)
            put("action", action)
            put("timestamp", timestamp)
            put("signatureB64", sig)
        }
        // A lost "hung up" would leave the other phone ringing.
        sendWithRetries(attempts = 4, stillWanted = { true }, send = { SocketHandler.sendCallControl(payload, it) })
    }

    // ------------------------------------------------------------------
    // Incoming Signaling Handlers (Strict Ed25519 + DTLS checks)
    // ------------------------------------------------------------------
    private fun handleIncomingAnswer(data: JSONObject) {
        val ctx = appContext ?: return
        val callId = data.optString("callId", "")
        val from = data.optString("from", "")
        val to = data.optString("to", "")
        val timestamp = data.optLong("timestamp", 0L)
        val sdp = data.optString("sdp", "")
        val sig = data.optString("signatureB64", "")

        if (callId != activeCallId || from != activePeerId) return

        val myId = DeviceIdManager.getId(ctx)
        if (to != myId) return

        val verified = VanishEngine.getInstance(ctx).verifyCallAnswer(
            callId, from, to, timestamp, sdp, sig
        ) && CallSignalingCrypto.hasValidDtlsFingerprint(sdp)

        if (!verified) {
            Log.w(TAG, "Rejected unverified or invalid call answer")
            return
        }
        if (isOutgoing && _state.value == CallState.CONNECTED && restartingConnection && timestamp > lastPeerSignalAt) {
            restartingConnection = false
            lastPeerSignalAt = timestamp
            synchronized(stateLock) { peerConnection }?.setRemoteDescription(
                SimpleSdpObserver(),
                SessionDescription(
                    SessionDescription.Type.ANSWER,
                    CallQualityProfile.tuneSdp(sdp, _currentProfile.value, isVideoCall)
                )
            )
            return
        }
        val pc = synchronized(stateLock) { peerConnection } ?: return
        if (!isCallActive() || !answerGate.takeAnswer()) {
            Log.i(TAG, "Ignored a repeated or unexpected answer")
            return
        }
        Log.i(TAG, "Answer received")
        val tunedAnswer = CallQualityProfile.tuneSdp(sdp, _currentProfile.value, isVideoCall)
        val answerDesc = SessionDescription(SessionDescription.Type.ANSWER, tunedAnswer)

        cancelRingTimeout()
        offerRetryJob?.cancel()
        crossingOffer = null
        lastPeerSignalAt = timestamp
        VanishSoundEngine.stopLooping()
        if (!offerHandedOver) {
            // The answer overtook the relay's confirmation of our offer.
            offerHandedOver = true
            heldLocalIce.forEach { sendSignedIce(ctx, callId, from, it) }
            heldLocalIce.clear()
        }
        _state.value = CallState.CONNECTING
        _statusText.value = "Connecting…"
        startConnectTimeout(callId)

        pc.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                // Back to the main thread: WebRTC's own thread must never wait for our lock.
                scope.launch {
                    if (activeCallId != callId) return@launch
                    remoteDescriptionSet = true
                    flushBufferedIceCandidates(pc)
                }
            }

            override fun onSetFailure(error: String?) {
                Log.e(TAG, "Failed to apply remote answer SDP")
                failCall(callId, "sdp_error", "Connection failed", tellPeer = true)
            }
        }, answerDesc)
    }

    private fun handleIncomingIce(data: JSONObject) {
        val ctx = appContext ?: return
        val callId = data.optString("callId", "")
        val from = data.optString("from", "")
        val to = data.optString("to", "")
        val timestamp = data.optLong("timestamp", 0L)
        val candidateRaw = data.optString("candidate", "")
        val sig = data.optString("signatureB64", "")

        val isActive = callId == activeCallId
        if (callId in finishedCalls || (isActive && from != activePeerId)) return

        val myId = DeviceIdManager.getId(ctx)
        if (to != myId) return

        if (!VanishEngine.getInstance(ctx).verifyCallIce(callId, from, to, timestamp, candidateRaw, sig)) {
            Log.w(TAG, "Rejected unverified ICE candidate")
            return
        }

        val ice = try {
            val obj = JSONObject(candidateRaw)
            val sdpMid = obj.optString("sdpMid", "")
            val sdpMLineIndex = obj.optInt("sdpMLineIndex", -1)
            val sdp = obj.optString("sdp", "")
            if (sdpMLineIndex < 0 || sdp.isBlank()) return
            IceCandidate(sdpMid, sdpMLineIndex, sdp)
        } catch (_: Exception) {
            return
        }

        if (!isActive) {
            // These often arrive before the call screen is up. Keep them, or the call may never connect.
            val waiting = earlyIce.getOrPut(callId) { mutableListOf() }
            if (waiting.size < MAX_BUFFERED_ICE) waiting.add(ice)
            while (earlyIce.size > 4) earlyIce.remove(earlyIce.keys.first())
            return
        }

        val readyConnection = synchronized(stateLock) {
            peerConnection.takeIf { remoteDescriptionSet }.also {
                if (it == null && pendingRemoteIceCandidates.size < MAX_BUFFERED_ICE) pendingRemoteIceCandidates.add(ice)
            }
        }
        readyConnection?.addIceCandidate(ice)
    }

    private fun handleIncomingControl(data: JSONObject) {
        val ctx = appContext ?: return
        val callId = data.optString("callId", "")
        val from = data.optString("from", "")
        val to = data.optString("to", "")
        val action = data.optString("action", "")
        val timestamp = data.optLong("timestamp", 0L)
        val sig = data.optString("signatureB64", "")

        val myId = DeviceIdManager.getId(ctx)
        if (to != myId) return

        if (!VanishEngine.getInstance(ctx).verifyCallControl(callId, from, to, action, timestamp, sig)) {
            Log.w(TAG, "Rejected unverified call control message")
            return
        }

        if (callId != activeCallId) {
            // Hung up before our call screen opened, or one of two crossing calls being tidied up.
            val waiting = waitingOffer
            val crossing = crossingOffer
            when {
                waiting != null && waiting.callId == callId -> if (waiting.peerId == from) missWaitingCall(ctx)
                crossing != null && crossing.callId == callId -> if (crossing.peerId == from) crossingOffer = null
                else -> remember(finishedCalls, callId) // its offer may still be on the way
            }
            return
        }
        if (from != activePeerId) return
        // Older app versions answer "busy" when both call at once. Their own call to us is still open: take it.
        if (action == "busy" && _state.value == CallState.OUTGOING_RINGING) {
            if (fallBackToCrossingOffer(ctx)) return
            peerSaidBusy = true
            offerRetryJob?.cancel()
            if (offerTimedOut) {
                // An older app version that is already ringing answers our repeated offer like this. Let it ring.
                offerWasDelivered(ctx, callId, from)
                return
            }
            // Their call may still be on its way to us, so don't show "busy" right away.
            scope.launch {
                delay(BUSY_GRACE_MS)
                if (activeCallId == callId && _state.value == CallState.OUTGOING_RINGING) {
                    finishCallLocally("busy", "Busy on another call")
                }
            }
            return
        }

        val displayMsg = when (action) {
            "reject" -> "Call declined"
            "busy" -> "Busy on another call"
            "cancel" -> "Call canceled"
            else -> "Call ended"
        }
        scope.launch {
            finishCallLocally(action, displayMsg)
        }
    }

    private fun flushBufferedIceCandidates(pc: PeerConnection) {
        val buffered: List<IceCandidate>
        synchronized(stateLock) {
            buffered = pendingRemoteIceCandidates.toList()
            pendingRemoteIceCandidates.clear()
        }
        for (ice in buffered) {
            pc.addIceCandidate(ice)
        }
    }

    // ------------------------------------------------------------------
    // Audio, Timers, Stats & Teardown Helpers
    // ------------------------------------------------------------------
    private fun resolveEffectiveProfile(
        context: Context,
        requested: CallQualityProfile
    ): CallQualityProfile {
        return if (requested == CallQualityProfile.ULTRA_WIFI && !isWifiOrEthernet(context)) {
            CallQualityProfile.BALANCED
        } else {
            requested
        }
    }

    private fun isWifiOrEthernet(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val activeNetwork = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } catch (_: Exception) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun configureAudioForCall(context: Context, speakerOn: Boolean) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        isAudioSetForCall = true
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener { }
                .build()
            audioManager.requestAudioFocus(req)
            audioFocusRequest = req
        } catch (_: Exception) {
            Log.w(TAG, "Unable to request call audio focus")
        }
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        applySpeakerRouting(audioManager, speakerOn)
        _isSpeakerOn.value = speakerOn
    }

    @Suppress("DEPRECATION")
    private fun applySpeakerRouting(audioManager: AudioManager, speakerOn: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val devices = audioManager.availableCommunicationDevices
                val targetDevice = if (speakerOn) {
                    devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                } else {
                    devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                        ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
                        ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
                        ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                }
                if (targetDevice != null && audioManager.setCommunicationDevice(targetDevice)) {
                    return
                }
            } catch (_: Exception) {
                Log.w(TAG, "setCommunicationDevice failed; falling back")
            }
        }
        audioManager.isSpeakerphoneOn = speakerOn
    }

    @Suppress("DEPRECATION")
    private fun restoreAudioState(context: Context?) {
        val ctx = context ?: return
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                audioManager.clearCommunicationDevice()
            } catch (_: Exception) {
            }
        }
        audioFocusRequest?.let { req ->
            try {
                audioManager.abandonAudioFocusRequest(req)
            } catch (_: Exception) {
            }
        }
        audioFocusRequest = null
        if (!isAudioSetForCall) return
        isAudioSetForCall = false
        // Always back to normal, never to what it was before: that could be another app's call, and asking for its
        // mode would keep the phone in a call long after both have ended. A call still running there is not affected.
        audioManager.mode = AudioManager.MODE_NORMAL
        audioManager.isSpeakerphoneOn = false
    }

    private fun startRingTimeout(context: Context, isOutgoingCall: Boolean) {
        cancelRingTimeout()
        val callId = activeCallId ?: return
        val peerId = activePeerId ?: return
        ringTimeoutJob = scope.launch {
            delay(RING_TIMEOUT_MS)
            if (activeCallId == callId &&
                (_state.value == CallState.OUTGOING_RINGING || _state.value == CallState.INCOMING_RINGING)
            ) {
                if (isOutgoingCall) {
                    sendSignedControl(context, callId, peerId, "cancel")
                }
                finishCallLocally("timeout", "No answer")
            }
        }
    }

    private fun cancelRingTimeout() {
        ringTimeoutJob?.cancel()
        ringTimeoutJob = null
    }

    private fun startStatsPolling() {
        stopStatsPolling()
        synchronized(statsLock) {
            lastVideoBytesSent = 0L
            lastVideoBytesReceived = 0L
            lastAudioBytesSent = 0L
            lastAudioBytesReceived = 0L
            lastPacketsLost = 0L
            lastPacketsReceived = 0L
            lastStatsTimeMs = System.currentTimeMillis()
        }

        statsJob = scope.launch {
            while (isActive && _state.value == CallState.CONNECTED) {
                val pc = synchronized(stateLock) { peerConnection } ?: break
                pc.getStats { report -> parseRtcStats(report) }
                delay(STATS_POLL_INTERVAL_MS)
            }
        }
    }

    private fun stopStatsPolling() {
        statsJob?.cancel()
        statsJob = null
    }

    private fun parseRtcStats(report: RTCStatsReport) {
        val nowMs = System.currentTimeMillis()

        var videoBytesSent = 0L
        var videoBytesRecv = 0L
        var audioBytesSent = 0L
        var audioBytesRecv = 0L
        var frameWidth = 0
        var frameHeight = 0
        var fps = 0
        var rttMs = 0
        var packetsLost = 0L
        var packetsReceived = 0L

        for (stat in report.statsMap.values) {
            val members = stat.members
            when (stat.type) {
                "outbound-rtp" -> {
                    val kind = (members["kind"] ?: members["mediaType"])?.toString()
                    val bytes = (members["bytesSent"] as? Number)?.toLong() ?: 0L
                    if (kind == "video") {
                        videoBytesSent += bytes
                        val w = (members["frameWidth"] as? Number)?.toInt() ?: 0
                        val h = (members["frameHeight"] as? Number)?.toInt() ?: 0
                        val f = (members["framesPerSecond"] as? Number)?.toInt() ?: 0
                        if (w > frameWidth) frameWidth = w
                        if (h > frameHeight) frameHeight = h
                        if (f > fps) fps = f
                    } else if (kind == "audio") {
                        audioBytesSent += bytes
                    }
                }

                "inbound-rtp" -> {
                    val kind = (members["kind"] ?: members["mediaType"])?.toString()
                    val bytes = (members["bytesReceived"] as? Number)?.toLong() ?: 0L
                    packetsLost += (members["packetsLost"] as? Number)?.toLong() ?: 0L
                    packetsReceived += (members["packetsReceived"] as? Number)?.toLong() ?: 0L
                    if (kind == "video") {
                        videoBytesRecv += bytes
                        val w = (members["frameWidth"] as? Number)?.toInt() ?: 0
                        val h = (members["frameHeight"] as? Number)?.toInt() ?: 0
                        val f = (members["framesPerSecond"] as? Number)?.toInt() ?: 0
                        if (frameWidth == 0 && w > 0) frameWidth = w
                        if (frameHeight == 0 && h > 0) frameHeight = h
                        if (fps == 0 && f > 0) fps = f
                    } else if (kind == "audio") {
                        audioBytesRecv += bytes
                    }
                }

                "candidate-pair" -> {
                    val pairState = members["state"]?.toString()
                    val nominated = members["nominated"] as? Boolean ?: false
                    if (pairState == "succeeded" && nominated) {
                        val rttSec = (members["currentRoundTripTime"] as? Number)?.toDouble()
                        if (rttSec != null && rttSec > 0.0) {
                            rttMs = (rttSec * 1000.0).toInt()
                        }
                    }
                }
            }
        }

        val elapsedSec: Double
        val deltaVideoBytes: Long
        val deltaAudioBytes: Long
        val deltaPacketsLost: Long
        val deltaPacketsReceived: Long
        synchronized(statsLock) {
            elapsedSec = ((nowMs - lastStatsTimeMs).coerceAtLeast(100L)) / 1000.0
            deltaVideoBytes = if (lastVideoBytesSent > 0 || lastVideoBytesReceived > 0) {
                maxOf(
                    (videoBytesSent - lastVideoBytesSent).coerceAtLeast(0L),
                    (videoBytesRecv - lastVideoBytesReceived).coerceAtLeast(0L)
                )
            } else {
                0L
            }
            deltaAudioBytes = if (lastAudioBytesSent > 0 || lastAudioBytesReceived > 0) {
                maxOf(
                    (audioBytesSent - lastAudioBytesSent).coerceAtLeast(0L),
                    (audioBytesRecv - lastAudioBytesReceived).coerceAtLeast(0L)
                )
            } else {
                0L
            }
            deltaPacketsLost = if (lastPacketsLost > 0L || lastPacketsReceived > 0L) {
                (packetsLost - lastPacketsLost).coerceAtLeast(0L)
            } else {
                0L
            }
            deltaPacketsReceived = if (lastPacketsLost > 0L || lastPacketsReceived > 0L) {
                (packetsReceived - lastPacketsReceived).coerceAtLeast(0L)
            } else {
                0L
            }

            lastVideoBytesSent = videoBytesSent
            lastVideoBytesReceived = videoBytesRecv
            lastAudioBytesSent = audioBytesSent
            lastAudioBytesReceived = audioBytesRecv
            lastPacketsLost = packetsLost
            lastPacketsReceived = packetsReceived
            lastStatsTimeMs = nowMs
        }

        val videoMbps = (deltaVideoBytes * 8.0) / (elapsedSec * 1_000_000.0)
        val audioKbps = (deltaAudioBytes * 8.0) / (elapsedSec * 1_000.0)
        val deltaTotalPackets = deltaPacketsLost + deltaPacketsReceived
        val lossPct = if (deltaTotalPackets > 0L) {
            (deltaPacketsLost.toDouble() * 100.0) / deltaTotalPackets.toDouble()
        } else {
            0.0
        }

        _stats.value = CallStats(
            bitrateMbps = videoMbps,
            width = frameWidth,
            height = frameHeight,
            fps = fps,
            rttMs = rttMs,
            packetLossPct = lossPct,
            audioBitrateKbps = audioKbps
        )
    }

    private fun scheduleFailureGraceDisconnect(reason: String, statusMessage: String) {
        if (iceFailureGraceJob?.isActive == true) return
        val wasConnected = _state.value == CallState.CONNECTED
        if (wasConnected) _isReconnecting.value = true
        _statusText.value = "Reconnecting…"
        if (wasConnected) restartConnection()
        val callIdSnapshot = activeCallId
        iceFailureGraceJob = scope.launch {
            delay(if (wasConnected) RECONNECT_WINDOW_MS else 5_000L)
            if (callIdSnapshot != null) failCall(callIdSnapshot, reason, statusMessage, tellPeer = true)
        }
    }

    private fun finishCallLocally(reason: String, statusMessage: String) {
        val wasActive: Boolean
        synchronized(stateLock) {
            iceFailureGraceJob?.cancel()
            iceFailureGraceJob = null
            wasActive = _state.value != CallState.IDLE && _state.value != CallState.ENDED
            if (!wasActive && _state.value == CallState.ENDED) {
                return
            }
            _statusText.value = statusMessage
            _state.value = CallState.ENDED
            lastCallEndedElapsedMs = SystemClock.elapsedRealtime()
        }
        // They called us as well and may still be waiting on that call.
        crossingOffer?.let { crossing ->
            remember(finishedCalls, crossing.callId)
            appContext?.let { sendSignedControl(it, crossing.callId, crossing.peerId, "reject") }
        }
        val callback = onCallEnded
        VanishSoundEngine.stopLooping()
        if (wasActive) {
            appContext?.let { VanishSoundEngine.playCallEnded(it) }
        }
        release(appContext, keepEndedState = true)
        scope.launch {
            callback?.invoke(reason)
        }
    }

    private fun registerSocketListeners() {
        if (listenersRegistered.compareAndSet(false, true)) {
            SocketHandler.addCallAnswerListener(callAnswerListener)
            SocketHandler.addCallIceListener(callIceListener)
            SocketHandler.addCallControlListener(callControlListener)
        }
    }

    private fun resetSessionFieldsLocked() {
        activeCallId = null
        activePeerId = null
        activeMediaType = "audio"
        isVideoCall = false
        isOutgoing = false
        pendingOfferSdp = null
        pendingOfferTimestamp = 0L
        pendingOfferSig = null
        remoteDescriptionSet = false
        pendingRemoteIceCandidates.clear()
        crossingOffer = null
        switchedFromCallId = null
        localOfferSdp = null
        offerMayHaveArrived = false
        offerTimedOut = false
        peerSaidBusy = false
        restartingConnection = false
        answerGate.reset()
        _isReconnecting.value = false
        offerHandedOver = false
        heldLocalIce.clear()
        lastPeerSignalAt = 0L
        connectedAtElapsedMs = 0L
        offerRetryJob?.cancel()
        offerRetryJob = null
    }

    /** Turns the camera off and frees it, for a video call that continues as a voice call. */
    private fun releaseLocalVideo() {
        val capturer: CameraVideoCapturer?
        val track: VideoTrack?
        val source: VideoSource?
        val helper: SurfaceTextureHelper?
        synchronized(stateLock) {
            capturer = videoCapturer
            track = localVideoTrack
            source = videoSource
            helper = surfaceTextureHelper
            localRenderer?.let { track?.removeSink(it) }
            videoCapturer = null
            localVideoTrack = null
            videoSource = null
            surfaceTextureHelper = null
        }
        // Same order as release(): the camera first, then what it feeds.
        runCatching { capturer?.stopCapture() }
        runCatching { capturer?.dispose() }
        runCatching { track?.dispose() }
        runCatching { source?.dispose() }
        runCatching { helper?.dispose() }
    }

    /** Without this a call whose answer got lost would say "Connecting" forever. */
    private fun startConnectTimeout(callId: String) {
        connectTimeoutJob?.cancel()
        connectTimeoutJob = scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            if (_state.value == CallState.CONNECTING) {
                failCall(callId, "connection_failed", "Couldn't connect", tellPeer = true)
            }
        }
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(sessionDescription: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }
}
