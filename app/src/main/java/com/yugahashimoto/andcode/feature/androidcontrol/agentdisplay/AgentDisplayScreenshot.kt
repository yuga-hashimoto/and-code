package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import android.accessibilityservice.AccessibilityService
import com.yugahashimoto.andcode.feature.androidcontrol.ScreenshotResult
import java.io.File

/** One captured frame: opaque or not, as ARGB ints, row by row. */
class CapturedFrame(
    val width: Int,
    val height: Int,
    val argb: IntArray,
)

/** What Android answered to a capture request. [Failure.code] is an `ERROR_TAKE_SCREENSHOT_*` value or one of ours. */
sealed interface CaptureOutcome {
    class Frame(
        val frame: CapturedFrame,
    ) : CaptureOutcome

    data class Failure(
        val code: Int,
    ) : CaptureOutcome

    companion object {
        const val UNSUPPORTED = -1
        const val TIMEOUT = -2
    }
}

/**
 * A picture of the agent display, with the same safety rules as the other agent-display tools: no
 * capture while the phone is locked, and none while the topmost window of the display belongs to a
 * sensitive app ([AgentDisplayPolicy]). The capture itself is injected, so a test runs this without a
 * phone. There is no other way to a picture here: no adb, no `screencap`, no capture of display 0.
 */
internal class AgentDisplayScreenshot(
    private val isLocked: () -> Boolean,
    private val topmostPackage: (displayId: Int) -> String?,
    private val capture: (displayId: Int) -> CaptureOutcome,
    private val hostFile: (guestPath: String) -> File,
    private val writePng: (frame: CapturedFrame, target: File) -> Unit,
    private val sleep: (millis: Long) -> Unit = Thread::sleep,
) {
    fun capture(
        displayId: Int,
        outputGuestPath: String,
    ): ScreenshotResult {
        check(!isLocked()) { AgentDisplayMessages.LOCKED }
        val topmost = topmostPackage(displayId)
        check(AgentDisplayPolicy.gestureAllowed(topmost)) { AgentDisplayMessages.blockedPackage(topmost) }
        val frame = frameOrThrow(displayId)
        writePng(frame, hostFile(outputGuestPath))
        return ScreenshotResult(outputGuestPath, AgentDisplayMessages.BLACK_FRAME.takeIf { BlackFrame.isBlack(frame) })
    }

    /** Android refuses a second capture within about a second of the last, so that one error is retried once. */
    private fun frameOrThrow(displayId: Int): CapturedFrame {
        var outcome = capture(displayId)
        if (outcome == CaptureOutcome.Failure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT)) {
            sleep(RETRY_DELAY_MILLIS)
            outcome = capture(displayId)
        }
        return when (outcome) {
            is CaptureOutcome.Frame -> outcome.frame
            is CaptureOutcome.Failure -> error(failureMessage(outcome.code))
        }
    }

    private fun failureMessage(code: Int): String =
        when (code) {
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> AgentDisplayMessages.DISPLAY_GONE
            AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> AgentDisplayMessages.SECURE_WINDOW
            CaptureOutcome.TIMEOUT -> AgentDisplayMessages.CAPTURE_TIMEOUT
            CaptureOutcome.UNSUPPORTED -> AgentDisplayMessages.CAPTURE_UNSUPPORTED
            else -> AgentDisplayMessages.captureFailed(code)
        }

    private companion object {
        const val RETRY_DELAY_MILLIS = 1_100L
    }
}

/** Whether a frame is all black, judged from a grid of its pixels rather than every one. */
internal object BlackFrame {
    /** Sample points per axis, at most. */
    const val GRID = 32
    private const val RGB_MASK = 0x00FFFFFF

    fun isBlack(frame: CapturedFrame): Boolean = isBlack(frame.argb, frame.width, frame.height)

    /**
     * True when every sampled pixel is black. The sample includes the first and last row and column.
     * A picture whose only non-black pixels all fall between grid points reads as black; any real
     * screen has far more.
     */
    fun isBlack(
        argb: IntArray,
        width: Int,
        height: Int,
    ): Boolean {
        require(width > 0 && height > 0 && argb.size >= width.toLong() * height) { "pixels do not match ${width}x$height" }
        val columns = samples(width)
        return samples(height).all { y -> columns.all { x -> argb[y * width + x] and RGB_MASK == 0 } }
    }

    /** Evenly spread indexes from 0 to `size - 1`, at most [GRID] of them. */
    fun samples(size: Int): IntArray {
        val count = minOf(size, GRID)
        return IntArray(count) { i -> if (count == 1) 0 else (i.toLong() * (size - 1) / (count - 1)).toInt() }
    }
}
