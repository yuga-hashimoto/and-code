package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import android.accessibilityservice.AccessibilityService
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AgentDisplayScreenshotTest {
    private val path = "/workspace/.and-code/android-bridge/screenshots/screen-2000.png"
    private val calls = mutableListOf<String>()
    private val outcomes = ArrayDeque<CaptureOutcome>()

    private var locked = false
    private var topmost: String? = "com.example.hello"

    private fun frame(vararg pixels: Int) = CapturedFrame(pixels.size, 1, pixels)

    private val screenshot =
        AgentDisplayScreenshot(
            isLocked = { locked },
            topmostPackage = { displayId ->
                assertEquals(7, displayId)
                topmost
            },
            capture = { displayId ->
                calls += "capture $displayId"
                outcomes.removeFirst()
            },
            hostFile = { File("/host" + it.removePrefix("/workspace")) },
            writePng = { _, target -> calls += "write $target" },
            sleep = { calls += "sleep $it" },
        )

    @Test
    fun `a good frame is written to the host path of the guest path, without a note`() {
        outcomes += CaptureOutcome.Frame(frame(0xFF112233.toInt()))

        val shot = screenshot.capture(7, path)

        assertEquals(path, shot.path)
        assertNull(shot.note)
        assertEquals(listOf("capture 7", "write /host/.and-code/android-bridge/screenshots/screen-2000.png"), calls)
    }

    @Test
    fun `an all black frame is saved with the note`() {
        outcomes += CaptureOutcome.Frame(frame(0xFF000000.toInt(), 0xFF000000.toInt()))

        val shot = screenshot.capture(7, path)

        assertEquals("The frame is black. The app may use FLAG_SECURE, or nothing has drawn yet.", shot.note)
        assertEquals(2, calls.size)
    }

    @Test
    fun `the lock screen refuses before anything is captured`() {
        locked = true

        val error = assertThrows(IllegalStateException::class.java) { screenshot.capture(7, path) }

        assertEquals(AgentDisplayMessages.LOCKED, error.message)
        assertTrue(calls.toString(), calls.isEmpty())
    }

    @Test
    fun `a blocked app on top is refused and nothing is captured`() {
        topmost = "com.google.android.apps.authenticator2"

        val error = assertThrows(IllegalStateException::class.java) { screenshot.capture(7, path) }

        assertEquals(AgentDisplayMessages.blockedPackage(topmost), error.message)
        assertTrue(calls.toString(), calls.isEmpty())
    }

    @Test
    fun `an error from the window reader is passed on and nothing is captured`() {
        val moved =
            AgentDisplayScreenshot(
                isLocked = { false },
                topmostPackage = { error(AgentDisplayMessages.APP_MOVED) },
                capture = { error("must not capture") },
                hostFile = { File(it) },
                writePng = { _, _ -> error("must not write") },
            )

        assertEquals(AgentDisplayMessages.APP_MOVED, assertThrows(IllegalStateException::class.java) { moved.capture(7, path) }.message)
    }

    @Test
    fun `a too early request is retried once after a pause`() {
        outcomes += CaptureOutcome.Failure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT)
        outcomes += CaptureOutcome.Frame(frame(0xFF010203.toInt()))

        screenshot.capture(7, path)

        assertEquals(
            listOf("capture 7", "sleep 1100", "capture 7", "write /host/.and-code/android-bridge/screenshots/screen-2000.png"),
            calls,
        )
    }

    @Test
    fun `a second too early answer is an error, not a third try`() {
        repeat(2) { outcomes += CaptureOutcome.Failure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) }

        val error = assertThrows(IllegalStateException::class.java) { screenshot.capture(7, path) }

        assertEquals(AgentDisplayMessages.captureFailed(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT), error.message)
        assertEquals(listOf("capture 7", "sleep 1100", "capture 7"), calls)
    }

    @Test
    fun `error codes map to messages for the agent and nothing is written`() {
        val cases =
            mapOf(
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY to AgentDisplayMessages.DISPLAY_GONE,
                AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW to AgentDisplayMessages.SECURE_WINDOW,
                CaptureOutcome.TIMEOUT to AgentDisplayMessages.CAPTURE_TIMEOUT,
                CaptureOutcome.UNSUPPORTED to AgentDisplayMessages.CAPTURE_UNSUPPORTED,
                AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS to
                    AgentDisplayMessages.captureFailed(AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS),
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR to
                    AgentDisplayMessages.captureFailed(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR),
            )
        cases.forEach { (code, message) ->
            calls.clear()
            outcomes += CaptureOutcome.Failure(code)
            val error = assertThrows(IllegalStateException::class.java) { screenshot.capture(7, path) }
            assertEquals(code.toString(), message, error.message)
            assertEquals(listOf("capture 7"), calls)
        }
    }

    @Test
    fun `an all black grid is black, one lit pixel on the grid is not`() {
        val width = 1080
        val height = 2400
        val frame = IntArray(width * height) { 0xFF000000.toInt() }
        assertTrue(BlackFrame.isBlack(frame, width, height))

        frame[BlackFrame.samples(height)[7] * width + BlackFrame.samples(width)[5]] = 0xFF000001.toInt()
        assertFalse(BlackFrame.isBlack(frame, width, height))
    }

    @Test
    fun `the corners are sampled`() {
        val frame = IntArray(100 * 50) { 0xFF000000.toInt() }
        frame[100 * 50 - 1] = 0xFFFFFFFF.toInt()
        assertFalse(BlackFrame.isBlack(frame, 100, 50))
    }

    @Test
    fun `a lone pixel between grid points is not seen, the documented limit`() {
        val frame = IntArray(1000 * 1000) { 0xFF000000.toInt() }
        frame[(BlackFrame.samples(1000)[3] + 1) * 1000 + BlackFrame.samples(1000)[3] + 1] = 0xFFFFFFFF.toInt()
        assertTrue(BlackFrame.isBlack(frame, 1000, 1000))
    }

    @Test
    fun `the grid is even, at most 32 points, and covers both ends`() {
        val samples = BlackFrame.samples(2400)
        assertEquals(BlackFrame.GRID, samples.size)
        assertEquals(0, samples.first())
        assertEquals(2399, samples.last())
        assertTrue(samples.toList().zipWithNext().all { (a, b) -> b > a })
        assertArrayEquals(intArrayOf(0, 1, 2), BlackFrame.samples(3))
        assertArrayEquals(intArrayOf(0), BlackFrame.samples(1))
    }

    @Test
    fun `pixels that do not match the size are rejected`() {
        assertThrows(IllegalArgumentException::class.java) { BlackFrame.isBlack(IntArray(3), 2, 2) }
    }
}
