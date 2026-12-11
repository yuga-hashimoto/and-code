package com.yugahashimoto.andcode.core.acp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.EOFException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class AcpRpcException(
    val code: Int,
    override val message: String,
) : IllegalStateException("ACP JSON-RPC error $code: $message")

/**
 * Bidirectional JSON-RPC 2.0 over stdio client for ACP-compliant coding agent CLIs.
 *
 * Outbound requests are serialized through [writeLock] and correlated by monotonic request id.
 * Inbound stdout lines are read on [Dispatchers.IO] by [startReader], completing pending calls,
 * dispatching `session/update` notifications, and forwarding `session/request_permission` prompts.
 *
 * Stop the client with [close], which also closes the input. Cancelling the reader's job alone does
 * not interrupt a `readLine()` that is waiting on a quiet agent.
 */
class AcpStdioClient(
    private val output: OutputStream,
    private val codec: AcpProtocolCodec = AcpProtocolCodec(),
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val onSessionUpdate: (AcpSessionUpdate) -> Unit = {},
    private val onPermissionRequest: (requestId: JsonPrimitive, params: JsonObject?) -> Unit = { _, _ -> },
    private val onElicitationRequest: (requestId: JsonPrimitive, params: JsonObject?) -> Unit = { _, _ -> },
    private val onReaderFailure: (Throwable) -> Unit = {},
) {
    private val nextId = AtomicLong(1L)
    private val writeLock = Mutex()
    private val closed = AtomicBoolean(false)
    private val readerStarted = AtomicBoolean(false)
    private val closeCause = AtomicReference<Throwable?>(null)
    private val activeInput = AtomicReference<InputStream?>(null)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonElement?>>()

    fun startReader(
        scope: CoroutineScope,
        input: InputStream,
    ): Job {
        check(!closed.get()) { "ACP client is closed" }
        check(readerStarted.compareAndSet(false, true)) { "ACP reader already started" }
        activeInput.set(input)
        return scope.launch(Dispatchers.IO) {
            var exitCause: Throwable = EOFException("ACP agent stdout closed")
            try {
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
                    while (isActive && !closed.get()) {
                        val line = reader.readLine() ?: break
                        dispatchLineSafely(scope, line)
                    }
                }
            } catch (cancel: CancellationException) {
                exitCause = cancel
                throw cancel
            } catch (error: Throwable) {
                exitCause = error
                if (!closed.get()) onReaderFailure(error)
            } finally {
                close(exitCause)
            }
        }
    }

    suspend fun initialize(clientVersion: String): AcpInitializeResult {
        val result = sendRequest { id -> codec.encodeInitialize(id, clientVersion) }
        return result?.let { json.decodeFromJsonElement<AcpInitializeResult>(it) } ?: AcpInitializeResult()
    }

    suspend fun newSession(
        cwd: String,
        mcpServers: List<JsonObject> = emptyList(),
    ): AcpNewSessionResult {
        val result = sendRequest { id -> codec.encodeNewSession(id, cwd, mcpServers) }
        requireNotNull(result) { "ACP session/new returned null result" }
        return json.decodeFromJsonElement(result)
    }

    suspend fun resumeSession(
        sessionId: String,
        cwd: String,
        mcpServers: List<JsonObject> = emptyList(),
    ) {
        sendRequest { id -> codec.encodeResumeSession(id, sessionId, cwd, mcpServers) }
    }

    suspend fun setConfigOption(
        sessionId: String,
        configId: String,
        value: String,
    ) {
        sendRequest { id -> codec.encodeSetConfigOption(id, sessionId, configId, value) }
    }

    suspend fun prompt(
        sessionId: String,
        text: String,
    ): AcpPromptResult = prompt(sessionId, listOf(AcpPromptBlock(text = text)))

    suspend fun prompt(
        sessionId: String,
        blocks: List<AcpPromptBlock>,
    ): AcpPromptResult {
        val result = sendRequest { id -> codec.encodePromptBlocks(id, sessionId, blocks) }
        return result?.let { json.decodeFromJsonElement<AcpPromptResult>(it) } ?: AcpPromptResult()
    }

    suspend fun cancel(sessionId: String) {
        writeLine(codec.encodeCancel(sessionId))
    }

    suspend fun respondPermission(
        requestId: JsonPrimitive,
        optionId: String?,
    ) {
        writeLine(codec.encodePermissionResponse(requestId, optionId))
    }

    suspend fun respondElicitation(
        requestId: JsonPrimitive,
        action: String,
        content: JsonObject? = null,
    ) {
        writeLine(codec.encodeElicitationResponse(requestId, action, content))
    }

    fun close(cause: Throwable = EOFException("ACP client closed")) {
        if (closed.compareAndSet(false, true)) {
            closeCause.set(cause)
            failAllPending(cause)
            runCatching { output.close() }
            runCatching { activeInput.getAndSet(null)?.close() }
        }
    }

    private suspend fun sendRequest(encode: (Long) -> String): JsonElement? {
        check(!closed.get()) { "ACP client is closed" }
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<JsonElement?>()
        pending[id] = deferred
        if (closed.get()) {
            pending.remove(id, deferred)
            throw IllegalStateException("ACP client is closed", closeCause.get())
        }
        try {
            writeLine(encode(id))
            return deferred.await()
        } finally {
            pending.remove(id, deferred)
        }
    }

    private suspend fun writeLine(line: String) {
        withContext(Dispatchers.IO) {
            writeLock.withLock {
                check(!closed.get()) { "ACP client is closed" }
                output.write(line.toByteArray(Charsets.UTF_8))
                output.write(NEWLINE_BYTES)
                output.flush()
            }
        }
    }

    private fun dispatchLineSafely(
        scope: CoroutineScope,
        line: String,
    ) {
        try {
            handleLine(scope, line)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            onReaderFailure(error)
        }
    }

    private fun handleLine(
        scope: CoroutineScope,
        line: String,
    ) {
        when (val frame = codec.decodeLine(line) ?: return) {
            is AcpInboundFrame.Response -> completeResponse(frame)
            is AcpInboundFrame.Notification -> handleNotification(frame)
            is AcpInboundFrame.ServerRequest -> handleServerRequest(scope, frame)
        }
    }

    private fun completeResponse(frame: AcpInboundFrame.Response) {
        val deferred = pending.remove(frame.id) ?: return
        val error = frame.error
        if (error != null) {
            deferred.completeExceptionally(AcpRpcException(error.code, error.message))
        } else {
            deferred.complete(frame.result)
        }
    }

    private fun handleNotification(frame: AcpInboundFrame.Notification) {
        if (frame.method != AcpProtocolCodec.METHOD_SESSION_UPDATE) return
        val params = frame.params ?: return
        val update = codec.parseSessionUpdate(params) ?: return
        onSessionUpdate(update)
    }

    private fun handleServerRequest(
        scope: CoroutineScope,
        frame: AcpInboundFrame.ServerRequest,
    ) {
        when (frame.method) {
            AcpProtocolCodec.METHOD_SESSION_REQUEST_PERMISSION ->
                onPermissionRequest(frame.id, frame.params)
            AcpProtocolCodec.METHOD_ELICITATION_CREATE ->
                onElicitationRequest(frame.id, frame.params)
            else ->
                scope.launch(Dispatchers.IO) {
                    runCatching { writeLine(encodeMethodNotFound(frame.id, frame.method)) }
                }
        }
    }

    private fun encodeMethodNotFound(
        id: JsonPrimitive,
        method: String,
    ): String {
        val payload =
            buildJsonObject {
                put("jsonrpc", ACP_JSONRPC_VERSION)
                put("id", id)
                put(
                    "error",
                    buildJsonObject {
                        put("code", JSON_RPC_METHOD_NOT_FOUND)
                        put("message", "Method not supported by client: $method")
                    },
                )
            }
        return json.encodeToString(JsonObject.serializer(), payload)
    }

    private fun failAllPending(cause: Throwable) {
        val ids = pending.keys.toList()
        ids.forEach { id ->
            pending.remove(id)?.completeExceptionally(cause)
        }
    }

    private companion object {
        private const val JSON_RPC_METHOD_NOT_FOUND = -32601
        private val NEWLINE_BYTES = "\n".toByteArray(Charsets.UTF_8)
    }
}
