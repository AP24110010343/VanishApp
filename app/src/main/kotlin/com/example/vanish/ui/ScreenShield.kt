package com.example.vanish.ui

import android.app.Dialog
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.Window

/**
 * Keeps other apps out of what is on screen. Spy apps read chats with Android's accessibility service, or lay a
 * window of their own on top to steal taps. Screenshots are covered separately by FLAG_SECURE.
 */
object ScreenShield {

    /** For a window that already shows its content: reading the decor view earlier would break AppCompat's setup. */
    fun protect(window: Window) {
        hideOverlays(window)
        val root = window.decorView
        // Before Android 12 overlays can't be hidden, so taps that pass through one are dropped instead.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) root.filterTouchesWhenObscured = true
        // Everything inside inherits this. Real screen readers such as TalkBack keep working.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            root.setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
        }
    }

    /** Dialogs are windows of their own. Can be called before the dialog is shown. */
    fun protect(dialog: Dialog) {
        dialog.window?.let { hideOverlays(it) }
        Handler(Looper.getMainLooper()).post {
            if (dialog.isShowing) dialog.window?.let { protect(it) }
        }
    }

    /** Three short rows, easier to read out and compare. */
    fun inRows(safetyNumber: String): String =
        safetyNumber.split(" ").chunked(4).joinToString("\n") { it.joinToString("  ") }

    private fun hideOverlays(window: Window) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) window.setHideOverlayWindows(true)
    }
}
