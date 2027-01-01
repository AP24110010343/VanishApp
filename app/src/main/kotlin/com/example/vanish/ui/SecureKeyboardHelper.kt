package com.example.vanish.ui

import androidx.appcompat.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import com.example.vanish.CustomizationStorage

/**
 * Reusable helper to bind [EditText] fields (in activities or dialogs) exclusively
 * to [VanishSecureKeyboardView], ensuring the system IME (Gboard, etc.) never opens.
 */
object SecureKeyboardHelper {

    fun hideSystemIme(context: Context, anchor: View?) {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val token = anchor?.windowToken ?: return
        imm.hideSoftInputFromWindow(token, 0)
    }

    fun bindInputs(
        keyboard: VanishSecureKeyboardView,
        context: Context,
        vararg inputs: EditText
    ) {
        for (input in inputs) {
            input.showSoftInputOnFocus = false
            input.setOnClickListener {
                keyboard.attachTo(input)
                hideSystemIme(context, input)
                keyboard.show()
            }
            input.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    keyboard.attachTo(input)
                    hideSystemIme(context, input)
                    keyboard.show()
                }
            }
        }
    }

    /** Keeps a dialog's card off the screen edges while its keyboard spans the full width. */
    fun insetDialogContent(context: Context, params: LinearLayout.LayoutParams) {
        val margin = (16 * context.resources.displayMetrics.density).toInt()
        params.setMargins(margin, 0, margin, margin)
    }

    /** Dialogs are separate windows: the protection of the screen behind doesn't cover them. */
    fun <T : Dialog> applyScreenshotBlock(dialog: T): T {
        ScreenShield.protect(dialog)
        if (CustomizationStorage.isStealthModeEnabled(dialog.context)) {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        return dialog
    }

    /**
     * Shows a dialog that contains a [VanishSecureKeyboardView] docked to the bottom at full screen
     * width, so the keys are as large as in chat. Build the dialog with zero start/end background insets.
     */
    fun show(builder: AlertDialog.Builder) = applyScreenshotBlock(builder.create()).show()

    fun showDocked(dialog: Dialog) {
        applyScreenshotBlock(dialog)
        dialog.show()
        dialog.window?.apply {
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    fun createDialogRootWithKeyboard(
        context: Context,
        contentView: View,
        vararg inputs: EditText
    ): Pair<LinearLayout, VanishSecureKeyboardView> {
        val keyboard = VanishSecureKeyboardView(context).apply {
            visibility = View.GONE
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(
                contentView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { insetDialogContent(context, this) }
            )
            addView(
                keyboard,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        bindInputs(keyboard, context, *inputs)
        return root to keyboard
    }
}
