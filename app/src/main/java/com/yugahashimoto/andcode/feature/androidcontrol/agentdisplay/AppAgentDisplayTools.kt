package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import com.yugahashimoto.andcode.feature.androidcontrol.AndCodeAccessibilityService
import com.yugahashimoto.andcode.feature.androidcontrol.AndroidUiTreeSerializer
import com.yugahashimoto.andcode.feature.androidcontrol.AppAndroidControlExecutor
import com.yugahashimoto.andcode.feature.androidcontrol.ScreenshotResult
import com.yugahashimoto.andcode.feature.androidcontrol.withAdbConnect
import com.yugahashimoto.andcode.runtime.local.AdbConnectionState
import com.yugahashimoto.andcode.runtime.local.AdbShellRunner
import org.json.JSONObject
import java.io.File

/**
 * The real [AgentDisplayTools]: launches through `adb shell`, which is the only way to start an
 * activity on a display the app does not own, and reads and acts through the accessibility service
 * with a display ID on every call.
 */
class AppAgentDisplayTools(
    private val context: Context,
    private val adbStateProvider: () -> AdbConnectionState,
    private val adbShellRunner: AdbShellRunner,
    private val serviceProvider: () -> AndCodeAccessibilityService? = AndCodeAccessibilityService::currentInstance,
    /** Host side of the guest's `/workspace`, where the bridge's paths point. */
    private val workspaceDir: File,
) : AgentDisplayTools {
    private val screenshots =
        AgentDisplayScreenshot(
            isLocked = { requireService().isScreenLocked() },
            topmostPackage = { displayId -> requireService().displayWindows.topmostPackage(displayId) },
            capture = { displayId -> requireService().captureDisplay(displayId, CAPTURE_TIMEOUT_MILLIS) },
            hostFile = { guestPath -> File(workspaceDir, guestPath.removePrefix("/workspace/")) },
            writePng = ::writePng,
        )

    override fun launchApp(
        displayId: Int,
        packageName: String,
    ) {
        require(AppAndroidControlExecutor.PACKAGE_NAME_PATTERN.matches(packageName)) { "not a valid package name: $packageName" }
        val component =
            context.packageManager
                .getLaunchIntentForPackage(packageName)
                ?.component
                ?.flattenToString()
                ?: throw IllegalArgumentException("no launchable activity found for package: $packageName")
        require(COMPONENT_PATTERN.matches(component)) { "unexpected launcher activity name: $component" }
        runAm(AgentDisplayCommands.startApp(connectedTarget(), displayId, component))
    }

    override fun openUrl(
        displayId: Int,
        url: String,
    ) {
        runAm(AgentDisplayCommands.startUrl(connectedTarget(), displayId, url))
    }

    override fun uiSnapshot(
        displayId: Int,
        maxNodes: Int,
    ): JSONObject {
        val snapshot = requireService().captureSnapshot(maxNodes, displayId) ?: error(AgentDisplayMessages.APP_MOVED)
        return AndroidUiTreeSerializer.serialize(snapshot, maxNodes = maxNodes)
    }

    override fun uiTap(
        displayId: Int,
        x: Float?,
        y: Float?,
        text: String?,
        contentDescription: String?,
        resourceId: String?,
    ): Boolean {
        val service = requireService()
        return if (x != null && y != null) {
            service.performTapAt(x, y, displayId = displayId)
        } else {
            service.clickNode(text, contentDescription, resourceId, displayId)
        }
    }

    override fun uiSwipe(
        displayId: Int,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
    ): Boolean = requireService().performSwipe(startX, startY, endX, endY, durationMs, displayId)

    override fun uiInputText(
        displayId: Int,
        text: String,
        resourceId: String?,
        targetText: String?,
    ): Boolean = requireService().inputText(text, resourceId, targetText, displayId)

    override fun keyEvent(
        displayId: Int,
        keyCode: Int,
    ): Boolean {
        val result = runShell(AgentDisplayCommands.keyEvent(connectedTarget(), displayId, keyCode))
        return result.exitCode == 0
    }

    override fun screenshot(
        displayId: Int,
        outputGuestPath: String,
    ): ScreenshotResult = screenshots.capture(displayId, outputGuestPath)

    override fun urlHandlerPackage(url: String): String? =
        runCatching {
            context.packageManager
                .resolveActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)), PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo
                ?.packageName
        }.getOrNull()

    override fun mainScreenFocusedPackage(): String? = serviceProvider()?.displayWindows?.mainScreenFocusedPackage()

    private fun requireService(): AndCodeAccessibilityService =
        serviceProvider()
            ?: error("AndCode Accessibility Service is not enabled. Enable it in Android Settings -> Accessibility.")

    private fun connectedTarget(): String {
        val state =
            adbStateProvider() as? AdbConnectionState.Connected
                ?: error("Wireless ADB is not connected. Pair and connect Wireless Debugging in AndCode Settings first.")
        return "127.0.0.1:${state.port}"
    }

    private fun runShell(command: String) = adbShellRunner.runShell(withAdbConnect(connectedTarget(), command), ADB_TIMEOUT_SECONDS)

    /** `am start` exits 0 even when it fails, and says why on its output. */
    private fun runAm(command: String) {
        val result = runShell(command)
        check(result.exitCode == 0 && !AM_FAILURE.containsMatchIn(result.output)) {
            result.output.trim().ifBlank { "am start failed (exit ${result.exitCode})" }
        }
    }

    /** Encodes [frame] to a temporary file next to [target], then renames it into place. */
    private fun writePng(
        frame: CapturedFrame,
        target: File,
    ) {
        target.parentFile?.mkdirs()
        val temporary = File(target.parentFile, "${target.name}.tmp")
        val bitmap = Bitmap.createBitmap(frame.argb, frame.width, frame.height, Bitmap.Config.ARGB_8888)
        try {
            temporary.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, it)) { "PNG encoding failed" } }
            check(temporary.renameTo(target)) { "could not save the screenshot to $target" }
        } finally {
            bitmap.recycle()
            temporary.delete()
        }
    }

    private companion object {
        const val CAPTURE_TIMEOUT_MILLIS = 5_000L
        const val PNG_QUALITY = 100
        const val ADB_TIMEOUT_SECONDS = 20L
        val AM_FAILURE = Regex("Error|Exception")
        val COMPONENT_PATTERN = Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+")
    }
}
