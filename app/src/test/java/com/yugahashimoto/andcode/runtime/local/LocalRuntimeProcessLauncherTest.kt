package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LocalRuntimeProcessLauncherTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `a metered network turns off the models catalog and language server downloads`() {
        val environment =
            localRuntimeEnvironment(
                suiteEnvironment = emptyMap(),
                prootTmp = File("/android/proot-tmp"),
                meteredNetwork = true,
            )

        assertEquals("true", environment["OPENCODE_DISABLE_MODELS_FETCH"])
        assertEquals("true", environment["OPENCODE_DISABLE_LSP_DOWNLOAD"])
    }

    @Test
    fun `OpenCode 2 keeps its todo tool on`() {
        val environment = localRuntimeEnvironment(suiteEnvironment = emptyMap(), prootTmp = File("/android/proot-tmp"))

        assertEquals("todo", environment["OPENCODE_FLAGS"])
    }

    @Test
    fun `guest environment exposes Alpine tools and root home`() {
        val environment =
            localRuntimeEnvironment(
                suiteEnvironment =
                    mapOf(
                        "LD_LIBRARY_PATH" to "/native/lib",
                        "PATH" to "/system/bin",
                        "HOME" to "/android/home",
                    ),
                prootTmp = File("/android/proot-tmp"),
            )

        assertEquals("/root", environment["HOME"])
        assertEquals(
            "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/system/bin:/system/xbin",
            environment["PATH"],
        )
        assertEquals("/usr/lib/jvm/java-17-openjdk", environment["JAVA_HOME"])
        assertEquals("/tmp", environment["TMPDIR"])
        assertEquals("/root/.config", environment["XDG_CONFIG_HOME"])
        assertEquals("/android/proot-tmp", environment["PROOT_TMP_DIR"])
        assertEquals("/native/lib", environment["LD_LIBRARY_PATH"])
        assertTrue(environment["OPENCODE_DISABLE_AUTOUPDATE"] == "true")
        // Off by default (Wi-Fi), so OpenCode still refreshes its model catalog.
        assertFalse(environment.containsKey("OPENCODE_DISABLE_MODELS_FETCH"))
        assertFalse(environment.containsKey("OPENCODE_DISABLE_LSP_DOWNLOAD"))
        // The second path is the selected system-prompt preset. Only the path is fixed here, at
        // launch; OpenCode re-reads the file's content per turn, which is what lets a preset switch
        // take effect without a restart - see applyOpenCodeSystemPrompt.
        assertEquals(
            "{\"instructions\":[\"/root/.config/opencode/and-code-context.md\"," +
                "\"/root/.config/opencode/and-code-system-prompt.md\"]}",
            environment["OPENCODE_CONFIG_CONTENT"],
        )
    }

    @Test
    fun `guest agent context is copied to each agent's instruction path`() {
        val rootfs = temporaryFolder.newFolder("rootfs")

        installAndCodeAgentContext(rootfs, AGENT_CONTEXT_FIXTURE.toByteArray())

        listOf(
            "root/.config/opencode/and-code-context.md",
            "root/.claude/CLAUDE.md",
            "root/.gemini/GEMINI.md",
            "root/.codex/AGENTS.md",
        ).forEach { relativePath ->
            val context = File(rootfs, relativePath).readText()
            assertEquals(AGENT_CONTEXT_FIXTURE, context)
        }
    }

    @Test
    fun `user instructions are appended to every agent's context`() {
        val rootfs = temporaryFolder.newFolder("rootfs-user-instructions")

        installAndCodeAgentContext(
            rootfs,
            AGENT_CONTEXT_FIXTURE.toByteArray(),
            userInstructions = "Always answer in Japanese.",
        )

        val expected = "$AGENT_CONTEXT_FIXTURE\n\n## User instructions\n\nAlways answer in Japanese.\n"
        listOf(
            "root/.config/opencode/and-code-context.md",
            "root/.claude/CLAUDE.md",
            "root/.gemini/GEMINI.md",
            "root/.codex/AGENTS.md",
        ).forEach { relativePath ->
            assertEquals(expected, File(rootfs, relativePath).readText())
        }
    }

    @Test
    fun `blank user instructions leave the bundled context untouched`() {
        val rootfs = temporaryFolder.newFolder("rootfs-blank-user-instructions")

        installAndCodeAgentContext(
            rootfs,
            AGENT_CONTEXT_FIXTURE.toByteArray(),
            userInstructions = "   \n  ",
        )

        assertEquals(AGENT_CONTEXT_FIXTURE, File(rootfs, "root/.claude/CLAUDE.md").readText())
    }

    @Test
    fun `clearing user instructions restores the bundled context`() {
        val rootfs = temporaryFolder.newFolder("rootfs-cleared-user-instructions")

        installAndCodeAgentContext(rootfs, AGENT_CONTEXT_FIXTURE.toByteArray(), "Old rule.")
        installAndCodeAgentContext(rootfs, AGENT_CONTEXT_FIXTURE.toByteArray(), "")

        assertEquals(AGENT_CONTEXT_FIXTURE, File(rootfs, "root/.claude/CLAUDE.md").readText())
        assertEquals(AGENT_CONTEXT_FIXTURE, File(rootfs, "root/.codex/AGENTS.md").readText())
    }

    @Test
    fun `user edits to an instructions file survive a later context refresh`() {
        val rootfs = temporaryFolder.newFolder("rootfs-user-edit")

        installAndCodeAgentContext(rootfs, AGENT_CONTEXT_FIXTURE.toByteArray())

        val claudeMd = File(rootfs, "root/.claude/CLAUDE.md")
        val customInstructions = "Always use 4-space indentation and write tests first."
        claudeMd.writeText(customInstructions)

        // A later runtime start (e.g. bundled context text changes, or the same context is
        // simply re-ensured) must not stomp the user's edit.
        installAndCodeAgentContext(rootfs, (AGENT_CONTEXT_FIXTURE + "\nExtra default line.").toByteArray())

        assertEquals(customInstructions, claudeMd.readText())
    }

    @Test
    fun `untouched instructions files still pick up bundled context updates`() {
        val rootfs = temporaryFolder.newFolder("rootfs-untouched")

        installAndCodeAgentContext(rootfs, AGENT_CONTEXT_FIXTURE.toByteArray())

        val updatedFixture = "$AGENT_CONTEXT_FIXTURE\nExtra default line."
        installAndCodeAgentContext(rootfs, updatedFixture.toByteArray())

        listOf(
            "root/.config/opencode/and-code-context.md",
            "root/.claude/CLAUDE.md",
            "root/.gemini/GEMINI.md",
            "root/.codex/AGENTS.md",
        ).forEach { relativePath ->
            assertEquals(updatedFixture, File(rootfs, relativePath).readText())
        }
    }

    @Test
    fun `symlinked instructions path outside rootfs is left alone`() {
        val rootfs = temporaryFolder.newFolder("rootfs-symlink")
        val outsideTarget = temporaryFolder.newFile("outside-secret.txt")
        val originalContent = "do not touch"
        outsideTarget.writeText(originalContent)

        // Simulate an agent (or malicious content it wrote) replacing the CLAUDE.md path with a
        // symlink pointing outside the rootfs, before AndCode's own copy logic runs.
        val claudeMd = File(rootfs, "root/.claude/CLAUDE.md")
        claudeMd.parentFile.mkdirs()
        java.nio.file.Files.createSymbolicLink(claudeMd.toPath(), outsideTarget.toPath())

        installAndCodeAgentContext(rootfs, AGENT_CONTEXT_FIXTURE.toByteArray())

        assertEquals(originalContent, outsideTarget.readText())
    }

    @Test
    fun `dangling symlinked instructions path outside rootfs is left alone`() {
        val rootfs = temporaryFolder.newFolder("rootfs-dangling-symlink")
        val outsideDir = temporaryFolder.newFolder("outside-dangling")
        val outsideTarget = File(outsideDir, "missing.txt")

        // Simulate an agent replacing the GEMINI.md path with a symlink pointing outside the
        // rootfs at a target that does not exist yet. File.canonicalFile can't realpath a
        // nonexistent final component, so it falls back to the link's own (in-rootfs) path,
        // which must not be mistaken for "nothing there yet".
        val geminiMd = File(rootfs, "root/.gemini/GEMINI.md")
        geminiMd.parentFile.mkdirs()
        java.nio.file.Files.createSymbolicLink(geminiMd.toPath(), outsideTarget.toPath())

        installAndCodeAgentContext(rootfs, AGENT_CONTEXT_FIXTURE.toByteArray())

        assertFalse(outsideTarget.exists())
    }

    @Test
    fun `instructions path replaced with a directory does not crash and is left alone`() {
        val rootfs = temporaryFolder.newFolder("rootfs-directory")

        // Simulate an agent replacing CLAUDE.md with a directory before AndCode's copy logic
        // runs. isFile is false for a directory, so the old code treated it as "nothing there
        // yet" and crashed trying to copyTo() over it.
        val claudeMd = File(rootfs, "root/.claude/CLAUDE.md")
        claudeMd.mkdirs()

        installAndCodeAgentContext(rootfs, AGENT_CONTEXT_FIXTURE.toByteArray())

        assertTrue(claudeMd.isDirectory)
        assertEquals(
            AGENT_CONTEXT_FIXTURE,
            File(rootfs, "root/.gemini/GEMINI.md").readText(),
        )
    }

    @Test
    fun `written-hashes sidecar replaced with a directory does not stop instructions from installing`() {
        val rootfs = temporaryFolder.newFolder("rootfs-sidecar-directory")

        // Simulate an agent replacing the written-hashes sidecar path with a directory before
        // AndCode's install logic runs. The sidecar being unmanageable must degrade to "no
        // recorded hashes" rather than aborting the whole install.
        val sidecar = File(rootfs, "root/.config/and-code/agent-context-written.tsv")
        sidecar.mkdirs()

        installAndCodeAgentContext(rootfs, AGENT_CONTEXT_FIXTURE.toByteArray())

        listOf(
            "root/.config/opencode/and-code-context.md",
            "root/.claude/CLAUDE.md",
            "root/.gemini/GEMINI.md",
            "root/.codex/AGENTS.md",
        ).forEach { relativePath ->
            assertEquals(AGENT_CONTEXT_FIXTURE, File(rootfs, relativePath).readText())
        }
        assertTrue(sidecar.isDirectory)
    }

    @Test
    fun `written-hashes sidecar replaced with a symlink does not stop instructions from installing`() {
        val rootfs = temporaryFolder.newFolder("rootfs-sidecar-symlink")
        val outsideTarget = temporaryFolder.newFile("outside-sidecar.tsv")
        val originalContent = "do not touch"
        outsideTarget.writeText(originalContent)

        val sidecar = File(rootfs, "root/.config/and-code/agent-context-written.tsv")
        sidecar.parentFile.mkdirs()
        java.nio.file.Files.createSymbolicLink(sidecar.toPath(), outsideTarget.toPath())

        installAndCodeAgentContext(rootfs, AGENT_CONTEXT_FIXTURE.toByteArray())

        listOf(
            "root/.config/opencode/and-code-context.md",
            "root/.claude/CLAUDE.md",
            "root/.gemini/GEMINI.md",
            "root/.codex/AGENTS.md",
        ).forEach { relativePath ->
            assertEquals(AGENT_CONTEXT_FIXTURE, File(rootfs, relativePath).readText())
        }
        assertEquals(originalContent, outsideTarget.readText())
    }

    @Test
    fun `staged source path replaced with a directory does not stop instructions from installing`() {
        val rootfs = temporaryFolder.newFolder("rootfs-source-directory")

        // Simulate an agent replacing the staged source path with a directory. The blurb hash is
        // computed from the in-memory bytes, and targets are written from those bytes directly,
        // so installing the instruction files must not depend on the staging copy at all.
        val source = File(rootfs, "root/.config/and-code/agent-context.md")
        source.mkdirs()

        installAndCodeAgentContext(rootfs, AGENT_CONTEXT_FIXTURE.toByteArray())

        listOf(
            "root/.config/opencode/and-code-context.md",
            "root/.claude/CLAUDE.md",
            "root/.gemini/GEMINI.md",
            "root/.codex/AGENTS.md",
        ).forEach { relativePath ->
            assertEquals(AGENT_CONTEXT_FIXTURE, File(rootfs, relativePath).readText())
        }
        assertTrue(source.isDirectory)
    }

    @Test
    fun `staged source path replaced with a symlink does not stop instructions from installing`() {
        val rootfs = temporaryFolder.newFolder("rootfs-source-symlink")
        val outsideTarget = temporaryFolder.newFile("outside-source.md")
        val originalContent = "do not touch"
        outsideTarget.writeText(originalContent)

        val source = File(rootfs, "root/.config/and-code/agent-context.md")
        source.parentFile.mkdirs()
        java.nio.file.Files.createSymbolicLink(source.toPath(), outsideTarget.toPath())

        installAndCodeAgentContext(rootfs, AGENT_CONTEXT_FIXTURE.toByteArray())

        listOf(
            "root/.config/opencode/and-code-context.md",
            "root/.claude/CLAUDE.md",
            "root/.gemini/GEMINI.md",
            "root/.codex/AGENTS.md",
        ).forEach { relativePath ->
            assertEquals(AGENT_CONTEXT_FIXTURE, File(rootfs, relativePath).readText())
        }
        assertEquals(originalContent, outsideTarget.readText())
    }

    @Test
    fun `one target that cannot be written does not stop the others from installing`() {
        val rootfs = temporaryFolder.newFolder("rootfs-target-unwritable")

        // Simulate an agent replacing CLAUDE.md's parent directory with a regular file before
        // AndCode's install logic runs. manageablePathOrNull still admits the target (it doesn't
        // exist yet, and canonicalization of a missing leaf under an existing non-directory
        // succeeds lexically), but mkdirs() on the parent then fails and writeBytes() throws
        // FileSystemException (an IOException) because ".claude" is not a directory. That must
        // skip only this target, not the other agents' instruction files.
        val claudeDir = File(rootfs, "root/.claude")
        claudeDir.parentFile.mkdirs()
        claudeDir.writeText("not a directory")

        installAndCodeAgentContext(rootfs, AGENT_CONTEXT_FIXTURE.toByteArray())

        listOf(
            "root/.config/opencode/and-code-context.md",
            "root/.gemini/GEMINI.md",
            "root/.codex/AGENTS.md",
        ).forEach { relativePath ->
            assertEquals(AGENT_CONTEXT_FIXTURE, File(rootfs, relativePath).readText())
        }
        assertTrue("the parent-as-file must be left untouched", claudeDir.isFile)
        assertEquals("not a directory", claudeDir.readText())

        val sidecar = File(rootfs, "root/.config/and-code/agent-context-written.tsv")
        val recordedPaths = sidecar.readLines().map { it.substringBefore('\t') }
        assertTrue(
            "opencode's hash must be recorded as written",
            "root/.config/opencode/and-code-context.md" in recordedPaths,
        )
        assertTrue(
            "gemini's hash must be recorded as written",
            "root/.gemini/GEMINI.md" in recordedPaths,
        )
        assertTrue(
            "codex's hash must be recorded as written",
            "root/.codex/AGENTS.md" in recordedPaths,
        )
        assertFalse(
            "the failed CLAUDE.md write must not be recorded as successfully written",
            "root/.claude/CLAUDE.md" in recordedPaths,
        )
    }

    @Test
    fun `an oversized written-hashes sidecar is ignored rather than read into memory`() {
        val rootfs = temporaryFolder.newFolder("rootfs-huge-sidecar")

        // The sidecar lives in the guest filesystem, so an agent can grow it without bound.
        // Reading one of those whole would risk an OutOfMemoryError during runtime startup, which
        // no IOException handler would catch - so anything past the cap is ignored outright and
        // the install proceeds as if there were no recorded history at all.
        val sidecar = File(rootfs, "root/.config/and-code/agent-context-written.tsv")
        sidecar.parentFile.mkdirs()
        sidecar.writeText("root/.claude/CLAUDE.md\t${"0".repeat(200_000)}\n")

        installAndCodeAgentContext(rootfs, AGENT_CONTEXT_FIXTURE.toByteArray())

        listOf(
            "root/.config/opencode/and-code-context.md",
            "root/.claude/CLAUDE.md",
            "root/.gemini/GEMINI.md",
            "root/.codex/AGENTS.md",
        ).forEach { relativePath ->
            assertEquals(AGENT_CONTEXT_FIXTURE, File(rootfs, relativePath).readText())
        }
    }

    @Test
    fun `unknown keys in the written-hashes sidecar are not carried over`() {
        val rootfs = temporaryFolder.newFolder("rootfs-junk-sidecar")

        // Only paths AndCode actually manages are read back, so junk a guest wrote into the
        // sidecar can neither grow the map nor survive into the next persisted copy.
        val sidecar = File(rootfs, "root/.config/and-code/agent-context-written.tsv")
        sidecar.parentFile.mkdirs()
        sidecar.writeText("root/somewhere/else.md\tdeadbeef\nnot-a-tsv-line\n")

        installAndCodeAgentContext(rootfs, AGENT_CONTEXT_FIXTURE.toByteArray())

        listOf(
            "root/.config/opencode/and-code-context.md",
            "root/.claude/CLAUDE.md",
            "root/.gemini/GEMINI.md",
            "root/.codex/AGENTS.md",
        ).forEach { relativePath ->
            assertEquals(AGENT_CONTEXT_FIXTURE, File(rootfs, relativePath).readText())
        }
        val recordedPaths = sidecar.readLines().map { it.substringBefore('\t') }.toSet()
        assertEquals(
            setOf(
                "root/.config/opencode/and-code-context.md",
                "root/.claude/CLAUDE.md",
                "root/.gemini/GEMINI.md",
                "root/.codex/AGENTS.md",
            ),
            recordedPaths,
        )
    }

    private companion object {
        const val AGENT_CONTEXT_FIXTURE =
            "You are running inside and-code (AndCode), a native Android application.\n" +
                "This is an Android/PRoot environment with a /workspace mount."
    }

    @Test
    fun `guest PATH includes Android system directories for am pm input access`() {
        val environment =
            localRuntimeEnvironment(
                suiteEnvironment = emptyMap(),
                prootTmp = File("/android/proot-tmp"),
            )

        val path = environment["PATH"]!!
        val entries = path.split(":")
        assertTrue("PATH must contain /system/bin", "/system/bin" in entries)
        assertTrue("PATH must contain /system/xbin", "/system/xbin" in entries)
        assertTrue(
            "Alpine paths must precede Android system paths",
            entries.indexOf("/usr/local/bin") < entries.indexOf("/system/bin"),
        )
    }

    @Test
    fun `guest environment passes GitHub token only to the running local process`() {
        val environment =
            localRuntimeEnvironment(
                suiteEnvironment = emptyMap(),
                prootTmp = File("/android/proot-tmp"),
                githubToken = "token-from-encrypted-store",
            )

        assertEquals("token-from-encrypted-store", environment["OPENCODE_GITHUB_TOKEN"])
    }

    @Test
    fun `process tree termination order is children before parent`() {
        val children =
            mapOf(
                10L to listOf(11L, 12L),
                11L to listOf(13L),
                12L to emptyList(),
                13L to emptyList(),
            )

        assertEquals(
            listOf(13L, 11L, 12L, 10L),
            processTreePostOrder(10L) { children[it].orEmpty() },
        )
    }

    @Test
    fun `finds managed proot roots by runtime directory marker`() {
        val procRoot = temporaryFolder.newFolder("proc")
        val runtimeDirectory = File("/data/user/0/com.yugahashimoto.andcode/files/runtime")
        procRoot.resolve("100/cmdline").apply {
            parentFile.mkdirs()
            writeText(
                "${EmbeddedCommandSuite.PROOT_LIBRARY_NAME}\u0000-r\u0000" +
                    runtimeDirectory.resolve("environment/rootfs").path,
            )
        }
        procRoot.resolve("101/cmdline").apply {
            parentFile.mkdirs()
            writeText("opencode\u0000serve\u0000--port\u00004097")
        }
        procRoot.resolve("200/cmdline").apply {
            parentFile.mkdirs()
            writeText("unrelated")
        }

        assertEquals(
            listOf(100L),
            findManagedRuntimeRootPids(runtimeDirectory, procRoot),
        )
    }

    @Test
    fun `finds only managed roots whose argv contains the required exact argument`() {
        val procRoot = temporaryFolder.newFolder("proc-required-argument")
        val runtimeDirectory = File("/data/user/0/com.yugahashimoto.andcode/files/runtime")

        fun process(vararg arguments: String) {
            procRoot.resolve("${arguments.first()}/cmdline").apply {
                parentFile.mkdirs()
                writeText(
                    buildList {
                        add(EmbeddedCommandSuite.PROOT_LIBRARY_NAME)
                        add("-r")
                        add(runtimeDirectory.resolve("environment/rootfs").path)
                        addAll(arguments.drop(1))
                    }.joinToString("\u0000", postfix = "\u0000"),
                )
            }
        }
        process("400", "/usr/local/bin/opencode", "--print-logs", "acp")
        process("401", "/usr/local/bin/codex", "exec")
        process("402", "/workspace/prompt.txt", "--text=run /usr/local/bin/opencode next")

        assertEquals(
            listOf(400L),
            findManagedRuntimeRootPids(
                runtimeDirectory = runtimeDirectory,
                procRoot = procRoot,
                requiredArgument = "/usr/local/bin/opencode",
            ),
        )
    }

    @Test
    fun `a residual sweep with no tracked process signals only opencode roots`() {
        val runtimeDirectory = temporaryFolder.newFolder("residual-runtime")
        val procRoot = temporaryFolder.newFolder("proc-residual")

        fun process(
            pid: Int,
            vararg arguments: String,
        ) {
            procRoot.resolve("$pid/cmdline").apply {
                parentFile.mkdirs()
                writeText(
                    buildList {
                        add(EmbeddedCommandSuite.PROOT_LIBRARY_NAME)
                        add("-r")
                        add(runtimeDirectory.resolve("environment/rootfs").absolutePath)
                        addAll(arguments)
                    }.joinToString("\u0000", postfix = "\u0000"),
                )
            }
        }
        process(500, "/usr/local/bin/opencode", "--print-logs", "acp")
        procRoot.resolve("500/status").apply {
            parentFile.mkdirs()
            writeText("Name:\topencode\nPPid:\t1\n")
        }
        process(501, "/usr/local/bin/codex", "exec", "--json")
        process(502, "node", "/workspace/opencode-helper.js")
        // The OpenCode child tree, including an MCP server it spawned, is signalled child-first.
        procRoot.resolve("503/status").apply {
            parentFile.mkdirs()
            writeText("Name:\tpython\nPPid:\t500\n")
        }
        procRoot.resolve("503/cmdline").writeText("python3\u0000/workspace/mcp.py\u0000")

        val signaled = mutableListOf<Long>()
        val launcher =
            LocalRuntimeProcessLauncher(
                runtimeDirectory = runtimeDirectory,
                procRoot = procRoot,
                processSignal = { signaled += it },
            )

        launcher.stop()

        assertEquals(listOf(503L, 500L), signaled)
    }

    @Test
    fun `finds only mcp servers reparented to init as orphans`() {
        val procRoot = temporaryFolder.newFolder("proc-orphans")

        fun process(
            pid: Int,
            parentPid: Int,
            vararg arguments: String,
        ) {
            procRoot.resolve("$pid/status").apply {
                parentFile.mkdirs()
                writeText("Name:\tprocess\nPPid:\t$parentPid\n")
            }
            procRoot.resolve("$pid/cmdline").apply {
                writeText(arguments.joinToString("\u0000", postfix = "\u0000"))
            }
        }
        // A `uv tool uvx` MCP server whose OpenCode server died: reparented to init.
        process(
            300,
            1,
            "/opt/uvtool/bin/uv",
            "tool",
            "uvx",
            "--python",
            "3.13",
            "git+https://github.com/googlecolab/colab-mcp",
        )
        // The Python under that wrapper: parent still alive, collected by the tree walk instead.
        process(
            301,
            300,
            "/root/.cache/uv/archive-v0/abc/bin/python",
            "/root/.cache/uv/archive-v0/abc/bin/colab-mcp",
        )
        // The AndCode bridge scripts and other entrypoint shapes, also orphaned.
        process(302, 1, "python3", "/usr/local/bin/andcode-browser-mcp.py")
        process(305, 1, "/workspace/note-mcp/.venv/bin/python", "-m", "note_mcp")
        process(306, 1, "node", "/usr/local/bin/linejs", "mcp")
        // Orphaned, but not an MCP server: somebody's own background job, left alone.
        process(303, 1, "python3", "/workspace/myserver.py")
        // Orphaned background jobs whose other arguments only mention MCP: also left alone.
        process(307, 1, "python3", "/workspace/myserver.py", "--config", "/workspace/project-mcp.json")
        process(308, 1, "node", "/workspace/my-mcp-project/server.js")
        // An MCP server of a server that is still running: parent alive, left alone.
        process(
            304,
            999,
            "/opt/uvtool/bin/uv",
            "tool",
            "uvx",
            "git+https://github.com/googlecolab/colab-mcp",
        )

        assertEquals(
            listOf(300L, 302L, 305L, 306L),
            findOrphanedMcpServerPids(procRoot),
        )
    }

    @Test
    fun `orphan sweep signals the orphan tree children before the wrapper`() {
        val procRoot = temporaryFolder.newFolder("proc-orphan-tree")

        fun process(
            pid: Int,
            parentPid: Int,
            vararg arguments: String,
        ) {
            procRoot.resolve("$pid/status").apply {
                parentFile.mkdirs()
                writeText("Name:\tprocess\nPPid:\t$parentPid\n")
            }
            procRoot.resolve("$pid/cmdline").apply {
                writeText(arguments.joinToString("\u0000", postfix = "\u0000"))
            }
        }
        process(
            300,
            1,
            "/opt/uvtool/bin/uv",
            "tool",
            "uvx",
            "git+https://github.com/googlecolab/colab-mcp",
        )
        process(
            301,
            300,
            "/root/.cache/uv/archive-v0/abc/bin/python",
            "/root/.cache/uv/archive-v0/abc/bin/colab-mcp",
        )
        // A live agent's MCP server: not orphaned, never signaled.
        process(302, 999, "python3", "/usr/local/bin/andcode-settings-mcp.py")

        val signaled = mutableListOf<Long>()
        killOrphanedMcpServers(procRoot = procRoot, processSignal = { signaled += it })

        assertEquals(listOf(301L, 300L), signaled)
    }

    @Test
    fun `exit record starts null and restart count starts at zero`() {
        val launcher =
            LocalRuntimeProcessLauncher(runtimeDirectory = temporaryFolder.root)

        assertEquals(null to null, launcher.exitRecord())
        assertEquals(0, launcher.restartCount())
    }

    @Test
    fun `log truncation keeps recent content when file exceeds max bytes`() {
        val logFile = temporaryFolder.newFile("opencode-local.log")
        val maxBytes = 100L
        val line = "abcdefghijklmnopqrstuvwxyz\n" // 27 bytes per line
        val lines = 20 // 540 bytes total
        val content = List(lines) { "$it$line" }.joinToString("")
        logFile.writeText(content)

        truncateLogFile(logFile, maxBytes)

        val remaining = logFile.readText()
        val maxRemaining = (maxBytes / 2).toInt()
        assertTrue(
            "Truncated log must be at most $maxRemaining bytes but was ${remaining.length}",
            remaining.length <= maxRemaining + 30,
        )
        assertTrue(
            "Truncated log retains recent lines: '$remaining'",
            remaining.contains("19$line") || remaining.contains("18$line"),
        )
    }

    @Test
    fun `agent stderr log is trimmed to its newer half before a launch`() {
        val runtimeDirectory = temporaryFolder.newFolder("runtime")
        val logFile = File(runtimeDirectory, "logs/claude-stderr.log").apply { parentFile?.mkdirs() }
        logFile.writeText(List(200) { "line $it of the agent stderr\n" }.joinToString(""))

        val returned = agentStderrLog(runtimeDirectory, "claude-stderr.log", maxBytes = 1_000L)

        assertEquals(logFile, returned)
        val remaining = logFile.readText()
        assertTrue("Trimmed log must fit in half the cap but was ${remaining.length}", remaining.length <= 500)
        assertTrue("Trimmed log keeps the newest line", remaining.endsWith("line 199 of the agent stderr\n"))
        assertTrue("Trimmed log starts on a line boundary: '$remaining'", remaining.startsWith("line "))
    }

    @Test
    fun `agent stderr log creates the logs directory and leaves a small log untouched`() {
        val runtimeDirectory = temporaryFolder.newFolder("fresh-runtime")

        val created = agentStderrLog(runtimeDirectory, "codex-stderr.log", maxBytes = 1_000L)

        assertTrue(created.parentFile?.isDirectory == true)
        created.writeText("short\n")
        agentStderrLog(runtimeDirectory, "codex-stderr.log", maxBytes = 1_000L)
        assertEquals("short\n", created.readText())
    }

    @Test
    fun `log truncation of a very large file reads only the kept tail`() {
        // Sparse: a 2 GB file that occupies almost no disk. Reading it whole would need a 2 GB array.
        val logFile = temporaryFolder.newFile("huge-stderr.log")
        val lastLine = "the newest line\n".toByteArray()
        java.io.RandomAccessFile(logFile, "rw").use { file ->
            file.setLength(2_000_000_000L)
            file.seek(file.length() - lastLine.size)
            file.write(lastLine)
        }

        truncateLogFile(logFile, maxBytes = 1_000L)

        assertTrue("Trimmed file must be at most half the cap but was ${logFile.length()}", logFile.length() <= 500L)
        assertTrue(logFile.readText().endsWith("the newest line\n"))
    }
}
