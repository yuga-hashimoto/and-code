package com.yugahashimoto.andcode.core.acp

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.PermissionRequest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.UUID

/**
 * Translates ACP `session/update` notifications and `session/request_permission` frames into
 * AndCode's native [OpenCodeEvent] stream so any ACP agent renders identically in `ChatViewModel`.
 */
class AcpEventTranslator(
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    private val lock = Any()
    private val turns = mutableMapOf<String, TurnBuffer>()
    private val permissionIds = mutableMapOf<String, JsonPrimitive>()

    fun beginTurn(sessionId: String): List<OpenCodeEvent> {
        val messageId =
            synchronized(lock) {
                val id = idGenerator()
                turns[sessionId] = TurnBuffer(messageId = id)
                id
            }
        return listOf(assistantMessageEvent(messageId, sessionId))
    }

    fun translateUpdate(update: AcpSessionUpdate): List<OpenCodeEvent> =
        synchronized(lock) {
            val prefix = mutableListOf<OpenCodeEvent>()
            val turn =
                turns[update.sessionId] ?: TurnBuffer(messageId = idGenerator()).also { created ->
                    turns[update.sessionId] = created
                    prefix += assistantMessageEvent(created.messageId, update.sessionId)
                }
            val partEvent =
                when (update) {
                    is AcpSessionUpdate.AgentMessageChunk ->
                        chunkPartEvent(turn, turn.text, update.sessionId, update.text)

                    is AcpSessionUpdate.AgentThoughtChunk ->
                        chunkPartEvent(turn, turn.reasoning, update.sessionId, update.text)

                    is AcpSessionUpdate.ToolCall -> {
                        turn.lastPart = null
                        turn.toolTitles[update.toolCallId] = update.title
                        turn.toolStatuses[update.toolCallId] = update.status
                        update.rawInput?.let { turn.toolInputs[update.toolCallId] = it }
                        update.rawOutput?.let { turn.toolOutputs[update.toolCallId] = it }
                        toolPartEvent(update.sessionId, turn, update.toolCallId)
                    }

                    is AcpSessionUpdate.ToolCallUpdate -> {
                        turn.lastPart = null
                        if (update.title != null) turn.toolTitles[update.toolCallId] = update.title
                        // An update may omit the status (a title-only change): keep the last one,
                        // so a finished tool does not go back to running.
                        val status = update.status ?: turn.toolStatuses[update.toolCallId] ?: "in_progress"
                        turn.toolStatuses[update.toolCallId] = status
                        update.rawInput?.let { turn.toolInputs[update.toolCallId] = it }
                        update.rawOutput?.let { turn.toolOutputs[update.toolCallId] = it }
                        toolPartEvent(update.sessionId, turn, update.toolCallId)
                    }

                    is AcpSessionUpdate.ModeChanged,
                    is AcpSessionUpdate.Unknown,
                    -> null
                }
            if (partEvent == null) emptyList() else prefix + partEvent
        }

    fun translatePermissionRequest(
        requestId: JsonPrimitive,
        params: JsonObject?,
    ): OpenCodeEvent.PermissionAsked? {
        val sessionId = (params?.get("sessionId") as? JsonPrimitive)?.contentOrNull ?: return null
        val toolCall = params["toolCall"] as? JsonObject
        val title = (toolCall?.get("title") as? JsonPrimitive)?.contentOrNull ?: "Tool permission"
        val kind = (toolCall?.get("kind") as? JsonPrimitive)?.contentOrNull ?: "tool"
        // Keep numeric 1 and string "1" apart: both may be pending at once.
        val key = if (requestId.isString) "s:${requestId.content}" else requestId.content
        synchronized(lock) {
            permissionIds[key] = requestId
        }
        return OpenCodeEvent.PermissionAsked(
            PermissionRequest(
                id = key,
                sessionId = sessionId,
                permission = kind,
                patterns = listOf(title),
            ),
        )
    }

    /** Returns and removes the original JSON-RPC [JsonPrimitive] id for a pending permission prompt. */
    fun takePermissionRequestId(permissionId: String): JsonPrimitive? =
        synchronized(lock) {
            permissionIds.remove(permissionId)
        }

    fun endTurn(sessionId: String): List<OpenCodeEvent> {
        synchronized(lock) {
            turns.remove(sessionId)
        }
        return listOf(OpenCodeEvent.SessionIdle(sessionId))
    }

    /**
     * Appends [chunk] to the current text or reasoning part. Once another part (a tool call, or the
     * other of text and reasoning) came in between, a new part starts, so the chat keeps the order:
     * text, then the tool, then the text after it.
     */
    private fun chunkPartEvent(
        turn: TurnBuffer,
        stream: ChunkStream,
        sessionId: String,
        chunk: String,
    ): OpenCodeEvent.MessagePartUpdated {
        if (turn.lastPart !== stream && stream.builder.isNotEmpty()) {
            stream.segment++
            stream.builder.clear()
        }
        turn.lastPart = stream
        stream.builder.append(chunk)
        val suffix = if (stream.segment == 0) "" else ":${stream.segment}"
        return OpenCodeEvent.MessagePartUpdated(
            OpenCodePart(
                id = "${turn.messageId}:${stream.type}$suffix",
                sessionId = sessionId,
                messageId = turn.messageId,
                type = stream.type,
                text = stream.builder.toString(),
            ),
        )
    }

    private fun assistantMessageEvent(
        messageId: String,
        sessionId: String,
    ): OpenCodeEvent.MessageUpdated =
        OpenCodeEvent.MessageUpdated(
            OpenCodeMessageInfo(id = messageId, sessionId = sessionId, role = "assistant"),
        )

    private fun toolPartEvent(
        sessionId: String,
        turn: TurnBuffer,
        toolCallId: String,
    ): OpenCodeEvent.MessagePartUpdated {
        val title = turn.toolTitles[toolCallId].orEmpty()
        val acpStatus = turn.toolStatuses[toolCallId] ?: "pending"
        val state =
            buildMap {
                put("status", JsonPrimitive(mapToolStatus(acpStatus)))
                turn.toolInputs[toolCallId]?.let { put("input", it) }
                turn.toolOutputs[toolCallId]?.let { put("output", it) }
            }
        return OpenCodeEvent.MessagePartUpdated(
            OpenCodePart(
                id = "${turn.messageId}:tool:$toolCallId",
                sessionId = sessionId,
                messageId = turn.messageId,
                type = "tool",
                tool = title.ifBlank { toolCallId },
                callID = toolCallId,
                state = state,
            ),
        )
    }

    private fun mapToolStatus(acpStatus: String): String =
        when (acpStatus.lowercase()) {
            "in_progress", "running" -> "running"
            "completed", "done" -> "completed"
            "failed", "error", "cancelled" -> "error"
            else -> "pending"
        }

    private class ChunkStream(
        val type: String,
    ) {
        val builder = StringBuilder()
        var segment = 0
    }

    private class TurnBuffer(
        val messageId: String,
        val text: ChunkStream = ChunkStream("text"),
        val reasoning: ChunkStream = ChunkStream("reasoning"),
        val toolTitles: MutableMap<String, String> = mutableMapOf(),
        val toolStatuses: MutableMap<String, String> = mutableMapOf(),
        val toolInputs: MutableMap<String, JsonElement> = mutableMapOf(),
        val toolOutputs: MutableMap<String, JsonElement> = mutableMapOf(),
        /** The text or reasoning stream that got the last update; null after a tool update. */
        var lastPart: ChunkStream? = null,
    )
}
