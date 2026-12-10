package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.util.UUID

/**
 * Translates one line of `agy --output-format stream-json` into app events.
 *
 * The CLI emits newline-delimited JSON: a top-level `event` field names the kind, `stdout` carries the
 * events and `stderr` carries diagnostics, which is why the runtime keeps the two streams apart - a
 * progress line on stderr would otherwise corrupt the NDJSON. One `--print` invocation streams its
 * whole turn this way, so the bridge stays one-shot; there is no long-lived process to keep alive.
 *
 * A turn is `init` once, then many `step_update`, then `result` once. The streamed text arrives as
 * `agent_response` steps whose `text_delta` has to be accumulated - the terminal `DONE` step still
 * carries a final delta rather than the whole text - and the concatenation of every delta equals
 * `result.response`. Thinking is reported only as a token count in `usage`; no thought text is
 * streamed, so there is nothing to surface as a reasoning part.
 */
class AntigravityStreamJsonParser(
    private val sessionId: String,
    private val json: Json,
) {
    /** What the runtime should do with a parsed line, beyond emitting [events]. */
    data class Parsed(
        val events: List<OpenCodeEvent> = emptyList(),
        val messages: List<OpenCodeMessage> = emptyList(),
        val conversationId: String? = null,
        /** Model id reported by `init`, present only when the run was started with `--model`. */
        val resolvedModel: String? = null,
        /** The accumulated assistant text once the turn finishes; equals `result.response`. */
        val finalText: String? = null,
        val turnFinished: Boolean = false,
        val errorMessage: String? = null,
        /**
         * `invoke_subagent` cards launched or updated by this line. A part carrying a transcript path
         * is one the runtime should tail: the step itself ends in under a second while the child runs on.
         */
        val subagentParts: List<OpenCodePart> = emptyList(),
    )

    private var messageId: String? = null
    private val text = StringBuilder()
    private val toolParts = linkedMapOf<Int, OpenCodePart>()
    private val subagentParts = linkedMapOf<String, OpenCodePart>()
    private var conversationId: String? = null

    fun parse(line: String): Parsed {
        val root = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return Parsed()
        root.string("conversation_id")?.takeIf { it.isNotBlank() }?.let { conversationId = it }
        return when (root.string("event")) {
            "init" -> Parsed(conversationId = conversationId, resolvedModel = root["init"]?.jsonObject?.string("model"))
            "step_update" -> parseStep(root["step_update"]?.jsonObject ?: return Parsed(conversationId = conversationId))
            "result" -> parseResult(root["result"]?.jsonObject ?: return Parsed(conversationId = conversationId, turnFinished = true))
            else -> Parsed(conversationId = conversationId)
        }
    }

    private fun parseStep(step: JsonObject): Parsed =
        when (step.string("step_type")) {
            "agent_response" -> parseAgentResponse(step)
            "tool" -> parseTool(step)
            "subagent" -> parseSubagent(step)
            // user_input, checkpoint and the CLI's internal "unknown" step carry no displayable part.
            else -> Parsed(conversationId = conversationId)
        }

    private fun parseAgentResponse(step: JsonObject): Parsed {
        // Both ACTIVE and DONE steps carry a text_delta; DONE is not a terminator but the last chunk.
        val delta = step.string("text_delta").orEmpty()
        if (delta.isEmpty()) return Parsed(conversationId = conversationId)
        val id = stableMessageId()
        text.append(delta)
        return Parsed(
            events = listOf(OpenCodeEvent.MessagePartDelta(sessionId, id, "$id-text", "text", delta)),
            conversationId = conversationId,
        )
    }

    private fun parseTool(step: JsonObject): Parsed {
        val info = step["tool_info"]?.jsonObject
        val name = info?.string("name") ?: step.string("tool_name") ?: "tool"
        val index = step.int("step_index") ?: toolParts.size
        val id = stableMessageId()
        val partId = "$id-tool-$index"
        val done = step.string("state") == "DONE"
        val error = toolError(info)
        val state =
            buildMap {
                put(
                    KEY_STATUS,
                    JsonPrimitive(
                        if (!done) {
                            "running"
                        } else if (error != null) {
                            "error"
                        } else {
                            "completed"
                        },
                    ),
                )
                put("input", info?.get("parameters") ?: JsonObject(emptyMap()))
                info?.string("output")?.let { put("output", JsonPrimitive(it)) }
                error?.let { put("error", JsonPrimitive(it)) }
            }
        val part =
            OpenCodePart(
                id = partId,
                sessionId = sessionId,
                messageId = id,
                type = "tool",
                tool = name,
                callID = partId,
                state = state,
            )
        toolParts[index] = part
        return Parsed(events = listOf(OpenCodeEvent.MessagePartUpdated(part)), conversationId = conversationId)
    }

    /**
     * One card per entry of `subagent_info.subagents`: several can be launched by one step. The
     * step is first `ACTIVE` without the child's `conversation_id` and `log_uri`, then `DONE` with
     * both, so the second line updates the same part instead of adding another. `DONE` only means
     * the launch finished, so the card stays running until the transcript says the child is done.
     */
    private fun parseSubagent(step: JsonObject): Parsed {
        val entries = (step["subagent_info"] as? JsonObject)?.get("subagents") as? JsonArray
        if (entries.isNullOrEmpty()) return Parsed(conversationId = conversationId)
        val index = step.int("step_index") ?: subagentParts.size
        val id = stableMessageId()
        val updated =
            entries.mapIndexedNotNull { entryIndex, element ->
                val entry = element as? JsonObject ?: return@mapIndexedNotNull null
                val partId = "$id-subagent-$index-$entryIndex"
                val previous = subagentParts[partId]?.state.orEmpty()
                val childId =
                    entry.string(
                        "conversation_id",
                    ) ?: (previous[ClaudeStreamJsonParser.SUBAGENT_AGENT_ID_STATE_KEY] as? JsonPrimitive)?.contentOrNull
                val logUri = entry.string("log_uri") ?: (previous[ANTIGRAVITY_SUBAGENT_LOG_URI_STATE_KEY] as? JsonPrimitive)?.contentOrNull
                val state =
                    buildMap {
                        put(KEY_STATUS, JsonPrimitive("running"))
                        // The keys the shared Claude-run card reads: kind is `type_name`, the title is the role.
                        put(
                            "input",
                            JsonObject(
                                buildMap {
                                    entry.string("type_name")?.let { put("subagent_type", JsonPrimitive(it)) }
                                    entry.string("role")?.let { put("description", JsonPrimitive(it)) }
                                    entry.string("initial_prompt")?.let { put("prompt", JsonPrimitive(it)) }
                                },
                            ),
                        )
                        entry.string("type_name")?.let { put(ClaudeStreamJsonParser.SUBAGENT_TYPE_STATE_KEY, JsonPrimitive(it)) }
                        if (childId != null) put(ClaudeStreamJsonParser.SUBAGENT_AGENT_ID_STATE_KEY, JsonPrimitive(childId))
                        if (logUri != null) put(ANTIGRAVITY_SUBAGENT_LOG_URI_STATE_KEY, JsonPrimitive(logUri))
                    }
                OpenCodePart(
                    id = partId,
                    sessionId = sessionId,
                    messageId = id,
                    type = "tool",
                    tool = ANTIGRAVITY_SUBAGENT_TOOL,
                    callID = partId,
                    state = state,
                ).also { subagentParts[partId] = it }
            }
        return Parsed(
            events = updated.map { OpenCodeEvent.MessagePartUpdated(it) },
            conversationId = conversationId,
            subagentParts = updated,
        )
    }

    private fun parseResult(result: JsonObject): Parsed {
        val status = result.string(KEY_STATUS)
        if (status != null && status != "SUCCESS") {
            val message = result.string("error") ?: result.string("response")?.takeIf { it.isNotBlank() } ?: status
            return Parsed(
                events = listOf(OpenCodeEvent.SessionError(sessionId, message), OpenCodeEvent.SessionIdle(sessionId)),
                conversationId = conversationId,
                turnFinished = true,
                errorMessage = message,
            )
        }
        val id = stableMessageId()
        // The streamed deltas are only for the live preview: agy splits text_delta on UTF-8
        // multibyte boundaries, so a 3-byte kanji that straddles two deltas decodes to replacement
        // chars and the accumulated text comes out garbled. The finished `result.response` is built
        // without that splitting and is clean, so it is the source of truth for the persisted reply.
        // The deltas still drive the on-screen streaming until this MessagePartUpdated overwrites them.
        val finalText = result.string("response")?.takeIf { it.isNotEmpty() } ?: text.toString()
        val textPart = OpenCodePart(id = "$id-text", sessionId = sessionId, messageId = id, type = "text", text = finalText)
        val now = System.currentTimeMillis()
        val message =
            OpenCodeMessage(
                OpenCodeMessageInfo(id, sessionId, "assistant", OpenCodeTime(now, now, now), agent = "antigravity"),
                listOf(textPart) + toolParts.values + settledSubagentParts(),
            )
        return Parsed(
            events = listOf(OpenCodeEvent.MessagePartUpdated(textPart), OpenCodeEvent.SessionIdle(sessionId)),
            messages = listOf(message),
            conversationId = conversationId,
            finalText = finalText,
            turnFinished = true,
        )
    }

    /**
     * What the turn produced so far, for a turn that ends without a successful `result` (a failed
     * result, a stop, a crash) after launching a subagent. Its cards would otherwise exist only in
     * the live stream: nothing stores them, so they vanish on reload and their tailers' updates
     * have no message to land in. Null when no subagent was launched, so a plain failed turn keeps
     * storing nothing, as before.
     */
    fun interruptedMessage(): OpenCodeMessage? {
        if (subagentParts.isEmpty()) return null
        val id = stableMessageId()
        val now = System.currentTimeMillis()
        val textPart =
            text.toString().takeIf(String::isNotBlank)?.let {
                OpenCodePart(id = "$id-text", sessionId = sessionId, messageId = id, type = "text", text = it)
            }
        return OpenCodeMessage(
            OpenCodeMessageInfo(id, sessionId, "assistant", OpenCodeTime(now, now, now), agent = "antigravity"),
            listOfNotNull(textPart) + toolParts.values + settledSubagentParts(),
        )
    }

    /**
     * A launch that never got a transcript path (no `DONE` line arrived) cannot be tailed, so it
     * is settled here rather than left spinning forever. One with a path stays running: the
     * runtime's tailer decides when that child is done, which is usually after this turn.
     */
    private fun settledSubagentParts(): List<OpenCodePart> =
        subagentParts.values.map { part ->
            if (AntigravitySubagentTranscript.logUri(part) == null) AntigravitySubagentTranscript.settled(part, "completed") else part
        }

    private fun toolError(info: JsonObject?): String? {
        val error = info?.get("error") ?: return null
        return (error as? JsonPrimitive)?.contentOrNull
            ?: (error as? JsonObject)?.string("message")
            ?: error.toString()
    }

    private fun stableMessageId(): String = messageId ?: "agy-${UUID.randomUUID()}".also { messageId = it }

    private companion object {
        private const val KEY_STATUS = "status"

        fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
    }
}
