package com.example.vanish

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.IBinder

class IconTogglerService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        // This runs ONLY when the user swipes the app away from Recents
        val prefs = getSharedPreferences("vanish_prefs", Context.MODE_PRIVATE)
        val currentVisible = prefs.getBoolean("dot_visible", true)
        
        // Flip the state for the NEXT time the app is seen on Home Screen
        val nextState = !currentVisible
        prefs.edit().putBoolean("dot_visible", nextState).apply()

        updateLauncherIcon(nextState)
        
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    private fun updateLauncherIcon(dotVisible: Boolean) {
        val packageManager = packageManager
        val alias1 = ComponentName(this, "com.example.vanish.ui.SplashActivityAlias1")
        val alias2 = ComponentName(this, "com.example.vanish.ui.SplashActivityAlias2")

        if (dotVisible) {
            packageManager.setComponentEnabledSetting(alias2, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            packageManager.setComponentEnabledSetting(alias1, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        } else {
            packageManager.setComponentEnabledSetting(alias1, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            packageManager.setComponentEnabledSetting(alias2, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        }
    }
}
