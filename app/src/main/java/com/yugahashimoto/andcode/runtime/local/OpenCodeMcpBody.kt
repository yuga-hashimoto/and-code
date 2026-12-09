package com.yugahashimoto.andcode.runtime.local

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Translates the body the MCP screen sends to OpenCode (`{name, config: {type, url | command, ...}}`)
 * into the [McpServerSpec] that [AgentMcpConfig] saves into `opencode.json`.
 *
 * OpenCode's own add endpoint only registers a server with the running process, so without the
 * saved copy a server added from the app is gone after the next restart or update.
 */
internal object OpenCodeMcpBody {
    fun toSpec(body: JsonObject): McpServerSpec {
        val name = body.text("name")?.trim()?.takeIf(String::isNotEmpty) ?: error("An MCP server needs a name")
        val config = body["config"] as? JsonObject ?: body
        val url = config.text("url")?.trim()?.takeIf(String::isNotEmpty)
        val command = (config["command"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        return if (url != null) {
            McpServerSpec(name = name, url = url, headers = config.stringMap("headers"), agents = setOf(AgentMcpConfig.OPENCODE))
        } else {
            McpServerSpec(
                name = name,
                command = command ?: error("An MCP server needs a command or a URL"),
                env = config.stringMap("environment"),
                agents = setOf(AgentMcpConfig.OPENCODE),
            )
        }
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.stringMap(key: String): Map<String, String> =
        (this[key] as? JsonObject)
            ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
            ?.toMap()
            .orEmpty()
}
