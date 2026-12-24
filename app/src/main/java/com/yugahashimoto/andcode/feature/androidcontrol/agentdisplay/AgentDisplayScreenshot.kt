package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import android.accessibilityservice.AccessibilityService
import com.yugahashimoto.andcode.feature.androidcontrol.ScreenshotResult
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.UUID

/** One captured frame. Whoever receives it closes it. */
interface CapturedFrame : AutoCloseable {
    val width: Int
    val height: Int

    fun argb(
        x: Int,
        y: Int,
    ): Int

    /** False when the encoder failed. */
    fun writeJpeg(output: OutputStream): Boolean

    override fun close()
}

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
    private val save: (frame: CapturedFrame, target: File) -> Unit = ::saveJpeg,
    private val sleep: (millis: Long) -> Unit = Thread::sleep,
) {
    /** Saves the picture at [outputGuestPath] with a `.jpg` ending; the result carries that path. */
    fun capture(
        displayId: Int,
        outputGuestPath: String,
    ): ScreenshotResult {
        check(!isLocked()) { AgentDisplayMessages.LOCKED }
        val topmost = topmostPackage(displayId)
        check(AgentDisplayPolicy.gestureAllowed(topmost)) { AgentDisplayMessages.blockedPackage(topmost) }
        val path = jpegPath(outputGuestPath)
        return frameOrThrow(displayId).use { frame ->
            save(frame, hostFile(path))
            ScreenshotResult(path, AgentDisplayMessages.BLACK_FRAME.takeIf { BlackFrame.isBlack(frame) })
        }
    }

    private fun frameOrThrow(displayId: Int): CapturedFrame =
        when (val outcome = captureWithRetry(sleep) { capture(displayId) }) {
            is CaptureOutcome.Frame -> outcome.frame
            is CaptureOutcome.Failure -> error(failureMessage(outcome.code))
        }

    private fun failureMessage(code: Int): String =
        when (code) {
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> AgentDisplayMessages.DISPLAY_GONE
            AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> AgentDisplayMessages.SECURE_WINDOW
            CaptureOutcome.TIMEOUT -> AgentDisplayMessages.CAPTURE_TIMEOUT
            CaptureOutcome.UNSUPPORTED -> AgentDisplayMessages.CAPTURE_UNSUPPORTED
            else -> AgentDisplayMessages.captureFailed(code)
        }
}

/**
 * Pauses after a capture that came too soon after the last one. Android 11 wants a second between
 * two, later versions a third of that, so short pauses come first and add up to more than a second.
 * The last one is that long by itself, for an Android that counts refused requests too.
 */
internal val CAPTURE_RETRY_PAUSES_MILLIS = longArrayOf(100, 100, 150, 250, 500, 1_100)

/** Runs [capture] again, after a pause, for as long as Android says it is too soon. Any other answer is final. */
internal fun captureWithRetry(
    sleep: (millis: Long) -> Unit,
    capture: () -> CaptureOutcome,
): CaptureOutcome {
    var outcome = capture()
    for (pause in CAPTURE_RETRY_PAUSES_MILLIS) {
        if (outcome != CaptureOutcome.Failure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT)) break
        sleep(pause)
        outcome = capture()
    }
    return outcome
}

/** [path] with its extension replaced: a JPEG takes a fraction of the time a PNG does to write. */
internal fun jpegPath(path: String): String = path.removeSuffix(".png") + ".jpg"

/** Host file behind a `/workspace` path. Refuses one that a symbolic link leads out of [workspaceDir]. */
internal fun workspaceFile(
    workspaceDir: File,
    guestPath: String,
): File {
    val root = workspaceDir.canonicalFile
    val file = File(root, guestPath.removePrefix("/workspace/")).canonicalFile
    check(file.path.startsWith(root.path + File.separator)) { "$guestPath resolves outside /workspace" }
    return file
}

/**
 * Encodes [frame] to a temporary file next to [target], then renames it into place. The guest can
 * write to that directory and could put a link to any file of the app at the temporary name, so the
 * file must be created and written through one open: opening it again by name would follow such a link.
 */
internal fun saveJpeg(
    frame: CapturedFrame,
    target: File,
) {
    val directory = checkNotNull(target.parentFile).apply { mkdirs() }
    val temporary = File(directory, "${target.name}.${UUID.randomUUID()}.tmp")
    try {
        val output = Files.newOutputStream(temporary.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        check(output.use(frame::writeJpeg)) { "JPEG encoding failed" }
        check(temporary.renameTo(target)) { "could not save the screenshot to $target" }
    } finally {
        temporary.delete()
    }
}

/** Whether a frame is all black, judged from a grid of its pixels rather than every one. */
internal object BlackFrame {
    /** Sample points per axis, at most. */
    const val GRID = 32
    private const val RGB_MASK = 0x00FFFFFF

    /**
     * True when every sampled pixel is black. The sample includes the first and last row and column.
     * A picture whose only non-black pixels all fall between grid points reads as black; any real
     * screen has far more.
     */
    fun isBlack(frame: CapturedFrame): Boolean {
        val columns = samples(frame.width)
        return samples(frame.height).all { y -> columns.all { x -> frame.argb(x, y) and RGB_MASK == 0 } }
    }

    /** Evenly spread indexes from 0 to `size - 1`, at most [GRID] of them. */
    fun samples(size: Int): IntArray {
        val count = minOf(size, GRID)
        return IntArray(count) { i -> if (count == 1) 0 else (i.toLong() * (size - 1) / (count - 1)).toInt() }
    }
}
