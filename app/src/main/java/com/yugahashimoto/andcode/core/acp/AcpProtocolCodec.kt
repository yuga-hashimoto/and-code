package com.yugahashimoto.andcode.core.acp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Encodes outbound ACP JSON-RPC 2.0 requests/notifications and decodes inbound stdout lines.
 */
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
    ): String =
        encodeRequest(
            id = id,
            method = METHOD_INITIALIZE,
            params =
                json.encodeToJsonElement(
                    AcpInitializeParams(clientInfo = AcpClientInfo(version = clientVersion)),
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

    fun encodeSetConfigOption(
        id: Long,
        sessionId: String,
        configId: String,
        value: String,
    ): String =
        encodeRequest(
            id = id,
            method = METHOD_SESSION_SET_CONFIG_OPTION,
            params = json.encodeToJsonElement(AcpSetConfigOptionParams(sessionId = sessionId, configId = configId, value = value)),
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

    fun encodeCancel(sessionId: String): String {
        val payload =
            buildJsonObject {
                put("jsonrpc", ACP_JSONRPC_VERSION)
                put("method", METHOD_SESSION_CANCEL)
                put("params", json.encodeToJsonElement(AcpCancelParams(sessionId = sessionId)))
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
                put("jsonrpc", ACP_JSONRPC_VERSION)
                put("id", id)
                put("result", json.encodeToJsonElement(AcpPermissionResponseResult(outcome = outcome)))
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
                put("jsonrpc", ACP_JSONRPC_VERSION)
                put("id", id)
                put("result", json.encodeToJsonElement(AcpElicitationResponseResult(action = action, content = content)))
            }
        return json.encodeToString(JsonObject.serializer(), payload)
    }

    fun decodeLine(line: String): AcpInboundFrame? {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
        val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
        val rawId = (obj["id"] as? JsonPrimitive)?.takeUnless { it is JsonNull }
        // Replies to our own requests carry the numeric ids we sent.
        val id = rawId?.longOrNull
        val method = obj.string("method")

        return when {
            rawId != null && method != null ->
                AcpInboundFrame.ServerRequest(
                    id = rawId,
                    method = method,
                    params = obj["params"] as? JsonObject,
                )

            id != null -> {
                val error =
                    obj["error"]?.let { errEl ->
                        runCatching { json.decodeFromJsonElement<AcpRpcError>(errEl) }.getOrNull()
                    }
                AcpInboundFrame.Response(id = id, result = obj["result"], error = error)
            }

            method != null ->
                AcpInboundFrame.Notification(
                    method = method,
                    params = obj["params"] as? JsonObject,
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
            "agent_message_chunk" ->
                extractChunkText(update)?.let { AcpSessionUpdate.AgentMessageChunk(sessionId, it) }

            "agent_thought_chunk" ->
                extractChunkText(update)?.let { AcpSessionUpdate.AgentThoughtChunk(sessionId, it) }

            "tool_call" ->
                update.string("toolCallId")?.let { toolCallId ->
                    AcpSessionUpdate.ToolCall(
                        sessionId = sessionId,
                        toolCallId = toolCallId,
                        title = update.string("title").orEmpty(),
                        status = update.string("status") ?: "pending",
                        kind = update.string("kind"),
                        rawInput = extractToolInput(update),
                        rawOutput = extractToolOutput(update),
                    )
                }

            "tool_call_update" ->
                update.string("toolCallId")?.let { toolCallId ->
                    AcpSessionUpdate.ToolCallUpdate(
                        sessionId = sessionId,
                        toolCallId = toolCallId,
                        status = update.string("status"),
                        title = update.string("title"),
                        rawInput = extractToolInput(update),
                        rawOutput = extractToolOutput(update),
                    )
                }

            "current_mode_update" ->
                update.string("currentModeId")?.let { modeId ->
                    AcpSessionUpdate.ModeChanged(sessionId = sessionId, modeId = modeId)
                }

            else -> AcpSessionUpdate.Unknown(sessionId = sessionId, updateType = type)
        }
    }

    private fun extractToolInput(update: JsonObject): JsonElement? =
        (update["rawInput"] ?: update["input"] ?: update["args"])?.takeUnless { it is JsonNull }

    private fun extractToolOutput(update: JsonObject): JsonElement? {
        val direct = (update["rawOutput"] ?: update["output"] ?: update["result"])?.takeUnless { it is JsonNull }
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
                put("jsonrpc", ACP_JSONRPC_VERSION)
                put("id", id)
                put("method", method)
                put("params", params)
            }
        return json.encodeToString(JsonObject.serializer(), payload)
    }

    companion object {
        const val METHOD_INITIALIZE = "initialize"
        const val METHOD_SESSION_NEW = "session/new"
        const val METHOD_SESSION_RESUME = "session/resume"
        const val METHOD_SESSION_SET_CONFIG_OPTION = "session/set_config_option"
        const val METHOD_SESSION_PROMPT = "session/prompt"
        const val METHOD_SESSION_CANCEL = "session/cancel"
        const val METHOD_SESSION_UPDATE = "session/update"
        const val METHOD_SESSION_REQUEST_PERMISSION = "session/request_permission"
        const val METHOD_ELICITATION_CREATE = "elicitation/create"
        private const val KEY_CONTENT = "content"
        private const val KEY_TEXT = "text"
    }
}

/** The string value at [key], or null when it is absent or not a JSON string (an object, array or number). */
private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
