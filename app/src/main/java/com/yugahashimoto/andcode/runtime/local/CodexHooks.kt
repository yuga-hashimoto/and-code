package com.yugahashimoto.andcode.runtime.local

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

@Serializable
internal data class CodexHook(
    val eventName: String,
    val handlerType: String,
    val source: String,
    val sourcePath: String,
    val timeoutSec: Long,
    val trustStatus: String? = null,
    val command: String? = null,
    val server: String? = null,
    val tool: String? = null,
    val async: Boolean = false,
)

@Serializable
internal data class CodexHookError(
    val path: String,
    val message: String,
)

@Serializable
internal data class CodexHooksListing(
    val hooks: List<CodexHook>,
    val warnings: List<String> = emptyList(),
    val errors: List<CodexHookError> = emptyList(),
)

@Serializable
private data class CodexHooksResponse(
    val data: List<CodexHooksListing>,
)

/** Returns null when the app-server does not expose the method. */
internal suspend fun listCodexHooks(
    directory: String,
    call: suspend (String, JsonObject) -> JsonObject,
): CodexHooksListing? {
    val method = "hooks/list"
    val params = buildJsonObject { put("cwds", buildJsonArray { add(directory) }) }
    val result =
        try {
            call(method, params)
        } catch (error: CodexJsonRpcClient.RpcError) {
            // Codex can reject unknown request variants during deserialization, before RPC dispatch.
            if (error.code == -32601L ||
                (error.code == -32600L && error.message.orEmpty().startsWith("Invalid request: unknown variant `$method`"))
            ) {
                return null
            }
            throw error
        }
    return defaultCodexJson.decodeFromJsonElement(CodexHooksResponse.serializer(), result).data.single()
}
