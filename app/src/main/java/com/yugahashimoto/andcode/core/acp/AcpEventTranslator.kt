package com.yugahashimoto.andcode.core.acp

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.PermissionRequest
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
                    is AcpSessionUpdate.AgentMessageChunk -> {
                        turn.text.append(update.text)
                        OpenCodeEvent.MessagePartUpdated(
                            OpenCodePart(
                                id = "${turn.messageId}:text",
                                sessionId = update.sessionId,
                                messageId = turn.messageId,
                                type = "text",
                                text = turn.text.toString(),
                            ),
                        )
                    }

                    is AcpSessionUpdate.AgentThoughtChunk -> {
                        turn.reasoning.append(update.text)
                        OpenCodeEvent.MessagePartUpdated(
                            OpenCodePart(
                                id = "${turn.messageId}:reasoning",
                                sessionId = update.sessionId,
                                messageId = turn.messageId,
                                type = "reasoning",
                                text = turn.reasoning.toString(),
                            ),
                        )
                    }

                    is AcpSessionUpdate.ToolCall -> {
                        turn.toolTitles[update.toolCallId] = update.title
                        toolPartEvent(
                            sessionId = update.sessionId,
                            messageId = turn.messageId,
                            toolCallId = update.toolCallId,
                            title = update.title,
                            acpStatus = update.status,
                        )
                    }

                    is AcpSessionUpdate.ToolCallUpdate -> {
                        val title = update.title ?: turn.toolTitles[update.toolCallId].orEmpty()
                        if (update.title != null) turn.toolTitles[update.toolCallId] = update.title
                        toolPartEvent(
                            sessionId = update.sessionId,
                            messageId = turn.messageId,
                            toolCallId = update.toolCallId,
                            title = title,
                            acpStatus = update.status ?: "in_progress",
                        )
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
        val key = requestId.content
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

    private fun assistantMessageEvent(
        messageId: String,
        sessionId: String,
    ): OpenCodeEvent.MessageUpdated =
        OpenCodeEvent.MessageUpdated(
            OpenCodeMessageInfo(id = messageId, sessionId = sessionId, role = "assistant"),
        )

    private fun toolPartEvent(
        sessionId: String,
        messageId: String,
        toolCallId: String,
        title: String,
        acpStatus: String,
    ): OpenCodeEvent.MessagePartUpdated =
        OpenCodeEvent.MessagePartUpdated(
            OpenCodePart(
                id = "$messageId:tool:$toolCallId",
                sessionId = sessionId,
                messageId = messageId,
                type = "tool",
                tool = title.ifBlank { toolCallId },
                callID = toolCallId,
                state = mapOf("status" to JsonPrimitive(mapToolStatus(acpStatus))),
            ),
        )

    private fun mapToolStatus(acpStatus: String): String =
        when (acpStatus.lowercase()) {
            "in_progress", "running" -> "running"
            "completed", "done" -> "completed"
            "failed", "error", "cancelled" -> "error"
            else -> "pending"
        }

    private data class TurnBuffer(
        val messageId: String,
        val text: StringBuilder = StringBuilder(),
        val reasoning: StringBuilder = StringBuilder(),
        val toolTitles: MutableMap<String, String> = mutableMapOf(),
    )
}
