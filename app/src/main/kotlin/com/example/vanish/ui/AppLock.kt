package com.example.vanish.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.fragment.app.FragmentActivity
import com.example.vanish.CustomizationStorage
import com.example.vanish.call.CallActivity
import com.example.vanish.engine.VanishEngine
import java.util.Collections
import java.util.WeakHashMap

/**
 * Enforces App Lock on every screen, however it was reached: launcher, Recents, a notification, or
 * Android restoring the app. The session starts locked and locks again after 30 s in the background
 * (see [VanishEngine.onAppForegrounded]).
 */
object AppLock : Application.ActivityLifecycleCallbacks {

    private val covered: MutableSet<Activity> = Collections.newSetFromMap(WeakHashMap())

    fun install(app: Application) = app.registerActivityLifecycleCallbacks(this)

    fun isLocked(context: Context): Boolean =
        CustomizationStorage.isBiometricLockEnabled(context) && VanishEngine.getInstance(context).isSessionLocked()

    override fun onActivityResumed(activity: Activity) {
        // Calls must be answerable without unlocking; the splash screen shows nothing private.
        if (activity !is FragmentActivity || activity is LockActivity ||
            activity is CallActivity || activity is SplashActivity
        ) return

        val content = activity.findViewById<View>(android.R.id.content)
        if (isLocked(activity)) {
            covered.add(activity)
            content?.visibility = View.INVISIBLE
            // A screen of its own, so it also covers any dialog that was left open.
            activity.startActivity(
                Intent(activity, LockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            )
        } else if (covered.remove(activity)) {
            content?.visibility = View.VISIBLE
        }
    }

    override fun onActivityDestroyed(activity: Activity) { covered.remove(activity) }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = ScreenShield.protect(activity.window)
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
