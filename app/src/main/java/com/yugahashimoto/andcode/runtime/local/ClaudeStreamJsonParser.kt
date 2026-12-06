package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeCacheTokens
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeSessionTokens
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.OpenCodeTodo
import com.yugahashimoto.andcode.runtime.SubscriptionRateLimit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

    @Volatile
    var turnFinished: Boolean = false
        private set

    fun beginTurn() {
        turnFinished = false
        turnMessageIds.clear()
    }

    /** Tool calls that have not received a matching tool_result from Claude Code yet. */
    private val openTools = linkedMapOf<String, OpenTool>()
    private val messagesById = linkedMapOf<String, OpenCodeMessage>()

    private data class OpenTool(
        val messageId: String,
        val partId: String,
    )

    fun parse(line: String): Parsed {
        val root = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return Parsed()
        return when (root.string("type")) {
            "system" ->
                Parsed(
                    claudeSessionId = root.string("session_id"),
                    resolvedModel = root.string("model"),
                    slashCommands = root.stringList("slash_commands"),
                    skills = root.stringList("skills"),
                )
            "assistant" -> parseModelMessage(root, role = "assistant")
            "user" -> parseModelMessage(root, role = "user")
            "stream_event" -> parsePartialDelta(root)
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
     * entry's original [timestampMillis] instead of wall-clock `now()`.
     */
    internal fun parseTranscriptLine(
        root: JsonObject,
        timestampMillis: Long? = null,
    ): Parsed {
        val type = root.string("type")
        if (type != "assistant" && type != "user") return Parsed()
        return parseModelMessage(
            root = root,
            role = type,
            preserveUserRole = true,
            fallbackMessageId = root.string("uuid"),
            timestampMillis = timestampMillis,
        )
    }

    /**
     * Returns all messages assembled so far in chronological order, settling any still-running tool
     * calls to `"error"` because a static transcript has no live stream left to finish them.
     */
    internal fun finishTranscriptMessages(): List<OpenCodeMessage> {
        if (openTools.isNotEmpty()) {
            val openByMessage = openTools.values.groupBy(OpenTool::messageId)
            openByMessage.forEach { (messageId, tools) ->
                val original = messagesById[messageId] ?: return@forEach
                val openPartIds = tools.mapTo(mutableSetOf(), OpenTool::partId)
                val updatedParts =
                    original.parts.map { part ->
                        if (part.id !in openPartIds || part.type != "tool") {
                            part
                        } else {
                            part.copy(state = part.state.orEmpty() + ("status" to JsonPrimitive("error")))
                        }
                    }
                messagesById[messageId] = original.copy(parts = updatedParts)
            }
            openTools.clear()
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
                    if (block.string("type") == "tool_result") openTools[block.string("tool_use_id")]?.messageId else null
                }
            } else {
                null
            }
        val messageId = originMessageId ?: message.string("id") ?: fallbackMessageId ?: newMessageId()
        currentMessageId = messageId
        val newParts =
            buildList {
                blocks.forEachIndexed { index, block ->
                    val part = parseContentBlock(messageId, block, index) ?: return@forEachIndexed
                    add(part)
                    val partId = part.id ?: return@forEachIndexed
                    when (block.string("type")) {
                        "tool_use" -> openTools[partId] = OpenTool(messageId, partId)
                        "tool_result" -> openTools.remove(block.string("tool_use_id") ?: partId)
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
        // must update that message's existing tool part in place, not wipe out its other parts.
        val mergedParts =
            if (existing != null) {
                val byId = linkedMapOf<String?, OpenCodePart>()
                existing.parts.forEach { byId[it.id] = it }
                newParts.forEach { part ->
                    val previous = byId[part.id]
                    byId[part.id] =
                        if (previous != null && previous.type == "tool" && part.type == "tool") {
                            part.copy(
                                tool = previous.tool ?: part.tool,
                                state = previous.state.orEmpty() + part.state.orEmpty(),
                            )
                        } else {
                            part
                        }
                }
                byId.values.toList()
            } else {
                newParts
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
            events = newParts.map { OpenCodeEvent.MessagePartUpdated(it) },
            messages = listOf(parsedMessage),
            claudeSessionId = root.string("session_id"),
            resolvedModel = message.string("model"),
            todos = blocks.firstNotNullOfOrNull(::parseTodos),
        )
    }

    private fun parsePartialDelta(root: JsonObject): Parsed {
        val event = root["event"]?.jsonObject ?: return Parsed()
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
                            part.copy(
                                state =
                                    part.state.orEmpty() +
                                        mapOf(
                                            "status" to JsonPrimitive("error"),
                                            "error" to JsonPrimitive(error),
                                        ),
                            )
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

    private companion object {
        fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

        fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()

        /** An Anthropic `usage` object's input and cache counts; output is filled in at the turn's end. */
        fun usageOf(element: JsonElement?): OpenCodeSessionTokens? {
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

        fun JsonObject.stringList(key: String): List<String>? =
            (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

        /** Tool result payloads are either a string or a list of content blocks. */
        fun JsonObject.contentText(): String =
            when (val content = this["content"]) {
                null -> ""
                is JsonPrimitive -> content.contentOrNull.orEmpty()
                is JsonArray ->
                    content.jsonArray.joinToString("\n") { element ->
                        (element as? JsonObject)?.let { it["text"] as? JsonPrimitive }?.contentOrNull
                            ?: element.toString()
                    }
                else -> content.toString()
            }
    }
}
