package com.yugahashimoto.andcode.core.acp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Encodes outbound ACP JSON-RPC 2.0 requests/notifications and decodes inbound stdout lines.
 */
@Suppress("TooManyFunctions")
class AcpProtocolCodec(
    private val json: Json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        },
) {
    fun encodeInitialize(
        id: Long,
        clientVersion: String,
        supportsElicitationForm: Boolean = false,
    ): String =
        encodeRequest(
            id = id,
            method = METHOD_INITIALIZE,
            params =
                json.encodeToJsonElement(
                    AcpInitializeParams(
                        clientCapabilities =
                            AcpClientCapabilities(
                                elicitation = if (supportsElicitationForm) AcpElicitationCapabilities() else null,
                            ),
                        clientInfo = AcpClientInfo(version = clientVersion),
                    ),
                ),
        )

    fun encodeNewSession(
        id: Long,
        cwd: String,
        mcpServers: List<JsonObject> = emptyList(),
    ): String =
        encodeRequest(
            id = id,
            method = METHOD_SESSION_NEW,
            params = json.encodeToJsonElement(AcpNewSessionParams(cwd = cwd, mcpServers = mcpServers)),
        )

    fun encodeListSessions(
        id: Long,
        cwd: String? = null,
        cursor: String? = null,
    ): String =
        encodeRequest(
            id = id,
            method = METHOD_SESSION_LIST,
            params = json.encodeToJsonElement(AcpSessionListParams(cwd = cwd, cursor = cursor)),
        )

    fun encodeLoadSession(
        id: Long,
        sessionId: String,
        cwd: String,
        mcpServers: List<JsonObject> = emptyList(),
    ): String =
        encodeRequest(
            id = id,
            method = METHOD_SESSION_LOAD,
            params = json.encodeToJsonElement(AcpLoadSessionParams(sessionId = sessionId, cwd = cwd, mcpServers = mcpServers)),
        )

    fun encodeResumeSession(
        id: Long,
        sessionId: String,
        cwd: String,
        mcpServers: List<JsonObject> = emptyList(),
    ): String =
        encodeRequest(
            id = id,
            method = METHOD_SESSION_RESUME,
            params = json.encodeToJsonElement(AcpResumeSessionParams(sessionId = sessionId, cwd = cwd, mcpServers = mcpServers)),
        )

    fun encodeForkSession(
        id: Long,
        sessionId: String,
        cwd: String,
        mcpServers: List<JsonObject> = emptyList(),
    ): String =
        encodeRequest(
            id = id,
            method = METHOD_SESSION_FORK,
            params = json.encodeToJsonElement(AcpForkSessionParams(sessionId = sessionId, cwd = cwd, mcpServers = mcpServers)),
        )

    fun encodeCloseSession(
        id: Long,
        sessionId: String,
    ): String =
        encodeRequest(
            id = id,
            method = METHOD_SESSION_CLOSE,
            params = json.encodeToJsonElement(AcpSessionIdParams(sessionId = sessionId)),
        )

    fun encodeDeleteSession(
        id: Long,
        sessionId: String,
    ): String =
        encodeRequest(
            id = id,
            method = METHOD_SESSION_DELETE,
            params = json.encodeToJsonElement(AcpSessionIdParams(sessionId = sessionId)),
        )

    fun encodeSetConfigOption(
        id: Long,
        sessionId: String,
        configId: String,
        value: String,
    ): String =
        encodeRequest(
            id = id,
            method = METHOD_SESSION_SET_CONFIG_OPTION,
            params =
                json.encodeToJsonElement(
                    AcpSetConfigOptionParams(sessionId = sessionId, configId = configId, value = value),
                ),
        )

    fun encodeSetMode(
        id: Long,
        sessionId: String,
        modeId: String,
    ): String =
        encodeRequest(
            id = id,
            method = METHOD_SESSION_SET_MODE,
            params = json.encodeToJsonElement(AcpSetModeParams(sessionId = sessionId, modeId = modeId)),
        )

    fun encodePrompt(
        id: Long,
        sessionId: String,
        text: String,
    ): String = encodePromptBlocks(id, sessionId, listOf(AcpPromptBlock(text = text)))

    fun encodePromptBlocks(
        id: Long,
        sessionId: String,
        blocks: List<AcpPromptBlock>,
    ): String =
        encodeRequest(
            id = id,
            method = METHOD_SESSION_PROMPT,
            params = json.encodeToJsonElement(AcpPromptParams(sessionId = sessionId, prompt = blocks)),
        )

    fun encodeRawPromptBlocks(
        id: Long,
        sessionId: String,
        blocks: List<JsonObject>,
    ): String =
        encodeRequest(
            id = id,
            method = METHOD_SESSION_PROMPT,
            params =
                buildJsonObject {
                    put("sessionId", sessionId)
                    put("prompt", buildJsonArray { blocks.forEach(::add) })
                },
        )

    fun encodeCancel(sessionId: String): String {
        val payload =
            buildJsonObject {
                put(KEY_JSONRPC, ACP_JSONRPC_VERSION)
                put(KEY_METHOD, METHOD_SESSION_CANCEL)
                put(KEY_PARAMS, json.encodeToJsonElement(AcpCancelParams(sessionId = sessionId)))
            }
        return json.encodeToString(JsonObject.serializer(), payload)
    }

    fun encodePermissionResponse(
        id: JsonPrimitive,
        optionId: String?,
    ): String {
        val outcome =
            if (optionId != null) {
                AcpPermissionOutcome(outcome = "selected", optionId = optionId)
            } else {
                AcpPermissionOutcome(outcome = "cancelled")
            }
        val payload =
            buildJsonObject {
                put(KEY_JSONRPC, ACP_JSONRPC_VERSION)
                put(KEY_ID, id)
                put(KEY_RESULT, json.encodeToJsonElement(AcpPermissionResponseResult(outcome = outcome)))
            }
        return json.encodeToString(JsonObject.serializer(), payload)
    }

    fun encodeElicitationResponse(
        id: JsonPrimitive,
        action: String,
        content: JsonObject? = null,
    ): String {
        val payload =
            buildJsonObject {
                put(KEY_JSONRPC, ACP_JSONRPC_VERSION)
                put(KEY_ID, id)
                put(KEY_RESULT, json.encodeToJsonElement(AcpElicitationResponseResult(action = action, content = content)))
            }
        return json.encodeToString(JsonObject.serializer(), payload)
    }

    fun decodeLine(line: String): AcpInboundFrame? {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
        val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
        val rawId = (obj[KEY_ID] as? JsonPrimitive)?.takeUnless { it is JsonNull }
        // Replies to our own requests carry the numeric ids we sent.
        val id = rawId?.longOrNull
        val method = obj.string(KEY_METHOD)

        return when {
            rawId != null && method != null ->
                AcpInboundFrame.ServerRequest(
                    id = rawId,
                    method = method,
                    params = obj[KEY_PARAMS] as? JsonObject,
                )

            id != null -> {
                val error =
                    obj["error"]?.let { errEl ->
                        runCatching { json.decodeFromJsonElement<AcpRpcError>(errEl) }.getOrNull()
                    }
                AcpInboundFrame.Response(id = id, result = obj[KEY_RESULT], error = error)
            }

            method != null ->
                AcpInboundFrame.Notification(
                    method = method,
                    params = obj[KEY_PARAMS] as? JsonObject,
                )

            else -> null
        }
    }

    fun parseSessionUpdate(params: JsonObject): AcpSessionUpdate? {
        val sessionId = params.string("sessionId")
        val update = params["update"] as? JsonObject
        val type = update?.string("sessionUpdate")
        if (sessionId == null || update == null || type == null) return null

        return when (type) {
            "user_message_chunk" ->
                extractChunkText(update)?.let { AcpSessionUpdate.UserMessageChunk(sessionId, it) }

            "agent_message_chunk" ->
                extractChunkText(update)?.let { AcpSessionUpdate.AgentMessageChunk(sessionId, it) }

            "agent_thought_chunk" ->
                extractChunkText(update)?.let { AcpSessionUpdate.AgentThoughtChunk(sessionId, it) }

            "tool_call" -> parseToolCall(sessionId, update)
            "tool_call_update" -> parseToolCallUpdate(sessionId, update)
            else -> parseSessionMetadataUpdate(sessionId, type, update)
        }
    }

    private fun parseSessionMetadataUpdate(
        sessionId: String,
        type: String,
        update: JsonObject,
    ): AcpSessionUpdate? =
        when (type) {
            "current_mode_update" ->
                update.string("currentModeId")?.let { AcpSessionUpdate.ModeChanged(sessionId, it) }
            "config_option_update" -> parseConfigOptionUpdate(sessionId, update)
            "available_commands_update" -> parseAvailableCommandsUpdate(sessionId, update)
            "plan" -> parsePlan(sessionId, update)
            "session_info_update" -> parseSessionInfoUpdate(sessionId, update)
            "usage_update" -> parseUsageUpdate(sessionId, update)
            else -> AcpSessionUpdate.Unknown(sessionId = sessionId, updateType = type)
        }

    private fun parseToolCall(
        sessionId: String,
        update: JsonObject,
    ): AcpSessionUpdate.ToolCall? {
        val toolCallId = update.string("toolCallId") ?: return null
        return AcpSessionUpdate.ToolCall(
            sessionId = sessionId,
            toolCallId = toolCallId,
            title = update.string(KEY_TITLE).orEmpty(),
            status = update.string("status") ?: "pending",
            kind = update.string("kind"),
            rawInput = extractToolInput(update),
            rawOutput = extractToolOutput(update),
        )
    }

    private fun parseToolCallUpdate(
        sessionId: String,
        update: JsonObject,
    ): AcpSessionUpdate.ToolCallUpdate? {
        val toolCallId = update.string("toolCallId") ?: return null
        return AcpSessionUpdate.ToolCallUpdate(
            sessionId = sessionId,
            toolCallId = toolCallId,
            status = update.string("status"),
            title = update.string(KEY_TITLE),
            rawInput = extractToolInput(update),
            rawOutput = extractToolOutput(update),
            kind = update.string("kind"),
        )
    }

    private fun parseConfigOptionUpdate(
        sessionId: String,
        update: JsonObject,
    ): AcpSessionUpdate.ConfigOptionUpdate? {
        val rawOptions = update["configOptions"] as? JsonArray ?: return null
        val options =
            rawOptions.mapNotNull { el ->
                runCatching { json.decodeFromJsonElement<AcpConfigOption>(el) }.getOrNull()
            }
        return AcpSessionUpdate.ConfigOptionUpdate(sessionId = sessionId, configOptions = options)
    }

    private fun parseAvailableCommandsUpdate(
        sessionId: String,
        update: JsonObject,
    ): AcpSessionUpdate.AvailableCommandsUpdate? {
        val rawCommands = update["availableCommands"] as? JsonArray ?: return null
        val commands =
            rawCommands.mapNotNull { el ->
                runCatching { json.decodeFromJsonElement<AcpAvailableCommand>(el) }.getOrNull()
            }
        return AcpSessionUpdate.AvailableCommandsUpdate(sessionId = sessionId, commands = commands)
    }

    private fun parsePlan(
        sessionId: String,
        update: JsonObject,
    ): AcpSessionUpdate.Plan? {
        val rawEntries = update["entries"] as? JsonArray ?: return null
        val entries =
            rawEntries.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val content = obj.string("content")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                AcpPlanEntry(
                    content = content,
                    status = obj.string("status")?.takeIf(String::isNotBlank) ?: "pending",
                    priority = obj.string("priority")?.takeIf(String::isNotBlank) ?: "medium",
                )
            }
        return AcpSessionUpdate.Plan(sessionId = sessionId, entries = entries)
    }

    private fun parseUsageUpdate(
        sessionId: String,
        update: JsonObject,
    ): AcpSessionUpdate.UsageUpdate {
        val used = (update["used"] as? JsonPrimitive)?.longOrNull ?: 0L
        val size = (update["size"] as? JsonPrimitive)?.longOrNull ?: 0L
        val costUsd = ((update["cost"] as? JsonObject)?.get("amount") as? JsonPrimitive)?.doubleOrNull
        return AcpSessionUpdate.UsageUpdate(sessionId = sessionId, used = used, size = size, costUsd = costUsd)
    }

    private fun extractToolInput(update: JsonObject): JsonElement? =
        (update["rawInput"] ?: update["input"] ?: update["args"])?.takeUnless { it is JsonNull }

    private fun extractToolOutput(update: JsonObject): JsonElement? {
        val direct = (update["rawOutput"] ?: update["output"] ?: update[KEY_RESULT])?.takeUnless { it is JsonNull }
        if (direct != null) return direct
        val contentItems = update[KEY_CONTENT] as? kotlinx.serialization.json.JsonArray ?: return null
        val texts =
            contentItems.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val inner = obj[KEY_CONTENT] as? JsonObject
                inner?.string(KEY_TEXT) ?: obj.string(KEY_TEXT)
            }
        return texts.takeIf { it.isNotEmpty() }?.joinToString("\n")?.let(::JsonPrimitive)
    }

    private fun parseSessionInfoUpdate(
        sessionId: String,
        update: JsonObject,
    ): AcpSessionUpdate.SessionInfoUpdate {
        val title = update.string(KEY_TITLE)
        val meta = update["_meta"] as? JsonObject
        val retryEl = meta?.get("opencode/retry")
        val retryCleared = meta != null && "opencode/retry" in meta && retryEl is JsonNull
        val retry =
            (retryEl as? JsonObject)?.let { retryObj ->
                val attempt = (retryObj["attempt"] as? JsonPrimitive)?.intOrNull ?: 1
                val errorObj = retryObj["error"] as? JsonObject
                val message =
                    errorObj?.string("message")?.takeIf(String::isNotBlank)
                        ?: retryObj.string("message")?.takeIf(String::isNotBlank)
                        ?: retryObj.string("error")?.takeIf(String::isNotBlank)
                val nextRetryAt =
                    (retryObj["nextRetryAt"] as? JsonPrimitive)
                        ?.takeIf { it.isString || it.longOrNull != null }
                        ?.contentOrNull
                        ?.takeIf(String::isNotBlank)
                        ?: (retryObj["next"] as? JsonPrimitive)
                            ?.takeIf { it.isString || it.longOrNull != null }
                            ?.contentOrNull
                            ?.takeIf(String::isNotBlank)
                AcpRetryInfo(
                    attempt = attempt,
                    message = message,
                    nextRetryAt = nextRetryAt,
                )
            }
        return AcpSessionUpdate.SessionInfoUpdate(
            sessionId = sessionId,
            title = title,
            retry = retry,
            retryCleared = retryCleared,
        )
    }

    private fun extractChunkText(update: JsonObject): String? {
        val content = update[KEY_CONTENT] as? JsonObject ?: return null
        return content.string(KEY_TEXT)
    }

    private fun encodeRequest(
        id: Long,
        method: String,
        params: JsonElement,
    ): String {
        val payload =
            buildJsonObject {
                put(KEY_JSONRPC, ACP_JSONRPC_VERSION)
                put(KEY_ID, id)
                put(KEY_METHOD, method)
                put(KEY_PARAMS, params)
            }
        return json.encodeToString(JsonObject.serializer(), payload)
    }

    companion object {
        const val METHOD_INITIALIZE = "initialize"
        const val METHOD_SESSION_NEW = "session/new"
        const val METHOD_SESSION_LIST = "session/list"
        const val METHOD_SESSION_LOAD = "session/load"
        const val METHOD_SESSION_RESUME = "session/resume"
        const val METHOD_SESSION_FORK = "session/fork"
        const val METHOD_SESSION_CLOSE = "session/close"
        const val METHOD_SESSION_DELETE = "session/delete"
        const val METHOD_SESSION_SET_CONFIG_OPTION = "session/set_config_option"
        const val METHOD_SESSION_SET_MODE = "session/set_mode"
        const val METHOD_SESSION_PROMPT = "session/prompt"
        const val METHOD_SESSION_CANCEL = "session/cancel"
        const val METHOD_SESSION_UPDATE = "session/update"
        const val METHOD_SESSION_REQUEST_PERMISSION = "session/request_permission"
        const val METHOD_ELICITATION_CREATE = "elicitation/create"
        private const val KEY_JSONRPC = "jsonrpc"
        private const val KEY_ID = "id"
        private const val KEY_METHOD = "method"
        private const val KEY_PARAMS = "params"
        private const val KEY_RESULT = "result"
        private const val KEY_TITLE = "title"
        private const val KEY_CONTENT = "content"
        private const val KEY_TEXT = "text"
    }
}

/** The string value at [key], or null when it is absent or not a JSON string (an object, array or number). */
private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
