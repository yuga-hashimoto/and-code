package com.yugahashimoto.andcode.core.acp

import kotlinx.serialization.Serializable

/**
 * Configuration for an ACP-compliant CLI agent installed inside the on-device PRoot runtime.
 *
 * Any binary speaking the Agent Client Protocol over newline-delimited JSON-RPC 2.0 stdio
 * (such as Vercel `fx`, xAI `grok-build`, Moonshot `kimi`, Gemini CLI, or Block `goose`) can be
 * described with this model and launched through [AcpStdioClient].
 */
@Serializable
data class AcpAgentConfig(
    val id: String,
    val displayName: String,
    val command: String,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val enabled: Boolean = true,
) {
    init {
        require(id.isNotBlank()) { "ACP agent id must not be blank" }
        require(displayName.isNotBlank()) { "ACP agent displayName must not be blank" }
        require(command.isNotBlank()) { "ACP agent command must not be blank" }
    }
}
