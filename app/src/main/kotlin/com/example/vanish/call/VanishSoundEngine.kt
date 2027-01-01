package com.example.vanish.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.example.vanish.CustomizationStorage
import com.example.vanish.R

/**
 * Manages Vanish's custom Nothing-style audio cues and tactile Glyph-style vibration patterns.
 * All playback and vibration calls fail silently on OEM ROM quirks so calling never crashes.
 */
object VanishSoundEngine {

    private const val TAG = "Vanish_Sound"
    private const val PREVIEW_AUTO_STOP_MS = 4_000L

    // Rhythmic Glyph-inspired incoming call vibration pattern (ms)
    private val GLYPH_RING_PATTERN = longArrayOf(0, 60, 80, 40, 260, 90, 420)

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var loopingPlayer: MediaPlayer? = null
    private var activeVibrator: Vibrator? = null
    private var autoStopRunnable: Runnable? = null

    fun startIncomingRingtone(context: Context) {
        val safeCtx = context.applicationContext
        if (!CustomizationStorage.isCustomSoundsEnabled(safeCtx)) {
            return
        }

        stopLooping()

        val audioManager = try {
            safeCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        } catch (_: Exception) {
            null
        }
        val ringerMode = audioManager?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL

        when (ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> {
                // Respect system silent mode completely
                return
            }
            AudioManager.RINGER_MODE_VIBRATE -> {
                startLoopingVibration(safeCtx, GLYPH_RING_PATTERN)
            }
            else -> {
                startLoopingVibration(safeCtx, GLYPH_RING_PATTERN)
                startLoopingSound(
                    context = safeCtx,
                    soundResId = R.raw.vanish_ringtone,
                    usage = AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
                    contentType = AudioAttributes.CONTENT_TYPE_SONIFICATION
                )
            }
        }
    }

    fun startOutgoingDialTone(context: Context) {
        val safeCtx = context.applicationContext
        if (!CustomizationStorage.isCustomSoundsEnabled(safeCtx)) {
            return
        }

        stopLooping()
        startLoopingSound(
            context = safeCtx,
            soundResId = R.raw.vanish_call_dial,
            usage = AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING,
            contentType = AudioAttributes.CONTENT_TYPE_SONIFICATION
        )
    }

    fun stopLooping() {
        val playerToRelease: MediaPlayer?
        val vibratorToCancel: Vibrator?
        val runnableToCancel: Runnable?

        synchronized(lock) {
            playerToRelease = loopingPlayer
            loopingPlayer = null
            vibratorToCancel = activeVibrator
            activeVibrator = null
            runnableToCancel = autoStopRunnable
            autoStopRunnable = null
        }

        runnableToCancel?.let { mainHandler.removeCallbacks(it) }

        try {
            playerToRelease?.let { mp ->
                if (mp.isPlaying) {
                    mp.stop()
                }
                mp.release()
            }
        } catch (_: Exception) {
        }

        try {
            vibratorToCancel?.cancel()
        } catch (_: Exception) {
        }
    }

    fun playMessagePop(context: Context) {
        val safeCtx = context.applicationContext
        if (!CustomizationStorage.isCustomSoundsEnabled(safeCtx)) {
            return
        }
        playOneShot(
            context = safeCtx,
            soundResId = R.raw.vanish_msg_pop,
            usage = AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT,
            contentType = AudioAttributes.CONTENT_TYPE_SONIFICATION
        )
    }

    fun playCallConnected(context: Context) {
        val safeCtx = context.applicationContext
        if (!CustomizationStorage.isCustomSoundsEnabled(safeCtx)) {
            return
        }
        playCrispHapticTap(safeCtx)
        playOneShot(
            context = safeCtx,
            soundResId = R.raw.vanish_call_connect,
            usage = AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING,
            contentType = AudioAttributes.CONTENT_TYPE_SONIFICATION
        )
    }

    fun playCallEnded(context: Context) {
        val safeCtx = context.applicationContext
        if (!CustomizationStorage.isCustomSoundsEnabled(safeCtx)) {
            return
        }
        playOneShot(
            context = safeCtx,
            soundResId = R.raw.vanish_call_end,
            usage = AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING,
            contentType = AudioAttributes.CONTENT_TYPE_SONIFICATION
        )
    }

