package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.PromptRequest
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Stopping a Claude chat ends the whole process tree under PRoot, not only PRoot itself. */
class ClaudeCodeStopTest {
    @get:Rule val folder = TemporaryFolder()

    private lateinit var parentPids: File
    private lateinit var childPids: File
    private lateinit var grandchildPids: File
    private lateinit var starts: File
    private lateinit var emitTool: File
    private lateinit var emitResultOnChildExit: File
    private lateinit var resultPrinted: File
    private lateinit var runtime: ClaudeCodeRuntime
    private lateinit var target: ClaudeCodeTarget
    private var onBeforeSignal: (Long) -> Unit = {}

    @Before
    fun setUp() {
        parentPids = folder.newFile("parents")
        childPids = folder.newFile("children")
        grandchildPids = folder.newFile("grandchildren")
        starts = folder.newFile("starts")
        emitTool = File(folder.root, "emit-tool")
        emitResultOnChildExit = File(folder.root, "emit-result")
        resultPrinted = File(folder.root, "result-printed")
        onBeforeSignal = {}
        val installed = runtimeWithFakeClaude()
        runtime =
            ClaudeCodeRuntime(
                runtimeDirectory = folder.root,
                installedRuntimeProvider = { installed },
                processSignal = { pid ->
                    onBeforeSignal(pid)
                    killPid(pid)
                },
            )
        target = ClaudeCodeTarget(runtime)
    }

    @After
    fun tearDown() {
        onBeforeSignal = {}
        runtime.stopAll()
        // End any surviving processes even when the test fails without the tree kill.
        forceKillRecorded(grandchildPids, "sleep")
        forceKillRecorded(childPids, "sleep 60")
        forceKillRecorded(parentPids, "fake.sh")
    }

    @Test
    fun `stopping a chat ends child processes started during a turn`() =
        runBlocking {
            val events = mutableListOf<OpenCodeEvent>()
            val listening = launch(start = CoroutineStart.UNDISPATCHED) { runtime.events().collect(events::add) }
            try {
                val chat = target.createSession("Test", "/workspace")
                target.sendMessage(chat.id, prompt("run sleep"))

                val childPid = awaitPid(childPids, index = 0)
                val grandchildPid = awaitPid(grandchildPids, index = 0)
                assertTrue("child process should be running before stop", isProcessAlive(childPid))
                assertTrue("grandchild process should be running before stop", isProcessAlive(grandchildPid))

                assertTrue(target.abortSession(chat.id))

                assertTrue("child process $childPid survived stop", awaitExit(childPid))
                assertTrue("grandchild process $grandchildPid survived stop", awaitExit(grandchildPid))
                assertFalse(runtime.hasTurnInFlight())
                assertFalse(runtime.needsForeground.value)

                // Give the killed process's reader job time to notice EOF and confirm it stays silent.
                delay(200)
                assertEquals(emptyList<OpenCodeEvent>(), events)

                // A new message on the same chat starts a fresh process cleanly.
                target.sendMessage(chat.id, prompt("after stop"))
                awaitPid(grandchildPids, index = 1)
                assertEquals(2, starts.readLines().size)
            } finally {
                listening.cancel()
            }
        }

    @Test
    fun `stopping before Claude saves anything restarts with session-id instead of resume`() =
        runBlocking {
            val chat = target.createSession("Early stop", "/workspace")
            target.sendMessage(chat.id, prompt("hello"))
            awaitPid(grandchildPids, index = 0)
            target.abortSession(chat.id)

            target.sendMessage(chat.id, prompt("try again"))
            awaitPid(grandchildPids, index = 1)

            val secondStart = starts.readLines().last()
            assertTrue("expected --session-id ${chat.id}, got: $secondStart", secondStart.contains("--session-id ${chat.id}"))
            assertFalse("did not expect --resume, got: $secondStart", secondStart.contains("--resume"))
        }

