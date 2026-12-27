package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.data.repository.UsageRepository
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeStreamJsonParserTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun parser() = ClaudeStreamJsonParser("session-1", json)

    @Test
    fun `reads the session id, model and catalogue from the init line`() {
        val parsed =
            parser().parse(
                """
                {"type":"system","subtype":"init","session_id":"abc","model":"claude-sonnet-5",
                 "slash_commands":["/review","/ship"],"skills":["pdf"]}
                """.trimIndent().replace("\n", ""),
            )

        assertEquals("abc", parsed.claudeSessionId)
        assertEquals("claude-sonnet-5", parsed.resolvedModel)
        assertEquals(listOf("/review", "/ship"), parsed.slashCommands)
        assertEquals(listOf("pdf"), parsed.skills)
    }

    @Test
    fun `turns assistant text into a message part`() {
        val parsed =
            parser().parse(
                """{"type":"assistant","message":{"id":"m1","model":"claude-opus-5","content":[{"type":"text","text":"hi"}]}}""",
            )

        assertEquals("claude-opus-5", parsed.resolvedModel)
        assertEquals(1, parsed.messages.size)
        assertEquals("assistant", parsed.messages[0].info.role)
        assertEquals("hi", parsed.messages[0].parts[0].text)
    }

    @Test
    fun `reports tool results as assistant activity rather than a user turn`() {
        val parsed =
            parser().parse(
                """{"type":"user","message":{"id":"m2","content":[{"type":"tool_result","tool_use_id":"t1","content":"done"}]}}""",
            )

        assertEquals("assistant", parsed.messages.single().info.role)
        assertEquals("t1", parsed.messages.single().parts.single().callID)
    }

    @Test
    fun `a picture in a tool result stays out of the output the chat shows`() {
        val parsed =
            parser().parse(
                """{"type":"user","message":{"id":"m2","content":[{"type":"tool_result","tool_use_id":"t1","content":[""" +
                    """{"type":"text","text":"screen-1.jpg"},""" +
                    """{"type":"image","source":{"type":"base64","media_type":"image/jpeg","data":"/9j/4AAQ"}}]}]}}""",
            )

        val state = parsed.messages.single().parts.single().state
        assertEquals("screen-1.jpg", state?.get("output")?.jsonPrimitive?.content)
    }

    @Test
    fun `reports an API retry instead of staying silent`() {
        val parsed =
            parser().parse("""{"type":"system","subtype":"api_retry","attempt":3,"max_retries":10,"error":"unknown"}""")

        val status = parsed.events.single() as OpenCodeEvent.SessionStatusChanged
        assertEquals("retry", status.status)
        assertEquals(3, status.retry?.attempt)
        assertNull(status.retry?.message)

        val limited = parser().parse("""{"type":"system","subtype":"api_retry","attempt":1,"error":"rate_limit"}""")
        assertEquals("rate limit", (limited.events.single() as OpenCodeEvent.SessionStatusChanged).retry?.message)
    }

    @Test
    fun `drops the synthetic text the CLI injects for the model`() {
        val parsed =
            parser().parse(
                """{"type":"user","isSynthetic":true,"message":{"content":[{"type":"text","text":"Base directory for this skill: /x"}]}}""",
            )

        assertTrue(parsed.messages.isEmpty())
        assertTrue(parsed.events.isEmpty())
    }

    @Test
    fun `keeps a tool result on a synthetic line`() {
        val parsed =
            parser().parse(
                """{"type":"user","isSynthetic":true,"message":{"content":[{"type":"tool_result","tool_use_id":"t1","content":"done"}]}}""",
            )

        assertEquals("t1", parsed.messages.single().parts.single().callID)
    }

    @Test
    fun `takes the todo list from a TodoWrite call`() {
        val parsed =
            parser().parse(
                """
                {"type":"assistant","message":{"id":"m3","content":[{"type":"tool_use","id":"t2","name":"TodoWrite",
                 "input":{"todos":[{"content":"Write tests","status":"in_progress","priority":"high"},
                 {"content":"Ship","status":"pending"}]}}]}}
                """.trimIndent().replace("\n", ""),
            )

        val todos = requireNotNull(parsed.todos)
        assertEquals(listOf("Write tests", "Ship"), todos.map { it.content })
        assertEquals(listOf("in_progress", "pending"), todos.map { it.status })
        // Claude omits the priority; the UI still needs one.
        assertEquals("medium", todos[1].priority)
    }

    @Test
    fun `leaves the todo list untouched for other tools`() {
        val parsed =
            parser().parse("""{"type":"assistant","message":{"id":"m4","content":[{"type":"tool_use","id":"t3","name":"Read"}]}}""")

        assertNull(parsed.todos)
    }

    @Test
    fun `streams partial text against the message being written`() {
        val parser = parser()
        parser.parse("""{"type":"assistant","message":{"id":"m5","content":[{"type":"text","text":""}]}}""")

        val parsed = parser.parse("""{"type":"stream_event","event":{"delta":{"type":"text_delta","text":"chunk"}}}""")

        val delta = parsed.events.single() as OpenCodeEvent.MessagePartDelta
        assertEquals("m5", delta.messageId)
        assertEquals("chunk", delta.delta)
        assertEquals("text", delta.field)
    }

    @Test
    fun `finishes the turn on a successful result`() {
        val parsed = parser().parse("""{"type":"result","subtype":"success","session_id":"abc"}""")

        assertTrue(parsed.turnFinished)
        assertNull(parsed.errorMessage)
        assertTrue(parsed.events.single() is OpenCodeEvent.SessionIdle)
    }

    @Test
    fun `turnFinished tracks the live turn and resets on beginTurn`() {
        val parser = parser()
        parser.parse("""{"type":"result","subtype":"success","session_id":"abc"}""")
        assertTrue(parser.turnFinished)

        parser.beginTurn()
        assertFalse(parser.turnFinished)
    }

    @Test
    fun `surfaces a failed result as an error and then idles`() {
        val parsed = parser().parse("""{"type":"result","subtype":"error_during_execution","result":"boom"}""")

        assertEquals("boom", parsed.errorMessage)
        assertTrue(parsed.events.first() is OpenCodeEvent.SessionError)
        assertTrue(parsed.events.last() is OpenCodeEvent.SessionIdle)
    }

    @Test
    fun `a signed out CLI error is replaced with a localised sign-in hint`() {
        val parser = parser()
        val cliMessage = "Not logged in. Please run /login"
        parser.parse(
            """{"type":"assistant","message":{"id":"m-auth","content":[{"type":"text","text":"$cliMessage"}]}}""",
        )

        val failed =
            parser.parse(
                """{"type":"result","is_error":true,"subtype":"error_during_execution","result":"$cliMessage"}""",
            )

        val error = failed.events.filterIsInstance<OpenCodeEvent.SessionError>().single()
        assertTrue(error.message!!.contains("signed out", ignoreCase = true))
        assertTrue(error.message.contains("Settings"))
        assertEquals(error.message, failed.errorMessage)

        val updated = failed.messages.single().parts.single { it.type == "text" }
        assertEquals(error.message, updated.text)
        val partEvent = failed.events.filterIsInstance<OpenCodeEvent.MessagePartUpdated>().single()
        assertEquals(error.message, partEvent.part.text)
    }

    @Test
    fun `an expired OAuth result is replaced with the same sign-in hint`() {
        val cliMessage = "Failed to authenticate: OAuth session expired"
        val failed =
            parser().parse(
                """{"type":"result","is_error":true,"subtype":"error_during_execution","result":"$cliMessage"}""",
            )

        val error = failed.events.filterIsInstance<OpenCodeEvent.SessionError>().single()
        assertTrue(error.message!!.contains("signed out", ignoreCase = true))
    }

    @Test
    fun `an ordinary reply that mentions login is not rewritten`() {
        val parser = parser()
        val parsed =
            parser.parse(
                """{"type":"assistant","message":{"id":"m-login","content":[{"type":"text","text":"Run /login if your session expires."}]}}""",
            )

        assertEquals("Run /login if your session expires.", parsed.messages.single().parts.single().text)
        val result = parser.parse("""{"type":"result","subtype":"success"}""")
        assertTrue(result.messages.isEmpty())
    }

    @Test
    fun `a failed result that is not the CLI sign-in error is not rewritten`() {
        val parser = parser()
        parser.parse(
            """{"type":"assistant","message":{"id":"m-api","content":[{"type":"text","text":"API disconnected"}]}}""",
        )

        val failed =
            parser.parse(
                """{"type":"result","is_error":true,"subtype":"error_during_execution","result":"API disconnected"}""",
            )

        assertEquals("API disconnected", failed.errorMessage)
        assertTrue(failed.messages.isEmpty())
        assertTrue(failed.events.none { it is OpenCodeEvent.MessagePartUpdated })
    }

    @Test
    fun `merges the final assistant message onto the streamed text instead of duplicating it`() {
        val parser = parser()
        parser.parse("""{"type":"assistant","message":{"id":"m5","content":[{"type":"text","text":""}]}}""")
        parser.parse("""{"type":"stream_event","event":{"delta":{"type":"text_delta","text":"chunk"}}}""")

        // Claude Code replays the full text as a final "assistant" line once streaming for the
        // block is done; a text content block never carries an "id", so this must land on the same
        // synthesized part id the deltas used above rather than becoming a second, duplicate part.
        val replayed =
            parser.parse("""{"type":"assistant","message":{"id":"m5","content":[{"type":"text","text":"chunk"}]}}""")

        val parts = replayed.messages.single().parts
        assertEquals(1, parts.size)
        assertEquals("chunk", parts.single().text)
    }

    @Test
    fun `a turn's streamed text and its final message share the id from message_start`() {
        val parser = parser()
        parser.parse("""{"type":"result","subtype":"success","is_error":false,"result":"ok"}""")

        // A turn nobody prompted (the reply to a background task's notification): no assistant
        // line comes before the deltas, only the stream's message_start.
        parser.parse(
            """{"type":"stream_event","event":{"type":"message_start","message":{"id":"msg_follow","role":"assistant","content":[]}}}""",
        )
        val delta =
            parser.parse(
                """{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"18 lines"}}}""",
            )
        val final = parser.parse("""{"type":"assistant","message":{"id":"msg_follow","content":[{"type":"text","text":"18 lines"}]}}""")

        val streamed = delta.events.single() as OpenCodeEvent.MessagePartDelta
        assertEquals("msg_follow", streamed.messageId)
        val parts = final.messages.single().parts
        assertEquals(1, parts.size)
        assertEquals(streamed.partId, parts.single().id)
    }

    @Test
    fun `routes a tool_result back onto the message that started the tool instead of stranding it`() {
        val parser = parser()
        parser.parse(
            """{"type":"assistant","message":{"id":"m-tool","content":[{"type":"tool_use","id":"t1","name":"Bash","input":{}}]}}""",
        )

        // The result line reports its own, unrelated message id ("m-result"), the way Claude Code's
        // CLI actually behaves; the running tool card lives on "m-tool" and must be updated there.
        val resultParsed =
            parser.parse(
                """{"type":"user","message":{"id":"m-result","content":[{"type":"tool_result","tool_use_id":"t1","content":"done"}]}}""",
            )

        val message = resultParsed.messages.single()
        assertEquals("m-tool", message.info.id)
        val tool = message.parts.single { it.id == "t1" }
        assertEquals("completed", tool.state?.get("status")?.jsonPrimitive?.content)
    }

    @Test
    fun `settles open tools when a turn ends with an error`() {
        val parser = parser()
        parser.parse(
            """{"type":"assistant","message":{"id":"m-tool","content":[{"type":"tool_use","id":"t1","name":"Bash","input":{"command":"grep"}}]}}""",
        )

        val failed =
            parser.parse(
                """{"type":"result","subtype":"error_during_execution","result":"API disconnected","session_id":"abc"}""",
            )

        val recovered = failed.messages.single()
        val tool = recovered.parts.single()
        assertEquals("m-tool", recovered.info.id)
        assertEquals("t1", tool.id)
        assertEquals("error", tool.state?.get("status")?.jsonPrimitive?.content)
        assertEquals("API disconnected", tool.state?.get("error")?.jsonPrimitive?.content)
        assertTrue(failed.events.any { event -> event is OpenCodeEvent.MessagePartUpdated })
    }

    @Test
    fun `a failed turn's usage goes onto its settled message, not an earlier copy`() {
        // The real CLI puts usage on every assistant line and a total on every result line.
        val parser = parser()
        parser.beginTurn()
        parser.parse(
            """{"type":"assistant","message":{"id":"m-tool","content":[{"type":"tool_use","id":"t1","name":"Bash","input":{"command":"grep"}}],""" +
                """"usage":{"input_tokens":3,"output_tokens":1,"cache_read_input_tokens":40,"cache_creation_input_tokens":7}}}""",
        )

        val failed =
            parser.parse(
                """{"type":"result","subtype":"error_during_execution","result":"API disconnected",""" +
                    """"usage":{"input_tokens":3,"output_tokens":12},"total_cost_usd":0.02}""",
            )

        val recovered = failed.messages.single()
        assertEquals("error", recovered.parts.single().state?.get("status")?.jsonPrimitive?.content)
        assertEquals(12L, recovered.info.tokens?.output)
        assertEquals(0.02, recovered.info.cost!!, 1e-9)
    }

    @Test
    fun `a signed out turn keeps the sign-in hint when its usage is recorded`() {
        val parser = parser()
        val cliMessage = "Not logged in. Please run /login"
        parser.beginTurn()
        parser.parse(
            """{"type":"assistant","message":{"id":"m-auth","content":[{"type":"text","text":"$cliMessage"}],""" +
                """"usage":{"input_tokens":0,"output_tokens":0,"cache_read_input_tokens":0,"cache_creation_input_tokens":0}}}""",
        )

        val failed =
            parser.parse(
                """{"type":"result","is_error":true,"subtype":"error_during_execution","result":"$cliMessage","total_cost_usd":0}""",
            )

        val message = failed.messages.single()
        assertEquals(failed.errorMessage, message.parts.single { it.type == "text" }.text)
        assertEquals(0.0, message.info.cost!!, 1e-9)
    }

    @Test
    fun `ignores a line that is not JSON`() {
        val parsed = parser().parse("not json at all")

        assertTrue(parsed.events.isEmpty())
        assertTrue(parsed.messages.isEmpty())
    }

    private fun step(
        id: String,
        input: Int,
        cacheRead: Int,
    ) = """{"type":"assistant","message":{"id":"$id","content":[{"type":"text","text":"x"}],""" +
        """"usage":{"input_tokens":$input,"output_tokens":1,"cache_read_input_tokens":$cacheRead,"cache_creation_input_tokens":5}}}"""

    private fun result(
        output: Int,
        total: Double?,
    ) = """{"type":"result","subtype":"success","usage":{"input_tokens":1,"output_tokens":$output}""" +
        (total?.let { ""","total_cost_usd":$it""" } ?: "") + "}"

    @Test
    fun `records each step's input and cache, and the turn's output and cost on its last step`() {
        val parser = parser()
        parser.beginTurn()
        val first = parser.parse(step("m1", input = 10, cacheRead = 100)).messages.single()
        parser.parse(step("m1", input = 10, cacheRead = 100))
        parser.parse(step("m2", input = 20, cacheRead = 200))

        val closed = parser.parse(result(output = 345, total = 0.25))

        assertEquals(10L, first.info.tokens?.input)
        assertEquals(0L, first.info.tokens?.output)
        val last = closed.messages.single()
        assertEquals("m2", last.info.id)
        assertEquals(20L, last.info.tokens?.input)
        assertEquals(200L, last.info.tokens?.cache?.read)
        assertEquals(5L, last.info.tokens?.cache?.write)
        assertEquals(345L, last.info.tokens?.output)
        assertEquals(0.25, last.info.cost!!, 1e-9)
        assertEquals(0.25, closed.costTotal!!, 1e-9)
    }

    @Test
    fun `a running total becomes each turn's own cost`() {
        val parser = ClaudeStreamJsonParser("s", json, costBaseline = 1.0)
        parser.beginTurn()
        parser.parse(step("a", 1, 0))
        assertEquals(0.5, parser.parse(result(1, total = 1.5)).messages.single().info.cost!!, 1e-9)
        parser.beginTurn()
        parser.parse(step("b", 1, 0))
        assertEquals(0.25, parser.parse(result(1, total = 1.75)).messages.single().info.cost!!, 1e-9)
        // The CLI started counting again (a /clear): the total is this turn's cost.
        parser.beginTurn()
        parser.parse(step("c", 1, 0))
        assertEquals(0.1, parser.parse(result(1, total = 0.1)).messages.single().info.cost!!, 1e-9)
    }

    @Test
    fun `no cost is guessed without a baseline or from a crash's zeroed total`() {
        val unknown = ClaudeStreamJsonParser("s", json, costBaseline = null)
        unknown.beginTurn()
        unknown.parse(step("a", 1, 0))
        val first = unknown.parse(result(7, total = 3.0))
        assertNull(first.messages.single().info.cost)
        assertEquals(7L, first.messages.single().info.tokens?.output)
        unknown.beginTurn()
        unknown.parse(step("b", 1, 0))
        assertEquals(0.5, unknown.parse(result(1, total = 3.5)).messages.single().info.cost!!, 1e-9)

        unknown.beginTurn()
        unknown.parse(step("c", 1, 0))
        val crashed = unknown.parse("""{"type":"result","subtype":"error_during_execution","is_error":true,"total_cost_usd":0}""")
        assertTrue(crashed.messages.none { it.info.cost != null && it.info.id == "c" })
        assertEquals(3.5, crashed.costTotal!!, 1e-9)
    }

    @Test
    fun `marks every message with the model its process runs on`() {
        val parser = ClaudeStreamJsonParser("s", json, model = "sonnet")
        parser.beginTurn()
        val step =
            parser.parse(
                """{"type":"assistant","message":{"id":"m1","model":"claude-sonnet-5",""" +
                    """"content":[{"type":"tool_use","id":"t1","name":"Bash","input":{}}],""" +
                    """"usage":{"input_tokens":3,"output_tokens":1}}}""",
            )
        val routed =
            parser.parse("""{"type":"user","message":{"id":"r1","content":[{"type":"tool_result","tool_use_id":"t1","content":"ok"}]}}""")
        val orphan =
            parser.parse("""{"type":"user","message":{"id":"r2","content":[{"type":"tool_result","tool_use_id":"gone","content":"ok"}]}}""")
        val closed = parser.parse(result(output = 9, total = 0.1))

        // The picker's id, not the build the stream names, so reopening the chat can select it.
        val sonnet = ClaudeModels.reference("sonnet")
        listOf(step, routed, orphan, closed).forEach { parsed ->
            assertEquals(sonnet, parsed.messages.single().info.model)
        }
    }

    @Test
    fun `a parser given no model marks none`() {
        val parsed = parser().parse("""{"type":"assistant","message":{"id":"m1","content":[{"type":"text","text":"hi"}]}}""")

        assertNull(parsed.messages.single().info.model)
    }

    /**
     * Switching models mid-chat starts a new process. Each turn keeps the model it ran on, so Usage
     * counts it under that model rather than the chat's latest one.
     */
    @Test
    fun `turns from before and after a model switch keep their own model`() {
        val sonnet = ClaudeStreamJsonParser("s", json, model = "sonnet")
        sonnet.beginTurn()
        sonnet.parse(step("a", input = 10, cacheRead = 0))
        val firstClosed = sonnet.parse(result(output = 1, total = 0.1)).messages.single()
        val opus = ClaudeStreamJsonParser("s", json, costBaseline = 0.1, model = "opus")
        opus.beginTurn()
        opus.parse(step("b", input = 20, cacheRead = 0))
        val secondClosed = opus.parse(result(output = 1, total = 0.3)).messages.single()

        val turns = UsageRepository.turnsOf(listOf(firstClosed, secondClosed))
        assertEquals(listOf("claude-code/sonnet", "claude-code/opus"), turns.map { it.model })
    }

    @Test
    fun `transcript parsing preserves timestamps alongside per-step token usage even when message role is omitted`() {
        val parser = parser()
        val t1 = 1_764_579_600_000L
        val t2 = 1_764_579_605_000L
        val root1 =
            json.parseToJsonElement(
                """{"type":"assistant","uuid":"a1","message":{"id":"m-tok","content":[{"type":"thinking","thinking":"plan"}],"usage":{"input_tokens":120,"cache_read_input_tokens":40,"cache_creation_input_tokens":10}}}""",
            ) as kotlinx.serialization.json.JsonObject
        val root2 =
            json.parseToJsonElement(
                """{"type":"assistant","uuid":"a2","message":{"id":"m-tok","content":[{"type":"text","text":"done"}],"usage":{"input_tokens":120,"cache_read_input_tokens":40,"cache_creation_input_tokens":10}}}""",
            ) as kotlinx.serialization.json.JsonObject

        parser.parseTranscriptLine(root1, t1)
        val second = parser.parseTranscriptLine(root2, t2)
        val message = second.messages.single()

        assertEquals(t1, message.info.time.created)
        assertEquals(t2, message.info.time.updated)
        assertEquals(120L, message.info.tokens?.input)
        assertEquals(40L, message.info.tokens?.cache?.read)
        assertEquals(10L, message.info.tokens?.cache?.write)
    }

    private fun statusOf(part: com.yugahashimoto.andcode.core.api.OpenCodePart?): String? =
        (part?.state?.get("status") as? kotlinx.serialization.json.JsonPrimitive)?.content

    private fun outputOf(part: com.yugahashimoto.andcode.core.api.OpenCodePart?): String? =
        (part?.state?.get("output") as? kotlinx.serialization.json.JsonPrimitive)?.content

    private val asyncLaunchNotice =
        "Async agent launched successfully. (This tool result is internal metadata - never quote it.)\n" +
            "agentId: a16bde8b8d2c9e57f (internal ID)\noutput_file: /tmp/claude-0/tasks/a16bde8b8d2c9e57f.output"

    private fun launchBackgroundAgent(parser: ClaudeStreamJsonParser) {
        parser.parse(
            """{"type":"assistant","message":{"id":"m-main","content":[""" +
                """{"type":"tool_use","id":"toolu-bg","name":"Agent","input":{"subagent_type":"general-purpose","description":"Run pytest","prompt":"Run the tests","run_in_background":true}}""" +
                """]}}""",
        )
    }

    private fun taskNotificationLine(
        toolUseId: String?,
        status: String,
        result: String,
        taskId: String = "a16bde8b8d2c9e57f",
        summary: String = "Agent \"Run pytest\" finished",
    ): String =
        """{"type":"user","origin":{"kind":"task-notification"},"message":{"role":"user","content":""" +
            json.encodeToString(
                kotlinx.serialization.json.JsonPrimitive.serializer(),
                kotlinx.serialization.json.JsonPrimitive(
                    "<task-notification>\n<task-id>$taskId</task-id>\n" +
                        (toolUseId?.let { "<tool-use-id>$it</tool-use-id>\n" } ?: "") +
                        "<output-file>/tmp/x.output</output-file>\n<status>$status</status>\n" +
                        "<summary>$summary</summary>\n<result>$result</result>\n<usage>tokens: 10</usage>\n" +
                        "</task-notification>",
                ),
            ) + "}}"

    @Test
    fun `a background subagent stays running after its launch and takes its report from the task notification`() {
        val parser = parser()
        launchBackgroundAgent(parser)
        // stream-json carries no toolUseResult here, only the launch notice.
        val launched =
            parser.parse(
                """{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu-bg","content":""" +
                    json.encodeToString(
                        kotlinx.serialization.json.JsonPrimitive.serializer(),
                        kotlinx.serialization.json.JsonPrimitive(asyncLaunchNotice),
                    ) +
                    """}]}}""",
            )
        val launchedPart = launched.messages.single().parts.single { it.id == "toolu-bg" }
        assertEquals("running", statusOf(launchedPart))
        assertNull("the launch notice is not the subagent's report", outputOf(launchedPart))
        assertTrue(parser.hasPendingAsyncSubagents)

        val settled =
            parser.parseTranscriptLine(
                json.parseToJsonElement(taskNotificationLine("toolu-bg", "completed", "All 12 tests pass.")).jsonObject,
            )

        val part = settled.messages.single().parts.single { it.id == "toolu-bg" }
        assertEquals("completed", statusOf(part))
        assertEquals("All 12 tests pass.", outputOf(part))
        assertEquals("Agent", part.tool)
        assertFalse(parser.hasPendingAsyncSubagents)
        assertTrue(
            "the notification never becomes a chat message of its own",
            settled.messages.all { message -> message.parts.none { it.text.orEmpty().contains("task-notification") } },
        )
    }

    @Test
    fun `a transcript's isAsync launch and failed notification settle the card as failed`() {
        val parser = parser()
        launchBackgroundAgent(parser)
        parser.parseTranscriptLine(
            json.parseToJsonElement(
                """{"type":"user","toolUseResult":{"isAsync":true,"agentId":"a16bde8b8d2c9e57f","status":"async_launched"},""" +
                    """"message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu-bg","content":"started"}]}}""",
            ).jsonObject,
        )

        val settled =
            parser.parseTranscriptLine(
                json.parseToJsonElement(taskNotificationLine("toolu-bg", "failed", "pytest crashed")).jsonObject,
            )

        val part = settled.messages.single().parts.single { it.id == "toolu-bg" }
        assertEquals("error", statusOf(part))
        assertEquals("pytest crashed", outputOf(part))
        assertEquals(
            "a16bde8b8d2c9e57f",
            (part.state?.get(ClaudeStreamJsonParser.SUBAGENT_AGENT_ID_STATE_KEY) as? kotlinx.serialization.json.JsonPrimitive)?.content,
        )
    }

    @Test
    fun `a task notification for another background task is hidden and changes nothing`() {
        val parser = parser()
        launchBackgroundAgent(parser)

        val other = parser.parse(taskNotificationLine("toolu-some-bash", "completed", "done", taskId = "bash-task-1"))
        val noToolId =
            parser.parse(
                """{"type":"user","message":{"role":"user","content":"<task-notification><status>completed</status></task-notification>"}}""",
            )

        assertTrue(other.messages.isEmpty() && other.events.isEmpty())
        assertTrue(noToolId.messages.isEmpty() && noToolId.events.isEmpty())
    }

    @Test
    fun `the runtime's transcript lookup applies only real notifications, not lines that mention the tag`() {
        val parser = parser()
        launchBackgroundAgent(parser)
        parser.parse(
            """{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu-bg","content":"Async agent launched successfully."}]}}""",
        )

        fun line(raw: String) = json.parseToJsonElement(raw).jsonObject

        val prompt =
            parser.applyTranscriptTaskNotification(
                line("""{"type":"user","uuid":"u9","message":{"role":"user","content":"Why is <task-notification> never shown?"}}"""),
            )
        val toolOutput =
            parser.applyTranscriptTaskNotification(
                line(
                    """{"type":"user","uuid":"u10","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu-grep",""" +
                        """"content":"<task-notification><tool-use-id>toolu-bg</tool-use-id><status>completed</status></task-notification>"}]}}""",
                ),
            )
        val otherOrigin =
            parser.applyTranscriptTaskNotification(
                line(
                    """{"type":"user","origin":{"kind":"prompt"},"message":{"role":"user","content":""" +
                        """"<task-notification><tool-use-id>toolu-bg</tool-use-id><status>completed</status></task-notification>"}}""",
                ),
            )

        listOf(prompt, toolOutput, otherOrigin).forEach { assertTrue(it.messages.isEmpty() && it.events.isEmpty()) }
        assertTrue("the card still waits for its own notification", parser.hasPendingAsyncSubagents)

        val real = parser.applyTranscriptTaskNotification(line(taskNotificationLine("toolu-bg", "completed", "Done.")))
        assertEquals("completed", statusOf(real.messages.single().parts.single { it.id == "toolu-bg" }))
    }

    @Test
    fun `a background subagent that never reported is settled as failed when its transcript is read back`() {
        val parser = parser()
        launchBackgroundAgent(parser)
        parser.parseTranscriptLine(
            json.parseToJsonElement(
                """{"type":"user","toolUseResult":{"isAsync":true},"message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu-bg","content":"started"}]}}""",
            ).jsonObject,
        )

        val messages = parser.finishTranscriptMessages()

        assertEquals("error", statusOf(messages.flatMap { it.parts }.single { it.id == "toolu-bg" }))
        assertFalse(parser.hasPendingAsyncSubagents)
    }

    @Test
    fun `a subagent waiting on its own background work stays running until a later notice names only its agent id`() {
        val parser = parser()
        launchBackgroundAgent(parser)
        // The stream's launch result: no tool_use_result, only the notice with its agentId line.
        parser.parse(
            """{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu-bg","content":""" +
                json.encodeToString(
                    kotlinx.serialization.json.JsonPrimitive.serializer(),
                    kotlinx.serialization.json.JsonPrimitive(asyncLaunchNotice),
                ) +
                """}]}}""",
        )

        fun line(raw: String) = json.parseToJsonElement(raw).jsonObject

        val interim =
            parser.applyTranscriptTaskNotification(
                line(
                    taskNotificationLine(
                        "toolu-bg",
                        "completed",
                        "The sleep is running in the background.",
                        summary = "Agent \"Sleep then count\" is waiting on its own background tasks",
                    ),
                ),
            )
        val interimPart = interim.messages.single().parts.single { it.id == "toolu-bg" }
        assertEquals("running", statusOf(interimPart))
        assertEquals("The sleep is running in the background.", outputOf(interimPart))
        assertTrue(parser.hasPendingAsyncSubagents)

        val final =
            parser.applyTranscriptTaskNotification(
                line(taskNotificationLine(null, "completed", "calc.py has 18 lines.", summary = "Agent \"Sleep then count\" finished")),
            )
        val finalPart = final.messages.single().parts.single { it.id == "toolu-bg" }
        assertEquals("completed", statusOf(finalPart))
        assertEquals("calc.py has 18 lines.", outputOf(finalPart))
        assertFalse(parser.hasPendingAsyncSubagents)

        // A description that contains the phrase is not read as "still working".
        launchBackgroundAgent(parser)
        parser.parse(
            """{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu-bg","content":"Async agent launched successfully.\nagentId: lockagent1 (internal ID)"}]}}""",
        )
        val lock =
            parser.applyTranscriptTaskNotification(
                line(
                    taskNotificationLine(
                        null,
                        "completed",
                        "The writer holds it.",
                        taskId = "lockagent1",
                        summary = "Agent \"Find what is waiting on the lock\" finished",
                    ),
                ),
            )
        assertEquals("completed", statusOf(lock.messages.single().parts.single { it.id == "toolu-bg" }))

        // Reading the same transcript lines again at a later turn end changes nothing.
        val again =
            parser.applyTranscriptTaskNotification(
                line(taskNotificationLine(null, "completed", "calc.py has 18 lines.", summary = "Agent \"Sleep then count\" finished")),
            )
        assertTrue(again.messages.isEmpty() && again.events.isEmpty())
    }

    @Test
    fun `a foreground subagent's result still completes its card`() {
        val parser = parser()
        launchBackgroundAgent(parser)

        val done =
            parser.parse(
                """{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu-bg","content":"calc.py has 42 lines."}]}}""",
            )

        val part = done.messages.single().parts.single { it.id == "toolu-bg" }
        assertEquals("completed", statusOf(part))
        assertEquals("calc.py has 42 lines.", outputOf(part))
        assertFalse(parser.hasPendingAsyncSubagents)
    }

    @Test
    fun `parent_tool_use_id groups subagent calls under parent Task tool and isolates parallel subagents`() {
        val parser = parser()
        parser.parse(
            """{"type":"assistant","message":{"id":"m-main","content":[""" +
                """{"type":"tool_use","id":"toolu-a","name":"Task","input":{"subagent_type":"Explore","description":"Count lines","prompt":"Count lines in calc.py"}},""" +
                """{"type":"tool_use","id":"toolu-b","name":"Agent","input":{"subagent_type":"Explore","description":"List tests","prompt":"List tests in test_calc.py"}}""" +
                """]}}""",
        )

        val childA =
            parser.parse(
                """{"type":"assistant","parent_tool_use_id":"toolu-a","message":{"id":"m-sub-a1","content":[""" +
                    """{"type":"tool_use","id":"toolu-read-a","name":"Read","input":{"file_path":"calc.py"}}""" +
                    """]}}""",
            )
        val childB =
            parser.parse(
                """{"type":"assistant","parent_tool_use_id":"toolu-b","message":{"id":"m-sub-b1","content":[""" +
                    """{"type":"tool_use","id":"toolu-read-b","name":"Read","input":{"file_path":"test_calc.py"}}""" +
                    """]}}""",
            )
        // Subagent tool_result updates only its own subagent tool, not the sibling subagent.
        parser.parse(
            """{"type":"user","parent_tool_use_id":"toolu-a","message":{"role":"user","content":[""" +
                """{"type":"tool_result","tool_use_id":"toolu-read-a","content":"42 lines"}""" +
                """]}}""",
        )
        // Echoed user prompt inside a subagent is ignored because parent input.prompt already holds it.
        val echoedPrompt =
            parser.parse(
                """{"type":"user","parent_tool_use_id":"toolu-a","message":{"role":"user","content":"Count lines in calc.py"}}""",
            )
        assertTrue(echoedPrompt.events.isEmpty())

        val doneA =
            parser.parse(
                """{"type":"user","toolUseResult":{"agentId":"agent-aaa","resolvedModel":"claude-sonnet-5","agentType":"Explore"},"message":{"role":"user","content":[""" +
                    """{"type":"tool_result","tool_use_id":"toolu-a","content":"calc.py has 42 lines."}""" +
                    """]}}""",
            )

        assertEquals("m-main", childA.messages.single().info.id)
        assertEquals("m-main", childB.messages.single().info.id)
        val mainParts = doneA.messages.single().parts.associateBy { it.id }
        val partA = mainParts.getValue("toolu-a")
        val partB = mainParts.getValue("toolu-b")

        assertEquals("Task", partA.tool)
        assertEquals("completed", (partA.state?.get("status") as? kotlinx.serialization.json.JsonPrimitive)?.content)
        assertEquals(
            "agent-aaa",
            (partA.state?.get(ClaudeStreamJsonParser.SUBAGENT_AGENT_ID_STATE_KEY) as? kotlinx.serialization.json.JsonPrimitive)?.content,
        )
        assertEquals(
            "claude-sonnet-5",
            (partA.state?.get(ClaudeStreamJsonParser.SUBAGENT_MODEL_STATE_KEY) as? kotlinx.serialization.json.JsonPrimitive)?.content,
        )

        val childrenA = partA.state?.get(ClaudeStreamJsonParser.SUBAGENT_PARTS_STATE_KEY) as kotlinx.serialization.json.JsonArray
        val childrenB = partB.state?.get(ClaudeStreamJsonParser.SUBAGENT_PARTS_STATE_KEY) as kotlinx.serialization.json.JsonArray
        assertEquals(1, childrenA.size)
        assertEquals(1, childrenB.size)
        val decodedA = json.decodeFromJsonElement(com.yugahashimoto.andcode.core.api.OpenCodePart.serializer(), childrenA.single())
        val decodedB = json.decodeFromJsonElement(com.yugahashimoto.andcode.core.api.OpenCodePart.serializer(), childrenB.single())
        assertEquals("toolu-read-a", decodedA.id)
        assertEquals("completed", (decodedA.state?.get("status") as? kotlinx.serialization.json.JsonPrimitive)?.content)
        assertEquals("toolu-read-b", decodedB.id)
        assertEquals("running", (decodedB.state?.get("status") as? kotlinx.serialization.json.JsonPrimitive)?.content)
    }

    @Test
    fun `parent_tool_use_id partial deltas accumulate and rekey cleanly onto finalized subagent messages`() {
        val parser = parser()
        parser.parse(
            """{"type":"assistant","message":{"id":"m-main","content":[{"type":"tool_use","id":"toolu-s1","name":"Task","input":{"prompt":"Inspect"}}]}}""",
        )
        parser.parse(
            """{"type":"stream_event","parent_tool_use_id":"toolu-s1","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"Hello "}}}""",
        )
        parser.parse(
            """{"type":"stream_event","parent_tool_use_id":"toolu-s1","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"world"}}}""",
        )
        val finalized =
            parser.parse(
                """{"type":"assistant","parent_tool_use_id":"toolu-s1","message":{"id":"m-sub-real","content":[{"type":"text","text":"Hello world!"}]}}""",
            )
        val parentPart = finalized.messages.single().parts.single()
        val children = parentPart.state?.get(ClaudeStreamJsonParser.SUBAGENT_PARTS_STATE_KEY) as kotlinx.serialization.json.JsonArray
        assertEquals(1, children.size)
        val decoded = json.decodeFromJsonElement(com.yugahashimoto.andcode.core.api.OpenCodePart.serializer(), children.single())
        assertEquals("m-sub-real-text", decoded.id)
        assertEquals("Hello world!", decoded.text)
    }

    @Test
    fun `failed turn settles open subagent child tools to error alongside parent Task tool`() {
        val parser = parser()
        parser.parse(
            """{"type":"assistant","message":{"id":"m-main","content":[{"type":"tool_use","id":"toolu-s1","name":"Task","input":{"prompt":"Inspect"}}]}}""",
        )
        parser.parse(
            """{"type":"assistant","parent_tool_use_id":"toolu-s1","message":{"id":"m-sub","content":[{"type":"tool_use","id":"toolu-bash","name":"Bash","input":{"command":"ls"}}]}}""",
        )
        val failed = parser.parse("""{"type":"result","subtype":"error_during_execution","is_error":true,"result":"boom"}""")
        val parentPart = failed.messages.single().parts.single()
        assertEquals("error", (parentPart.state?.get("status") as? kotlinx.serialization.json.JsonPrimitive)?.content)
        val children = parentPart.state?.get(ClaudeStreamJsonParser.SUBAGENT_PARTS_STATE_KEY) as kotlinx.serialization.json.JsonArray
        val decoded = json.decodeFromJsonElement(com.yugahashimoto.andcode.core.api.OpenCodePart.serializer(), children.single())
        assertEquals("error", (decoded.state?.get("status") as? kotlinx.serialization.json.JsonPrimitive)?.content)
    }
}
