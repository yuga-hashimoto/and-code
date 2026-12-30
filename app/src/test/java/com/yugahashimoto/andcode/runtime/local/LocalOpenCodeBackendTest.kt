package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.acp.AcpRpcException
import com.yugahashimoto.andcode.core.api.OpenCodeApi
import com.yugahashimoto.andcode.core.api.OpenCodeApiClient
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeFileChange
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.OpenCodeTodo
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.diagnostics.inspectRun
import com.yugahashimoto.andcode.data.connection.ConnectionProfile
import com.yugahashimoto.andcode.data.repository.transportResumePlan
import com.yugahashimoto.andcode.runtime.ContextWindowUsage
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@Suppress("LargeClass")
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
    fun `archiveSession for unknown session does not pollute archived store`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder()
            val (backend, _) =
                createBackendWithRuntime(runtimeDir = runtimeDir) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_1", "/workspace/app", "First"))
                                        }
                                    },
                                ),
                            )
                    }
                }

            val result = runCatching { backend.archiveSession("foreign_claude_session") }

            assertTrue(result.isFailure)
            val archivedFile = File(runtimeDir, "opencode-archived-sessions.json")
            assertTrue(!archivedFile.exists() || !archivedFile.readText().contains("foreign_claude_session"))
        }

    @Test
    fun `unarchiveSession keeps archived state when session lookup fails`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder()
            val failList = AtomicBoolean(false)
            val (backend, _) =
                createBackendWithRuntime(runtimeDir = runtimeDir) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            if (failList.get()) {
                                send(rpcError(id, -32000, "temporary lookup error"))
                            } else {
                                send(
                                    rpcResult(
                                        id,
                                        buildJsonObject {
                                            putJsonArray("sessions") {
                                                add(sessionObj("ses_1", "/workspace/app", "First"))
                                            }
                                        },
                                    ),
                                )
                            }
                    }
                }

            backend.archiveSession("ses_1")
            failList.set(true)

            val result = runCatching { backend.unarchiveSession("ses_1") }

            assertTrue(result.isFailure)
            failList.set(false)
            assertEquals(listOf("ses_1"), backend.listArchivedSessions().map { it.id })
        }

    @Test
    fun `concurrent cold-start callers wait for initialize before sending session requests`() =
        runBlocking {
            val initializeReceived = CompletableDeferred<Unit>()
            val releaseInitialize = CompletableDeferred<Unit>()
            val initializeResponseSent = AtomicBoolean(false)
            val requestsBeforeInitializeResponse = CopyOnWriteArrayList<String>()
            val backend =
                createBackend(
                    onStdinLine = { line ->
                        val method =
                            runCatching {
                                Json.parseToJsonElement(line).jsonObject["method"]?.jsonPrimitive?.content
                            }.getOrNull()
                        if (method != null && !initializeResponseSent.get()) {
                            requestsBeforeInitializeResponse += method
                        }
                    },
                ) { method, id, _, send ->
                    when (method) {
                        "initialize" -> {
                            initializeReceived.complete(Unit)
                            runBlocking { releaseInitialize.await() }
                            initializeResponseSent.set(true)
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        }

                        "session/list" ->
                            send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                    }
                }

            val first = async(Dispatchers.IO) { backend.listSessions() }
            withTimeout(5_000) { initializeReceived.await() }
            val second = async(Dispatchers.IO) { backend.listSessions() }
            delay(300)

            assertTrue(
                "session request reached the process before initialize completed: $requestsBeforeInitializeResponse",
                requestsBeforeInitializeResponse.none { it == "session/list" },
            )

            releaseInitialize.complete(Unit)
            assertTrue(withTimeout(5_000) { first.await() }.isEmpty())
            assertTrue(withTimeout(5_000) { second.await() }.isEmpty())
        }

    @Test
    fun `failed initialize does not leave a usable client and the next call relaunches`() =
        runBlocking {
            val spawnCount = AtomicInteger(0)
            val (backend, runtime) =
                createBackendWithRuntime(
                    onSpawn = { spawnCount.incrementAndGet() },
                ) { method, id, _, send ->
                    when (method) {
                        "initialize" ->
                            if (spawnCount.get() == 1) {
                                send(rpcError(id, -32000, "initialize exploded"))
                            } else {
                                send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                            }

                        "session/list" ->
                            send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                    }
                }

            val firstError = runCatching { backend.listSessions() }.exceptionOrNull()

            assertTrue(firstError is AcpRpcException)
            assertTrue(firstError?.message?.contains("initialize exploded") == true)
            assertFalse(runtime.isProcessRunning())
            assertEquals(1, spawnCount.get())
            assertTrue(withTimeout(5_000) { backend.listSessions() }.isEmpty())
            assertEquals(2, spawnCount.get())
        }

    @Test
    fun `sendMessage fails without sending a prompt when the model config option is rejected`() =
        runBlocking {
            val promptRequests = AtomicInteger(0)
            val (backend, runtime) =
                createBackendWithRuntime { method, id, params, send ->
                    when (method) {
                        "initialize" ->
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))

                        "session/new" ->
                            send(rpcResult(id, buildJsonObject { put("sessionId", "ses_model") }))

                        "session/set_config_option" ->
                            if ((params?.get("configId") as? JsonPrimitive)?.contentOrNull == "model") {
                                send(rpcError(id, -32602, "Model not found: removed/model"))
                            } else {
                                send(rpcResult(id, buildJsonObject {}))
                            }

                        "session/prompt" -> {
                            promptRequests.incrementAndGet()
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            backend.createSession(title = "Model", directory = "/workspace/app")
            val error =
                runCatching {
                    backend.sendMessage(
                        sessionId = "ses_model",
                        request =
                            PromptRequest(
                                text = "hi",
                                providerId = "removed",
                                modelId = "model",
                            ),
                    )
                }.exceptionOrNull()

            assertTrue(error is AcpRpcException)
            assertTrue(error?.message?.contains("Model not found: removed/model") == true)
            assertEquals(0, promptRequests.get())
            assertTrue(backend.storedMessages("ses_model").isEmpty())
            assertFalse(runtime.needsForeground.value)
        }

    @Test
    fun `the context the server reports in usage_update is what the chat reads`() =
        runBlocking {
            val backend =
                createBackend { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_usage") }))
                        "session/prompt" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                            send(usageUpdate(sid, used = 41_000L, size = 200_000L))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            backend.createSession(title = "Usage", directory = "/workspace/app")
            assertNull(backend.contextWindowUsage("ses_usage"))
            sendAndAwaitIdle(backend, "ses_usage", PromptRequest(text = "hi"))

            assertEquals(ContextWindowUsage(used = 41_000L, size = 200_000L), backend.contextWindowUsage("ses_usage"))
        }

    @Test
    fun `summarizeSession returns only after the compaction turn ends`() =
        runBlocking {
            val compactStarted = CountDownLatch(1)
            val release = CountDownLatch(1)
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_compact") }))
                        "session/prompt" -> {
                            compactStarted.countDown()
                            // The compaction turn ends only once the test lets it.
                            assertTrue(release.await(5, TimeUnit.SECONDS))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            backend.createSession(title = "Compact", directory = "/workspace/app")
            val summarize = async(Dispatchers.IO) { backend.summarizeSession("ses_compact", "p", "m") }
            assertTrue(compactStarted.await(5, TimeUnit.SECONDS))
            delay(NO_DIFF_TIMEOUT_MILLIS)
            assertFalse(summarize.isCompleted)

            release.countDown()
            assertTrue(withTimeout(5_000) { summarize.await() })
        }

    @Test
    fun `each assistant turn stores the model it ran on`() =
        runBlocking {
            val backend =
                createBackend { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_models") }))
                        "session/set_config_option" -> send(rpcResult(id, buildJsonObject {}))
                        "session/prompt" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            backend.createSession(title = "Models", directory = "/workspace/app")
            sendAndAwaitIdle(
                backend,
                "ses_models",
                PromptRequest(text = "first", providerId = "anthropic", modelId = "claude-sonnet-4-5"),
            )
            sendAndAwaitIdle(
                backend,
                "ses_models",
                PromptRequest(text = "second", providerId = "openai", modelId = "gpt-5"),
            )

            val assistantModels =
                backend.storedMessages("ses_models")
                    .filter { it.info.role == "assistant" }
                    .map { it.info.model }
            assertEquals(
                listOf(
                    OpenCodeModelReference("anthropic", "claude-sonnet-4-5"),
                    OpenCodeModelReference("openai", "gpt-5"),
                ),
                assistantModels,
            )
        }

    @Test
    fun `an assistant turn without a prompt model uses the session config model`() =
        runBlocking {
            val backend =
                createBackend { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        put("sessionId", "ses_config_model")
                                        putJsonArray("configOptions") {
                                            add(modelConfigOption("anthropic", "claude-sonnet-4-5"))
                                        }
                                    },
                                ),
                            )
                        "session/prompt" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            backend.createSession(title = "Config Model", directory = "/workspace/app")
            sendAndAwaitIdle(backend, "ses_config_model", PromptRequest(text = "hi"))

            val assistant = backend.storedMessages("ses_config_model").single { it.info.role == "assistant" }
            assertEquals(
                OpenCodeModelReference("anthropic", "claude-sonnet-4-5"),
                assistant.info.model,
            )
        }

    @Test
    fun `a model switch survives reopening a session after an app restart`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder()
            val firstHandler: (String, JsonPrimitive?, JsonObject?, (JsonObject) -> Unit) -> Unit =
                { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_models") }))
                        "session/set_config_option" -> send(rpcResult(id, buildJsonObject {}))
                        "session/prompt" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }
            val (firstBackend, firstRuntime) =
                createBackendWithRuntime(runtimeDir = runtimeDir, handler = firstHandler)

            firstBackend.createSession(title = "Models", directory = "/workspace/app")
            sendAndAwaitIdle(
                firstBackend,
                "ses_models",
                PromptRequest(text = "first", providerId = "anthropic", modelId = "claude-sonnet-4-5"),
            )
            sendAndAwaitIdle(
                firstBackend,
                "ses_models",
                PromptRequest(text = "second", providerId = "openai", modelId = "gpt-5"),
            )
            firstRuntime.stop()

            val (reopened, _) =
                createBackendWithRuntime(runtimeDir = runtimeDir) { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_models", "/workspace/app", "Models"))
                                        }
                                    },
                                ),
                            )
                        "session/load" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "user_message_chunk", "first"))
                            send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                            send(sessionUpdateText(sid, "user_message_chunk", "second"))
                            send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("configOptions") {
                                            add(modelConfigOption("openai", "gpt-5"))
                                        }
                                    },
                                ),
                            )
                        }
                    }
                }

            val messages = reopened.listMessages("ses_models")
            assertEquals(
                listOf(
                    OpenCodeModelReference("anthropic", "claude-sonnet-4-5"),
                    OpenCodeModelReference("openai", "gpt-5"),
                ),
                messages.filter { it.info.role == "assistant" }.map { it.info.model },
            )
            assertEquals(messages, reopened.storedMessages("ses_models"))
        }

    @Test
    fun `a failed turn in the cache does not shift models on replay`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder()
            var prompts = 0
            val firstHandler: (String, JsonPrimitive?, JsonObject?, (JsonObject) -> Unit) -> Unit =
                { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_retry") }))
                        "session/set_config_option" -> send(rpcResult(id, buildJsonObject {}))
                        "session/prompt" ->
                            if (prompts++ == 0) {
                                send(rpcError(id, -32603, "provider failed"))
                            } else {
                                val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                                send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                                send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                    }
                }
            val (firstBackend, firstRuntime) =
                createBackendWithRuntime(runtimeDir = runtimeDir, handler = firstHandler)

            firstBackend.createSession(title = "Retry", directory = "/workspace/app")
            sendAndAwaitIdle(
                firstBackend,
                "ses_retry",
                PromptRequest(text = "retry me", providerId = "anthropic", modelId = "claude-sonnet-4-5"),
            )
            sendAndAwaitIdle(
                firstBackend,
                "ses_retry",
                PromptRequest(text = "retry me", providerId = "openai", modelId = "gpt-5"),
            )
            firstRuntime.stop()

            val (reopened, _) =
                createBackendWithRuntime(runtimeDir = runtimeDir) { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_retry", "/workspace/app", "Retry"))
                                        }
                                    },
                                ),
                            )
                        "session/load" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "user_message_chunk", "retry me"))
                            send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("configOptions") {
                                            add(modelConfigOption("openai", "gpt-5"))
                                        }
                                    },
                                ),
                            )
                        }
                    }
                }

            val messages = reopened.listMessages("ses_retry")
            assertEquals(
                listOf(OpenCodeModelReference("openai", "gpt-5")),
                messages.filter { it.info.role == "assistant" }.map { it.info.model },
            )
            assertEquals(messages, reopened.storedMessages("ses_retry"))
        }

    @Test
    fun `reopening history keeps a shell call named bash with its command as the title`() =
        runBlocking {
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_hist") }))
                        "session/load" -> {
                            send(
                                buildJsonObject {
                                    put("jsonrpc", "2.0")
                                    put("method", "session/update")
                                    putJsonObject("params") {
                                        put("sessionId", "ses_hist")
                                        putJsonObject("update") {
                                            put("sessionUpdate", "tool_call")
                                            put("toolCallId", "t1")
                                            put("title", "ls -la | head -2")
                                            put("kind", "execute")
                                            put("status", "completed")
                                        }
                                    }
                                },
                            )
                            send(rpcResult(id, buildJsonObject {}))
                        }
                    }
                }
            backend.createSession(title = "History", directory = "/workspace/app")
            val part = backend.listMessages("ses_hist").single().parts.single()
            assertEquals("bash", part.tool)
            assertEquals("ls -la | head -2", part.state?.get("title")?.jsonPrimitive?.content)
        }

    @Test
    fun `reopening history preserves shell kind delivered on tool_call_update`() =
        runBlocking {
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_hist_upd") }))
                        "session/load" -> {
                            send(
                                buildJsonObject {
                                    put("jsonrpc", "2.0")
                                    put("method", "session/update")
                                    putJsonObject("params") {
                                        put("sessionId", "ses_hist_upd")
                                        putJsonObject("update") {
                                            put("sessionUpdate", "tool_call")
                                            put("toolCallId", "t1")
                                            put("title", "git status")
                                            put("status", "in_progress")
                                        }
                                    }
                                },
                            )
                            send(
                                buildJsonObject {
                                    put("jsonrpc", "2.0")
                                    put("method", "session/update")
                                    putJsonObject("params") {
                                        put("sessionId", "ses_hist_upd")
                                        putJsonObject("update") {
                                            put("sessionUpdate", "tool_call_update")
                                            put("toolCallId", "t1")
                                            put("kind", "execute")
                                            put("status", "completed")
                                        }
                                    }
                                },
                            )
                            send(rpcResult(id, buildJsonObject {}))
                        }
                    }
                }
            backend.createSession(title = "History Update", directory = "/workspace/app")
            val part = backend.listMessages("ses_hist_upd").single().parts.single()
            assertEquals("bash", part.tool)
            assertEquals("git status", part.state?.get("title")?.jsonPrimitive?.content)
        }

    @Test
    fun `reopening history does not revive interrupted tools or change completed ones`() =
        runBlocking {
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_hist") }))
                        "session/load" -> {
                            for (status in listOf("completed", "in_progress", "pending")) {
                                send(
                                    buildJsonObject {
                                        put("jsonrpc", "2.0")
                                        put("method", "session/update")
                                        putJsonObject("params") {
                                            put("sessionId", "ses_hist")
                                            putJsonObject("update") {
                                                put("sessionUpdate", "tool_call")
                                                put("toolCallId", status)
                                                put("title", "Check")
                                                put("status", status)
                                            }
                                        }
                                    },
                                )
                            }
                            send(rpcResult(id, buildJsonObject {}))
                        }
                    }
                }
            backend.createSession(title = "History", directory = "/workspace/app")
            val messages = backend.listMessages("ses_hist")
            assertEquals(
                listOf("completed", "error", "error"),
                messages.single().parts.map { it.state?.get("status")?.jsonPrimitive?.content },
            )
            assertNull(inspectRun(messages).runningTool)
            assertEquals(messages, backend.storedMessages("ses_hist"))
        }

    @Test
    fun `concurrent history loads for one session replay once and share the transcript`() =
        runBlocking {
            val loadCount = AtomicInteger(0)
            val replayStarted = CountDownLatch(1)
            val releaseReplay = CountDownLatch(1)
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" ->
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))

                        "session/new" ->
                            send(rpcResult(id, buildJsonObject { put("sessionId", "ses_hist") }))

                        "session/load" -> {
                            loadCount.incrementAndGet()
                            send(sessionUpdateText("ses_hist", "user_message_chunk", "hello"))
                            replayStarted.countDown()
                            assertTrue(releaseReplay.await(5, TimeUnit.SECONDS))
                            send(sessionUpdateText("ses_hist", "agent_message_chunk", "world"))
                            send(rpcResult(id, buildJsonObject {}))
                        }
                    }
                }

            backend.createSession(title = "History", directory = "/workspace/app")
            val first = async(Dispatchers.IO) { backend.listMessages("ses_hist") }
            assertTrue(replayStarted.await(5, TimeUnit.SECONDS))
            val second = async(Dispatchers.IO) { backend.listMessages("ses_hist") }
            delay(200)
            releaseReplay.countDown()

            val firstMessages = withTimeout(5_000) { first.await() }
            val secondMessages = withTimeout(5_000) { second.await() }

            assertEquals(1, loadCount.get())
            assertEquals(firstMessages, secondMessages)
            assertEquals(
                listOf("hello", "world"),
                firstMessages.flatMap { message -> message.parts.mapNotNull { it.text } },
            )
            val storedTexts =
                backend.storedMessages("ses_hist").flatMap { message -> message.parts.mapNotNull { it.text } }
            assertEquals(1, storedTexts.count { it == "hello" })
            assertEquals(1, storedTexts.count { it == "world" })
        }

    @Test
    fun `a history load the chat gives up on still finishes without leaking into the live chat`() =
        runBlocking {
            val loadCount = AtomicInteger(0)
            val replayStarted = CountDownLatch(1)
            val releaseReplay = CountDownLatch(1)
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" ->
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))

                        "session/new" ->
                            send(rpcResult(id, buildJsonObject { put("sessionId", "ses_hist") }))

                        "session/load" -> {
                            loadCount.incrementAndGet()
                            send(sessionUpdateText("ses_hist", "user_message_chunk", "hello"))
                            replayStarted.countDown()
                            assertTrue(releaseReplay.await(5, TimeUnit.SECONDS))
                            send(sessionUpdateText("ses_hist", "agent_message_chunk", "world"))
                            send(rpcResult(id, buildJsonObject {}))
                        }
                    }
                }
            val events = CopyOnWriteArrayList<OpenCodeEvent>()
            val collector =
                launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    backend.events().collect { events += it }
                }
            try {
                backend.createSession(title = "History", directory = "/workspace/app")
                val gaveUp = async(Dispatchers.IO) { backend.listMessages("ses_hist") }
                assertTrue(replayStarted.await(5, TimeUnit.SECONDS))
                gaveUp.cancelAndJoin()
                releaseReplay.countDown()

                withTimeout(5_000) {
                    while (backend.storedMessages("ses_hist").size < 2) {
                        delay(20)
                    }
                }
                assertEquals(
                    listOf("hello", "world"),
                    backend.listMessages("ses_hist").flatMap { message -> message.parts.mapNotNull { it.text } },
                )
                assertEquals(1, loadCount.get())
                assertTrue(events.none { it is OpenCodeEvent.MessagePartUpdated })
            } finally {
                releaseReplay.countDown()
                collector.cancel()
            }
        }

    @Test
    fun `a prompt waits for a running history replay and stopping the chat drops it`() =
        runBlocking {
            val replayStarted = CountDownLatch(1)
            val releaseReplay = CountDownLatch(1)
            val prompts = AtomicInteger(0)
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" ->
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))

                        "session/new" ->
                            send(rpcResult(id, buildJsonObject { put("sessionId", "ses_hist") }))

                        "session/load" -> {
                            send(sessionUpdateText("ses_hist", "user_message_chunk", "hello"))
                            replayStarted.countDown()
                            assertTrue(releaseReplay.await(5, TimeUnit.SECONDS))
                            send(sessionUpdateText("ses_hist", "agent_message_chunk", "world"))
                            send(rpcResult(id, buildJsonObject {}))
                        }

                        "session/prompt" -> {
                            prompts.incrementAndGet()
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }
            try {
                backend.createSession(title = "History", directory = "/workspace/app")
                val load = async(Dispatchers.IO) { backend.listMessages("ses_hist") }
                assertTrue(replayStarted.await(5, TimeUnit.SECONDS))
                val sent = async(Dispatchers.IO) { runCatching { backend.sendMessage("ses_hist", PromptRequest(text = "next")) } }
                delay(200)
                assertFalse(sent.isCompleted)

                assertTrue(backend.abortSession("ses_hist"))
                assertTrue(withTimeout(5_000) { sent.await() }.exceptionOrNull() is CancellationException)
                releaseReplay.countDown()
                assertEquals(
                    listOf("hello", "world"),
                    withTimeout(5_000) { load.await() }.flatMap { message -> message.parts.mapNotNull { it.text } },
                )
                delay(200)
                assertEquals(0, prompts.get())
            } finally {
                releaseReplay.countDown()
            }
        }

    @Test
    fun `a failed history replay shows the chat's saved messages`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder()
            val (firstBackend, firstRuntime) =
                createBackendWithRuntime(runtimeDir = runtimeDir) { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_saved") }))
                        "session/set_config_option" -> send(rpcResult(id, buildJsonObject {}))
                        "session/prompt" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }
            firstBackend.createSession(title = "Saved", directory = "/workspace/app")
            sendAndAwaitIdle(firstBackend, "ses_saved", PromptRequest(text = "keep me"))
            val saved = firstBackend.storedMessages("ses_saved")
            firstRuntime.stop()

            val (reopened, _) =
                createBackendWithRuntime(runtimeDir = runtimeDir) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_saved", "/workspace/app", "Saved"))
                                        }
                                    },
                                ),
                            )
                        "session/load" -> send(rpcError(id, -32603, "session/load failed"))
                    }
                }

            val messages = reopened.listMessages("ses_saved")
            assertEquals(
                listOf("keep me", "reply"),
                messages.flatMap { message -> message.parts.mapNotNull { it.text } },
            )
            assertEquals(saved, reopened.storedMessages("ses_saved"))
        }

    @Test
    fun `history loads for different sessions do not block each other`() =
        runBlocking {
            val slowLoadStarted = CountDownLatch(1)
            val releaseSlowLoad = CountDownLatch(1)
            val sessionNumber = AtomicInteger(0)
            val replayExecutor = Executors.newSingleThreadExecutor()
            try {
                val backend =
                    createBackend { method, id, params, send ->
                        when (method) {
                            "initialize" ->
                                send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))

                            "session/new" -> {
                                val sessionId =
                                    if (sessionNumber.incrementAndGet() == 1) "ses_slow" else "ses_fast"
                                send(rpcResult(id, buildJsonObject { put("sessionId", sessionId) }))
                            }

                            "session/load" ->
                                if ((params?.get("sessionId") as? JsonPrimitive)?.contentOrNull == "ses_slow") {
                                    replayExecutor.execute {
                                        slowLoadStarted.countDown()
                                        releaseSlowLoad.await(5, TimeUnit.SECONDS)
                                        send(sessionUpdateText("ses_slow", "user_message_chunk", "slow"))
                                        send(rpcResult(id, buildJsonObject {}))
                                    }
                                } else {
                                    send(sessionUpdateText("ses_fast", "user_message_chunk", "fast"))
                                    send(rpcResult(id, buildJsonObject {}))
                                }
                        }
                    }

                backend.createSession(title = "Slow", directory = "/workspace/app")
                backend.createSession(title = "Fast", directory = "/workspace/app")
                val slow = async(Dispatchers.IO) { backend.listMessages("ses_slow") }
                assertTrue(slowLoadStarted.await(5, TimeUnit.SECONDS))

                val fastMessages = withTimeout(2_000) { backend.listMessages("ses_fast") }
                assertEquals(
                    listOf("fast"),
                    fastMessages.flatMap { message -> message.parts.mapNotNull { it.text } },
                )

                releaseSlowLoad.countDown()
                assertEquals(
                    listOf("slow"),
                    withTimeout(5_000) { slow.await() }.flatMap { message -> message.parts.mapNotNull { it.text } },
                )
            } finally {
                releaseSlowLoad.countDown()
                replayExecutor.shutdownNow()
            }
        }

    @Test
    fun `beforeLaunch runs before each ACP launch and is skipped when the process is reused`() =
        runBlocking {
            val lifecycle = CopyOnWriteArrayList<String>()
            val spawnCount = AtomicInteger(0)
            val closeStdoutRef = AtomicReference<(() -> Unit)?>(null)
            val (backend, runtime) =
                createBackendWithRuntime(
                    beforeLaunch = { lifecycle += "beforeLaunch" },
                    onSpawn = { closeStdout ->
                        spawnCount.incrementAndGet()
                        lifecycle += "spawn"
                        closeStdoutRef.set(closeStdout)
                    },
                ) { method, id, _, send ->
                    when (method) {
                        "initialize" ->
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))

                        "session/list" ->
                            send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                    }
                }

            backend.listSessions()
            assertEquals(listOf("beforeLaunch", "spawn"), lifecycle)
            assertEquals(1, spawnCount.get())

            backend.listSessions()
            assertEquals(listOf("beforeLaunch", "spawn"), lifecycle)
            assertEquals(1, spawnCount.get())

            closeStdoutRef.get()?.invoke()
            withTimeout(5_000) {
                while (runtime.isProcessRunning()) {
                    delay(10)
                }
            }
            backend.listSessions()

            assertEquals(listOf("beforeLaunch", "spawn", "beforeLaunch", "spawn"), lifecycle)
            assertEquals(2, spawnCount.get())
        }

    @Test
    fun `throwing beforeLaunch does not prevent the ACP launch`() =
        runBlocking {
            val spawnCount = AtomicInteger(0)
            val (backend, _) =
                createBackendWithRuntime(
                    beforeLaunch = { error("recovery failed") },
                    onSpawn = { spawnCount.incrementAndGet() },
                ) { method, id, _, send ->
                    when (method) {
                        "initialize" ->
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))

                        "session/list" ->
                            send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                    }
                }

            assertTrue(withTimeout(5_000) { backend.listSessions() }.isEmpty())
            assertEquals(1, spawnCount.get())
        }

    @Test
    fun `prompt streams text and handles permission and elicitation requests over ACP stdio`() =
        runBlocking {
            val recordedResponses = CopyOnWriteArrayList<JsonObject>()
            val permissionResponseReceived = CompletableDeferred<JsonObject>()
            val pendingPromptId = AtomicReference<JsonPrimitive?>()
            val sendFrame = AtomicReference<(JsonObject) -> Unit>()
            val backend =
                createBackend(
                    onClientResponse = { frame ->
                        recordedResponses += frame
                        if (frame["id"]?.jsonPrimitive?.content == "perm-1") {
                            permissionResponseReceived.complete(frame)
                            sendFrame.get()?.let { send ->
                                send(sessionUpdateText("ses_live", "agent_message_chunk", "Hello over ACP"))
                                send(rpcResult(pendingPromptId.get(), buildJsonObject { put("stopReason", "end_turn") }))
                            }
                        }
                    },
                ) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_live") }))
                        "session/prompt" -> {
                            pendingPromptId.set(id)
                            sendFrame.set(send)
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
                        }
                    }
                }

            val session = backend.createSession(title = "ACP Chat", directory = "/workspace/app")
            assertEquals("ses_live", session.id)

            val permissionDeferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.PermissionAsked } as OpenCodeEvent.PermissionAsked
                    }
                }
            val idleDeferred =
                async(start = CoroutineStart.UNDISPATCHED) {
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
            withTimeout(5_000) { permissionResponseReceived.await() }
            idleDeferred.await()

            val stored = backend.storedMessages("ses_live")
            assertTrue(stored.any { msg -> msg.parts.any { it.text?.contains("Hello over ACP") == true } })
            assertTrue(recordedResponses.any { it["id"]?.jsonPrimitive?.content == "perm-1" })
            assertFalse(backend.health().version.isNullOrBlank())
        }

    @Test
    fun `forkSession directory mismatch retry updates returned directory and sessionDirectories`() =
        runBlocking {
            val forkCwds = CopyOnWriteArrayList<Pair<String, String>>()
            val backend =
                createBackend { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" -> send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                        "session/fork" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            val cwd = params?.get("cwd")?.jsonPrimitive?.content.orEmpty()
                            forkCwds += sid to cwd
                            if (sid == "ses_orig" && cwd != "/workspace/real-repo") {
                                send(
                                    buildJsonObject {
                                        put("jsonrpc", "2.0")
                                        if (id != null) put("id", id)
                                        putJsonObject("error") {
                                            put("code", -32000)
                                            put("message", "Directory mismatch")
                                            putJsonObject("data") {
                                                put("directory", "/workspace/real-repo")
                                            }
                                        }
                                    },
                                )
                            } else {
                                val nextId = if (sid == "ses_orig") "ses_forked" else "ses_forked_2"
                                send(rpcResult(id, buildJsonObject { put("sessionId", nextId) }))
                            }
                        }
                    }
                }

            val forked = backend.forkSession("ses_orig")
            assertEquals("ses_forked", forked.id)
            assertEquals("/workspace/real-repo", forked.directory)

            val secondFork = backend.forkSession("ses_forked")
            assertEquals("ses_forked_2", secondFork.id)
            assertEquals("/workspace/real-repo", secondFork.directory)
            assertEquals("ses_forked" to "/workspace/real-repo", forkCwds.last())
        }

    @Test
    fun `abortSession and cancelled stopReason emit MessageAbortedError and clear needsForeground`() =
        runBlocking {
            val pendingPromptId = AtomicReference<JsonPrimitive?>(null)
            val promptStarted = CountDownLatch(1)
            val (backend, runtime) =
                createBackendWithRuntime { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_abort") }))
                        "session/prompt" -> {
                            pendingPromptId.set(id)
                            send(elicitationRequest("q", "ses_abort", "target", "Target"))
                            send(
                                buildJsonObject {
                                    put("jsonrpc", "2.0")
                                    put("id", "p")
                                    put("method", "session/request_permission")
                                    putJsonObject("params") { put("sessionId", "ses_abort") }
                                },
                            )
                            promptStarted.countDown()
                        }
                        "session/cancel" -> {
                            pendingPromptId.getAndSet(null)?.let { promptId ->
                                send(rpcResult(promptId, buildJsonObject { put("stopReason", "cancelled") }))
                            }
                        }
                    }
                }

            backend.createSession(title = "Abort Test", directory = "/workspace/app")

            val permission =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.PermissionAsked } as OpenCodeEvent.PermissionAsked
                    }
                }
            val expired =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.PermissionReplied } as OpenCodeEvent.PermissionReplied
                    }
                }
            val abortedDeferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first {
                            it is OpenCodeEvent.SessionError &&
                                it.sessionId == "ses_abort" &&
                                it.name == "MessageAbortedError"
                        } as OpenCodeEvent.SessionError
                    }
                }
            val idleDeferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_abort" }
                    }
                }

            backend.sendMessage("ses_abort", PromptRequest(text = "long task"))
            assertTrue(promptStarted.await(5, TimeUnit.SECONDS))
            assertTrue(runtime.needsForeground.value)

            val pending = permission.await().request
            assertEquals(1, backend.pendingQuestions(directory = null).size)
            assertTrue(backend.abortSession("ses_abort"))
            assertEquals(pending.id, expired.await().requestId)
            assertTrue(backend.pendingQuestions(directory = null).isEmpty())
            assertFalse(backend.respondToPermission("ses_abort", pending.id, PermissionResponse.ONCE, remember = false))

            val aborted = abortedDeferred.await()
            assertEquals("MessageAbortedError", aborted.name)
            idleDeferred.await()

            withTimeout(5_000) {
                while (runtime.needsForeground.value) {
                    delay(10)
                }
            }
            assertFalse(runtime.needsForeground.value)
        }

    @Test
    fun `elicitation round trip answers and rejects questions over ACP`() =
        runBlocking {
            val recordedResponses = CopyOnWriteArrayList<JsonObject>()
            val pendingPromptId = AtomicReference<JsonPrimitive?>(null)
            val sendRef = AtomicReference<((JsonObject) -> Unit)?>(null)
            val remaining = AtomicInteger(2)
            val backend =
                createBackend(
                    onClientResponse = { frame ->
                        recordedResponses += frame
                        if (remaining.decrementAndGet() == 0) {
                            val promptId = pendingPromptId.getAndSet(null)
                            if (promptId != null) {
                                sendRef.get()?.invoke(rpcResult(promptId, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                        }
                    },
                ) { method, id, _, send ->
                    sendRef.set(send)
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_elicit") }))
                        "session/prompt" -> {
                            pendingPromptId.set(id)
                            send(elicitationRequest("elicit-1", "ses_elicit", "target", "Target"))
                            send(elicitationRequest("elicit-2", "ses_elicit", "confirm", "Confirm"))
                        }
                    }
                }

            backend.createSession(title = "Elicit", directory = "/workspace/app")
            val idleDeferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_elicit" }
                    }
                }

            backend.sendMessage("ses_elicit", PromptRequest(text = "ask me"))

            val pending =
                withTimeout(5_000) {
                    while (backend.pendingQuestions(directory = null).size < 2) {
                        delay(10)
                    }
                    backend.pendingQuestions(directory = null)
                }
            val firstQuestion = pending.first { it.questions.firstOrNull()?.question == "Target" }
            val secondQuestion = pending.first { it.questions.firstOrNull()?.question == "Confirm" }

            assertTrue(backend.answerQuestion(firstQuestion.id, listOf(listOf("staging")), directory = null))
            assertTrue(backend.rejectQuestion(secondQuestion.id, directory = null))
            idleDeferred.await()

            val acceptResp = recordedResponses.first { it["id"]?.jsonPrimitive?.content == "elicit-1" }
            val acceptResult = acceptResp["result"]?.jsonObject
            assertEquals("accept", acceptResult?.get("action")?.jsonPrimitive?.content)
            assertEquals("staging", acceptResult?.get("content")?.jsonObject?.get("target")?.jsonPrimitive?.content)

            val rejectResp = recordedResponses.first { it["id"]?.jsonPrimitive?.content == "elicit-2" }
            val rejectAction = rejectResp["result"]?.jsonObject?.get("action")?.jsonPrimitive?.content
            assertTrue(rejectAction == "decline" || rejectAction == "cancel")
        }

    @Test
    fun `process stdout EOF triggers handleProcessEnded cleanly and respawns lazily on next call`() =
        runBlocking {
            val spawnCount = AtomicInteger(0)
            val closeStdoutRef = AtomicReference<(() -> Unit)?>(null)
            val (backend, runtime) =
                createBackendWithRuntime(
                    onSpawn = { closeStdout ->
                        spawnCount.incrementAndGet()
                        closeStdoutRef.set(closeStdout)
                    },
                ) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_spawn_${spawnCount.get()}", "/workspace/app", "Live"))
                                        }
                                    },
                                ),
                            )
                    }
                }

            val firstList = backend.listSessions()
            assertEquals(listOf("ses_spawn_1"), firstList.map { it.id })
            assertEquals(1, spawnCount.get())

            // Simulate sudden stdout EOF without explicit stop().
            closeStdoutRef.get()?.invoke()

            withTimeout(5_000) {
                while (runtime.isProcessRunning()) {
                    delay(10)
                }
            }

            // Next call lazily spawns a fresh ACP process.
            val secondList = backend.listSessions()
            assertEquals(listOf("ses_spawn_2"), secondList.map { it.id })
            assertEquals(2, spawnCount.get())
            assertEquals(1, runtime.metrics()?.restartCount)
            // The runtime screen shows how the first child ended.
            assertEquals(0, runtime.metrics()?.lastExitCode)
        }

    @Test
    fun `each ACP launch starts a run log and an EOF records how the child ended`() =
        runBlocking {
            val spawnCount = AtomicInteger(0)
            val closeStdoutRef = AtomicReference<(() -> Unit)?>(null)
            val log = RuntimeSessionLog(temporaryFolder.newFolder())
            val (backend, runtime) =
                createBackendWithRuntime(
                    sessionLog = log,
                    onSpawn = { closeStdout ->
                        spawnCount.incrementAndGet()
                        closeStdoutRef.set(closeStdout)
                    },
                ) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" -> send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                    }
                }

            backend.listSessions()
            closeStdoutRef.get()?.invoke()
            withTimeout(5_000) {
                while (runtime.isProcessRunning()) {
                    delay(10)
                }
            }
            backend.listSessions()

            val previous = log.previousFile.readText()
            assertTrue(previous, previous.contains(RuntimeSessionLog.RUN_STARTED))
            assertTrue(previous, previous.contains("AndCode test"))
            assertTrue(previous, previous.contains("process ended, exit code 0"))
            val current = log.currentFile.readText()
            assertTrue(current, current.contains(RuntimeSessionLog.RUN_STARTED))
            assertFalse(current, current.contains("process ended"))
            assertEquals(2, spawnCount.get())
        }

    @Test
    fun `run log records retry attempt 1 again on a later turn after the session goes idle`() =
        runBlocking {
            val log = RuntimeSessionLog(temporaryFolder.newFolder())
            val promptCount = AtomicInteger(0)
            val (backend, _) =
                createBackendWithRuntime(sessionLog = log) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_retry_log") }))
                        "session/prompt" -> {
                            val turn = promptCount.incrementAndGet()
                            // Emit attempt 1 twice to verify intra-turn dedupe still works.
                            repeat(2) {
                                send(
                                    buildJsonObject {
                                        put("jsonrpc", "2.0")
                                        put("method", "session/update")
                                        putJsonObject("params") {
                                            put("sessionId", "ses_retry_log")
                                            putJsonObject("update") {
                                                put("sessionUpdate", "session_info_update")
                                                putJsonObject("_meta") {
                                                    putJsonObject("opencode/retry") {
                                                        put("attempt", 1)
                                                        putJsonObject("error") {
                                                            put("message", "rate limit turn $turn")
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    },
                                )
                            }
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            backend.createSession(title = "Retry log", directory = "/workspace/app")
            val firstIdle =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_retry_log" }
                    }
                }
            backend.sendMessage("ses_retry_log", PromptRequest(text = "first"))
            firstIdle.await()

            val secondIdle =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_retry_log" }
                    }
                }
            backend.sendMessage("ses_retry_log", PromptRequest(text = "second"))
            secondIdle.await()

            val text = log.currentFile.readText()
            val retryLines = text.lines().filter { "retry, attempt 1" in it }
            assertEquals(text, 2, retryLines.size)
            assertTrue(text, retryLines[0].contains("rate limit turn 1"))
            assertTrue(text, retryLines[1].contains("rate limit turn 2"))
        }

    @Test
    fun `listProviders lists every CLI model before any session exists and keeps them when the CLI fails`() =
        runBlocking {
            // A new chat has no ACP session, so the picker depends on `opencode models --verbose`
            // alone; its output runs well past the command runner's default 4,000-character cap.
            val verbose =
                buildString {
                    repeat(300) { index ->
                        appendLine("anthropic/model-$index")
                        appendLine("{")
                        appendLine("  \"id\": \"model-$index\",")
                        appendLine("  \"providerID\": \"anthropic\",")
                        appendLine("  \"name\": \"Model $index\",")
                        appendLine("  \"api\": { \"url\": \"https://api.anthropic.com/v1\", \"npm\": \"@ai-sdk/anthropic\" },")
                        appendLine("  \"limit\": { \"context\": 200000, \"output\": 16384 }")
                        appendLine("}")
                    }
                }
            assertTrue(verbose.length in 4_001 until LocalOpenCodeAcpRuntime.CLI_OUTPUT_LIMIT_CHARS)
            val calls = AtomicInteger()
            val runtime =
                LocalOpenCodeAcpRuntime(
                    runtimeDirectory = temporaryFolder.newFolder("models-before-session"),
                    installedRuntimeProvider = { null },
                    processStarter = { error("listing models must not launch ACP") },
                    commandRunner = { command, _, _ ->
                        if (command.contains("models --verbose") && calls.getAndIncrement() == 0) {
                            LocalRuntimeCommandResult(exitCode = 0, output = verbose)
                        } else {
                            LocalRuntimeCommandResult(exitCode = 124, output = "timed out")
                        }
                    },
                )

            val first = runtime.listProviders().all.single { it.id == "anthropic" }
            assertEquals(300, first.models.size)
            assertEquals("Model 0", first.models["model-0"]?.name)

            val second = runtime.listProviders().all.single { it.id == "anthropic" }
            assertEquals(300, second.models.size)
        }

    @Test
    fun `on OpenCode 1 listProviders adds the providers that are not connected yet, fetched once`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val runtimeDir = temporaryFolder.newFolder("v1-directory")
                val installed = createFakeInstalledRuntime(runtimeDir)
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = runtimeDir,
                        installedRuntimeProvider = { installed },
                        ephemeralHttp = mockBridge(server),
                        processStarter = { error("listing models must not launch ACP") },
                        // 1.x lists only providers that already have a key, here none but its own.
                        commandRunner = { _, _, _ ->
                            LocalRuntimeCommandResult(
                                exitCode = 0,
                                output =
                                    buildString {
                                        appendLine("opencode/big-pickle")
                                        appendLine("{")
                                        appendLine("  \"id\": \"big-pickle\",")
                                        appendLine("  \"providerID\": \"opencode\",")
                                        appendLine("  \"name\": \"Big Pickle\"")
                                        appendLine("}")
                                    },
                            )
                        },
                    )
                server.enqueue(
                    MockResponse().setBody(
                        """{"all":[""" +
                            """{"id":"opencode","name":"OpenCode","models":{}},""" +
                            """{"id":"openrouter","name":"OpenRouter","models":""" +
                            """{"some/model":{"id":"some/model","providerID":"openrouter","name":"Some model"}}}],""" +
                            """"default":{},"connected":["openrouter"]}""",
                    ),
                )

                val catalog = runtime.listProviders()

                assertEquals("/provider", server.takeRequest().path)
                assertEquals(setOf("opencode", "openrouter"), catalog.all.map { it.id }.toSet())
                assertEquals("OpenRouter", catalog.all.single { it.id == "openrouter" }.name)
                // Connected comes from the stored keys on 1.x, not from the remembered directory.
                assertFalse("openrouter" in catalog.connected)

                assertEquals(setOf("opencode", "openrouter"), runtime.listProviders().all.map { it.id }.toSet())
                assertEquals(1, server.requestCount)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `on OpenCode 2 listProviders reads the server's catalog, unconnected providers included`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val runtimeDir = temporaryFolder.newFolder("v2-catalog")
                val installed = createFakeInstalledRuntime(runtimeDir, openCodeVersion = "2.5.1")
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = runtimeDir,
                        installedRuntimeProvider = { installed },
                        ephemeralHttp = mockBridge(server),
                        processStarter = { error("listing models must not launch ACP") },
                        commandRunner = { command, _, _ -> error("2.x has no models --verbose: $command") },
                        providerCatalogReadyTimeoutMillis = 0L,
                    )
                server.enqueue(
                    MockResponse().setBody(
                        """{"all":[""" +
                            """{"id":"anthropic","name":"Anthropic","models":""" +
                            """{"claude":{"id":"claude","providerID":"anthropic","name":"Claude"}}},""" +
                            """{"id":"openai","name":"OpenAI","models":{}}],""" +
                            """"default":{"anthropic":"claude"},"connected":["anthropic"]}""",
                    ),
                )

                val catalog = runtime.listProviders()

                assertEquals("/provider", server.takeRequest().path)
                assertEquals(setOf("anthropic", "openai"), catalog.all.map { it.id }.toSet())
                assertEquals("OpenAI", catalog.all.single { it.id == "openai" }.name)
                assertEquals("Claude", catalog.all.single { it.id == "anthropic" }.models["claude"]?.name)
                assertTrue("anthropic" in catalog.connected)
                assertFalse("openai" in catalog.connected)
                assertEquals(mapOf("anthropic" to "claude"), catalog.default)

                // A server that cannot start keeps the last catalog on screen.
                server.enqueue(MockResponse().setResponseCode(500))
                assertEquals(setOf("anthropic", "openai"), runtime.listProviders().all.map { it.id }.toSet())
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `on OpenCode 2 listProviders waits for the server catalog to include a connected model`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val runtimeDir = temporaryFolder.newFolder("v2-catalog-startup")
                val installed = createFakeInstalledRuntime(runtimeDir, openCodeVersion = "2.5.1")
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = runtimeDir,
                        installedRuntimeProvider = { installed },
                        ephemeralHttp = mockBridge(server),
                        processStarter = { error("listing models must not launch ACP") },
                        commandRunner = { command, _, _ -> error("2.x has no models --verbose: $command") },
                    )
                // A freshly started 2.5.1 server answers health before its provider/model
                // catalogues are ready. Its first request sees only empty data, and the second
                // already has provider models but no connected provider yet. Neither is usable.
                val empty = """{"all":[],"default":{},"connected":[]}"""
                val notConnected =
                    """{"all":[{"id":"anthropic","name":"Anthropic","models":""" +
                        """{"claude":{"id":"claude","providerID":"anthropic","name":"Claude"}}}],""" +
                        """"default":{},"connected":[]}"""
                server.enqueue(MockResponse().setBody(empty))
                server.enqueue(MockResponse().setBody(notConnected))
                server.enqueue(
                    MockResponse().setBody(
                        """{"all":[{"id":"anthropic","name":"Anthropic","models":""" +
                            """{"claude":{"id":"claude","providerID":"anthropic","name":"Claude"}}}],""" +
                            """"default":{"anthropic":"claude"},"connected":["anthropic"]}""",
                    ),
                )

                val catalog = runtime.listProviders()

                assertEquals(3, server.requestCount)
                assertTrue("anthropic" in catalog.connected)
                assertEquals("Claude", catalog.all.single { it.id == "anthropic" }.models["claude"]?.name)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `on OpenCode 2 listProviders keeps the last good catalog when a later one is still empty`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val runtimeDir = temporaryFolder.newFolder("v2-catalog-fallback")
                val installed = createFakeInstalledRuntime(runtimeDir, openCodeVersion = "2.5.1")
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = runtimeDir,
                        installedRuntimeProvider = { installed },
                        ephemeralHttp = mockBridge(server),
                        processStarter = { error("listing models must not launch ACP") },
                        commandRunner = { command, _, _ -> error("2.x has no models --verbose: $command") },
                        providerCatalogReadyTimeoutMillis = 0L,
                    )
                val populated =
                    """{"all":[{"id":"anthropic","name":"Anthropic","models":""" +
                        """{"claude":{"id":"claude","providerID":"anthropic","name":"Claude"}}}],""" +
                        """"default":{"anthropic":"claude"},"connected":["anthropic"]}"""
                server.enqueue(MockResponse().setBody(populated))
                assertTrue("anthropic" in runtime.listProviders().connected)

                // A restarting server answers with an empty catalogue; it must not blank the
                // picker that was showing the previous one.
                server.enqueue(MockResponse().setBody("""{"all":[],"default":{},"connected":[]}"""))
                val stillPopulated = runtime.listProviders()
                assertTrue("anthropic" in stillPopulated.connected)
                assertEquals("Claude", stillPopulated.all.single { it.id == "anthropic" }.models["claude"]?.name)

                // A failed fetch keeps the last good catalogue as well.
                server.enqueue(MockResponse().setResponseCode(500))
                assertTrue("anthropic" in runtime.listProviders().connected)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `on OpenCode 2 listProviders does not treat a populated all with no connected model as ready`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val runtimeDir = temporaryFolder.newFolder("v2-catalog-partial")
                val installed = createFakeInstalledRuntime(runtimeDir, openCodeVersion = "2.5.1")
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = runtimeDir,
                        installedRuntimeProvider = { installed },
                        ephemeralHttp = mockBridge(server),
                        processStarter = { error("listing models must not launch ACP") },
                        providerCatalogReadyTimeoutMillis = 0L,
                    )
                val populated =
                    """{"all":[{"id":"anthropic","name":"Anthropic","models":""" +
                        """{"claude":{"id":"claude","providerID":"anthropic","name":"Claude"}}}],""" +
                        """"default":{"anthropic":"claude"},"connected":["anthropic"]}"""
                server.enqueue(MockResponse().setBody(populated))
                assertTrue("anthropic" in runtime.listProviders().connected)

                // Models are listed but nothing is connected yet: not usable, so the previous
                // catalogue stays rather than being replaced by one the picker cannot show.
                val notConnected =
                    """{"all":[{"id":"anthropic","name":"Anthropic","models":""" +
                        """{"claude":{"id":"claude","providerID":"anthropic","name":"Claude"}}}],""" +
                        """"default":{},"connected":[]}"""
                server.enqueue(MockResponse().setBody(notConnected))
                assertTrue("anthropic" in runtime.listProviders().connected)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `on OpenCode 2 listProviders retries a request that fails while the server is still starting`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val runtimeDir = temporaryFolder.newFolder("v2-catalog-transient")
                val installed = createFakeInstalledRuntime(runtimeDir, openCodeVersion = "2.5.1")
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = runtimeDir,
                        installedRuntimeProvider = { installed },
                        ephemeralHttp = mockBridge(server),
                        processStarter = { error("listing models must not launch ACP") },
                    )
                // Cold start: no previous catalogue to fall back on, and the first read fails.
                server.enqueue(MockResponse().setResponseCode(500))
                server.enqueue(
                    MockResponse().setBody(
                        """{"all":[{"id":"anthropic","name":"Anthropic","models":""" +
                            """{"claude":{"id":"claude","providerID":"anthropic","name":"Claude"}}}],""" +
                            """"default":{"anthropic":"claude"},"connected":["anthropic"]}""",
                    ),
                )

                val catalog = runtime.listProviders()

                assertEquals(2, server.requestCount)
                assertTrue("anthropic" in catalog.connected)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `on OpenCode 2 disconnecting the last provider drops it from the catalog instead of keeping the old one`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val runtimeDir = temporaryFolder.newFolder("v2-catalog-disconnect")
                val installed = createFakeInstalledRuntime(runtimeDir, openCodeVersion = "2.5.1")
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = runtimeDir,
                        installedRuntimeProvider = { installed },
                        ephemeralHttp = mockBridge(server),
                        processStarter = { error("listing models must not launch ACP") },
                        commandRunner = { command, _, _ -> error("2.x has no models --verbose: $command") },
                        providerCatalogReadyTimeoutMillis = 0L,
                    )
                val models =
                    """{"all":[{"id":"anthropic","name":"Anthropic","models":""" +
                        """{"claude":{"id":"claude","providerID":"anthropic","name":"Claude"}}}],"""
                server.enqueue(MockResponse().setBody(models + """"default":{"anthropic":"claude"},"connected":["anthropic"]}"""))
                assertTrue("anthropic" in runtime.listProviders().connected)

                server.enqueue(MockResponse().setBody("true"))
                assertTrue(runtime.removeProviderAuth("anthropic"))

                // With nothing connected any more, every catalogue has no connected model; the one
                // remembered from before the disconnect must not stand in for it.
                server.enqueue(MockResponse().setBody(models + """"default":{},"connected":[]}"""))
                val afterDisconnect = runtime.listProviders()
                assertFalse("anthropic" in afterDisconnect.connected)
                assertEquals("Claude", afterDisconnect.all.single { it.id == "anthropic" }.models["claude"]?.name)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `on OpenCode 2 an API key is stored through the server, which no longer reads auth json`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val runtimeDir = temporaryFolder.newFolder("v2-key")
                val installed = createFakeInstalledRuntime(runtimeDir, openCodeVersion = "2.5.1")
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = runtimeDir,
                        installedRuntimeProvider = { installed },
                        ephemeralHttp = mockBridge(server),
                        processStarter = { error("storing a key must not launch ACP") },
                    )

                server.enqueue(MockResponse().setBody("true"))
                assertTrue(runtime.setProviderApiKey("openai", "sk-test"))
                val put = server.takeRequest()
                assertEquals("PUT", put.method)
                assertEquals("/auth/openai", put.path)

                server.enqueue(MockResponse().setBody("true"))
                assertTrue(runtime.removeProviderAuth("openai"))
                val delete = server.takeRequest()
                assertEquals("DELETE", delete.method)
                assertEquals("/auth/openai", delete.path)

                // The server refusing the key is reported, not hidden behind a local write.
                server.enqueue(MockResponse().setResponseCode(500))
                assertFalse(runCatching { runtime.setProviderApiKey("openai", "sk-bad") }.getOrDefault(false))
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `on OpenCode 2 a custom provider key goes into opencode json instead of the integration API`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val runtimeDir = temporaryFolder.newFolder("v2-custom-key")
                val installed = createFakeInstalledRuntime(runtimeDir, openCodeVersion = "2.5.1")
                val keys = mutableMapOf<String, String>()
                val definitions =
                    mutableListOf(CustomProviderDefinition("acme", "Acme", "https://acme.example/v1", listOf("m1")))
                val credentials =
                    LocalProviderCredentialStore(
                        load = { keys.toMap() },
                        save = {
                            keys.clear()
                            keys.putAll(it)
                        },
                    )
                val custom =
                    CustomProviderStore(
                        load = { definitions.toList() },
                        save = {
                            definitions.clear()
                            definitions.addAll(it)
                        },
                        loadApiKeys = { keys.toMap() },
                    )
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = runtimeDir,
                        installedRuntimeProvider = { installed },
                        ephemeralHttp = mockBridge(server),
                        processStarter = { error("storing a key must not launch ACP") },
                        providerCredentials = credentials,
                        customProviders = custom,
                    )
                val configFile = File(installed.rootfs, "root/.config/opencode/opencode.json")

                fun acmeOptions() =
                    Json.parseToJsonElement(configFile.readText()).jsonObject["provider"]!!
                        .jsonObject["acme"]!!.jsonObject["options"]!!.jsonObject

                assertTrue(runtime.setProviderApiKey("acme", "sk-acme"))
                assertEquals("sk-acme", acmeOptions()["apiKey"]!!.jsonPrimitive.content)

                // The config screen never shows the key, and saving what it shows keeps the real one.
                val shown = runtime.config().jsonObject
                val shownOptions = shown["provider"]!!.jsonObject["acme"]!!.jsonObject["options"]!!.jsonObject
                assertEquals(LocalOpenCodeAcpRuntime.REDACTED_API_KEY, shownOptions["apiKey"]!!.jsonPrimitive.content)
                runtime.updateConfig(shown)
                assertEquals("sk-acme", acmeOptions()["apiKey"]!!.jsonPrimitive.content)

                assertTrue(runtime.removeProviderAuth("acme"))
                assertFalse("apiKey" in acmeOptions())
                // OpenCode 2.x has no integration for a provider defined in opencode.json.
                assertEquals(0, server.requestCount)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `parseModelsVerboseOutput parses JSON metadata blocks cleanly`() {
        val sample =
            """
            anthropic/claude-sonnet-4-5
            {
              "id": "claude-sonnet-4-5",
              "providerID": "anthropic",
              "name": "Claude Sonnet 4.5",
              "status": "active",
              "limit": {
                "context": 200000,
                "output": 16384
              },
              "variants": {
                "high": {
                  "thinking": true
                }
              }
            }
            openai/gpt-5
            """.trimIndent()

        val parsed = LocalOpenCodeAcpRuntime.parseModelsVerboseOutput(sample)
        val claude = parsed["anthropic"]?.get("claude-sonnet-4-5")
        assertEquals("Claude Sonnet 4.5", claude?.name)
        assertEquals("active", claude?.status)
        assertEquals(200_000L, claude?.limit?.context)
        assertEquals(16_384L, claude?.limit?.output)
        assertTrue(claude?.variants?.containsKey("high") == true)

        val gpt = parsed["openai"]?.get("gpt-5")
        assertEquals("gpt-5", gpt?.id)
        assertEquals("openai", gpt?.providerId)
    }

    @Test
    fun `renameSession persists custom title across listSessions and runtime restart`() =
        runBlocking {
            val sharedDir = temporaryFolder.newFolder("rename-persist")
            val serverHandler: (String, JsonPrimitive?, JsonObject?, (JsonObject) -> Unit) -> Unit =
                { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_rename", "/workspace/app", "Original Server Title"))
                                        }
                                    },
                                ),
                            )
                    }
                }

            val (firstBackend, _) = createBackendWithRuntime(runtimeDir = sharedDir, handler = serverHandler)
            val renamed = firstBackend.renameSession("ses_rename", "My Custom Title")
            assertEquals("My Custom Title", renamed.title)
            assertEquals("My Custom Title", firstBackend.listSessions().single().title)
            assertEquals("My Custom Title", firstBackend.session("ses_rename").title)
            firstBackend.stopProcess()

            // Fresh runtime pointing at the same runtimeDirectory simulates an app restart.
            val (restartedBackend, _) = createBackendWithRuntime(runtimeDir = sharedDir, handler = serverHandler)
            assertEquals("My Custom Title", restartedBackend.listSessions().single().title)
            assertEquals("My Custom Title", restartedBackend.session("ses_rename").title)
        }

    @Test
    fun `listMessages preserves saved file attachments when session load replays text only`() =
        runBlocking {
            val sharedDir = temporaryFolder.newFolder("attachments-persist")
            val (firstBackend, _) =
                createBackendWithRuntime(runtimeDir = sharedDir) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_att") }))
                        "session/prompt" -> {
                            send(sessionUpdateText("ses_att", "agent_message_chunk", "Looks good"))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            firstBackend.createSession(title = "Attach Test", directory = "/workspace/app")
            val idleDeferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        firstBackend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_att" }
                    }
                }
            firstBackend.sendMessage(
                sessionId = "ses_att",
                request =
                    PromptRequest(
                        text = "Inspect this screenshot",
                        attachments =
                            listOf(
                                PromptAttachment(
                                    filename = "screen.png",
                                    mime = "image/png",
                                    url = "data:image/png;base64,iVBORw0KGgo=",
                                    workspacePath = "/workspace/screen.png",
                                ),
                            ),
                    ),
            )
            idleDeferred.await()
            firstBackend.stopProcess()

            val (restartedBackend, _) =
                createBackendWithRuntime(runtimeDir = sharedDir) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_att", "/workspace/app", "Attach Test"))
                                        }
                                    },
                                ),
                            )
                        "session/load" -> {
                            send(sessionUpdateText("ses_att", "user_message_chunk", "Inspect this screenshot"))
                            send(sessionUpdateText("ses_att", "agent_message_chunk", "Looks good"))
                            send(rpcResult(id, buildJsonObject {}))
                        }
                    }
                }

            val messages = restartedBackend.listMessages("ses_att")
            val fileParts = messages.first { it.info.role == "user" }.parts.filter { it.type == "file" }
            assertEquals(1, fileParts.size)
            assertEquals("screen.png", fileParts.single().filename)
            assertEquals("image/png", fileParts.single().mime)

            val persistedUser = restartedBackend.storedMessages("ses_att").first { it.info.role == "user" }
            assertEquals(1, persistedUser.parts.count { it.type == "file" })
        }

    @Test
    fun `abortSession waits for cancelled turn and replacement prompt reply is preserved`() =
        runBlocking {
            val promptCount = AtomicInteger(0)
            val firstPromptStarted = CountDownLatch(1)
            val pendingFirstId = AtomicReference<JsonPrimitive?>(null)
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_race") }))
                        "session/prompt" -> {
                            if (promptCount.incrementAndGet() == 1) {
                                pendingFirstId.set(id)
                                firstPromptStarted.countDown()
                            } else {
                                send(sessionUpdateText("ses_race", "agent_message_chunk", "Replacement reply"))
                                send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                        }
                        "session/cancel" -> {
                            pendingFirstId.getAndSet(null)?.let { promptId ->
                                Thread.sleep(50)
                                send(rpcResult(promptId, buildJsonObject { put("stopReason", "cancelled") }))
                            }
                        }
                    }
                }

            backend.createSession(title = "Race Test", directory = "/workspace/app")
            backend.sendMessage("ses_race", PromptRequest(text = "first"))
            assertTrue(firstPromptStarted.await(5, TimeUnit.SECONDS))

            assertTrue(backend.abortSession("ses_race"))

            val secondIdle =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_race" }
                    }
                }
            backend.sendMessage("ses_race", PromptRequest(text = "second"))
            secondIdle.await()

            val stored = backend.storedMessages("ses_race")
            assertTrue(
                stored.any { msg ->
                    msg.info.role == "assistant" && msg.parts.any { it.text == "Replacement reply" }
                },
            )
        }

    @Test
    fun `a prompt sent while the agent is still on the last one waits for its answer`() =
        runBlocking {
            val agent = OnePromptAtATimeAgent("ses_busy", cancelAnswerDelayMillis = 300)
            val backend = createBackend(handler = agent::handle)

            backend.createSession(title = "Busy", directory = "/workspace/app")
            backend.sendMessage("ses_busy", PromptRequest(text = "first"))
            assertTrue(agent.firstStarted.await(5, TimeUnit.SECONDS))
            backend.sendMessage("ses_busy", PromptRequest(text = "second"))

            try {
                awaitReply(backend, "ses_busy", "Second reply")
            } finally {
                agent.close()
            }
            assertTrue(agent.cancelled.get())
            assertFalse(agent.rejected.get())
        }

    @Test
    fun `a prompt after a stop that outlasts the abort wait still waits for the agent`() =
        runBlocking {
            // Longer than the 1.5 s that abortSession waits before it gives up on the turn.
            val agent = OnePromptAtATimeAgent("ses_slow", cancelAnswerDelayMillis = 2_500)
            val backend = createBackend(handler = agent::handle)

            backend.createSession(title = "Slow stop", directory = "/workspace/app")
            backend.sendMessage("ses_slow", PromptRequest(text = "first"))
            assertTrue(agent.firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue(backend.abortSession("ses_slow"))
            backend.sendMessage("ses_slow", PromptRequest(text = "second"))

            try {
                awaitReply(backend, "ses_slow", "Second reply")
            } finally {
                agent.close()
            }
            assertFalse(agent.rejected.get())
        }

    /** Like `opencode acp`: one open prompt per session, a second one is refused, and a cancel is answered late. */
    private inner class OnePromptAtATimeAgent(
        private val sessionId: String,
        private val cancelAnswerDelayMillis: Long,
    ) {
        val firstStarted = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val rejected = AtomicBoolean(false)
        private val openPrompt = AtomicReference<JsonPrimitive?>(null)
        private val prompts = AtomicInteger(0)

        // A thread that stays alive: a piped stream treats the pipe as broken once the last thread that wrote to it ends.
        private val late = Executors.newSingleThreadScheduledExecutor()

        fun close() {
            late.shutdownNow()
        }

        fun handle(
            method: String,
            id: JsonPrimitive?,
            @Suppress("UNUSED_PARAMETER", "UnusedParameter") params: JsonObject?,
            send: (JsonObject) -> Unit,
        ) {
            when (method) {
                "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", sessionId) }))
                "session/prompt" ->
                    when {
                        openPrompt.get() != null -> {
                            rejected.set(true)
                            send(rpcError(id, -32603, "Internal error: Session already has an active ACP prompt: $sessionId"))
                        }
                        prompts.incrementAndGet() == 1 -> {
                            openPrompt.set(id)
                            firstStarted.countDown()
                        }
                        else -> {
                            send(sessionUpdateText(sessionId, "agent_message_chunk", "Second reply"))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                "session/cancel" -> {
                    cancelled.set(true)
                    val promptId = openPrompt.get()
                    if (promptId != null) {
                        late.schedule(
                            {
                                openPrompt.set(null)
                                send(rpcResult(promptId, buildJsonObject { put("stopReason", "cancelled") }))
                            },
                            cancelAnswerDelayMillis,
                            TimeUnit.MILLISECONDS,
                        )
                    }
                }
            }
        }
    }

    private suspend fun awaitReply(
        backend: LocalOpenCodeBackend,
        sessionId: String,
        text: String,
    ) {
        withTimeout(10_000) {
            while (backend.storedMessages(sessionId).none { message -> message.parts.any { it.text == text } }) delay(20)
        }
    }

    @Test
    fun `stop reports interruption instead of idle and clears needsForeground for running turn`() =
        runBlocking {
            val promptStarted = CountDownLatch(1)
            val (backend, runtime) =
                createBackendWithRuntime { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_stop") }))
                        "session/prompt" -> promptStarted.countDown()
                    }
                }

            backend.createSession(title = "Stop Test", directory = "/workspace/app")
            val terminal =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle || it is OpenCodeEvent.SessionError }
                    }
                }

            backend.sendMessage("ses_stop", PromptRequest(text = "hang forever"))
            assertTrue(promptStarted.await(5, TimeUnit.SECONDS))
            assertTrue(runtime.needsForeground.value)

            backend.stopProcess()
            val error = terminal.await() as OpenCodeEvent.SessionError
            assertEquals("ses_stop", error.sessionId)
            assertEquals("RuntimeRestarted", error.name)
            assertFalse(runtime.needsForeground.value)
        }

    @Test
    fun `stdout EOF during a prompt reports a runtime restart`() =
        runBlocking {
            val promptStarted = CountDownLatch(1)
            val closeStdout = AtomicReference<() -> Unit>()
            val (backend, _) =
                createBackendWithRuntime(onSpawn = { closeStdout.set(it) }) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_eof") }))
                        "session/prompt" -> promptStarted.countDown()
                    }
                }

            backend.createSession(title = "EOF Test", directory = "/workspace/app")
            val terminal =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle || it is OpenCodeEvent.SessionError }
                    }
                }

            backend.sendMessage("ses_eof", PromptRequest(text = "hang forever"))
            assertTrue(promptStarted.await(5, TimeUnit.SECONDS))

            closeStdout.get().invoke()
            val error = terminal.await() as OpenCodeEvent.SessionError
            assertEquals("ses_eof", error.sessionId)
            assertEquals("RuntimeRestarted", error.name)
        }

    @Test
    fun `skills scans OpenCode rootfs and workspace skill directories`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder("skills-runtime")
            val rootfs = File(runtimeDir, "environment/rootfs")
            val workspace = File(runtimeDir, "workspace")
            File(rootfs, "root/.config/opencode/skills/code-review/SKILL.md").apply {
                parentFile?.mkdirs()
                writeText("---\nname: code-review\ndescription: Review diffs\n---\n")
            }
            File(rootfs, "root/.agents/skills/agent-helper/SKILL.md").apply {
                parentFile?.mkdirs()
                writeText("---\nname: agent-helper\ndescription: Helper\n---\n")
            }
            File(workspace, ".claude/skills/repo-lint/SKILL.md").apply {
                parentFile?.mkdirs()
                writeText("---\nname: repo-lint\ndescription: Lint workspace\n---\n")
            }

            val (backend, _) =
                createBackendWithRuntime(runtimeDir = runtimeDir) { method, id, _, send ->
                    if (method == "initialize") {
                        send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                    }
                }

            val names = backend.skills().map { it.name }
            assertEquals(listOf("agent-helper", "code-review", "repo-lint"), names)
        }

    @Test
    fun `sessionTodo tracks plan updates and todowrite tool calls`() =
        runBlocking {
            val (backend, _) =
                createBackendWithRuntime { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" -> send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                        "session/new" ->
                            send(rpcResult(id, buildJsonObject { put("sessionId", "ses_todo") }))
                        "session/resume" -> send(rpcResult(id, buildJsonObject {}))
                        "session/prompt" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(
                                buildJsonObject {
                                    put("jsonrpc", "2.0")
                                    put("method", "session/update")
                                    putJsonObject("params") {
                                        put("sessionId", sid)
                                        putJsonObject("update") {
                                            put("sessionUpdate", "plan")
                                            putJsonArray("entries") {
                                                add(
                                                    buildJsonObject {
                                                        put("content", "Step 1")
                                                        put("status", "completed")
                                                        put("priority", "high")
                                                    },
                                                )
                                                add(
                                                    buildJsonObject {
                                                        put("content", "Step 2")
                                                        put("status", "in_progress")
                                                        put("priority", "medium")
                                                    },
                                                )
                                            }
                                        }
                                    }
                                },
                            )
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            backend.createSession(title = "Todo", directory = "/workspace")
            val idle =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_todo" }
                    }
                }
            backend.sendMessage("ses_todo", PromptRequest(text = "make a plan"))
            idle.await()

            assertEquals(
                listOf(
                    OpenCodeTodo(content = "Step 1", status = "completed", priority = "high"),
                    OpenCodeTodo(content = "Step 2", status = "in_progress", priority = "medium"),
                ),
                backend.sessionTodo("ses_todo"),
            )
        }

    @Test
    fun `deleteMessage and message-scoped forkSession use ephemeral HTTP bridge`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val bridge = mockBridge(server)
                var loadCount = 0

                val (backend, _) =
                    createBackendWithRuntime(ephemeralHttp = bridge) { method, id, params, send ->
                        when (method) {
                            "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                            "session/list" ->
                                send(
                                    rpcResult(
                                        id,
                                        buildJsonObject {
                                            putJsonArray("sessions") {
                                                add(sessionObj("ses_1", "/workspace/app", "Chat"))
                                            }
                                        },
                                    ),
                                )
                            "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_1") }))
                            "session/resume" -> send(rpcResult(id, buildJsonObject {}))
                            "session/load" -> {
                                loadCount++
                                send(rpcResult(id, buildJsonObject {}))
                            }
                            "session/prompt" -> {
                                val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                                send(sessionUpdateText(sid, "agent_message_chunk", "hello"))
                                send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                        }
                    }

                backend.createSession(title = "Chat", directory = "/workspace/app")
                val idle =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(5_000) {
                            backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_1" }
                        }
                    }
                backend.sendMessage("ses_1", PromptRequest(text = "hi"))
                idle.await()

                val messagesBefore = backend.listMessages("ses_1")
                assertTrue(messagesBefore.isNotEmpty())
                val msgIdToDelete = messagesBefore.first().info.id

                val remoteList =
                    """[{"info":{"id":"$msgIdToDelete","sessionID":"ses_1","role":"user",""" +
                        """"time":{"created":1}},"parts":[{"type":"text","text":"hi"}]}]"""
                // One list to resolve the boundary, one for the truncation itself.
                server.enqueue(MockResponse().setBody(remoteList))
                server.enqueue(MockResponse().setBody(remoteList))
                server.enqueue(MockResponse().setBody("true"))

                assertTrue(backend.deleteMessage("ses_1", msgIdToDelete))
                assertEquals("GET", server.takeRequest().method)
                assertEquals("GET", server.takeRequest().method)
                val deleteReq = server.takeRequest()
                assertEquals("DELETE", deleteReq.method)
                assertEquals("/session/ses_1/message/$msgIdToDelete", deleteReq.path)

                // Deleting detached the session so listMessages triggers ACP session/load again.
                backend.listMessages("ses_1")
                assertEquals(1, loadCount)

                server.enqueue(MockResponse().setBody("[]"))
                server.enqueue(
                    MockResponse().setBody(
                        """{"id":"ses_forked","directory":"/workspace/app","title":"Forked","time":{"created":1,"updated":2}}""",
                    ),
                )
                val forked = backend.forkSession("ses_1", messageId = "msg_boundary")
                assertEquals("ses_forked", forked.id)
                val forkListReq = server.takeRequest()
                assertEquals("GET", forkListReq.method)
                val forkReq = server.takeRequest()
                assertEquals("POST", forkReq.method)
                assertEquals("/session/ses_1/fork", forkReq.path)
                assertTrue(forkReq.body.readUtf8().contains("msg_boundary"))
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `sessionDiff with a message id asks the HTTP API for that message's diff`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val bridge = mockBridge(server)
                val (_, runtime) =
                    createBackendWithRuntime(ephemeralHttp = bridge) { method, id, _, send ->
                        when (method) {
                            "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                            "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_1") }))
                            "session/prompt" -> {
                                send(sessionUpdateText("ses_1", "agent_message_chunk", "hello"))
                                send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                        }
                    }
                var workspaceDiffCalls = 0
                val backend =
                    LocalOpenCodeBackend(
                        acpRuntime = runtime,
                        runInWorkspace = { _, _ ->
                            workspaceDiffCalls++
                            null
                        },
                    )

                backend.createSession(title = "Chat", directory = "/workspace/app")
                val idle =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(5_000) {
                            backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_1" }
                        }
                    }
                backend.sendMessage("ses_1", PromptRequest(text = "hi"))
                idle.await()
                val message = backend.listMessages("ses_1").first()

                server.enqueue(
                    MockResponse().setBody(
                        "[${remoteMessageJson(message.info.id, "ses_1", message.info.role)}]",
                    ),
                )
                server.enqueue(
                    MockResponse().setBody(
                        """[{"file":"src/a.kt","patch":"@@ -1 +1 @@","additions":1,""" +
                            """"deletions":2,"status":"modified"}]""",
                    ),
                )

                val changes = backend.sessionDiff("ses_1", "/workspace/app", message.info.id)

                assertEquals(
                    listOf(
                        OpenCodeFileChange(
                            file = "src/a.kt",
                            patch = "@@ -1 +1 @@",
                            additions = 1.0,
                            deletions = 2.0,
                            status = "modified",
                        ),
                    ),
                    changes,
                )
                assertEquals("message-scoped diffs must not run a workspace git diff", 0, workspaceDiffCalls)
                val listRequest =
                    requireNotNull(server.takeRequest(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                assertEquals("/session/ses_1/message", listRequest.requestUrl?.encodedPath)
                val diffRequest =
                    requireNotNull(server.takeRequest(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                assertEquals("/session/ses_1/diff", diffRequest.requestUrl?.encodedPath)
                assertEquals(message.info.id, diffRequest.requestUrl?.queryParameter("messageID"))
                assertEquals("/workspace/app", diffRequest.requestUrl?.queryParameter("directory"))
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `sessionDiff with an unknown message id returns nothing and asks for no diff`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val bridge = mockBridge(server)
                val (backend, _) =
                    createBackendWithRuntime(ephemeralHttp = bridge) { method, id, _, send ->
                        if (method == "initialize") {
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        }
                    }
                server.enqueue(MockResponse().setBody("[]"))

                val changes = backend.sessionDiff("ses_1", "/workspace/app", "missing-message")

                assertTrue(changes.isEmpty())
                val listRequest =
                    requireNotNull(server.takeRequest(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                assertEquals("/session/ses_1/message", listRequest.requestUrl?.encodedPath)
                assertNull(
                    "an unresolved message id must not request a diff",
                    server.takeRequest(NO_DIFF_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS),
                )
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `sessionDiff without a message id still runs the workspace diff`() =
        runBlocking {
            val (_, runtime) = createBackendWithRuntime { _, _, _, _ -> }
            val scripts = mutableListOf<String>()
            val backend =
                LocalOpenCodeBackend(
                    acpRuntime = runtime,
                    runInWorkspace = { directory, script ->
                        scripts += "$directory::$script"
                        null
                    },
                )

            val changes = backend.sessionDiff("ses_1", "/workspace/app", messageId = null)

            assertTrue(changes.isEmpty())
            assertEquals(listOf("/workspace/app::${WorkspaceGit.diffScript(3)}"), scripts)
        }

    @Test
    fun `provider OAuth and MCP OAuth use ephemeral HTTP auth session and stop idle ACP runtime`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                server.enqueue(
                    MockResponse().setBody(
                        """{"anthropic":[{"type":"oauth","label":"Claude Pro/Max"},{"type":"api","label":"API key"}]}""",
                    ),
                )
                server.enqueue(
                    MockResponse().setBody(
                        """{"url":"https://claude.ai/oauth","method":"code","instructions":"Paste code"}""",
                    ),
                )
                server.enqueue(MockResponse().setBody("true"))
                server.enqueue(MockResponse().setBody("""{"authorizationUrl":"https://mcp.example/auth","oauthState":"state-1"}"""))
                server.enqueue(MockResponse().setBody("""{"status":"connected"}"""))
                server.enqueue(MockResponse().setBody("""{"success":true}"""))

                val bridge = mockBridge(server)
                val (backend, runtime) =
                    createBackendWithRuntime(ephemeralHttp = bridge) { method, id, _, send ->
                        if (method == "initialize") {
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        } else if (method == "session/list") {
                            send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                        }
                    }

                // Spin up ACP process so we can verify completeProviderOAuth stops it when idle.
                backend.listSessions()
                assertTrue(runtime.isProcessRunning())

                val methods = backend.providerAuthMethods()
                assertEquals(2, methods["anthropic"]?.size)

                val auth = backend.authorizeProvider("anthropic", 0)
                assertEquals("https://claude.ai/oauth", auth.url)

                assertTrue(backend.completeProviderOAuth("anthropic", 0, code = "abc123"))
                assertFalse(runtime.isProcessRunning())

                val mcpStart = backend.mcpAuth("linear")
                assertEquals("https://mcp.example/auth", mcpStart.authorizationUrl)
                val mcpStatus = backend.mcpAuthCallback("linear", "code-xyz")
                assertEquals("connected", mcpStatus.status)
                val mcpRemoved = backend.removeMcpAuth("linear")
                assertTrue(mcpRemoved.success)
            } finally {
                server.shutdown()
            }
        }

    /**
     * One health check against a spawned 1.x server: the protocol probe asks V2's `api/info` first,
     * which a 1.x server does not serve, then confirms with `global/health`.
     */
    private fun enqueueLegacyHealth(server: MockWebServer) {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setBody("""{"healthy":true,"version":"1.0.0"}"""))
    }

    private fun mockBridge(server: MockWebServer): EphemeralOpenCodeHttpBridge {
        val api =
            OpenCodeApiClient(
                profile = ConnectionProfile(name = "test", baseUrl = server.url("/").toString()),
            )
        return object : EphemeralOpenCodeHttpBridge {
            override suspend fun <T> withClient(block: suspend (OpenCodeApi) -> T): T = block(api)

            override suspend fun <T> beginAuthSession(block: suspend (OpenCodeApi) -> T): T = block(api)

            override suspend fun <T> finishAuthSession(block: suspend (OpenCodeApi) -> T): T = block(api)

            override suspend fun resetAuthSession() = Unit

            override fun close() = Unit
        }
    }

    @Test
    fun `sessionTodo tracks todowrite tool calls and deleteMessage clears cached todos`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val bridge = mockBridge(server)
                val (backend, _) =
                    createBackendWithRuntime(ephemeralHttp = bridge) { method, id, params, send ->
                        when (method) {
                            "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                            "session/list" -> send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                            "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_todowrite") }))
                            "session/resume" -> send(rpcResult(id, buildJsonObject {}))
                            "session/prompt" -> {
                                val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                                send(
                                    buildJsonObject {
                                        put("jsonrpc", "2.0")
                                        put("method", "session/update")
                                        putJsonObject("params") {
                                            put("sessionId", sid)
                                            putJsonObject("update") {
                                                put("sessionUpdate", "tool_call")
                                                put("toolCallId", "tc_todo")
                                                put("title", "todowrite")
                                                put("status", "completed")
                                                putJsonObject("rawInput") {
                                                    putJsonArray("todos") {
                                                        add(
                                                            buildJsonObject {
                                                                put("content", "Write tests")
                                                                put("status", "in_progress")
                                                                put("priority", "high")
                                                            },
                                                        )
                                                        add(
                                                            buildJsonObject {
                                                                put("content", "Run detekt")
                                                                put("status", "pending")
                                                                put("priority", "medium")
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    },
                                )
                                send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                        }
                    }

                backend.createSession(title = "TodoWrite", directory = "/workspace")
                val idle =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(5_000) {
                            backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_todowrite" }
                        }
                    }
                backend.sendMessage("ses_todowrite", PromptRequest(text = "track todos"))
                idle.await()

                assertEquals(
                    listOf(
                        OpenCodeTodo(content = "Write tests", status = "in_progress", priority = "high"),
                        OpenCodeTodo(content = "Run detekt", status = "pending", priority = "medium"),
                    ),
                    backend.sessionTodo("ses_todowrite"),
                )

                val assistantMsgId = backend.listMessages("ses_todowrite").last { it.info.role == "assistant" }.info.id
                val remoteList = "[${remoteMessageJson(assistantMsgId, "ses_todowrite", "assistant")}]"
                server.enqueue(MockResponse().setBody(remoteList))
                server.enqueue(MockResponse().setBody(remoteList))
                server.enqueue(MockResponse().setBody("true"))
                assertTrue(backend.deleteMessage("ses_todowrite", assistantMsgId))
                assertTrue(backend.sessionTodo("ses_todowrite").isEmpty())
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `DefaultEphemeralOpenCodeHttpBridge TTL timeout destroys idle auth server`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            val runtimeDir = temporaryFolder.newFolder("bridge-ttl")
            val installed = createFakeInstalledRuntime(runtimeDir)
            val spawnedProcesses = CopyOnWriteArrayList<FakeBridgeProcess>()
            val sharedClient = OkHttpClient.Builder().build()
            val bridge =
                DefaultEphemeralOpenCodeHttpBridge(
                    runtimeDirectory = runtimeDir,
                    installedRuntimeProvider = { installed },
                    authTimeoutMillis = 80L,
                    httpClient = sharedClient,
                    portProvider = { server.port },
                    processStarter = { FakeBridgeProcess().also(spawnedProcesses::add) },
                )
            try {
                // Spawn #1: awaitHealth + beginAuthSession block
                enqueueLegacyHealth(server)
                enqueueLegacyHealth(server)
                assertTrue(bridge.beginAuthSession { it.health().healthy })
                assertEquals(1, spawnedProcesses.size)
                assertTrue(spawnedProcesses[0].isAlive)

                // Wait for TTL timeout to destroy the idle auth server.
                withTimeout(5_000) {
                    while (spawnedProcesses[0].isAlive) {
                        delay(10)
                    }
                }
                assertFalse(spawnedProcesses[0].isAlive)

                // Subsequent finishAuthSession spawns a fresh server since #1 expired.
                enqueueLegacyHealth(server)
                enqueueLegacyHealth(server)
                assertTrue(bridge.finishAuthSession { it.health().healthy })
                assertEquals(2, spawnedProcesses.size)
                assertFalse(spawnedProcesses[1].isAlive)
            } finally {
                bridge.close()
                server.shutdown()
            }
        }

    @Test
    fun `DefaultEphemeralOpenCodeHttpBridge close destroys active auth server, shuts down shared OkHttpClient, and rejects new calls`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            val runtimeDir = temporaryFolder.newFolder("bridge-close")
            val installed = createFakeInstalledRuntime(runtimeDir)
            val spawnedProcesses = CopyOnWriteArrayList<FakeBridgeProcess>()
            val sharedClient = OkHttpClient.Builder().build()
            val bridge =
                DefaultEphemeralOpenCodeHttpBridge(
                    runtimeDirectory = runtimeDir,
                    installedRuntimeProvider = { installed },
                    authTimeoutMillis = 60_000L,
                    httpClient = sharedClient,
                    portProvider = { server.port },
                    processStarter = { FakeBridgeProcess().also(spawnedProcesses::add) },
                )
            try {
                enqueueLegacyHealth(server)
                enqueueLegacyHealth(server)
                assertTrue(bridge.beginAuthSession { it.health().healthy })
                assertEquals(1, spawnedProcesses.size)
                assertTrue(spawnedProcesses[0].isAlive)

                // withClient spawns its own independent server and does not disturb activeAuthServer.
                enqueueLegacyHealth(server)
                enqueueLegacyHealth(server)
                assertTrue(bridge.withClient { it.health().healthy })
                assertEquals(2, spawnedProcesses.size)
                assertFalse(spawnedProcesses[1].isAlive)
                assertTrue(spawnedProcesses[0].isAlive)

                bridge.close()
                assertFalse(spawnedProcesses[0].isAlive)
                assertTrue(sharedClient.dispatcher.executorService.isShutdown)

                val withClientAfterClose = runCatching { bridge.withClient { it.health() } }
                assertTrue(withClientAfterClose.exceptionOrNull() is IllegalStateException)
                val beginAuthAfterClose = runCatching { bridge.beginAuthSession { it.health() } }
                assertTrue(beginAuthAfterClose.exceptionOrNull() is IllegalStateException)
            } finally {
                bridge.close()
                server.shutdown()
            }
        }

    @Test
    fun `ephemeralHttp recovers after runtime stop and updateConfig idle stop`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            val runtimeDir = temporaryFolder.newFolder("ephemeral-recover")
            val installed = createFakeInstalledRuntime(runtimeDir)
            val spawnedProcesses = CopyOnWriteArrayList<FakeBridgeProcess>()
            val sharedClient = OkHttpClient.Builder().build()
            val bridge =
                DefaultEphemeralOpenCodeHttpBridge(
                    runtimeDirectory = runtimeDir,
                    installedRuntimeProvider = { installed },
                    authTimeoutMillis = 60_000L,
                    httpClient = sharedClient,
                    portProvider = { server.port },
                    processStarter = { FakeBridgeProcess().also(spawnedProcesses::add) },
                )
            try {
                val (backend, runtime) =
                    createBackendWithRuntime(
                        runtimeDir = runtimeDir,
                        ephemeralHttp = bridge,
                    ) { method, id, _, send ->
                        when (method) {
                            "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                            "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_rec") }))
                            "session/list" -> send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                        }
                    }

                // Spin up ACP and an in-flight OAuth server, then stop() the runtime.
                backend.createSession(title = "Recover", directory = "/workspace")
                enqueueLegacyHealth(server)
                server.enqueue(MockResponse().setBody("""{"url":"https://claude.ai/oauth","method":"code","instructions":"code"}"""))
                backend.authorizeProvider("anthropic", 0)
                assertEquals(1, spawnedProcesses.size)
                assertTrue(spawnedProcesses[0].isAlive)

                runtime.stop()
                assertFalse(spawnedProcesses[0].isAlive)

                // After runtime.stop(), providerAuthMethods, deleteMessage, and forkSession still succeed.
                enqueueLegacyHealth(server)
                server.enqueue(MockResponse().setBody("""{"anthropic":[{"type":"oauth","label":"OAuth"}]}"""))
                val methods = backend.providerAuthMethods()
                assertEquals(1, methods["anthropic"]?.size)

                // Trigger stopIfIdle() via updateConfig, then verify deleteMessage and forkSession still work.
                backend.updateConfig(buildJsonObject { put("theme", "dark") })

                enqueueLegacyHealth(server)
                val recList =
                    """[{"info":{"id":"msg_real_1","sessionID":"ses_rec","role":"user",""" +
                        """"time":{"created":1}},"parts":[{"type":"text","text":"hi"}]}]"""
                server.enqueue(MockResponse().setBody(recList))
                server.enqueue(MockResponse().setBody(recList))
                server.enqueue(MockResponse().setBody("true"))
                assertTrue(backend.deleteMessage("ses_rec", "msg_real_1"))

                enqueueLegacyHealth(server)
                server.enqueue(
                    MockResponse().setBody(
                        """[{"info":{"id":"msg_real_2","sessionID":"ses_rec","role":"assistant",""" +
                            """"time":{"created":2}},"parts":[{"type":"text","text":"ok"}]}]""",
                    ),
                )
                server.enqueue(
                    MockResponse().setBody(
                        """{"id":"ses_rec_fork","directory":"/workspace","title":"Forked","time":{"created":3,"updated":4}}""",
                    ),
                )
                val forked = backend.forkSession("ses_rec", messageId = "msg_real_2")
                assertEquals("ses_rec_fork", forked.id)
            } finally {
                bridge.close()
                server.shutdown()
            }
        }

    @Test
    fun `deleteMessage and forkSession map synthetic local UUIDs to real OpenCode server message IDs`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val bridge = mockBridge(server)
                val (backend, _) =
                    createBackendWithRuntime(ephemeralHttp = bridge) { method, id, params, send ->
                        when (method) {
                            "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                            "session/list" -> send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                            "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_uuid") }))
                            "session/resume" -> send(rpcResult(id, buildJsonObject {}))
                            "session/prompt" -> {
                                val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                                send(sessionUpdateText(sid, "agent_message_chunk", "hi there"))
                                send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                        }
                    }

                backend.createSession(title = "UUID Map", directory = "/workspace")
                val idle =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(5_000) {
                            backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_uuid" }
                        }
                    }
                backend.sendMessage("ses_uuid", PromptRequest(text = "hello world"))
                idle.await()

                val localMessages = backend.listMessages("ses_uuid")
                val localUserId = localMessages.first { it.info.role == "user" }.info.id
                val localAssistantId = localMessages.first { it.info.role == "assistant" }.info.id

                val remotePayload =
                    """
                    [
                      {"info":{"id":"msg_srv_user_1","sessionID":"ses_uuid","role":"user","time":{"created":1}},"parts":[{"type":"text","text":"hello world"}]},
                      {"info":{"id":"msg_srv_asst_1","sessionID":"ses_uuid","role":"assistant","time":{"created":2}},"parts":[{"type":"text","text":"hi there"}]}
                    ]
                    """.trimIndent()

                // Fork first: the chat never forks at a reply whose prompt it already deleted.
                server.enqueue(MockResponse().setBody(remotePayload))
                server.enqueue(
                    MockResponse().setBody(
                        """{"id":"ses_uuid_fork","directory":"/workspace","title":"Fork","time":{"created":3,"updated":4}}""",
                    ),
                )
                val forked = backend.forkSession("ses_uuid", messageId = localAssistantId)
                assertEquals("ses_uuid_fork", forked.id)
                server.takeRequest() // GET messages
                val forkReq = server.takeRequest()
                assertEquals("POST", forkReq.method)
                assertTrue(forkReq.body.readUtf8().contains("msg_srv_asst_1"))

                // Deleting the user message truncates its whole turn, newest first.
                server.enqueue(MockResponse().setBody(remotePayload))
                server.enqueue(MockResponse().setBody(remotePayload))
                server.enqueue(MockResponse().setBody("true"))
                server.enqueue(MockResponse().setBody("true"))
                assertTrue(backend.deleteMessage("ses_uuid", localUserId))
                server.takeRequest() // GET messages (boundary)
                server.takeRequest() // GET messages (truncation)
                assertEquals("/session/ses_uuid/message/msg_srv_asst_1", server.takeRequest().path)
                val deleteReq = server.takeRequest()
                assertEquals("DELETE", deleteReq.method)
                assertEquals("/session/ses_uuid/message/msg_srv_user_1", deleteReq.path)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `deleteMessage and forkSession map replay-session-n IDs to real OpenCode server message IDs`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val bridge = mockBridge(server)
                val (backend, _) =
                    createBackendWithRuntime(ephemeralHttp = bridge) { method, id, _, send ->
                        when (method) {
                            "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                            "session/list" ->
                                send(
                                    rpcResult(
                                        id,
                                        buildJsonObject {
                                            putJsonArray("sessions") {
                                                add(sessionObj("ses_replay", "/workspace", "Replay"))
                                            }
                                        },
                                    ),
                                )
                            "session/load" -> {
                                send(sessionUpdateText("ses_replay", "user_message_chunk", "same prompt"))
                                send(sessionUpdateText("ses_replay", "agent_message_chunk", "reply one"))
                                send(sessionUpdateText("ses_replay", "user_message_chunk", "same prompt"))
                                send(sessionUpdateText("ses_replay", "agent_message_chunk", "reply two"))
                                send(rpcResult(id, buildJsonObject {}))
                            }
                        }
                    }

                val replayed = backend.listMessages("ses_replay")
                assertEquals(
                    listOf("replay-ses_replay-0", "replay-ses_replay-1", "replay-ses_replay-2", "replay-ses_replay-3"),
                    replayed.map { it.info.id },
                )

                val remotePayload =
                    """
                    [
                      {"info":{"id":"msg_real_0","sessionID":"ses_replay","role":"user","time":{"created":1}},"parts":[{"type":"text","text":"same prompt"}]},
                      {"info":{"id":"msg_real_1","sessionID":"ses_replay","role":"assistant","time":{"created":2}},"parts":[{"type":"text","text":"reply one"}]},
                      {"info":{"id":"msg_real_2","sessionID":"ses_replay","role":"user","time":{"created":3}},"parts":[{"type":"text","text":"same prompt"}]},
                      {"info":{"id":"msg_real_3","sessionID":"ses_replay","role":"assistant","time":{"created":4}},"parts":[{"type":"text","text":"reply two"}]}
                    ]
                    """.trimIndent()

                // Fork first: the chat never forks at a reply whose prompt it already deleted.
                server.enqueue(MockResponse().setBody(remotePayload))
                server.enqueue(
                    MockResponse().setBody(
                        """{"id":"ses_replay_fork","directory":"/workspace","title":"Fork","time":{"created":5,"updated":6}}""",
                    ),
                )
                val forked = backend.forkSession("ses_replay", messageId = "replay-ses_replay-3")
                assertEquals("ses_replay_fork", forked.id)
                server.takeRequest() // GET messages
                val forkReq = server.takeRequest()
                assertEquals("POST", forkReq.method)
                assertTrue(forkReq.body.readUtf8().contains("msg_real_3"))

                // Two turns share the same prompt text; the turn order picks the second one.
                server.enqueue(MockResponse().setBody(remotePayload))
                server.enqueue(MockResponse().setBody(remotePayload))
                server.enqueue(MockResponse().setBody("true"))
                server.enqueue(MockResponse().setBody("true"))
                assertTrue(backend.deleteMessage("ses_replay", "replay-ses_replay-2"))
                server.takeRequest() // GET messages (boundary)
                server.takeRequest() // GET messages (truncation)
                assertEquals("/session/ses_replay/message/msg_real_3", server.takeRequest().path)
                val deleteReq = server.takeRequest()
                assertEquals("DELETE", deleteReq.method)
                assertEquals("/session/ses_replay/message/msg_real_2", deleteReq.path)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `updateConfig deep-merges nested provider objects without wiping existing providers`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder("deep-merge-config")
            val (backend, _) =
                createBackendWithRuntime(runtimeDir = runtimeDir) { method, id, _, send ->
                    if (method == "initialize") {
                        send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                    }
                }

            val configFile = File(runtimeDir, "environment/rootfs/root/.config/opencode/opencode.json")
            configFile.parentFile?.mkdirs()
            configFile.writeText(
                """
                {
                  "theme": "dark",
                  "provider": {
                    "anthropic": {
                      "options": {
                        "apiKey": "sk-ant-123"
                      }
                    },
                    "openai": {
                      "options": {
                        "apiKey": "sk-oai-456"
                      }
                    }
                  }
                }
                """.trimIndent(),
            )

            val updated =
                backend.updateConfig(
                    buildJsonObject {
                        putJsonObject("provider") {
                            putJsonObject("anthropic") {
                                putJsonObject("options") {
                                    put("baseURL", "https://proxy.example.com")
                                }
                            }
                        }
                    },
                ).jsonObject

            assertEquals("dark", updated["theme"]?.jsonPrimitive?.content)
            // The returned config is shown on screen, so its keys are hidden; the file keeps them.
            val shownAnthropic = updated["provider"]!!.jsonObject["anthropic"]!!.jsonObject["options"]!!.jsonObject
            assertEquals(LocalOpenCodeAcpRuntime.REDACTED_API_KEY, shownAnthropic["apiKey"]?.jsonPrimitive?.content)
            val providers = Json.parseToJsonElement(configFile.readText()).jsonObject["provider"]!!.jsonObject
            assertTrue(providers.containsKey("openai"))
            assertEquals(
                "sk-oai-456",
                providers["openai"]!!.jsonObject["options"]!!.jsonObject["apiKey"]!!.jsonPrimitive.content,
            )
            val anthropicOptions = providers["anthropic"]!!.jsonObject["options"]!!.jsonObject
            assertEquals("sk-ant-123", anthropicOptions["apiKey"]?.jsonPrimitive?.content)
            assertEquals("https://proxy.example.com", anthropicOptions["baseURL"]?.jsonPrimitive?.content)
        }

    private fun createFakeInstalledRuntime(
        runtimeDir: File,
        openCodeVersion: String = BUNDLED_OPENCODE_VERSION,
    ): LocalRuntimeInstaller.InstalledRuntime {
        val rootfs = File(runtimeDir, "environment/rootfs").apply { mkdirs() }
        return LocalRuntimeInstaller.InstalledRuntime(
            metadata = LocalRuntimeMetadata(version = openCodeVersion, installedAt = 123L),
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
    }

    private class FakeBridgeProcess : Process() {
        private val alive = AtomicBoolean(true)

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()

        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun waitFor(): Int = 0

        override fun waitFor(
            timeout: Long,
            unit: TimeUnit,
        ): Boolean = !alive.get()

        override fun exitValue(): Int = 0

        override fun destroy() {
            alive.set(false)
        }

        override fun destroyForcibly(): Process {
            alive.set(false)
            return this
        }

        override fun isAlive(): Boolean = alive.get()
    }

    @Test
    fun `listMessages includes in-flight assistant text and running tool during an active turn`() =
        runBlocking {
            val promptStarted = CompletableDeferred<Unit>()
            val emitUpdates = CompletableDeferred<Unit>()
            val finishPrompt = CompletableDeferred<Unit>()
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_live") }))
                        "session/prompt" -> {
                            promptStarted.complete(Unit)
                            runBlocking { emitUpdates.await() }
                            send(sessionUpdateText("ses_live", "agent_message_chunk", "Running checks..."))
                            send(
                                buildJsonObject {
                                    put("jsonrpc", "2.0")
                                    put("method", "session/update")
                                    putJsonObject("params") {
                                        put("sessionId", "ses_live")
                                        putJsonObject("update") {
                                            put("sessionUpdate", "tool_call")
                                            put("toolCallId", "call_1")
                                            put("title", "Run gradle test")
                                            put("status", "in_progress")
                                        }
                                    }
                                },
                            )
                            runBlocking { finishPrompt.await() }
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            val session = backend.createSession("/workspace/app", "Live turn")
            val toolPartSeen =
                async(start = CoroutineStart.UNDISPATCHED) {
                    backend.events().first { event ->
                        event is OpenCodeEvent.MessagePartUpdated &&
                            event.part.sessionId == session.id &&
                            event.part.type == "tool"
                    }
                }
            val idleSeen =
                async(start = CoroutineStart.UNDISPATCHED) {
                    backend.events().first { event ->
                        event is OpenCodeEvent.SessionIdle && event.sessionId == session.id
                    }
                }

            backend.sendMessage(session.id, PromptRequest(text = "Run tests"))
            withTimeout(5_000) { promptStarted.await() }

            val beforeUpdates = backend.listMessages(session.id)
            assertEquals(listOf("user"), beforeUpdates.map { it.info.role })

            emitUpdates.complete(Unit)
            withTimeout(5_000) { toolPartSeen.await() }

            val midTurn = backend.listMessages(session.id)
            assertEquals(listOf("user", "assistant"), midTurn.map { it.info.role })
            val liveAssistant = midTurn.last()
            assertNull(liveAssistant.info.time.completed)
            assertTrue("the runtime marks the reply it is still writing", liveAssistant.info.inFlight)
            assertTrue(liveAssistant.parts.any { it.type == "text" && it.text == "Running checks..." })
            val signals = inspectRun(midTurn)
            assertEquals("Run gradle test", signals.runningTool)
            assertFalse(signals.turnCompleted)

            finishPrompt.complete(Unit)
            withTimeout(5_000) { idleSeen.await() }

            val afterTurn = backend.listMessages(session.id)
            assertEquals(listOf("user", "assistant"), afterTurn.map { it.info.role })
            assertTrue(afterTurn.last().info.time.completed != null)
            assertFalse(afterTurn.last().info.inFlight)
        }

    @Test
    fun `assistant message preserves provider, model, and agent for transport auto-resume`() =
        runBlocking {
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_meta") }))
                        "session/set_config_option", "session/set_mode" ->
                            send(rpcResult(id, buildJsonObject { putJsonArray("configOptions") {} }))
                        "session/prompt" ->
                            send(
                                rpcError(
                                    id,
                                    code = -32603,
                                    message = "ECONNRESET: The socket connection was closed unexpectedly",
                                ),
                            )
                    }
                }

            val session = backend.createSession("/workspace/app", "Meta test")
            val idleSeen =
                async(start = CoroutineStart.UNDISPATCHED) {
                    backend.events().first { event ->
                        event is OpenCodeEvent.SessionIdle && event.sessionId == session.id
                    }
                }

            backend.sendMessage(
                session.id,
                PromptRequest(
                    text = "Check logs",
                    providerId = "anthropic",
                    modelId = "claude-sonnet-4-6",
                    agent = "build",
                ),
            )
            withTimeout(5_000) { idleSeen.await() }

            val messages = backend.listMessages(session.id)
            val assistant = messages.last()
            assertEquals("assistant", assistant.info.role)
            assertEquals("build", assistant.info.agent)
            assertEquals("anthropic", assistant.info.effectiveModel?.providerId)
            assertEquals("claude-sonnet-4-6", assistant.info.effectiveModel?.modelId)

            val plan = requireNotNull(transportResumePlan(messages))
            assertEquals("anthropic", plan.providerId)
            assertEquals("claude-sonnet-4-6", plan.modelId)
            assertEquals("build", plan.agent)
        }

    /** Forwards every byte to [target] and reports each completed line, so tests can see what the client wrote. */
    private class LineRecordingOutputStream(
        private val target: OutputStream,
        private val onLine: (String) -> Unit,
    ) : OutputStream() {
        private val line = StringBuilder()

        override fun write(b: Int) {
            target.write(b)
            if (b == '\n'.code) {
                onLine(line.toString())
                line.setLength(0)
            } else {
                line.append(b.toChar())
            }
        }

        override fun flush() = target.flush()

        override fun close() {
            runCatching { target.close() }
        }
    }

    private suspend fun sendAndAwaitIdle(
        backend: LocalOpenCodeBackend,
        sessionId: String,
        request: PromptRequest,
    ) = coroutineScope {
        val idle =
            async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(5_000) {
                    backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == sessionId }
                }
            }
        backend.sendMessage(sessionId, request)
        idle.await()
        Unit
    }

    @Test
    fun `deleteSession falls back to ephemeral HTTP when initialize omits sessionCapabilities delete`() =
        runBlocking {
            val acpDeleteCalls = AtomicInteger(0)
            val server = MockWebServer()
            server.enqueue(MockResponse().setResponseCode(200).setBody("false"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("true"))
            server.start()
            try {
                val (backend, runtime) =
                    createBackendWithRuntime(ephemeralHttp = mockBridge(server)) { method, id, params, send ->
                        when (method) {
                            "initialize" ->
                                send(
                                    rpcResult(
                                        id,
                                        buildJsonObject {
                                            put("protocolVersion", 1)
                                            put(
                                                "agentCapabilities",
                                                buildJsonObject {
                                                    put(
                                                        "sessionCapabilities",
                                                        buildJsonObject {
                                                            put("close", buildJsonObject {})
                                                            put("fork", buildJsonObject {})
                                                            put("list", buildJsonObject {})
                                                            put("resume", buildJsonObject {})
                                                        },
                                                    )
                                                },
                                            )
                                        },
                                    ),
                                )
                            "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_v1") }))
                            "session/prompt" -> {
                                val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                                send(sessionUpdateText(sid, "agent_message_chunk", "hi"))
                                send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                            "session/delete" -> {
                                acpDeleteCalls.incrementAndGet()
                                send(rpcError(id, -32601, "Method not found"))
                            }
                        }
                    }

                val session = backend.createSession(title = "V1 chat", directory = "/workspace/app")
                sendAndAwaitIdle(backend, session.id, PromptRequest(text = "hello"))
                assertTrue(runtime.storedMessages(session.id).isNotEmpty())

                // HTTP returning false must preserve local state and return false.
                assertFalse(backend.deleteSession(session.id))
                assertTrue(runtime.storedMessages(session.id).isNotEmpty())

                assertTrue(backend.deleteSession(session.id))
                assertEquals(0, acpDeleteCalls.get())
                val firstRequest = server.takeRequest()
                assertEquals("DELETE", firstRequest.method)
                assertTrue(firstRequest.path.orEmpty().startsWith("/session/ses_v1"))
                val secondRequest = server.takeRequest()
                assertEquals("DELETE", secondRequest.method)
                assertTrue(secondRequest.path.orEmpty().startsWith("/session/ses_v1"))
                assertTrue(runtime.storedMessages(session.id).isEmpty())
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `deleteSession uses ACP directly when initialize advertises sessionCapabilities delete`() =
        runBlocking {
            val acpDeleteCalls = AtomicInteger(0)
            val httpCalls = AtomicInteger(0)
            val unusedBridge =
                object : EphemeralOpenCodeHttpBridge {
                    override suspend fun <T> withClient(block: suspend (OpenCodeApi) -> T): T {
                        httpCalls.incrementAndGet()
                        error("HTTP bridge should not be called")
                    }

                    override suspend fun <T> beginAuthSession(block: suspend (OpenCodeApi) -> T): T = error("unused")

                    override suspend fun <T> finishAuthSession(block: suspend (OpenCodeApi) -> T): T = error("unused")

                    override suspend fun resetAuthSession() = Unit

                    override fun close() = Unit
                }

            val (backend, runtime) =
                createBackendWithRuntime(ephemeralHttp = unusedBridge) { method, id, params, send ->
                    when (method) {
                        "initialize" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        put("protocolVersion", 1)
                                        put(
                                            "agentCapabilities",
                                            buildJsonObject {
                                                put(
                                                    "sessionCapabilities",
                                                    buildJsonObject {
                                                        put("delete", buildJsonObject {})
                                                    },
                                                )
                                            },
                                        )
                                    },
                                ),
                            )
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_v2") }))
                        "session/prompt" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "agent_message_chunk", "hi"))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                        "session/delete" -> {
                            acpDeleteCalls.incrementAndGet()
                            send(rpcResult(id, buildJsonObject {}))
                        }
                    }
                }

            val session = backend.createSession(title = "V2 chat", directory = "/workspace/app")
            sendAndAwaitIdle(backend, session.id, PromptRequest(text = "hello"))
            assertTrue(runtime.storedMessages(session.id).isNotEmpty())

            assertTrue(backend.deleteSession(session.id))
            assertEquals(1, acpDeleteCalls.get())
            assertEquals(0, httpCalls.get())
            assertTrue(runtime.storedMessages(session.id).isEmpty())
        }

    @Test
    fun `deleteSession falls back on JSON-RPC method not found and caches unsupported capability`() =
        runBlocking {
            val acpDeleteCalls = AtomicInteger(0)
            val server = MockWebServer()
            server.enqueue(MockResponse().setResponseCode(200).setBody("true"))
            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"not found"}"""))
            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"not found"}"""))
            server.start()
            try {
                val (backend, runtime) =
                    createBackendWithRuntime(ephemeralHttp = mockBridge(server)) { method, id, params, send ->
                        when (method) {
                            "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                            "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_ghost") }))
                            "session/prompt" -> {
                                val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                                send(sessionUpdateText(sid, "agent_message_chunk", "hi"))
                                send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                            "session/delete" -> {
                                acpDeleteCalls.incrementAndGet()
                                send(rpcError(id, -32601, "Method not found"))
                            }
                        }
                    }

                val ghost = backend.createSession(title = "Ghost", directory = "/workspace/app")
                sendAndAwaitIdle(backend, ghost.id, PromptRequest(text = "hello"))
                assertTrue(runtime.storedMessages(ghost.id).isNotEmpty())

                assertTrue(backend.deleteSession("ses_first"))
                assertEquals(1, acpDeleteCalls.get())
                // Subsequent deletes skip ACP because -32601 marked session/delete unsupported.
                // HTTP 404 returns true and clears local state for a local ghost session...
                assertTrue(backend.deleteSession(ghost.id))
                assertTrue(runtime.storedMessages(ghost.id).isEmpty())
                // ...and returns false for an unknown session owned by another runtime.
                assertFalse(backend.deleteSession("ses_other_runtime"))
                assertEquals(1, acpDeleteCalls.get())
                assertEquals(3, server.requestCount)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `deleteSession handles ACP session not found by local state and propagates server errors`() =
        runBlocking {
            val (backend, runtime) =
                createBackendWithRuntime { method, id, params, send ->
                    when (method) {
                        "initialize" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        put("protocolVersion", 1)
                                        put(
                                            "agentCapabilities",
                                            buildJsonObject {
                                                put(
                                                    "sessionCapabilities",
                                                    buildJsonObject {
                                                        put("delete", buildJsonObject {})
                                                    },
                                                )
                                            },
                                        )
                                    },
                                ),
                            )
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_ghost") }))
                        "session/prompt" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "agent_message_chunk", "hi"))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                        "session/delete" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            when (sid) {
                                "ses_ghost", "ses_other_runtime" -> send(rpcError(id, -32000, "Session not found"))
                                else -> send(rpcError(id, -32000, "database locked"))
                            }
                        }
                    }
                }

            val ghost = backend.createSession(title = "Ghost", directory = "/workspace/app")
            sendAndAwaitIdle(backend, ghost.id, PromptRequest(text = "hello"))
            assertTrue(runtime.storedMessages(ghost.id).isNotEmpty())

            assertTrue(backend.deleteSession(ghost.id))
            assertTrue(runtime.storedMessages(ghost.id).isEmpty())
            assertFalse(backend.deleteSession("ses_other_runtime"))

            val failure = runCatching { backend.deleteSession("ses_locked") }.exceptionOrNull()
            assertTrue(failure is AcpRpcException)
        }

    private fun createBackend(
        onClientResponse: (JsonObject) -> Unit = {},
        onStdinLine: (String) -> Unit = {},
        beforeLaunch: suspend () -> Unit = {},
        handler: (method: String, id: JsonPrimitive?, params: JsonObject?, send: (JsonObject) -> Unit) -> Unit,
    ): LocalOpenCodeBackend =
        createBackendWithRuntime(
            onClientResponse = onClientResponse,
            onStdinLine = onStdinLine,
            beforeLaunch = beforeLaunch,
            handler = handler,
        ).first

    // One fake ACP child wired in place; splitting it would only spread the pipes across helpers.
    @Suppress("LongMethod")
    private fun createBackendWithRuntime(
        runtimeDir: File = temporaryFolder.newFolder(),
        onClientResponse: (JsonObject) -> Unit = {},
        onSpawn: ((closeStdout: () -> Unit) -> Unit)? = null,
        ephemeralHttp: EphemeralOpenCodeHttpBridge? = null,
        onStdinLine: (String) -> Unit = {},
        beforeLaunch: suspend () -> Unit = {},
        sessionLog: RuntimeSessionLog? = null,
        handler: (method: String, id: JsonPrimitive?, params: JsonObject?, send: (JsonObject) -> Unit) -> Unit,
    ): Pair<LocalOpenCodeBackend, LocalOpenCodeAcpRuntime> {
        val rootfs = File(runtimeDir, "environment/rootfs").apply { mkdirs() }
        val installed =
            LocalRuntimeInstaller.InstalledRuntime(
                metadata = LocalRuntimeMetadata(version = BUNDLED_OPENCODE_VERSION, installedAt = 123L),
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
                beforeLaunch = beforeLaunch,
                sessionLog = sessionLog,
                runLogDetails = { listOf("AndCode test") },
                ephemeralHttp =
                    ephemeralHttp
                        ?: DefaultEphemeralOpenCodeHttpBridge(
                            runtimeDirectory = runtimeDir,
                            installedRuntimeProvider = { installed },
                        ),
                processStarter = {
                    val clientToServerIn = PipedInputStream(64 * 1024)
                    val clientToServerOut = PipedOutputStream(clientToServerIn)
                    val serverToClientIn = PipedInputStream(64 * 1024)
                    val serverToClientOut = PipedOutputStream(serverToClientIn)
                    val alive = AtomicBoolean(true)
                    val writeLock = Any()
                    val stdin = LineRecordingOutputStream(clientToServerOut, onStdinLine)
                    onSpawn?.invoke {
                        // Close stdout without flipping `alive` early so `runtime.isProcessRunning()`
                        // remains true until `handleProcessEnded` actually processes EOF and tears
                        // down the active process handle.
                        runCatching { serverToClientOut.close() }
                    }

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
                        override val stdin: OutputStream = stdin
                        override val stdout: InputStream = serverToClientIn
                        override val pid: Long? = null
                        override val isAlive: Boolean get() = alive.get()
                        override val exitCode: Int? get() = if (alive.get()) null else 0

                        override fun destroy() {
                            alive.set(false)
                            runCatching { clientToServerOut.close() }
                            runCatching { serverToClientOut.close() }
                            thread.interrupt()
                        }
                    }
                },
            ).also(runtimes::add)

        return LocalOpenCodeBackend(acpRuntime = acpRuntime) to acpRuntime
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

    private fun rpcError(
        id: JsonPrimitive?,
        code: Int,
        message: String,
    ): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            if (id != null) put("id", id)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
        }

    private fun elicitationRequest(
        id: String,
        sessionId: String,
        fieldKey: String,
        title: String,
    ): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "elicitation/create")
            putJsonObject("params") {
                put("sessionId", sessionId)
                put("mode", "form")
                put("message", title)
                putJsonObject("requestedSchema") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject(fieldKey) {
                            put("type", "string")
                            put("title", title)
                        }
                    }
                }
            }
        }

    private fun modelConfigOption(
        providerId: String,
        modelId: String,
    ): JsonObject =
        buildJsonObject {
            put("id", "model")
            put("name", "Model")
            put("currentValue", "$providerId/$modelId")
            putJsonArray("options") {
                add(
                    buildJsonObject {
                        put("value", "$providerId/$modelId")
                        put("name", "${providerId.replaceFirstChar { it.uppercase() }} / $modelId")
                    },
                )
            }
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

    private fun remoteMessageJson(
        id: String,
        sessionId: String,
        role: String,
    ): String = """{"info":{"id":"$id","sessionID":"$sessionId","role":"$role","time":{"created":1}},"parts":[]}"""

    private fun usageUpdate(
        sessionId: String,
        used: Long,
        size: Long,
    ): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/update")
            putJsonObject("params") {
                put("sessionId", sessionId)
                putJsonObject("update") {
                    put("sessionUpdate", "usage_update")
                    put("used", used)
                    put("size", size)
                }
            }
        }

    private fun sessionUpdateText(
        sessionId: String,
        updateType: String,
        text: String,
    ): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/update")
            putJsonObject("params") {
                put("sessionId", sessionId)
                putJsonObject("update") {
                    put("sessionUpdate", updateType)
                    putJsonObject("content") {
                        put("type", "text")
                        put("text", text)
                    }
                }
            }
        }

    private companion object {
        /** The OpenCode the app bundles; the in-app updater can move a device to 2.x. */
        const val BUNDLED_OPENCODE_VERSION = "1.19.6"
        const val REQUEST_TIMEOUT_SECONDS = 5L
        const val NO_DIFF_TIMEOUT_MILLIS = 200L
    }
}