    @Test
    fun `restarts with a new session-id for a queue-only transcript and resumes when a message was saved`() =
        runBlocking {
            val queueChat = target.createSession("Queue only", "/workspace")
            target.sendMessage(queueChat.id, prompt("first"))
            awaitPid(grandchildPids, index = 0)
            target.abortSession(queueChat.id)
            val queueLine =
                """{"type":"queue-operation","operation":"enqueue",""" +
                    """"sessionId":"${queueChat.id}","timestamp":"2026-12-01T08:59:00Z"}"""
            val queueFile = writeTranscript(queueChat.id, queueLine)

            target.sendMessage(queueChat.id, prompt("second"))
            awaitPid(grandchildPids, index = 1)
            val queueRestart = starts.readLines().last()
            val restartedId = Regex("--session-id ([0-9a-f-]+)").find(queueRestart)?.groupValues?.get(1)
            assertTrue("expected --session-id with a new UUID, got: $queueRestart", restartedId != null && restartedId != queueChat.id)
            assertFalse("did not expect --resume, got: $queueRestart", queueRestart.contains("--resume"))
            assertTrue("transcript file must not be deleted", queueFile.isFile)

            // Terminal import must not surface the reassigned Claude session id as a second chat.
            val newId = checkNotNull(restartedId)
            writeTranscript(
                newId,
                """{"type":"queue-operation","operation":"enqueue","sessionId":"$newId","timestamp":"2026-12-01T09:00:00Z"}""",
                ageMillis = 60_000,
            )
            val importer = ClaudeCodeTarget(runtime, terminalImportEnabled = { true })
            assertEquals(emptyList<Any>(), importer.importTerminalSessions("/workspace"))

            val savedChat = target.createSession("Saved user", "/workspace")
            target.sendMessage(savedChat.id, prompt("saved prompt"))
            awaitPid(grandchildPids, index = 2)
            target.abortSession(savedChat.id)
            writeTranscript(
                savedChat.id,
                """{"type":"user","uuid":"u1","parentUuid":null,"sessionId":"${savedChat.id}",""" +
                    """"timestamp":"2026-12-01T09:00:00Z","cwd":"/workspace","entrypoint":"sdk-cli",""" +
                    """"message":{"role":"user","content":"saved prompt"}}""",
            )

            target.sendMessage(savedChat.id, prompt("follow up"))
            awaitPid(grandchildPids, index = 3)
            val savedRestart = starts.readLines().last()
            assertTrue("expected --resume ${savedChat.id}, got: $savedRestart", savedRestart.contains("--resume ${savedChat.id}"))
            assertFalse("did not expect --session-id, got: $savedRestart", savedRestart.contains("--session-id"))
        }

    @Test
    fun `stopping settles running tools even when the next message is sent at once`() =
        runBlocking {
            emitTool.createNewFile()
            val chat = target.createSession("Tool stop", "/workspace")
            target.sendMessage(chat.id, prompt("run tool"))
            withTimeout(5_000) {
                while (toolStatus(chat.id, "t1") != "running") delay(20)
            }
            awaitPid(grandchildPids, index = 0)
            emitTool.delete()

            target.abortSession(chat.id)
            target.sendMessage(chat.id, prompt("next right away"))
            awaitPid(grandchildPids, index = 1)

            val storedStatus = toolStatus(chat.id, "t1")
            val listedStatus =
                target.listMessages(chat.id)
                    .flatMap { it.parts }
                    .firstOrNull { it.id == "t1" }
                    ?.state
                    ?.get("status")
                    ?.jsonPrimitive
                    ?.contentOrNull
            assertEquals("error", storedStatus)
            assertEquals("error", listedStatus)
        }

    @Test
    fun `a result line printed while the tree is being killed reaches neither events nor the store`() =
        runBlocking {
            emitResultOnChildExit.createNewFile()
            val events = mutableListOf<OpenCodeEvent>()
            val listening = launch(start = CoroutineStart.UNDISPATCHED) { runtime.events().collect(events::add) }
            try {
                val chat = target.createSession("Late result", "/workspace")
                target.sendMessage(chat.id, prompt("work"))
                val parentPid = awaitPid(parentPids, index = 0)
                awaitPid(childPids, index = 0)
                awaitPid(grandchildPids, index = 0)

                onBeforeSignal = { pid ->
                    if (pid == parentPid) {
                        waitForFile(resultPrinted)
                        Thread.sleep(100)
                    }
                }

                assertTrue(target.abortSession(chat.id))
                delay(200)

                assertTrue("fake claude should have printed result before parent was killed", resultPrinted.isFile)
                assertEquals(emptyList<OpenCodeEvent>(), events)
                assertTrue("late message must not reach the store", runtime.storedMessages(chat.id).none { it.info.role == "assistant" })
                assertFalse("late line must not change the id to resume", "late-id" in runtime.knownResumeIds())
            } finally {
                listening.cancel()
            }
        }

    @Test
    fun `killProcessTree sends no signal for a process that has already ended`() {
        val process = ProcessBuilder("/bin/sh", "-c", "exit 0").start()
        assertEquals(0, process.waitFor())

        val signaled = mutableListOf<Long>()
        killProcessTree(process) { pid -> signaled += pid }

        assertEquals(emptyList<Long>(), signaled)
    }

    private fun prompt(text: String) = PromptRequest(text = text, providerId = ClaudeModels.PROVIDER_ID, modelId = "sonnet")

