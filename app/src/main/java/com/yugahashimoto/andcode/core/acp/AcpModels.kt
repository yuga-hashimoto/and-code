package com.yugahashimoto.andcode.core.acp

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Wire models for the Agent Client Protocol (ACP) over newline-delimited JSON-RPC 2.0 stdio.
 *
 * See `docs/ACP.md` for lifecycle and mapping into AndCode's runtime architecture.
 */
const val ACP_JSONRPC_VERSION = "2.0"
const val ACP_PROTOCOL_VERSION = 1

@Serializable
data class AcpClientInfo(
    val name: String = "and-code",
    val version: String,
)

@Serializable
data class AcpElicitationCapabilities(
    val form: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class AcpClientCapabilities(
    val fs: AcpFsCapabilities = AcpFsCapabilities(),
    val terminal: Boolean = true,
    val elicitation: AcpElicitationCapabilities? = AcpElicitationCapabilities(),
)

@Serializable
data class AcpFsCapabilities(
    val readTextFile: Boolean = true,
    val writeTextFile: Boolean = true,
)

@Serializable
data class AcpInitializeParams(
    val protocolVersion: Int = ACP_PROTOCOL_VERSION,
    val clientCapabilities: AcpClientCapabilities = AcpClientCapabilities(),
    val clientInfo: AcpClientInfo,
)

@Serializable
data class AcpAgentInfo(
    val name: String = "",
    val version: String = "",
)

@Serializable
data class AcpInitializeResult(
    val protocolVersion: Int = ACP_PROTOCOL_VERSION,
    val agentInfo: AcpAgentInfo? = null,
    val agentCapabilities: JsonObject? = null,
) {
    /**
     * Whether the agent advertised `sessionCapabilities.delete` during `initialize`:
     * - `true`: `sessionCapabilities.delete` is present (an object or `true`).
     * - `false`: `sessionCapabilities` was advertised without `delete` (e.g., OpenCode 1.x ACP).
     * - `null`: the server did not advertise `sessionCapabilities`, so support is unknown.
     */
    val supportsSessionDelete: Boolean?
        get() {
            val sessionCaps = agentCapabilities?.get("sessionCapabilities") as? JsonObject ?: return null
            val deleteCap = sessionCaps["delete"] ?: return false
            return when (deleteCap) {
                is JsonObject -> true
                is JsonPrimitive -> deleteCap.contentOrNull?.equals("true", ignoreCase = true) == true
                else -> false
            }
        }
}

@Serializable
data class AcpConfigOptionChoice(
    val value: String,
    val name: String = value,
)

@Serializable
data class AcpConfigOption(
    val id: String,
    val name: String = id,
    val category: String? = null,
    val type: String = "select",
    val currentValue: String? = null,
    val options: List<AcpConfigOptionChoice> = emptyList(),
)

@Serializable
data class AcpNewSessionParams(
    val cwd: String,
    val mcpServers: List<JsonObject> = emptyList(),
)

@Serializable
data class AcpNewSessionResult(
    val sessionId: String,
    val configOptions: List<AcpConfigOption> = emptyList(),
)

@Serializable
data class AcpSessionListParams(
    val cwd: String? = null,
    val cursor: String? = null,
)

@Serializable
data class AcpSessionInfo(
    val sessionId: String,
    val cwd: String? = null,
    val title: String? = null,
    val updatedAt: String? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

@Serializable
data class AcpSessionListResult(
    val sessions: List<AcpSessionInfo> = emptyList(),
    val nextCursor: String? = null,
)

@Serializable
data class AcpLoadSessionParams(
    val sessionId: String,
    val cwd: String,
    val mcpServers: List<JsonObject> = emptyList(),
)

@Serializable
data class AcpLoadSessionResult(
    val configOptions: List<AcpConfigOption> = emptyList(),
)

@Serializable
data class AcpResumeSessionParams(
    val sessionId: String,
    val cwd: String,
    val mcpServers: List<JsonObject> = emptyList(),
)

@Serializable
data class AcpResumeSessionResult(
    val configOptions: List<AcpConfigOption> = emptyList(),
)

@Serializable
data class AcpForkSessionParams(
    val sessionId: String,
    val cwd: String,
    val mcpServers: List<JsonObject> = emptyList(),
)

@Serializable
data class AcpForkSessionResult(
    val sessionId: String,
    val configOptions: List<AcpConfigOption> = emptyList(),
)

@Serializable
data class AcpSessionIdParams(
    val sessionId: String,
)

@Serializable
data class AcpSetConfigOptionParams(
    val sessionId: String,
    val configId: String,
    val value: String,
)

@Serializable
data class AcpSetConfigOptionResult(
    val configOptions: List<AcpConfigOption> = emptyList(),
)

@Serializable
data class AcpSetModeParams(
    val sessionId: String,
    val modeId: String,
)

@Serializable
data class AcpPromptBlock(
    val type: String = "text",
    val text: String? = null,
    val data: String? = null,
    val mimeType: String? = null,
)

@Serializable
data class AcpPromptParams(
    val sessionId: String,
    val prompt: List<AcpPromptBlock>,
)

@Serializable
data class AcpPromptUsage(
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val totalTokens: Long = 0L,
    val thoughtTokens: Long = 0L,
    val cachedReadTokens: Long = 0L,
    val cachedWriteTokens: Long = 0L,
)

@Serializable
data class AcpPromptResult(
    val stopReason: String = "end_turn",
    val usage: AcpPromptUsage? = null,
)

@Serializable
data class AcpCancelParams(
    val sessionId: String,
)

@Serializable
data class AcpElicitationResponseResult(
    val action: String,
    val content: JsonObject? = null,
)

@Serializable
data class AcpAvailableCommand(
    val name: String,
    val description: String? = null,
)

@Serializable
data class AcpPlanEntry(
    val content: String,
    val status: String = "pending",
    val priority: String = "medium",
)

@Serializable
data class AcpRetryInfo(
    val attempt: Int = 1,
    val message: String? = null,
    val nextRetryAt: String? = null,
)

@Serializable
data class AcpPermissionOption(
    val optionId: String,
    val name: String,
    val kind: String = "allow_once",
)

@Serializable
data class AcpPermissionOutcome(
    val outcome: String,
    val optionId: String? = null,
)

@Serializable
data class AcpPermissionResponseResult(
    val outcome: AcpPermissionOutcome,
)

@Serializable
data class AcpRpcError(
    val code: Int,
    val message: String,
    val data: JsonElement? = null,
)

/** Decoded inbound JSON-RPC 2.0 frame from an ACP agent's stdout. */
sealed interface AcpInboundFrame {
    data class Response(
        val id: Long,
        val result: JsonElement?,
        val error: AcpRpcError?,
    ) : AcpInboundFrame

    data class Notification(
        val method: String,
        val params: JsonObject?,
    ) : AcpInboundFrame

    data class ServerRequest(
        /** Kept as sent (number or string): JSON-RPC requires the reply to echo it unchanged. */
        val id: JsonPrimitive,
        val method: String,
        val params: JsonObject?,
    ) : AcpInboundFrame
}

/** Normalized `session/update` payload emitted during an ACP prompt turn or `session/load` replay. */
sealed interface AcpSessionUpdate {
    val sessionId: String

    data class UserMessageChunk(
        override val sessionId: String,
        val text: String,
    ) : AcpSessionUpdate

    data class AgentMessageChunk(
        override val sessionId: String,
        val text: String,
    ) : AcpSessionUpdate

    data class AgentThoughtChunk(
        override val sessionId: String,
        val text: String,
    ) : AcpSessionUpdate

    data class ToolCall(
        override val sessionId: String,
        val toolCallId: String,
        val title: String,
        val status: String,
        val kind: String? = null,
        val rawInput: JsonElement? = null,
        val rawOutput: JsonElement? = null,
    ) : AcpSessionUpdate

    data class ToolCallUpdate(
        override val sessionId: String,
        val toolCallId: String,
        val status: String?,
        val title: String? = null,
        val rawInput: JsonElement? = null,
        val rawOutput: JsonElement? = null,
        val kind: String? = null,
    ) : AcpSessionUpdate

    data class ModeChanged(
        override val sessionId: String,
        @SerialName("currentModeId") val modeId: String,
    ) : AcpSessionUpdate

    data class ConfigOptionUpdate(
        override val sessionId: String,
        val configOptions: List<AcpConfigOption>,
    ) : AcpSessionUpdate

    data class AvailableCommandsUpdate(
        override val sessionId: String,
        val commands: List<AcpAvailableCommand>,
    ) : AcpSessionUpdate

    data class Plan(
        override val sessionId: String,
        val entries: List<AcpPlanEntry>,
    ) : AcpSessionUpdate

    data class SessionInfoUpdate(
        override val sessionId: String,
        val title: String? = null,
        val retry: AcpRetryInfo? = null,
        val retryCleared: Boolean = false,
    ) : AcpSessionUpdate

    data class UsageUpdate(
        override val sessionId: String,
        val used: Long,
        val size: Long,
        val costUsd: Double? = null,
    ) : AcpSessionUpdate

    data class Unknown(
        override val sessionId: String,
        val updateType: String,
    ) : AcpSessionUpdate
}
