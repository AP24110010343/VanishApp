package com.example.vanish.ui

import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * One place for "prove it's you": fingerprint or face, or the phone's own PIN, pattern or password.
 * The screen-lock fallback matters: without it, removing a fingerprint would lock the user out for good.
 */
object DeviceAuth {

    // BIOMETRIC_STRONG combined with DEVICE_CREDENTIAL is not supported before Android 11.
    private val authenticators: Int
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) BIOMETRIC_STRONG or DEVICE_CREDENTIAL
            else BIOMETRIC_WEAK or DEVICE_CREDENTIAL

    fun isAvailable(context: Context): Boolean =
        BiometricManager.from(context).canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS

    fun showSetupHint(context: Context) {
        Toast.makeText(context, "Set up a screen lock on your phone first.", Toast.LENGTH_LONG).show()
    }

    /**
     * Shows the system prompt. [onError] receives a [BiometricPrompt] error code; a wrong finger is
     * not an error, the prompt simply stays open. Check [isAvailable] first.
     */
    fun prompt(
        activity: FragmentActivity,
        title: String,
        subtitle: String,
        onError: (Int) -> Unit = {},
        onSuccess: () -> Unit
    ) {
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onSuccess()
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = onError(errorCode)
        }
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(authenticators)
            .setConfirmationRequired(false)
            .build()
        BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), callback).authenticate(info)
    }
}
