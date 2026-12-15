package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.RunRetry
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val ITEM_STARTED = "item/started"
private const val ITEM_COMPLETED = "item/completed"
private const val MESSAGE_DELTA = "item/agentMessage/delta"

/**
 * The `userMessage`/`error` fixtures below are the real notification lines a live, unauthenticated
 * `codex app-server` (0.155.1) sent back when driven directly over stdio - see docs/CODEX.md. The
 * `agentMessage`/`commandExecution` fixtures could not be captured the same way (they only appear
 * once a turn actually runs against a signed-in account), so they are built from the protocol's own
 * published JSON Schema (`codex app-server generate-json-schema`) instead.
 */
class CodexItemParserTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun parse(
        sessionId: String,
        method: String,
        params: String,
    ) = CodexItemParser().handleNotification(sessionId, method, json.parseToJsonElement(params).jsonObject)

    @Test
    fun `structured async questions stay inline without opening a pending request`() {
        val parser = CodexItemParser()
        val body =
            json.parseToJsonElement(
                """{"turnId":"t","item":{"type":"agentMessage","id":"a","delivery":"async","text":"Format?","questions":[
                    {"title":"Format?","options":["Table","List"]},{"title":"Note?","options":null}]}}""",
            ).jsonObject
        for (method in listOf(ITEM_STARTED, ITEM_COMPLETED, ITEM_COMPLETED)) {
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
            val part = parse("s", ITEM_COMPLETED, body).messages.single().parts.single()
            assertTrue(part.asyncQuestions.isEmpty())
            assertEquals("- Example", part.text)
        }
    }

    @Test
    fun `a steer splits the live reply and history while late updates keep their original position`() {
        val parser = CodexItemParser()

        fun entry(item: String) = json.parseToJsonElement("""{"turnId":"t","item":$item}""").jsonObject
        val before = entry("""{"id":"a","type":"agentMessage","text":"checking"}""")
        val steer = entry("""{"id":"u","type":"userMessage","content":[{"type":"text","text":"also"}]}""")
        val after = entry("""{"id":"b","type":"agentMessage","text":"done"}""")

        fun messageId(
            item: JsonObject,
            method: String = ITEM_COMPLETED,
        ) = parser.handleNotification("s", method, item).messages.single().info.id

        fun delta(id: String): String {
            val params = json.parseToJsonElement("""{"turnId":"t","itemId":"$id","delta":"x"}""").jsonObject
            val event = parser.handleNotification("s", MESSAGE_DELTA, params).events.single()
            return (event as OpenCodeEvent.MessagePartDelta).messageId
        }

        val first = messageId(before, ITEM_STARTED)
        assertEquals("u", messageId(steer, ITEM_STARTED))
        val second = delta("b")
        assertFalse(first == second)
        assertEquals("u", messageId(steer))
        assertEquals(first, delta("a"))
        assertEquals(first, messageId(before))
        assertEquals(second, messageId(after))
        val history = codexHistoryMessages("s", listOf(before, steer, after))
        assertEquals(listOf(first, "u", second), history.map { it.info.id })
        parser.forgetTurn("t")
        assertEquals(first, messageId(after))
    }

    @Test
    fun `a userMessage item becomes its own user message`() {
        val parsed =
            parse(
                "t1",
                ITEM_STARTED,
                """
                {"item":{"type":"userMessage","id":"01a0baa0-2b85-7782-bb09-972122d20be2","clientId":null,
                 "content":[{"type":"text","text":"say hi","text_elements":[]}]},
                 "threadId":"t1","turnId":"01a0baa0-2b38-7a40-a2cf-14411c603b9f","startedAtMs":1789837454213}
                """.trimIndent(),
            )

        val message = parsed.messages.single()
        assertEquals("user", message.info.role)
        assertEquals("say hi", message.text)
        assertEquals(OpenCodeEvent.MessageUpdated(message.info), parsed.events.single())
    }

    @Test
    fun `a userMessage image becomes a file part so the echo shows the attachment`() {
        val parsed =
            parse(
                "t1",
                ITEM_STARTED,
                """
                {"item":{"type":"userMessage","id":"um-1","clientId":null,
                 "content":[{"type":"text","text":"What's on the picture?","text_elements":[]},
                            {"type":"image","detail":null,"url":"data:image/png;base64,iVBORw0KGgo="}]},
                 "threadId":"t1","turnId":"turn-1","startedAtMs":1}
                """.trimIndent(),
            )

        val parts = parsed.messages.single().parts
        assertEquals(2, parts.size)
        assertEquals("text", parts[0].type)
        assertEquals("What's on the picture?", parts[0].text)
        val file = parts[1]
        assertEquals("file", file.type)
        assertEquals("image/png", file.mime)
        assertEquals("data:image/png;base64,iVBORw0KGgo=", file.url)
        assertEquals("attachment-1.png", file.filename)
        assertEquals(OpenCodeEvent.MessageUpdated(parsed.messages.single().info), parsed.events.single())
    }

    @Test
    fun `a userMessage localImage resolves from its path`() {
        val parsed =
            parse(
                "t1",
                ITEM_STARTED,
                """
                {"item":{"type":"userMessage","id":"um-2","clientId":null,
                 "content":[{"type":"text","text":"look","text_elements":[]},
                            {"type":"localImage","detail":null,"path":"/tmp/shot.jpeg"}]},
                 "threadId":"t1","turnId":"turn-1","startedAtMs":1}
                """.trimIndent(),
            )

        val file = parsed.messages.single().parts[1]
        assertEquals("/tmp/shot.jpeg", file.url)
        assertEquals("image/jpeg", file.mime)
    }

    @Test
    fun `a userMessage with only non-image content stays text-only`() {
        val parsed =
            parse(
                "t1",
                ITEM_STARTED,
                """
                {"item":{"type":"userMessage","id":"um-3","clientId":null,
                 "content":[{"type":"text","text":"speak","text_elements":[]},
                            {"type":"audio","url":"data:audio/wav;base64,AAAA"}]},
                 "threadId":"t1","turnId":"turn-1","startedAtMs":1}
                """.trimIndent(),
            )

        val parts = parsed.messages.single().parts
        assertEquals(1, parts.size)
        assertEquals("text", parts.single().type)
    }

    @Test
    fun `a non-retrying error ends the turn`() {
        val parsed =
            parse(
                "t1",
                "error",
                """
                {"error":{"message":"fatal","codexErrorInfo":null,"additionalDetails":null,"misalignment":null},
                 "willRetry":false,"threadId":"t1","turnId":"turn-1"}
                """.trimIndent(),
            )

        assertTrue(parsed.events.any { it is OpenCodeEvent.SessionError })
        assertTrue(parsed.events.any { it is OpenCodeEvent.SessionIdle })
    }

    @Test
    fun `a retrying error does not end the turn`() {
        val parsed =
            parse(
                "t1",
                "error",
                """
                {"error":{"message":"Reconnecting... 2/5","codexErrorInfo":{"responseStreamDisconnected":{"httpStatusCode":401}},
                 "additionalDetails":"unexpected status 401","misalignment":null},
                 "willRetry":true,"threadId":"t1","turnId":"turn-1"}
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                OpenCodeEvent.SessionStatusChanged(
                    "t1",
                    "retry",
                    RunRetry(attempt = 2, message = "Reconnecting... 2/5"),
                ),
            ),
            parsed.events,
        )
        assertTrue(parsed.events.none { it is OpenCodeEvent.SessionError })
        assertTrue(parsed.events.none { it is OpenCodeEvent.SessionIdle })
    }

    @Test
    fun `a retry without an attempt number starts at one`() {
        val parsed =
            parse(
                "t1",
                "error",
                """
                {"error":{"message":"Reconnecting... waiting for network"},
                 "willRetry":true,"threadId":"t1","turnId":"turn-1"}
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                OpenCodeEvent.SessionStatusChanged(
                    "t1",
                    "retry",
                    RunRetry(attempt = 1, message = "Reconnecting... waiting for network"),
                ),
            ),
            parsed.events,
        )
    }

    @Test
    fun `an agentMessage item becomes assistant text, grouped by turn`() {
        val parser = CodexItemParser()
        val first =
            parser.handleNotification(
                "t1",
                ITEM_COMPLETED,
                json.parseToJsonElement(
                    """{"item":{"type":"agentMessage","id":"item-1","text":"Hello!","delivery":"async","phase":null,
                        "memoryCitation":null,"questions":null},"threadId":"t1","turnId":"turn-1","completedAtMs":1}""",
                ).jsonObject,
            )

        val message = first.messages.single()
        assertEquals("assistant", message.info.role)
        assertEquals("Hello!", message.text)
        assertEquals("codex-turn-turn-1", message.info.id)
    }

    @Test
    fun `an agentMessage delta streams a part id matching the item's own eventual part id`() {
        val delta =
            parse(
                "t1",
                MESSAGE_DELTA,
                """{"threadId":"t1","turnId":"turn-1","itemId":"item-1","delta":"Hel"}""",
            )

        val event = delta.events.single() as OpenCodeEvent.MessagePartDelta
        assertEquals("item-1-text", event.partId)
    }

    @Test
    fun `an agentMessage delta with no itemId is dropped rather than keyed by turnId`() {
        // itemId is a required field per AgentMessageDeltaNotification's schema; a line missing it
        // is an unrecognized shape, not one this parser should guess a key for (see docs/CODEX.md).
        val delta =
            parse(
                "t1",
                MESSAGE_DELTA,
                """{"threadId":"t1","turnId":"turn-1","delta":"Hel"}""",
            )

        assertTrue(delta.events.isEmpty())
    }

    @Test
    fun `a commandExecution item becomes a tool part with status and output`() {
        val parsed =
            parse(
                "t1",
                ITEM_COMPLETED,
                """
                {"item":{"type":"commandExecution","id":"cmd-1","command":"ls -la","status":"completed",
                 "aggregatedOutput":"total 0\n","exitCode":0,"durationMs":12,"cwd":null,"source":null,
                 "commandActions":null,"pluginId":null,"processId":null,"scriptPath":null},
                 "threadId":"t1","turnId":"turn-2","completedAtMs":1}
                """.trimIndent(),
            )

        val part = parsed.messages.single().parts.single()
        assertEquals("tool", part.type)
        assertEquals("bash", part.tool)
        assertEquals("completed", part.state?.get("status")?.jsonPrimitive?.content)
    }

    @Test
    fun `a declined commandExecution maps to error rather than running forever`() {
        val parsed =
            parse(
                "t1",
                ITEM_COMPLETED,
                """
                {"item":{"type":"commandExecution","id":"cmd-2","command":"rm -rf build","status":"declined",
                 "aggregatedOutput":null,"exitCode":null,"durationMs":null,"cwd":null,"source":null,
                 "commandActions":null,"pluginId":null,"processId":null,"scriptPath":null},
                 "threadId":"t1","turnId":"turn-2","completedAtMs":1}
                """.trimIndent(),
            )

        val part = parsed.messages.single().parts.single()
        assertEquals("tool", part.type)
        assertEquals("error", part.state?.get("status")?.jsonPrimitive?.content)
    }

    // Shape from a real image_gen run on a device (codex-cli 0.155.1): the v2 `imageGeneration`
    // item with the PNG base64 in `result` (shortened here) and the file Codex saved in `savedPath`.
    private fun imageGenerationItem(
        status: String,
        savedPath: String?,
        result: String = "iVBORw0KGgoAAAANSUhEUg",
    ) = """
        {"item":{"type":"imageGeneration","id":"exec-8cc1","status":"$status",
         "revisedPrompt":"A fluffy white rabbit in a meadow","result":"$result",
         "savedPath":${savedPath?.let { "\"$it\"" } ?: "null"}},
         "threadId":"t1","turnId":"turn-3","completedAtMs":1}
        """.trimIndent()

    @Test
    fun `a completed imageGeneration item becomes an image part pointing at the saved file`() {
        val path = "/root/.codex/generated_images/t1/exec-8cc1.png"
        val part = parse("t1", ITEM_COMPLETED, imageGenerationItem("completed", path)).messages.single().parts.single()

        assertEquals("file", part.type)
        assertEquals("image/png", part.mime)
        assertEquals(path, part.url)
        assertEquals("exec-8cc1.png", part.filename)
    }

    @Test
    fun `a completed imageGeneration with no saved file falls back to a data uri`() {
        val part = parse("t1", ITEM_COMPLETED, imageGenerationItem("completed", null)).messages.single().parts.single()

        assertEquals("file", part.type)
        assertEquals("data:image/png;base64,iVBORw0KGgoAAAANSUhEUg", part.url)
    }

    @Test
    fun `an imageGeneration in progress is a running tool part without the image bytes`() {
        val part =
            parse("t1", ITEM_STARTED, imageGenerationItem("inProgress", null, result = "")).messages.single().parts.single()

        assertEquals("tool", part.type)
        assertEquals("image_gen", part.tool)
        assertEquals("running", part.state?.get("status")?.jsonPrimitive?.content)
        assertEquals("A fluffy white rabbit in a meadow", part.state?.get("input")?.jsonPrimitive?.content)
    }

    @Test
    fun `the image part keeps the same id from start to completion so it replaces the running tool`() {
        val parser = CodexItemParser()

        fun parseWith(
            method: String,
            body: String,
        ) = parser.handleNotification("t1", method, json.parseToJsonElement(body).jsonObject)
        val started = parseWith(ITEM_STARTED, imageGenerationItem("inProgress", null, result = "")).messages.single().parts.single()
        val completed =
            parseWith(ITEM_COMPLETED, imageGenerationItem("completed", "/root/.codex/generated_images/t1/exec-8cc1.png"))
                .messages.single().parts

        assertEquals(started.id, completed.single().id)
    }

    @Test
    fun `an item type with no dedicated mapping still surfaces instead of vanishing`() {
        val parsed =
            parse(
                "t1",
                ITEM_COMPLETED,
                """{"item":{"type":"webSearch","id":"ws-1","query":"kotlin coroutines","action":null,"results":null},
                    "threadId":"t1","turnId":"turn-3","completedAtMs":1}""",
            )

        val part = parsed.messages.single().parts.single()
        assertEquals("tool", part.type)
        assertEquals("webSearch", part.tool)
    }

    @Test
    fun `a subAgentActivity started item carries structured metadata and basename`() {
        val parsed =
            parse(
                "t1",
                ITEM_COMPLETED,
                """
                {"item":{"type":"subAgentActivity","id":"call-sub-1","kind":"started",
                 "agentThreadId":"01a00000-0000-7000-8000-000000000001",
                 "agentPath":"/root/worker_one","model":"gpt-5.4","reasoningEffort":"low"},
                 "threadId":"t1","turnId":"turn-4","completedAtMs":2}
                """.trimIndent(),
            )

        val part = parsed.messages.single().parts.single()
        assertEquals("tool", part.type)
        assertEquals(CODEX_SUBAGENT_ACTIVITY_TOOL, part.tool)
        // Must not be "running" so historical started records are not rewritten to "error".
        assertEquals("completed", part.state?.get("status")?.jsonPrimitive?.content)
        assertEquals("started", part.state?.get("kind")?.jsonPrimitive?.content)
        assertEquals("worker_one", part.state?.get("agentName")?.jsonPrimitive?.content)
        assertEquals("/root/worker_one", part.state?.get("agentPath")?.jsonPrimitive?.content)
        assertEquals("01a00000-0000-7000-8000-000000000001", part.state?.get("agentThreadId")?.jsonPrimitive?.content)
        assertEquals("gpt-5.4", part.state?.get("model")?.jsonPrimitive?.content)
        assertEquals("low", part.state?.get("reasoningEffort")?.jsonPrimitive?.content)
    }

    @Test
    fun `a subAgentActivity interrupted item maps status to error`() {
        val parsed =
            parse(
                "t1",
                ITEM_COMPLETED,
                """
                {"item":{"type":"subAgentActivity","id":"call-sub-2","kind":"interrupted",
                 "agentThreadId":"01a00000-0000-7000-8000-000000000002",
                 "agentPath":"/root/nested/worker_two","model":null,"reasoningEffort":null},
                 "threadId":"t1","turnId":"turn-4","completedAtMs":3}
                """.trimIndent(),
            )

        val part = parsed.messages.single().parts.single()
        assertEquals("error", part.state?.get("status")?.jsonPrimitive?.content)
        assertEquals("interrupted", part.state?.get("kind")?.jsonPrimitive?.content)
        assertEquals("worker_two", part.state?.get("agentName")?.jsonPrimitive?.content)
        assertTrue("model" !in part.state.orEmpty())
        assertTrue("reasoningEffort" !in part.state.orEmpty())
    }

    @Test
    fun `a collabAgentToolCall item carries structured action, status, receivers, and model`() {
        val parsed =
            parse(
                "t1",
                ITEM_COMPLETED,
                """
                {"item":{"type":"collabAgentToolCall","id":"call-collab-1","tool":"spawnAgent",
                 "status":"completed","senderThreadId":"t1",
                 "receiverThreadIds":["01a00000-0000-7000-8000-000000000003"],
                 "prompt":"Say hello","model":"gpt-5.4","reasoningEffort":"medium","agentsStates":{}},
                 "threadId":"t1","turnId":"turn-5","completedAtMs":4}
                """.trimIndent(),
            )

        val part = parsed.messages.single().parts.single()
        assertEquals("tool", part.type)
        assertEquals(CODEX_COLLAB_AGENT_TOOL, part.tool)
        assertEquals("completed", part.state?.get("status")?.jsonPrimitive?.content)
        assertEquals("spawnAgent", part.state?.get("collabTool")?.jsonPrimitive?.content)
        assertEquals("completed", part.state?.get("rawStatus")?.jsonPrimitive?.content)
        assertEquals("01a00000-0000-7000-8000-000000000003", part.state?.get("agentThreadId")?.jsonPrimitive?.content)
        assertEquals("Say hello", part.state?.get("prompt")?.jsonPrimitive?.content)
        assertEquals("gpt-5.4", part.state?.get("model")?.jsonPrimitive?.content)
        assertEquals("medium", part.state?.get("reasoningEffort")?.jsonPrimitive?.content)
    }

    @Test
    fun `a collabAgentToolCall maps inProgress to running and failed or interrupted to error`() {
        val inProgress =
            parse(
                "t1",
                ITEM_STARTED,
                """
                {"item":{"type":"collabAgentToolCall","id":"call-c-1","tool":"wait","status":"inProgress",
                 "senderThreadId":"t1","receiverThreadIds":[],"prompt":null,"model":null,
                 "reasoningEffort":null,"agentsStates":{}},
                 "threadId":"t1","turnId":"turn-6","startedAtMs":1}
                """.trimIndent(),
            ).messages.single().parts.single()
        assertEquals("running", inProgress.state?.get("status")?.jsonPrimitive?.content)

        listOf("failed", "interrupted").forEachIndexed { index, status ->
            val failed =
                parse(
                    "t1",
                    ITEM_COMPLETED,
                    """
                    {"item":{"type":"collabAgentToolCall","id":"call-c-err-$index","tool":"closeAgent",
                     "status":"$status","senderThreadId":"t1","receiverThreadIds":[],"prompt":null,
                     "model":null,"reasoningEffort":null,"agentsStates":{}},
                     "threadId":"t1","turnId":"turn-6","completedAtMs":2}
                    """.trimIndent(),
                ).messages.single().parts.single()
            assertEquals("error", failed.state?.get("status")?.jsonPrimitive?.content)
            assertEquals(status, failed.state?.get("rawStatus")?.jsonPrimitive?.content)
        }
    }

    @Test
    fun `codexAgentBasename extracts the trailing path segment`() {
        assertEquals("worker_one", codexAgentBasename("/root/worker_one"))
        assertEquals("worker_two", codexAgentBasename("/root/nested/worker_two/"))
        assertEquals("plain", codexAgentBasename("plain"))
        assertEquals(null, codexAgentBasename("/"))
        assertEquals(null, codexAgentBasename("  "))
        assertEquals(null, codexAgentBasename(null))
    }

    @Test
    fun `the remaining ThreadItem types fall through to a generic tool part`() {
        val types =
            listOf(
                "contextCompaction",
                "dynamicToolCall",
                "enteredReviewMode",
                "exitedReviewMode",
                "functionCallOutput",
                "hookPrompt",
                "imageView",
                "sleep",
                "webSearch",
            )
        types.forEachIndexed { index, type ->
            listOf(ITEM_STARTED, ITEM_COMPLETED).forEach { method ->
                val parsed =
                    parse(
                        "t1",
                        method,
                        """{"item":{"id":"item-$index","type":"$type"},"threadId":"t1","turnId":"turn-1","completedAtMs":1}""",
                    )

                val part = parsed.messages.single().parts.single()
                assertEquals("$type ($method) must surface as a tool part", "tool", part.type)
                assertEquals("$type ($method) must carry its type as the tool name", type, part.tool)
                assertEquals(
                    "$type ($method) must carry the raw item",
                    type,
                    (part.state?.get("input") as JsonObject)["type"]?.jsonPrimitive?.content,
                )
            }
        }
    }

    @Test
    fun `a handled item type still maps to its dedicated part`() {
        val part =
            parse(
                "t1",
                ITEM_COMPLETED,
                """
                {"item":{"type":"reasoning","id":"r-1","summary":[{"type":"summary_text","text":"think"}]},
                 "threadId":"t1","turnId":"turn-1","completedAtMs":1}
                """.trimIndent(),
            ).messages.single().parts.single()

        assertEquals("reasoning", part.type)
        assertEquals("think", part.text)
    }

    @Test
    fun `turn completion forgets the in-progress assistant message for that turn`() {
        val parser = CodexItemParser()
        parser.handleNotification(
            "t1",
            ITEM_COMPLETED,
            json.parseToJsonElement(
                """{"item":{"type":"agentMessage","id":"item-1","text":"partial"},"threadId":"t1","turnId":"turn-9","completedAtMs":1}""",
            ).jsonObject,
        )
        parser.handleNotification(
            "t1",
            "turn/completed",
            json.parseToJsonElement("""{"threadId":"t1","turn":{"id":"turn-9"}}""").jsonObject,
        )

        // A later item under the same turn id (a fork or an id reused after eviction) starts a fresh
        // message rather than silently resurrecting the forgotten one's parts.
        val after =
            parser.handleNotification(
                "t1",
                ITEM_COMPLETED,
                json.parseToJsonElement(
                    """{"item":{"type":"agentMessage","id":"item-2","text":"fresh"},"threadId":"t1","turnId":"turn-9","completedAtMs":2}""",
                ).jsonObject,
            )

        assertEquals(1, after.messages.single().parts.size)
        assertEquals("fresh", after.messages.single().text)
    }

    @Test
    fun `toolUserInputToQuestionRequest maps Codex questions, options and isOther`() {
        val params =
            json.parseToJsonElement(
                """
                {
                  "threadId": "t1",
                  "turnId": "turn-1",
                  "itemId": "item-1",
                  "isBlocking": true,
                  "questions": [
                    {
                      "id": "q-style",
                      "header": "Style",
                      "question": "Which approach should I take?",
                      "isOther": false,
                      "options": [
                        {"label": "Minimal", "description": "Smallest diff"},
                        {"label": "Refactor", "description": "Clean up first"}
                      ]
                    },
                    {
                      "id": "q-note",
                      "header": "Notes",
                      "question": "Any constraints?",
                      "isOther": true,
                      "options": null
                    }
                  ]
                }
                """.trimIndent(),
            ).jsonObject

        val parsed =
            requireNotNull(CodexItemParser.toolUserInputToQuestionRequest("t1", "codex-question-7", params))
        assertEquals(listOf("q-style", "q-note"), parsed.questionIds)
        assertEquals("codex-question-7", parsed.request.id)
        assertEquals("t1", parsed.request.sessionId)
        assertEquals(2, parsed.request.questions.size)

        val first = parsed.request.questions[0]
        assertEquals("Style", first.header)
        assertEquals("Which approach should I take?", first.question)
        assertEquals(listOf("Minimal", "Refactor"), first.options.map { it.label })
        assertFalse(first.custom)

        val second = parsed.request.questions[1]
        assertEquals("Notes", second.header)
        assertTrue(second.options.isEmpty())
        assertTrue(second.custom)
    }

    @Test
    fun `toolUserInputToQuestionRequest returns null when questions array is empty`() {
        val params = json.parseToJsonElement("""{"threadId":"t1","questions":[]}""").jsonObject
        assertNull(CodexItemParser.toolUserInputToQuestionRequest("t1", "codex-question-1", params))
    }

    @Test
    fun `toolUserInputResponse keys answers by Codex question id`() {
        val answersKey = "answers"
        val qStyle = "q-style"
        val qNote = "q-note"
        val minimalOption = "Minimal"
        val payload =
            CodexItemParser.toolUserInputResponse(
                questionIds = listOf(qStyle, qNote),
                answers = listOf(listOf(minimalOption), listOf("Keep API stable")),
            )

        val answersObj = payload.getValue(answersKey).jsonObject
        assertEquals(
            listOf(minimalOption),
            (answersObj.getValue(qStyle).jsonObject.getValue(answersKey) as JsonArray).map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("Keep API stable"),
            (answersObj.getValue(qNote).jsonObject.getValue(answersKey) as JsonArray).map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `permissionsApprovalToPermissionRequest summarizes requested permissions and builds response`() {
        val permissionsKey = "permissions"
        val scopeKey = "scope"
        val params =
            json.parseToJsonElement(
                """
                {
                  "threadId": "t1",
                  "turnId": "turn-1",
                  "itemId": "item-1",
                  "cwd": "/workspace/and-code",
                  "reason": "Need network access to fetch dependencies",
                  "permissions": {
                    "fileSystem": { "write": ["/workspace/and-code"] },
                    "network": { "enabled": true }
                  }
                }
                """.trimIndent(),
            ).jsonObject

        val req = CodexItemParser.permissionsApprovalToPermissionRequest("t1", "codex-approval-9", params)
        assertEquals(permissionsKey, req.permission)
        assertTrue(req.patterns.contains("Need network access to fetch dependencies"))
        assertTrue(req.patterns.contains("write: /workspace/and-code"))
        assertTrue(req.patterns.contains("network"))

        val requested = params.getValue(permissionsKey).jsonObject
        val accepted = CodexItemParser.permissionsApprovalResponse(requested, PermissionResponse.ONCE, remember = false)
        assertEquals("turn", accepted.getValue(scopeKey).jsonPrimitive.content)
        assertEquals(requested, accepted.getValue(permissionsKey).jsonObject)

        val remembered = CodexItemParser.permissionsApprovalResponse(requested, PermissionResponse.ALWAYS, remember = true)
        assertEquals("session", remembered.getValue(scopeKey).jsonPrimitive.content)

        val declined = CodexItemParser.permissionsApprovalResponse(requested, PermissionResponse.REJECT, remember = false)
        assertTrue(declined.getValue(permissionsKey).jsonObject.isEmpty())
    }
}
