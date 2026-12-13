package com.yugahashimoto.andcode.feature.assistant

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import com.yugahashimoto.andcode.R

private const val SPEECH_PERMISSION_TAG = "SpeechPermissions"

/** What to offer the user after the recogniser reports ERROR_INSUFFICIENT_PERMISSIONS. */
internal enum class SpeechPermissionAction {
    /** RECORD_AUDIO itself is not granted here: ask for it with the system permission dialog. */
    REQUEST_MIC_PERMISSION,

    /** RECORD_AUDIO is granted but the microphone app op is not: only the app settings page can fix that. */
    OPEN_OWN_APP_SETTINGS,

    /** AndCode itself is the device's default recognition service: no recogniser can answer until that changes. */
    OPEN_VOICE_INPUT_SETTINGS,

    /**
     * RECORD_AUDIO is granted here but another app's recognition service refused the session
     * (typically because that app has no microphone permission of its own): only that app's
     * settings page can grant it, so offer to open it instead of just reporting the refusal.
     */
    OPEN_RECOGNIZER_APP_SETTINGS,

    /** Nothing local to ask for; show the (specific) message and let the user fix the recogniser side. */
    REPORT_ONLY,
}

/**
 * Decides what a SpeechRecognizer ERROR_INSUFFICIENT_PERMISSIONS means on this device.
 *
 * That error does not necessarily mean this app lacks RECORD_AUDIO. The framework raises it in the
 * *recogniser's* process when its permission/app-op check for the caller fails, which also happens
 * when the recogniser is a third-party service bound without microphone capability (Android 15+)
 * or when this app was named the default voice recognition service and the check runs against our
 * own stub service. Reporting a bare "missing permission" for all of those sent users looking for
 * a grant they already had, so the states are separated here.
 */
internal object SpeechPermissionPolicy {
    fun actionFor(
        code: Int?,
        recordAudioGranted: Boolean,
        micAppOpAllowed: Boolean,
        recognitionServicePackage: String?,
        ownPackage: String,
    ): SpeechPermissionAction =
        when {
            code != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> SpeechPermissionAction.REPORT_ONLY
            !recordAudioGranted -> SpeechPermissionAction.REQUEST_MIC_PERMISSION
            !micAppOpAllowed -> SpeechPermissionAction.OPEN_OWN_APP_SETTINGS
            recognitionServicePackage == ownPackage -> SpeechPermissionAction.OPEN_VOICE_INPUT_SETTINGS
            recognitionServicePackage != null -> SpeechPermissionAction.OPEN_RECOGNIZER_APP_SETTINGS
            else -> SpeechPermissionAction.REPORT_ONLY
        }

    /** Package of a flattened component ("pkg/.Class" or "pkg/Class"), or null when there is none. */
    fun packageOfFlattenedComponent(flattened: String?): String? = flattened?.substringBefore("/")?.takeIf { it.isNotBlank() }

    /**
     * The flattened component to bind explicitly, or null to use the system default.
     *
     * The system default comes from Settings.Secure voice_recognition_service, which Android sets
     * to the recognitionService of whichever VoiceInteractionService (assistant app) the user
     * picked. AndCode can be that assistant, and its recognition service is a stub with no engine,
     * so dictation must bypass the default and bind an external recogniser instead. The same goes
     * for an unset default, which the framework answers with an immediate ERROR_CLIENT. Google's
     * recogniser is preferred when installed; otherwise the first external candidate is used.
     * When the default is already external, it is left alone.
     */
    fun externalRecognitionComponent(
        defaultFlattened: String?,
        candidateFlattened: List<String>,
        ownPackage: String,
    ): String? {
        val defaultPackage = packageOfFlattenedComponent(defaultFlattened)
        if (defaultPackage != null && defaultPackage != ownPackage) return null
        val external = externalCandidates(candidateFlattened, ownPackage)
        return external.firstOrNull { packageOfFlattenedComponent(it) == GOOGLE_RECOGNIZER_PACKAGE }
            ?: external.firstOrNull()
    }