    private fun toolStatus(
        sessionId: String,
        toolId: String,
    ): String? =
        runtime.storedMessages(sessionId)
            .flatMap { it.parts }
            .firstOrNull { it.id == toolId }
            ?.state
            ?.get("status")
            ?.jsonPrimitive
            ?.contentOrNull

    private fun writeTranscript(
        sessionId: String,
        vararg lines: String,
        ageMillis: Long = 0L,
    ): File {
        val projects = File(folder.root, "environment/rootfs/root/.claude/projects/-workspace").apply { mkdirs() }
        return File(projects, "$sessionId.jsonl").apply {
            writeText(lines.joinToString("\n", postfix = "\n"))
            if (ageMillis > 0L) setLastModified(System.currentTimeMillis() - ageMillis)
        }
    }

    private fun waitForFile(
        file: File,
        timeoutMillis: Long = 3_000,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (file.isFile && file.length() > 0L) return
            Thread.sleep(10)
        }
    }

    private suspend fun awaitPid(
        file: File,
        index: Int,
    ): Long =
        withTimeout(5_000) {
            var pid: Long? = null
            while (pid == null) {
                pid = file.readLines().mapNotNull { it.trim().toLongOrNull() }.getOrNull(index)
                if (pid == null) delay(20)
            }
            pid
        }

    private suspend fun awaitExit(
        pid: Long,
        timeoutMillis: Long = 2_000,
    ): Boolean =
        withTimeoutOrNull(timeoutMillis) {
            while (isProcessAlive(pid)) delay(25)
            true
        } == true

    private fun isProcessAlive(pid: Long): Boolean {
        val status = runCatching { File("/proc/$pid/status").readText() }.getOrNull() ?: return false
        val state = status.lineSequence().firstOrNull { it.startsWith("State:") } ?: return false
        val code = state.substringAfter("State:").trim().firstOrNull()
        return code != 'Z' && code != 'X'
    }

    private fun killPid(pid: Long) {
        ProcessBuilder("kill", "-9", pid.toString()).start().waitFor()
    }

    private fun forceKillRecorded(
        file: File,
        expectedMarker: String,
    ) {
        if (!file.isFile) return
        file.readLines()
            .mapNotNull { it.trim().toLongOrNull() }
            .forEach { pid ->
                val cmdline =
                    runCatching { File("/proc/$pid/cmdline").readText().replace('\u0000', ' ') }.getOrNull()
                        ?: return@forEach
                if (cmdline.contains(expectedMarker)) killPid(pid)
            }
    }

    /** Stands in for PRoot and Claude. Each message spawns a child shell and a sleeping grandchild. */
    private fun runtimeWithFakeClaude(): LocalRuntimeInstaller.InstalledRuntime {
        val rootfs = folder.newFolder()
        File(rootfs, "usr/bin/claude").apply { parentFile.mkdirs() }.createNewFile()
        val toolJson =
            """{"type":"assistant","message":{"id":"m-tool",""" +
                """"content":[{"type":"tool_use","id":"t1","name":"Bash","input":{"command":"sleep 60"}}]}}"""
        val lateAssistantJson =
            """{"type":"assistant","session_id":"late-id","message":{"id":"m-late",""" +
                """"content":[{"type":"text","text":"late reply"}]}}"""
        val lateResultJson =
            """{"type":"result","subtype":"success","is_error":false,"total_cost_usd":0.05}"""
        val fake = File(rootfs, "fake.sh")
        fake.writeText(
            """
            #!/bin/sh
            PATH=/usr/bin:/bin
            case "$*" in *--input-format*) ;; *) exit 1 ;; esac
            echo ${'$'}${'$'} >> "$parentPids"
            echo "start $*" >> "$starts"
            while read -r line; do
                [ -e "$emitTool" ] && echo '$toolJson'
                sh -c 'sleep 60 & echo ${'$'}! >> "${'$'}1"; wait' _ "$grandchildPids" &
                child=${'$'}!
                echo "${'$'}child" >> "$childPids"
                if [ -e "$emitResultOnChildExit" ]; then
                    wait "${'$'}child"
                    echo '$lateAssistantJson'
                    echo '$lateResultJson'
                    echo done > "$resultPrinted"
                fi
            done
            """.trimIndent(),
        )
        fake.setExecutable(true)
        return LocalRuntimeInstaller.InstalledRuntime(
            metadata = LocalRuntimeMetadata(version = "test", installedAt = 0),
            commandSuite = EmbeddedCommandSuite.Paths(rootfs, rootfs, rootfs, proot = fake, loader = rootfs),
            rootfs = rootfs,
            openCode = null,
        )
    }
}
