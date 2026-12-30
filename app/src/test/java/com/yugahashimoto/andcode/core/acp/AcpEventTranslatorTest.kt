package com.yugahashimoto.andcode.core.acp

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpEventTranslatorTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `accumulates text and reasoning chunks and resets on endTurn`() {
        var counter = 0
        val translator = AcpEventTranslator(idGenerator = { "msg-${++counter}" })

        val start = translator.beginTurn("s1")
        assertTrue(start.single() is OpenCodeEvent.MessageUpdated)

        val c1 = translator.translateUpdate(AcpSessionUpdate.AgentMessageChunk("s1", "Hello "))
        val c2 = translator.translateUpdate(AcpSessionUpdate.AgentMessageChunk("s1", "world"))
        val part = (c2.single() as OpenCodeEvent.MessagePartUpdated).part
        assertEquals("msg-1:text", part.id)
        assertEquals("Hello world", part.text)
        assertEquals("Hello ", (c1.single() as OpenCodeEvent.MessagePartUpdated).part.text)

        val r1 = translator.translateUpdate(AcpSessionUpdate.AgentThoughtChunk("s1", "Step 1"))
        assertEquals("reasoning", (r1.single() as OpenCodeEvent.MessagePartUpdated).part.type)

        val end = translator.endTurn("s1")
        assertEquals(listOf(OpenCodeEvent.SessionIdle("s1")), end)

        val next = translator.translateUpdate(AcpSessionUpdate.AgentMessageChunk("s1", "Fresh"))
        assertEquals(2, next.size)
        assertTrue(next[0] is OpenCodeEvent.MessageUpdated)
        val nextPart = (next[1] as OpenCodeEvent.MessagePartUpdated).part
        assertEquals("msg-2:text", nextPart.id)
        assertEquals("Fresh", nextPart.text)
    }

    @Test
    fun `a shell call is named bash and keeps its command as the title`() {
        val translator = AcpEventTranslator(idGenerator = { "m1" })
        translator.beginTurn("s1")

        val started =
            translator.translateUpdate(
                AcpSessionUpdate.ToolCall("s1", "t1", "ls -la | head -2", "in_progress", "execute"),
            ).single() as OpenCodeEvent.MessagePartUpdated
        assertEquals("bash", started.part.tool)
        assertEquals("ls -la | head -2", started.part.state?.get("title")?.jsonPrimitive?.content)

        val renamed =
            translator.translateUpdate(
                AcpSessionUpdate.ToolCallUpdate("s1", "t1", status = "completed", title = "find . -name '*.kt'"),
            ).single() as OpenCodeEvent.MessagePartUpdated
        assertEquals("bash", renamed.part.tool)
        assertEquals("find . -name '*.kt'", renamed.part.state?.get("title")?.jsonPrimitive?.content)

        val updateOnly =
            translator.translateUpdate(
                AcpSessionUpdate.ToolCallUpdate(
                    sessionId = "s1",
                    toolCallId = "t2",
                    status = "in_progress",
                    title = "git diff",
                    kind = "execute",
                ),
            ).single() as OpenCodeEvent.MessagePartUpdated
        assertEquals("bash", updateOnly.part.tool)
        assertEquals("git diff", updateOnly.part.state?.get("title")?.jsonPrimitive?.content)
    }

    @Test
    fun `maps tool call lifecycle statuses, unknown tool updates, and ignored updates`() {
        val translator = AcpEventTranslator(idGenerator = { "m1" })
        translator.beginTurn("s1")

        val started =
            translator.translateUpdate(
                AcpSessionUpdate.ToolCall("s1", "t1", "Read README.md", "in_progress", "read"),
            ).single() as OpenCodeEvent.MessagePartUpdated
        assertEquals("tool", started.part.type)
        assertEquals("Read README.md", started.part.tool)
        assertEquals("running", started.part.state?.get("status")?.jsonPrimitive?.content)

        val finished =
            translator.translateUpdate(
                AcpSessionUpdate.ToolCallUpdate("s1", "t1", status = "completed", title = null),
            ).single() as OpenCodeEvent.MessagePartUpdated
        assertEquals("Read README.md", finished.part.tool)
        assertEquals("completed", finished.part.state?.get("status")?.jsonPrimitive?.content)

        val orphan =
            translator.translateUpdate(
                AcpSessionUpdate.ToolCallUpdate("s1", "unknown-id", status = "failed", title = null),
            ).single() as OpenCodeEvent.MessagePartUpdated
        assertEquals("unknown-id", orphan.part.tool)
        assertEquals("error", orphan.part.state?.get("status")?.jsonPrimitive?.content)

        assertTrue(translator.translateUpdate(AcpSessionUpdate.ModeChanged("s1", "code")).isEmpty())
        assertTrue(translator.translateUpdate(AcpSessionUpdate.Unknown("s1", "future")).isEmpty())
    }

    @Test
    fun `translates permission requests, preserves numeric id, and handles malformed params`() {
        val translator = AcpEventTranslator()
        val params =
            json.parseToJsonElement(
                """{"sessionId":"s1","toolCall":{"title":"Run shell","kind":"execute"}}""",
            ).jsonObject

        val event = translator.translatePermissionRequest(JsonPrimitive(42L), params)
        assertNotNull(event)
        assertEquals("42", event!!.request.id)
        assertEquals("s1", event.request.sessionId)
        assertEquals("execute", event.request.permission)
        assertEquals(listOf("Run shell"), event.request.patterns)
        assertEquals(JsonPrimitive(42L), translator.takePermissionRequestId("42"))
        assertNull(translator.takePermissionRequestId("42"))

        assertNull(translator.translatePermissionRequest(JsonPrimitive(1L), null))
        val badParams = json.parseToJsonElement("""{"sessionId":{"nested":true}}""").jsonObject
        assertNull(translator.translatePermissionRequest(JsonPrimitive(2L), badParams))
    }

    @Test
    fun `text after a tool call starts a new part so the order is kept`() {
        val translator = AcpEventTranslator(idGenerator = { "m1" })
        translator.beginTurn("s1")

        val before = translator.translateUpdate(AcpSessionUpdate.AgentMessageChunk("s1", "Let me look. "))
        translator.translateUpdate(AcpSessionUpdate.ToolCall("s1", "t1", "Read", "in_progress"))
        val after = translator.translateUpdate(AcpSessionUpdate.AgentMessageChunk("s1", "Done."))
        val afterMore = translator.translateUpdate(AcpSessionUpdate.AgentMessageChunk("s1", " All good."))

        assertEquals("m1:text", (before.single() as OpenCodeEvent.MessagePartUpdated).part.id)
        val afterPart = (after.single() as OpenCodeEvent.MessagePartUpdated).part
        assertEquals("m1:text:1", afterPart.id)
        assertEquals("Done.", afterPart.text)
        assertEquals("Done. All good.", (afterMore.single() as OpenCodeEvent.MessagePartUpdated).part.text)
    }

    @Test
    fun `a tool update without a status keeps the last status`() {
        val translator = AcpEventTranslator(idGenerator = { "m1" })
        translator.beginTurn("s1")
        translator.translateUpdate(AcpSessionUpdate.ToolCall("s1", "t1", "Read", "in_progress"))
        translator.translateUpdate(AcpSessionUpdate.ToolCallUpdate("s1", "t1", status = "completed"))

        val renamed =
            translator.translateUpdate(
                AcpSessionUpdate.ToolCallUpdate("s1", "t1", status = null, title = "Read README.md"),
            ).single() as OpenCodeEvent.MessagePartUpdated

        assertEquals("Read README.md", renamed.part.tool)
        assertEquals("completed", renamed.part.state?.get("status")?.jsonPrimitive?.content)
    }

    @Test
    fun `numeric and string permission ids with the same text stay apart`() {
        val translator = AcpEventTranslator()
        val params = json.parseToJsonElement("""{"sessionId":"s1"}""").jsonObject

        val numeric = translator.translatePermissionRequest(JsonPrimitive(1L), params)!!.request.id
        val string = translator.translatePermissionRequest(JsonPrimitive("1"), params)!!.request.id

        assertTrue(numeric != string)
        assertEquals(JsonPrimitive(1L), translator.takePermissionRequestId(numeric))
        assertEquals(JsonPrimitive("1"), translator.takePermissionRequestId(string))
    }
}
