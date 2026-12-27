package com.yugahashimoto.andcode.feature.androidcontrol.privileged

import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * Checks whether the device has a lock-screen credential (PIN, pattern, password, or strong
 * biometric) configured so privileged command confirmations cannot be approved by injected taps.
 */
fun interface DeviceLockChecker {
    fun isDeviceSecure(): Boolean
}

class AndroidDeviceLockChecker(
    private val context: Context,
) : DeviceLockChecker {
    override fun isDeviceSecure(): Boolean {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard?.isDeviceSecure != true) return false
        val status =
            BiometricManager
                .from(context)
                .canAuthenticate(PrivilegedBiometricAuth.allowedAuthenticators())
        return status == BiometricManager.BIOMETRIC_SUCCESS
    }
}

object PrivilegedBiometricAuth {
    /**
     * On API 30+ (Android 11+), `BIOMETRIC_STRONG or DEVICE_CREDENTIAL` lets the user confirm with
     * either strong biometrics or their lock-screen PIN/pattern/password. On API 26-29, AndroidX
     * `BiometricPrompt` supports neither `BIOMETRIC_STRONG | DEVICE_CREDENTIAL` nor
     * `DEVICE_CREDENTIAL` alone (both throw `IllegalArgumentException` from `PromptInfo.Builder.build()`),
     * so we use `BIOMETRIC_WEAK or DEVICE_CREDENTIAL` (still requires the user's biometric or
     * lock-screen credential, so injected Accessibility / `adb input` taps cannot complete it).
     */
    fun allowedAuthenticators(sdkInt: Int = Build.VERSION.SDK_INT): Int =
        if (sdkInt >= Build.VERSION_CODES.R) {
            BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        } else {
            BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        }

    fun authenticate(
        activity: FragmentActivity,
        title: String,
        subtitle: String,
        onAuthenticated: () -> Unit,
        onNotSecure: () -> Unit,
        onCanceledOrFailed: (String?) -> Unit,
    ): BiometricPrompt? {
        if (!AndroidDeviceLockChecker(activity).isDeviceSecure()) {
            onNotSecure()
            return null
        }
        val authenticators = allowedAuthenticators()
        val promptInfo =
            BiometricPrompt.PromptInfo
                .Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setAllowedAuthenticators(authenticators)
                .build()
        val executor = ContextCompat.getMainExecutor(activity)
        val biometricPrompt =
            BiometricPrompt(
                activity,
                executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        onAuthenticated()
                    }

                    override fun onAuthenticationError(
                        errorCode: Int,
                        errString: CharSequence,
                    ) {
                        val userCanceled =
                            errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                                errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                                errorCode == BiometricPrompt.ERROR_CANCELED
                        onCanceledOrFailed(if (userCanceled) null else errString.toString())
                    }
                },
            )
        biometricPrompt.authenticate(promptInfo)
        return biometricPrompt
    }
}

internal tailrec fun Context.findFragmentActivity(): FragmentActivity? =
    when (this) {
        is FragmentActivity -> this
        is ContextWrapper -> baseContext.findFragmentActivity()
        else -> null
    }
