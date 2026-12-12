package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class LocalOpenCodeBackendTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val runtimes = mutableListOf<LocalOpenCodeAcpRuntime>()
    private val serverThreads = mutableListOf<Thread>()

    @After
    fun tearDown() {
        runBlocking { runtimes.forEach { runCatching { it.stop() } } }
        serverThreads.forEach { it.interrupt() }
    }

    @Test
    fun `listSessions and listArchivedSessions paginate across cursors`() =
        runBlocking {
            val backend =
                createBackend { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" -> {
                            val cursor = (params?.get("cursor") as? JsonPrimitive)?.contentOrNull
                            val page =
                                if (cursor == null) {
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_1", "/workspace/app", "First"))
                                        }
                                        put("nextCursor", "page-2")
                                    }
                                } else {
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_2", "/workspace/app", "Second"))
                                            add(sessionObj("ses_3", "/workspace/app", "Archived on page 2"))
                                        }
                                    }
                                }
                            send(rpcResult(id, page))
                        }
                    }
                }

            backend.archiveSession("ses_3")

            val active = backend.listSessions()
            val archived = backend.listArchivedSessions()
            val single = backend.session("ses_3")

            assertEquals(listOf("ses_1", "ses_2"), active.map { it.id })
            assertEquals(listOf("ses_3"), archived.map { it.id })
            assertEquals("ses_3", single.id)
            assertTrue(single.time.archived != null)
        }

    @Test
    fun `prompt streams text and handles permission and elicitation requests over ACP stdio`() =
        runBlocking {
            val recordedResponses = CopyOnWriteArrayList<JsonObject>()
            val backend =
                createBackend(
                    onClientResponse = { recordedResponses += it },
                ) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_live") }))
                        "session/prompt" -> {
                            send(
                                buildJsonObject {
                                    put("jsonrpc", "2.0")
                                    put("id", "perm-1")
                                    put("method", "session/request_permission")
                                    putJsonObject("params") {
                                        put("sessionId", "ses_live")
                                        putJsonObject("toolCall") {
                                            put("toolCallId", "tc-1")
                                            put("title", "Bash")
                                        }
                                        putJsonArray("options") {
                                            add(
                                                buildJsonObject {
                                                    put("optionId", "opt-allow")
                                                    put("name", "Allow once")
                                                    put("kind", "allow_once")
                                                },
                                            )
                                        }
                                    }
                                },
                            )
                            send(
                                buildJsonObject {
                                    put("jsonrpc", "2.0")
                                    put("method", "session/update")
                                    putJsonObject("params") {
                                        put("sessionId", "ses_live")
                                        putJsonObject("update") {
                                            put("sessionUpdate", "agent_message_chunk")
                                            putJsonObject("content") {
                                                put("type", "text")
                                                put("text", "Hello over ACP")
                                            }
                                        }
                                    }
                                },
                            )
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            val session = backend.createSession(title = "ACP Chat", directory = "/workspace/app")
            assertEquals("ses_live", session.id)

            val permissionDeferred =
                async {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.PermissionAsked } as OpenCodeEvent.PermissionAsked
                    }
                }
            val idleDeferred =
                async {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_live" }
                    }
                }

            backend.sendMessage(
                sessionId = "ses_live",
                request = PromptRequest(text = "hi"),
            )

            val asked = permissionDeferred.await()
            assertTrue(backend.respondToPermission("ses_live", asked.request.id, PermissionResponse.ONCE, remember = false))
            idleDeferred.await()

            val stored = backend.storedMessages("ses_live")
            assertTrue(stored.any { msg -> msg.parts.any { it.text?.contains("Hello over ACP") == true } })
            assertTrue(recordedResponses.any { it["id"]?.jsonPrimitive?.content == "perm-1" })
            assertFalse(backend.health().version.isNullOrBlank())
        }

    private fun createBackend(
        onClientResponse: (JsonObject) -> Unit = {},
        handler: (method: String, id: JsonPrimitive?, params: JsonObject?, send: (JsonObject) -> Unit) -> Unit,
    ): LocalOpenCodeBackend {
        val runtimeDir = temporaryFolder.newFolder()
        val rootfs = File(runtimeDir, "environment/rootfs").apply { mkdirs() }
        val installed =
            LocalRuntimeInstaller.InstalledRuntime(
                metadata = LocalRuntimeMetadata(version = "2.5.0", installedAt = 123L),
                commandSuite =
                    EmbeddedCommandSuite.Paths(
                        home = rootfs,
                        tmp = rootfs,
                        nativeLibraryDirectory = rootfs,
                        proot = rootfs,
                        loader = rootfs,
                        loader32 = rootfs,
                    ),
                rootfs = rootfs,
                openCode =
                    File(rootfs, "usr/local/bin/opencode").apply {
                        parentFile?.mkdirs()
                        writeText("bin")
                    },
            )

        val acpRuntime =
            LocalOpenCodeAcpRuntime(
                runtimeDirectory = runtimeDir,
                installedRuntimeProvider = { installed },
                processStarter = {
                    val clientToServerIn = PipedInputStream(64 * 1024)
                    val clientToServerOut = PipedOutputStream(clientToServerIn)
                    val serverToClientIn = PipedInputStream(64 * 1024)
                    val serverToClientOut = PipedOutputStream(serverToClientIn)
                    val alive = AtomicBoolean(true)
                    val writeLock = Any()

                    fun send(obj: JsonObject) {
                        val line = (Json.encodeToString(JsonObject.serializer(), obj) + "\n").toByteArray()
                        synchronized(writeLock) {
                            serverToClientOut.write(line)
                            serverToClientOut.flush()
                        }
                    }

                    val thread =
                        Thread {
                            try {
                                BufferedReader(InputStreamReader(clientToServerIn)).use { reader ->
                                    while (alive.get()) {
                                        val line = reader.readLine() ?: break
                                        val frame = Json.parseToJsonElement(line).jsonObject
                                        val method = (frame["method"] as? JsonPrimitive)?.content
                                        val id = frame["id"] as? JsonPrimitive
                                        if (method != null) {
                                            handler(method, id, frame["params"] as? JsonObject, ::send)
                                        } else {
                                            onClientResponse(frame)
                                        }
                                    }
                                }
                            } catch (_: Throwable) {
                                // Closed during teardown.
                            } finally {
                                alive.set(false)
                                runCatching { serverToClientOut.close() }
                            }
                        }.apply {
                            isDaemon = true
                            start()
                        }
                    serverThreads += thread

                    object : LocalOpenCodeAcpRuntime.AcpProcessHandle {
                        override val stdin: OutputStream = clientToServerOut
                        override val stdout: InputStream = serverToClientIn
                        override val pid: Long? = null
                        override val isAlive: Boolean get() = alive.get()

                        override fun destroy() {
                            alive.set(false)
                            runCatching { clientToServerOut.close() }
                            runCatching { serverToClientOut.close() }
                            thread.interrupt()
                        }
                    }
                },
            ).also(runtimes::add)

        return LocalOpenCodeBackend(acpRuntime = acpRuntime)
    }

    private fun rpcResult(
        id: JsonPrimitive?,
        result: JsonObject,
    ): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            if (id != null) put("id", id)
            put("result", result)
        }

    private fun sessionObj(
        id: String,
        cwd: String,
        title: String,
    ): JsonObject =
        buildJsonObject {
            put("sessionId", id)
            put("cwd", cwd)
            put("title", title)
        }
}
