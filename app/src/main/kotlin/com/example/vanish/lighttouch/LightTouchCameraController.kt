package com.example.vanish.lighttouch

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.core.content.ContextCompat
import java.util.concurrent.Executor
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Camera2 front-camera luminance sensor for Light Touch optical pairing.
 *
 * - Captures low-resolution YUV_420_888 frames on a dedicated HandlerThread.
 * - Computes average normalized luminance (0f..1f) and green-weighted luminance proxy
 *   over the center 40% x 40% ROI with exact rowStride/pixelStride handling and zero
 *   per-frame heap allocations.
 * - Supports safe exposure & white-balance locking across budget and flagship devices.
 */
class LightTouchCameraController(
    context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onLuminanceSample(greenLuminance: Float, yLuminance: Float, timestampNanos: Long)
        fun onCameraReady(width: Int, height: Int, aeLockSupported: Boolean, awbLockSupported: Boolean)
        fun onError(message: String)
    }

    companion object {
        private const val TAG = "LightTouchCamera"
        private const val TARGET_FPS = 30
        private const val MIN_SHORT_SIDE = 120
        private const val MIN_LONG_SIDE = 160
        private const val MAX_SAMPLE_AXIS = 64
        private const val IMAGE_READER_MAX_IMAGES = 3
        private const val THREAD_JOIN_TIMEOUT_MS = 250L
        private const val AE_LOG_INTERVAL_MS = 1000L
    }

    private val appContext = context.applicationContext
    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val stateLock = Any()

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    @Volatile
    private var isRunning = false

    @Volatile
    private var isExposureLocked = false

    @Volatile
    private var aeLockSupported = false

    @Volatile
    private var aeOnSupported = false

    @Volatile
    private var awbLockSupported = false

    @Volatile
    private var awbOffSupported = false

    @Volatile
    private var manualSensorSupported = false

    @Volatile
    private var manualExposureNs: Long = 12_000_000L

    @Volatile
    private var manualIso: Int = 250

    @Volatile
    private var lastAeState: Int? = null

    @Volatile
    private var lastExposureTimeNs: Long? = null

    @Volatile
    private var lastIso: Int? = null

    @Volatile
    private var lastAeLogMs: Long = 0L

    @Volatile
    private var aeTargetFpsRange: Range<Int>? = null

    @Volatile
    private var selectedSize: Size = Size(320, 240)

    @Volatile
    private var latestGreenLuminance = 0f

    @Volatile
    private var latestYLuminance = 0f

    fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun getCurrentGreenLuminance(): Float = latestGreenLuminance

    fun getCurrentYLuminance(): Float = latestYLuminance

    fun isRunning(): Boolean = isRunning

    fun isExposureLocked(): Boolean = isExposureLocked

    fun isAeConverged(): Boolean {
        val state = lastAeState ?: return false
        return state == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
            state == CaptureResult.CONTROL_AE_STATE_LOCKED
    }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (!hasCameraPermission()) {
            listener.onError("Camera permission required")
            return false
        }

        synchronized(stateLock) {
            if (isRunning) return true

            val frontCameraId = findFrontCameraId()
            if (frontCameraId == null) {
                listener.onError("No front-facing camera found")
                return false
            }

            try {
                readCameraCapabilities(frontCameraId)
            } catch (e: Exception) {
                Log.w(TAG, "Failed reading camera capabilities", e)
                listener.onError("Unable to inspect front camera")
                return false
            }

            val thread = HandlerThread("LightTouchCameraThread").apply { start() }
            val handler = Handler(thread.looper)
            backgroundThread = thread
            backgroundHandler = handler

            val reader = ImageReader.newInstance(
                selectedSize.width,
                selectedSize.height,
                ImageFormat.YUV_420_888,
                IMAGE_READER_MAX_IMAGES
            )
            reader.setOnImageAvailableListener({ imgReader ->
                processLatestImage(imgReader)
            }, handler)
            imageReader = reader

            isRunning = true
            isExposureLocked = false

            try {
                cameraManager.openCamera(frontCameraId, stateCallback, handler)
            } catch (e: Exception) {
                Log.e(TAG, "openCamera failed", e)
                stopLocked()
                listener.onError("Failed to open front camera")
                return false
            }
            return true
        }
    }

    fun stop() {
        val threadToJoin: HandlerThread?
        synchronized(stateLock) {
            threadToJoin = stopLocked()
        }
        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            try {
                threadToJoin.join(THREAD_JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun stopLocked(): HandlerThread? {
        isRunning = false
        isExposureLocked = false

        val session = captureSession
        captureSession = null
        val device = cameraDevice
        cameraDevice = null
        val reader = imageReader
        imageReader = null
        val thread = backgroundThread
        backgroundThread = null
        backgroundHandler = null

        try {
            session?.stopRepeating()
        } catch (_: Exception) {
        }
        try {
            session?.close()
        } catch (_: Exception) {
        }
        try {
            device?.close()
        } catch (_: Exception) {
        }
        try {
            reader?.setOnImageAvailableListener(null, null)
            reader?.close()
        } catch (_: Exception) {
        }
        thread?.quitSafely()
        return thread
    }

    fun lockExposure() {
        synchronized(stateLock) {
            if (!isRunning || isExposureLocked) return
            isExposureLocked = true
            Log.d(
                TAG,
                "Locking AE (aeLockSupported=$aeLockSupported, state=$lastAeState, expNs=$lastExposureTimeNs, iso=$lastIso)"
            )
            updateRepeatingRequestLocked(lockAe = true)
        }
    }

    fun unlockExposure() {
        synchronized(stateLock) {
            if (!isRunning || !isExposureLocked) return
            isExposureLocked = false
            updateRepeatingRequestLocked(lockAe = false)
        }
    }

    private val stateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            synchronized(stateLock) {
                if (!isRunning) {
                    try {
                        camera.close()
                    } catch (_: Exception) {
                    }
                    return
                }
                cameraDevice = camera
                createCaptureSessionLocked(camera)
            }
        }

        override fun onDisconnected(camera: CameraDevice) {
            synchronized(stateLock) {
                // Failing before onOpened leaves cameraDevice null; reset anyway so Start Pair can retry.
                if (cameraDevice == null || cameraDevice === camera) stopLocked()
                try {
                    camera.close()
                } catch (_: Exception) {
                }
            }
            listener.onError("Front camera disconnected")
        }

        override fun onError(camera: CameraDevice, error: Int) {
            synchronized(stateLock) {
                // Failing before onOpened leaves cameraDevice null; reset anyway so Start Pair can retry.
                if (cameraDevice == null || cameraDevice === camera) stopLocked()
                try {
                    camera.close()
                } catch (_: Exception) {
                }
            }
            listener.onError("Front camera error ($error)")
        }
    }

    @Suppress("DEPRECATION")
    private fun createCaptureSessionLocked(camera: CameraDevice) {
        val surface = imageReader?.surface ?: return
        val handler = backgroundHandler ?: return

        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                val readySize: Size
                val aeSupport: Boolean
                val awbSupport: Boolean
                synchronized(stateLock) {
                    if (!isRunning || cameraDevice !== camera) {
                        try {
                            session.close()
                        } catch (_: Exception) {
                        }
                        return
                    }
                    captureSession = session
                    updateRepeatingRequestLocked(lockAe = isExposureLocked)
                    readySize = selectedSize
                    aeSupport = aeLockSupported
                    awbSupport = awbLockSupported || awbOffSupported
                }
                listener.onCameraReady(readySize.width, readySize.height, aeSupport, awbSupport)
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                try {
                    session.close()
                } catch (_: Exception) {
                }
                listener.onError("Failed to configure camera session")
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val executor = Executor { command -> handler.post(command) }
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(surface)),
                    executor,
                    callback
                )
                camera.createCaptureSession(config)
            } else {
                camera.createCaptureSession(listOf(surface), callback, handler)
            }
        } catch (e: Exception) {
            Log.e(TAG, "createCaptureSession failed", e)
            stopLocked()
            listener.onError("Unable to start camera stream")
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
            val expTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            lastAeState = aeState
            lastExposureTimeNs = expTimeNs
            lastIso = iso

            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastAeLogMs >= AE_LOG_INTERVAL_MS) {
                lastAeLogMs = nowMs
                Log.d(
                    TAG,
                    "AE state=$aeState locked=$isExposureLocked expNs=$expTimeNs iso=$iso"
                )
            }
        }
    }

    private fun updateRepeatingRequestLocked(lockAe: Boolean) {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = imageReader?.surface ?: return
        val handler = backgroundHandler ?: return

        val builder = try {
            device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        } catch (_: Exception) {
            try {
                device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            } catch (e: Exception) {
                Log.e(TAG, "createCaptureRequest failed", e)
                return
            }
        }

        builder.addTarget(surface)
        if (manualSensorSupported) {
            // Turn off AE + MediaTek FlickerAlgo completely: fixed exposure/ISO/30fps acts like a photodiode!
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            try {
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, manualExposureNs)
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, manualIso)
                builder.set(CaptureRequest.SENSOR_FRAME_DURATION, 33_333_333L)
            } catch (_: Exception) {
            }
            Log.i(TAG, "MANUAL_SENSOR active: exp=${manualExposureNs}ns iso=$manualIso fps=30")
        } else {
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            if (aeOnSupported) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            // Attempt fixed/30fps range so OLED PWM averages evenly across exposures.
            aeTargetFpsRange?.let { fpsRange ->
                try {
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                } catch (_: Exception) {
                }
            }
            if (aeLockSupported) {
                try {
                    builder.set(CaptureRequest.CONTROL_AE_LOCK, lockAe)
                } catch (_: Exception) {
                }
            }
        }

        // Prevent AWB shifts from distorting pure green brightness readings.
        if (awbLockSupported) {
            try {
                builder.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            } catch (_: Exception) {
            }
        } else if (awbOffSupported) {
            try {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            } catch (_: Exception) {
            }
        }

        try {
            session.setRepeatingRequest(builder.build(), captureCallback, handler)
        } catch (e: CameraAccessException) {
            Log.w(TAG, "Repeating request failed with full controls; retrying minimal request", e)
            retryMinimalRepeatingRequestLocked(device, session, surface, handler)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "CaptureSession closed during repeating request", e)
        }
    }

    private fun retryMinimalRepeatingRequestLocked(
        device: CameraDevice,
        session: CameraCaptureSession,
        surface: android.view.Surface,
        handler: Handler
    ) {
        try {
            val fallback = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            fallback.addTarget(surface)
            fallback.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            session.setRepeatingRequest(fallback.build(), null, handler)
        } catch (e: Exception) {
            Log.e(TAG, "Minimal repeating request failed", e)
            listener.onError("Camera stream rejected by device")
        }
    }

    private fun findFrontCameraId(): String? {
        return try {
            for (id in cameraManager.cameraIdList) {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    return id
                }
            }
            null
        } catch (e: Exception) {
            Log.e(TAG, "Failed listing cameras", e)
            null
        }
    }

    private fun readCameraCapabilities(cameraId: String) {
        val chars = cameraManager.getCameraCharacteristics(cameraId)
        aeLockSupported = chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
        val aeModes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)
        aeOnSupported = aeModes?.contains(CameraCharacteristics.CONTROL_AE_MODE_ON) == true
        awbLockSupported = chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true

        val awbModes = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
        awbOffSupported = awbModes?.contains(CameraCharacteristics.CONTROL_AWB_MODE_OFF) == true

        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        manualSensorSupported = caps?.contains(
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
        ) == true && aeModes?.contains(CameraCharacteristics.CONTROL_AE_MODE_OFF) == true
        if (manualSensorSupported) {
            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            manualExposureNs = if (expRange != null) {
                12_000_000L.coerceIn(expRange.lower, expRange.upper)
            } else 12_000_000L
            manualIso = if (isoRange != null) {
                250.coerceIn(isoRange.lower, isoRange.upper)
            } else 250
        }

        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        aeTargetFpsRange = chooseTargetFpsRange(fpsRanges)

        val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = streamMap?.getOutputSizes(ImageFormat.YUV_420_888)
        selectedSize = chooseLowResSize(sizes)
    }

    private fun chooseTargetFpsRange(ranges: Array<Range<Int>>?): Range<Int>? {
        if (ranges.isNullOrEmpty()) return null
        // 1. Exact fixed 30fps is ideal for OLED PWM averaging.
        ranges.firstOrNull { it.lower == TARGET_FPS && it.upper == TARGET_FPS }?.let { return it }
        // 2. Any range supporting 30fps with the highest minimum FPS.
        val containing30 = ranges.filter { it.lower <= TARGET_FPS && it.upper >= TARGET_FPS }
        if (containing30.isNotEmpty()) {
            return containing30.maxWithOrNull(compareBy<Range<Int>> { it.lower }.thenBy { -it.upper })
        }
        // 3. Fallback to highest upper bound available.
        return ranges.maxWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
    }

    private fun chooseLowResSize(sizes: Array<Size>?): Size {
        if (sizes.isNullOrEmpty()) return Size(320, 240)
        val eligible = sizes.filter {
            min(it.width, it.height) >= MIN_SHORT_SIDE && max(it.width, it.height) >= MIN_LONG_SIDE
        }
        val pool = if (eligible.isNotEmpty()) eligible else sizes.toList()
        return pool.minByOrNull { it.width.toLong() * it.height.toLong() } ?: Size(320, 240)
    }

    private fun processLatestImage(reader: ImageReader) {
        val image: Image = try {
            reader.acquireLatestImage() ?: return
        } catch (_: IllegalStateException) {
            return
        }

        try {
            val planes = image.planes
            if (planes.isEmpty()) return

            val width = image.width
            val height = image.height
            if (width <= 0 || height <= 0) return

            // Center 60% x 60% ROI for tolerance against slight head-to-tail misalignment.
            val startX = ((width * 2) / 10).coerceIn(0, width - 1)
            val endX = ((width * 8) / 10).coerceIn(startX + 1, width)
            val startY = ((height * 2) / 10).coerceIn(0, height - 1)
            val endY = ((height * 8) / 10).coerceIn(startY + 1, height)

            val stepX = max(1, (endX - startX) / MAX_SAMPLE_AXIS)
            val stepY = max(1, (endY - startY) / MAX_SAMPLE_AXIS)

            val yPlane = planes[0]
            val yBuffer = yPlane.buffer
            val yRowStride = yPlane.rowStride
            val yPixelStride = yPlane.pixelStride
            val yLimit = yBuffer.limit()

            val hasChroma = planes.size >= 3
            val uBuffer = if (hasChroma) planes[1].buffer else null
            val vBuffer = if (hasChroma) planes[2].buffer else null
            val uRowStride = if (hasChroma) planes[1].rowStride else 0
            val uPixelStride = if (hasChroma) planes[1].pixelStride else 0
            val vRowStride = if (hasChroma) planes[2].rowStride else 0
            val vPixelStride = if (hasChroma) planes[2].pixelStride else 0
            val uLimit = uBuffer?.limit() ?: 0
            val vLimit = vBuffer?.limit() ?: 0

            var ySum = 0.0
            var gSum = 0.0
            var count = 0

            var row = startY
            while (row < endY) {
                val yRowOffset = row * yRowStride
                val uvRow = row ushr 1
                val uRowOffset = uvRow * uRowStride
                val vRowOffset = uvRow * vRowStride

                var col = startX
                while (col < endX) {
                    val yIndex = yRowOffset + col * yPixelStride
                    if (yIndex in 0 until yLimit) {
                        val yRaw = (yBuffer.get(yIndex).toInt() and 0xFF).toFloat()
                        // Map limited-range YUV (Y=16..235) cleanly to [0f, 1f].
                        // Full-range black values (y=0..15) clamp safely to 0f.
                        val yNorm = ((yRaw - 16f) / 219f).coerceIn(0f, 1f)
                        val yVal = yNorm * 255f
                        val gVal = if (hasChroma && uBuffer != null && vBuffer != null) {
                            val uvCol = col ushr 1
                            val uIndex = uRowOffset + uvCol * uPixelStride
                            val vIndex = vRowOffset + uvCol * vPixelStride
                            if (uIndex in 0 until uLimit && vIndex in 0 until vLimit) {
                                val uVal = (uBuffer.get(uIndex).toInt() and 0xFF).toFloat() - 128f
                                val vVal = (vBuffer.get(vIndex).toInt() and 0xFF).toFloat() - 128f
                                (yVal - 0.344136f * uVal - 0.714136f * vVal).coerceIn(0f, 255f)
                            } else {
                                yVal
                            }
                        } else {
                            yVal
                        }
                        ySum += yNorm
                        gSum += (gVal / 255.0)
                        count++
                    }
                    col += stepX
                }
                row += stepY
            }

            if (count > 0) {
                val yLum = (ySum / count).toFloat().coerceIn(0f, 1f)
                val gLum = (gSum / count).toFloat().coerceIn(0f, 1f)
                latestYLuminance = yLum
                latestGreenLuminance = gLum
                if (isRunning) {
                    listener.onLuminanceSample(gLum, yLum, image.timestamp)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Frame luminance processing error", e)
        } finally {
            try {
                image.close()
            } catch (_: Exception) {
            }
        }
    }
}