    fun previewSound(context: Context, soundResId: Int) {
        val safeCtx = context.applicationContext
        stopLooping()

        if (soundResId == R.raw.vanish_ringtone) {
            startLoopingSound(
                context = safeCtx,
                soundResId = soundResId,
                usage = AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
                contentType = AudioAttributes.CONTENT_TYPE_SONIFICATION
            )
            val stopTask = Runnable { stopLooping() }
            synchronized(lock) {
                autoStopRunnable = stopTask
            }
            mainHandler.postDelayed(stopTask, PREVIEW_AUTO_STOP_MS)
        } else {
            val usage = when (soundResId) {
                R.raw.vanish_msg_pop -> AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT
                else -> AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
            }
            playOneShot(
                context = safeCtx,
                soundResId = soundResId,
                usage = usage,
                contentType = AudioAttributes.CONTENT_TYPE_SONIFICATION
            )
        }
    }

    private fun startLoopingSound(
        context: Context,
        soundResId: Int,
        usage: Int,
        contentType: Int
    ) {
        val player = createConfiguredPlayer(context, soundResId, usage, contentType, looping = true)
            ?: return
        val previous: MediaPlayer?
        synchronized(lock) {
            previous = loopingPlayer
            loopingPlayer = player
        }
        try {
            previous?.let { mp ->
                if (mp.isPlaying) {
                    mp.stop()
                }
                mp.release()
            }
        } catch (_: Exception) {
        }
        try {
            player.start()
        } catch (e: Exception) {
            Log.w(TAG, "Unable to start looping sound: ${e.javaClass.simpleName}")
            stopLooping()
        }
    }

    private fun playOneShot(
        context: Context,
        soundResId: Int,
        usage: Int,
        contentType: Int
    ) {
        val player = createConfiguredPlayer(context, soundResId, usage, contentType, looping = false)
            ?: return
        try {
            player.setOnCompletionListener { mp ->
                try {
                    mp.release()
                } catch (_: Exception) {
                }
            }
            player.setOnErrorListener { mp, _, _ ->
                try {
                    mp.release()
                } catch (_: Exception) {
                }
                true
            }
            player.start()
        } catch (e: Exception) {
            Log.w(TAG, "Unable to play one-shot sound: ${e.javaClass.simpleName}")
            try {
                player.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun createConfiguredPlayer(
        context: Context,
        soundResId: Int,
        usage: Int,
        contentType: Int,
        looping: Boolean
    ): MediaPlayer? {
        var player: MediaPlayer? = null
        return try {
            val afd = context.resources.openRawResourceFd(soundResId) ?: return null
            player = MediaPlayer()
            val attrs = AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(contentType)
                .build()
            player.setAudioAttributes(attrs)
            afd.use { fd ->
                player.setDataSource(fd.fileDescriptor, fd.startOffset, fd.length)
            }
            player.isLooping = looping
            player.prepare()
            player
        } catch (e: Exception) {
            Log.w(TAG, "Failed to prepare raw sound resource: ${e.javaClass.simpleName}")
            try {
                player?.release()
            } catch (_: Exception) {
            }
            null
        }
    }

    private fun getVibrator(context: Context): Vibrator? {
        return try {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                manager?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vib?.hasVibrator() == true) vib else null
        } catch (_: Exception) {
            null
        }
    }

    private fun startLoopingVibration(context: Context, pattern: LongArray) {
        val vibrator = getVibrator(context) ?: return
        synchronized(lock) {
            activeVibrator = vibrator
        }
        try {
            val effect = VibrationEffect.createWaveform(pattern, 0)
            vibrator.vibrate(effect)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to start Glyph ring vibration: ${e.javaClass.simpleName}")
        }
    }

    private fun playCrispHapticTap(context: Context) {
        val vibrator = getVibrator(context) ?: return
        try {
            val effect = VibrationEffect.createOneShot(35L, VibrationEffect.DEFAULT_AMPLITUDE)
            vibrator.vibrate(effect)
        } catch (_: Exception) {
        }
    }
}
