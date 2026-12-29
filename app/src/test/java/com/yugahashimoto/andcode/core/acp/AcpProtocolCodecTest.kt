package com.yugahashimoto.andcode.core.acp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpProtocolCodecTest {
    private val codec = AcpProtocolCodec()
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `encodes initialize request with JSON-RPC 2_0 fields`() {
        val encoded = codec.encodeInitialize(id = 1L, clientVersion = "1.2.42")
        val obj = json.parseToJsonElement(encoded).jsonObject
        assertEquals("2.0", obj["jsonrpc"]?.jsonPrimitive?.content)
        assertEquals("1", obj["id"]?.jsonPrimitive?.content)
        assertEquals("initialize", obj["method"]?.jsonPrimitive?.content)
        val params = obj["params"]!!.jsonObject
        assertEquals("1", params["protocolVersion"]?.jsonPrimitive?.content)
        assertEquals("1.2.42", params["clientInfo"]!!.jsonObject["version"]?.jsonPrimitive?.content)
    }

    @Test
    fun `encodes session prompt and cancel frames`() {
        val prompt = json.parseToJsonElement(codec.encodePrompt(2L, "sess-1", "Hello ACP")).jsonObject
        assertEquals("session/prompt", prompt["method"]?.jsonPrimitive?.content)
        assertEquals("sess-1", prompt["params"]!!.jsonObject["sessionId"]?.jsonPrimitive?.content)

        val cancel = json.parseToJsonElement(codec.encodeCancel("sess-1")).jsonObject
        assertEquals("session/cancel", cancel["method"]?.jsonPrimitive?.content)
        assertNull(cancel["id"])
    }

    @Test
    fun `decodes response, notification, and server request frames`() {
        val resp = codec.decodeLine("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}""")
        assertTrue(resp is AcpInboundFrame.Response)
        assertEquals(1L, (resp as AcpInboundFrame.Response).id)
        assertNull(resp.error)

        val notif = codec.decodeLine("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1"}}""")
        assertTrue(notif is AcpInboundFrame.Notification)
        assertEquals("session/update", (notif as AcpInboundFrame.Notification).method)

        val req =
            codec.decodeLine(
                """{"jsonrpc":"2.0","id":9,"method":"session/request_permission","params":{"sessionId":"s1"}}""",
            )
        assertTrue(req is AcpInboundFrame.ServerRequest)
        assertEquals(JsonPrimitive(9), (req as AcpInboundFrame.ServerRequest).id)
    }

    @Test
    fun `parses agent message, thought, tool call, and unknown session updates`() {
        val msgJson =
            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1",""" +
                """"update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Hi"}}}}"""
        val msgFrame = codec.decodeLine(msgJson) as AcpInboundFrame.Notification
        val msgUpdate = codec.parseSessionUpdate(msgFrame.params!!)
        assertEquals(AcpSessionUpdate.AgentMessageChunk("s1", "Hi"), msgUpdate)

        val thoughtJson =
            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1",""" +
                """"update":{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"Thinking"}}}}"""
        val thoughtFrame = codec.decodeLine(thoughtJson) as AcpInboundFrame.Notification
        assertEquals(
            AcpSessionUpdate.AgentThoughtChunk("s1", "Thinking"),
            codec.parseSessionUpdate(thoughtFrame.params!!),
        )

        val toolJson =
            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1",""" +
                """"update":{"sessionUpdate":"tool_call","toolCallId":"t1",""" +
                """"title":"Read file","status":"in_progress","kind":"read"}}}"""
        val toolFrame = codec.decodeLine(toolJson) as AcpInboundFrame.Notification
        assertEquals(
            AcpSessionUpdate.ToolCall("s1", "t1", "Read file", "in_progress", "read"),
            codec.parseSessionUpdate(toolFrame.params!!),
        )

        val unknownJson =
            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1",""" +
                """"update":{"sessionUpdate":"future_event"}}}"""
        val unknownFrame = codec.decodeLine(unknownJson) as AcpInboundFrame.Notification
        assertEquals(
            AcpSessionUpdate.Unknown("s1", "future_event"),
            codec.parseSessionUpdate(unknownFrame.params!!),
        )
    }

    @Test
    fun `encodes permission selection and cancellation responses`() {
        val selected = json.parseToJsonElement(codec.encodePermissionResponse(JsonPrimitive(7), "allow_once")).jsonObject
        assertEquals("7", selected["id"]?.jsonPrimitive?.content)
        val outcome = selected["result"]!!.jsonObject["outcome"]!!.jsonObject
        assertEquals("selected", outcome["outcome"]?.jsonPrimitive?.content)
        assertEquals("allow_once", outcome["optionId"]?.jsonPrimitive?.content)

        val cancelled = json.parseToJsonElement(codec.encodePermissionResponse(JsonPrimitive(8), null)).jsonObject
        val cancelOutcome = cancelled["result"]!!.jsonObject["outcome"]!!.jsonObject
        assertEquals("cancelled", cancelOutcome["outcome"]?.jsonPrimitive?.content)
        assertNull(cancelOutcome["optionId"])
    }

    @Test
    fun `a permission request with a string id is answered with the same id`() {
        val line =
            """{"jsonrpc":"2.0","id":"req-1","method":"session/request_permission",""" +
                """"params":{"sessionId":"s1"}}"""
        val request = codec.decodeLine(line) as AcpInboundFrame.ServerRequest
        assertEquals(JsonPrimitive("req-1"), request.id)

        val reply = json.parseToJsonElement(codec.encodePermissionResponse(request.id, "allow_once")).jsonObject
        assertEquals(JsonPrimitive("req-1"), reply["id"])
    }

    @Test
    fun `updates with non-string fields are skipped instead of throwing`() {
        val badSession =
            json.parseToJsonElement(
                """{"sessionId":{},"update":{"sessionUpdate":"agent_message_chunk","content":{"text":"hi"}}}""",
            ).jsonObject
        assertNull(codec.parseSessionUpdate(badSession))

        val badText =
            json.parseToJsonElement(
                """{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"text":[]}}}""",
            ).jsonObject
        assertNull(codec.parseSessionUpdate(badText))
    }

    @Test
    fun `parses plan session update entries`() {
        val planJson =
            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1",""" +
                """"update":{"sessionUpdate":"plan","entries":[""" +
                """{"content":"Inspect codebase","status":"completed","priority":"high"},""" +
                """{"content":"Write tests"}]}}}"""
        val frame = codec.decodeLine(planJson) as AcpInboundFrame.Notification
        assertEquals(
            AcpSessionUpdate.Plan(
                sessionId = "s1",
                entries =
                    listOf(
                        AcpPlanEntry(content = "Inspect codebase", status = "completed", priority = "high"),
                        AcpPlanEntry(content = "Write tests", status = "pending", priority = "medium"),
                    ),
            ),
            codec.parseSessionUpdate(frame.params!!),
        )
    }

    @Test
    fun `parses kind on tool_call_update`() {
        val updateJson =
            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1",""" +
                """"update":{"sessionUpdate":"tool_call_update","toolCallId":"t1",""" +
                """"title":"git status","kind":"execute","status":"completed"}}}"""
        val frame = codec.decodeLine(updateJson) as AcpInboundFrame.Notification
        assertEquals(
            AcpSessionUpdate.ToolCallUpdate(
                sessionId = "s1",
                toolCallId = "t1",
                status = "completed",
                title = "git status",
                kind = "execute",
            ),
            codec.parseSessionUpdate(frame.params!!),
        )
    }

    @Test
    fun `parses opencode retry metadata in nested, flat, string-error, and cleared shapes`() {
        val nested =
            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1",""" +
                """"update":{"sessionUpdate":"session_info_update","_meta":{"opencode/retry":{""" +
                """"attempt":2,"error":{"message":"Too many requests"},"nextRetryAt":"2026-12-30T00:01:00Z"}}}}}"""
        val nestedUpdate =
            codec.parseSessionUpdate((codec.decodeLine(nested) as AcpInboundFrame.Notification).params!!)
                as AcpSessionUpdate.SessionInfoUpdate
        assertEquals(
            AcpRetryInfo(attempt = 2, message = "Too many requests", nextRetryAt = "2026-12-30T00:01:00Z"),
            nestedUpdate.retry,
        )
        assertEquals(false, nestedUpdate.retryCleared)

        val flat =
            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1",""" +
                """"update":{"sessionUpdate":"session_info_update","_meta":{"opencode/retry":{""" +
                """"attempt":3,"message":"Rate limit exceeded","next":1735516860000}}}}}"""
        val flatUpdate =
            codec.parseSessionUpdate((codec.decodeLine(flat) as AcpInboundFrame.Notification).params!!)
                as AcpSessionUpdate.SessionInfoUpdate
        assertEquals(
            AcpRetryInfo(attempt = 3, message = "Rate limit exceeded", nextRetryAt = "1735516860000"),
            flatUpdate.retry,
        )

        val stringError =
            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1",""" +
                """"update":{"sessionUpdate":"session_info_update","_meta":{"opencode/retry":{""" +
                """"attempt":1,"error":"Too many requests right now."}}}}}"""
        val stringErrorUpdate =
            codec.parseSessionUpdate((codec.decodeLine(stringError) as AcpInboundFrame.Notification).params!!)
                as AcpSessionUpdate.SessionInfoUpdate
        assertEquals(
            AcpRetryInfo(attempt = 1, message = "Too many requests right now.", nextRetryAt = null),
            stringErrorUpdate.retry,
        )

        val cleared =
            """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1",""" +
                """"update":{"sessionUpdate":"session_info_update","_meta":{"opencode/retry":null}}}}"""
        val clearedUpdate =
            codec.parseSessionUpdate((codec.decodeLine(cleared) as AcpInboundFrame.Notification).params!!)
                as AcpSessionUpdate.SessionInfoUpdate
        assertNull(clearedUpdate.retry)
        assertEquals(true, clearedUpdate.retryCleared)
    }
}
