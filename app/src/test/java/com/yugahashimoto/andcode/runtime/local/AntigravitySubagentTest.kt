package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.feature.chat.ChatPart
import com.yugahashimoto.andcode.feature.chat.SubagentMeta
import com.yugahashimoto.andcode.feature.chat.SubagentState
import com.yugahashimoto.andcode.feature.chat.toChatMessages
import com.yugahashimoto.andcode.feature.chat.toChatPart
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AntigravitySubagentTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }

    private fun resource(name: String): List<String> =
        javaClass.classLoader!!.getResourceAsStream("antigravity/$name")!!.bufferedReader().readLines().filter(String::isNotBlank)

    private fun transcriptRecords(): List<JsonObject> =
        resource("subagent-transcript.jsonl").map { json.parseToJsonElement(it) as JsonObject }

    private fun jsonl(vararg lines: String) = lines.joinToString("\n")

    private fun records(vararg lines: String) = lines.map { json.parseToJsonElement(it) as JsonObject }

    @Test
    fun `stream fixture yields one running subagent card carrying the child's transcript path`() {
        val parser = AntigravityStreamJsonParser("s1", json)
        val parsed = resource(STREAM_FIXTURE).map(parser::parse)

        val withCards = parsed.filter { it.subagentParts.isNotEmpty() }
        assertEquals("ACTIVE then DONE", 2, withCards.size)
        // The ACTIVE line has no child yet, so there is nothing to tail.
        assertNull(AntigravitySubagentTranscript.logUri(withCards[0].subagentParts.single()))

        val part = withCards[1].subagentParts.single()
        assertEquals(withCards[0].subagentParts.single().id, part.id)
        assertEquals(ANTIGRAVITY_SUBAGENT_TOOL, part.tool)
        assertEquals(
            "file:///root/.gemini/antigravity-cli/brain/71a34dec-6b3b-49ac-a265-83fb0f7b0e0f/.system_generated/logs/transcript.jsonl",
            AntigravitySubagentTranscript.logUri(part),
        )
        // DONE ends the launch only; the child is still working.
        assertTrue(AntigravitySubagentTranscript.isRunning(part))
        assertTrue(withCards[1].events.single() is OpenCodeEvent.MessagePartUpdated)

        val meta = part.toChatPart("m")!!.let { (it as ChatPart.Tool).subagent } as SubagentMeta.ClaudeRun
        assertEquals("research", meta.subagentType)
        assertEquals("Greeter", meta.description)
        assertEquals("Say hello in one word. Do not edit any files.", meta.prompt)
        assertEquals("71a34dec-6b3b-49ac-a265-83fb0f7b0e0f", meta.agentId)
        assertEquals(SubagentState.STARTED, meta.state)

        // The turn's final message keeps the card (with its path) and the reply text.
        val message = parsed.single { it.messages.isNotEmpty() }.messages.single()
        assertTrue(message.parts.any { it.id == part.id })
        assertEquals("Launched a subagent to say hello; waiting for its reply.\nThe subagent said: **Hello**\n", message.text)
    }

    @Test
    fun `several subagents in one step become several cards and a launch without a path settles at the result`() {
        val parser = AntigravityStreamJsonParser("s1", json)
        val parsed =
            parser.parse(
                """{"event":"step_update","step_update":{"conversation_id":"p","step_index":2,"state":"ACTIVE",""" +
                    """"step_type":"subagent","tool_name":"invoke_subagent","subagent_info":{"subagents":[""" +
                    """{"type_name":"a","role":"A","initial_prompt":"x"},""" +
                    """{"type_name":"b","role":"B","initial_prompt":"y","future_field":1}]}}}""",
            )
        assertEquals(2, parsed.subagentParts.size)
        assertEquals(2, parsed.subagentParts.mapNotNull { it.id }.toSet().size)

        val result = parser.parse("""{"event":"result","result":{"conversation_id":"p","status":"SUCCESS","response":"ok"}}""")
        val settled = result.messages.single().parts.filter { it.tool == ANTIGRAVITY_SUBAGENT_TOOL }
        assertEquals(2, settled.size)
        assertFalse(settled.any(AntigravitySubagentTranscript::isRunning))
    }

    @Test
    fun `a subagent step without the list is ignored`() {
        val parsed =
            AntigravityStreamJsonParser("s1", json).parse(
                """{"event":"step_update","step_update":{"conversation_id":"p","step_index":2,"state":"DONE","step_type":"subagent"}}""",
            )
        assertTrue(parsed.subagentParts.isEmpty())
        assertTrue(parsed.events.isEmpty())
    }

    @Test
    fun `transcript fixture maps tool calls, tool output and the reply, and is finished`() {
        val snapshot = AntigravitySubagentTranscript.parse(transcriptRecords(), "p-sub", "s1")

        assertTrue(snapshot.finished)
        assertEquals(EXPECTED_REPLY, snapshot.reply)
        assertEquals(4, snapshot.recordCount)
        val tool = snapshot.parts.single { it.type == PART_TYPE_TOOL }
        assertEquals("send_message", tool.tool)
        val toolState = requireNotNull(tool.state)
        assertEquals(STATUS_COMPLETED, (toolState[KEY_STATUS] as JsonPrimitive).content)
        assertTrue((toolState["output"] as JsonPrimitive).content.contains("Message sent"))
        assertEquals(EXPECTED_REPLY, snapshot.parts.single { it.type == "text" }.text)
    }

    @Test
    fun `a child that is still calling tools is running with its last call running`() {
        val snapshot =
            AntigravitySubagentTranscript.parse(
                transcriptRecords().take(2),
                "p-sub",
                "s1",
            )

        assertFalse(snapshot.finished)
        assertNull(snapshot.reply)
        assertEquals("running", (requireNotNull(snapshot.parts.single().state)[KEY_STATUS] as JsonPrimitive).content)
    }

    @Test
    fun `a planner response with content and a tool call is not the end of the child`() {
        val snapshot =
            AntigravitySubagentTranscript.parse(
                records(
                    """{"step_index":1,"type":"PLANNER_RESPONSE","status":"DONE","content":"Looking",""" +
                        """"tool_calls":[{"name":"view_file","args":{"File":"a"}}]}""",
                    """{"step_index":2,"type":"GENERIC","status":"DONE","content":"file body"}""",
                ),
                "p",
                "s1",
            )

        assertFalse(snapshot.finished)
        assertEquals(listOf("text", PART_TYPE_TOOL), snapshot.parts.map { it.type })
        assertEquals(STATUS_COMPLETED, (requireNotNull(snapshot.parts[1].state)[KEY_STATUS] as JsonPrimitive).content)
    }

    @Test
    fun `applying a finished snapshot completes the card and the read-only view shows prompt, tool and reply`() {
        val parser = AntigravityStreamJsonParser("s1", json)
        val launched = resource(STREAM_FIXTURE).map(parser::parse).flatMap { it.subagentParts }.last()
        val snapshot = AntigravitySubagentTranscript.parse(transcriptRecords(), requireNotNull(launched.id), "s1")

        val done = AntigravitySubagentTranscript.apply(launched, snapshot, json)

        assertFalse(AntigravitySubagentTranscript.isRunning(done))
        assertTrue(requireNotNull(done.state)[ClaudeStreamJsonParser.SUBAGENT_PARTS_STATE_KEY] is JsonArray)
        val run = (done.toChatPart("m") as ChatPart.Tool).subagent as SubagentMeta.ClaudeRun
        assertEquals(SubagentState.FINISHED, run.state)
        assertEquals(EXPECTED_REPLY, run.resultPreview)
        assertEquals(2, run.parts.size)

        val messages = run.toChatMessages()
        assertEquals(2, messages.size)
        assertTrue(messages[0].isUser)
        assertEquals(1, messages[1].parts.filterIsInstance<ChatPart.Tool>().size)
        assertEquals(1, messages[1].parts.filterIsInstance<ChatPart.Text>().size)
    }

    @Test
    fun `reads a transcript from disk and skips a half-written last line`() {
        val file = temp.newFile("transcript.jsonl")
        file.writeText(jsonl(resource("subagent-transcript.jsonl").first(), """{"step_index":1,"type":"PLANNER_RESP"""))

        val records = AntigravitySubagentTranscript.readRecords(file, json)

        assertEquals(1, records.size)
    }

    @Test
    fun `maps a guest log uri into the rootfs and refuses to leave it`() {
        val rootfs = temp.newFolder("rootfs")
        val uri = "file:///root/.gemini/antigravity-cli/brain/c1/.system_generated/logs/transcript.jsonl"

        val mapped = AntigravitySubagentTranscript.hostFile(rootfs, uri)

        assertNotNull(mapped)
        assertEquals(File(rootfs, "root/.gemini/antigravity-cli/brain/c1/.system_generated/logs/transcript.jsonl"), mapped)
        assertEquals(File(rootfs, "root/a b.jsonl"), AntigravitySubagentTranscript.hostFile(rootfs, "file:///root/a%20b.jsonl"))
        assertNull(AntigravitySubagentTranscript.hostFile(rootfs, "file:///root/../../etc/passwd"))
        assertNull(AntigravitySubagentTranscript.hostFile(rootfs, "https://example.com/x"))
        assertNull(AntigravitySubagentTranscript.hostFile(rootfs, "file:///"))
        assertNull(AntigravitySubagentTranscript.hostFile(rootfs, "relative/path"))
    }

    @Test
    fun `message store replaces a stored part by id and reports a miss`() {
        val store = AntigravityMessageStore(File(temp.root, "messages.json"), json)
        val parser = AntigravityStreamJsonParser("s1", json)
        val parsed = resource(STREAM_FIXTURE).map(parser::parse)
        val part = parsed.flatMap { it.subagentParts }.last()
        store.append("s1", parsed.single { it.messages.isNotEmpty() }.messages.single())

        val done = AntigravitySubagentTranscript.settled(part, STATUS_COMPLETED)
        assertTrue(store.replacePart("s1", done))
        val stored = store.list("s1").single().parts.single { it.id == part.id }
        assertFalse(AntigravitySubagentTranscript.isRunning(stored))
        assertFalse(store.replacePart("s1", OpenCodePart(id = "missing", type = PART_TYPE_TOOL)))
        assertFalse(store.replacePart("other", done))
    }

    @Test
    fun `a failed turn that launched a subagent still yields a message holding its card`() {
        val parser = AntigravityStreamJsonParser("s1", json)
        val stream = resource(STREAM_FIXTURE)
        val launched = stream.dropLast(1).map(parser::parse).last { it.subagentParts.isNotEmpty() }.subagentParts.single()

        val failed = parser.parse(FAILED_RESULT)
        assertTrue(failed.turnFinished)
        assertTrue("a failed result stores no reply of its own", failed.messages.isEmpty())

        val message = checkNotNull(parser.interruptedMessage()) { "expected the launched card to be kept" }
        assertEquals("assistant", message.info.role)
        val card = message.parts.single { it.id == launched.id }
        // Still running: its tailer settles it from the child's transcript.
        assertTrue(AntigravitySubagentTranscript.isRunning(card))
        assertEquals(AntigravitySubagentTranscript.logUri(launched), AntigravitySubagentTranscript.logUri(card))
    }

    @Test
    fun `a failed turn without a subagent still stores nothing`() {
        val parser = AntigravityStreamJsonParser("s1", json)
        parser.parse(FAILED_RESULT)

        assertNull(parser.interruptedMessage())
    }

    private companion object {
        private const val STREAM_FIXTURE = "subagent-stream.jsonl"
        private const val FAILED_RESULT = """{"event":"result","result":{"status":"ERROR","error":"quota exceeded"}}"""
        private const val EXPECTED_REPLY = "Hello"
        private const val STATUS_COMPLETED = "completed"
        private const val KEY_STATUS = "status"
        private const val PART_TYPE_TOOL = "tool"
    }
}
