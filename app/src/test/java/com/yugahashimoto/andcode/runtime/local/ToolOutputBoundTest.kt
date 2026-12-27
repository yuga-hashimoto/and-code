package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.feature.chat.ChatPart
import com.yugahashimoto.andcode.feature.chat.MAX_TOOL_OUTPUT_CHARS
import com.yugahashimoto.andcode.feature.chat.toChatPart
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolOutputBoundTest {
    @Test
    fun `a message whose tool output fits is returned unchanged`() {
        val message = message(toolPart("t1", JsonPrimitive("done")))

        assertSame(message, message.withBoundedToolOutput())
    }

    @Test
    fun `a long string output keeps its tail`() {
        val output = "head-" + "x".repeat(100_000) + "-tail"
        val bounded = message(toolPart("t1", JsonPrimitive(output))).withBoundedToolOutput(maxChars = 1_000)

        val kept = (bounded.parts.single().state?.get("output") as JsonPrimitive).content
        assertEquals(1_000, kept.length)
        assertTrue(kept.endsWith("-tail"))
        assertEquals(output.takeLast(1_000), kept)
    }

    @Test
    fun `the tail does not start inside a surrogate pair`() {
        // Each emoji is two chars, so an odd bound lands between the halves of a pair.
        val output = "😀".repeat(10)
        val bounded = message(toolPart("t1", JsonPrimitive(output))).withBoundedToolOutput(maxChars = 5)

        val kept = (bounded.parts.single().state?.get("output") as JsonPrimitive).content
        assertEquals("😀".repeat(2), kept)
    }

    @Test
    fun `other state and other parts are left alone`() {
        val big = "y".repeat(50_000)
        val text = OpenCodePart(id = "text", type = "text", text = big)
        val tool =
            toolPart("t1", JsonPrimitive(big)).copy(
                state =
                    mapOf(
                        "status" to JsonPrimitive("completed"),
                        "input" to JsonPrimitive(big),
                        "output" to JsonPrimitive(big),
                    ),
            )
        val bounded = message(text, tool).withBoundedToolOutput(maxChars = 1_000)

        assertSame(text, bounded.parts[0])
        val state = bounded.parts[1].state.orEmpty()
        assertEquals(JsonPrimitive("completed"), state["status"])
        assertEquals(JsonPrimitive(big), state["input"])
        assertEquals(1_000, (state["output"] as JsonPrimitive).content.length)
    }

    @Test
    fun `a large structured result is dropped and a small one is kept`() {
        val small = JsonObject(mapOf("content" to JsonArray(listOf(JsonPrimitive("ok")))))
        val large = JsonObject(mapOf("content" to JsonArray(listOf(JsonPrimitive("z".repeat(50_000))))))

        val keptSmall = message(toolPart("t1", small)).withBoundedToolOutput(maxChars = 1_000)
        val droppedLarge = message(toolPart("t2", large)).withBoundedToolOutput(maxChars = 1_000)

        assertEquals(small, keptSmall.parts.single().state?.get("output"))
        assertNull(droppedLarge.parts.single().state?.get("output"))
        assertEquals(JsonPrimitive("completed"), droppedLarge.parts.single().state?.get("status"))
    }

    @Test
    fun `a structured result of exactly the bound is kept`() {
        // The object's one key counts towards the budget along with its text.
        val key = "content"
        val atBound = JsonObject(mapOf(key to JsonPrimitive("z".repeat(1_000 - key.length))))
        val overBound = JsonObject(mapOf(key to JsonPrimitive("z".repeat(1_000 - key.length + 1))))

        assertEquals(
            atBound,
            message(toolPart("t1", atBound)).withBoundedToolOutput(maxChars = 1_000).parts.single().state?.get("output"),
        )
        assertNull(
            message(toolPart("t2", overBound)).withBoundedToolOutput(maxChars = 1_000).parts.single().state?.get("output"),
        )
    }

    @Test
    fun `dropping a structured result leaves the chat showing what it showed before`() {
        val large = JsonObject(mapOf("content" to JsonArray(listOf(JsonPrimitive("z".repeat(50_000))))))
        val original = toolPart("t1", large)
        val bounded = message(original).withBoundedToolOutput().parts.single()

        val before = original.toChatPart("m1") as ChatPart.Tool
        val after = bounded.toChatPart("m1") as ChatPart.Tool

        assertNull(before.output)
        assertEquals(before, after)
    }

    @Test
    fun `non-string primitives are left alone`() {
        val message = message(toolPart("t1", JsonPrimitive(12345)), toolPart("t2", JsonNull))

        assertSame(message, message.withBoundedToolOutput(maxChars = 1))
    }

    @Test
    fun `the stored bound stays above the limit the chat displays`() {
        // The chat decides whether to say "output truncated" from the stored length, so a bound at
        // or below its display limit would hide that a tool printed more.
        assertTrue(MAX_STORED_TOOL_OUTPUT_CHARS > MAX_TOOL_OUTPUT_CHARS)
    }

    @Test
    fun `the chat shows the same output and the same truncation flag after bounding`() {
        val output = (1..30_000).joinToString("\n") { "line $it" }
        val original = toolPart("t1", JsonPrimitive(output))
        val bounded = message(original).withBoundedToolOutput().parts.single()

        val before = original.toChatPart("m1") as ChatPart.Tool
        val after = bounded.toChatPart("m1") as ChatPart.Tool

        assertTrue(before.outputTruncated)
        assertNotNull(after.output)
        assertEquals(before.output, after.output)
        assertEquals(before.outputTruncated, after.outputTruncated)
    }

    @Test
    fun `an output the chat would flag as truncated is still longer than the chat limit once bounded`() {
        val bounded =
            message(toolPart("t1", JsonPrimitive("a".repeat(MAX_STORED_TOOL_OUTPUT_CHARS * 4))))
                .withBoundedToolOutput()
                .parts
                .single()

        val chat = bounded.toChatPart("m1") as ChatPart.Tool
        assertTrue(chat.outputTruncated)
    }

    @Test
    fun `nested subagent_parts tool outputs are bounded recursively`() {
        val huge = "x".repeat(500)
        val child =
            kotlinx.serialization.json.buildJsonObject {
                put("id", JsonPrimitive("child-1"))
                put("type", JsonPrimitive("tool"))
                put("tool", JsonPrimitive("Bash"))
                put(
                    "state",
                    kotlinx.serialization.json.buildJsonObject {
                        put("status", JsonPrimitive("completed"))
                        put("output", JsonPrimitive(huge))
                    },
                )
            }
        val parent =
            OpenCodePart(
                id = "task-1",
                sessionId = "s1",
                messageId = "m1",
                type = "tool",
                tool = "Task",
                state =
                    mapOf(
                        "status" to JsonPrimitive("completed"),
                        ClaudeStreamJsonParser.SUBAGENT_PARTS_STATE_KEY to kotlinx.serialization.json.JsonArray(listOf(child)),
                    ),
            )

        val bounded = message(parent).withBoundedToolOutput(maxChars = 50).parts.single()
        val children = bounded.state?.get(ClaudeStreamJsonParser.SUBAGENT_PARTS_STATE_KEY) as kotlinx.serialization.json.JsonArray
        val boundedChild = children.single() as kotlinx.serialization.json.JsonObject
        val childOutput = ((boundedChild["state"] as kotlinx.serialization.json.JsonObject)["output"] as JsonPrimitive).content
        assertEquals(50, childOutput.length)
    }

    /** The store shortens its own copy, but the parser keeps the parts of a turn until the turn ends. */
    @Test
    fun `a Codex tool call keeps a short result but not a picture`() {
        fun output(data: String): JsonElement? {
            val params =
                """{"turnId":"turn1","item":{"type":"mcpToolCall","id":"i1","tool":"android_adb_screenshot","status":"completed",""" +
                    """"arguments":{},"result":{"content":[{"type":"image","data":"$data","mimeType":"image/jpeg"}]}}}"""
            val parsed = CodexItemParser().handleNotification("s1", "item/completed", Json.parseToJsonElement(params).jsonObject)
            return parsed.messages.single().parts.single().state?.get("output")
        }

        assertTrue(output("/9j/4AAQ") is JsonObject)
        assertNull(output("A".repeat(MAX_STORED_TOOL_OUTPUT_CHARS)))
    }

    private fun message(vararg parts: OpenCodePart) =
        OpenCodeMessage(
            info = OpenCodeMessageInfo(id = "m1", sessionId = "s1", role = "assistant"),
            parts = parts.toList(),
        )

    private fun toolPart(
        id: String,
        output: kotlinx.serialization.json.JsonElement,
    ) = OpenCodePart(
        id = id,
        sessionId = "s1",
        messageId = "m1",
        type = "tool",
        tool = "bash",
        state = mapOf("status" to JsonPrimitive("completed"), "output" to output),
    )
}
