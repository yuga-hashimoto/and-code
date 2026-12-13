package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.PrintWriter
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class AntigravityAcpBridgeTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `handles elicitation question and permission request interactively over ACP stdio`() =
        runBlocking {
            val acpSessionId = "acp-sess-1"
            val appSessionId = "app-1"
            val resultKey = "result"
            val server =
                startFakeServer(acpSessionId) { reader, out, received ->
                    out.println(permissionRequestFrame("p1", acpSessionId, "echo hi"))
                    received += json.parseToJsonElement(reader.readLine()).jsonObject
                    out.println(elicitationRequestFrame("q1", acpSessionId))
                    received += json.parseToJsonElement(reader.readLine()).jsonObject
                    out.println(textChunkFrame(acpSessionId, "Done!"))
                }
            val events = Collections.synchronizedList(mutableListOf<OpenCodeEvent>())
            val bridge = AntigravityAcpBridge({ server.transport }, { events += it })
            try {
                val turnDeferred =
                    async {
                        bridge.sendTurn(
                            appSessionId = appSessionId,
                            workingDirectory = "/workspace",
                            existingConversationId = null,
                            promptText = "hello",
                            attachments = emptyList(),
                            model = "gemini-4-neon-high",
                            variant = null,
                            permissionMode = AntigravityPermissionMode.ACCEPT_EDITS,
                        )
                    }

                val permAsked = awaitEvent<OpenCodeEvent.PermissionAsked>(events)
                assertEquals(appSessionId, permAsked.request.sessionId)
                assertTrue(bridge.respondPermission(permAsked.request.id, PermissionResponse.ONCE, false))

                val questionAsked = awaitEvent<OpenCodeEvent.QuestionAsked>(events)
                assertEquals(appSessionId, questionAsked.request.sessionId)
                assertEquals(1, bridge.pendingQuestions().size)
                assertTrue(bridge.answerQuestion(questionAsked.request.id, listOf(listOf("B"))))
                assertTrue(bridge.pendingQuestions().isEmpty())

                val result = turnDeferred.await()
                assertEquals(acpSessionId, result.acpSessionId)
                assertEquals("Done!", result.finalText)
                assertFalse(result.cancelled)

                val permReply = server.received.first { it["id"]?.jsonPrimitive?.content == "p1" }
                assertEquals(
                    "allow",
                    permReply.getValue(resultKey).jsonObject.getValue("outcome").jsonObject.getValue("optionId").jsonPrimitive.content,
                )
                val elicitReply = server.received.first { it["id"]?.jsonPrimitive?.content == "q1" }
                assertEquals("accept", elicitReply.getValue(resultKey).jsonObject.getValue("action").jsonPrimitive.content)
                assertEquals(
                    "2",
                    elicitReply.getValue(resultKey).jsonObject.getValue("content").jsonObject.getValue("q1").jsonPrimitive.content,
                )
            } finally {
                bridge.close()
                server.thread.join(2_000)
            }
        }

    @Test
    fun `auto-approves permission requests in FULL_ACCESS mode without surfacing PermissionAsked`() =
        runBlocking {
            val server =
                startFakeServer("acp-auto") { reader, out, received ->
                    out.println(permissionRequestFrame("p-auto", "acp-auto", "ls"))
                    received += json.parseToJsonElement(reader.readLine()).jsonObject
                }
            val events = Collections.synchronizedList(mutableListOf<OpenCodeEvent>())
            val bridge = AntigravityAcpBridge({ server.transport }, { events += it })
            try {
                bridge.sendTurn(
                    appSessionId = "app-auto",
                    workingDirectory = "/workspace",
                    existingConversationId = null,
                    promptText = "run ls",
                    attachments = emptyList(),
                    model = null,
                    variant = null,
                    permissionMode = AntigravityPermissionMode.FULL_ACCESS,
                )
                assertTrue(events.none { it is OpenCodeEvent.PermissionAsked })
                val permReply = server.received.first { it["id"]?.jsonPrimitive?.content == "p-auto" }
                assertEquals(
                    "allow",
                    permReply["result"]!!.jsonObject["outcome"]!!.jsonObject["optionId"]!!.jsonPrimitive.content,
                )
            } finally {
                bridge.close()
                server.thread.join(2_000)
            }
        }

    @Test
    fun `FULL_ACCESS falls back to accept-edits when agy refuses auto mode`() =
        runBlocking {
            val server =
                startFakeServer("acp-noauto", rejectAutoMode = true) { reader, out, received ->
                    out.println(permissionRequestFrame("p-noauto", "acp-noauto", "ls"))
                    received += json.parseToJsonElement(reader.readLine()).jsonObject
                }
            val events = Collections.synchronizedList(mutableListOf<OpenCodeEvent>())
            val bridge = AntigravityAcpBridge({ server.transport }, { events += it })
            try {
                bridge.sendTurn(
                    appSessionId = "app-noauto",
                    workingDirectory = "/workspace",
                    existingConversationId = null,
                    promptText = "run ls",
                    attachments = emptyList(),
                    model = null,
                    variant = null,
                    permissionMode = AntigravityPermissionMode.FULL_ACCESS,
                )
                val modes =
                    server.received
                        .filter { it["method"]?.jsonPrimitive?.content == "session/set_config_option" }
                        .map { it["params"]!!.jsonObject["value"]!!.jsonPrimitive.content }
                assertEquals(listOf("auto", "accept-edits"), modes)
                assertTrue(events.none { it is OpenCodeEvent.PermissionAsked })
                val permReply = server.received.first { it["id"]?.jsonPrimitive?.content == "p-noauto" }
                assertEquals(
                    "allow",
                    permReply["result"]!!.jsonObject["outcome"]!!.jsonObject["optionId"]!!.jsonPrimitive.content,
                )
            } finally {
                bridge.close()
                server.thread.join(2_000)
            }
        }

    private fun startFakeServer(
        acpSessionId: String,
        rejectAutoMode: Boolean = false,
        onPrompt: (BufferedReader, PrintWriter, CopyOnWriteArrayList<JsonObject>) -> Unit,
    ): FakeServer {
        val clientToServerIn = PipedInputStream()
        val clientToServerOut = PipedOutputStream(clientToServerIn)
        val serverToClientIn = PipedInputStream()
        val serverToClientOut = PipedOutputStream(serverToClientIn)
        val serverOut = PrintWriter(serverToClientOut, true, Charsets.UTF_8)
        val received = CopyOnWriteArrayList<JsonObject>()
        val serverThread =
            thread(isDaemon = true) {
                BufferedReader(InputStreamReader(clientToServerIn, Charsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        val frame = json.parseToJsonElement(line).jsonObject
                        received += frame
                        val method = frame["method"]?.jsonPrimitive?.content
                        val id = frame["id"]
                        when (method) {
                            "initialize" ->
                                serverOut.println("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1}}""")
                            "session/new" ->
                                serverOut.println("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"$acpSessionId"}}""")
                            "session/set_config_option" ->
                                if (rejectAutoMode && frame["params"]?.jsonObject?.get("value")?.jsonPrimitive?.content == "auto") {
                                    serverOut.println(
                                        """{"jsonrpc":"2.0","id":$id,"error":{"code":-32602,""" +
                                            """"message":"Auto mode is not available"}}""",
                                    )
                                } else {
                                    serverOut.println("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                                }
                            "session/prompt" -> {
                                onPrompt(reader, serverOut, received)
                                serverOut.println("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
                            }
                        }
                    }
                }
            }
        val transport =
            AntigravityAcpTransport(
                input = serverToClientIn,
                output = clientToServerOut,
                isAlive = { true },
                close = {
                    runCatching { clientToServerOut.close() }
                    runCatching { serverToClientOut.close() }
                },
            )
        return FakeServer(transport, received, serverThread)
    }

    private fun permissionRequestFrame(
        id: String,
        sessionId: String,
        title: String,
    ): String =
        """{"jsonrpc":"2.0","id":"$id","method":"session/request_permission","params":{""" +
            """"sessionId":"$sessionId","toolCall":{"toolCallId":"tc1","title":"$title","kind":"execute"},""" +
            """"options":[{"optionId":"allow","name":"Allow","kind":"allow_once"},""" +
            """{"optionId":"deny","name":"Deny","kind":"reject_once"}]}}"""

    private fun elicitationRequestFrame(
        id: String,
        sessionId: String,
    ): String =
        """{"jsonrpc":"2.0","id":"$id","method":"elicitation/create","params":{""" +
            """"sessionId":"$sessionId","mode":"form","message":"Pick one","requestedSchema":{""" +
            """"type":"object","properties":{"q1":{"type":"string","title":"Choose",""" +
            """"oneOf":[{"const":"1","title":"A"},{"const":"2","title":"B"}]}}}}}"""

    private fun textChunkFrame(
        sessionId: String,
        text: String,
    ): String =
        """{"jsonrpc":"2.0","method":"session/update","params":{""" +
            """"sessionId":"$sessionId","update":{"sessionUpdate":"agent_message_chunk",""" +
            """"content":{"type":"text","text":"$text"}}}}"""

    private suspend inline fun <reified T : OpenCodeEvent> awaitEvent(events: List<OpenCodeEvent>): T {
        repeat(100) {
            synchronized(events) {
                events.filterIsInstance<T>().firstOrNull()?.let { return it }
            }
            delay(20)
        }
        error("Timed out waiting for ${T::class.simpleName.orEmpty()}")
    }

    private data class FakeServer(
        val transport: AntigravityAcpTransport,
        val received: CopyOnWriteArrayList<JsonObject>,
        val thread: Thread,
    )
}
