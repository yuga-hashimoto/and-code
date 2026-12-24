package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import com.yugahashimoto.andcode.feature.androidcontrol.AndroidControlExecutor
import com.yugahashimoto.andcode.feature.androidcontrol.ScreenshotResult
import org.json.JSONObject

/**
 * The UI tools as they act on the agent's display [displayId]. Every method either acts on that
 * display or fails: none of them has a path to the user's screen.
 */
@Suppress("TooManyFunctions")
interface AgentDisplayTools {
    fun launchApp(
        displayId: Int,
        packageName: String,
    )

    fun openUrl(
        displayId: Int,
        url: String,
    )

    fun uiSnapshot(
        displayId: Int,
        maxNodes: Int,
    ): JSONObject

    fun uiTap(
        displayId: Int,
        x: Float?,
        y: Float?,
        text: String?,
        contentDescription: String?,
        resourceId: String?,
    ): Boolean

    fun uiSwipe(
        displayId: Int,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
    ): Boolean

    fun uiInputText(
        displayId: Int,
        text: String,
        resourceId: String?,
        targetText: String?,
    ): Boolean

    fun keyEvent(
        displayId: Int,
        keyCode: Int,
    ): Boolean

    /**
     * Saves a picture of display [displayId] at [outputGuestPath] (a guest path) or, in another
     * format, next to it; the result says where. Fails, with a
     * message for the agent, when the display cannot be shown: never captures anything else.
     */
    fun screenshot(
        displayId: Int,
        outputGuestPath: String,
    ): ScreenshotResult

    /** Package of the app that would open [url] by default, to tell whether it is the one open on the user's screen. */
    fun urlHandlerPackage(url: String): String? = null

    /** Package of the window that has focus on the user's screen, and nothing else about it. Null when unknown. */
    fun mainScreenFocusedPackage(): String?
}

/**
 * Sends the UI tools of [base] to wherever [route] says, and leaves every other tool to [base].
 *
 * [route] is read for each call, so the answer is as current as the session's state. With
 * [AgentDisplayRoute.Unavailable] the call fails before [base] or [tools] is reached, so a lost
 * display can never turn into an action on the user's screen. With [AgentDisplayRoute.MainScreen]
 * the call goes to [base] as before.
 */
class AgentDisplayRoutingExecutor(
    private val base: AndroidControlExecutor,
    private val route: () -> AgentDisplayRoute,
    private val tools: AgentDisplayTools,
) : AndroidControlExecutor by base {
    /** The display to act on, null for the main screen. Throws while the agent display is wanted but missing. */
    private fun displayId(): Int? =
        when (val current = route()) {
            AgentDisplayRoute.MainScreen -> null
            is AgentDisplayRoute.AgentDisplay -> current.displayId
            is AgentDisplayRoute.Unavailable -> throw IllegalStateException(current.message)
        }

    /**
     * `am start --display` moves an app's existing task, so an app the user has in front on their
     * screen must not be launched here. Only package names are compared.
     */
    private fun refuseIfOpenOnMainScreen(packageName: String?) {
        launchRefusal(packageName, tools.mainScreenFocusedPackage())?.let { throw IllegalStateException(it) }
    }

    override fun launchApp(packageName: String) {
        val id = displayId()
        if (id != null) refuseIfOpenOnMainScreen(packageName)
        id?.let { tools.launchApp(it, packageName) } ?: base.launchApp(packageName)
    }

    override fun openUrl(url: String) {
        val id = displayId()
        if (id != null) refuseIfOpenOnMainScreen(tools.urlHandlerPackage(url))
        id?.let { tools.openUrl(it, url) } ?: base.openUrl(url)
    }

    override fun uiSnapshot(maxNodes: Int): JSONObject {
        val id = displayId() ?: return base.uiSnapshot(maxNodes)
        val snapshot = tools.uiSnapshot(id, maxNodes)
        if (isPermissionDialogPackage(tools.mainScreenFocusedPackage())) {
            snapshot.put("note", AgentDisplayMessages.PERMISSION_NOTE)
        }
        return snapshot
    }

    override fun uiTap(
        x: Float?,
        y: Float?,
        text: String?,
        contentDescription: String?,
        resourceId: String?,
    ): Boolean {
        val id = displayId() ?: return base.uiTap(x, y, text, contentDescription, resourceId)
        return tools.uiTap(id, x, y, text, contentDescription, resourceId)
    }

    override fun uiSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
    ): Boolean {
        val id = displayId() ?: return base.uiSwipe(startX, startY, endX, endY, durationMs)
        return tools.uiSwipe(id, startX, startY, endX, endY, durationMs)
    }

    override fun uiInputText(
        text: String,
        resourceId: String?,
        targetText: String?,
    ): Boolean {
        val id = displayId() ?: return base.uiInputText(text, resourceId, targetText)
        return tools.uiInputText(id, text, resourceId, targetText)
    }

    override fun uiGlobalAction(action: String): Boolean {
        val id = displayId() ?: return base.uiGlobalAction(action)
        return tools.keyEvent(id, AgentDisplayGlobalActions.keyCode(action))
    }

    override fun adbScreenshot(outputGuestPath: String): String = adbScreenshotWithNote(outputGuestPath).path

    /** With the agent display, a picture of it and never of the user's screen; no fallback. */
    override fun adbScreenshotWithNote(outputGuestPath: String): ScreenshotResult {
        val id = displayId() ?: return ScreenshotResult(base.adbScreenshot(outputGuestPath))
        return tools.screenshot(id, outputGuestPath)
    }
}
