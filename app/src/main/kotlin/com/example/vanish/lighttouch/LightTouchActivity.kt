package com.example.vanish.lighttouch

import android.Manifest
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.vanish.databinding.ActivityLightTouchBinding
import com.example.vanish.engine.IdentityBundle
import com.example.vanish.engine.LightTouchException
import com.example.vanish.engine.LightTouchProtocol
import com.example.vanish.engine.RatchetPrimitives
import com.example.vanish.engine.RatchetPrimitives.wipe
import com.example.vanish.engine.SecurityVerificationException
import com.example.vanish.engine.VanishEngine
import org.json.JSONObject
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Head-to-tail full-duplex optical handshake ("Light Touch") & Day-1 feasibility tester.
 *
 * Geometry:
 *   Top ~48%:    Pure #000000 zone around selfie camera (prevents self-reflection).
 *   Bottom ~52%: Full-width green emitter panel (aligns with peer's selfie camera).
 *
 * Supports:
 * - Full pairing mode when launched with [EXTRA_PEER_BUNDLE_JSON] (completes via [VanishEngine]).
 * - Standalone demo / CRC verification mode when launched without extras.
 * - Day-1 5-level OLED dynamic-range test (auto-sweep every 1.5s or tap green panel to step).
 */
class LightTouchActivity : AppCompatActivity(), LightTouchCameraController.Listener {

    companion object {
        const val EXTRA_PEER_BUNDLE_JSON = "extra_peer_bundle_json"
        const val EXTRA_SAFETY_NUMBER = "extra_safety_number"
        const val EXTRA_PEER_ID = "extra_peer_id"
        const val EXTRA_PEER_NAME = "extra_peer_name"
        const val EXTRA_PEER_ED25519 = "extra_peer_ed25519"
        const val EXTRA_FOUR_EMOJIS = "extra_four_emojis"
        const val EXTRA_DEMO_SECRET_HEX = "extra_demo_secret_hex"
        private const val LOOKUP_ID_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        private val LOOKUP_ID_REGEX = Regex("^[A-Za-z0-9]{8}$")
        private val LT_BUNDLE_INFO = "Vanish-v2-LightTouch-Bundle".toByteArray(Charsets.UTF_8)

        // Measured on TECNO LH8n: MediaTek camera drops occasional frames up to ~67ms.
        // 117ms (7×60Hz) and 100ms (6×60Hz) guarantee 3–4 camera frames per symbol.
        private const val SYMBOL_DURATION_5_LEVEL_MS = 117L
        private const val SYMBOL_DURATION_2_LEVEL_MS = 100L
        // Generous IPS-LCD-safe dark floor for backlit panels + limited-range YUV.
        private const val DARK_THRESHOLD = LightTouchProtocol.DEFAULT_DARK_THRESHOLD
        private const val CONSECUTIVE_DARK_FRAMES_TO_START = 4
        // 950ms bright flash lets MediaTek FlickerAlgo/AE settle before locking.
        private const val AE_CALIBRATION_FLASH_MS = 950L
        private const val TX_INITIAL_DARK_HOLD_MS = 700L
        private const val TX_LOOP_GAP_MS = 450L
        private const val TEST_SWEEP_INTERVAL_MS = 1500L
        private const val RISING_EDGE_DELTA = 0.10f
        private const val ACTIVE_HUD_ALPHA = 0.12f
        private const val IDLE_HUD_ALPHA = 1.0f
        private const val SUCCESS_VIBRATION_MS = 180L
    }

    private enum class SessionState {
        IDLE,
        TESTING_LEVELS,
        WAITING_FOR_DARK,
        CALIBRATING_AE,
        TRANSFERRING,
        COMPLETE
    }

    private lateinit var binding: ActivityLightTouchBinding
    private lateinit var cameraController: LightTouchCameraController
    private val mainHandler = Handler(Looper.getMainLooper())
    private val engine by lazy { VanishEngine.getInstance(this) }

    private var originalBrightness: Float = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    // Default to TWO_LEVEL_MANCHESTER for maximum reliability on backlit IPS LCD panels.
    private var selectedMode: LightTouchProtocol.Mode = LightTouchProtocol.Mode.TWO_LEVEL_MANCHESTER
    private var state: SessionState = SessionState.IDLE
    private var isTransferring: Boolean = false

    private var peerBundle: IdentityBundle? = null
    private var myOpticalSecret: ByteArray? = null
    private var keyCommitTrunc: ByteArray? = null
    private var decoder: LightTouchProtocol.FrameDecoder? = null

    // TX state (monotonic uptimeMillis schedule)
    private var txSymbols: List<Int> = emptyList()
    private var txIndex: Int = 0
    private var txStartTimeMs: Long = 0L
    private var txActive: Boolean = false
    private var txAllowLoop: Boolean = true

    // RX state (driven directly by camera image.timestamp, zero stale frame polling)
    private var consecutiveDarkFrames: Int = 0
    private var rxWaitingForRisingEdge: Boolean = false
    private var rxSamplingActive: Boolean = false
    private var rxComplete: Boolean = false
    private var rxLastDarkLum: Float = 0f
    private var rxLastDarkTimestampNs: Long = 0L
    private var rxStartNs: Long = 0L
    private var rxCurrentBucket: Int = 0
    private var rxBucketSum: Float = 0f
    private var rxBucketCount: Int = 0
    private var ambientFloorLum: Float = DARK_THRESHOLD
    private var lastFrameTimestampNs: Long = 0L
    private var estimatedFrameIntervalMs: Long = 33L

    // Live diagnostics for Day-1 test
    private var minSeenLum: Float = 1f
    private var maxSeenLum: Float = 0f
    private var lastHudLumUpdateMs: Long = 0L

    // Day-1 manual/auto level sweep
    private var testLevel: Int = 0

    private var cameraPermissionAsked = false
    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startCameraIfNeeded()
        } else {
            updateStatus("Camera permission denied — Light Touch needs front camera")
        }
    }

    private val txRunnable = object : Runnable {
        override fun run() {
            if (!txActive || state != SessionState.TRANSFERRING) return

            val symbols = txSymbols
            if (symbols.isEmpty()) return

            if (txIndex < symbols.size) {
                val level = symbols[txIndex]
                setEmitterLevel(level, selectedMode.maxLevel)
                txIndex++
                val nextTick = txStartTimeMs + txIndex * currentSymbolDurationMs()
                val delay = (nextTick - SystemClock.uptimeMillis()).coerceAtLeast(1L)
                mainHandler.postDelayed(this, delay)
            } else {
                // End of frame: hold pure black briefly.
                setEmitterLevel(0, selectedMode.maxLevel)
                if (rxComplete) {
                    // Both sides are done (we finished our final pass so the peer won't lose light).
                    txActive = false
                    finalizeSuccessIfReady()
                } else if (txAllowLoop) {
                    txIndex = 0
                    txStartTimeMs = SystemClock.uptimeMillis() + TX_LOOP_GAP_MS
                    mainHandler.postDelayed(this, TX_LOOP_GAP_MS)
                } else {
                    txActive = false
                }
            }
        }
    }

    private val aeLockRunnable = Runnable {
        if (state != SessionState.CALIBRATING_AE) return@Runnable
        // Lock AE while the screen is at peak brightness so ISO does not spike in pitch dark.
        cameraController.lockExposure()
        setEmitterLevel(0, selectedMode.maxLevel)
        updateStatus("Holding dark sync before transfer...")
        mainHandler.postDelayed(startTransferAfterDarkHoldRunnable, TX_INITIAL_DARK_HOLD_MS)
    }

    private val startTransferAfterDarkHoldRunnable = Runnable {
        if (state != SessionState.CALIBRATING_AE) return@Runnable
        startDuplexTransfer()
    }

    private val testSweepRunnable = object : Runnable {
        override fun run() {
            if (state != SessionState.TESTING_LEVELS) return
            testLevel = (testLevel + 1) % (selectedMode.maxLevel + 1)
            applyTestLevelUi()
            mainHandler.postDelayed(this, TEST_SWEEP_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(
            WindowManager.LayoutParams.FLAG_SECURE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        originalBrightness = window.attributes.screenBrightness

        binding = ActivityLightTouchBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideSystemBars()

        cameraController = LightTouchCameraController(this, this)
        parsePeerBundleFromIntent()
        setupUi()
        setupBackHandler()
        updateModeButtons()
        setEmitterLevel(0, selectedMode.maxLevel)
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        if (state != SessionState.IDLE && state != SessionState.COMPLETE) {
            setMaxBrightness(true)
        }
        if (cameraController.hasCameraPermission()) {
            startCameraIfNeeded()
        } else if (!cameraPermissionAsked) {
            // Once per visit: the permission screen itself resumes this one, so asking every time never ends.
            cameraPermissionAsked = true
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onPause() {
        cancelOpticalLoops()
        if (state == SessionState.WAITING_FOR_DARK ||
            state == SessionState.CALIBRATING_AE ||
            state == SessionState.TRANSFERRING
        ) {
            state = SessionState.IDLE
            isTransferring = false
            setActiveVisualMode(false)
            binding.btnStartPair.text = "Start Pair"
            updateStatus("Paused — tap Start Pair to resume")
        } else if (state == SessionState.TESTING_LEVELS) {
            stopTestMode()
        }
        setEmitterLevel(0, selectedMode.maxLevel)
        setMaxBrightness(false)
        cameraController.stop()
        super.onPause()
    }

    override fun onDestroy() {
        cancelOpticalLoops()
        cameraController.stop()
        setMaxBrightness(false)
        myOpticalSecret?.wipe()
        myOpticalSecret = null
        keyCommitTrunc?.wipe()
        keyCommitTrunc = null
        super.onDestroy()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // Consume all touches during active face-to-face transfer so screens never mis-tap.
        // While still waiting for darkness, Cancel and Close must work.
        if (state == SessionState.CALIBRATING_AE || state == SessionState.TRANSFERRING) {
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && isTransferring) {
            abortActiveTransfer("Cancelled via Volume Down")
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------------
    // Setup & UI
    // ------------------------------------------------------------------
    private fun parsePeerBundleFromIntent() {
        val rawJson = intent.getStringExtra(EXTRA_PEER_BUNDLE_JSON)
        if (rawJson.isNullOrBlank()) {
            peerBundle = null
            binding.tvModeBadge.text = "DEMO"
            return
        }
        val parsed = try {
            engine.parseIdentityBundle(JSONObject(rawJson))
        } catch (_: Exception) {
            null
        }
        if (parsed == null) {
            peerBundle = null
            binding.tvModeBadge.text = "LIVE"
        } else {
            peerBundle = parsed
            binding.tvModeBadge.text = "PAIR"
        }
    }

    private fun setupUi() {
        binding.btnClose.setOnClickListener {
            abortActiveTransfer(null)
            finish()
        }

        binding.btnMode5.setOnClickListener {
            if (isTransferring) return@setOnClickListener
            selectedMode = LightTouchProtocol.Mode.FIVE_LEVEL_GRAY
            updateModeButtons()
            if (state == SessionState.TESTING_LEVELS) {
                testLevel = testLevel.coerceAtMost(selectedMode.maxLevel)
                applyTestLevelUi()
            }
        }

        binding.btnMode2.setOnClickListener {
            if (isTransferring) return@setOnClickListener
            selectedMode = LightTouchProtocol.Mode.TWO_LEVEL_MANCHESTER
            updateModeButtons()
            if (state == SessionState.TESTING_LEVELS) {
                testLevel = testLevel.coerceAtMost(selectedMode.maxLevel)
                applyTestLevelUi()
            }
        }

        binding.btnTestLevels.setOnClickListener {
            if (isTransferring) return@setOnClickListener
            if (state == SessionState.TESTING_LEVELS) {
                stopTestMode()
            } else {
                startTestMode()
            }
        }

        binding.btnStartPair.setOnClickListener {
            if (isTransferring) {
                abortActiveTransfer("Cancelled")
            } else {
                startPairingFlow()
            }
        }

        binding.emitterContainer.setOnClickListener {
            if (state == SessionState.TESTING_LEVELS) {
                // Allow manual stepping through optical levels during Day-1 testing.
                mainHandler.removeCallbacks(testSweepRunnable)
                testLevel = (testLevel + 1) % (selectedMode.maxLevel + 1)
                applyTestLevelUi()
                mainHandler.postDelayed(testSweepRunnable, TEST_SWEEP_INTERVAL_MS)
            }
        }
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isTransferring) {
                    abortActiveTransfer("Cancelled")
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun setMaxBrightness(enable: Boolean) {
        val lp = window.attributes
        lp.screenBrightness = if (enable) 1.0f else originalBrightness
        window.attributes = lp
    }

    private fun startCameraIfNeeded() {
        if (!cameraController.isRunning()) {
            cameraController.start()
        }
    }

    private fun updateModeButtons() {
        val isFive = selectedMode == LightTouchProtocol.Mode.FIVE_LEVEL_GRAY
        binding.btnMode5.apply {
            setTextColor(if (isFive) Color.parseColor("#CC00E676") else Color.parseColor("#88FFFFFF"))
            backgroundTintList = ColorStateList.valueOf(
                Color.parseColor(if (isFive) "#0A1F14" else "#0D0D0D")
            )
            strokeColor = ColorStateList.valueOf(
                Color.parseColor(if (isFive) "#2E7D32" else "#2A2A2A")
            )
        }
        binding.btnMode2.apply {
            setTextColor(if (!isFive) Color.parseColor("#CC00E676") else Color.parseColor("#88FFFFFF"))
            backgroundTintList = ColorStateList.valueOf(
                Color.parseColor(if (!isFive) "#0A1F14" else "#0D0D0D")
            )
            strokeColor = ColorStateList.valueOf(
                Color.parseColor(if (!isFive) "#2E7D32" else "#2A2A2A")
            )
        }
    }

    private fun setActiveVisualMode(active: Boolean) {
        binding.hudContainer.alpha = if (active) ACTIVE_HUD_ALPHA else IDLE_HUD_ALPHA
        binding.seamDivider.visibility = if (active) View.INVISIBLE else View.VISIBLE
        binding.tvEmitterHint.visibility = if (active) View.GONE else View.VISIBLE
    }

    private fun updateStatus(message: String) {
        binding.tvStatus.text = message
    }

    private fun setEmitterLevel(level: Int, maxLevel: Int) {
        val green = levelToGreen(level, maxLevel)
        binding.emitterView.setBackgroundColor(Color.rgb(0, green, 0))
    }

    private fun levelToGreen(level: Int, maxLevel: Int): Int {
        return LightTouchProtocol.levelToGreen(level, maxLevel)
    }

    private fun currentSymbolDurationMs(): Long {
        return when (selectedMode) {
            LightTouchProtocol.Mode.FIVE_LEVEL_GRAY -> SYMBOL_DURATION_5_LEVEL_MS
            LightTouchProtocol.Mode.TWO_LEVEL_MANCHESTER -> SYMBOL_DURATION_2_LEVEL_MS
        }
    }

    // ------------------------------------------------------------------
    // Day-1 Feasibility Test Mode
    // ------------------------------------------------------------------
    private fun startTestMode() {
        cancelOpticalLoops()
        if (!cameraController.hasCameraPermission()) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        startCameraIfNeeded()
        cameraController.unlockExposure()

        state = SessionState.TESTING_LEVELS
        isTransferring = false
        minSeenLum = 1f
        maxSeenLum = 0f
        testLevel = 0
        setMaxBrightness(true)
        setActiveVisualMode(false)
        binding.progressBar.progress = 0
        binding.btnTestLevels.text = "Stop Test"
        applyTestLevelUi()
        mainHandler.postDelayed(testSweepRunnable, TEST_SWEEP_INTERVAL_MS)
    }

    private fun stopTestMode() {
        mainHandler.removeCallbacks(testSweepRunnable)
        state = SessionState.IDLE
        setEmitterLevel(0, selectedMode.maxLevel)
        setMaxBrightness(false)
        binding.btnTestLevels.text = "Test Levels"
        binding.tvEmitterHint.text = "EMITTER ZONE\nAlign with peer selfie camera"
        binding.tvEmitterHint.setTextColor(Color.parseColor("#3300E676"))
        updateStatus("Place phones head-to-tail, then tap Start Pair")
    }

    private fun applyTestLevelUi() {
        val maxLvl = selectedMode.maxLevel
        val green = levelToGreen(testLevel, maxLvl)
        setEmitterLevel(testLevel, maxLvl)
        binding.tvEmitterHint.visibility = View.VISIBLE
        binding.tvEmitterHint.text = "LEVEL $testLevel / $maxLvl (G=$green)\nTap to step"
        binding.tvEmitterHint.setTextColor(
            if (green >= 128) Color.parseColor("#88000000") else Color.parseColor("#8800E676")
        )
        updateStatus("Day-1 Test: Level $testLevel/$maxLvl (G=$green) • Vol-Down/Stop to exit")
    }

    // ------------------------------------------------------------------
    // Full-Duplex Optical Handshake
    // ------------------------------------------------------------------
    private fun startPairingFlow() {
        if (!cameraController.hasCameraPermission()) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        if (state == SessionState.TESTING_LEVELS) {
            stopTestMode()
        }
        startCameraIfNeeded()
        prepareOpticalSecrets()

        state = SessionState.WAITING_FOR_DARK
        isTransferring = true
        rxComplete = false
        txAllowLoop = true
        minSeenLum = 1f
        maxSeenLum = 0f
        setMaxBrightness(true)
        setActiveVisualMode(true)
        binding.btnStartPair.text = "Cancel"
        binding.progressBar.progress = 0

        beginWaitingForDark()
    }

    private fun prepareOpticalSecrets() {
        myOpticalSecret?.wipe()
        keyCommitTrunc?.wipe()

        val secret = RatchetPrimitives.randomBytes(LightTouchProtocol.SECRET_BYTES)
        val commit = try {
            val peer = peerBundle
            val myBundle = engine.getMyIdentityBundle()
            if (peer != null) {
                LightTouchProtocol.computeKeyCommit(
                    xPubA = myBundle.x25519PublicKeyBytes(),
                    edPubA = myBundle.ed25519PublicKeyBytes(),
                    xPubB = peer.x25519PublicKeyBytes(),
                    edPubB = peer.ed25519PublicKeyBytes()
                )
            } else {
                // Real hybrid Light Touch contact exchange: pack an 8-char alphanumeric lookupId
                // inside the exact same 29-byte frame and upload our bundle encrypted by `secret`.
                val chars = CharArray(LightTouchProtocol.KEY_COMMIT_BYTES) {
                    LOOKUP_ID_ALPHABET[java.security.SecureRandom().nextInt(LOOKUP_ID_ALPHABET.length)]
                }
                val myLookupId = String(chars)
                uploadEncryptedLightTouchBundle(myLookupId, secret, myBundle)
                myLookupId.toByteArray(Charsets.US_ASCII)
            }
        } catch (_: Exception) {
            RatchetPrimitives.randomBytes(LightTouchProtocol.KEY_COMMIT_BYTES)
        }

        myOpticalSecret = secret
        keyCommitTrunc = commit
        txSymbols = LightTouchProtocol.encodeFrame(secret, commit, selectedMode)
    }

    private fun beginWaitingForDark() {
        cancelOpticalLoops()
        state = SessionState.WAITING_FOR_DARK
        isTransferring = true
        consecutiveDarkFrames = 0
        rxWaitingForRisingEdge = false
        rxSamplingActive = false
        txActive = false
        txIndex = 0
        decoder = LightTouchProtocol.FrameDecoder(
            mode = selectedMode,
            darkThreshold = DARK_THRESHOLD
        )
        ambientFloorLum = DARK_THRESHOLD
        resetRxAccumulator()
        cameraController.unlockExposure()
        setEmitterLevel(0, selectedMode.maxLevel)
        binding.progressBar.progress = 0
        updateStatus("Place phones head-to-tail (waiting for dark...)")
    }

    private fun startAeCalibrationFlash() {
        state = SessionState.CALIBRATING_AE
        consecutiveDarkFrames = 0
        cameraController.unlockExposure()
        // Emit max brightness so AE converges on peak screen output instead of spiking ISO.
        setEmitterLevel(selectedMode.maxLevel, selectedMode.maxLevel)
        updateStatus("Calibrating camera exposure...")
        mainHandler.postDelayed(aeLockRunnable, AE_CALIBRATION_FLASH_MS)
    }

    private fun startDuplexTransfer() {
        state = SessionState.TRANSFERRING
        resetRxAccumulator()
        decoder?.reset()
        rxWaitingForRisingEdge = true
        rxSamplingActive = false
        rxLastDarkLum = cameraController.getCurrentGreenLuminance()
        rxLastDarkTimestampNs = lastFrameTimestampNs

        txIndex = 0
        txActive = true
        txAllowLoop = true
        txStartTimeMs = SystemClock.uptimeMillis()
        setEmitterLevel(0, selectedMode.maxLevel)
        updateStatus("Calibrating optical link... keep phones still")
        mainHandler.post(txRunnable)
    }

    private fun resetRxAccumulator() {
        rxSamplingActive = false
        rxStartNs = 0L
        rxCurrentBucket = 0
        rxBucketSum = 0f
        rxBucketCount = 0
    }

    private fun handleDecodeEvent(event: LightTouchProtocol.DecodeEvent) {
        when (event) {
            is LightTouchProtocol.DecodeEvent.WaitingForDark -> {
                updateStatus("Waiting for dark alignment...")
            }
            is LightTouchProtocol.DecodeEvent.Calibrating -> {
                updateStatus("Calibrating brightness levels...")
            }
            is LightTouchProtocol.DecodeEvent.Progress -> {
                val pct = (event.fraction * 100f).roundToInt().coerceIn(0, 100)
                binding.progressBar.progress = pct
                updateStatus("Syncing light key: $pct%")
            }
            is LightTouchProtocol.DecodeEvent.Restart -> {
                android.util.Log.w("LightTouchDiag", "RX restart: ${event.reason}")
                onOpticalRestart(event.reason)
            }
            is LightTouchProtocol.DecodeEvent.Success -> {
                android.util.Log.i("LightTouchDiag", "RX SUCCESS! mode=${event.frame.mode}")
                onOpticalSuccess(event.frame)
            }
        }
    }

    private fun onOpticalRestart(reason: String) {
        // Decouple RX restarts from TX so we never trigger a mutual restart storm:
        // keep TX broadcasting full frames cleanly while only resetting the RX decoder.
        resetRxAccumulator()
        decoder?.reset()
        rxWaitingForRisingEdge = !rxComplete && state == SessionState.TRANSFERRING
        binding.progressBar.progress = 0
        updateStatus("$reason — re-syncing RX...")
    }

    private fun onOpticalSuccess(decoded: LightTouchProtocol.DecodedFrame) {
        resetRxAccumulator()
        rxWaitingForRisingEdge = false
        txAllowLoop = false

        val secretCopy = decoded.secret.copyOf()
        val commitCopy = decoded.keyCommitTrunc.copyOf()
        decoded.secret.wipe()

        val peer = peerBundle
        if (peer != null) {
            val mySecret = myOpticalSecret
            if (mySecret == null) {
                secretCopy.wipe()
                commitCopy.wipe()
                onOpticalRestart("Internal secret missing")
                return
            }
            try {
                val pinned = engine.completeLightTouchPairing(
                    peerBundle = peer,
                    myOpticalSecret = mySecret,
                    peerOpticalSecret = secretCopy,
                    receivedPeerCommit = commitCopy
                )
                rxComplete = true
                pendingResultIntent = Intent().apply {
                    putExtra(EXTRA_PEER_ID, pinned.bundle.userId)
                    putExtra(EXTRA_SAFETY_NUMBER, pinned.safetyNumber)
                }
                vibrateSuccess()
                binding.progressBar.progress = 100
                updateStatus("Verified! Safety #${pinned.safetyNumber.take(12)}...")
            } catch (e: LightTouchException) {
                abortActiveTransfer("Blocked: ${e.message ?: "Light Touch verification failed"}")
                return
            } catch (e: SecurityVerificationException) {
                abortActiveTransfer("Blocked: ${e.message ?: "Identity verification failed"}")
                return
            } finally {
                secretCopy.wipe()
                commitCopy.wipe()
            }
        } else {
            val peerLookupId = String(commitCopy, Charsets.US_ASCII)
            commitCopy.wipe()
            if (LOOKUP_ID_REGEX.matches(peerLookupId) && com.example.vanish.SocketHandler.isAuthenticated()) {
                val mySecretCopy = myOpticalSecret?.copyOf()
                rxComplete = true
                vibrateSuccess()
                binding.progressBar.progress = 100
                updateStatus("Fetching & verifying friend key...")
                if (mySecretCopy != null) {
                    completeHybridLightTouchExchange(peerLookupId, secretCopy, mySecretCopy)
                    return
                }
            }
            val hexSecret = secretCopy.joinToString("") { "%02x".format(Locale.US, it) }
            secretCopy.wipe()
            rxComplete = true
            pendingResultIntent = Intent().apply {
                putExtra(EXTRA_DEMO_SECRET_HEX, hexSecret)
            }
            vibrateSuccess()
            binding.progressBar.progress = 100
            updateStatus("CRC PASS! Connect relay server to auto-add contact")
        }

        // Let the current TX frame finish cleanly so the peer never hits light loss on its last byte.
        if (!txActive || txIndex >= txSymbols.size) {
            finalizeSuccessIfReady()
        }
    }

    private var pendingResultIntent: Intent? = null

    private fun finalizeSuccessIfReady() {
        if (!rxComplete) return
        state = SessionState.COMPLETE
        isTransferring = false
        setActiveVisualMode(false)
        setEmitterLevel(0, selectedMode.maxLevel)
        setMaxBrightness(false)
        cameraController.unlockExposure()
        binding.btnStartPair.text = "Start Pair"

        val result = pendingResultIntent
        pendingResultIntent = null
        if (result != null && result.hasExtra(EXTRA_PEER_ID)) {
            setResult(RESULT_OK, result)
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed) finish()
            }, 600L)
        } else if (result != null) {
            setResult(RESULT_OK, result)
        }
    }

    private fun uploadEncryptedLightTouchBundle(
        lookupId: String,
        secret: ByteArray,
        myBundle: IdentityBundle
    ) {
        if (!com.example.vanish.SocketHandler.isAuthenticated()) {
            android.util.Log.w("LightTouchDiag", "Relay not authenticated — skipping bundle upload")
            return
        }
        try {
            val displayName = com.example.vanish.CustomizationStorage.getAgentName(this).orEmpty()
                .ifBlank { "Friend" }
            val payloadJson = org.json.JSONObject().apply {
                put("name", displayName)
                put("bundle", com.google.gson.Gson().toJson(myBundle))
            }.toString().toByteArray(Charsets.UTF_8)
            val key = RatchetPrimitives.hkdfSha256(secret, ByteArray(32), LT_BUNDLE_INFO, 32)
            val aad = "LT|$lookupId".toByteArray(Charsets.UTF_8)
            val ct = RatchetPrimitives.aeadEncrypt(key, payloadJson, aad)
            key.wipe()
            val sealedB64 = RatchetPrimitives.b64Encode(ct)
            val expiresAtMs = System.currentTimeMillis() + 10L * 60_000L
            com.example.vanish.SocketHandler.createInvite(lookupId, sealedB64, expiresAtMs) { ok, err ->
                android.util.Log.i("LightTouchDiag", "LT bundle upload ok=$ok err=$err")
            }
        } catch (e: Exception) {
            android.util.Log.w("LightTouchDiag", "LT bundle upload failed: ${e.message}")
        }
    }

    private fun completeHybridLightTouchExchange(
        peerLookupId: String,
        peerSecret: ByteArray,
        mySecret: ByteArray
    ) {
        com.example.vanish.SocketHandler.peekInvite(peerLookupId) { sealedBlob, _, error ->
            if (sealedBlob.isNullOrBlank()) {
                peerSecret.wipe()
                mySecret.wipe()
                runOnUiThread {
                    updateStatus("Light Touch OK, relay fetch failed: ${error ?: "not_found"}")
                }
                return@peekInvite
            }
            try {
                val key = RatchetPrimitives.hkdfSha256(peerSecret, ByteArray(32), LT_BUNDLE_INFO, 32)
                val aad = "LT|$peerLookupId".toByteArray(Charsets.UTF_8)
                val plain = RatchetPrimitives.aeadDecrypt(key, RatchetPrimitives.b64Decode(sealedBlob), aad)
                key.wipe()
                val obj = org.json.JSONObject(String(plain, Charsets.UTF_8))
                val peerName = obj.optString("name", "Friend").ifBlank { "Friend" }
                val remoteBundle = com.google.gson.Gson().fromJson(
                    obj.getString("bundle"),
                    IdentityBundle::class.java
                )
                val myBundle = engine.getMyIdentityBundle()
                val expectedCommit = LightTouchProtocol.computeKeyCommit(
                    myBundle.x25519PublicKeyBytes(), myBundle.ed25519PublicKeyBytes(),
                    remoteBundle.x25519PublicKeyBytes(), remoteBundle.ed25519PublicKeyBytes()
                )
                val pinned = engine.completeLightTouchPairing(
                    peerBundle = remoteBundle,
                    myOpticalSecret = mySecret,
                    peerOpticalSecret = peerSecret,
                    receivedPeerCommit = expectedCommit
                )
                val emojis = com.example.vanish.engine.QuantumSafeInvite.computeFourEmojis(
                    engine.myUserId, myBundle.x25519PublicKeyBytes(), myBundle.ed25519PublicKeyBytes(),
                    remoteBundle.userId, remoteBundle.x25519PublicKeyBytes(), remoteBundle.ed25519PublicKeyBytes()
                )
                android.util.Log.i("LightTouchDiag", "Light Touch paired")
                // Saved here, not by the caller: the pairing is done even if this screen has been closed.
                val appContext = applicationContext
                com.example.vanish.VanishApp.scope.launch {
                    com.example.vanish.ContactStorage.savePairedContact(
                        appContext, pinned.bundle.userId, peerName, pinned.bundle.ed25519PublicKeyB64
                    )
                }
                pendingResultIntent = Intent().apply {
                    putExtra(EXTRA_PEER_ID, pinned.bundle.userId)
                    putExtra(EXTRA_PEER_NAME, peerName)
                    putExtra(EXTRA_PEER_ED25519, pinned.bundle.ed25519PublicKeyB64)
                    putExtra(EXTRA_SAFETY_NUMBER, pinned.safetyNumber)
                    putExtra(EXTRA_FOUR_EMOJIS, emojis)
                }
                runOnUiThread {
                    updateStatus("Added $peerName! $emojis")
                    finalizeSuccessIfReady()
                }
            } catch (e: Exception) {
                android.util.Log.e("LightTouchDiag", "LT bundle verify failed: ${e.message}")
                runOnUiThread { updateStatus("Verification failed: ${e.message}") }
            } finally {
                peerSecret.wipe()
                mySecret.wipe()
            }
        }
    }

    private fun abortActiveTransfer(reason: String?) {
        if (rxComplete && pendingResultIntent != null) {
            cancelOpticalLoops()
            finalizeSuccessIfReady()
            return
        }
        cancelOpticalLoops()
        state = SessionState.IDLE
        isTransferring = false
        rxComplete = false
        pendingResultIntent = null
        setActiveVisualMode(false)
        setEmitterLevel(0, selectedMode.maxLevel)
        setMaxBrightness(false)
        cameraController.unlockExposure()
        binding.btnStartPair.text = "Start Pair"
        binding.progressBar.progress = 0
        if (reason != null) {
            updateStatus(reason)
        }
    }

    private fun cancelOpticalLoops() {
        txActive = false
        resetRxAccumulator()
        rxWaitingForRisingEdge = false
        mainHandler.removeCallbacks(txRunnable)
        mainHandler.removeCallbacks(aeLockRunnable)
        mainHandler.removeCallbacks(startTransferAfterDarkHoldRunnable)
        mainHandler.removeCallbacks(testSweepRunnable)
    }

    private fun vibrateSuccess() {
        try {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Vibrator::class.java)
            }
            vibrator?.vibrate(
                VibrationEffect.createOneShot(SUCCESS_VIBRATION_MS, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------
    // LightTouchCameraController.Listener (called on camera thread)
    // ------------------------------------------------------------------
    override fun onLuminanceSample(greenLuminance: Float, yLuminance: Float, timestampNanos: Long) {
        val nowMs = SystemClock.uptimeMillis()
        mainHandler.post {
            if (isFinishing || isDestroyed) return@post

            if (lastFrameTimestampNs != 0L && timestampNanos > lastFrameTimestampNs) {
                val dtMs = ((timestampNanos - lastFrameTimestampNs) / 1_000_000L).coerceIn(16L, 60L)
                estimatedFrameIntervalMs = ((estimatedFrameIntervalMs * 3L) + dtMs) / 4L
            }
            lastFrameTimestampNs = timestampNanos

            if (greenLuminance < minSeenLum) minSeenLum = greenLuminance
            if (greenLuminance > maxSeenLum) maxSeenLum = greenLuminance

            if (nowMs - lastHudLumUpdateMs >= 80L) {
                lastHudLumUpdateMs = nowMs
                binding.tvLuminance.text = String.format(
                    Locale.US,
                    "G-Lum: %.2f | Min: %.2f | Max: %.2f",
                    greenLuminance,
                    minSeenLum,
                    maxSeenLum
                )
            }

            when (state) {
                SessionState.WAITING_FOR_DARK -> {
                    if (greenLuminance < ambientFloorLum) {
                        ambientFloorLum = greenLuminance
                    }
                    if (greenLuminance <= DARK_THRESHOLD) {
                        consecutiveDarkFrames++
                        if (consecutiveDarkFrames >= CONSECUTIVE_DARK_FRAMES_TO_START) {
                            startAeCalibrationFlash()
                        }
                    } else {
                        consecutiveDarkFrames = 0
                    }
                }
                SessionState.CALIBRATING_AE -> {
                    // Hold steady while AE converges on peak screen brightness.
                    Unit
                }
                SessionState.TRANSFERRING -> {
                    if (rxComplete) return@post
                    val activeDecoder = decoder ?: return@post
                    val symDurationNs = currentSymbolDurationMs() * 1_000_000L

                    if (rxWaitingForRisingEdge) {
                        val effectiveDarkCeiling = DARK_THRESHOLD.coerceAtLeast(ambientFloorLum + 0.06f)
                        val risingThreshold = (rxLastDarkLum + RISING_EDGE_DELTA)
                            .coerceAtLeast(DARK_THRESHOLD + 0.04f)
                            .coerceAtMost(0.65f)
                        if (greenLuminance <= effectiveDarkCeiling) {
                            rxLastDarkLum = greenLuminance
                            rxLastDarkTimestampNs = timestampNanos
                            if (greenLuminance < ambientFloorLum) {
                                ambientFloorLum = greenLuminance
                            }
                        } else if (greenLuminance >= risingThreshold) {
                            // Genuine rising edge detected (0 -> MAX): feed recorded dark baseline
                            // as preamble[0], then bucket camera frames by exact image.timestamp.
                            rxWaitingForRisingEdge = false
                            handleDecodeEvent(activeDecoder.onLuminanceSample(rxLastDarkLum))
                            if (!rxWaitingForRisingEdge && !rxComplete && state == SessionState.TRANSFERRING) {
                                rxStartNs = if (rxLastDarkTimestampNs in (timestampNanos - symDurationNs)..timestampNanos) {
                                    (rxLastDarkTimestampNs + timestampNanos) / 2L
                                } else {
                                    timestampNanos - (estimatedFrameIntervalMs * 500_000L)
                                }
                                rxCurrentBucket = 0
                                rxBucketSum = greenLuminance
                                rxBucketCount = 1
                                rxSamplingActive = true
                            }
                        }
                    } else if (rxSamplingActive) {
                        val elapsedNs = timestampNanos - rxStartNs
                        if (elapsedNs < 0L) return@post
                        val bucketIdx = (elapsedNs / symDurationNs).toInt()
                        if (bucketIdx == rxCurrentBucket) {
                            rxBucketSum += greenLuminance
                            rxBucketCount++
                        } else if (bucketIdx > rxCurrentBucket) {
                            val avgLum = if (rxBucketCount > 0) rxBucketSum / rxBucketCount else greenLuminance
                            val event = activeDecoder.onLuminanceSample(avgLum)
                            handleDecodeEvent(event)
                            if (rxSamplingActive && !rxComplete && state == SessionState.TRANSFERRING) {
                                if (bucketIdx > rxCurrentBucket + 1) {
                                    // Dropped >1 full symbol window — re-sync cleanly without shifting.
                                    onOpticalRestart("Dropped optical frame")
                                } else {
                                    rxCurrentBucket = bucketIdx
                                    rxBucketSum = greenLuminance
                                    rxBucketCount = 1
                                }
                            }
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    override fun onCameraReady(
        width: Int,
        height: Int,
        aeLockSupported: Boolean,
        awbLockSupported: Boolean
    ) {
        mainHandler.post {
            if (isFinishing || isDestroyed) return@post
            if (state == SessionState.IDLE) {
                val lockNote = when {
                    aeLockSupported && awbLockSupported -> "AE+AWB lock ready"
                    aeLockSupported -> "AE lock ready"
                    else -> "auto-exposure fallback"
                }
                updateStatus("Ready (${width}x${height}, $lockNote) — tap Test or Start Pair")
            }
        }
    }

    override fun onError(message: String) {
        mainHandler.post {
            if (isFinishing || isDestroyed) return@post
            if (isTransferring) {
                abortActiveTransfer("Camera error: $message")
            } else {
                updateStatus("Camera error: $message")
            }
        }
    }
}
