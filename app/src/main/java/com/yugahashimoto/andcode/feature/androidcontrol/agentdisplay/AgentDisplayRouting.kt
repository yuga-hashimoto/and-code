package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

/** Where the Android UI tools act right now. */
sealed interface AgentDisplayRoute {
    /** Today's behaviour: the user's screen. */
    data object MainScreen : AgentDisplayRoute

    /** The agent's invisible display. */
    data class AgentDisplay(
        val displayId: Int,
    ) : AgentDisplayRoute

    /** The user asked for the agent display and it is not there. [message] goes to the agent as the tool's error. */
    data class Unavailable(
        val message: String,
    ) : AgentDisplayRoute
}

/** Android's default display, the user's screen. */
internal const val MAIN_DISPLAY_ID = 0

/**
 * The one decision about where a UI tool acts.
 *
 * - Setting off, or an API level without the feature: [AgentDisplayRoute.MainScreen], exactly as
 *   before. (The setting cannot be turned on below [AgentDisplaySession.MIN_SDK]; a stale value
 *   restored from a backup onto an older phone must not break the tools.)
 * - Setting on and the display ready: [AgentDisplayRoute.AgentDisplay].
 * - Setting on and anything else: [AgentDisplayRoute.Unavailable]. There is no case in which the
 *   setting is on and the answer is the main screen: the user chose background mode so that the
 *   agent would not touch their screen. A "ready" display with the main screen's ID is such a case
 *   too, as acting on it would be exactly that.
 */
internal fun routeUiTools(
    settingEnabled: Boolean,
    state: AgentDisplayState,
    sdkInt: Int,
): AgentDisplayRoute =
    when {
        !settingEnabled || sdkInt < AgentDisplaySession.MIN_SDK -> AgentDisplayRoute.MainScreen
        state is AgentDisplayState.Ready && state.displayId == MAIN_DISPLAY_ID ->
            AgentDisplayRoute.Unavailable(AgentDisplayMessages.notRunning("the helper reported the main screen as its display"))
        state is AgentDisplayState.Ready -> AgentDisplayRoute.AgentDisplay(state.displayId)
        state is AgentDisplayState.Starting -> AgentDisplayRoute.Unavailable(AgentDisplayMessages.STARTING)
        state is AgentDisplayState.Lost -> AgentDisplayRoute.Unavailable(AgentDisplayMessages.notRunning(state.reason))
        else -> AgentDisplayRoute.Unavailable(AgentDisplayMessages.notRunning("it has not been started"))
    }

/** Errors the agent sees. Plain text, so a test can compare it and the agent can act on it. */
internal object AgentDisplayMessages {
    private const val SETTING_NAME = "Run agent apps in the background"

    const val STARTING = "The agent display is still starting. Try again in a few seconds."

    const val APP_MOVED =
        "Nothing is open on the agent display. Launch an app there first with android_launch_app. If you had launched " +
            "one, it moved to the main screen, because Android keeps one task per app and the user opened the same app " +
            "there: ask the user to leave it, then launch it again."

    const val NO_HOME = "There is no home screen on the agent display. Use back, or launch another app."

    fun openOnYourScreen(packageName: String): String =
        "$packageName is open on your screen. Close it there first, or turn off \"$SETTING_NAME\"."

    fun notRunning(reason: String): String =
        "The agent display is not running ($reason). Turn it on again in Settings, or turn off \"$SETTING_NAME\" " +
            "to use the main screen."

    fun globalActionRefused(action: String): String =
        "$action is not available on the agent display, because it only exists on the user's screen. " +
            "Only back works there. Turn off \"$SETTING_NAME\" to use $action on the main screen."

    fun blockedPackage(packageName: String?): String = "UI access is blocked for sensitive package on the agent display: $packageName"

    const val LOCKED = "UI access is blocked while the lock screen is active"

    const val DISPLAY_GONE = "Android says the agent display no longer exists. Turn the background mode off and on again in Settings."

    const val SECURE_WINDOW =
        "The app on the agent display has secure content (FLAG_SECURE), which Android will not capture, so there is no picture."

    const val CAPTURE_TIMEOUT = "Android did not return a picture of the agent display in time. Try again."

    const val CAPTURE_UNSUPPORTED = "Screenshots of the agent display need Android 11."

    fun captureFailed(code: Int): String =
        "Android could not capture the agent display (error $code). Make sure the AndCode accessibility service is " +
            "enabled, turn it off and on again if it was just updated, then try again."

    const val BLACK_FRAME = "The frame is black. The app may use FLAG_SECURE, or nothing has drawn yet."

    const val PERMISSION_NOTE =
        "The app may be waiting for a permission dialog on the main screen, which the agent cannot see. Ask the user to answer it."
}

/** Global actions on the agent display: only back, which `input -d` can send. */
internal object AgentDisplayGlobalActions {
    /** The key code to send, or an error for an action the agent display cannot do. */
    fun keyCode(action: String): Int =
        when (action.lowercase()) {
            "back" -> AgentDisplayCommands.KEYCODE_BACK
            "home" -> throw IllegalArgumentException(AgentDisplayMessages.NO_HOME)
            "recents", "notifications", "quick_settings" ->
                throw IllegalArgumentException(AgentDisplayMessages.globalActionRefused(action))
            else -> throw IllegalArgumentException(
                "unknown global action: $action (use back, home, recents, notifications, or quick_settings)",
            )
        }
}

/** Packages whose dialog on the main screen can leave an app on the agent display waiting. */
internal fun isPermissionDialogPackage(packageName: String?): Boolean =
    packageName == "com.android.permissioncontroller" || packageName == "com.google.android.permissioncontroller"

/**
 * Why a launch on the agent display must be refused, or null. `am start --display` moves an app's
 * existing task, so launching the app the user has in front on their screen would pull it away.
 * Only package names are compared; a background task on the main screen may be moved.
 */
internal fun launchRefusal(
    packageName: String?,
    frontPackageOnMainScreen: String?,
): String? =
    if (packageName != null && packageName == frontPackageOnMainScreen) {
        AgentDisplayMessages.openOnYourScreen(packageName)
    } else {
        null
    }
