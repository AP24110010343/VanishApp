package com.example.vanish

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.example.vanish.engine.VanishEngine
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.security.KeyStore
import kotlin.coroutines.resume

/**
 * The Primary Application Class: VanishApp.
 * Manages security lifecycle, hardware key initialization, and forensic wipes.
 */
class VanishApp : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        com.example.vanish.ui.AppLock.install(this)
        
        // 1. Initialize Hardware Crypto Engine
        // Off the main thread: creating the keys the first time takes a noticeable moment.
        scope.launch {
            try {
                CryptoManager.initialize()
            } catch (e: Exception) {
                Log.e("VanishApp", "Key setup failed: ${e.javaClass.simpleName}")
            }
        }

        // 2. All themes are dark
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)

        // 3. Observe app foreground/background transitions for VanishEngine
        setupLifecycleObserver()
    }

    private fun setupLifecycleObserver() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                VanishEngine.getInstance(this@VanishApp).onAppForegrounded()
                SocketHandler.returnToPrimaryRelay(this@VanishApp)
                if (!SocketHandler.isBusy()) SocketHandler.reconnectNow(this@VanishApp)
                try {
                    val serviceIntent = android.content.Intent(this@VanishApp, SocketService::class.java)
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        startForegroundService(serviceIntent)
                    } else {
                        startService(serviceIntent)
                    }
                } catch (_: RuntimeException) {
                    // Android 12+ background start restriction; MainActivity/FCMService handles wake
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                VanishEngine.getInstance(this@VanishApp).onAppBackgrounded()
                stopConnectionIfIdle()
            }
        })
    }

    /**
     * In Wake Mode (Ghost Mode OFF), stop the background service completely and let Google FCM
     * wake the app only when a real message or call arrives.
     */
    private fun stopConnectionIfIdle(attempt: Int = 0) {
        if (Outbox.isSending && attempt < 6) {
            // Pressing Home right after Send must not cut the message off.
            Handler(Looper.getMainLooper()).postDelayed({
                if (!isInForeground()) stopConnectionIfIdle(attempt + 1)
            }, 5_000L)
            return
        }
        if (!CustomizationStorage.isGhostModeEnabled(this) &&
            !com.example.vanish.call.CallManager.isCallActive() &&
            !com.example.vanish.call.CallManager.hasWaitingCall()
        ) {
            try {
                stopService(android.content.Intent(this, SocketService::class.java))
            } catch (_: Exception) { }
            SocketHandler.disconnect()
        }
    }

    companion object {
        @SuppressLint("StaticFieldLeak")
        private var instance: VanishApp? = null

        /** For work that must finish even if the screen that started it is closed: sending, pairing, saving. */
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** After a call: give up the microphone/camera, and disconnect if the call was all that kept us online. */
        fun onCallScreenClosed() {
            val app = instance ?: return
            // Short delay so the final "call ended" message still reaches the other person.
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (isInForeground()) {
                    SocketService.refreshForegroundState(app)
                } else if (CustomizationStorage.isGhostModeEnabled(app)) {
                    SocketService.refreshForegroundState(app)
                } else {
                    app.stopConnectionIfIdle()
                }
            }, 3_000L)
        }

        fun getContext(): Context {
            return instance?.applicationContext 
                ?: throw IllegalStateException("VanishApp not initialized")
        }

        fun isInForeground(): Boolean =
            ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)

        /**
         * Erases everything this app ever stored: keys, identity, chats, settings, caches. The next start is a
         * fresh install with a new identity. Does not return.
         */
        suspend fun wipeEverything(context: Context) {
            val app = context.applicationContext
            SocketHandler.forgetPushToken()
            // Keys first: without them everything else is unreadable, even if the phone dies right now.
            runCatching { VanishEngine.getInstance(app).panicWipe() }
            runCatching { AppDatabase.closeInstance() }
            withTimeoutOrNull(1_500L) {
                suspendCancellableCoroutine<Unit> { cont ->
                    runCatching {
                        FirebaseMessaging.getInstance().deleteToken().addOnCompleteListener {
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }.onFailure { if (cont.isActive) cont.resume(Unit) }
                }
            }
            SocketHandler.disconnect()
            runCatching { app.stopService(android.content.Intent(app, SocketService::class.java)) }

            // Android deletes all of the app's data, including its hardware keys, and ends the process.
            val cleared = runCatching {
                app.getSystemService(ActivityManager::class.java).clearApplicationUserData()
            }.getOrDefault(false)
            if (cleared) delay(3_000L)

            // Only reached if Android refused.
            app.dataDir.listFiles()?.filter { it.name != "lib" }?.forEach { it.deleteRecursively() }
            runCatching {
                val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                keyStore.aliases().toList().forEach { keyStore.deleteEntry(it) }
            }
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }
}
