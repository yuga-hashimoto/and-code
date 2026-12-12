package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.McpDecision
import com.yugahashimoto.andcode.core.api.McpElicitation
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.QuestionRequest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Keep MCP decisions out of permission auto-accept. A reply belongs to the originating client. */
internal class CodexElicitations(private val emit: (OpenCodeEvent) -> Unit) {
    private data class Pending(
        val rpcId: JsonElement,
        val request: QuestionRequest,
        val reply: suspend (JsonObject) -> Unit,
    ) {
        val lock = Mutex()
    }

    private val requests = ConcurrentHashMap<String, Pending>()

    fun pending(): List<QuestionRequest> = requests.values.map { it.request }

    fun receive(
        rpcId: JsonElement,
        params: JsonObject?,
        reply: suspend (JsonObject) -> Unit,
    ): Boolean {
        if (params == null) return false
        val thread = (params.get("threadId") as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content ?: return false
        val form = McpElicitation.parse(params) ?: return false
        // JSON-RPC ids can be reused by a replacement process. Never let a stale UI tap authorize it.
        val id = "codex-mcp-" + UUID.randomUUID()
        val request = QuestionRequest(id, thread, form.questions, elicitation = form)
        requests[id] = Pending(rpcId, request, reply)
        emit(OpenCodeEvent.QuestionAsked(request))
        return true
    }

    suspend fun respond(
        id: String,
        decision: McpDecision,
        answers: List<List<String>>,
    ): Boolean {
        val pending = requests[id] ?: return false
        return pending.lock.withLock {
            if (requests[id] !== pending) return@withLock false
            val payload = pending.request.elicitation?.response(decision, answers) ?: return@withLock false
            pending.reply(payload)
            finish(pending)
            true
        }
    }

    fun resolve(
        threadId: String,
        rpcId: JsonElement,
    ) {
        requests.values.filter { it.request.sessionId == threadId && it.rpcId == rpcId }.forEach(::finish)
    }

    fun clear() = requests.values.toList().forEach(::finish)

    private fun finish(pending: Pending) {
        val request = pending.request
        if (requests.remove(request.id, pending)) emit(OpenCodeEvent.QuestionReplied(request.sessionId, request.id))
    }

    companion object {
        const val METHOD = "mcpServer/elicitation/request"
        val cancelled =
            buildJsonObject {
                put("action", JsonPrimitive("cancel"))
                put("content", JsonNull)
            }
    }
}
