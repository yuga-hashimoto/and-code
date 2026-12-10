package com.yugahashimoto.andcode.core.acp

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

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
    val elicitation: AcpElicitationCapabilities = AcpElicitationCapabilities(),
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
)

@Serializable
data class AcpNewSessionParams(
    val cwd: String,
    val mcpServers: List<JsonObject> = emptyList(),
)

@Serializable
data class AcpNewSessionResult(
    val sessionId: String,
)

@Serializable
data class AcpResumeSessionParams(
    val sessionId: String,
    val cwd: String,
    val mcpServers: List<JsonObject> = emptyList(),
)

@Serializable
data class AcpSetConfigOptionParams(
    val sessionId: String,
    val configId: String,
    val value: String,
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
data class AcpPromptResult(
    val stopReason: String = "end_turn",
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

/** Normalized `session/update` payload emitted during an ACP prompt turn. */
sealed interface AcpSessionUpdate {
    val sessionId: String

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
    ) : AcpSessionUpdate

    data class ModeChanged(
        override val sessionId: String,
        @SerialName("currentModeId") val modeId: String,
    ) : AcpSessionUpdate

    data class Unknown(
        override val sessionId: String,
        val updateType: String,
    ) : AcpSessionUpdate
}
