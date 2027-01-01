/* 
 * FINAL AUDIT REVISION: SplashActivity.kt
 */
package com.example.vanish.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.example.vanish.AppDatabase
import com.example.vanish.CustomizationStorage
import com.example.vanish.MainActivity
import com.example.vanish.call.CallActivity
import com.example.vanish.call.CallManager
import com.example.vanish.R
import com.example.vanish.databinding.ActivitySplashBinding
import kotlinx.coroutines.launch

class SplashActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySplashBinding

    // App Lock itself is enforced by AppLock on every screen, not here.
    private val batteryLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { navigateToMain() }

    // Permissions asked on first start
    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        // Proceed to battery check after permissions are handled
        checkBatteryOptimizations()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_Vanish_Opening)
        super.onCreate(savedInstanceState)
        
        if (CustomizationStorage.isStealthModeEnabled(this)) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        }

        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivitySplashBinding.inflate(layoutInflater)
        setContentView(binding.root)

        lifecycleScope.launch {
            // Warm up the database (SQLCipher KDF) in background
            launch {
                try {
                    AppDatabase.getDatabase(applicationContext)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            handleStartupPermissions()
        }
    }

    /**
     * Professional Permission Check.
     * Enforces Android 13+ Notification requirements.
     */
    private fun handleStartupPermissions() {
        val permissionsToRequest = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (permissionsToRequest.isNotEmpty()) {
            requestPermissionLauncher.launch(permissionsToRequest.toTypedArray())
        } else {
            checkBatteryOptimizations()
        }
    }

    /**
     * INDUSTRY STANDARD: Request battery optimization exclusion.
     * This prevents the "OplusHansManager" and other OS savers from killing the Socket Sync engine.
     */
    private fun checkBatteryOptimizations() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName) || CustomizationStorage.wasBatteryPromptShown(this)) {
            navigateToMain()
            return
        }
        CustomizationStorage.markBatteryPromptShown(this) // ask once, not on every launch
        try {
            batteryLauncher.launch(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            navigateToMain()
        }
    }

    private fun navigateToMain() {
        // Opening the main screen fresh would close the call screen and hang up.
        if (CallManager.isCallActive()) {
            startActivity(CallActivity.returnIntent(this))
            finish()
            return
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        startActivity(intent)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, android.R.anim.fade_in, android.R.anim.fade_out)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        }
        finish()
    }
}
