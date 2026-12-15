package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexAsyncQuestionTest {
    private val json = Json

    @Test
    fun `structured async questions stay inline without opening a pending request`() {
        val parser = CodexItemParser()
        val body =
            json.parseToJsonElement(
                """{"turnId":"t","item":{"type":"agentMessage","id":"a","delivery":"async","text":"Format?","questions":[
                    {"title":"Format?","options":["Table","List"]},{"title":"Note?","options":null}]}}""",
            ).jsonObject
        for (method in listOf("item/started", "item/completed", "item/completed")) {
            val result = parser.handleNotification("s", method, body)
            assertFalse(result.events.any { it is OpenCodeEvent.QuestionAsked })
            val part = result.messages.single().parts.single()
            assertEquals("Format?", part.text)
            assertEquals(listOf("Table", "List"), part.asyncQuestions.first().options.map { it.label })
            assertTrue(part.asyncQuestions.last().options.isEmpty())
            assertEquals(2, part.asyncQuestions.size)
        }
        val history = codexHistoryMessages("s", listOf(body)).single().parts.single()
        assertTrue(history.asyncQuestions.isEmpty())
        assertEquals("Format?", history.text)
    }

    @Test
    fun `ordinary lists and malformed async messages retain their original text`() {
        val cases =
            listOf(
                """"questions":[{"title":"Example"}]""",
                """"delivery":"async","questions":[{"title":"Example"},{"title":""}]""",
                """"delivery":"async","questions":[{"title":"Example","options":[1]}]""",
                """"delivery":"async","questions":null""",
            )
        for (extra in cases) {
            val body = """{"turnId":"t","item":{"id":"a","type":"agentMessage","text":"- Example",$extra}}"""
            val result = CodexItemParser().handleNotification("s", "item/completed", json.parseToJsonElement(body).jsonObject)
            val part = result.messages.single().parts.single()
            assertTrue(part.asyncQuestions.isEmpty())
            assertEquals("- Example", part.text)
        }
    }
}
