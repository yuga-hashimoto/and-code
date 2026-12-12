package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.acp.AcpElicitationField
import com.yugahashimoto.andcode.core.acp.AcpElicitationMapper
import com.yugahashimoto.andcode.core.acp.AcpEventTranslator
import com.yugahashimoto.andcode.core.acp.AcpPermissionOption
import com.yugahashimoto.andcode.core.acp.AcpPromptBlock
import com.yugahashimoto.andcode.core.acp.AcpRpcException
import com.yugahashimoto.andcode.core.acp.AcpSessionUpdate
import com.yugahashimoto.andcode.core.acp.AcpStdioClient
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

internal data class AntigravityAcpTransport(
    val input: InputStream,
    val output: OutputStream,
    val isAlive: () -> Boolean,
    val close: () -> Unit,
)

internal data class AntigravityAcpTurnResult(
    val acpSessionId: String,
    val assistantMessage: OpenCodeMessage?,
    val finalText: String,
    val cancelled: Boolean,
)

/**
 * Drives a persistent `agy acp --stdio` process over JSON-RPC 2.0, multiplexing chat turns,
 * tool permission requests (`session/request_permission`), and interactive questions
 * (`elicitation/create`) into AndCode's [OpenCodeEvent] stream.
 */
@Suppress("TooManyFunctions")
internal class AntigravityAcpBridge(
    private val transportFactory: () -> AntigravityAcpTransport,
    private val onEvent: (OpenCodeEvent) -> Unit,
    private val clientVersion: String = DEFAULT_CLIENT_VERSION,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectionLock = Mutex()
    private val connection = AtomicReference<ActiveConnection?>(null)
    private val appToAcp = ConcurrentHashMap<String, String>()
    private val acpToApp = ConcurrentHashMap<String, String>()
    private val sessionModes = ConcurrentHashMap<String, AntigravityPermissionMode>()
    private val activeTurns = ConcurrentHashMap<String, TurnAccumulator>()
    private val pendingPermissions = ConcurrentHashMap<String, PendingPermission>()
    private val pendingQuestions = ConcurrentHashMap<String, PendingQuestion>()
    private val inFlightSessions = ConcurrentHashMap.newKeySet<String>()

    fun hasActiveTurns(): Boolean = inFlightSessions.isNotEmpty()

    fun pendingQuestions(): List<QuestionRequest> = pendingQuestions.values.map { it.request }

    suspend fun sendTurn(
        appSessionId: String,
        workingDirectory: String,
        existingConversationId: String?,
        promptText: String,
        attachments: List<PromptAttachment>,
        model: String?,
        variant: String?,
        permissionMode: AntigravityPermissionMode,
    ): AntigravityAcpTurnResult {
        sessionModes[appSessionId] = permissionMode
        val active = ensureConnected()
        val acpSessionId = ensureSession(active, appSessionId, workingDirectory, existingConversationId)
        configureSession(active.client, acpSessionId, model, variant, permissionMode)

        val messageId = "$appSessionId-assistant-${System.currentTimeMillis()}"
        val accumulator = TurnAccumulator(messageId, appSessionId, model)
        activeTurns[appSessionId] = accumulator
        inFlightSessions += appSessionId
        active.translator.beginTurn(acpSessionId).forEach { event ->
            onEvent(remapSessionId(event, acpSessionId, appSessionId))
        }

        return try {
            val blocks = buildPromptBlocks(promptText, attachments)
            val result = active.client.prompt(acpSessionId, blocks)
            active.translator.endTurn(acpSessionId)
            val assistantMessage = accumulator.buildMessage()
            val text = assistantMessage?.parts?.filter { it.type == "text" }?.joinToString("") { it.text.orEmpty() }.orEmpty()
            AntigravityAcpTurnResult(
                acpSessionId = acpSessionId,
                assistantMessage = assistantMessage,
                finalText = text,
                cancelled = result.stopReason.equals("cancelled", ignoreCase = true),
            )
        } finally {
            inFlightSessions -= appSessionId
            activeTurns.remove(appSessionId, accumulator)
            dropPendingForSession(appSessionId)
        }
    }

    suspend fun cancel(appSessionId: String) {
        dropPendingForSession(appSessionId)
        val active = connection.get() ?: return
        val acpSessionId = appToAcp[appSessionId] ?: return
        runCatching { active.client.cancel(acpSessionId) }
    }

    suspend fun respondPermission(
        permissionId: String,
        response: PermissionResponse,
        remember: Boolean,
    ): Boolean {
        // Kept until the reply is written, so a failed write can be retried from the same card.
        val pending = pendingPermissions[permissionId] ?: return false
        val optionId = AcpElicitationMapper.selectPermissionOptionId(pending.options, response, remember)
        val sent = runCatching { pending.client.respondPermission(pending.requestId, optionId) }.isSuccess
        if (sent && pendingPermissions.remove(permissionId, pending)) {
            onEvent(OpenCodeEvent.PermissionReplied(pending.appSessionId, permissionId))
        }
        return sent
    }

    suspend fun answerQuestion(
        requestId: String,
        answers: List<List<String>>,
    ): Boolean {
        val pending = pendingQuestions[requestId] ?: return false
        val content = AcpElicitationMapper.buildResponseContent(pending.fields, answers)
        val sent = runCatching { pending.client.respondElicitation(pending.requestId, "accept", content) }.isSuccess
        if (sent) pendingQuestions.remove(requestId, pending)
        return sent
    }

    suspend fun rejectQuestion(requestId: String): Boolean {
        val pending = pendingQuestions[requestId] ?: return false
        val sent = runCatching { pending.client.respondElicitation(pending.requestId, "cancel") }.isSuccess
        if (sent) pendingQuestions.remove(requestId, pending)
        return sent
    }

    fun forgetSession(appSessionId: String) {
        val acpId = appToAcp.remove(appSessionId)
        if (acpId != null) acpToApp.remove(acpId)
        sessionModes.remove(appSessionId)
        dropPendingForSession(appSessionId)
    }

    fun close() {
        val active = connection.getAndSet(null) ?: return
        teardown(active)
    }

    private suspend fun ensureConnected(): ActiveConnection {
        connection.get()?.takeIf { it.transport.isAlive() }?.let { return it }
        return connectionLock.withLock {
            connection.get()?.takeIf { it.transport.isAlive() }?.let { return it }
            connection.getAndSet(null)?.let(::teardown)
            val transport = transportFactory()
            val translator = AcpEventTranslator()
            val activeRef = AtomicReference<ActiveConnection?>(null)
            val clientRef = AtomicReference<AcpStdioClient?>(null)
            val client =
                AcpStdioClient(
                    output = transport.output,
                    onSessionUpdate = { update -> handleSessionUpdate(translator, update) },
                    onPermissionRequest = { reqId, params ->
                        clientRef.get()?.let { handlePermissionRequest(it, translator, reqId, params) }
                    },
                    onElicitationRequest = { reqId, params ->
                        clientRef.get()?.let { handleElicitationRequest(it, reqId, params) }
                    },
                    onReaderFailure = { activeRef.get()?.let(::handleDisconnect) },
                )
            clientRef.set(client)
            val readerJob = client.startReader(scope, transport.input)
            readerJob.invokeOnCompletion { activeRef.get()?.let(::handleDisconnect) }
            runCatching { client.initialize(clientVersion) }.getOrElse { error ->
                client.close(error)
                runCatching { transport.close() }
                throw error
            }
            ActiveConnection(transport, client, translator, readerJob).also { active ->
                activeRef.set(active)
                connection.set(active)
                if (!readerJob.isActive) handleDisconnect(active)
            }
        }
    }

    private suspend fun ensureSession(
        active: ActiveConnection,
        appSessionId: String,
        workingDirectory: String,
        existingConversationId: String?,
    ): String {
        appToAcp[appSessionId]?.let { return it }
        val resolvedId =
            if (!existingConversationId.isNullOrBlank()) {
                try {
                    active.client.resumeSession(existingConversationId, workingDirectory)
                    existingConversationId
                } catch (_: AcpRpcException) {
                    active.client.newSession(workingDirectory).sessionId
                }
            } else {
                active.client.newSession(workingDirectory).sessionId
            }
        appToAcp[appSessionId] = resolvedId
        acpToApp[resolvedId] = appSessionId
        return resolvedId
    }

    private suspend fun configureSession(
        client: AcpStdioClient,
        acpSessionId: String,
        model: String?,
        variant: String?,
        permissionMode: AntigravityPermissionMode,
    ) {
        setMode(client, acpSessionId, permissionMode)
        val normalizedModel = model?.trim()?.takeIf { it.isNotEmpty() && it != "default" }
        if (normalizedModel != null) {
            val parsed = AntigravityModels.parse(normalizedModel).firstOrNull()
            val baseModel = parsed?.base ?: normalizedModel
            val effort = variant?.takeIf { it.isNotBlank() } ?: parsed?.variant
            client.setConfigOption(acpSessionId, CONFIG_MODEL, baseModel)
            if (effort != null) {
                client.setConfigOption(acpSessionId, CONFIG_THOUGHT_LEVEL, effort)
            }
        }
    }

    /**
     * `agy` refuses its "auto" mode where its OS terminal sandbox is unavailable, as in the PRoot
     * runtime (#699). Full access then runs in "accept-edits", and [handlePermissionRequest] approves
     * every remaining permission request for the session, so the user still gets full access.
     */
    private suspend fun setMode(
        client: AcpStdioClient,
        acpSessionId: String,
        permissionMode: AntigravityPermissionMode,
    ) {
        try {
            client.setConfigOption(acpSessionId, CONFIG_MODE, permissionMode.acpModeId)
        } catch (error: AcpRpcException) {
            if (permissionMode != AntigravityPermissionMode.FULL_ACCESS) throw error
            client.setConfigOption(acpSessionId, CONFIG_MODE, AntigravityPermissionMode.ACCEPT_EDITS.acpModeId)
        }
    }

    private fun handleSessionUpdate(
        translator: AcpEventTranslator,
        update: AcpSessionUpdate,
    ) {
        val appSessionId = acpToApp[update.sessionId] ?: update.sessionId
        val accumulator = activeTurns[appSessionId]
        translator.translateUpdate(update).forEach { rawEvent ->
            val mapped = remapSessionId(rawEvent, update.sessionId, appSessionId)
            val normalized =
                if (mapped is OpenCodeEvent.MessagePartUpdated && accumulator != null) {
                    val part = mapped.part.copy(sessionId = appSessionId, messageId = accumulator.messageId)
                    accumulator.upsertPart(part)
                    OpenCodeEvent.MessagePartUpdated(part)
                } else {
                    mapped
                }
            onEvent(normalized)
        }
    }

    private fun handlePermissionRequest(
        client: AcpStdioClient,
        translator: AcpEventTranslator,
        requestId: JsonPrimitive,
        params: JsonObject?,
    ) {
        val options = AcpElicitationMapper.parsePermissionOptions(params)
        val rawEvent = translator.translatePermissionRequest(requestId, params)
        if (rawEvent == null) {
            scope.launch { runCatching { client.respondPermission(requestId, null) } }
            return
        }
        val acpSessionId = rawEvent.request.sessionId
        val appSessionId = acpToApp[acpSessionId] ?: acpSessionId
        if (sessionModes[appSessionId] == AntigravityPermissionMode.FULL_ACCESS) {
            translator.takePermissionRequestId(rawEvent.request.id)
            val allowId = AcpElicitationMapper.selectPermissionOptionId(options, PermissionResponse.ONCE, false)
            scope.launch { runCatching { client.respondPermission(requestId, allowId) } }
            return
        }
        val request = rawEvent.request.copy(sessionId = appSessionId)
        pendingPermissions[request.id] = PendingPermission(requestId, appSessionId, options, client)
        onEvent(OpenCodeEvent.PermissionAsked(request))
    }

    private fun handleElicitationRequest(
        client: AcpStdioClient,
        requestId: JsonPrimitive,
        params: JsonObject?,
    ) {
        val acpSessionId = (params?.get("sessionId") as? JsonPrimitive)?.content
        val appSessionId = acpSessionId?.let { acpToApp[it] ?: it }
        val parsed = AcpElicitationMapper.parseElicitation(requestId, params, appSessionId)
        if (parsed == null) {
            scope.launch { runCatching { client.respondElicitation(requestId, "decline") } }
            return
        }
        pendingQuestions[parsed.questionRequest.id] =
            PendingQuestion(
                requestId = requestId,
                appSessionId = parsed.questionRequest.sessionId,
                request = parsed.questionRequest,
                fields = parsed.fields,
                client = client,
            )
        onEvent(OpenCodeEvent.QuestionAsked(parsed.questionRequest))
    }

    private fun handleDisconnect(expected: ActiveConnection) {
        if (connection.compareAndSet(expected, null)) {
            teardown(expected)
        }
    }

    private fun teardown(active: ActiveConnection) {
        active.client.close()
        active.readerJob.cancel()
        runCatching { active.transport.close() }
        appToAcp.clear()
        acpToApp.clear()
        pendingPermissions.keys.toList().forEach { id ->
            pendingPermissions.remove(id)?.let { pending ->
                onEvent(OpenCodeEvent.PermissionReplied(pending.appSessionId, id))
            }
        }
        pendingQuestions.clear()
    }

    private fun dropPendingForSession(appSessionId: String) {
        pendingPermissions.entries.filter { it.value.appSessionId == appSessionId }.forEach { (id, pending) ->
            if (pendingPermissions.remove(id, pending)) {
                onEvent(OpenCodeEvent.PermissionReplied(appSessionId, id))
            }
        }
        pendingQuestions.entries.filter { it.value.appSessionId == appSessionId }.forEach { (id, pending) ->
            pendingQuestions.remove(id, pending)
        }
    }

    private fun buildPromptBlocks(
        promptText: String,
        attachments: List<PromptAttachment>,
    ): List<AcpPromptBlock> =
        buildList {
            if (promptText.isNotBlank()) add(AcpPromptBlock(type = "text", text = promptText))
            attachments.forEach { attachment ->
                if (attachment.mime.startsWith("image/") && attachment.url.startsWith("data:")) {
                    val base64 = attachment.url.substringAfter("base64,", "")
                    if (base64.isNotEmpty()) {
                        add(AcpPromptBlock(type = "image", data = base64, mimeType = attachment.mime))
                    }
                }
            }
            if (isEmpty()) add(AcpPromptBlock(type = "text", text = promptText))
        }

    private fun remapSessionId(
        event: OpenCodeEvent,
        acpSessionId: String,
        appSessionId: String,
    ): OpenCodeEvent {
        if (acpSessionId == appSessionId) return event
        return when (event) {
            is OpenCodeEvent.MessageUpdated -> event.copy(info = event.info.copy(sessionId = appSessionId))
            is OpenCodeEvent.MessagePartUpdated -> event.copy(part = event.part.copy(sessionId = appSessionId))
            is OpenCodeEvent.PermissionAsked -> event.copy(request = event.request.copy(sessionId = appSessionId))
            is OpenCodeEvent.SessionIdle -> event.copy(sessionId = appSessionId)
            else -> event
        }
    }

    private data class ActiveConnection(
        val transport: AntigravityAcpTransport,
        val client: AcpStdioClient,
        val translator: AcpEventTranslator,
        val readerJob: Job,
    )

    private data class PendingPermission(
        val requestId: JsonPrimitive,
        val appSessionId: String,
        val options: List<AcpPermissionOption>,
        val client: AcpStdioClient,
    )

    private data class PendingQuestion(
        val requestId: JsonPrimitive,
        val appSessionId: String,
        val request: QuestionRequest,
        val fields: List<AcpElicitationField>,
        val client: AcpStdioClient,
    )

    private class TurnAccumulator(
        val messageId: String,
        private val sessionId: String,
        private val model: String?,
    ) {
        private val startedAt = System.currentTimeMillis()
        private val parts = LinkedHashMap<String, OpenCodePart>()

        @Synchronized
        fun upsertPart(part: OpenCodePart) {
            val key = part.id ?: "part-${parts.size}"
            parts[key] = part
        }

        @Synchronized
        fun buildMessage(): OpenCodeMessage? {
            if (parts.isEmpty()) return null
            val now = System.currentTimeMillis()
            return OpenCodeMessage(
                info =
                    OpenCodeMessageInfo(
                        id = messageId,
                        sessionId = sessionId,
                        role = "assistant",
                        time = OpenCodeTime(startedAt, now, now),
                        model = model?.let { OpenCodeModelReference(AntigravityModels.PROVIDER_ID, it) },
                        agent = "antigravity",
                    ),
                parts = parts.values.toList(),
            )
        }
    }

    private companion object {
        const val DEFAULT_CLIENT_VERSION = "dev"
        const val CONFIG_MODE = "mode"
        const val CONFIG_MODEL = "model"
        const val CONFIG_THOUGHT_LEVEL = "thought_level"
    }
}
