package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class LocalRuntimeCommandRunnerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `returns not installed without starting a process`() {
        val runner =
            LocalRuntimeCommandRunner(
                runtimeDirectory = temporaryFolder.newFolder("runtime"),
                installedRuntimeProvider = { null },
            )

        val result = runner.runShell("opencode --version")

        assertEquals(127, result.exitCode)
        // Compared against the message provider rather than a literal: the runner no longer hardcodes
        // this text, it comes from string resources in production and the English default here.
        assertEquals(LocalRuntimeMessages.notInstalled, result.output)
    }

    @Test
    fun `rejects non positive timeout`() {
        val runner =
            LocalRuntimeCommandRunner(
                runtimeDirectory = temporaryFolder.newFolder("runtime-timeout"),
                installedRuntimeProvider = { null },
            )

        assertThrows(IllegalArgumentException::class.java) {
            runner.runShell("true", timeoutSeconds = 0L)
        }
    }

    @Test
    fun `binds the workspace only when one is given`() {
        val rootfs = Files.createTempDirectory("command-runner-shell").toFile()
        try {
            val runtime = runtime(rootfs)
            val workspace = File(rootfs, "workspace")

            val runner = LocalRuntimeCommandRunner(rootfs, { runtime })
            val withWorkspace = runner.shellCommand(runtime, "adb install -r /workspace/app.apk", workspace)
            val withoutWorkspace = runner.shellCommand(runtime, "true")

            assertTrue(withWorkspace.contains("${workspace.absolutePath}:/workspace"))
            assertEquals(listOf("/bin/sh", "-lc", "adb install -r /workspace/app.apk"), withWorkspace.takeLast(3))
            assertFalse(withoutWorkspace.any { it.endsWith(":/workspace") })
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun `a write can run a guest command while another one waits for the write`() {
        val coordinator = LocalRuntimeAccessCoordinator()
        val runner = LocalRuntimeCommandRunner(temporaryFolder.newFolder("runtime"), { null }, coordinator)
        val writing = CountDownLatch(1)
        val otherWaits = CountDownLatch(1)
        val writer =
            thread(isDaemon = true) {
                coordinator.write {
                    writing.countDown()
                    otherWaits.await(5, TimeUnit.SECONDS)
                    runner.runShell("opencode --version")
                }
            }
        assertTrue(writing.await(5, TimeUnit.SECONDS))
        val other = thread(isDaemon = true) { runner.runShell("adb devices") }
        // It now holds the runner's lock and waits for the read side.
        waitUntil { other.state == Thread.State.WAITING }
        otherWaits.countDown()

        writer.join(5_000)
        other.join(5_000)
        assertFalse(writer.isAlive)
        assertFalse(other.isAlive)
    }

    @Test
    fun `preparing a command and idle work wait for the running command`() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val running = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val runner = LocalRuntimeCommandRunner(rootfs, { runtime(rootfs, fakeProot()) })
        val first =
            thread {
                runner.runShell("true", prepareCommand = {
                    running.countDown()
                    finish.await(5, TimeUnit.SECONDS)
                    it
                })
            }
        assertTrue(running.await(5, TimeUnit.SECONDS))
        val prepared = CountDownLatch(1)
        val idle = CountDownLatch(1)
        var output = ""
        val second =
            thread {
                output =
                    runner.runShell("echo original", prepareCommand = {
                        prepared.countDown()
                        "echo prepared"
                    }).output
            }
        val third = thread { runner.whileIdle { idle.countDown() } }
        waitUntil { second.state == Thread.State.BLOCKED && third.state == Thread.State.BLOCKED }
        assertEquals(1, prepared.count)
        assertEquals(1, idle.count)

        finish.countDown()
        listOf(first, second, third).forEach { it.join(5_000) }
        assertEquals("prepared", output.trim())
        assertEquals(0, idle.count)
    }

    @Test
    fun `a write waits until a background process has been handed over`() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val coordinator = LocalRuntimeAccessCoordinator()
        val runner = LocalRuntimeCommandRunner(rootfs, { runtime(rootfs, fakeProot()) }, coordinator)
        val written = CountDownLatch(1)
        var writer: Thread? = null

        runner.startBackground("true") { process ->
            writer = thread { coordinator.write { written.countDown() } }
            waitUntil { writer?.state == Thread.State.WAITING }
            assertEquals(1, written.count)
            process.destroy()
        }

        assertTrue(written.await(5, TimeUnit.SECONDS))
        writer?.join(5_000)
    }

    /** Stands in for PRoot: runs the guest command, its last argument, in the host's shell. */
    private fun fakeProot(): File =
        File(temporaryFolder.root, "proot").apply {
            writeText("#!/bin/sh\nfor last; do :; done\nexec /bin/sh -c \"\$last\"\n")
            setExecutable(true)
        }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "condition not met in time" }
            Thread.sleep(5)
        }
    }

    private fun runtime(
        rootfs: File,
        proot: File = rootfs,
    ): LocalRuntimeInstaller.InstalledRuntime =
        LocalRuntimeInstaller.InstalledRuntime(
            metadata = LocalRuntimeMetadata(version = "test", installedAt = 0),
            commandSuite =
                EmbeddedCommandSuite.Paths(
                    home = rootfs,
                    tmp = rootfs,
                    nativeLibraryDirectory = rootfs,
                    proot = proot,
                    loader = rootfs,
                    loader32 = rootfs,
                ),
            rootfs = rootfs,
            openCode = null,
            antigravityRootfs = rootfs,
        )
}
