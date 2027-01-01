package com.example.vanish.ui

import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.example.vanish.R
import com.example.vanish.engine.VanishEngine

/** Opaque screen shown over the app while App Lock is engaged. */
class LockActivity : AppCompatActivity() {

    private var isPromptShowing = false
    private var askedOnce = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            addView(TextView(context).apply {
                text = "Vanish"
                textSize = 42f
                setTextColor(Color.WHITE)
            })
            addView(TextView(context).apply {
                text = "Unlock"
                textSize = 15f
                gravity = Gravity.CENTER
                minHeight = dp(44)
                setPadding(dp(28), dp(10), dp(28), dp(10))
                setTextColor(Color.WHITE)
                setBackgroundResource(R.drawable.bg_button_ios_blue)
                setOnClickListener { unlock() }
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(32) })
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { moveTaskToBack(true) }
        })
    }

    override fun onResume() {
        super.onResume()
        if (!AppLock.isLocked(this)) return close()
        // Before Android 11 the PIN screen is a separate screen. Asking again on every return would trap the user in it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || !askedOnce) unlock()
    }

    override fun onStop() {
        super.onStop()
        isPromptShowing = false
    }

    private fun unlock() {
        if (isPromptShowing) return
        if (!DeviceAuth.isAvailable(this)) {
            DeviceAuth.showSetupHint(this)
            return
        }
        isPromptShowing = true
        askedOnce = true
        DeviceAuth.prompt(
            activity = this,
            title = "Unlock Vanish",
            subtitle = "Your chats are locked",
            onError = { isPromptShowing = false } // stay here; the Unlock button tries again
        ) {
            isPromptShowing = false
            VanishEngine.getInstance(this).unlockSession()
            close()
        }
    }

    @Suppress("DEPRECATION")
    private fun close() {
        finish()
        overridePendingTransition(0, 0)
    }
}
