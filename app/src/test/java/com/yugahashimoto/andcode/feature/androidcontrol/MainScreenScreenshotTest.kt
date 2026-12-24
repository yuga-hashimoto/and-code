package com.yugahashimoto.andcode.feature.androidcontrol

import android.accessibilityservice.AccessibilityService
import android.content.ContextWrapper
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.CaptureOutcome
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.FakeFrame
import com.yugahashimoto.andcode.runtime.local.AdbConnectionState
import com.yugahashimoto.andcode.runtime.local.AdbShellRunner
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeCommandResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class MainScreenScreenshotTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val path = "/workspace/shots/screen-1.png"
    private val commands = mutableListOf<String>()
    private var captures = 0
    private var outcome: () -> CaptureOutcome = { CaptureOutcome.Frame(frame) }
    private val frame = FakeFrame(1, 1, intArrayOf(-1))

    private fun screenshot() =
        MainScreenScreenshot(
            workspaceDir = folder.root,
            capture = {
                captures++
                outcome()
            },
            sleep = {},
        )

    private fun executor(adb: AdbConnectionState = AdbConnectionState.Connected(40097)) =
        AppAndroidControlExecutor(
            context = ContextWrapper(null),
            adbStateProvider = { adb },
            adbShellRunner =
                AdbShellRunner { command, _ ->
                    commands += command
                    LocalRuntimeCommandResult(exitCode = 0, output = "")
                },
            mainScreenScreenshot = screenshot(),
        )

    @Test
    fun `a picture from the accessibility service is saved as a jpeg and adb is not used`() {
        assertEquals("/workspace/shots/screen-1.jpg", executor().adbScreenshot(path))

        assertEquals("jpeg", File(folder.root, "shots/screen-1.jpg").readText())
        assertEquals(listOf("screen-1.jpg"), File(folder.root, "shots").list()?.toList())
        assertTrue(frame.closed)
        assertTrue(commands.toString(), commands.isEmpty())
    }

    @Test
    fun `any failure of the accessibility service falls back to adb and its png`() {
        val failures =
            listOf<() -> CaptureOutcome>(
                { CaptureOutcome.Failure(CaptureOutcome.UNSUPPORTED) },
                { CaptureOutcome.Failure(CaptureOutcome.TIMEOUT) },
                { CaptureOutcome.Failure(AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) },
                { CaptureOutcome.Failure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) },
                { throw SecurityException("not allowed") },
                { CaptureOutcome.Frame(FakeFrame(1, 1, intArrayOf(-1), encoded = null)) },
            )
        failures.forEach { failure ->
            commands.clear()
            outcome = failure

            assertEquals(path, executor().adbScreenshot(path))

            assertEquals(1, commands.size)
            assertTrue(commands.single().contains("screencap -p"))
        }
    }

    @Test
    fun `a picture is not written through a link out of the workspace`() {
        val outside = folder.newFolder("outside")
        val workspace = folder.newFolder("workspace")
        Files.createSymbolicLink(File(workspace, "shots").toPath(), outside.toPath())

        assertNull(MainScreenScreenshot(workspace, capture = { outcome() }).capture(path))

        assertEquals(0, outside.list()?.size)
        assertTrue(frame.closed)
    }

    @Test
    fun `a link planted at the old temporary name does not redirect the write`() {
        val victim = folder.newFile("victim").apply { writeText("keep") }
        val shots = folder.newFolder("shots")
        Files.createSymbolicLink(File(shots, "screen-1.jpg.tmp").toPath(), victim.toPath())

        assertEquals("/workspace/shots/screen-1.jpg", screenshot().capture(path))

        assertEquals("keep", victim.readText())
        assertEquals("jpeg", File(shots, "screen-1.jpg").readText())
    }

    @Test
    fun `a link swapped in while the picture is written does not redirect the write`() {
        val victim = folder.newFile("victim").apply { writeText("keep") }
        val shots = File(folder.root, "shots")
        val swapping =
            FakeFrame(1, 1, intArrayOf(-1), beforeWrite = {
                val temporary = shots.listFiles().orEmpty().single()
                temporary.delete()
                Files.createSymbolicLink(temporary.toPath(), victim.toPath())
            })
        outcome = { CaptureOutcome.Frame(swapping) }

        screenshot().capture(path)

        assertEquals("keep", victim.readText())
    }

    @Test
    fun `without the adb connection nothing is captured`() {
        assertThrows(IllegalStateException::class.java) { executor(AdbConnectionState.Disconnected).adbScreenshot(path) }

        assertEquals(0, captures)
    }

    @Test
    fun `without the accessibility service there is no picture`() {
        assertNull(MainScreenScreenshot(folder.root).capture(path))
    }
}
