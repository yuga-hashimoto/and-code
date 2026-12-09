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

            val withWorkspace =
                LocalRuntimeCommandRunner(rootfs, { runtime }, workspaceDirectory = workspace)
                    .shellCommand(runtime, "adb install -r /workspace/app.apk")
            val withoutWorkspace = LocalRuntimeCommandRunner(rootfs, { runtime }).shellCommand(runtime, "true")

            assertTrue(withWorkspace.contains("${workspace.absolutePath}:/workspace"))
            assertEquals(listOf("/bin/sh", "-lc", "adb install -r /workspace/app.apk"), withWorkspace.takeLast(3))
            assertFalse(withoutWorkspace.any { it.endsWith(":/workspace") })
        } finally {
            rootfs.deleteRecursively()
        }
    }

    private fun runtime(rootfs: File): LocalRuntimeInstaller.InstalledRuntime =
        LocalRuntimeInstaller.InstalledRuntime(
            metadata = LocalRuntimeMetadata(version = "test", port = 0, installedAt = 0),
            commandSuite =
                EmbeddedCommandSuite.Paths(
                    home = rootfs,
                    tmp = rootfs,
                    nativeLibraryDirectory = rootfs,
                    proot = rootfs,
                    loader = rootfs,
                    loader32 = rootfs,
                ),
            rootfs = rootfs,
            openCode = null,
            antigravityRootfs = rootfs,
        )
}
