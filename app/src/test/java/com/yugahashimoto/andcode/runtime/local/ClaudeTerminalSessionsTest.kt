package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.feature.chat.ChatPart
import com.yugahashimoto.andcode.feature.chat.SubagentMeta
import com.yugahashimoto.andcode.feature.chat.SubagentState
import com.yugahashimoto.andcode.feature.chat.toChatPart
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

/**
 * Opt-in terminal session import, discovery, default settings, defensive fallback parsing,
 * deletion memory and history backfill for Claude Code sessions started outside the chat screen.
 */
class ClaudeTerminalSessionsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

    private var nowMillis = Instant.parse("2026-12-01T10:00:00Z").toEpochMilli()
    private val alivePids = mutableSetOf<Long>()

    private fun claudeHome(): File = File(folder.root, "environment/rootfs/root/.claude")

    private fun writeTranscript(
        directory: String,
        sessionId: String,
        lines: List<String>,
        ageMillis: Long = 120_000L,
    ): File {
        val encoded = ClaudeTranscriptStore.encodeProjectDirectory(directory)
        val file = File(claudeHome(), "projects/$encoded/$sessionId.jsonl")
        file.parentFile?.mkdirs()
        file.writeText(lines.joinToString("\n") + "\n")
        file.setLastModified(nowMillis - ageMillis)
        return file
    }

    private fun writeActiveSessionMarker(
        pid: Long,
        sessionId: String,
    ) {
        val file = File(claudeHome(), "sessions/$pid.json")
        file.parentFile?.mkdirs()
        file.writeText("""{"pid":$pid,"sessionId":"$sessionId"}""")
    }

    private fun newRuntime(): ClaudeCodeRuntime =
        ClaudeCodeRuntime(folder.root, { null }).apply {
            transcriptStore =
                ClaudeTranscriptStore(
                    claudeHomeDir = claudeHome(),
                    json = json,
                    clock = { nowMillis },
                    isPidAlive = { pid -> pid in alivePids },
                )
        }

    private fun newTarget(
        runtime: ClaudeCodeRuntime = newRuntime(),
        systemPrompts: SystemPromptStore = SystemPromptStore(File(folder.root, "claude-system-prompts.json")),
        terminalImportEnabled: () -> Boolean = { true },
    ): ClaudeCodeTarget =
        ClaudeCodeTarget(
            runtime = runtime,
            systemPrompts = systemPrompts,
            terminalImportEnabled = terminalImportEnabled,
        )

    @Test
    fun `setting is off by default and no scanning occurs while disabled`() =
        runBlocking {
            writeTranscript(
                directory = "/workspace/Projects/tinydb",
                sessionId = "sess-gated",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u1","parentUuid":null,"sessionId":"sess-gated","timestamp":"2026-12-01T09:00:00Z","cwd":"/workspace/Projects/tinydb","entrypoint":"cli","message":{"role":"user","content":"Should stay hidden"}}""",
                    ),
            )

            // Default constructor leaves terminalImportEnabled off.
            val target = ClaudeCodeTarget(runtime = newRuntime())

            assertTrue(target.listSessions(null).isEmpty())
            assertTrue(target.listSessions("/workspace/Projects/tinydb").isEmpty())
            assertTrue(target.importTerminalSessions(null).isEmpty())
            assertTrue(target.importTerminalSessions("/workspace/Projects/tinydb").isEmpty())
            assertTrue(target.listSessions(null).isEmpty())
        }

    @Test
    fun `listSessions never auto-adopts even when setting is enabled, requiring explicit import`() =
        runBlocking {
            writeTranscript(
                directory = "/workspace/Projects/tinydb",
                sessionId = "sess-tinydb",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u1","parentUuid":null,"sessionId":"sess-tinydb","timestamp":"2026-12-01T09:00:00Z","cwd":"/workspace/Projects/tinydb","entrypoint":"cli","message":{"role":"user","content":"Fix the B-tree split"}}""",
                        """{"type":"assistant","uuid":"a1","parentUuid":"u1","sessionId":"sess-tinydb","timestamp":"2026-12-01T09:01:00Z","cwd":"/workspace/Projects/tinydb","entrypoint":"cli","message":{"id":"msg-1","role":"assistant","content":[{"type":"text","text":"On it."}]}}""",
                    ),
            )
            writeTranscript(
                directory = "/workspace/Projects/other",
                sessionId = "sess-other",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u2","parentUuid":null,"sessionId":"sess-other","timestamp":"2026-12-01T09:02:00Z","cwd":"/workspace/Projects/other","entrypoint":"cli","message":{"role":"user","content":"Other project"}}""",
                    ),
            )

            val target = newTarget(terminalImportEnabled = { true })

            // Listing alone never scans or adopts.
            assertTrue(target.listSessions(null).isEmpty())
            assertTrue(target.listSessions("/workspace/Projects/tinydb").isEmpty())

            // Explicit import with directory == null (what the drawer invokes) discovers across all project folders.
            assertEquals(2, target.importTerminalSessions(null).size)
            // Repeating import is idempotent.
            assertTrue(target.importTerminalSessions(null).isEmpty())

            val all = target.listSessions(null).associateBy { it.id }
            assertEquals(setOf("sess-tinydb", "sess-other"), all.keys)
            val tinydb = all.getValue("sess-tinydb")
            assertEquals("/workspace/Projects/tinydb", tinydb.directory)
            assertEquals("Fix the B-tree split", tinydb.title)
            assertEquals(Instant.parse("2026-12-01T09:00:00Z").toEpochMilli(), tinydb.time.created)
            assertEquals(Instant.parse("2026-12-01T09:01:00Z").toEpochMilli(), tinydb.time.updated)
        }

    @Test
    fun `discovers terminal transcripts whose opening lines lack cwd or exceed 64 KiB`() =
        runBlocking {
            val dir = "/workspace/Projects/handoff-demo"
            val largePadding = "x".repeat(70 * 1024)
            writeTranscript(
                directory = dir,
                sessionId = "2a768891-d149-4a8d-b9cc-67a58788a659",
                lines =
                    listOf(
                        """{"type":"mode","mode":"default","sessionId":"2a768891-d149-4a8d-b9cc-67a58788a659"}""",
                        """{"type":"permission-mode","permissionMode":"default","sessionId":"2a768891-d149-4a8d-b9cc-67a58788a659"}""",
                        """{"type":"session-owner","accountUuid":"acct-1","organizationUuid":"org-1","sessionId":"2a768891-d149-4a8d-b9cc-67a58788a659"}""",
                        """{"type":"summary","summary":"Earlier context summary","sessionId":"2a768891-d149-4a8d-b9cc-67a58788a659"}""",
                        """{"type":"queue-operation","operation":"enqueue","sessionId":"2a768891-d149-4a8d-b9cc-67a58788a659","timestamp":"2026-12-01T08:59:00Z"}""",
                        """{"type":"custom-title","sessionId":"2a768891-d149-4a8d-b9cc-67a58788a659","customTitle":"Handoff demo terminal chat"}""",
                        """{"type":"file-history-snapshot","messageId":"m0","isSnapshotUpdate":false,"snapshot":{"blob":"$largePadding"}}""",
                        """{"type":"user","uuid":"u1","parentUuid":null,"sessionId":"2a768891-d149-4a8d-b9cc-67a58788a659","timestamp":"2026-12-01T09:00:00Z","cwd":"$dir","entrypoint":"cli","message":{"role":"user","content":"Inspect the build"}}""",
                    ),
            )

            val target = newTarget()
            assertEquals(1, target.importTerminalSessions(null).size)

            val imported = target.listSessions(null).single()
            assertEquals("2a768891-d149-4a8d-b9cc-67a58788a659", imported.id)
            assertEquals(dir, imported.directory)
            assertEquals("Handoff demo terminal chat", imported.title)
        }

    @Test
    fun `imported chats inherit the default model, permission mode and system prompt`() =
        runBlocking {
            val dir = "/workspace/Projects/defaults"
            writeTranscript(
                directory = dir,
                sessionId = "sess-defaults",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u1","parentUuid":null,"sessionId":"sess-defaults","timestamp":"2026-12-01T09:00:00Z","cwd":"$dir","entrypoint":"cli","message":{"role":"user","content":"Hello"}}""",
                        """{"type":"assistant","uuid":"a1","parentUuid":"u1","sessionId":"sess-defaults","timestamp":"2026-12-01T09:00:10Z","cwd":"$dir","entrypoint":"cli","message":{"id":"msg-1","role":"assistant","content":[{"type":"text","text":"Hi"}]}}""",
                    ),
            )

            val prompts = SystemPromptStore(File(folder.root, "claude-system-prompts.json"))
            val preset = prompts.save("Strict reviewer", "Be concise and strict.")
            prompts.select(preset.id)

            val target = newTarget(systemPrompts = prompts)
            target.setPermissionMode(ClaudePermissionMode.ACCEPT_EDITS)

            assertEquals(1, target.importTerminalSessions(dir).size)
            assertEquals(preset.id, target.sessionSystemPromptIds.value["sess-defaults"])

            val assistant = target.listMessages("sess-defaults").last()
            assertEquals(ClaudeModels.DEFAULT_MODEL, assistant.info.model?.modelId)
            assertEquals(ClaudeModels.PROVIDER_ID, assistant.info.model?.providerId)
            // Usage and search read the scan path, which must name the same model.
            val scanned = target.listMessagesForScan("sess-defaults")?.last { it.info.role == "assistant" }
            assertEquals(ClaudeModels.DEFAULT_MODEL, scanned?.info?.model?.modelId)

            // Verify persisted permissionMode on disk matches the default.
            val persisted = File(folder.root, "claude-sessions.json").readText()
            assertTrue(persisted.contains(ClaudePermissionMode.ACCEPT_EDITS.cliValue))
        }

    @Test
    fun `skips known, forgotten, running and just-written sessions`() =
        runBlocking {
            val dir = "/workspace"
            val target = newTarget()

            // Known session already tracked by the app.
            val known = target.createSession("Existing chat", dir)
            writeTranscript(
                directory = dir,
                sessionId = known.id,
                lines =
                    listOf(
                        """{"type":"user","uuid":"u0","parentUuid":null,"sessionId":"${known.id}","timestamp":"2026-12-01T08:00:00Z","cwd":"$dir","message":{"role":"user","content":"Should not duplicate"}}""",
                    ),
            )

            // Running session: pid is alive in /root/.claude/sessions/<pid>.json.
            alivePids += 4242L
            writeActiveSessionMarker(pid = 4242L, sessionId = "sess-running")
            writeTranscript(
                directory = dir,
                sessionId = "sess-running",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u1","parentUuid":null,"sessionId":"sess-running","timestamp":"2026-12-01T08:30:00Z","cwd":"$dir","message":{"role":"user","content":"Still running in terminal"}}""",
                    ),
            )

            // Just-written session: modified 5s ago, inside the 30s safety window.
            writeTranscript(
                directory = dir,
                sessionId = "sess-fresh",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u2","parentUuid":null,"sessionId":"sess-fresh","timestamp":"2026-12-01T09:59:55Z","cwd":"$dir","message":{"role":"user","content":"Written moments ago"}}""",
                    ),
                ageMillis = 5_000L,
            )

            // Finished session with a dead pid marker: should be imported.
            writeActiveSessionMarker(pid = 9999L, sessionId = "sess-finished")
            writeTranscript(
                directory = dir,
                sessionId = "sess-finished",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u3","parentUuid":null,"sessionId":"sess-finished","timestamp":"2026-12-01T09:00:00Z","cwd":"$dir","message":{"role":"user","content":"Ready to adopt"}}""",
                    ),
            )

            assertEquals(1, target.importTerminalSessions(dir).size)
            val listed = target.listSessions(dir)

            assertEquals(setOf(known.id, "sess-finished"), listed.map { it.id }.toSet())
            // Running and just-written transcripts must also refuse history reads.
            assertTrue(target.listMessages("sess-running").isEmpty())
            assertTrue(target.listMessages("sess-fresh").isEmpty())
        }

    @Test
    fun `prefers the newest custom-title or ai-title over the first user prompt`() =
        runBlocking {
            val dir = "/workspace/Projects/handoff"
            writeTranscript(
                directory = dir,
                sessionId = "sess-titled",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u1","parentUuid":null,"sessionId":"sess-titled","timestamp":"2026-12-01T09:00:00Z","cwd":"$dir","message":{"role":"user","content":"Initial prompt text"}}""",
                        """{"type":"ai-title","sessionId":"sess-titled","aiTitle":"Auto summary"}""",
                        """{"type":"custom-title","sessionId":"sess-titled","customTitle":"Renamed by user"}""",
                    ),
            )
            writeTranscript(
                directory = dir,
                sessionId = "sess-ai-titled",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u1","parentUuid":null,"sessionId":"sess-ai-titled","timestamp":"2026-12-01T09:05:00Z","cwd":"$dir","message":{"role":"user","content":"Another prompt"}}""",
                        """{"type":"ai-title","sessionId":"sess-ai-titled","aiTitle":"Generated title"}""",
                    ),
            )

            val target = newTarget()
            assertEquals(2, target.importTerminalSessions(dir).size)
            val sessions = target.listSessions(dir).associateBy { it.id }

            assertEquals("Renamed by user", sessions.getValue("sess-titled").title)
            assertEquals("Generated title", sessions.getValue("sess-ai-titled").title)
        }

    private fun backgroundSubagentTranscript(dir: String): List<String> {
        val notice =
            "<task-notification>\\n<task-id>a16bde8b8d2c9e57f</task-id>\\n<tool-use-id>toolu_bg</tool-use-id>\\n" +
                "<status>completed</status>\\n<summary>Agent finished</summary>\\n<result>calc.py has 42 lines.</result>\\n</task-notification>"
        return listOf(
            """{"type":"user","uuid":"u1","parentUuid":null,"timestamp":"2026-12-01T09:00:00Z","cwd":"$dir","message":{"role":"user","content":"Count the lines"}}""",
            """{"type":"assistant","uuid":"a1","parentUuid":"u1","timestamp":"2026-12-01T09:00:02Z","cwd":"$dir","message":{"id":"msg-1","role":"assistant","content":[{"type":"tool_use","id":"toolu_bg","name":"Agent","input":{"description":"Count lines","prompt":"Count lines in calc.py","run_in_background":true}}]}}""",
            """{"type":"user","uuid":"u2","parentUuid":"a1","timestamp":"2026-12-01T09:00:03Z","cwd":"$dir","toolUseResult":{"isAsync":true,"agentId":"a16bde8b8d2c9e57f"},"message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_bg","content":"Async agent launched successfully."}]}}""",
            """{"type":"assistant","uuid":"a2","parentUuid":"u2","timestamp":"2026-12-01T09:00:04Z","cwd":"$dir","message":{"id":"msg-2","role":"assistant","content":[{"type":"text","text":"Started it."}]}}""",
            """{"type":"user","uuid":"u3","parentUuid":"a2","timestamp":"2026-12-01T09:00:30Z","cwd":"$dir","isMeta":true,"message":{"role":"user","content":"<system-reminder>note</system-reminder>"}}""",
            """{"type":"user","uuid":"u4","parentUuid":"u3","timestamp":"2026-12-01T09:00:30Z","cwd":"$dir","origin":{"kind":"task-notification"},"message":{"role":"user","content":"$notice"}}""",
            """{"type":"assistant","uuid":"a3","parentUuid":"u4","timestamp":"2026-12-01T09:00:35Z","cwd":"$dir","message":{"id":"msg-3","role":"assistant","content":[{"type":"text","text":"It has 42 lines."}]}}""",
        )
    }

    @Test
    fun `history settles a background subagent from its task notification and hides the notification`() =
        runBlocking {
            val dir = "/workspace/Projects/tinydb"
            writeTranscript(directory = dir, sessionId = "sess-bg", lines = backgroundSubagentTranscript(dir))

            val messages = newRuntime().transcriptStore.parseTranscript("sess-bg", dir)

            val card = messages.flatMap { it.parts }.single { it.id == "toolu_bg" }
            assertEquals("completed", card.state?.get("status")?.jsonPrimitive?.content)
            assertEquals("calc.py has 42 lines.", card.state?.get("output")?.jsonPrimitive?.content)
            val texts = messages.flatMap { it.parts }.mapNotNull { it.text }
            assertTrue(texts.none { it.contains("task-notification") || it.contains("Async agent launched") })
            assertEquals(listOf("Count the lines", "Started it.", "It has 42 lines."), texts)
        }

    @Test
    fun `reads only the task notification entries of a running chat's transcript`() {
        val dir = "/workspace/Projects/tinydb"
        writeTranscript(directory = dir, sessionId = "sess-bg", lines = backgroundSubagentTranscript(dir) + "not json <task-notification>")

        val notices = newRuntime().transcriptStore.readTaskNotifications("sess-bg", dir)

        assertEquals(listOf("u4"), notices.map { it["uuid"]?.jsonPrimitive?.content })
        assertTrue(newRuntime().transcriptStore.readTaskNotifications("../escape", dir).isEmpty())
    }

    @Test
    fun `parses main chain only, skips sidechain and meta, merges split assistant blocks and routes tool results`() =
        runBlocking {
            val dir = "/workspace/Projects/tinydb"
            val t1 = "2026-12-01T09:00:00Z"
            val t2 = "2026-12-01T09:00:05Z"
            val t3 = "2026-12-01T09:00:10Z"
            val t4 = "2026-12-01T09:00:12Z"
            val t5 = "2026-12-01T09:00:15Z"
            val t6 = "2026-12-01T09:00:20Z"

            writeTranscript(
                directory = dir,
                sessionId = "sess-history",
                lines =
                    listOf(
                        """{"type":"file-history-snapshot","sessionId":"sess-history","timestamp":"$t1"}""",
                        """{"type":"user","uuid":"u1","parentUuid":null,"sessionId":"sess-history","timestamp":"$t1","cwd":"$dir","message":{"role":"user","content":"Check README"}}""",
                        """{"type":"assistant","uuid":"a-dead","parentUuid":"u1","sessionId":"sess-history","timestamp":"$t2","cwd":"$dir","message":{"id":"msg-dead","role":"assistant","content":[{"type":"text","text":"Rewound reply"}]}}""",
                        """{"type":"user","uuid":"u-meta","parentUuid":"u1","sessionId":"sess-history","timestamp":"$t2","cwd":"$dir","isMeta":true,"message":{"role":"user","content":"Injected system note"}}""",
                        """{"type":"system","uuid":"sys-1","parentUuid":"u-meta","sessionId":"sess-history","timestamp":"$t2"}""",
                        """{"type":"assistant","uuid":"a1","parentUuid":"sys-1","sessionId":"sess-history","timestamp":"$t3","cwd":"$dir","message":{"id":"msg-1","role":"assistant","content":[{"type":"thinking","thinking":"Inspecting the file"}]}}""",
                        """{"type":"assistant","uuid":"a2","parentUuid":"a1","sessionId":"sess-history","timestamp":"$t3","cwd":"$dir","message":{"id":"msg-1","role":"assistant","content":[{"type":"text","text":"Let me read it."}]}}""",
                        """{"type":"assistant","uuid":"a3","parentUuid":"a2","sessionId":"sess-history","timestamp":"$t4","cwd":"$dir","message":{"id":"msg-1","role":"assistant","content":[{"type":"tool_use","id":"toolu_1","name":"Read","input":{"file_path":"README.md"}}]}}""",
                        """{"type":"assistant","uuid":"a-side","parentUuid":"a3","sessionId":"sess-history","timestamp":"$t4","cwd":"$dir","isSidechain":true,"message":{"id":"msg-side","role":"assistant","content":[{"type":"text","text":"Subagent noise"}]}}""",
                        """{"type":"user","uuid":"u-res","parentUuid":"a3","sessionId":"sess-history","timestamp":"$t5","cwd":"$dir","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_1","content":"# tinydb"}]}}""",
                        """{"type":"assistant","uuid":"a4","parentUuid":"u-res","sessionId":"sess-history","timestamp":"$t6","cwd":"$dir","message":{"id":"msg-2","role":"assistant","content":[{"type":"text","text":"Looks good."}]}}""",
                    ),
            )

            val target = newTarget()
            assertEquals(1, target.importTerminalSessions(dir).size)
            assertEquals(listOf("sess-history"), target.listSessions(dir).map { it.id })

            // Background drawer scan must not backfill the transcript.
            assertNull(target.listMessagesForScan("sess-history"))

            val messages = target.listMessages("sess-history")
            assertEquals(3, messages.size)

            assertEquals("user", messages[0].info.role)
            assertEquals(Instant.parse(t1).toEpochMilli(), messages[0].info.time.created)
            assertEquals("Check README", messages[0].parts.single().text)

            assertEquals("assistant", messages[1].info.role)
            assertEquals("msg-1", messages[1].info.id)
            assertEquals(Instant.parse(t3).toEpochMilli(), messages[1].info.time.created)
            assertEquals(Instant.parse(t5).toEpochMilli(), messages[1].info.time.updated)
            assertEquals(listOf("reasoning", "text", "tool"), messages[1].parts.map { it.type })
            assertEquals("Inspecting the file", messages[1].parts[0].text)
            assertEquals("Let me read it.", messages[1].parts[1].text)
            val toolPart = messages[1].parts[2]
            assertEquals("Read", toolPart.tool)
            assertEquals("toolu_1", toolPart.callID)
            assertEquals("completed", toolPart.state?.get("status")?.jsonPrimitive?.content)
            assertEquals("# tinydb", toolPart.state?.get("output")?.jsonPrimitive?.content)

            assertEquals("assistant", messages[2].info.role)
            assertEquals("msg-2", messages[2].info.id)
            assertEquals(Instant.parse(t6).toEpochMilli(), messages[2].info.time.created)
            assertEquals("Looks good.", messages[2].parts.single().text)

            // Once backfilled and flushed, messages survive even if Claude deletes the old transcript.
            val transcript = File(claudeHome(), "projects/${ClaudeTranscriptStore.encodeProjectDirectory(dir)}/sess-history.jsonl")
            assertTrue(transcript.delete())
            assertEquals(3, newTarget().listMessages("sess-history").size)
        }

    @Test
    fun `falls back softly to empty history with title and time on unexpected transcript files`() =
        runBlocking {
            val dir = "/workspace/Projects/broken"
            val ts = "2026-12-01T09:15:00Z"
            writeTranscript(
                directory = dir,
                sessionId = "sess-corrupt",
                lines = listOf("{{{ not valid json at all", "another broken line"),
            )
            writeTranscript(
                directory = dir,
                sessionId = "sess-unexpected",
                lines =
                    listOf(
                        """{"type":"custom-title","sessionId":"sess-unexpected","customTitle":"Unexpected format","timestamp":"$ts","cwd":"$dir"}""",
                        """{"type":"user","uuid":"u1","sessionId":"sess-unexpected","timestamp":"$ts","cwd":"$dir","message":"not-an-object"}""",
                        """{"type":"assistant","uuid":"a1","parentUuid":"u1","sessionId":"sess-unexpected","timestamp":"$ts","cwd":"$dir","message":42}""",
                    ),
            )
            writeTranscript(
                directory = dir,
                sessionId = "sess-mixed",
                lines =
                    listOf(
                        "not json",
                        """{"type":"user","uuid":"u1","parentUuid":null,"sessionId":"sess-mixed","timestamp":"2026-12-01T09:00:00Z","cwd":"$dir","message":{"role":"user","content":"Valid line"}}""",
                    ),
            )

            val target = newTarget()
            assertEquals(2, target.importTerminalSessions(dir).size)
            val byId = target.listSessions(dir).associateBy { it.id }

            // Purely non-JSON file is ignored.
            assertFalse("sess-corrupt" in byId)

            // Unexpected JSON structure imports with title and time, and falls back to empty history.
            val unexpected = byId.getValue("sess-unexpected")
            assertEquals("Unexpected format", unexpected.title)
            assertEquals(Instant.parse(ts).toEpochMilli(), unexpected.time.created)
            assertTrue(target.listMessages("sess-unexpected").isEmpty())

            // Mixed file with valid entries still parses its valid messages.
            val mixedMessages = target.listMessages("sess-mixed")
            assertEquals(1, mixedMessages.size)
            assertEquals("Valid line", mixedMessages.single().parts.single().text)
        }

    @Test
    fun `deleting an imported chat remembers it so it does not come back, while keeping Claude's transcript`() =
        runBlocking {
            val dir = "/workspace/Projects/tinydb"
            val transcript =
                writeTranscript(
                    directory = dir,
                    sessionId = "sess-delete-me",
                    lines =
                        listOf(
                            """{"type":"user","uuid":"u1","parentUuid":null,"sessionId":"sess-delete-me","timestamp":"2026-12-01T09:00:00Z","cwd":"$dir","message":{"role":"user","content":"Delete from app only"}}""",
                        ),
                )

            val firstTarget = newTarget()
            assertEquals(1, firstTarget.importTerminalSessions(dir).size)
            assertEquals(listOf("sess-delete-me"), firstTarget.listSessions(dir).map { it.id })

            assertTrue(firstTarget.deleteSession("sess-delete-me"))
            assertTrue(transcript.isFile)
            assertTrue(firstTarget.importTerminalSessions(dir).isEmpty())
            assertTrue(firstTarget.listSessions(dir).isEmpty())

            // Survives a new target instance (app restart).
            val reloadedTarget = newTarget()
            assertTrue(reloadedTarget.importTerminalSessions(null).isEmpty())
            assertTrue(reloadedTarget.listSessions(dir).isEmpty())
            assertFalse(reloadedTarget.listSessions(null).any { it.id == "sess-delete-me" })
        }

    @Test
    fun `does not import sessions the chat screen started, so chats deleted earlier stay gone`() =
        runBlocking {
            writeTranscript(
                directory = "/workspace",
                sessionId = "sess-old-chat",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u1","parentUuid":null,"sessionId":"sess-old-chat","timestamp":"2026-11-01T09:00:00Z","cwd":"/workspace","entrypoint":"sdk-cli","message":{"role":"user","content":"Deleted long ago"}}""",
                    ),
            )
            writeTranscript(
                directory = "/workspace",
                sessionId = "sess-terminal",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u2","parentUuid":null,"sessionId":"sess-terminal","timestamp":"2026-12-01T09:00:00Z","cwd":"/workspace","entrypoint":"cli","message":{"role":"user","content":"From the terminal"}}""",
                    ),
            )

            val target = newTarget()
            assertEquals(1, target.importTerminalSessions("/workspace").size)
            assertEquals(listOf("sess-terminal"), target.listSessions("/workspace").map { it.id })
        }

    @Test
    fun `skips command, caveat and meta user lines when extracting titles and falls back cleanly`() =
        runBlocking {
            val dir = "/workspace/Projects/handoff-demo"
            writeTranscript(
                directory = dir,
                sessionId = "sess-real-after-noise",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u1","sessionId":"sess-real-after-noise","timestamp":"2026-12-01T09:00:00Z","cwd":"$dir","isMeta":true,"message":{"role":"user","content":"Meta prelude"}}""",
                        """{"type":"user","uuid":"u2","sessionId":"sess-real-after-noise","timestamp":"2026-12-01T09:00:01Z","cwd":"$dir","message":{"role":"user","content":"Caveat: The messages below were generated by the user while running local commands."}}""",
                        """{"type":"user","uuid":"u3","sessionId":"sess-real-after-noise","timestamp":"2026-12-01T09:00:02Z","cwd":"$dir","message":{"role":"user","content":"<command-name>/clear</command-name>\n<command-message>clear</command-message>\n<command-args></command-args>"}}""",
                        """{"type":"user","uuid":"u4","sessionId":"sess-real-after-noise","timestamp":"2026-12-01T09:00:03Z","cwd":"$dir","message":{"role":"user","content":[{"type":"text","text":"<local-command-stdout>Cleared</local-command-stdout>"}]}}""",
                        """{"type":"user","uuid":"u5","sessionId":"sess-real-after-noise","timestamp":"2026-12-01T09:00:04Z","cwd":"$dir","message":{"role":"user","content":"<local-command-stderr>warning</local-command-stderr>"}}""",
                        """{"type":"user","uuid":"u6","sessionId":"sess-real-after-noise","timestamp":"2026-12-01T09:00:05Z","cwd":"$dir","message":{"role":"user","content":"Refactor the parser"}}""",
                    ),
            )
            writeTranscript(
                directory = dir,
                sessionId = "sess-only-commands-summary",
                lines =
                    listOf(
                        """{"type":"summary","summary":"Saved summary fallback","sessionId":"sess-only-commands-summary"}""",
                        """{"type":"user","uuid":"u1","sessionId":"sess-only-commands-summary","timestamp":"2026-12-01T09:01:00Z","cwd":"$dir","message":{"role":"user","content":"<command-name>/exit</command-name>\n<command-message>exit</command-message>\n<command-args></command-args>"}}""",
                    ),
            )
            writeTranscript(
                directory = dir,
                sessionId = "sess-only-commands-custom-title",
                lines =
                    listOf(
                        """{"type":"summary","summary":"Older summary","sessionId":"sess-only-commands-custom-title"}""",
                        """{"type":"custom-title","customTitle":"Named manually","sessionId":"sess-only-commands-custom-title"}""",
                        """{"type":"user","uuid":"u1","sessionId":"sess-only-commands-custom-title","timestamp":"2026-12-01T09:02:00Z","cwd":"$dir","message":{"role":"user","content":"<command-name>/exit</command-name>"}}""",
                    ),
            )
            writeTranscript(
                directory = dir,
                sessionId = "sess-only-commands-default",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u1","sessionId":"sess-only-commands-default","timestamp":"2026-12-01T09:03:00Z","cwd":"$dir","message":{"role":"user","content":"Caveat: The messages below were generated by local commands"}}""",
                        """{"type":"user","uuid":"u2","sessionId":"sess-only-commands-default","timestamp":"2026-12-01T09:03:01Z","cwd":"$dir","message":{"role":"user","content":"<command-name>/exit</command-name>"}}""",
                    ),
            )

            val target = newTarget()
            val imported = target.importTerminalSessions(dir).associateBy { it.id }

            assertEquals(4, imported.size)
            assertEquals("Refactor the parser", imported.getValue("sess-real-after-noise").title)
            assertEquals("Saved summary fallback", imported.getValue("sess-only-commands-summary").title)
            assertEquals("Named manually", imported.getValue("sess-only-commands-custom-title").title)
            assertEquals("Claude Code", imported.getValue("sess-only-commands-default").title)
        }

    @Test
    fun `rejects path separators and traversal segments in transcript session ids`() =
        runBlocking {
            val dir = "/workspace/Projects/safe"
            writeTranscript(
                directory = dir,
                sessionId = "safe-slash-fallback",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u1","sessionId":"../../etc/passwd","timestamp":"2026-12-01T09:00:00Z","cwd":"$dir","message":{"role":"user","content":"Check slash id"}}""",
                    ),
            )
            writeTranscript(
                directory = dir,
                sessionId = "safe-backslash-fallback",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u1","sessionId":"dir\\evil","timestamp":"2026-12-01T09:01:00Z","cwd":"$dir","message":{"role":"user","content":"Check backslash id"}}""",
                    ),
            )

            val runtime = newRuntime()
            val target = newTarget(runtime = runtime)
            val imported = target.importTerminalSessions(dir)

            assertEquals(setOf("safe-slash-fallback", "safe-backslash-fallback"), imported.map { it.id }.toSet())
            assertFalse(ClaudeTranscriptStore.isSafeSessionId("../escape"))
            assertFalse(ClaudeTranscriptStore.isSafeSessionId("a/b"))
            assertFalse(ClaudeTranscriptStore.isSafeSessionId("a\\b"))
            assertFalse(ClaudeTranscriptStore.isSafeSessionId("a..b"))
            assertTrue(runtime.transcriptStore.parseTranscript("../escape", dir).isEmpty())
        }

    @Test
    fun `deleteSession ignores unknown ids from other runtimes without polluting forgotten ids`() =
        runBlocking {
            val dir = "/workspace/Projects/other-runtime"
            val target = newTarget()

            assertFalse(target.deleteSession("codex-session-1"))
            assertFalse(File(folder.root, "claude-forgotten-sessions.json").exists())

            writeTranscript(
                directory = dir,
                sessionId = "codex-session-1",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u1","sessionId":"codex-session-1","timestamp":"2026-12-01T09:00:00Z","cwd":"$dir","message":{"role":"user","content":"Can still import"}}""",
                    ),
            )
            assertEquals(1, target.importTerminalSessions(dir).size)
        }

    @Test
    fun `summarizes imported projects and resolves single-other-project switch target`() =
        runBlocking {
            val demoDir = "/workspace/Projects/handoff-demo"
            val rootDir = "/workspace"
            writeTranscript(
                directory = demoDir,
                sessionId = "sess-demo-1",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u1","sessionId":"sess-demo-1","timestamp":"2026-12-01T09:00:00Z","cwd":"$demoDir","message":{"role":"user","content":"First demo"}}""",
                    ),
            )
            writeTranscript(
                directory = demoDir,
                sessionId = "sess-demo-2",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u1","sessionId":"sess-demo-2","timestamp":"2026-12-01T09:01:00Z","cwd":"$demoDir","message":{"role":"user","content":"Second demo"}}""",
                    ),
            )
            writeTranscript(
                directory = rootDir,
                sessionId = "sess-root-1",
                lines =
                    listOf(
                        """{"type":"user","uuid":"u1","sessionId":"sess-root-1","timestamp":"2026-12-01T09:02:00Z","cwd":"$rootDir","message":{"role":"user","content":"Workspace chat"}}""",
                    ),
            )

            val target = newTarget()
            val demoOnly = target.importTerminalSessions(demoDir)
            val demoSummary = summarizeImportedProjects(demoOnly)
            assertEquals(listOf(ImportedProjectCount(demoDir, "handoff-demo", 2)), demoSummary)
            assertEquals(demoDir, singleOtherImportedProject(demoSummary, rootDir))
            assertEquals(demoDir, singleOtherImportedProject(demoSummary, null))
            assertNull(singleOtherImportedProject(demoSummary, demoDir))
            assertNull(singleOtherImportedProject(demoSummary, "$demoDir/"))

            val rootOnly = target.importTerminalSessions(rootDir)
            val combinedSummary = summarizeImportedProjects(demoOnly + rootOnly)
            assertEquals(
                listOf(
                    ImportedProjectCount(demoDir, "handoff-demo", 2),
                    ImportedProjectCount(rootDir, "workspace", 1),
                ),
                combinedSummary,
            )
            assertNull(singleOtherImportedProject(combinedSummary, rootDir))
        }

    @Test
    fun `parseTranscript groups inline sidechain lines and disk subagent transcripts identically to live streams`() {
        val dir = "/workspace/Projects/handoff-demo"
        val sessionId = "sess-subagents"
        writeTranscript(
            directory = dir,
            sessionId = sessionId,
            lines =
                listOf(
                    """{"type":"user","uuid":"u1","sessionId":"$sessionId","timestamp":"2026-12-01T10:00:00Z","cwd":"$dir","message":{"role":"user","content":"Run two subagents"}}""",
                    """{"type":"assistant","uuid":"a1","parentUuid":"u1","sessionId":"$sessionId","timestamp":"2026-12-01T10:00:01Z","cwd":"$dir","message":{"id":"m-main","role":"assistant","content":[{"type":"tool_use","id":"toolu-inline","name":"Task","input":{"subagent_type":"Explore","description":"Inline sidechain","prompt":"Check calc.py"}},{"type":"tool_use","id":"toolu-disk","name":"Agent","input":{"subagent_type":"Explore","description":"Disk subagent","prompt":"Check test_calc.py"}}]}}""",
                    """{"type":"assistant","uuid":"sc1","isSidechain":true,"parent_tool_use_id":"toolu-inline","sessionId":"$sessionId","timestamp":"2026-12-01T10:00:02Z","message":{"id":"m-sc1","role":"assistant","content":[{"type":"tool_use","id":"toolu-sc-read","name":"Read","input":{"file_path":"calc.py"}}]}}""",
                    """{"type":"user","uuid":"sc2","isSidechain":true,"parent_tool_use_id":"toolu-inline","sessionId":"$sessionId","timestamp":"2026-12-01T10:00:03Z","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu-sc-read","content":"10 lines"}]}}""",
                    """{"type":"user","uuid":"u2","parentUuid":"a1","sessionId":"$sessionId","timestamp":"2026-12-01T10:00:05Z","cwd":"$dir","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu-inline","content":"calc.py has 10 lines"}]}}""",
                    """{"type":"user","uuid":"u3","parentUuid":"u2","sessionId":"$sessionId","timestamp":"2026-12-01T10:00:06Z","cwd":"$dir","toolUseResult":{"agentId":"disk001","resolvedModel":"claude-sonnet-5"},"message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu-disk","content":"test_calc.py has 3 tests"}]}}""",
                ),
        )
        // Write `<sessionId>/subagents/agent-disk001.jsonl` + `.meta.json` matching Claude Code 2.1.x layout.
        val encoded = ClaudeTranscriptStore.encodeProjectDirectory(dir)
        val subagentsDir = File(claudeHome(), "projects/$encoded/$sessionId/subagents").apply { mkdirs() }
        File(subagentsDir, "agent-disk001.meta.json").writeText(
            """{"agentType":"Explore","description":"Disk subagent","toolUseId":"toolu-disk","finished":true}""",
        )
        File(subagentsDir, "agent-disk001.jsonl").writeText(
            listOf(
                """{"type":"user","uuid":"su1","isSidechain":true,"agentId":"disk001","sessionId":"$sessionId","timestamp":"2026-12-01T10:00:02Z","message":{"role":"user","content":"Check test_calc.py"}}""",
                """{"type":"assistant","uuid":"sa1","parentUuid":"su1","isSidechain":true,"agentId":"disk001","sessionId":"$sessionId","timestamp":"2026-12-01T10:00:03Z","message":{"id":"m-disk-1","role":"assistant","content":[{"type":"tool_use","id":"toolu-disk-read","name":"Read","input":{"file_path":"test_calc.py"}}]}}""",
                """{"type":"user","uuid":"su2","parentUuid":"sa1","isSidechain":true,"agentId":"disk001","sessionId":"$sessionId","timestamp":"2026-12-01T10:00:04Z","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu-disk-read","content":"def test_add(): pass"}]}}""",
                """{"type":"assistant","uuid":"sa2","parentUuid":"su2","isSidechain":true,"agentId":"disk001","sessionId":"$sessionId","timestamp":"2026-12-01T10:00:04Z","message":{"id":"m-disk-2","role":"assistant","content":[{"type":"text","text":"Found test_add."}]}}""",
            ).joinToString("\n") + "\n",
        )

        val runtime = newRuntime()
        val messages = runtime.transcriptStore.parseTranscript(sessionId, dir)
        val assistantMsg = messages.first { it.info.role == "assistant" }
        val byId = assistantMsg.parts.associateBy { it.id }

        val inlineChat = byId.getValue("toolu-inline").toChatPart("m-main") as ChatPart.Tool
        val inlineMeta = inlineChat.subagent as SubagentMeta.ClaudeRun
        assertEquals("Explore", inlineMeta.subagentType)
        assertEquals("Inline sidechain", inlineMeta.description)
        assertEquals(1, inlineMeta.tools.size)
        assertEquals("Read", inlineMeta.tools.single().name)
        assertEquals(SubagentState.FINISHED, inlineMeta.state)

        val diskChat = byId.getValue("toolu-disk").toChatPart("m-main") as ChatPart.Tool
        val diskMeta = diskChat.subagent as SubagentMeta.ClaudeRun
        assertEquals("Explore", diskMeta.subagentType)
        assertEquals("Disk subagent", diskMeta.description)
        assertEquals("claude-sonnet-5", diskMeta.model)
        assertEquals("disk001", diskMeta.agentId)
        assertEquals(1, diskMeta.tools.size)
        assertEquals("Read", diskMeta.tools.single().name)
        assertTrue(diskMeta.parts.any { it is ChatPart.Text && it.text == "Found test_add." })
    }
}
