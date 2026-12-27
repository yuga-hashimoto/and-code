package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeCacheTokens
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeSessionTokens
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.OpenCodeTodo
import com.yugahashimoto.andcode.core.api.RunRetry
import com.yugahashimoto.andcode.runtime.SubscriptionRateLimit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

/**
 * Translates one line of Claude Code's `--output-format stream-json` into app events.
 *
 * The CLI emits a documented, newline-delimited JSON protocol, which is why the app talks to it in
 * print mode rather than scraping the interactive terminal UI: the TUI is a full-screen renderer
 * whose output has no stable line structure to parse.
 */
class ClaudeStreamJsonParser(
    private val sessionId: String,
    private val json: Json,
    private val messages: ClaudeMessages = ClaudeMessages.Default,
    /**
     * The spend Claude Code already reported for this conversation before this process: zero for a
     * new one, the last saved total for a resumed one, or null when it is not known (a chat begun
     * before totals were saved). See [parseResult] for why it matters.
     */
    costBaseline: Double? = 0.0,
    /**
     * The model id this process was started with, as the picker names it ("sonnet"), or null when
     * none was passed (the CLI then uses its own default). A process runs one model (a change starts
     * a new one), so every message it writes is marked with it. That keeps each turn's model when
     * the chat later switches.
     */
    model: String? = null,
) {
    /** What the runtime should do with a parsed line, beyond emitting [events]. */
    data class Parsed(
        val events: List<OpenCodeEvent> = emptyList(),
        val messages: List<OpenCodeMessage> = emptyList(),
        val claudeSessionId: String? = null,
        /** Model id Claude reported for this run, e.g. "claude-sonnet-5". */
        val resolvedModel: String? = null,
        /** Latest TodoWrite contents, when this line carried one. */
        val todos: List<OpenCodeTodo>? = null,
        /** Slash commands and skills the CLI reports at startup. */
        val slashCommands: List<String>? = null,
        val skills: List<String>? = null,
        val rateLimit: SubscriptionRateLimit? = null,
        val turnFinished: Boolean = false,
        val errorMessage: String? = null,
        /** The conversation's running cost total from a result line, for the runtime to keep. */
        val costTotal: Double? = null,
    )

    private var costBaseline: Double? = costBaseline

    private val modelReference = model?.let(ClaudeModels::reference)

    /** Assistant messages of the running turn, oldest first: the turn's output and cost go on the last. */
    private val turnMessageIds = mutableListOf<String>()

    private var currentMessageId: String? = null

    /** Whether the process has had no message yet. It may have been started while that is still being written. */
    @Volatile
    var awaitsFirstMessage: Boolean = true
        private set

    @Volatile
    var turnFinished: Boolean = true
        private set

    fun beginTurn() {
        awaitsFirstMessage = false
        turnFinished = false
        turnMessageIds.clear()
    }

    /** Tool calls that have not received a matching tool_result from Claude Code yet. */
    private val openTools = linkedMapOf<String, OpenTool>()

    /**
     * Remembers which main-thread message owns each top-level `tool_use` id even after its
     * `tool_result` removes it from [openTools], so late subagent events and on-disk subagent
     * transcripts still resolve their parent.
     */
    private val toolOriginMessageIds = linkedMapOf<String, String>()
    private val messagesById = linkedMapOf<String, OpenCodeMessage>()

    /**
     * Subagent conversations keyed by the `parent_tool_use_id` of the `Task`/`Agent` call that
     * spawned them. Keeping one accumulator per parent call isolates parallel subagents from each
     * other and from the main thread's [currentMessageId], [turnMessageIds], and `TodoWrite` list.
     */
    private val subagents = linkedMapOf<String, SubagentAccumulator>()

    /** Maps a child `tool_use_id` emitted inside a subagent back to its immediate parent call id. */
    private val childParentToolIds = linkedMapOf<String, String>()

    /** Ids of the `Task`/`Agent` calls seen so far. */
    private val subagentCallIds = hashSetOf<String>()

    /**
     * Background subagents (`run_in_background`) that have launched but not reported yet. Their
     * `tool_result` only says the agent was started; the result comes later in a separate
     * `<task-notification>` user message, which [applyTaskNotifications] uses to settle the card.
     */
    private val pendingAsyncSubagents = linkedSetOf<String>()

    /**
     * Background subagents by the agent id Claude Code gives them. A later notification for the
     * same agent can name only that id (`<task-id>`), not the tool call.
     */
    private val asyncSubagentByAgentId = linkedMapOf<String, String>()

    /** Task notifications already applied, so reading a transcript again changes nothing. */
    private val appliedTaskNotifications = hashSetOf<TaskNotification>()

    /** Whether a background subagent of this conversation is still working. */
    val hasPendingAsyncSubagents: Boolean
        get() = pendingAsyncSubagents.isNotEmpty()

    private data class OpenTool(
        val messageId: String,
        val partId: String,
    )

    private class SubagentAccumulator {
        var currentMessageId: String? = null

        /** Synthetic id allocated when deltas arrive without a preceding `message_start`. */
        var syntheticMessageId: String? = null
        val parts = linkedMapOf<String, OpenCodePart>()
        val openTools = linkedSetOf<String>()
    }

    fun parse(line: String): Parsed {
        val root = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return Parsed()
        val parentToolUseId = parentToolUseIdOf(root)
        return when (root.string("type")) {
            "system" ->
                if (parentToolUseId != null) {
                    Parsed()
                } else if (root.string("subtype") == "api_retry") {
                    parseApiRetry(root)
                } else {
                    Parsed(
                        claudeSessionId = root.string("session_id"),
                        resolvedModel = root.string("model"),
                        slashCommands = root.stringList("slash_commands"),
                        skills = root.stringList("skills"),
                    )
                }
            "assistant" ->
                if (parentToolUseId != null) {
                    parseSubagentMessage(root, parentToolUseId, role = "assistant")
                } else {
                    parseModelMessage(root, role = "assistant")
                }
            "user" ->
                if (parentToolUseId != null) {
                    parseSubagentMessage(root, parentToolUseId, role = "user")
                } else {
                    parseModelMessage(root, role = "user")
                }
            "stream_event" ->
                if (parentToolUseId != null) {
                    parseSubagentPartialDelta(root, parentToolUseId)
                } else {
                    parsePartialDelta(root)
                }
            "rate_limit_event" -> Parsed(rateLimit = ClaudeRateLimits.parse(root))
            "result" -> parseResult(root)
            else -> Parsed()
        }
    }

    /**
     * Feeds one `user` or `assistant` entry from an on-disk Claude Code transcript through the same
     * block parser and tool-result routing as live streaming.
     *
     * Unlike `--output-format stream-json`, transcripts include real user prompts alongside tool
     * results, so non-`tool_result` user blocks keep `role = "user"` and every message keeps the
     * entry's original [timestampMillis] instead of wall-clock `now()`. Entries carrying a
     * `parent_tool_use_id` / `parentToolUseId` (sidechain entries) are routed under their parent
     * `Task`/`Agent` call identically to live streaming.
     */
    internal fun parseTranscriptLine(
        root: JsonObject,
        timestampMillis: Long? = null,
    ): Parsed {
        val type = root.string("type")
        if (type != "assistant" && type != "user") return Parsed()
        val parentToolUseId = parentToolUseIdOf(root)
        if (parentToolUseId != null) {
            return parseSubagentMessage(root, parentToolUseId, role = type)
        }
        return parseModelMessage(
            root = root,
            role = type,
            preserveUserRole = true,
            fallbackMessageId = root.string("uuid"),
            timestampMillis = timestampMillis,
        )
    }

    /**
     * Feeds one `user` or `assistant` entry from a separate `<session>/subagents/agent-*.jsonl`
     * transcript file under [parentToolUseId] so reopened chats render the exact same subagent
     * conversation as live streaming.
     */
    internal fun parseSubagentTranscriptLine(
        parentToolUseId: String,
        root: JsonObject,
    ): Parsed {
        val type = root.string("type")
        if (type != "assistant" && type != "user") return Parsed()
        return parseSubagentMessage(root, parentToolUseId, role = type)
    }

    /**
     * Returns all messages assembled so far in chronological order, settling any still-running tool
     * calls to `"error"` because a static transcript has no live stream left to finish them.
     */
    internal fun finishTranscriptMessages(): List<OpenCodeMessage> {
        if (openTools.isNotEmpty()) {
            openTools.keys.forEach { callId -> settleSubagentOpenTools(callId, "error", error = null) }
            val openByMessage = openTools.values.groupBy(OpenTool::messageId)
            openByMessage.forEach { (messageId, tools) ->
                val original = messagesById[messageId] ?: return@forEach
                val openPartIds = tools.mapTo(mutableSetOf(), OpenTool::partId)
                val updatedParts =
                    original.parts.map { part ->
                        if (part.id !in openPartIds || part.type != "tool") {
                            part
                        } else {
                            attachSubagentParts(part).let { withChildren ->
                                withChildren.copy(state = withChildren.state.orEmpty() + ("status" to JsonPrimitive("error")))
                            }
                        }
                    }
                messagesById[messageId] = original.copy(parts = updatedParts)
            }
            openTools.clear()
        }
        // A background subagent whose result never arrived (the chat was stopped, or the app or the
        // CLI died while it worked) is not still running when its transcript is read back.
        if (pendingAsyncSubagents.isNotEmpty()) {
            pendingAsyncSubagents.forEach { callId ->
                settleSubagentOpenTools(callId, "error", error = null)
                val messageId = toolOriginMessageIds[callId] ?: return@forEach
                val original = messagesById[messageId] ?: return@forEach
                messagesById[messageId] =
                    original.copy(
                        parts =
                            original.parts.map { part ->
                                if (part.id != callId) {
                                    part
                                } else {
                                    attachSubagentParts(
                                        part,
                                    ).let { it.copy(state = it.state.orEmpty() + ("status" to JsonPrimitive("error"))) }
                                }
                            },
                    )
            }
            pendingAsyncSubagents.clear()
        }
        return messagesById.values.toList()
    }

    private fun parseModelMessage(
        root: JsonObject,
        role: String,
        preserveUserRole: Boolean = false,
        fallbackMessageId: String? = null,
        timestampMillis: Long? = null,
    ): Parsed {
        val message = root["message"] as? JsonObject ?: return Parsed()
        val content = message["content"]
        // A plain string content block is valid in the protocol for simple user turns.
        val blocks: List<JsonObject> =
            when (content) {
                is JsonArray -> content.mapNotNull { it as? JsonObject }
                is JsonPrimitive -> listOf(JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to content)))
                else -> emptyList()
            }
        if (blocks.isEmpty()) return Parsed()
        // Claude Code reports a finished background task to the model as a user message. It is
        // not something the user typed, so it never becomes a chat bubble; a subagent's result in
        // it settles that subagent's card instead.
        if (role == "user") {
            taskNotificationTexts(root, blocks)?.let {
                    texts ->
                return applyTaskNotifications(texts.flatMap(::taskNotificationsIn))
            }
            // The CLI also injects text for the model alone, such as a loaded skill's
            // instructions, and marks it synthetic. It is not part of the conversation.
            val isSynthetic = (root["isSynthetic"] as? JsonPrimitive)?.contentOrNull == "true"
            if (isSynthetic && blocks.none { it.string("type") == "tool_result" }) return Parsed()
        }
        if (preserveUserRole && role == "user") {
            val (toolResults, userBlocks) = blocks.partition { it.string("type") == "tool_result" }
            if (toolResults.isNotEmpty() && userBlocks.isNotEmpty()) {
                val first =
                    applyMessageBlocks(
                        root = root,
                        message = message,
                        blocks = toolResults,
                        effectiveRole = "assistant",
                        routeToolResults = true,
                        fallbackMessageId = fallbackMessageId,
                        timestampMillis = timestampMillis,
                    )
                val second =
                    applyMessageBlocks(
                        root = root,
                        message = message,
                        blocks = userBlocks,
                        effectiveRole = "user",
                        routeToolResults = false,
                        fallbackMessageId = fallbackMessageId,
                        timestampMillis = timestampMillis,
                    )
                return Parsed(
                    events = first.events + second.events,
                    messages = first.messages + second.messages,
                    claudeSessionId = first.claudeSessionId ?: second.claudeSessionId,
                    resolvedModel = first.resolvedModel ?: second.resolvedModel,
                    todos = second.todos ?: first.todos,
                )
            }
            val isToolResultOnly = toolResults.isNotEmpty()
            return applyMessageBlocks(
                root = root,
                message = message,
                blocks = blocks,
                effectiveRole = if (isToolResultOnly) "assistant" else "user",
                routeToolResults = isToolResultOnly,
                fallbackMessageId = fallbackMessageId,
                timestampMillis = timestampMillis,
            )
        }
        // Tool results arrive on a "user" message; surfacing them as assistant activity keeps the
        // transcript readable instead of interleaving fake user turns.
        val effectiveRole = if (role == "user") "assistant" else role
        return applyMessageBlocks(
            root = root,
            message = message,
            blocks = blocks,
            effectiveRole = effectiveRole,
            routeToolResults = true,
            fallbackMessageId = fallbackMessageId,
            timestampMillis = timestampMillis,
        )
    }

    private fun applyMessageBlocks(
        root: JsonObject,
        message: JsonObject,
        blocks: List<JsonObject>,
        effectiveRole: String,
        routeToolResults: Boolean,
        fallbackMessageId: String?,
        timestampMillis: Long?,
    ): Parsed {
        // Claude Code reports tool results on a fresh "user" message with its own (or no) id, but
        // each result belongs to the assistant message whose tool_use block it answers. Route it
        // back there so the still-running tool card is updated in place instead of being left stuck
        // while a second, orphaned "completed" copy appears elsewhere.
        val originMessageId =
            if (routeToolResults) {
                blocks.firstNotNullOfOrNull { block ->
                    if (block.string("type") == "tool_result") {
                        val toolUseId = block.string("tool_use_id")
                        openTools[toolUseId]?.messageId ?: toolOriginMessageIds[toolUseId]
                    } else {
                        null
                    }
                }
            } else {
                null
            }
        val messageId = originMessageId ?: message.string("id") ?: fallbackMessageId ?: newMessageId()
        currentMessageId = messageId
        val newParts =
            buildList {
                blocks.forEachIndexed { index, block ->
                    val parsedPart = parseContentBlock(messageId, block, index) ?: return@forEachIndexed
                    val asyncLaunch =
                        block.string("type") == "tool_result" &&
                            parsedPart.id in subagentCallIds &&
                            isAsyncSubagentLaunch(block, root)
                    val part =
                        when {
                            block.string("type") != "tool_result" -> parsedPart
                            asyncLaunch -> asAsyncLaunch(enrichToolResultFromRoot(parsedPart, root))
                            else -> enrichToolResultFromRoot(parsedPart, root)
                        }
                    add(part)
                    val partId = part.id ?: return@forEachIndexed
                    when (block.string("type")) {
                        "tool_use" -> {
                            openTools[partId] = OpenTool(messageId, partId)
                            toolOriginMessageIds[partId] = messageId
                            if (isSubagentToolName(part.tool)) subagentCallIds += partId
                        }
                        "tool_result" -> {
                            val callId = block.string("tool_use_id") ?: partId
                            openTools.remove(callId)
                            if (asyncLaunch) {
                                // The agent has only been started; it keeps working after this.
                                pendingAsyncSubagents += callId
                                asyncAgentIdOf(block, root)?.let { asyncSubagentByAgentId[it] = callId }
                            } else {
                                val failed = block["is_error"]?.jsonPrimitive?.contentOrNull == "true"
                                settleSubagentOpenTools(callId, if (failed) "error" else "completed", error = null)
                            }
                        }
                    }
                }
            }
        if (newParts.isEmpty()) return Parsed()
        val existing = messagesById[messageId]
        // Each API response's usage, deduplicated by message id since every block of one response
        // repeats it. Input and cache counts are exact here; output is a placeholder from the
        // response's start, so it is left out and the turn's real total is added from the result.
        // Check root.type rather than message.role because stream-json assistant events may omit
        // `message.role`.
        val stepTokens = if (root.string("type") == "assistant" && originMessageId == null) usageOf(message["usage"]) else null
        if (stepTokens != null && messageId !in turnMessageIds) turnMessageIds += messageId
        // Merge rather than replace: a tool_result routed back onto an earlier assistant message
        // must update that message's existing tool part in place while preserving its tool name,
        // input, and any grouped subagent parts, not wipe them out.
        val mergedParts =
            if (existing != null) {
                val byId = linkedMapOf<String?, OpenCodePart>()
                existing.parts.forEach { byId[it.id] = it }
                newParts.forEach { incoming ->
                    val merged = mergePart(byId[incoming.id], incoming)
                    byId[merged.id] = attachSubagentParts(merged)
                }
                byId.values.toList()
            } else {
                newParts.map(::attachSubagentParts)
            }
        val emittedParts =
            newParts.map { incoming ->
                mergedParts.firstOrNull { it.id == incoming.id } ?: incoming
            }
        val baseInfo =
            if (existing != null) {
                if (timestampMillis != null) {
                    val prev = existing.info.time
                    val created = minOf(prev.created, timestampMillis)
                    val updated = maxOf(prev.updated ?: prev.created, timestampMillis)
                    existing.info.copy(time = prev.copy(created = created, updated = updated))
                } else {
                    existing.info
                }
            } else {
                OpenCodeMessageInfo(
                    id = messageId,
                    sessionId = sessionId,
                    role = effectiveRole,
                    time = timestampMillis?.let { OpenCodeTime(it, it) } ?: now(),
                    agent = if (effectiveRole == "assistant") "claude" else null,
                    model = modelReference,
                )
            }
        val info = if (stepTokens != null) baseInfo.copy(tokens = stepTokens) else baseInfo
        val parsedMessage = OpenCodeMessage(info = info, parts = mergedParts)
        messagesById[messageId] = parsedMessage
        return Parsed(
            events = emittedParts.map { OpenCodeEvent.MessagePartUpdated(it) },
            messages = listOf(parsedMessage),
            claudeSessionId = root.string("session_id"),
            resolvedModel = message.string("model"),
            todos = blocks.firstNotNullOfOrNull(::parseTodos),
        )
    }

    /**
     * Routes a stream-json or transcript message carrying a non-null `parent_tool_use_id` into its
     * parent `Task`/`Agent` tool part instead of emitting it as a top-level message on the main
     * timeline.
     *
     * Plain-text `user` blocks inside a subagent are the echoed prompt that the parent tool's
     * `input.prompt` already carries, so only `tool_result` blocks are processed on subagent `user`
     * lines.
     */
    private fun parseSubagentMessage(
        root: JsonObject,
        parentToolUseId: String,
        role: String,
    ): Parsed {
        val message = root["message"] as? JsonObject ?: return Parsed()
        val blocks = contentBlocksOf(message["content"])
        if (blocks.isEmpty()) return Parsed()
        val accumulator = subagents.getOrPut(parentToolUseId) { SubagentAccumulator() }
        val realMessageId = message.string("id") ?: root.string("uuid")
        val subMessageId = realMessageId ?: accumulator.currentMessageId ?: newMessageId()
        if (role == "assistant") {
            val syntheticId = accumulator.syntheticMessageId
            if (realMessageId != null && syntheticId != null && syntheticId != realMessageId) {
                rekeySyntheticSubagentParts(accumulator, syntheticId, realMessageId)
                accumulator.syntheticMessageId = null
            }
            accumulator.currentMessageId = subMessageId
        } else {
            // A user turn (tool_result) separates assistant turns; clearing currentMessageId keeps
            // the next turn's partial deltas from appending onto the prior assistant message.
            accumulator.currentMessageId = null
        }
        var changed = false
        blocks.forEachIndexed { index, block ->
            val blockType = block.string("type")
            if (role == "user" && blockType != "tool_result") return@forEachIndexed
            val parsedPart = parseContentBlock(subMessageId, block, index) ?: return@forEachIndexed
            val incoming =
                if (blockType == "tool_result") {
                    enrichToolResultFromRoot(parsedPart, root)
                } else {
                    parsedPart
                }
            val partId = incoming.id ?: return@forEachIndexed
            when (blockType) {
                "tool_use" -> {
                    accumulator.openTools += partId
                    childParentToolIds[partId] = parentToolUseId
                }
                "tool_result" -> {
                    val callId = block.string("tool_use_id") ?: partId
                    accumulator.openTools.remove(callId)
                    val failed = block["is_error"]?.jsonPrimitive?.contentOrNull == "true"
                    settleSubagentOpenTools(callId, if (failed) "error" else "completed", error = null)
                }
            }
            val merged = mergePart(accumulator.parts[partId], incoming)
            accumulator.parts[partId] = attachSubagentParts(merged)
            changed = true
        }
        return if (changed) syncSubagentToParent(parentToolUseId) else Parsed()
    }

    /**
     * Moves any text/reasoning parts accumulated under [syntheticId] (before a real message id was
     * seen) onto [realMessageId] while preserving chronological order, so a finalized block with
     * [realMessageId] overwrites them in place and a tool-only line does not drop them.
     */
    private fun rekeySyntheticSubagentParts(
        accumulator: SubagentAccumulator,
        syntheticId: String,
        realMessageId: String,
    ) {
        val entries = accumulator.parts.entries.toList()
        accumulator.parts.clear()
        entries.forEach { (key, part) ->
            when (key) {
                "$syntheticId-text" -> {
                    val newKey = "$realMessageId-text"
                    accumulator.parts[newKey] = part.copy(id = newKey, messageId = realMessageId)
                }
                "$syntheticId-reasoning" -> {
                    val newKey = "$realMessageId-reasoning"
                    accumulator.parts[newKey] = part.copy(id = newKey, messageId = realMessageId)
                }
                else -> accumulator.parts[key] = part
            }
        }
    }

    private fun parseSubagentPartialDelta(
        root: JsonObject,
        parentToolUseId: String,
    ): Parsed {
        val event = root["event"] as? JsonObject ?: return Parsed()
        val accumulator = subagents.getOrPut(parentToolUseId) { SubagentAccumulator() }
        when (event.string("type")) {
            "message_start" -> {
                val messageId = (event["message"] as? JsonObject)?.string("id")
                if (messageId != null) {
                    accumulator.currentMessageId = messageId
                    accumulator.syntheticMessageId = null
                }
                return Parsed()
            }
            "message_stop" -> {
                accumulator.currentMessageId = null
                return Parsed()
            }
        }
        val delta = event["delta"] as? JsonObject ?: return Parsed()
        val text = delta.string("text") ?: delta.string("thinking") ?: return Parsed()
        val field = if (delta.string("type") == "thinking_delta") "reasoning" else "text"
        val subMessageId =
            accumulator.currentMessageId ?: newMessageId().also {
                accumulator.currentMessageId = it
                accumulator.syntheticMessageId = it
            }
        val partId = "$subMessageId-$field"
        val existing = accumulator.parts[partId]
        accumulator.parts[partId] =
            if (existing != null) {
                existing.copy(text = existing.text.orEmpty() + text)
            } else {
                OpenCodePart(
                    id = partId,
                    sessionId = sessionId,
                    messageId = subMessageId,
                    type = if (field == "reasoning") "reasoning" else "text",
                    text = text,
                )
            }
        return syncSubagentToParent(parentToolUseId)
    }

    /**
     * Writes the encoded child parts of [parentToolUseId] onto its parent `Task`/`Agent` tool part
     * and propagates upward if that parent is itself nested inside another subagent.
     */
    private fun syncSubagentToParent(parentToolUseId: String): Parsed {
        val encoded = encodeSubagentParts(parentToolUseId) ?: return Parsed()
        val grandParentId = childParentToolIds[parentToolUseId]
        if (grandParentId != null) {
            val grandAccumulator = subagents[grandParentId] ?: return Parsed()
            val parentPart = grandAccumulator.parts[parentToolUseId] ?: return Parsed()
            grandAccumulator.parts[parentToolUseId] =
                parentPart.copy(state = parentPart.state.orEmpty() + (SUBAGENT_PARTS_STATE_KEY to encoded))
            return syncSubagentToParent(grandParentId)
        }
        val originMessageId = openTools[parentToolUseId]?.messageId ?: toolOriginMessageIds[parentToolUseId] ?: return Parsed()
        val original = messagesById[originMessageId] ?: return Parsed()
        var updatedParentPart: OpenCodePart? = null
        val updatedParts =
            original.parts.map { part ->
                if (part.id == parentToolUseId && part.type == "tool") {
                    part.copy(state = part.state.orEmpty() + (SUBAGENT_PARTS_STATE_KEY to encoded)).also {
                        updatedParentPart = it
                    }
                } else {
                    part
                }
            }
        val emitted = updatedParentPart ?: return Parsed()
        val updatedMessage = original.copy(parts = updatedParts)
        messagesById[originMessageId] = updatedMessage
        return Parsed(
            events = listOf(OpenCodeEvent.MessagePartUpdated(emitted)),
            messages = listOf(updatedMessage),
        )
    }

    private fun attachSubagentParts(part: OpenCodePart): OpenCodePart {
        if (part.type != "tool") return part
        val callId = part.id ?: return part
        val encoded = encodeSubagentParts(callId) ?: return part
        return part.copy(state = part.state.orEmpty() + (SUBAGENT_PARTS_STATE_KEY to encoded))
    }

    private fun encodeSubagentParts(parentToolUseId: String): JsonArray? {
        val accumulator = subagents[parentToolUseId] ?: return null
        if (accumulator.parts.isEmpty()) return null
        return JsonArray(
            accumulator.parts.values.map { child ->
                json.encodeToJsonElement(OpenCodePart.serializer(), child)
            },
        )
    }

    private fun settleSubagentOpenTools(
        parentToolUseId: String,
        status: String,
        error: String?,
    ) {
        val accumulator = subagents[parentToolUseId] ?: return
        if (accumulator.openTools.isEmpty()) return
        val toSettle = accumulator.openTools.toList()
        accumulator.openTools.clear()
        toSettle.forEach { childId ->
            settleSubagentOpenTools(childId, status, error)
            val child = accumulator.parts[childId] ?: return@forEach
            if (child.type != "tool") return@forEach
            val terminal =
                buildMap<String, JsonElement> {
                    put("status", JsonPrimitive(status))
                    if (error != null) put("error", JsonPrimitive(error))
                }
            accumulator.parts[childId] = attachSubagentParts(child.copy(state = child.state.orEmpty() + terminal))
        }
    }

    /**
     * Applies [entry] only if it is a task notification Claude Code wrote to the transcript, and
     * nothing else: the runtime reads these lines from a running chat's transcript, and any other
     * line (a prompt or a tool result that merely mentions the tag) has already been shown live.
     */
    internal fun applyTranscriptTaskNotification(entry: JsonObject): Parsed {
        if (entry.string("type") != "user") return Parsed()
        val message = entry["message"] as? JsonObject ?: return Parsed()
        val blocks =
            when (val content = message["content"]) {
                is JsonArray -> content.mapNotNull { it as? JsonObject }
                is JsonPrimitive -> listOf(JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to content)))
                else -> emptyList()
            }
        val texts = taskNotificationTexts(entry, blocks) ?: return Parsed()
        return applyTaskNotifications(texts.flatMap(::taskNotificationsIn))
    }

    /**
     * The texts of a user entry that is a task notification rather than something the user typed:
     * marked so by `origin.kind`, or, where that is missing (stream-json), made only of text that
     * starts with the tag. Null for any other entry.
     */
    private fun taskNotificationTexts(
        root: JsonObject,
        blocks: List<JsonObject>,
    ): List<String>? {
        val texts = blocks.filter { it.string("type") == "text" }.map { it.string("text").orEmpty() }
        if (texts.isEmpty() || blocks.any { it.string("type") == "tool_result" }) return null
        val origin = (root["origin"] as? JsonObject)?.string("kind")
        return when {
            origin == TASK_NOTIFICATION_ORIGIN -> texts
            origin == null && texts.all { it.trimStart().startsWith("<task-notification>") } -> texts
            else -> null
        }
    }

    /**
     * Whether a subagent call's `tool_result` only reports that a background agent was started:
     * the transcript's `toolUseResult.isAsync`, or, where the stream leaves that out, the launch
     * notice Claude Code writes for the model.
     */
    private fun isAsyncSubagentLaunch(
        block: JsonObject,
        root: JsonObject,
    ): Boolean {
        val toolUseResult = (root["toolUseResult"] as? JsonObject) ?: (root["tool_use_result"] as? JsonObject)
        if ((toolUseResult?.get("isAsync") as? JsonPrimitive)?.booleanOrNull == true) return true
        return block.contentText().trimStart().startsWith(ASYNC_LAUNCH_NOTICE)
    }

    /** The agent id of a background launch: the transcript's `toolUseResult`, or the launch notice's `agentId:` line. */
    private fun asyncAgentIdOf(
        block: JsonObject,
        root: JsonObject,
    ): String? {
        val toolUseResult = (root["toolUseResult"] as? JsonObject) ?: (root["tool_use_result"] as? JsonObject)
        return toolUseResult?.string("agentId")?.takeIf(String::isNotBlank)
            ?: LAUNCH_AGENT_ID.find(block.contentText())?.groupValues?.get(1)
    }

    /** A launched background subagent: still running, and without the launch notice as its output. */
    private fun asAsyncLaunch(part: OpenCodePart): OpenCodePart =
        part.copy(state = part.state.orEmpty() - "output" + ("status" to JsonPrimitive("running")))

    /**
     * Updates the cards of background subagents named in [notices], by tool call or by agent id.
     *
     * A subagent that started background work of its own and ended its turn is reported with a
     * summary that it "is waiting on" that work: its card stays running and shows the interim
     * report. The next notice for the same agent (which may name only the agent id) settles it.
     * Notices for other background tasks, and notices already applied, change nothing.
     */
    private fun applyTaskNotifications(notices: List<TaskNotification>): Parsed {
        val events = mutableListOf<OpenCodeEvent>()
        val changed = linkedMapOf<String, OpenCodeMessage>()
        for (notice in notices) {
            val callId =
                notice.toolUseId?.takeIf { it in pendingAsyncSubagents || it in asyncSubagentByAgentId.values }
                    ?: notice.taskId?.let(asyncSubagentByAgentId::get)
                    ?: continue
            if (!appliedTaskNotifications.add(notice)) continue
            val messageId = toolOriginMessageIds[callId] ?: continue
            val message = changed[messageId] ?: messagesById[messageId] ?: continue
            val existing = message.parts.firstOrNull { it.id == callId } ?: continue
            // The summary reads `Agent "<description>" finished` or `... is waiting on its own background
            // tasks`; only the text after the quoted description is read, so a description that
            // happens to contain the phrase does not keep a finished agent running. This follows
            // Claude Code 2.1.332's wording: if it changes, a waiting agent is shown as finished with
            // its interim report until its final notice arrives (matched by agent id).
            val stillWorking = notice.status == "completed" && notice.summary.substringAfterLast('"').contains(STILL_WORKING_SUMMARY)
            val failed = !stillWorking && notice.status != "completed"
            val status =
                when {
                    stillWorking -> "running"
                    failed -> "error"
                    else -> "completed"
                }
            if (stillWorking) {
                pendingAsyncSubagents += callId
            } else {
                pendingAsyncSubagents.remove(callId)
                settleSubagentOpenTools(callId, status, error = null)
            }
            val terminal =
                buildMap<String, JsonElement> {
                    put("status", JsonPrimitive(status))
                    put("output", JsonPrimitive(notice.result))
                    if (failed) put("error", JsonPrimitive(notice.result.ifBlank { notice.status }))
                }
            val updated = attachSubagentParts(existing.copy(state = existing.state.orEmpty() - "error" + terminal))
            val updatedMessage = message.copy(parts = message.parts.map { if (it.id == callId) updated else it })
            messagesById[messageId] = updatedMessage
            changed[messageId] = updatedMessage
            events += OpenCodeEvent.MessagePartUpdated(updated)
        }
        return Parsed(events = events, messages = changed.values.toList())
    }

    private fun enrichToolResultFromRoot(
        part: OpenCodePart,
        root: JsonObject,
    ): OpenCodePart {
        val toolUseResult = (root["toolUseResult"] as? JsonObject) ?: (root["tool_use_result"] as? JsonObject) ?: return part
        val extras =
            buildMap<String, JsonElement> {
                toolUseResult.string("agentId")?.takeIf(String::isNotBlank)?.let {
                    put(SUBAGENT_AGENT_ID_STATE_KEY, JsonPrimitive(it))
                }
                toolUseResult.string("resolvedModel")?.takeIf(String::isNotBlank)?.let {
                    put(SUBAGENT_MODEL_STATE_KEY, JsonPrimitive(it))
                }
                toolUseResult.string("agentType")?.takeIf(String::isNotBlank)?.let {
                    put(SUBAGENT_TYPE_STATE_KEY, JsonPrimitive(it))
                }
            }
        if (extras.isEmpty()) return part
        return part.copy(state = part.state.orEmpty() + extras)
    }

    private fun mergePart(
        existing: OpenCodePart?,
        incoming: OpenCodePart,
    ): OpenCodePart {
        if (existing == null) return incoming
        if (existing.type == "tool" && incoming.type == "tool") {
            val mergedTool = if (incoming.tool == "tool" && existing.tool != null) existing.tool else incoming.tool
            return existing.copy(
                tool = mergedTool,
                callID = incoming.callID ?: existing.callID,
                state = existing.state.orEmpty() + incoming.state.orEmpty(),
            )
        }
        return incoming
    }

    private fun contentBlocksOf(content: JsonElement?): List<JsonObject> =
        when (content) {
            is JsonArray -> content.mapNotNull { it as? JsonObject }
            is JsonPrimitive -> listOf(JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to content)))
            else -> emptyList()
        }

    private fun parentToolUseIdOf(root: JsonObject): String? =
        (root.string("parent_tool_use_id") ?: root.string("parentToolUseId"))?.takeIf(String::isNotBlank)

    /**
     * The CLI is waiting to retry a failed API request, for example while the network is down.
     * Without this the chat keeps looking busy and never says why.
     */
    private fun parseApiRetry(root: JsonObject): Parsed {
        val retry =
            RunRetry(
                attempt = root.long("attempt")?.toInt() ?: 1,
                // The CLI sends an identifier such as "rate_limit".
                message = root.string("error")?.takeUnless { it == "unknown" }?.replace('_', ' '),
            )
        return Parsed(events = listOf(OpenCodeEvent.SessionStatusChanged(sessionId, "retry", retry)))
    }

    private fun parsePartialDelta(root: JsonObject): Parsed {
        val event = root["event"]?.jsonObject ?: return Parsed()
        // Stream the reply under the id its final `assistant` line will carry, so the two land on
        // the same message. Without this, a turn the user did not start (Claude Code answering a
        // background task's notification) showed its text twice: streamed under a made-up id,
        // then again under the real one.
        if (event.string("type") == "message_start") {
            (event["message"] as? JsonObject)?.string("id")?.takeIf(String::isNotBlank)?.let { currentMessageId = it }
            return Parsed()
        }
        val delta = event["delta"]?.jsonObject ?: return Parsed()
        val text = delta.string("text") ?: delta.string("thinking") ?: return Parsed()
        val messageId = currentMessageId ?: newMessageId().also { currentMessageId = it }
        val field = if (delta.string("type") == "thinking_delta") "reasoning" else "text"
        return Parsed(
            events = listOf(OpenCodeEvent.MessagePartDelta(sessionId, messageId, "$messageId-$field", field, text)),
        )
    }

    /**
     * The turn's end. Besides settling the turn, it carries what the turn used: the response's real
     * output token count (`usage`, this turn only) and the cost. `total_cost_usd` is a running total
     * for the whole conversation, so this turn's cost is its rise since the previous result. A total
     * below the baseline means the CLI started counting again (a `/clear`, or an older CLI that
     * resumes from zero), and then the total is this turn's cost. With no known baseline, or a
     * zeroed total after a crash, no cost is recorded rather than a wrong one.
     *
     * A turn that is stopped never reaches its result line (the process is ended), so it records its
     * steps' input but no output or cost; its spend shows up in the next turn's rise instead.
     *
     * This assumes a resumed CLI restores the conversation's earlier total, as current Claude Code
     * documents. One that restores nothing but then spends more than the saved total in its first
     * turn is under-counted by that total; the token counts are unaffected.
     */
    private fun parseResult(root: JsonObject): Parsed {
        turnFinished = true
        val claudeSessionId = root.string("session_id")
        val total = root.double("total_cost_usd")
        val base = costBaseline
        val zeroedByCrash = total == 0.0 && (base ?: 0.0) > 0.0
        val turnCost =
            when {
                total == null || zeroedByCrash || base == null -> null
                total >= base -> total - base
                else -> total
            }
        if (total != null && !zeroedByCrash) costBaseline = total
        val costTotal = costBaseline.takeIf { total != null }
        val isError = root["is_error"]?.jsonPrimitive?.contentOrNull == "true"
        val subtype = root.string("subtype")
        if (isError || (subtype != null && subtype != "success")) {
            val cliMessage = root.string("result") ?: subtype ?: "Claude Code reported an error"
            // `/login` cannot be run inside this app, so the CLI's own instruction is replaced with
            // a localised one that names the Settings section where sign-in is available.
            val signedOutHint = signInHintFor(cliMessage)
            val message = signedOutHint ?: cliMessage
            val settled = settleOpenTools(message)
            // The CLI can also have streamed the same sign-in text as an assistant reply. Replace
            // that part only when it is exactly the CLI message, so an ordinary answer that merely
            // mentions /login is never rewritten.
            val rewritten = signedOutHint?.let { rewriteSignInText(cliMessage, it) } ?: RewrittenMessages()
            // After settling and rewriting, so the usage goes onto the message as they left it: an
            // earlier copy would bring back running tools and the CLI's own sign-in text.
            val costed = recordTurnUsage(root, turnCost)
            val updatedMessages =
                (settled.messages + rewritten.messages + listOfNotNull(costed))
                    .associateBy { it.info.id }
                    .values
                    .toList()
            return Parsed(
                events =
                    settled.events + rewritten.events +
                        OpenCodeEvent.SessionError(sessionId, message) +
                        OpenCodeEvent.SessionIdle(sessionId),
                messages = updatedMessages,
                claudeSessionId = claudeSessionId,
                turnFinished = true,
                errorMessage = message,
                costTotal = costTotal,
            )
        }
        currentMessageId = null
        return Parsed(
            events = listOf(OpenCodeEvent.SessionIdle(sessionId)),
            messages = listOfNotNull(recordTurnUsage(root, turnCost)),
            claudeSessionId = claudeSessionId,
            turnFinished = true,
            costTotal = costTotal,
        )
    }

    /** Puts the turn's output tokens and cost on its last assistant message, the one that closed it. */
    private fun recordTurnUsage(
        root: JsonObject,
        cost: Double?,
    ): OpenCodeMessage? {
        val lastId = turnMessageIds.lastOrNull() ?: return null
        val last = messagesById[lastId] ?: return null
        val output = (root["usage"] as? JsonObject)?.long("output_tokens")
        val tokens = last.info.tokens?.let { if (output != null) it.copy(output = output) else it }
        if (tokens == last.info.tokens && cost == null) return null
        val updated = last.copy(info = last.info.copy(tokens = tokens, cost = cost ?: last.info.cost))
        messagesById[lastId] = updated
        return updated
    }

    private data class RewrittenMessages(
        val messages: List<OpenCodeMessage> = emptyList(),
        val events: List<OpenCodeEvent> = emptyList(),
    )

    /** The localised sign-in hint when [message] is the CLI asking for `/login`, else null. */
    private fun signInHintFor(message: String): String? {
        val trimmed = message.trim()
        val isSignInFailure =
            trimmed.contains("Please run /login") ||
                trimmed.startsWith("Failed to authenticate: OAuth session expired")
        return messages.notSignedIn.takeIf { isSignInFailure }
    }

    /**
     * Replaces assistant text parts that consist of the CLI's sign-in message with [hint].
     *
     * Matching the whole text, not a substring, keeps ordinary answers that mention `/login` as
     * the user wrote or the model answered them.
     */
    private fun rewriteSignInText(
        cliMessage: String,
        hint: String,
    ): RewrittenMessages {
        val raw = cliMessage.trim()
        val changed = mutableListOf<OpenCodeMessage>()
        val events = mutableListOf<OpenCodeEvent>()
        messagesById.forEach { (id, message) ->
            var rewritten = false
            val parts =
                message.parts.map { part ->
                    if (part.type == "text" && part.text?.trim() == raw) {
                        rewritten = true
                        part.copy(text = hint).also { events += OpenCodeEvent.MessagePartUpdated(it) }
                    } else {
                        part
                    }
                }
            if (rewritten) {
                val updated = message.copy(parts = parts)
                messagesById[id] = updated
                changed += updated
            }
        }
        return RewrittenMessages(changed, events)
    }

    private data class SettledTools(
        val messages: List<OpenCodeMessage>,
        val events: List<OpenCodeEvent>,
    )

    /** Persists a terminal state for tools whose result was lost with the failed API turn. */
    private fun settleOpenTools(error: String): SettledTools {
        if (openTools.isEmpty()) return SettledTools(emptyList(), emptyList())
        val settledPartIds = openTools.keys.toSet()
        settledPartIds.forEach { callId -> settleSubagentOpenTools(callId, "error", error) }
        val openByMessage = openTools.values.groupBy(OpenTool::messageId)
        val messages =
            openByMessage.mapNotNull { (messageId, tools) ->
                val original = messagesById[messageId] ?: return@mapNotNull null
                val openPartIds = tools.mapTo(mutableSetOf(), OpenTool::partId)
                val updatedParts =
                    original.parts.map { part ->
                        if (part.id !in openPartIds || part.type != "tool") {
                            part
                        } else {
                            attachSubagentParts(part).let { withChildren ->
                                withChildren.copy(
                                    state =
                                        withChildren.state.orEmpty() +
                                            mapOf(
                                                "status" to JsonPrimitive("error"),
                                                "error" to JsonPrimitive(error),
                                            ),
                                )
                            }
                        }
                    }
                val updated = original.copy(parts = updatedParts)
                messagesById[messageId] = updated
                updated
            }
        val events =
            messages.flatMap { message ->
                message.parts.filter { part ->
                    part.type == "tool" && part.id?.let(settledPartIds::contains) == true
                }
                    .map(OpenCodeEvent::MessagePartUpdated)
            }
        openTools.clear()
        return SettledTools(messages, events)
    }

    private fun parseContentBlock(
        messageId: String,
        block: JsonObject,
        blockIndex: Int = 0,
    ): OpenCodePart? {
        val blockType = block.string("type") ?: return null
        return when (blockType) {
            "text" ->
                // Must match parsePartialDelta's id for the same field so the final full-message
                // replay overwrites the streamed-in text instead of appearing as a duplicate block.
                OpenCodePart("$messageId-text", sessionId, messageId, "text", text = block.string("text").orEmpty())
            "thinking" ->
                OpenCodePart(
                    "$messageId-reasoning",
                    sessionId,
                    messageId,
                    "reasoning",
                    text = block.string("thinking").orEmpty(),
                )
            "image" -> {
                val source = block["source"] as? JsonObject ?: return null
                if (source.string("type") != "base64") return null
                val mediaType = source.string("media_type") ?: return null
                val data = source.string("data") ?: return null
                OpenCodePart(
                    id = "$messageId-image-$blockIndex",
                    sessionId = sessionId,
                    messageId = messageId,
                    type = "file",
                    mime = mediaType,
                    url = "data:$mediaType;base64,$data",
                )
            }
            "tool_use" -> {
                val partId = block.string("id") ?: "$messageId-${UUID.randomUUID()}"
                OpenCodePart(
                    id = partId,
                    sessionId = sessionId,
                    messageId = messageId,
                    type = "tool",
                    tool = block.string("name") ?: "tool",
                    callID = partId,
                    state =
                        mapOf(
                            "status" to JsonPrimitive("running"),
                            "input" to (block["input"] ?: JsonObject(emptyMap())),
                        ),
                )
            }
            "tool_result" -> {
                val callId = block.string("tool_use_id") ?: block.string("id") ?: "$messageId-${UUID.randomUUID()}"
                val failed = block["is_error"]?.jsonPrimitive?.contentOrNull == "true"
                OpenCodePart(
                    id = callId,
                    sessionId = sessionId,
                    messageId = messageId,
                    type = "tool",
                    tool = "tool",
                    callID = callId,
                    state =
                        mapOf(
                            "status" to JsonPrimitive(if (failed) "error" else "completed"),
                            "output" to JsonPrimitive(block.contentText()),
                        ),
                )
            }
            else -> null
        }
    }

    /** TodoWrite carries the whole list each time, so the newest block is the current state. */
    private fun parseTodos(block: JsonObject): List<OpenCodeTodo>? {
        if (block.string("name") != "TodoWrite") return null
        val todos = (block["input"] as? JsonObject)?.get("todos") as? JsonArray ?: return null
        return todos.mapNotNull { entry ->
            val item = entry as? JsonObject ?: return@mapNotNull null
            val content = item.string("content") ?: item.string("activeForm") ?: return@mapNotNull null
            OpenCodeTodo(
                content = content,
                status = item.string("status") ?: "pending",
                priority = item.string("priority") ?: "medium",
            )
        }
    }

    private fun newMessageId(): String = "claude-${UUID.randomUUID()}"

    private fun now(): OpenCodeTime {
        val timestamp = System.currentTimeMillis()
        return OpenCodeTime(timestamp, timestamp)
    }

    companion object {
        /**
         * Key in a `Task`/`Agent` tool part's `state` holding the JSON array of child
         * [OpenCodePart]s streamed under its `parent_tool_use_id` or loaded from its on-disk
         * subagent transcript. Shared by live streaming and history parsing so both produce the
         * same persisted shape.
         */
        const val SUBAGENT_PARTS_STATE_KEY = "subagent_parts"

        /** Key in a `Task`/`Agent` tool part's `state` holding the subagent's `agentId`. */
        const val SUBAGENT_AGENT_ID_STATE_KEY = "subagent_agent_id"

        /** Key in a `Task`/`Agent` tool part's `state` holding the subagent's resolved model id. */
        const val SUBAGENT_MODEL_STATE_KEY = "subagent_model"

        /** Key in a `Task`/`Agent` tool part's `state` holding the subagent's resolved `agentType`. */
        const val SUBAGENT_TYPE_STATE_KEY = "subagent_type"

        /**
         * Claude Code names its subagent tool `Task` or `Agent` depending on CLI version. Compared
         * case-sensitively: OpenCode's own subagent tool is a lowercase `task`, and parts from every
         * runtime pass through the same card mapping.
         */
        fun isSubagentToolName(name: String?): Boolean = name == "Task" || name == "Agent"

        /** How Claude Code's `tool_result` for a background subagent begins. */
        internal const val ASYNC_LAUNCH_NOTICE = "Async agent launched successfully."

        /** The `agentId:` line of the launch notice, for a stream that leaves `tool_use_result` out. */
        private val LAUNCH_AGENT_ID = Regex("""(?m)^agentId:\s*([A-Za-z0-9_-]+)""")

        /** How a notice says the subagent ended its turn but its own background work goes on. */
        private const val STILL_WORKING_SUMMARY = "is waiting on"

        /** `origin.kind` of the transcript entry that reports a finished background task. */
        private const val TASK_NOTIFICATION_ORIGIN = "task-notification"

        private val TASK_NOTIFICATION = Regex("""<task-notification>(.*?)</task-notification>""", RegexOption.DOT_MATCHES_ALL)

        private fun tagValue(
            body: String,
            tag: String,
        ): String? = Regex("""<$tag>(.*?)</$tag>""", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1)?.trim()

        /** The `<task-notification>` blocks in [text] that name a tool call. */
        internal fun taskNotificationsIn(text: String): List<TaskNotification> {
            if (!text.contains("<task-notification>")) return emptyList()
            return TASK_NOTIFICATION.findAll(text).mapNotNull { match ->
                val body = match.groupValues[1]
                val toolUseId = tagValue(body, "tool-use-id")?.takeIf(String::isNotBlank)
                val taskId = tagValue(body, "task-id")?.takeIf(String::isNotBlank)
                if (toolUseId == null && taskId == null) return@mapNotNull null
                TaskNotification(
                    toolUseId = toolUseId,
                    taskId = taskId,
                    status = tagValue(body, "status").orEmpty(),
                    summary = tagValue(body, "summary").orEmpty(),
                    result = tagValue(body, "result").orEmpty(),
                )
            }.toList()
        }

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

        private fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()

        /** An Anthropic `usage` object's input and cache counts; output is filled in at the turn's end. */
        private fun usageOf(element: JsonElement?): OpenCodeSessionTokens? {
            val usage = element as? JsonObject ?: return null
            val input = usage.long("input_tokens") ?: return null
            return OpenCodeSessionTokens(
                input = input,
                cache =
                    OpenCodeCacheTokens(
                        read = usage.long("cache_read_input_tokens") ?: 0,
                        write = usage.long("cache_creation_input_tokens") ?: 0,
                    ),
            )
        }

        private fun JsonObject.stringList(key: String): List<String>? =
            (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

        /**
         * Tool result payloads are either a string or a list of content blocks. A picture among them is
         * left out: it has no text, and the chat would show its data as pages of base64.
         */
        private fun JsonObject.contentText(): String =
            when (val content = this["content"]) {
                null -> ""
                is JsonPrimitive -> content.contentOrNull.orEmpty()
                is JsonArray ->
                    content.jsonArray
                        .filterNot { (it as? JsonObject)?.string("type") == "image" }
                        .joinToString("\n") { element ->
                            (element as? JsonObject)?.let { it["text"] as? JsonPrimitive }?.contentOrNull
                                ?: element.toString()
                        }
                else -> content.toString()
            }
    }
}

/** A background task's completion, as Claude Code reports it to the model. */
internal data class TaskNotification(
    /** The tool call that started the task; a later notice for the same agent may leave it out. */
    val toolUseId: String?,
    /** The task's id: for a subagent, its agent id. */
    val taskId: String?,
    /** `completed`, or how the task ended otherwise. */
    val status: String,
    val summary: String,
    val result: String,
)
