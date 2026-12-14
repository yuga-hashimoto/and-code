package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.QuestionOption
import com.yugahashimoto.andcode.core.api.QuestionPrompt
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.core.api.RunRetry
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Translates Codex `app-server` thread/turn/item notifications (JSON-RPC v2 "app-server protocol")
 * into this app's [OpenCodeEvent]/[OpenCodeMessage] model.
 *
 * Verified against the real protocol schema (`codex app-server generate-json-schema`, 0.155.1) and
 * against a live, unauthenticated `codex app-server` process for the shapes that do not require an
 * API key: `thread/start`, `turn/start`, `item/started`/`item/completed` for a `userMessage`, and the
 * `error` notification's retry shape. See docs/CODEX.md for the exact transcripts.
 *
 * Codex's turn is not one message the way Claude Code's is: a single turn can carry several items
 * (reasoning, a shell command, an `agentMessage`) that this app renders as one assistant bubble with
 * several parts, the same grouping [ClaudeStreamJsonParser] uses for a Claude Code turn's tool calls
 * and text. A `userMessage` item is its own message instead, keyed by the item's own id.
 */
class CodexItemParser(
    private val storedMessages: ((String) -> List<OpenCodeMessage>)? = null,
) {
    data class Parsed(
        val events: List<OpenCodeEvent> = emptyList(),
        val messages: List<OpenCodeMessage> = emptyList(),
    )

    /** Steers split the reply in the timeline. Late events still update their original item. */
    private class Turn(val id: String) {
        val messages = mutableMapOf<String, OpenCodeMessage>()
        private val userItems = mutableSetOf<String>()
        private val itemMessages = mutableMapOf<String, String>()
        private var current = "codex-turn-$id"

        fun userItem(itemId: String) {
            if (userItems.add(itemId) && itemMessages.isNotEmpty()) current = "codex-turn-$id-after-$itemId"
        }

        fun messageId(itemId: String): String = itemMessages.getOrPut(itemId) { current }
    }

    private val turns = mutableMapOf<String, Turn>()

    private fun turn(id: String): Turn = turns.getOrPut(id) { Turn(id) }

    fun handleNotification(
        sessionId: String,
        method: String,
        params: JsonObject?,
    ): Parsed {
        val body = params ?: return Parsed()
        if (method == "item/completed" && storedMessages != null) {
            completedBackgroundCommand(sessionId, body)?.let { return it }
        }
        return when (method) {
            "item/started", "item/completed" -> handleItem(sessionId, body)
            "item/agentMessage/delta" -> handleAgentMessageDelta(sessionId, body)
            "turn/completed" -> handleTurnCompleted(sessionId, body)
            "turn/started" -> Parsed(events = listOf(OpenCodeEvent.SessionStatusChanged(sessionId, "busy")))
            "error" -> handleError(sessionId, body)
            else -> Parsed()
        }
    }

    // A completion after turn/completed must not recreate a one-part turn and overwrite the reply.
    private fun completedBackgroundCommand(
        sessionId: String,
        body: JsonObject,
    ): Parsed? {
        val turnId = body.string(CODEX_TURN_ID_KEY) ?: return null
        val item = body["item"] as? JsonObject
        val id = item?.string("id")
        if (turnId in turns || id == null || item.string("type") != "commandExecution") return null
        val prefix = "codex-turn-$turnId"
        // A turn can contain multiple replies separated by steers. Only update
        // the stored reply that actually owns this command.
        val saved =
            storedMessages?.invoke(sessionId)?.lastOrNull { message ->
                (message.info.id == prefix || message.info.id.startsWith("$prefix-after-")) &&
                    message.parts.any { it.id == id }
            } ?: return null
        return itemToPart(sessionId, saved.info.id, item)?.let { part ->
            val parts = saved.parts.map { if (it.id == id) part else it }
            Parsed(
                events = listOf(OpenCodeEvent.MessagePartUpdated(part, settled = true)),
                messages = listOf(saved.copy(parts = parts)),
            )
        }
    }

    private fun handleTurnCompleted(
        sessionId: String,
        body: JsonObject,
    ): Parsed {
        // TurnCompletedNotification's schema carries a full `turn` object (not a flat `turnId` the
        // way item/error notifications do) - confirmed against `codex app-server
        // generate-json-schema`'s TurnCompletedNotification definition, see docs/CODEX.md.
        body["turn"]?.jsonObject?.string("id")?.let(::forgetTurn)
        return Parsed(events = listOf(OpenCodeEvent.SessionIdle(sessionId)))
    }

    /** Drops the in-progress assistant message this parser was assembling for [turnId], if any. */
    fun forgetTurn(turnId: String) {
        turns.remove(turnId)
    }

    private fun handleAgentMessageDelta(
        sessionId: String,
        body: JsonObject,
    ): Parsed {
        val turnId = body.string(CODEX_TURN_ID_KEY) ?: return Parsed()
        // AgentMessageDeltaNotification's schema marks itemId required (no null in its type), so a
        // missing one means a shape this parser does not recognize - dropped rather than defaulted
        // to turnId, which would key this delta's streamed part differently from the "$id-text" id
        // itemToPart's agentMessage case builds once the item itself completes, leaving two parts
        // (stale streamed text plus the final text) that never coalesce into one.
        val itemId = body.string("itemId") ?: return Parsed()
        val delta = body.string("delta") ?: return Parsed()
        val turn = turn(turnId)
        val messageId = turn.messageId(itemId)
        val partId = "$itemId-text"
        // A process update can arrive between a delta and item/completed. Keep
        // the stream in the same part as the final item, which replaces it.
        val previous = turn.messages[messageId]?.parts?.firstOrNull { it.id == partId }
        val part =
            OpenCodePart(
                id = partId,
                sessionId = sessionId,
                messageId = messageId,
                type = "text",
                text = previous?.text.orEmpty() + delta,
            )
        val message = storeAssistantPart(turn, sessionId, messageId, part)
        return Parsed(
            events = listOf(OpenCodeEvent.MessagePartDelta(sessionId, messageId, partId, "text", delta, snapshot = part.text)),
            messages = listOf(message),
        )
    }

    private fun handleError(
        sessionId: String,
        body: JsonObject,
    ): Parsed {
        val error = body["error"]?.jsonObject
        val message = error?.string("message") ?: "Codex reported an error"
        val willRetry = (body["willRetry"] as? JsonPrimitive)?.content == "true"
        // A retryable transport hiccup ("Reconnecting... 2/5") is not the end of the turn. It is a
        // retry status, not a session error: every consumer treats SessionError as terminal, which
        // stopped the chat, failed scheduled runs and filed a crash report for an automatic retry.
        // A later `turn/completed` (success) or a non-retrying `error` (failure) settles the run.
        if (willRetry) {
            return Parsed(
                events =
                    listOf(
                        OpenCodeEvent.SessionStatusChanged(
                            sessionId = sessionId,
                            status = "retry",
                            retry = RunRetry(attempt = retryAttempt(message), message = message),
                        ),
                    ),
            )
        }
        body.string(CODEX_TURN_ID_KEY)?.let(::forgetTurn)
        return Parsed(events = listOf(OpenCodeEvent.SessionError(sessionId, message), OpenCodeEvent.SessionIdle(sessionId)))
    }

    /**
     * The attempt number in Codex's own retry text, e.g. `Reconnecting... 2/5`.
     *
     * Messages without an `N/M` pair ("Reconnecting... waiting for network") are the first attempt,
     * which is also what the UI falls back to.
     */
    private fun retryAttempt(message: String): Int = RETRY_ATTEMPT.find(message)?.groupValues?.get(1)?.toIntOrNull()?.coerceAtLeast(1) ?: 1

    private fun handleItem(
        sessionId: String,
        body: JsonObject,
    ): Parsed {
        val item = body["item"]?.jsonObject ?: return Parsed()
        val turnId = body.string(CODEX_TURN_ID_KEY) ?: return Parsed()
        return when (item.string("type")) {
            "userMessage" -> {
                item.string("id")?.let { turn(turnId).userItem(it) }
                handleUserMessage(sessionId, item)
            }
            else -> handleAssistantItem(sessionId, turnId, item)
        }
    }

    private fun handleUserMessage(
        sessionId: String,
        item: JsonObject,
    ): Parsed {
        val id = item.string("id") ?: return Parsed()
        val content = item["content"] as? JsonArray
        val text = content?.joinToString("") { (it as? JsonObject)?.string("text").orEmpty() }.orEmpty()
        val textPart = OpenCodePart(id = "$id-text", sessionId = sessionId, messageId = id, type = "text", text = text)
        val parts =
            buildList {
                add(textPart)
                content?.forEachIndexed { index, element ->
                    val contentItem = element as? JsonObject ?: return@forEachIndexed
                    userInputImagePart(id, sessionId, index, contentItem)?.let(::add)
                }
            }
        val message =
            OpenCodeMessage(
                info = OpenCodeMessageInfo(id = id, sessionId = sessionId, role = "user", time = now()),
                parts = parts,
            )
        // The composer already drew this prompt. A bare text event looks like assistant output
        // and may replace the local id before a poll can see the stored message. Publish the role
        // only and let transcript reconciliation adopt the stored id, text and attachments together.
        return Parsed(events = listOf(OpenCodeEvent.MessageUpdated(message.info)), messages = listOf(message))
    }

    /**
     * The `file` part for an image in a `userMessage` item's `content`, so an image the user attached
     * shows in the echoed transcript (and survives a reload) instead of being dropped because it
     * carries no `text`. The app sends images as `{"type":"image","url":"data:..."}` (see
     * `codexTurnInput`); a `localImage` path is resolved by the chat the same way
     * [imageGenerationPart]'s `savedPath` is. Any other content type (text, audio, skill, mention)
     * has no image to render and is ignored.
     */
    private fun userInputImagePart(
        messageId: String,
        sessionId: String,
        index: Int,
        contentItem: JsonObject,
    ): OpenCodePart? {
        val mime: String
        val url: String
        when (contentItem.string("type")) {
            "image" -> {
                url = contentItem.string("url")?.takeIf(String::isNotBlank) ?: return null
                mime =
                    url.substringAfter("data:", "").substringBefore(';')
                        .takeIf { it.startsWith("image/") }
                        ?: "image/png"
            }
            "localImage" -> {
                url = contentItem.string("path")?.takeIf(String::isNotBlank) ?: return null
                mime = imageMimeForPath(url)
            }
            else -> return null
        }
        val extension =
            when (mime) {
                "image/jpeg" -> "jpg"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                else -> "png"
            }
        return OpenCodePart(
            id = "$messageId-file-$index",
            sessionId = sessionId,
            messageId = messageId,
            type = "file",
            mime = mime,
            url = url,
            filename = "attachment-$index.$extension",
        )
    }

    private fun handleAssistantItem(
        sessionId: String,
        turnId: String,
        item: JsonObject,
    ): Parsed {
        val turn = turn(turnId)
        val messageId = turn.messageId(item.string("id") ?: return Parsed())
        val part = itemToPart(sessionId, messageId, item) ?: return Parsed()
        val message = storeAssistantPart(turn, sessionId, messageId, part)
        return Parsed(events = listOf(OpenCodeEvent.MessagePartUpdated(part)), messages = listOf(message))
    }

    private fun storeAssistantPart(
        turn: Turn,
        sessionId: String,
        messageId: String,
        part: OpenCodePart,
    ): OpenCodeMessage {
        val existing = turn.messages[messageId]
        val mergedParts =
            if (existing != null) {
                val byId = linkedMapOf<String?, OpenCodePart>()
                existing.parts.forEach { byId[it.id] = it }
                byId[part.id] = part
                byId.values.toList()
            } else {
                listOf(part)
            }
        val message =
            OpenCodeMessage(
                info =
                    existing?.info ?: OpenCodeMessageInfo(
                        id = messageId,
                        sessionId = sessionId,
                        role = "assistant",
                        time = now(),
                        agent = "codex",
                    ),
                parts = mergedParts,
            )
        turn.messages[messageId] = message
        return message
    }

    /**
     * One [OpenCodePart] per item type this app already has a part shape for.
     *
     * `commandExecution`/`fileChange`/`mcpToolCall` reuse the "tool" part shape
     * [ClaudeStreamJsonParser] already renders (`state.status`/`input`/`output`/`error`), so the
     * existing tool-call UI needs no Codex-specific branch. Item types this app cannot yet render
     * meaningfully (`webSearch`, `subAgentActivity`, ...) fall through to a plain
     * "tool" part carrying the raw item JSON, rather than disappearing silently.
     */
    // Only explicit structured messages qualify. Keep the entire fallback text on malformed input.
    private fun asyncQuestions(item: JsonObject): List<QuestionPrompt> {
        if (item.string("delivery") != "async") return emptyList()
        val questions = item["questions"] as? JsonArray ?: return emptyList()
        return questions.map { element ->
            val question = element as? JsonObject ?: return emptyList()
            val title = question["title"] as? JsonPrimitive ?: return emptyList()
            if (!title.isString || title.content.isBlank()) return emptyList()
            val options =
                when (val values = question["options"]) {
                    null, kotlinx.serialization.json.JsonNull -> emptyList()
                    is JsonArray ->
                        values.map { value ->
                            if (value !is JsonPrimitive || !value.isString || value.content.isBlank()) return emptyList()
                            QuestionOption(value.content)
                        }
                    else -> return emptyList()
                }
            QuestionPrompt(question = title.content, options = options)
        }
    }

    private fun itemToPart(
        sessionId: String,
        messageId: String,
        item: JsonObject,
    ): OpenCodePart? {
        val id = item.string("id") ?: return null
        return when (item.string("type")) {
            "agentMessage" ->
                OpenCodePart(
                    id = "$id-text",
                    sessionId = sessionId,
                    messageId = messageId,
                    type = "text",
                    text = item.string("text").orEmpty(),
                    asyncQuestions = asyncQuestions(item),
                )
            "reasoning" ->
                OpenCodePart(
                    id = "$id-reasoning",
                    sessionId = sessionId,
                    messageId = messageId,
                    type = "reasoning",
                    text = reasoningText(item),
                )
            "plan" ->
                OpenCodePart(
                    id = "$id-plan",
                    sessionId = sessionId,
                    messageId = messageId,
                    type = "text",
                    text = item.string("text").orEmpty(),
                )
            "commandExecution" ->
                OpenCodePart(
                    id = id,
                    sessionId = sessionId,
                    messageId = messageId,
                    type = "tool",
                    tool = "bash",
                    callID = id,
                    state =
                        mapOf(
                            "status" to JsonPrimitive(mapCommandStatus(item.string("status"))),
                            "input" to JsonPrimitive(item.string("command").orEmpty()),
                            "output" to JsonPrimitive(item.string("aggregatedOutput").orEmpty()),
                        ),
                )
            "fileChange" ->
                OpenCodePart(
                    id = id,
                    sessionId = sessionId,
                    messageId = messageId,
                    type = "tool",
                    tool = "patch",
                    callID = id,
                    state =
                        mapOf(
                            "status" to JsonPrimitive(mapCommandStatus(item.string("status"))),
                            "input" to (item["changes"] ?: JsonObject(emptyMap())),
                        ),
                )
            "mcpToolCall" ->
                OpenCodePart(
                    id = id,
                    sessionId = sessionId,
                    messageId = messageId,
                    type = "tool",
                    tool = item.string("tool") ?: "mcp",
                    callID = id,
                    state =
                        mapOf(
                            "status" to JsonPrimitive(mapCommandStatus(item.string("status"))),
                            "input" to (item["arguments"] ?: JsonObject(emptyMap())),
                            "output" to (item["result"] ?: JsonPrimitive("")),
                        ),
                )
            "imageGeneration" -> imageGenerationPart(id, sessionId, messageId, item)
            CODEX_SUBAGENT_ACTIVITY_TOOL -> subAgentActivityPart(id, sessionId, messageId, item)
            CODEX_COLLAB_AGENT_TOOL -> collabAgentToolCallPart(id, sessionId, messageId, item)
            // userMessage is routed to handleUserMessage before this is reached; every other item
            // type (webSearch, dynamicToolCall, sleep, imageView, functionCallOutput,
            // contextCompaction, hookPrompt, enteredReviewMode, exitedReviewMode) has no dedicated
            // rendering yet - carry it as a generic tool part with the raw item JSON rather than
            // dropping it.
            else ->
                OpenCodePart(
                    id = id,
                    sessionId = sessionId,
                    messageId = messageId,
                    type = "tool",
                    tool = item.string("type") ?: "codex",
                    callID = id,
                    state = mapOf("status" to JsonPrimitive("completed"), "input" to item),
                )
        }
    }

    /**
     * A Codex 0.172 `subAgentActivity` lifecycle record (`started`, `interacted`, `interrupted`,
     * `completed`).
     *
     * Each record is a point-in-time event rather than a long-running tool call (Codex emits one
     * item on `started` and a separate item on `completed`), so `state.status` is never set to
     * `"running"` — otherwise [CodexHistoryBackfill]'s `settleRunningTools` would rewrite historical
     * `started` entries to `"error"` and the activity bar would spin forever after a turn ends. The
     * UI derives the displayed Started/Finished/Failed badge from `state.kind` instead.
     */
    private fun subAgentActivityPart(
        id: String,
        sessionId: String,
        messageId: String,
        item: JsonObject,
    ): OpenCodePart {
        val kind = item.string("kind")?.takeIf(String::isNotBlank)
        val agentPath = item.string("agentPath")?.takeIf(String::isNotBlank)
        val agentName = codexAgentBasename(agentPath)
        val agentThreadId = item.string("agentThreadId")?.takeIf(String::isNotBlank)
        val model = item.string("model")?.takeIf(String::isNotBlank)
        val reasoningEffort = item.string("reasoningEffort")?.takeIf(String::isNotBlank)
        val status = if (kind == "interrupted" || kind == "failed" || kind == "error") "error" else "completed"
        val state =
            buildMap {
                put("status", JsonPrimitive(status))
                kind?.let { put("kind", JsonPrimitive(it)) }
                agentPath?.let { put("agentPath", JsonPrimitive(it)) }
                agentName?.let {
                    put("agentName", JsonPrimitive(it))
                    put("title", JsonPrimitive(it))
                }
                agentThreadId?.let { put("agentThreadId", JsonPrimitive(it)) }
                model?.let { put("model", JsonPrimitive(it)) }
                reasoningEffort?.let { put("reasoningEffort", JsonPrimitive(it)) }
            }
        return OpenCodePart(
            id = id,
            sessionId = sessionId,
            messageId = messageId,
            type = "tool",
            tool = CODEX_SUBAGENT_ACTIVITY_TOOL,
            callID = id,
            state = state,
        )
    }

    /**
     * A Codex 0.172 `collabAgentToolCall` item (`spawnAgent`, `wait`, `sendInput`, `closeAgent`,
     * etc.). Carries structured fields instead of the raw JSON dump so the chat renders plain-word
     * actions and lets the user open the target subagent thread when `receiverThreadIds` is present.
     */
    private fun collabAgentToolCallPart(
        id: String,
        sessionId: String,
        messageId: String,
        item: JsonObject,
    ): OpenCodePart {
        val collabTool = item.string("tool")?.takeIf(String::isNotBlank)
        val rawStatus = item.string("status")?.takeIf(String::isNotBlank)
        val receivers =
            (item["receiverThreadIds"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                .orEmpty()
        val prompt = item.string("prompt")?.takeIf(String::isNotBlank)
        val model = item.string("model")?.takeIf(String::isNotBlank)
        val reasoningEffort = item.string("reasoningEffort")?.takeIf(String::isNotBlank)
        val agentsStates = (item["agentsStates"] as? JsonObject)?.takeIf { it.isNotEmpty() }
        val state =
            buildMap {
                put("status", JsonPrimitive(mapCollabStatus(rawStatus)))
                collabTool?.let {
                    put("collabTool", JsonPrimitive(it))
                    put("title", JsonPrimitive(it))
                }
                rawStatus?.let { put("rawStatus", JsonPrimitive(it)) }
                if (receivers.isNotEmpty()) {
                    put("receiverThreadIds", JsonArray(receivers.map(::JsonPrimitive)))
                    put("agentThreadId", JsonPrimitive(receivers.first()))
                }
                prompt?.let { put("prompt", JsonPrimitive(it)) }
                model?.let { put("model", JsonPrimitive(it)) }
                reasoningEffort?.let { put("reasoningEffort", JsonPrimitive(it)) }
                agentsStates?.let { put("agentsStates", it) }
            }
        return OpenCodePart(
            id = id,
            sessionId = sessionId,
            messageId = messageId,
            type = "tool",
            tool = CODEX_COLLAB_AGENT_TOOL,
            callID = id,
            state = state,
        )
    }

    private fun mapCollabStatus(status: String?): String =
        when (status) {
            "completed" -> "completed"
            "failed", "interrupted", "error", "declined" -> "error"
            else -> "running"
        }

    /**
     * A generated image, shown in the chat the way other agents' generated images are: a `file` part
     * with an image MIME type, which the chat renders from a data URI or from a guest path it resolves
     * into the rootfs (so `/root/.codex/generated_images/...` works). The saved file is preferred -
     * `result` is the whole PNG as base64 (megabytes), which the transcript would otherwise carry.
     *
     * Until the image exists (in progress, or failed) it is a tool part carrying only the prompt, under
     * the same id, so the finished image replaces it in place. Before this mapping the item fell to the
     * generic branch, which put the raw item - base64 included - in a tool part and showed no image.
     */
    private fun imageGenerationPart(
        id: String,
        sessionId: String,
        messageId: String,
        item: JsonObject,
    ): OpenCodePart {
        val savedPath = item.string("savedPath")?.takeIf(String::isNotBlank)
        val result = item.string("result")?.takeIf(String::isNotBlank)
        if (item.string("status") == "completed" && (savedPath != null || result != null)) {
            val mime = savedPath?.let(::imageMimeForPath) ?: "image/png"
            return OpenCodePart(
                id = id,
                sessionId = sessionId,
                messageId = messageId,
                type = "file",
                mime = mime,
                url = savedPath ?: "data:$mime;base64,$result",
                filename = savedPath?.substringAfterLast('/') ?: "$id.png",
            )
        }
        return OpenCodePart(
            id = id,
            sessionId = sessionId,
            messageId = messageId,
            type = "tool",
            tool = "image_gen",
            callID = id,
            state =
                mapOf(
                    "status" to JsonPrimitive(mapCommandStatus(item.string("status"))),
                    "input" to JsonPrimitive(item.string("revisedPrompt").orEmpty()),
                ),
        )
    }

    private fun imageMimeForPath(path: String): String =
        when (path.substringAfterLast('.').lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "image/png"
        }

    private fun reasoningText(item: JsonObject): String {
        val summary = item["summary"] as? JsonArray
        if (summary != null) {
            return summary.joinToString("\n") { element ->
                when (element) {
                    is JsonObject -> element.string("text").orEmpty()
                    is JsonPrimitive -> element.contentOrNull.orEmpty()
                    else -> ""
                }
            }
        }
        return item.string("content").orEmpty()
    }

    /**
     * Normalizes to exactly the values [ClaudeMessageStore.settleRunningTools] understands
     * ("running"/"pending" mean in-flight, anything else is terminal): the real in-progress status
     * string is unconfirmed (see docs/CODEX.md - these item shapes come from the schema, not a live
     * signed-in run), so an unrecognized non-completed/non-error value is treated as still running
     * rather than passed through - passing it through verbatim would leave the tool part stuck
     * showing that raw status forever if the app-server dies mid-command, since settling only
     * rewrites a part whose status is exactly "running" or "pending".
     */
    private fun mapCommandStatus(status: String?): String =
        when (status) {
            "completed" -> "completed"
            "failed", "error", "declined" -> "error"
            else -> "running"
        }

    private fun now(): OpenCodeTime {
        val timestamp = System.currentTimeMillis()
        return OpenCodeTime(timestamp, timestamp)
    }

    companion object {
        /** Builds the [PermissionRequest] this app's permission UI shows for a command-execution approval. */
        fun commandApprovalToPermissionRequest(
            sessionId: String,
            requestId: String,
            params: JsonObject,
        ): PermissionRequest =
            PermissionRequest(
                id = requestId,
                sessionId = sessionId,
                permission = "bash",
                patterns = listOfNotNull(params.string("command")),
                metadata = params,
            )

        /** Builds the [PermissionRequest] this app's permission UI shows for a file-change approval. */
        fun fileChangeApprovalToPermissionRequest(
            sessionId: String,
            requestId: String,
            params: JsonObject,
        ): PermissionRequest =
            PermissionRequest(
                id = requestId,
                sessionId = sessionId,
                permission = "edit",
                metadata = params,
            )

        private const val PERMISSIONS_KEY = "permissions"

        /**
         * Builds the [PermissionRequest] shown for an `item/permissions/requestApproval` request
         * (sandbox filesystem/network escalation).
         */
        fun permissionsApprovalToPermissionRequest(
            sessionId: String,
            requestId: String,
            params: JsonObject,
        ): PermissionRequest {
            val permissions = params[PERMISSIONS_KEY] as? JsonObject
            val patterns =
                buildList {
                    params.string("reason")?.takeIf(String::isNotBlank)?.let(::add)
                    addAll(summarizeRequestedPermissions(permissions))
                    if (isEmpty()) {
                        params.string("cwd")?.takeIf(String::isNotBlank)?.let(::add)
                    }
                }
            return PermissionRequest(
                id = requestId,
                sessionId = sessionId,
                permission = PERMISSIONS_KEY,
                patterns = patterns,
                metadata = params,
            )
        }

        /** Builds the `PermissionsRequestApprovalResponse` payload for `item/permissions/requestApproval`. */
        fun permissionsApprovalResponse(
            requestedPermissions: JsonObject,
            response: PermissionResponse,
            remember: Boolean,
        ): JsonObject {
            val granted = if (response == PermissionResponse.REJECT) JsonObject(emptyMap()) else requestedPermissions
            val scope = if (response == PermissionResponse.ALWAYS || remember) "session" else "turn"
            return buildJsonObject {
                put(PERMISSIONS_KEY, granted)
                put("scope", JsonPrimitive(scope))
            }
        }

        /**
         * Translates a Codex `item/tool/requestUserInput` (`ToolRequestUserInputParams`) payload
         * into this app's [QuestionRequest] alongside the ordered Codex question ids needed to
         * key the `ToolRequestUserInputResponse`. Returns null when no valid question is present.
         */
        fun toolUserInputToQuestionRequest(
            sessionId: String,
            requestId: String,
            params: JsonObject,
        ): ParsedCodexQuestion? {
            val rawQuestions = params["questions"] as? JsonArray ?: return null
            val prompts = mutableListOf<QuestionPrompt>()
            val questionIds = mutableListOf<String>()
            rawQuestions.forEach { element ->
                val obj = element as? JsonObject ?: return@forEach
                val qId = obj.string("id")?.takeIf(String::isNotBlank) ?: return@forEach
                val question = obj.string("question")?.takeIf(String::isNotBlank) ?: return@forEach
                val options =
                    (obj["options"] as? JsonArray)
                        ?.mapNotNull { opt ->
                            val o = opt as? JsonObject ?: return@mapNotNull null
                            val label = o.string("label")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                            QuestionOption(
                                label = label,
                                description = o.string("description")?.takeIf(String::isNotBlank),
                            )
                        }.orEmpty()
                val isOther = (obj["isOther"] as? JsonPrimitive)?.booleanOrNull == true
                questionIds += qId
                prompts +=
                    QuestionPrompt(
                        question = question,
                        header = obj.string("header")?.takeIf(String::isNotBlank),
                        options = options,
                        multiple = false,
                        custom = isOther || options.isEmpty(),
                    )
            }
            if (prompts.isEmpty()) return null
            return ParsedCodexQuestion(
                request = QuestionRequest(id = requestId, sessionId = sessionId, questions = prompts),
                questionIds = questionIds,
            )
        }

        /**
         * Builds the `ToolRequestUserInputResponse` JSON payload mapping each Codex question id to
         * `{"answers": [...]}`.
         */
        fun toolUserInputResponse(
            questionIds: List<String>,
            answers: List<List<String>>,
        ): JsonObject =
            buildJsonObject {
                put(
                    "answers",
                    buildJsonObject {
                        questionIds.forEachIndexed { index, questionId ->
                            val selected = answers.getOrNull(index).orEmpty().filter(String::isNotBlank)
                            put(
                                questionId,
                                buildJsonObject {
                                    put("answers", JsonArray(selected.map(::JsonPrimitive)))
                                },
                            )
                        }
                    },
                )
            }

        private fun summarizeRequestedPermissions(permissions: JsonObject?): List<String> {
            if (permissions == null) return emptyList()
            return buildList {
                val fs = permissions["fileSystem"] as? JsonObject
                if (fs != null) {
                    (fs["read"] as? JsonArray)
                        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                        ?.forEach { add("read: $it") }
                    (fs["write"] as? JsonArray)
                        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                        ?.forEach { add("write: $it") }
                    (fs["entries"] as? JsonArray)?.forEach { entry ->
                        val obj = entry as? JsonObject ?: return@forEach
                        val access = obj.string("access") ?: return@forEach
                        val pathObj = obj["path"] as? JsonObject
                        val target =
                            pathObj?.string("path")
                                ?: pathObj?.string("pattern")
                                ?: (pathObj?.get("value") as? JsonObject)?.string("kind")
                        if (!target.isNullOrBlank()) add("$access: $target")
                    }
                }
                val network = permissions["network"] as? JsonObject
                if ((network?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true) {
                    add("network")
                }
            }
        }

        internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    }
}

/** A parsed Codex `item/tool/requestUserInput` prompt paired with the server's question ids. */
data class ParsedCodexQuestion(
    val request: QuestionRequest,
    val questionIds: List<String>,
)

/** `2/5` in Codex's `Reconnecting... 2/5`; other retry messages carry no attempt. */
private val RETRY_ATTEMPT = Regex("(\\d+)\\s*/\\s*\\d+")

internal const val CODEX_TURN_ID_KEY = "turnId"
internal const val CODEX_SUBAGENT_ACTIVITY_TOOL = "subAgentActivity"
internal const val CODEX_COLLAB_AGENT_TOOL = "collabAgentToolCall"

/** Extracts the display basename from a Codex `agentPath` such as `/root/greeting_one`. */
internal fun codexAgentBasename(agentPath: String?): String? =
    agentPath
        ?.trim()
        ?.trimEnd('/')
        ?.substringAfterLast('/')
        ?.takeIf(String::isNotBlank)
