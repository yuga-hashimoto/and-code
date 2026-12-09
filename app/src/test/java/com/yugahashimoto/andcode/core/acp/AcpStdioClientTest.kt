package com.yugahashimoto.andcode.core.acp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.EOFException
import java.io.InputStreamReader
import java.io.PipedInputStream
import java.io.PipedOutputStream

class AcpStdioClientTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `completes initialize, newSession, prompt with updates, cancel, and permission reply`() {
        val clientToServerIn = PipedInputStream()
        val clientToServerOut = PipedOutputStream(clientToServerIn)
        val serverToClientIn = PipedInputStream()
        val serverToClientOut = PipedOutputStream(serverToClientIn)

        val updates = mutableListOf<AcpSessionUpdate>()
        val permissionReceived = CompletableDeferred<JsonPrimitive>()
        val client =
            AcpStdioClient(
                output = clientToServerOut,
                onSessionUpdate = { updates += it },
                onPermissionRequest = { reqId, _ -> permissionReceived.complete(reqId) },
            )

        runBlocking {
            val readerJob = client.startReader(this, serverToClientIn)
            val serverJob =
                async(Dispatchers.IO) {
                    val serverReader = BufferedReader(InputStreamReader(clientToServerIn, Charsets.UTF_8))

                    fun send(line: String) {
                        serverToClientOut.write((line + "\n").toByteArray(Charsets.UTF_8))
                        serverToClientOut.flush()
                    }

                    val initReq = json.parseToJsonElement(serverReader.readLine()).jsonObject
                    assertEquals("initialize", initReq["method"]?.jsonPrimitive?.content)
                    val initResp =
                        """{"jsonrpc":"2.0","id":${initReq["id"]},""" +
                            """"result":{"protocolVersion":1,"agentInfo":{"name":"test-acp","version":"0.1"}}}"""
                    send(initResp)

                    val newReq = json.parseToJsonElement(serverReader.readLine()).jsonObject
                    assertEquals("session/new", newReq["method"]?.jsonPrimitive?.content)
                    send("""{"jsonrpc":"2.0","id":${newReq["id"]},"result":{"sessionId":"s-42"}}""")

                    val promptReq = json.parseToJsonElement(serverReader.readLine()).jsonObject
                    assertEquals("session/prompt", promptReq["method"]?.jsonPrimitive?.content)
                    val updateMsg =
                        """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-42",""" +
                            """"update":{"sessionUpdate":"agent_message_chunk",""" +
                            """"content":{"type":"text","text":"Hello"}}}}"""
                    send(updateMsg)
                    val permReq =
                        """{"jsonrpc":"2.0","id":"perm-99",""" +
                            """"method":"session/request_permission","params":{"sessionId":"s-42"}}"""
                    send(permReq)

                    val permReply = json.parseToJsonElement(serverReader.readLine()).jsonObject
                    assertEquals("perm-99", permReply["id"]?.jsonPrimitive?.content)
                    send("""{"jsonrpc":"2.0","id":${promptReq["id"]},"result":{"stopReason":"end_turn"}}""")

                    val cancelNotif = json.parseToJsonElement(serverReader.readLine()).jsonObject
                    assertEquals("session/cancel", cancelNotif["method"]?.jsonPrimitive?.content)
                }

            try {
                val initResult = withTimeout(3_000L) { client.initialize("1.2.43") }
                assertEquals("test-acp", initResult.agentInfo?.name)

                val session = withTimeout(3_000L) { client.newSession("/workspace") }
                assertEquals("s-42", session.sessionId)

                val promptDeferred = async { client.prompt("s-42", "Hi") }
                val reqId = withTimeout(3_000L) { permissionReceived.await() }
                assertEquals(JsonPrimitive("perm-99"), reqId)
                client.respondPermission(reqId, "allow_once")

                val promptResult = withTimeout(3_000L) { promptDeferred.await() }
                assertEquals("end_turn", promptResult.stopReason)
                assertEquals(listOf(AcpSessionUpdate.AgentMessageChunk("s-42", "Hello")), updates)

                client.cancel("s-42")
                serverJob.await()
            } finally {
                client.close()
                runCatching { serverToClientOut.close() }
                readerJob.join()
            }
        }
    }

    @Test
    fun `replies with -32601 to unsupported server requests and survives callback errors`() {
        val clientToServerIn = PipedInputStream()
        val clientToServerOut = PipedOutputStream(clientToServerIn)
        val serverToClientIn = PipedInputStream()
        val serverToClientOut = PipedOutputStream(serverToClientIn)
        var failureCount = 0
        val client =
            AcpStdioClient(
                output = clientToServerOut,
                onSessionUpdate = { error("callback boom") },
                onReaderFailure = { failureCount++ },
            )
        // The client must not send initialize until the -32601 reply is read, or the server below
        // could read the initialize request first.
        val errorReplyChecked = CompletableDeferred<Unit>()

        runBlocking {
            val readerJob = client.startReader(this, serverToClientIn)
            val serverJob =
                async(Dispatchers.IO) {
                    val serverReader = BufferedReader(InputStreamReader(clientToServerIn, Charsets.UTF_8))

                    fun send(line: String) {
                        serverToClientOut.write((line + "\n").toByteArray(Charsets.UTF_8))
                        serverToClientOut.flush()
                    }
                    send("""{"jsonrpc":"2.0","id":7,"method":"fs/unknown","params":{}}""")
                    val errReply = json.parseToJsonElement(serverReader.readLine()).jsonObject
                    assertEquals("7", errReply["id"]?.jsonPrimitive?.content)
                    assertEquals("-32601", errReply["error"]!!.jsonObject["code"]?.jsonPrimitive?.content)
                    errorReplyChecked.complete(Unit)

                    val boomUpdate =
                        """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1",""" +
                            """"update":{"sessionUpdate":"agent_message_chunk",""" +
                            """"content":{"type":"text","text":"x"}}}}"""
                    send(boomUpdate)
                    val initReq = json.parseToJsonElement(serverReader.readLine()).jsonObject
                    send("""{"jsonrpc":"2.0","id":${initReq["id"]},"result":{"protocolVersion":1}}""")
                }
            try {
                withTimeout(3_000L) { errorReplyChecked.await() }
                val init = withTimeout(3_000L) { client.initialize("1.2.43") }
                assertEquals(1, init.protocolVersion)
                assertEquals(1, failureCount)
                serverJob.await()
            } finally {
                client.close()
                runCatching { serverToClientOut.close() }
                readerJob.join()
            }
        }
    }

    @Test
    fun `enforces single startReader, fails pending on close and EOF, and rejects post-close calls`() {
        val clientToServerIn = PipedInputStream()
        val clientToServerOut = PipedOutputStream(clientToServerIn)
        val serverToClientIn = PipedInputStream()
        val serverToClientOut = PipedOutputStream(serverToClientIn)
        val client = AcpStdioClient(output = clientToServerOut)

        assertThrows(EOFException::class.java) {
            runBlocking {
                val readerJob = client.startReader(this, serverToClientIn)
                assertThrows(IllegalStateException::class.java) { client.startReader(this, serverToClientIn) }
                val serverJob =
                    async(Dispatchers.IO) {
                        BufferedReader(InputStreamReader(clientToServerIn)).readLine()
                        serverToClientOut.close()
                    }
                try {
                    withTimeout(3_000L) { client.initialize("1.2.43") }
                } finally {
                    serverJob.await()
                    client.close()
                    readerJob.join()
                }
            }
        }

        assertThrows(IllegalStateException::class.java) {
            runBlocking { client.initialize("1.2.43") }
        }
    }

    @Test
    fun `fails pending request with AcpRpcException on JSON-RPC error`() {
        val clientToServerIn = PipedInputStream()
        val clientToServerOut = PipedOutputStream(clientToServerIn)
        val serverToClientIn = PipedInputStream()
        val serverToClientOut = PipedOutputStream(serverToClientIn)
        val client = AcpStdioClient(output = clientToServerOut)

        val error =
            assertThrows(AcpRpcException::class.java) {
                runBlocking {
                    val readerJob = client.startReader(this, serverToClientIn)
                    val serverJob =
                        async(Dispatchers.IO) {
                            val reqLine = BufferedReader(InputStreamReader(clientToServerIn)).readLine()
                            val req = json.parseToJsonElement(reqLine).jsonObject
                            val reply =
                                """{"jsonrpc":"2.0","id":${req["id"]},""" +
                                    """"error":{"code":-32602,"message":"Invalid cwd"}}"""
                            serverToClientOut.write((reply + "\n").toByteArray(Charsets.UTF_8))
                            serverToClientOut.flush()
                        }
                    try {
                        withTimeout(3_000L) { client.newSession("/missing") }
                    } finally {
                        serverJob.await()
                        client.close()
                        runCatching { serverToClientOut.close() }
                        readerJob.join()
                    }
                }
            }
        assertEquals(-32602, error.code)
        assertTrue(error.message.contains("Invalid cwd"))
    }
}
