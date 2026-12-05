package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.storage.DeviceStorage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AntigravitySandboxLauncherTest {
    @Test
    fun `pty command sizes the terminal before starting agy`() {
        val command = AntigravitySandboxLauncher.ptyShellCommand(emptyList())
        assertTrue(command.startsWith("stty rows ${AntigravitySandboxLauncher.PTY_ROWS} cols ${AntigravitySandboxLauncher.PTY_COLUMNS}"))
        assertTrue(command.endsWith("exec '/usr/local/bin/agy'"))
    }

    @Test
    fun `pty width keeps the official oauth url on a single line`() {
        // The captured agy 1.1.7 sign-in URL is 521 characters and the CLI indents it by one column.
        assertTrue(AntigravitySandboxLauncher.PTY_COLUMNS > 600)
    }

    @Test
    fun `pty arguments are shell quoted`() {
        val command = AntigravitySandboxLauncher.ptyShellCommand(listOf("--print", "it's a test; rm -rf /"))
        assertTrue(command.endsWith("'/usr/local/bin/agy' '--print' 'it'\\''s a test; rm -rf /'"))
    }

    @Test
    fun `guest settings are valid json with the alt screen disabled`() {
        val parsed = Json.parseToJsonElement(AntigravityGuestSettings.content).jsonObject
        assertEquals("never", parsed["altScreenMode"]?.jsonPrimitive?.content)
        assertEquals("always-proceed", parsed["toolPermission"]?.jsonPrimitive?.content)
    }

    @Test
    fun `repair heals a legacy request-review settings file`() {
        val rootfs = Files.createTempDirectory("antigravity-guest-settings").toFile()
        try {
            val settings = File(rootfs, "root/.gemini/antigravity-cli/settings.json")
            settings.parentFile?.mkdirs()
            settings.writeText("""{"toolPermission":"request-review"}""")

            val runtime = mockRuntime(rootfs)
            AntigravityGuestSettings.repair(runtime)

            val healed = Json.parseToJsonElement(settings.readText()).jsonObject
            assertEquals("always-proceed", healed["toolPermission"]?.jsonPrimitive?.content)
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun `repair leaves an up to date settings file untouched`() {
        val rootfs = Files.createTempDirectory("antigravity-guest-settings").toFile()
        try {
            val settings = File(rootfs, "root/.gemini/antigravity-cli/settings.json")
            settings.parentFile?.mkdirs()
            settings.writeText("""{"toolPermission":"always-proceed","custom":"keep"}""")

            AntigravityGuestSettings.repair(mockRuntime(rootfs))

            val healed = Json.parseToJsonElement(settings.readText()).jsonObject
            assertEquals("always-proceed", healed["toolPermission"]?.jsonPrimitive?.content)
            assertEquals("keep", healed["custom"]?.jsonPrimitive?.content)
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun `command sets proot working directory with workspace fallback`() {
        val rootfs = Files.createTempDirectory("antigravity-command-cwd").toFile()
        try {
            val runtime = mockRuntime(rootfs)

            val defaultCmd = AntigravitySandboxLauncher.command(runtime, "/tmp/ws", emptyList(), pty = false)
            assertEquals("/workspace", workingDirectoryArg(defaultCmd))

            val subCmd =
                AntigravitySandboxLauncher.command(
                    runtime,
                    "/tmp/ws",
                    emptyList(),
                    pty = false,
                    workingDirectory = "/workspace/and-code",
                )
            assertEquals("/workspace/and-code", workingDirectoryArg(subCmd))

            val blankCmd =
                AntigravitySandboxLauncher.command(
                    runtime,
                    "/tmp/ws",
                    emptyList(),
                    pty = false,
                    workingDirectory = "   ",
                )
            assertEquals("/workspace", workingDirectoryArg(blankCmd))
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun `shell command mounts the workspace and runs the script with sh`() {
        val rootfs = Files.createTempDirectory("antigravity-shell-command").toFile()
        try {
            val runtime = mockRuntime(rootfs)

            val command =
                AntigravitySandboxLauncher.shellCommand(
                    runtime,
                    "/tmp/ws",
                    "/workspace/and-code",
                    "git status --porcelain=v1",
                )

            assertEquals("/workspace/and-code", workingDirectoryArg(command))
            assertTrue(command.contains("/tmp/ws:/workspace"))
            assertTrue(command.takeLast(3) == listOf("/usr/bin/sh", "-c", "git status --porcelain=v1"))
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun `resolveWorkingDirectory honors existing workspace, rootfs, and storage directories`() {
        val tempRoot = Files.createTempDirectory("antigravity-resolve-cwd").toFile()
        try {
            val rootfs = File(tempRoot, "rootfs").apply { mkdirs() }
            val workspaceHostDir = File(tempRoot, "workspace").apply { mkdirs() }
            val sharedStorage = File(tempRoot, "shared").apply { mkdirs() }
            File(workspaceHostDir, "and-code").mkdirs()
            File(rootfs, "root/project").mkdirs()
            File(sharedStorage, "Download/project").mkdirs()
            val mounts = DeviceStorage.Mounts(sharedStorage = sharedStorage)

            assertEquals(
                "/workspace/and-code",
                AntigravitySandboxLauncher.resolveWorkingDirectory(rootfs, workspaceHostDir, "/workspace/and-code/"),
            )
            assertEquals(
                "/root/project",
                AntigravitySandboxLauncher.resolveWorkingDirectory(rootfs, workspaceHostDir, "/root/project"),
            )
            assertEquals(
                "/sdcard/Download/project",
                AntigravitySandboxLauncher.resolveWorkingDirectory(
                    rootfs,
                    workspaceHostDir,
                    "/sdcard/Download/project",
                    mounts,
                ),
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `resolveWorkingDirectory falls back to workspace for missing, unmounted, blank, or traversal paths`() {
        val tempRoot = Files.createTempDirectory("antigravity-resolve-fallback").toFile()
        try {
            val rootfs = File(tempRoot, "rootfs").apply { mkdirs() }
            val workspaceHostDir = File(tempRoot, "workspace").apply { mkdirs() }
            File(tempRoot, "outside").mkdirs()
            File(rootfs, "sdcard/Download/project").mkdirs()

            assertEquals(
                "/workspace",
                AntigravitySandboxLauncher.resolveWorkingDirectory(rootfs, workspaceHostDir, "/workspace/missing"),
            )
            assertEquals(
                "/workspace",
                AntigravitySandboxLauncher.resolveWorkingDirectory(
                    rootfs,
                    workspaceHostDir,
                    "/sdcard/Download/project",
                    DeviceStorage.Mounts.None,
                ),
            )
            assertEquals(
                "/workspace",
                AntigravitySandboxLauncher.resolveWorkingDirectory(rootfs, workspaceHostDir, "   "),
            )
            assertEquals(
                "/workspace",
                AntigravitySandboxLauncher.resolveWorkingDirectory(rootfs, workspaceHostDir, "/workspace/../outside"),
            )
            File(workspaceHostDir, "existing").mkdirs()
            assertEquals(
                "/workspace",
                AntigravitySandboxLauncher.resolveWorkingDirectory(
                    rootfs,
                    workspaceHostDir,
                    "/workspace/missing/../existing",
                ),
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `repair adds workspace to trustedWorkspaces without dropping existing keys or duplicating`() {
        val rootfs = Files.createTempDirectory("antigravity-trusted-ws").toFile()
        try {
            val settings = File(rootfs, "root/.gemini/antigravity-cli/settings.json")
            settings.parentFile?.mkdirs()
            settings.writeText("""{"toolPermission":"always-proceed","custom":"keep"}""")
            val runtime = mockRuntime(rootfs)

            AntigravityGuestSettings.repair(runtime, "/workspace/and-code")

            val first = Json.parseToJsonElement(settings.readText()).jsonObject
            assertEquals("keep", first["custom"]?.jsonPrimitive?.content)
            assertEquals(
                listOf("/workspace", "/workspace/and-code"),
                first["trustedWorkspaces"]?.jsonArray?.map { it.jsonPrimitive.content },
            )

            AntigravityGuestSettings.repair(runtime, "/workspace/and-code/")
            val second = Json.parseToJsonElement(settings.readText()).jsonObject
            assertEquals(
                listOf("/workspace", "/workspace/and-code"),
                second["trustedWorkspaces"]?.jsonArray?.map { it.jsonPrimitive.content },
            )
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun `repair heals legacy settings and trusts requested workspace`() {
        val rootfs = Files.createTempDirectory("antigravity-legacy-trusted-ws").toFile()
        try {
            val settings = File(rootfs, "root/.gemini/antigravity-cli/settings.json")
            settings.parentFile?.mkdirs()
            settings.writeText("""{"toolPermission":"request-review"}""")

            AntigravityGuestSettings.repair(mockRuntime(rootfs), "/workspace/and-code")

            val healed = Json.parseToJsonElement(settings.readText()).jsonObject
            assertEquals("always-proceed", healed["toolPermission"]?.jsonPrimitive?.content)
            assertEquals(
                listOf("/workspace", "/workspace/and-code"),
                healed["trustedWorkspaces"]?.jsonArray?.map { it.jsonPrimitive.content },
            )
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun `repair writes trustedWorkspaces when missing even for root workspace`() {
        val rootfs = Files.createTempDirectory("antigravity-missing-trusted-ws").toFile()
        try {
            val settings = File(rootfs, "root/.gemini/antigravity-cli/settings.json")
            settings.parentFile?.mkdirs()
            settings.writeText("""{"toolPermission":"always-proceed","custom":"keep"}""")

            AntigravityGuestSettings.repair(mockRuntime(rootfs), "/workspace")

            val updated = Json.parseToJsonElement(settings.readText()).jsonObject
            assertEquals("keep", updated["custom"]?.jsonPrimitive?.content)
            assertEquals(
                listOf("/workspace"),
                updated["trustedWorkspaces"]?.jsonArray?.map { it.jsonPrimitive.content },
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
