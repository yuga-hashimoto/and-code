package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LocalTerminalLauncherTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun runtime(): LocalRuntimeInstaller.InstalledRuntime {
        val root = temporaryFolder.newFolder("runtime-root")
        return LocalRuntimeInstaller.InstalledRuntime(
            metadata = LocalRuntimeMetadata(version = "test", port = 0, installedAt = 0),
            commandSuite =
                EmbeddedCommandSuite.Paths(
                    home = root,
                    tmp = root,
                    nativeLibraryDirectory = root,
                    proot = File(root, "proot"),
                    loader = root,
                    loader32 = root,
                ),
            rootfs = File(root, "rootfs"),
            openCode = null,
        )
    }

    private fun command(
        startDirectory: String? = "/workspace/app",
        columns: Int = 60,
        rows: Int = 24,
    ): List<String> =
        LocalTerminalLauncher.command(
            runtime = runtime(),
            workspaceHostDir = File("/data/runtime/workspace"),
            startDirectory = startDirectory,
            columns = columns,
            rows = rows,
        )

    @Test
    fun `runs an interactive shell under a pty inside the sandbox`() {
        val command = command()

        assertTrue(command.first().endsWith("proot"))
        assertTrue("/data/runtime/workspace:/workspace" in command)
        val scriptIndex = command.indexOf("/usr/bin/script")
        assertTrue("script must provide the pty", scriptIndex > 0)
        assertEquals("-qefc", command[scriptIndex + 1])
        assertEquals("/dev/null", command.last())
        // The guest working directory is chosen by the script, so proot itself never fails on it.
        assertEquals("/root", command[command.indexOf("-w") + 1])
    }

    @Test
    fun `sizes the pty before the shell starts`() {
        val script = LocalTerminalLauncher.shellScript(startDirectory = null, columns = 57, rows = 31)

        assertTrue(script.startsWith("stty rows 31 cols 57"))
    }

    @Test
    fun `starts in the requested directory and falls back to home`() {
        val script = LocalTerminalLauncher.shellScript(startDirectory = "/workspace/my app", columns = 80, rows = 24)

        assertTrue(script.contains("cd '/workspace/my app' 2>/dev/null || cd /root"))
    }

    @Test
    fun `starts in home when no directory is given`() {
        val script = LocalTerminalLauncher.shellScript(startDirectory = null, columns = 80, rows = 24)

        assertTrue(script.contains("cd /root"))
        assertFalse(script.contains("cd '"))
    }

    @Test
    fun `quotes the directory so it cannot inject commands`() {
        val script =
            LocalTerminalLauncher.shellScript(
                startDirectory = "/workspace/it's; rm -rf /",
                columns = 80,
                rows = 24,
            )

        assertTrue(script.contains("cd '/workspace/it'\\''s; rm -rf /' 2>/dev/null || cd /root"))
    }

    @Test
    fun `hands the pty to a login shell`() {
        val script = LocalTerminalLauncher.shellScript(startDirectory = null, columns = 80, rows = 24)

        assertTrue(script.contains("exec bash -l") || script.contains("exec sh -l"))
        assertTrue(script.contains("command -v bash"))
    }

    @Test
    fun `keeps the pty size within sane bounds`() {
        val tiny = LocalTerminalLauncher.shellScript(startDirectory = null, columns = 2, rows = 1)
        val huge = LocalTerminalLauncher.shellScript(startDirectory = null, columns = 50_000, rows = 50_000)

        assertTrue(tiny.startsWith("stty rows ${LocalTerminalLauncher.MIN_ROWS} cols ${LocalTerminalLauncher.MIN_COLUMNS}"))
        assertTrue(huge.startsWith("stty rows ${LocalTerminalLauncher.MAX_ROWS} cols ${LocalTerminalLauncher.MAX_COLUMNS}"))
    }

    @Test
    fun `environment advertises a colour terminal in the sandbox`() {
        val environment = LocalTerminalLauncher.environment(runtime(), temporaryFolder.newFolder("proot-tmp"))

        assertEquals("xterm-256color", environment["TERM"])
        assertEquals("/root", environment["HOME"])
        assertEquals("C.UTF-8", environment["LANG"])
        assertTrue(environment.containsKey("PROOT_TMP_DIR"))
    }

    @Test
    fun `starts a resize helper on the given pipe before the shell`() {
        val script =
            LocalTerminalLauncher.shellScript(
                startDirectory = null,
                columns = 80,
                rows = 24,
                resizePipe = "/workspace/.andcode/terminal/abc.size",
            )

        val helper = script.indexOf("mkfifo '/workspace/.andcode/terminal/abc.size'")
        assertTrue(helper > script.indexOf("stty rows 24 cols 80"))
        assertTrue(helper < script.indexOf("exec bash -l"))
        assertTrue(script.contains("stty -F"))
        assertTrue("the helper leaves with the shell", script.contains("while kill -0"))
        assertTrue("it does not spin without its pipe", script.contains("abc.size' || exit"))
    }

    @Test
    fun `no resize helper without a pipe`() {
        val script = LocalTerminalLauncher.shellScript(startDirectory = null, columns = 80, rows = 24)

        assertFalse(script.contains("mkfifo"))
    }

    @Test
    fun `removes stale resize pipes but keeps live pipes and other files`() {
        val workspace = temporaryFolder.newFolder("workspace")
        val directory = File(workspace, LocalTerminalLauncher.RESIZE_PIPE_DIRECTORY).apply { mkdirs() }
        val live = File(directory, "open.size").apply { createNewFile() }
        val stale = File(directory, "stale.size").apply { createNewFile() }
        val foreign = File(directory, "notes.txt").apply { createNewFile() }
        val directoryNamedLikeAPipe = File(directory, "nested.size").apply { mkdirs() }

        val removed = LocalTerminalLauncher.removeStaleResizePipes(workspace, keep = setOf(live))

        assertEquals(1, removed)
        assertTrue(live.isFile)
        assertFalse(stale.exists())
        assertTrue(foreign.isFile)
        assertTrue(directoryNamedLikeAPipe.isDirectory)
    }

    @Test
    fun `stale pipe cleanup does not follow a terminal directory linked out of the workspace`() {
        val workspace = temporaryFolder.newFolder("linked-workspace")
        val outside = temporaryFolder.newFolder("outside")
        val victim = File(outside, "keep.size").apply { createNewFile() }
        val directory = File(workspace, LocalTerminalLauncher.RESIZE_PIPE_DIRECTORY)
        directory.parentFile?.mkdirs()
        java.nio.file.Files.createSymbolicLink(directory.toPath(), outside.toPath())

        assertEquals(0, LocalTerminalLauncher.removeStaleResizePipes(workspace))
        assertTrue(victim.isFile)
    }

    @Test
    fun `stale pipe cleanup tolerates a workspace without a terminal directory`() {
        val workspace = temporaryFolder.newFolder("empty-workspace")

        assertEquals(0, LocalTerminalLauncher.removeStaleResizePipes(workspace))
    }

    @Test
    fun `environment keeps Claude Code on the inline renderer`() {
        val environment = LocalTerminalLauncher.environment(runtime(), temporaryFolder.newFolder("proot-tmp"))

        assertEquals("1", environment["CLAUDE_CODE_DISABLE_ALTERNATE_SCREEN"])
    }

    @Test
    fun `installs the shell profile once and repairs a changed one`() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val profile = File(rootfs, LocalTerminalLauncher.SHELL_PROFILE_PATH)

        LocalTerminalLauncher.installShellProfile(rootfs)
        assertEquals(LocalTerminalLauncher.SHELL_PROFILE, profile.readText())
        val written = profile.lastModified()

        LocalTerminalLauncher.installShellProfile(rootfs)
        assertEquals(written, profile.lastModified())

        profile.writeText("stale")
        LocalTerminalLauncher.installShellProfile(rootfs)
        assertEquals(LocalTerminalLauncher.SHELL_PROFILE, profile.readText())
        assertEquals(listOf(profile.name), profile.parentFile!!.list()!!.toList())
    }

    @Test
    fun `does not write the shell profile through a profile directory linked out of the rootfs`() {
        val rootfs = temporaryFolder.newFolder("linked-rootfs")
        val outside = temporaryFolder.newFolder("outside-profile")
        val directory = File(rootfs, LocalTerminalLauncher.SHELL_PROFILE_PATH).parentFile!!
        directory.parentFile?.mkdirs()
        java.nio.file.Files.createSymbolicLink(directory.toPath(), outside.toPath())

        LocalTerminalLauncher.installShellProfile(rootfs)

        assertEquals(emptyList<String>(), outside.list()!!.toList())
    }

    @Test
    fun `installing the shell profile writes through no link left in its directory`() {
        val rootfs = temporaryFolder.newFolder("link-files-rootfs")
        val outside = temporaryFolder.newFolder("outside-files")
        val profile = File(rootfs, LocalTerminalLauncher.SHELL_PROFILE_PATH)
        profile.parentFile!!.mkdirs()
        val victims =
            listOf(profile, File(profile.parentFile, ".${profile.name}.partial")).map { link ->
                File(outside, link.name).apply {
                    writeText("keep")
                    java.nio.file.Files.createSymbolicLink(link.toPath(), toPath())
                }
            }

        LocalTerminalLauncher.installShellProfile(rootfs)

        assertEquals(listOf("keep", "keep"), victims.map { it.readText() })
        assertFalse(java.nio.file.Files.isSymbolicLink(profile.toPath()))
        assertEquals(LocalTerminalLauncher.SHELL_PROFILE, profile.readText())
    }

    /** Runs `codex <arguments>` through the profile in a shell, against a stub that prints its arguments. */
    private fun codexThroughProfile(
        arguments: String,
        interactive: Boolean = true,
        setup: String = "",
    ): String {
        val directory = temporaryFolder.newFolder()
        val profile = File(directory, "profile.sh").apply { writeText(LocalTerminalLauncher.SHELL_PROFILE) }
        File(directory, "codex").apply {
            writeText("#!/bin/sh\necho \"\$*\"\n")
            setExecutable(true)
        }
        val shell = if (interactive) listOf("sh", "-i", "-c") else listOf("sh", "-c")
        val process =
            ProcessBuilder(shell + "$setup. '${profile.path}'; codex $arguments")
                .apply { environment()["PATH"] = "${directory.path}:${environment()["PATH"]}" }
                .redirectError(File(directory, "stderr"))
                .start()
        // Nothing more is typed: an interactive shell that did not finish the command would otherwise wait.
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText().trim()
        process.waitFor()
        return output
    }

    @Test
    fun `profile runs interactive codex in-process and inline`() {
        assertEquals("--no-daemon --no-alt-screen", codexThroughProfile(""))
        assertEquals("--no-daemon --no-alt-screen resume abc", codexThroughProfile("resume abc"))
        assertEquals("--no-alt-screen resume --no-daemon abc", codexThroughProfile("resume --no-daemon abc"))
        assertEquals("--no-daemon --no-alt-screen", codexThroughProfile("--no-alt-screen"))
        assertEquals("--no-alt-screen --remote ws://host", codexThroughProfile("--remote ws://host"))
        assertEquals("queue --message hi", codexThroughProfile("queue --message hi"))
    }

    @Test
    fun `profile runs a bare codex in a shell that rejects unset variables`() {
        assertEquals("--no-daemon --no-alt-screen", codexThroughProfile("", setup = "set -u; "))
    }

    @Test
    fun `profile leaves codex alone outside interactive shells`() {
        assertEquals("exec hi", codexThroughProfile("exec hi", interactive = false))
    }
}
