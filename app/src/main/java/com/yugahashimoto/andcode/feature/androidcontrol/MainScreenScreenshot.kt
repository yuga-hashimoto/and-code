package com.yugahashimoto.andcode.feature.androidcontrol

import android.util.Log
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.CaptureOutcome
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.CapturedFrame
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.MAIN_DISPLAY_ID
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.captureDisplay
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.captureWithRetry
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.jpegPath
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.saveJpeg
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.workspaceFile
import java.io.File

/**
 * A picture of the user's screen through the accessibility service, which takes a fraction of the
 * time `screencap` over adb does. Only a faster way to the same picture: when it does not work, for
 * whatever reason, [capture] returns null and the caller takes the adb way.
 */
class MainScreenScreenshot internal constructor(
    /** Host side of the guest's `/workspace`. */
    private val workspaceDir: File,
    private val capture: () -> CaptureOutcome = ::captureMainScreen,
    private val save: (frame: CapturedFrame, target: File) -> Unit = ::saveJpeg,
    private val sleep: (millis: Long) -> Unit = Thread::sleep,
) {
    /** Guest path of the saved picture, which is [outputGuestPath] with a `.jpg` ending, or null. */
    fun capture(outputGuestPath: String): String? =
        runCatching {
            when (val outcome = captureWithRetry(sleep, capture)) {
                is CaptureOutcome.Failure -> {
                    Log.i(TAG, "No picture from the accessibility service (${outcome.code}), using adb")
                    null
                }
                is CaptureOutcome.Frame -> {
                    val path = jpegPath(outputGuestPath)
                    outcome.frame.use { save(it, workspaceFile(workspaceDir, path)) }
                    path
                }
            }
        }.onFailure { Log.w(TAG, "Could not use the accessibility service for a screenshot, using adb", it) }
            .getOrNull()

    private companion object {
        const val TAG = "MainScreenScreenshot"
    }
}

/** Short, because adb is still to come when it runs out. */
private const val CAPTURE_TIMEOUT_MILLIS = 2_000L

private fun captureMainScreen(): CaptureOutcome =
    AndCodeAccessibilityService.currentInstance()?.captureDisplay(MAIN_DISPLAY_ID, CAPTURE_TIMEOUT_MILLIS)
        ?: CaptureOutcome.Failure(CaptureOutcome.UNSUPPORTED)
