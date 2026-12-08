package com.yugahashimoto.andcode.core.acp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

    fun encodePrompt(
        id: Long,
        sessionId: String,
        text: String,
    ): String =
        encodeRequest(
            id = id,
            method = METHOD_SESSION_PROMPT,
            params =
                json.encodeToJsonElement(
                    AcpPromptParams(
                        sessionId = sessionId,
                        prompt = listOf(AcpPromptBlock(text = text)),
                    ),
                ),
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
        id: Long,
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

    fun decodeLine(line: String): AcpInboundFrame? {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
        val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
        val id = (obj["id"] as? JsonPrimitive)?.longOrNull
        val method = (obj["method"] as? JsonPrimitive)?.contentOrNull

        return when {
            id != null && method != null ->
                AcpInboundFrame.ServerRequest(
                    id = id,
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
        val sessionId = params["sessionId"]?.jsonPrimitive?.contentOrNull ?: return null
        val update = params["update"] as? JsonObject ?: return null
        val type = update["sessionUpdate"]?.jsonPrimitive?.contentOrNull ?: return null

        return when (type) {
            "agent_message_chunk" -> {
                val text = extractChunkText(update) ?: return null
                AcpSessionUpdate.AgentMessageChunk(sessionId = sessionId, text = text)
            }

            "agent_thought_chunk" -> {
                val text = extractChunkText(update) ?: return null
                AcpSessionUpdate.AgentThoughtChunk(sessionId = sessionId, text = text)
            }

            "tool_call" -> {
                val toolCallId = update["toolCallId"]?.jsonPrimitive?.contentOrNull ?: return null
                val title = update["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val status = update["status"]?.jsonPrimitive?.contentOrNull ?: "pending"
                val kind = update["kind"]?.jsonPrimitive?.contentOrNull
                AcpSessionUpdate.ToolCall(
                    sessionId = sessionId,
                    toolCallId = toolCallId,
                    title = title,
                    status = status,
                    kind = kind,
                )
            }

            "tool_call_update" -> {
                val toolCallId = update["toolCallId"]?.jsonPrimitive?.contentOrNull ?: return null
                AcpSessionUpdate.ToolCallUpdate(
                    sessionId = sessionId,
                    toolCallId = toolCallId,
                    status = update["status"]?.jsonPrimitive?.contentOrNull,
                    title = update["title"]?.jsonPrimitive?.contentOrNull,
                )
            }

            "current_mode_update" -> {
                val modeId = update["currentModeId"]?.jsonPrimitive?.contentOrNull ?: return null
                AcpSessionUpdate.ModeChanged(sessionId = sessionId, modeId = modeId)
            }

            else -> AcpSessionUpdate.Unknown(sessionId = sessionId, updateType = type)
        }
    }

    private fun extractChunkText(update: JsonObject): String? {
        val content = update["content"] as? JsonObject ?: return null
        return content["text"]?.jsonPrimitive?.contentOrNull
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
        const val METHOD_SESSION_PROMPT = "session/prompt"
        const val METHOD_SESSION_CANCEL = "session/cancel"
        const val METHOD_SESSION_UPDATE = "session/update"
        const val METHOD_SESSION_REQUEST_PERMISSION = "session/request_permission"
    }
}
