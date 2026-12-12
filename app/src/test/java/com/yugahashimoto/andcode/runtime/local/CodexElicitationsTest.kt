package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.McpDecision
import com.yugahashimoto.andcode.core.api.McpElicitation
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexElicitationsTest {
    private val events = mutableListOf<OpenCodeEvent>()
    private val pending = CodexElicitations { events.add(it) }
    private val schemaKey = "requestedSchema"
    private val rpc = JsonPrimitive(42)
    private val approval =
        obj(
            """{"threadId":"a","mode":"form","serverName":"codex_apps","message":"Create PR?",
            "_meta":{"tool_name":"create_pull_request","persist":"always","tool_params_display":null,"tool_params":{"base":"main"}},
            "requestedSchema":{"type":"object","properties":{},"required":null}}""",
        )

    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject

    @Test
    fun emptyApprovalWaitsForOneExplicitAction() =
        runBlocking {
            val replies = mutableListOf<JsonObject>()
            assertTrue(pending.receive(rpc, approval) { replies.add(it) })
            val request = (events.single() as OpenCodeEvent.QuestionAsked).request
            assertTrue(request.questions.isEmpty())
            assertTrue(request.elicitation?.details.orEmpty().contains("create_pull_request"))
            assertTrue(request.elicitation?.details.orEmpty().contains("main"))
            assertTrue(replies.isEmpty())
            assertTrue(pending.respond(request.id, McpDecision.ACCEPT, emptyList()))
            assertFalse(pending.respond(request.id, McpDecision.ACCEPT, emptyList()))
            assertEquals(obj("""{"action":"accept","content":{}}"""), replies.single())
            assertTrue(events.last() is OpenCodeEvent.QuestionReplied)
        }

    @Test
    fun declineAndCancelDoNotSendFieldValues() =
        runBlocking {
            for (decision in listOf(McpDecision.DECLINE, McpDecision.CANCEL)) {
                val replies = mutableListOf<JsonObject>()
                pending.receive(rpc, approval) { replies.add(it) }
                val id = pending.pending().single().id
                assertTrue(pending.respond(id, decision, listOf(listOf("private"))))
                assertEquals(obj("""{"action":"${decision.name.lowercase()}","content":null}"""), replies.single())
            }
        }

    @Test
    fun resolutionAndProcessRestartInvalidateOldCards() =
        runBlocking {
            pending.receive(rpc, approval) { error("stale") }
            val first = pending.pending().single()
            pending.resolve("other", rpc)
            pending.resolve(first.sessionId, JsonPrimitive("42"))
            assertEquals(first, pending.pending().single())
            pending.resolve(first.sessionId, rpc)
            assertTrue(pending.pending().isEmpty())
            pending.receive(rpc, approval) { error("new client") }
            assertFalse(pending.respond(first.id, McpDecision.ACCEPT, emptyList()))
            pending.clear()
            assertTrue(pending.pending().isEmpty())
        }

    @Test
    fun concurrentTapsCannotSendTwoReplies() =
        runBlocking {
            val start = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var writes = 0
            pending.receive(rpc, approval) {
                writes++
                start.complete(Unit)
                release.await()
            }
            val id = pending.pending().single().id
            val first = async { pending.respond(id, McpDecision.ACCEPT, emptyList()) }
            start.await()
            val second = async { pending.respond(id, McpDecision.DECLINE, emptyList()) }
            release.complete(Unit)
            assertTrue(first.await())
            assertFalse(second.await())
            assertEquals(1, writes)
        }

    @Test
    fun formPreservesTypesAndOmitsOptionalBlanks() {
        val fields =
            obj(
                """{"type":"object","required":["count","flags"],"properties":{
              "count":{"type":"integer","minimum":1},
              "flags":{"type":"array","items":{"anyOf":[{"const":"x","title":"One"},{"const":"y","title":"Two"}]}},
              "choice":{"type":"string","enum":["red","blue"]},
              "enabled":{"type":"boolean"},
              "name":{"type":"string"}}}""",
            )
        val form = requireNotNull(McpElicitation.parse(JsonObject(approval + (schemaKey to fields))))
        assertTrue(form.isBoolean(3))
        assertFalse(form.isBoolean(2))
        val answers = listOf(listOf("2"), listOf("One", "Two"), listOf("red"), listOf("false"), emptyList())
        assertNull(form.response(McpDecision.ACCEPT, listOf(listOf("0")) + answers.drop(1)))
        assertNull(form.response(McpDecision.ACCEPT, List(5) { emptyList() }))
        assertEquals(
            obj("""{"action":"accept","content":{"count":2,"flags":["x","y"],"choice":"red","enabled":false}}"""),
            form.response(McpDecision.ACCEPT, answers),
        )
    }

    @Test
    fun requiredFieldsCanContainEmptyValuesWhenTheirBoundsPermitIt() {
        val schema =
            obj(
                """{"type":"object","required":["text","tags"],"properties":{
                "text":{"type":"string","maxLength":0},
                "tags":{"type":"array","minItems":0,"maxItems":0,"items":{"type":"string","enum":["a"]}}}}""",
            )
        val form = requireNotNull(McpElicitation.parse(JsonObject(approval + (schemaKey to schema))))
        assertEquals(
            obj("""{"action":"accept","content":{"text":"","tags":[]}}"""),
            form.response(McpDecision.ACCEPT, listOf(emptyList(), emptyList())),
        )
        assertNull(form.response(McpDecision.ACCEPT, listOf(emptyList(), listOf("a"))))
    }

    @Test
    fun unsupportedAndMalformedFormsNeverBecomeEmptyApprovals() {
        assertFalse(pending.receive(rpc, null) {})
        assertFalse(pending.receive(rpc, JsonObject(approval - schemaKey)) {})
        assertFalse(pending.receive(rpc, JsonObject(approval + ("mode" to JsonPrimitive("unknown")))) {})
        assertTrue(pending.pending().isEmpty())
    }
}
