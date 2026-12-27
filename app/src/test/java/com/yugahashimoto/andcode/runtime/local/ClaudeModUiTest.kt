package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.ModStatusLine
import com.yugahashimoto.andcode.runtime.ModStatusSpan
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeModUiTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun rendered(
        tree: String,
        id: String = "andcode-ui-render-1",
    ) = """{"type":"control_response","response":{"subtype":"success","request_id":"$id","response":{"tree":$tree,"hooked":true}}}"""

    @Test
    fun `a row of texts becomes one line, with the gap and the look the mod gave`() {
        val tree =
            """{"type":"Box","props":{"flexDirection":"row","columnGap":1},"children":[
              {"type":"Text","children":["status"]},
              {"type":"Text","props":{"bold":true,"color":"green"},"children":["ready"]},
              {"type":"engine"}]}"""

        val read = ClaudeModUi.read(rendered(tree).replace("\n", ""), json)

        assertEquals(
            ClaudeModUi.Line.Rendered(
                ModStatusLine(
                    listOf(listOf(ModStatusSpan("status"), ModStatusSpan(" "), ModStatusSpan("ready", bold = true, color = "green"))),
                ),
            ),
            read,
        )
    }

    @Test
    fun `a column stacks its rows and nested text keeps the outer look`() {
        val tree =
            """{"type":"Box","props":{"flexDirection":"column"},"children":[
              {"type":"Text","props":{"dimColor":true},"children":["cache ",{"type":"Text","props":{"italic":true},"children":["warm"]}]},
              {"type":"Text","children":["timer 3m"]}]}"""

        val status = ClaudeModUi.statusOf(json.parseToJsonElement(tree))

        assertEquals(
            ModStatusLine(
                listOf(
                    listOf(ModStatusSpan("cache ", dim = true), ModStatusSpan("warm", italic = true, dim = true)),
                    listOf(ModStatusSpan("timer 3m")),
                ),
            ),
            status,
        )
    }

    @Test
    fun `an element the app does not know hides the whole line`() {
        val tree = """{"type":"Box","children":[{"type":"Text","children":["ok"]},{"type":"Svg","children":[]}]}"""
        assertNull(ClaudeModUi.statusOf(json.parseToJsonElement(tree)))
    }

    @Test
    fun `nothing drawn or a failed render is no line`() {
        assertNull(ClaudeModUi.statusOf(json.parseToJsonElement("""{"type":"Box","children":[{"type":"engine"}]}""")))
        val failed = """{"type":"control_response","response":{"subtype":"error","request_id":"andcode-ui-render-2","error":"no"}}"""
        assertEquals(ClaudeModUi.Line.Rendered(null), ClaudeModUi.read(failed, json))
    }

    @Test
    fun `answers to the handshake are taken, and the chat's own lines are left alone`() {
        val handshake = """{"type":"control_response","response":{"subtype":"success","request_id":"andcode-ui-init","response":{}}}"""
        assertEquals(ClaudeModUi.Line.Answered, ClaudeModUi.read(handshake, json))
        val models = """{"type":"control_response","response":{"subtype":"success","request_id":"list-1","response":{}}}"""
        assertEquals(ClaudeModUi.Line.Other, ClaudeModUi.read(models, json))
        val chat = """{"type":"assistant","message":{"content":[{"type":"text","text":"about ui_invalidate and andcode-ui-x"}]}}"""
        assertEquals(ClaudeModUi.Line.Other, ClaudeModUi.read(chat, json))
    }

    @Test
    fun `an invalidation asks again, and one that waits is answered`() {
        val request = """{"type":"control_request","request_id":"cli-7","request":{"subtype":"ui_invalidate","surface":"mobile"}}"""
        assertEquals(ClaudeModUi.Line.Invalidated("cli-7"), ClaudeModUi.read(request, json))
        assertEquals(ClaudeModUi.Line.Invalidated(null), ClaudeModUi.read("""{"type":"ui_invalidate"}""", json))
        assertTrue(ClaudeModUi.acknowledgeLine("cli-7").contains("\"request_id\":\"cli-7\""))
    }

    @Test
    fun `each render has its own request id`() {
        val first = ClaudeModUi.renderLine(1)
        assertTrue(first.contains("\"request_id\":\"andcode-ui-render-1\""))
        assertTrue(first.contains("\"component\":\"AbovePrompt\""))
        json.parseToJsonElement(first)
        ClaudeModUi.startLines.forEach { json.parseToJsonElement(it) }
    }
}
