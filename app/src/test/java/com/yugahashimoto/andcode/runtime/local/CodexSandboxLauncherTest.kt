package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CodexSandboxLauncherTest {
    @Test
    fun `shell command mounts the workspace and runs the script with sh`() {
        val rootfs = Files.createTempDirectory("codex-shell-command").toFile()
        try {
            val command =
                CodexSandboxLauncher.shellCommand(
                    mockRuntime(rootfs),
                    File("/tmp/ws"),
                    "/workspace/and-code",
                    "git status --porcelain=v1",
                )

            assertEquals("/workspace/and-code", workingDirectoryArg(command))
            assertTrue(command.contains("/tmp/ws:/workspace"))
            assertEquals(listOf("/bin/sh", "-c", "git status --porcelain=v1"), command.takeLast(3))
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun `turn command keeps the codex binary and its sandbox override`() {
        val rootfs = Files.createTempDirectory("codex-turn-command").toFile()
        try {
            val command = CodexSandboxLauncher.command(mockRuntime(rootfs), "/tmp/ws", CodexSandboxLauncher.appServerArguments)

            assertEquals("/workspace", workingDirectoryArg(command))
            assertTrue(command.contains(CodexSandboxLauncher.CODEX_BINARY))
            assertTrue(command.contains("sandbox_mode=\"danger-full-access\""))
            assertEquals(
                listOf("-c", "features.default_mode_request_user_input=true", "app-server"),
                command.takeLast(3),
            )
        } finally {
            rootfs.deleteRecursively()
        }
    }

    private fun workingDirectoryArg(command: List<String>): String {
        val idx = command.indexOf("-w")
        assertTrue(idx >= 0 && idx + 1 < command.size)
        return command[idx + 1]
    }

    private fun mockRuntime(rootfs: File): LocalRuntimeInstaller.InstalledRuntime =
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
