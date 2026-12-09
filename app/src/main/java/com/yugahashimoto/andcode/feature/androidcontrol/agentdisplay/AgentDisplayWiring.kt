package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import android.content.Context
import android.os.Build
import android.view.WindowManager
import com.yugahashimoto.andcode.data.settings.AppPreferences
import com.yugahashimoto.andcode.feature.androidcontrol.AndroidControlExecutor
import com.yugahashimoto.andcode.runtime.local.AdbConnectionManager
import com.yugahashimoto.andcode.runtime.local.AdbConnectionState
import com.yugahashimoto.andcode.runtime.local.AdbShellRunner
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeCommandRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.File

/**
 * Builds the [AgentDisplaySession] the app runs and starts it, so `AndCodeApplication.onCreate`
 * needs one call for all of it.
 *
 * The session is only active when the user turned the agent display on *and* Android device
 * control is on. [workspaceDir] is the host side of the guest's `/workspace`, the same directory
 * the Android control bridge uses; the shell runner mounts it per call, as the bridge's does.
 */
internal fun createAgentDisplaySession(
    context: Context,
    scope: CoroutineScope,
    preferences: StateFlow<AppPreferences>,
    adbConnectionManager: AdbConnectionManager,
    commandRunner: LocalRuntimeCommandRunner,
    workspaceDir: File,
): AgentDisplaySession {
    val session =
        AgentDisplaySession(
            wanted =
                preferences
                    .map { it.androidAgentDisplayEnabled && it.androidDeviceControlEnabled }
                    .distinctUntilChanged(),
            adbState = adbConnectionManager.state,
            shellRunner =
                AdbShellRunner { command, timeoutSeconds ->
                    commandRunner.runShell(command, timeoutSeconds, workspaceDirectory = workspaceDir)
                },
            helperApk = AssetHelperApkSource(workspaceDir) { context.assets.open(AssetHelperApkSource.ASSET_PATH) },
            displaySize = { defaultAgentDisplaySize(context) },
        )
    session.start(scope)
    return session
}

/**
 * Makes [base] act on the agent display while the session has one, and fail clearly while the user
 * wants one that is not there. With the setting off it passes everything straight to [base].
 */
internal fun withAgentDisplay(
    base: AndroidControlExecutor,
    context: Context,
    session: AgentDisplaySession,
    preferences: StateFlow<AppPreferences>,
    adbStateProvider: () -> AdbConnectionState,
    adbShellRunner: AdbShellRunner,
): AndroidControlExecutor =
    AgentDisplayRoutingExecutor(
        base = base,
        route = { routeUiTools(preferences.value.androidAgentDisplayEnabled, session.state.value, Build.VERSION.SDK_INT) },
        tools =
            AppAgentDisplayTools(
                context,
                adbStateProvider,
                adbShellRunner,
                focus = AdbAgentDisplayFocus(adbStateProvider, adbShellRunner) { session.helperSha256 },
            ),
    )

/** What `android_capabilities_status` reports for [session], with the user's setting. */
internal fun agentDisplayStatusProvider(
    session: AgentDisplaySession,
    preferences: StateFlow<AppPreferences>,
): () -> AgentDisplayStatus = { AgentDisplayStatus(preferences.value.androidAgentDisplayEnabled, session.state.value) }

private fun defaultAgentDisplaySize(context: Context): AgentDisplaySize {
    val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    val bounds =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.maximumWindowMetrics.bounds
        } else {
            null
        }
    val metrics = context.resources.displayMetrics
    return defaultAgentDisplaySize(
        screenWidth = bounds?.width() ?: metrics.widthPixels,
        screenHeight = bounds?.height() ?: metrics.heightPixels,
        screenDensityDpi = metrics.densityDpi,
    )
}

/**
 * The phone's real size, in portrait, at about half its density.
 *
 * Full resolution keeps screenshots and taps in the phone's own coordinate range, while the lower
 * density makes apps lay out as if on a larger screen, which fits more of an app into one frame.
 * Clamped to what the helper accepts.
 */
internal fun defaultAgentDisplaySize(
    screenWidth: Int,
    screenHeight: Int,
    screenDensityDpi: Int,
): AgentDisplaySize {
    val short = minOf(screenWidth, screenHeight)
    val long = maxOf(screenWidth, screenHeight)
    return AgentDisplaySize(
        width = short.coerceIn(HELPER_MIN_SIZE, HELPER_MAX_SIZE),
        height = long.coerceIn(HELPER_MIN_SIZE, HELPER_MAX_SIZE),
        densityDpi = (screenDensityDpi / 2).coerceIn(HELPER_MIN_DPI, HELPER_MAX_DPI),
    )
}

// The ranges the helper's LaunchArgs accepts; a value outside them would make it refuse to start.
private const val HELPER_MIN_SIZE = 200
private const val HELPER_MAX_SIZE = 4096
private const val HELPER_MIN_DPI = 72
private const val HELPER_MAX_DPI = 640

/** Why the user cannot switch the agent display on right now, or null when they can. */
internal enum class AgentDisplayUnavailable {
    ANDROID_CONTROL_OFF,
    ANDROID_TOO_OLD,
    ADB_NOT_CONNECTED,
}

internal fun agentDisplayUnavailableReason(
    androidControlEnabled: Boolean,
    sdkInt: Int,
    adbConnected: Boolean,
): AgentDisplayUnavailable? =
    when {
        !androidControlEnabled -> AgentDisplayUnavailable.ANDROID_CONTROL_OFF
        sdkInt < AgentDisplaySession.MIN_SDK -> AgentDisplayUnavailable.ANDROID_TOO_OLD
        !adbConnected -> AgentDisplayUnavailable.ADB_NOT_CONNECTED
        else -> null
    }