    /** The candidates that belong to another app, in the package manager's order. */
    fun externalCandidates(
        candidateFlattened: List<String>,
        ownPackage: String,
    ): List<String> =
        candidateFlattened.filter { candidate ->
            val candidatePackage = packageOfFlattenedComponent(candidate)
            candidatePackage != null && candidatePackage != ownPackage
        }

    private const val GOOGLE_RECOGNIZER_PACKAGE = "com.google.android.googlequicksearchbox"
}

/** Android-side readings and recogniser creation used by the dictation paths. */
internal object SpeechPermissions {
    // SpeechRecognizerImpl reads the default recogniser from this secure setting. The constant is
    // @hide, so the key is spelled out like AssistantStatus does for voice_interaction_service.
    private const val VOICE_RECOGNITION_SERVICE_SETTING = "voice_recognition_service"

    fun isRecordAudioGranted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * The microphone app op is a second gate behind the permission flag: the recogniser's
     * PermissionChecker checks both, and a device can revoke the op (privacy toggles, OEM
     * managers) while the permission still reads granted.
     */
    fun isMicAppOpAllowed(context: Context): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java) ?: return true
        val mode =
            ops.checkOpNoThrow(
                AppOpsManager.OPSTR_RECORD_AUDIO,
                Process.myUid(),
                context.packageName,
            )
        // MODE_FOREGROUND is a grant restricted to foreground use, which dictation is.
        return mode == AppOpsManager.MODE_ALLOWED ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mode == AppOpsManager.MODE_FOREGROUND)
    }

    fun defaultRecognitionComponent(context: Context): ComponentName? {
        val flattened =
            Settings.Secure.getString(
                context.contentResolver,
                VOICE_RECOGNITION_SERVICE_SETTING,
            ) ?: return null
        return ComponentName.unflattenFromString(flattened)
    }

    fun defaultRecognitionPackage(context: Context): String? = defaultRecognitionComponent(context)?.packageName

    /** Display label for the recogniser's app, falling back to its package name. */
    fun recognitionServiceLabel(
        context: Context,
        packageName: String,
    ): String =
        runCatching {
            val info = context.packageManager.getApplicationInfo(packageName, 0)
            context.packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(packageName)

    /**
     * Specific message for ERROR_INSUFFICIENT_PERMISSIONS, based on what this device actually
     * reports: which permission is missing where, or which recogniser refused the session.
     * [boundRecognitionPackage] is the service the recogniser was actually bound to, which differs
     * from the system default when the default was this app's stub and an external service was
     * bound instead; diagnosis must name the bound service, not the bypassed default.
     */
    fun permissionErrorMessage(
        context: Context,
        boundRecognitionPackage: String? = null,
    ): String {
        val recognitionPackage = boundRecognitionPackage ?: defaultRecognitionPackage(context)
        return when (
            SpeechPermissionPolicy.actionFor(
                code = SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
                recordAudioGranted = isRecordAudioGranted(context),
                micAppOpAllowed = isMicAppOpAllowed(context),
                recognitionServicePackage = recognitionPackage,
                ownPackage = context.packageName,
            )
        ) {
            SpeechPermissionAction.REQUEST_MIC_PERMISSION ->
                context.getString(R.string.speech_error_permissions)
            SpeechPermissionAction.OPEN_OWN_APP_SETTINGS ->
                context.getString(R.string.speech_error_permissions)
            SpeechPermissionAction.OPEN_VOICE_INPUT_SETTINGS ->
                context.getString(R.string.speech_error_permissions_self_recognizer)
            // The action is only chosen for a known other package; the fallback is defensive.
            SpeechPermissionAction.OPEN_RECOGNIZER_APP_SETTINGS ->
                if (recognitionPackage != null) {
                    context.getString(
                        R.string.speech_error_permissions_recognizer_rejected,
                        recognitionServiceLabel(context, recognitionPackage),
                    )
                } else {
                    context.getString(R.string.speech_error_permissions)
                }
            SpeechPermissionAction.REPORT_ONLY ->
                context.getString(R.string.speech_error_permissions)
        }
    }

    fun actionForCurrentState(
        context: Context,
        boundRecognitionPackage: String? = null,
    ): SpeechPermissionAction =
        SpeechPermissionPolicy.actionFor(
            code = SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
            recordAudioGranted = isRecordAudioGranted(context),
            micAppOpAllowed = isMicAppOpAllowed(context),
            recognitionServicePackage = boundRecognitionPackage ?: defaultRecognitionPackage(context),
            ownPackage = context.packageName,
        )

    /** True when the system permission dialog will no longer be shown for RECORD_AUDIO. */
    fun isRecordAudioPermanentlyDenied(context: Context): Boolean {
        val activity = context as? Activity ?: return false
        return !activity.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
    }

    fun openAppSettings(context: Context) {
        openAppSettingsForPackage(context, context.packageName)
    }

    /** A non-Activity context (the voice-interaction session) needs a new task to open Settings. */
    private fun settingsIntent(
        context: Context,
        intent: Intent,
    ): Intent =
        intent.apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /** Opens the system settings page for [packageName], where its microphone permission can be granted. */
    fun openAppSettingsForPackage(
        context: Context,
        packageName: String,
    ): Boolean =
        runCatching {
            context.startActivity(
                settingsIntent(
                    context,
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName"),
                    ),
                ),
            )
            true
        }.getOrDefault(false)

    /**
     * Opens the settings page of the recognition service that refused the session, so its
     * microphone permission can be granted there. Falls back to the voice input settings when
     * the refusing package is unknown, is this app, or has no settings page.
     */
    fun openRecognitionServiceSettings(
        context: Context,
        boundRecognitionPackage: String? = null,
    ): Boolean {
        val recognitionPackage = boundRecognitionPackage ?: defaultRecognitionPackage(context)
        if (
            recognitionPackage != null &&
            recognitionPackage != context.packageName &&
            openAppSettingsForPackage(context, recognitionPackage)
        ) {
            return true
        }
        return openVoiceInputSettings(context)
    }

    /**
     * Opens the settings page matching a permission [action]. REQUEST_MIC_PERMISSION maps to
     * this app's settings: callers that can show the system permission dialog intercept it
     * (see [reportPermissionError]); surfaces without a launcher only have the settings page.
     */
    fun openSettingsForAction(
        context: Context,
        action: SpeechPermissionAction,
        boundRecognitionPackage: String? = null,
    ): Boolean =
        when (action) {
            SpeechPermissionAction.REQUEST_MIC_PERMISSION,
            SpeechPermissionAction.OPEN_OWN_APP_SETTINGS,
            -> openAppSettingsForPackage(context, context.packageName)
            SpeechPermissionAction.OPEN_VOICE_INPUT_SETTINGS -> openVoiceInputSettings(context)
            SpeechPermissionAction.OPEN_RECOGNIZER_APP_SETTINGS ->
                openRecognitionServiceSettings(context, boundRecognitionPackage)
            SpeechPermissionAction.REPORT_ONLY -> false
        }

    fun openVoiceInputSettings(context: Context): Boolean {
        // No toast on failure: the error banner already told the user to open Android Settings,
        // and could_not_open_settings names the assistant settings, not these screens.
        return listOf(
            settingsIntent(context, Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)),
            settingsIntent(context, Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)),
        ).any { intent ->
            runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
        }
    }

    /**
     * Reports a just-denied RECORD_AUDIO request: when the dialog will not be shown again the
     * message says so and this app's settings page opens, the only place left that can grant it.
     */
    fun reportDeniedPermission(
        context: Context,
        onReportError: (String) -> Unit,
    ) {
        if (isRecordAudioPermanentlyDenied(context)) {
            onReportError(context.getString(R.string.speech_error_permission_permanently_denied))
            openAppSettings(context)
        } else {
            onReportError(context.getString(R.string.mic_permission_required))
        }
    }

    /**
     * Reports an ERROR_INSUFFICIENT_PERMISSIONS from dictation and offers the matching fix: the
     * system permission dialog ([onRequestPermission]) when RECORD_AUDIO is really missing, or
     * the settings page that can grant what the dialog cannot.
     */
    fun reportPermissionError(
        context: Context,
        boundRecognitionPackage: String?,
        onReportError: (String) -> Unit,
        onRequestPermission: () -> Unit,
    ) {
        onReportError(permissionErrorMessage(context, boundRecognitionPackage))
        when (val action = actionForCurrentState(context, boundRecognitionPackage)) {
            SpeechPermissionAction.REQUEST_MIC_PERMISSION -> onRequestPermission()
            SpeechPermissionAction.OPEN_OWN_APP_SETTINGS,
            SpeechPermissionAction.OPEN_VOICE_INPUT_SETTINGS,
            SpeechPermissionAction.OPEN_RECOGNIZER_APP_SETTINGS,
            -> openSettingsForAction(context, action, boundRecognitionPackage)
            SpeechPermissionAction.REPORT_ONLY -> Unit
        }
    }

    /**
     * Reports a dictation error the policy decided to surface. Permission errors go through
     * [permissionErrorHandler] when the caller provides one (chat dictation can show the system
     * permission dialog); everything else keeps its recogniser-provided message.
     */
    fun reportDictationError(
        context: Context,
        code: Int?,
        fallbackMessage: String,
        boundRecognitionPackage: String?,
        onReportError: (String) -> Unit,
        permissionErrorHandler: (() -> Unit)?,
    ) {
        if (code == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
            if (permissionErrorHandler != null) {
                permissionErrorHandler()
            } else {
                onReportError(permissionErrorMessage(context, boundRecognitionPackage))
            }
        } else {
            onReportError(fallbackMessage)
        }
    }

    /**
     * Creates a recogniser, bypassing the system default when that default is this app's own stub
     * recognition service, and also returns the component the recogniser was actually bound to
     * (the external bypass, or the system default when no bypass applies), so permission
     * diagnosis can name the service that refused the session rather than the bypassed default.
     * Explicit-component creation exists from Android 12 (API 31); below that the default is
     * used as before.
     */
    fun createSpeechRecognizerWithBoundComponent(context: Context): Pair<SpeechRecognizer, ComponentName?> {
        val appContext = context.applicationContext
        val default = defaultRecognitionComponent(appContext)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (default == null || default.packageName == appContext.packageName)
        ) {
            // Only look for an alternative when the default is this app or unset; dictation
            // restarts its recogniser per segment, so the common path must not query the
            // package manager.
            val chosen =
                SpeechPermissionPolicy.externalRecognitionComponent(
                    defaultFlattened = default?.flattenToString(),
                    candidateFlattened = recognitionServiceCandidates(appContext),
                    ownPackage = appContext.packageName,
                )?.let(ComponentName::unflattenFromString)
            if (chosen != null) {
                Log.d(
                    SPEECH_PERMISSION_TAG,
                    "Default recognition service is ${default ?: "unset"}; binding $chosen instead",
                )
                return SpeechRecognizer.createSpeechRecognizer(appContext, chosen) to chosen
            }
        }
        return SpeechRecognizer.createSpeechRecognizer(appContext) to default
    }

    /**
     * Whether dictation can run. From Android 12 the platform check also counts this app's own stub
     * recognition service, which has no engine, so an external service has to be installed;
     * below that the platform check is all there is.
     */
    fun isRecognitionAvailable(context: Context): Boolean {
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return SpeechRecognizer.isRecognitionAvailable(appContext)
        }
        return SpeechPermissionPolicy
            .externalCandidates(recognitionServiceCandidates(appContext), appContext.packageName)
            .isNotEmpty()
    }

    /** Every service answering the recognition-service intent, as flattened component names. */
    private fun recognitionServiceCandidates(context: Context): List<String> =
        context.packageManager
            .queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
            .mapNotNull { resolveInfo ->
                val service = resolveInfo.serviceInfo ?: return@mapNotNull null
                ComponentName(service.packageName, service.name).flattenToString()
            }
}
