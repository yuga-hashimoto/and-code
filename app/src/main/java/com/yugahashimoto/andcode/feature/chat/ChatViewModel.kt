package com.yugahashimoto.andcode.feature.chat

import android.graphics.Bitmap
import android.speech.tts.TextToSpeech
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.core.api.ConnectionQuality
import com.yugahashimoto.andcode.core.api.ConnectionQualityMonitor
import com.yugahashimoto.andcode.core.api.McpDecision
import com.yugahashimoto.andcode.core.api.OpenCodeCommand
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeFileChange
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageError
import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeSkill
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.PullRequestRef
import com.yugahashimoto.andcode.core.api.QuestionPrompt
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.core.api.RunRetry
import com.yugahashimoto.andcode.core.api.sessionIdOrNull
import com.yugahashimoto.andcode.core.diagnostics.RunSignals
import com.yugahashimoto.andcode.core.diagnostics.StallDiagnosis
import com.yugahashimoto.andcode.core.diagnostics.StallEvidence
import com.yugahashimoto.andcode.core.diagnostics.StallReason
import com.yugahashimoto.andcode.core.diagnostics.diagnoseStall
import com.yugahashimoto.andcode.core.diagnostics.inspectRun
import com.yugahashimoto.andcode.core.diagnostics.provesRunProgress
import com.yugahashimoto.andcode.core.util.safeMessage
import com.yugahashimoto.andcode.data.repository.PullRequestStatusRepository
import com.yugahashimoto.andcode.data.repository.RuntimeActivityRepository
import com.yugahashimoto.andcode.data.security.InMemorySharedPreferences
import com.yugahashimoto.andcode.data.settings.BackupModel
import com.yugahashimoto.andcode.data.settings.ContinuityAttachment
import com.yugahashimoto.andcode.data.settings.ContinuityMessage
import com.yugahashimoto.andcode.data.settings.ContinuityRecord
import com.yugahashimoto.andcode.data.settings.Draft
import com.yugahashimoto.andcode.data.settings.DraftStore
import com.yugahashimoto.andcode.data.settings.SessionContinuityStore
import com.yugahashimoto.andcode.data.settings.SessionEffort
import com.yugahashimoto.andcode.data.settings.SessionEffortRepository
import com.yugahashimoto.andcode.data.settings.backupModelsFor
import com.yugahashimoto.andcode.data.settings.nextBackupModel
import com.yugahashimoto.andcode.feature.todooverlay.FloatingTodoChatSnapshot
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.local.CodexTarget
import com.yugahashimoto.andcode.runtime.local.StagedSystemPrompt
import com.yugahashimoto.andcode.runtime.local.VideoAttachmentHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.UUID

enum class ToolStatus { PENDING, RUNNING, COMPLETED, ERROR, UNKNOWN }

data class TodoItem(
    val content: String,
    val status: String,
    val priority: String,
)

sealed interface ChatPart {
    val id: String

    data class Text(
        override val id: String,
        val text: String,
        val asyncQuestions: List<QuestionPrompt> = emptyList(),
    ) : ChatPart

    data class Reasoning(override val id: String, val text: String) : ChatPart

    data class Tool(
        override val id: String,
        val name: String,
        val status: ToolStatus,
        val title: String? = null,
        val input: String? = null,
        val output: String? = null,
        val outputTruncated: Boolean = false,
        val error: String? = null,
        val todos: List<TodoItem> = emptyList(),
        val subagent: SubagentMeta? = null,
        /** The files this call wrote, edited or deleted, each shown as its own row (#1032). */
        val fileChanges: List<FileChange> = emptyList(),
    ) : ChatPart

    data class Patch(override val id: String, val files: List<String>, val messageId: String) : ChatPart

    data class Image(
        override val id: String,
        val mime: String,
        val url: String,
        val filename: String? = null,
    ) : ChatPart

    /** The model/provider failed; carries the human-readable error reported by the runtime. */
    data class Error(override val id: String, val message: String) : ChatPart
}

/** This part once its agent has ended: a tool that was still running will never finish, and neither will one inside it. */
internal fun ChatPart.stopped(): ChatPart {
    if (this !is ChatPart.Tool || (status != ToolStatus.RUNNING && status != ToolStatus.PENDING)) return this
    val run = subagent as? SubagentMeta.ClaudeRun
    return copy(
        status = ToolStatus.ERROR,
        subagent = run?.copy(state = SubagentState.FAILED, parts = run.parts.map(ChatPart::stopped)) ?: subagent,
    )
}

/**
 * State of a diff fetched for a [ChatPart.Patch] card the user tapped open.
 *
 * Every state carries [files] so the dialog can always show the file list the chat already knew
 * about, whether or not [RuntimeCapabilities.diffCapable] let the diff itself be fetched.
 */
sealed interface PatchDiffState {
    val partId: String
    val files: List<String>

    data class Loading(override val partId: String, override val files: List<String>) : PatchDiffState

    data class Loaded(
        override val partId: String,
        override val files: List<String>,
        val changes: List<OpenCodeFileChange>,
    ) : PatchDiffState

    data class Unavailable(override val partId: String, override val files: List<String>) : PatchDiffState
}

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val isUser: Boolean,
    val parts: List<ChatPart> = emptyList(),
    val attachments: List<PromptAttachment> = emptyList(),
    val imagePreviews: List<Bitmap> = emptyList(),
    val timestamp: Long = System.currentTimeMillis(),
    val completedAt: Long? = null,
    val isStreaming: Boolean = false,
    val steered: Boolean = false,
    // This optimistic bubble was drawn while offline. Its timestamp measures time in the queue.
    val queuedOffline: Boolean = false,
) {
    val text: String
        get() = parts.filterIsInstance<ChatPart.Text>().joinToString("") { it.text }
}

/** The last reply with text after the user's latest message, or null when there is none. */
internal fun lastAnswer(messages: List<ChatMessage>): ChatMessage? =
    messages
        .takeLastWhile { !it.isUser }
        .lastOrNull { it.text.isNotBlank() }

/**
 * Rebuilds the timeline from the runtime's persisted transcript, keeping what only this client has.
 *
 * [retainIds] names messages streamed here that the transcript may not carry yet. A turn interrupted
 * by a replacement prompt is finalized asynchronously, and some runtimes never persist its partial
 * output at all; reloading wholesale dropped the bubble the user had been reading, so anything
 * listed here survives until the transcript produces its own copy under the same id (which then
 * wins, keeping the two from doubling up).
 */
internal fun mergeReloadedMessages(
    reloaded: List<ChatMessage>,
    existing: List<ChatMessage>,
    previewsByFilename: Map<String, Bitmap> = emptyMap(),
    retainIds: Set<String> = emptySet(),
    /**
     * Texts of user prompts still waiting in the send queue. They are on screen but not in the
     * runtime's transcript yet, so a reload driven by the previous turn would erase them until the
     * drained prompt is persisted. Kept here, they survive that reload.
     */
    retainUserTexts: Set<String> = emptySet(),
    /**
     * Ids of user bubbles for prompts the runtime accepted but has not recorded yet. Matched by id
     * rather than text, so a prompt that repeats an earlier one ("continue") or carries only an
     * image is kept too. A bubble the transcript's own copy has replaced is not kept twice.
     */
    retainUserIds: Set<String> = emptySet(),
    /**
     * When true, assistant messages already on screen survive a reload that does not carry them,
     * not only those named in [retainIds]. Mid-turn polls and reconnect refetches can read a
     * transcript the runtime is still writing, where a non-empty-but-partial read would otherwise
     * drop bubbles the user has already seen until the next clean load (#652). Reconciling reloads
     * that exist to drop what the backend rejected keep the default false.
     */
    retainMissingAssistant: Boolean = false,
): List<ChatMessage> {
    // Nothing persisted yet means nothing to reconcile against: keeping what is on screen is both
    // correct and what callers did with an empty result before this could ever retain anything.
    if (reloaded.isEmpty()) return existing
    val usedExisting = mutableSetOf<Int>()
    val merged =
        reloaded.map { message ->
            val existingIndex =
                existing.indices.firstOrNull { it !in usedExisting && existing[it].id == message.id }
                    ?: existing.indices.firstOrNull { index ->
                        val candidate = existing[index]
                        index !in usedExisting &&
                            message.isUser && candidate.isUser &&
                            candidate.text == message.text &&
                            (message.text.isNotBlank() || candidate.attachments.isNotEmpty())
                    }
            val previous = existingIndex?.let { index -> existing[index].also { usedExisting += index } }
            val reloadedImages = message.attachments.filter { it.mime.startsWith("image/") }
            val reloadedImageNames = reloadedImages.map { it.filename }.toSet()
            // A runtime that echoes the prompt back (Codex) rebuilds the image attachment from the
            // data URL it was sent, under a filename of its own: matching by filename alone would
            // read that image as "missing from the transcript" and append the optimistic copy,
            // showing it twice. The URL is the same bytes either way, so it is the reliable key.
            val reloadedImageUrls = reloadedImages.map { it.url }.toSet()
            val missingImages =
                previous?.attachments.orEmpty().filter {
                    it.mime.startsWith("image/") &&
                        it.filename !in reloadedImageNames &&
                        it.url !in reloadedImageUrls
                }
            val attachments = message.attachments + missingImages
            val previews =
                previous?.imagePreviews.orEmpty().ifEmpty {
                    attachments.mapNotNull { previewsByFilename[it.filename] }
                }
            message.copy(attachments = attachments, imagePreviews = previews, steered = message.steered || previous?.steered == true)
        }.toMutableList()
    insertRetainedAssistantMessages(merged, existing, reloaded, retainIds, retainMissingAssistant)
    retainUnrecordedUserBubbles(merged, existing, reloaded, usedExisting, retainUserTexts, retainUserIds)
    return merged
}

/**
 * Puts back the assistant bubbles the reload left out that retention covers: the ones named by
 * [retainIds], plus every missing one when [retainMissingAssistant] is set (#652).
 */
private fun insertRetainedAssistantMessages(
    merged: MutableList<ChatMessage>,
    existing: List<ChatMessage>,
    reloaded: List<ChatMessage>,
    retainIds: Set<String>,
    retainMissingAssistant: Boolean,
) {
    if (retainIds.isEmpty() && !retainMissingAssistant) return
    val reloadedIds = reloaded.map { it.id }.toSet()
    existing
        .asSequence()
        .filter { message ->
            !message.isUser && message.parts.isNotEmpty() &&
                (message.id in retainIds || retainMissingAssistant) && message.id !in reloadedIds
        }
        .forEach { message ->
            // The bubble belongs where it streamed, ahead of everything that came after it,
            // not pinned to the bottom of a timeline that has moved on.
            val index = merged.indexOfFirst { it.timestamp > message.timestamp }
            if (index >= 0) {
                merged.add(index, message)
            } else {
                merged.add(message)
            }
        }
}

/**
 * Puts back the user bubbles [mergeReloadedMessages] is told to keep that the reload left out: by
 * id for prompts sent but not recorded yet, by text for prompts waiting in the send queue. A bubble
 * the reload matched to its own copy ([usedExisting]) is not kept a second time.
 */
private fun retainUnrecordedUserBubbles(
    merged: MutableList<ChatMessage>,
    existing: List<ChatMessage>,
    reloaded: List<ChatMessage>,
    usedExisting: Set<Int>,
    retainUserTexts: Set<String>,
    retainUserIds: Set<String>,
) {
    if (retainUserTexts.isEmpty() && retainUserIds.isEmpty()) return
    val reloadedUserTexts = reloaded.filter { it.isUser }.map { it.text }.toSet()
    val reloadedIds = reloaded.mapTo(mutableSetOf()) { it.id }

    fun retained(
        index: Int,
        message: ChatMessage,
    ): Boolean =
        when {
            !message.isUser || index in usedExisting || message.id in reloadedIds -> false
            message.id in retainUserIds -> true
            else -> message.text in retainUserTexts && message.text !in reloadedUserTexts && message !in merged
        }
    existing
        .withIndex()
        .filter { (index, message) -> retained(index, message) }
        .forEach { (_, message) ->
            // Sent before the reply it is sitting behind finished, so it keeps that place rather
            // than jumping to the bottom of a timeline it did not take part in yet.
            val index = merged.indexOfFirst { it.timestamp > message.timestamp }
            if (index >= 0) {
                merged.add(index, message)
            } else {
                merged.add(message)
            }
        }
}

data class PendingQuestionUi(
    val request: QuestionRequest,
    val selectedAnswers: List<List<String>>,
    val isSubmitting: Boolean = false,
    val error: String? = null,
) {
    val canSubmit: Boolean
        get() =
            request.elicitation?.let { it.response(McpDecision.ACCEPT, selectedAnswers) != null }
                ?: request.questions.indices.all { index ->
                    val prompt = request.questions[index]
                    sanitizeQuestionAnswer(
                        prompt = prompt,
                        answers = selectedAnswers.getOrElse(index) { emptyList() },
                        multiple = prompt.multiple,
                    ).isNotEmpty()
                }

    companion object {
        fun from(request: QuestionRequest) =
            PendingQuestionUi(
                request = request,
                selectedAnswers = request.questions.map { emptyList() },
            )
    }
}

internal const val MAX_TOOL_OUTPUT_CHARS = 4000
internal const val RESPONSE_POLL_INTERVAL_MS = 3000L
private const val CODEX_TURN_PREFIX = "codex-turn-"
private const val STEER_TIMEOUT_MS = 30_000L

/** How long a backup send waits for the failed turn's idle before it goes anyway (#1081). */
internal const val BACKUP_RETRY_IDLE_WAIT_MS = 3000L

/** How long a backup send waits after the failed turn's idle, for the further idle signals some runtimes send. */
internal const val BACKUP_RETRY_SETTLE_MS = 500L
internal const val RESPONSE_POLL_TIMEOUT_MS = 120_000L

/**
 * Bounds the initial transcript read in [ChatViewModel.openSession]. Without it a hung
 * `listMessages` (for example while the runtime is still starting) left the loading spinner up
 * forever; past this the load fails into the error state instead, where it can be retried (#652).
 * Long enough for a cold runtime start plus a large transcript on a slow link.
 */
internal const val HISTORY_LOAD_TIMEOUT_MS = 30_000L
internal const val TRANSIENT_RECOVERY_DELAY_MS = 5000L
internal const val TRANSIENT_RECOVERY_RETRY_DELAY_MS = 3000L
private const val TRANSIENT_RECOVERY_MAX_BACKOFF_MS = 30_000L
private const val TRANSIENT_RECOVERY_MAX_ATTEMPTS = 20
private const val HEALTH_CHECK_ATTEMPTS = 15
private const val HEALTH_CHECK_DELAY_MS = 2000L
private const val PENDING_QUESTION_REFRESH_ATTEMPTS = 3
private const val PENDING_QUESTION_REFRESH_RETRY_DELAY_MS = 3000L

/**
 * How long a run may produce nothing before the chat stops taking it on faith and asks the runtime
 * what is going on. Long enough that a single slow tool call (a build, a test run) is not called a
 * stall on its own, and past the bounded post-send poll, which gives up at
 * [RESPONSE_POLL_TIMEOUT_MS] and leaves nothing else watching the turn.
 */
internal const val STALL_THRESHOLD_MS = 150_000L

/** How often a run in flight is measured against [STALL_THRESHOLD_MS]. */
internal const val STALL_CHECK_INTERVAL_MS = 30_000L

/**
 * How often a run already reported as stalled is probed again. Once the chat has said its piece
 * there is nothing left to be timely about, and a wedged run left open for an hour should not cost
 * an hour of health checks and transcript reads on a phone battery. Any progress at all takes the
 * warning down and returns to [STALL_CHECK_INTERVAL_MS], and the card's own button probes now.
 */
internal const val STALL_RECHECK_INTERVAL_MS = 300_000L

/** Floor between transcript scans for pull request links, so streaming does not drive them. */
private const val PULL_REQUEST_SCAN_THROTTLE_MS = 300L

/** While the user goes on writing, the agent is asked to stay ready this often. */
private const val PREPARE_AGAIN_MILLIS = 60_000L

/** Data URLs longer than this are not copied into persisted continuation history. */
private const val MAX_CONTINUITY_URL_CHARS = 4096

data class QueuedMessageUi(
    val id: String,
    val text: String,
)

private data class QueuedPrompt(
    val id: String = UUID.randomUUID().toString(),
    val messageId: String? = null,
    val text: String,
    val previewText: String = text,
    val attachments: List<PromptAttachment>,
    val imagePreviews: List<Bitmap>,
    /**
     * The chat this prompt belongs to, captured when it was queued. A queue shared by every chat
     * would otherwise let a prompt held behind chat A's running turn be sent into whichever chat
     * the user is looking at when that turn ends (Antigravity always queues, so it hit this often).
     */
    val sessionId: String?,
    val draftGeneration: Long,
    /**
     * Whether the prompt already has a bubble in the transcript. A prompt held behind a running
     * turn is listed above the composer instead: drawn under a reply that is still streaming, it
     * read as if that reply had ended and the agent had moved on to it. Prompts held while offline
     * have no such list and keep their bubble, also after they move to this queue on reconnect.
     */
    val drawn: Boolean = true,
    /** The user's answer to [CompactionQuestion], or null when they were not asked. */
    val compactFirst: Boolean? = null,
    val preserveComposer: Boolean = false,
    /** A backup model this send goes to in place of the chat's model (#1081), or null for the chat's own. */
    val backupModel: BackupModel? = null,
) {
    fun belongsTo(
        id: String?,
        generation: Long,
    ) = sessionId == id && (id != null || draftGeneration == generation)
}

/** A reply sent again to a backup model after [from] stopped on a rate limit or quota error (#1081). */
data class BackupModelSwitch(
    val from: String,
    val to: String,
)

/** Whether a part shows the reply under way: after it, sending the prompt again could repeat work. */
private fun ChatPart.isReplyProgress(): Boolean =
    when (this) {
        is ChatPart.Text -> text.isNotBlank()
        is ChatPart.Reasoning -> text.isNotBlank()
        is ChatPart.Error -> false
        else -> true
    }

/**
 * Whether the transcript shows the reply to the message [bubbleId] under way, including parts
 * restored from history or polling rather than streamed, which never mark the turn as started.
 */
private fun ChatUiState.showsReplyAfter(bubbleId: String?): Boolean {
    val start = messages.indexOfFirst { it.id == bubbleId }.takeIf { it >= 0 } ?: messages.indexOfLast { it.isUser }
    return messages.drop(start + 1).any { message -> !message.isUser && message.parts.any { it.isReplyProgress() } }
}

/**
 * The prompt the chat's current turn started from, kept so a rate limit or quota error can send it
 * again to a backup model (#1081). [tried] holds the `providerId/modelId` keys already used for it,
 * so each model gets one attempt per request. [progressed] turns true once the reply showed text,
 * reasoning or a tool: sending it again then could run the same tools twice, so it is not retried.
 */
private data class BackupModelTurn(
    val sessionId: String?,
    val prompt: QueuedPrompt,
    val bubbleId: String?,
    val tried: Set<String>,
    val progressed: Boolean = false,
)

/**
 * A prompt the runtime accepted but has not written into the transcript yet. OpenCode 2.x holds a
 * prompt that arrives mid-turn in its inbox and only records it once the turn in flight has ended,
 * which can take minutes; until then every reload of the transcript erased the bubble, so the send
 * looked lost. [recordedAtSend] counts the recorded user messages on screen when it was sent. The
 * runtime records waiting prompts in the order they were sent, so once more have been recorded
 * since than the [waitingAhead] prompts sent before this one, this one has been recorded too, even
 * under other wording.
 */
private data class UndeliveredPrompt(
    val sessionId: String,
    val bubble: ChatMessage,
    val recordedAtSend: Int,
    val waitingAhead: Int,
)

private data class PreparedTurnSession(
    val sessionId: String,
    val created: Boolean,
)

internal fun OpenCodePart.toChatPart(messageId: String): ChatPart? {
    val partId = id ?: return null
    val stateMap = state.orEmpty()
    return when (type) {
        "text" -> ChatPart.Text(partId, text.orEmpty(), asyncQuestions)
        "reasoning" -> ChatPart.Reasoning(partId, extractReasoningText(text, stateMap))
        "file", "image" -> {
            val partUrl = url.orEmpty()
            val partMime = imageMime(mime, partUrl)
            if (partMime != null && partUrl.isNotBlank()) {
                ChatPart.Image(id = partId, mime = partMime, url = partUrl, filename = filename)
            } else {
                null
            }
        }
        "tool" -> {
            val inputText = formatToolInput(stateMap["input"])
            val rawOutput = stateMap["output"]?.jsonPrimitiveOrNull()
            val truncated = rawOutput != null && rawOutput.length > MAX_TOOL_OUTPUT_CHARS
            val toolName = tool ?: "tool"
            val parsedTodos = if (toolName == "todowrite") parseTodosFromInput(stateMap["input"]) else emptyList()
            val status = parseToolStatus(stateMap["status"]?.jsonPrimitiveOrNull())
            val boundedOutput = if (truncated) rawOutput?.takeLast(MAX_TOOL_OUTPUT_CHARS) else rawOutput
            val errorText = stateMap["error"]?.jsonPrimitiveOrNull()
            val subagent =
                parseSubagentMeta(
                    partId = partId,
                    toolName = toolName,
                    state = stateMap,
                    status = status,
                    output = boundedOutput,
                    error = errorText,
                )
            ChatPart.Tool(
                id = partId,
                name = toolName,
                status = status,
                title =
                    stateMap["title"]?.jsonPrimitiveOrNull()?.takeIf { it.isNotBlank() }
                        ?: subagent?.displayTitle
                        ?: inputText?.lineSequence()?.firstOrNull(),
                input = inputText,
                output = boundedOutput,
                outputTruncated = truncated,
                error = errorText,
                todos = parsedTodos,
                subagent = subagent,
                fileChanges = fileChangesOf(toolName, stateMap["input"], stateMap["metadata"]),
            )
        }
        "patch" -> ChatPart.Patch(partId, extractPatchFiles(stateMap), messageId)
        else -> null
    }
}

/**
 * Reasoning text is normally the part's top-level `text`, but some servers and OpenAI-compatible
 * providers persist it under `state` instead (e.g. `state.reasoningDetails[*].text`) while leaving
 * the top level empty. Without this fallback every such part rendered as a "Thinking" card that
 * showed nothing when expanded.
 */
internal fun extractReasoningText(
    topLevelText: String?,
    state: Map<String, JsonElement>,
): String {
    if (!topLevelText.isNullOrBlank()) return topLevelText
    state["text"]?.jsonPrimitiveOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
    state["content"]?.jsonPrimitiveOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
    state["reasoning"]?.jsonPrimitiveOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
    for (key in listOf("reasoningDetails", "reasoning_details", "details")) {
        extractReasoningDetailsText(state[key])?.takeIf { it.isNotBlank() }?.let { return it }
    }
    return ""
}

private fun extractReasoningDetailsText(element: JsonElement?): String? {
    val array = element as? JsonArray ?: return null
    val texts =
        array.mapNotNull { entry ->
            val obj = entry as? JsonObject ?: return@mapNotNull null
            obj["text"]?.jsonPrimitiveOrNull()?.takeIf { it.isNotBlank() }
                ?: obj["content"]?.jsonPrimitiveOrNull()?.takeIf { it.isNotBlank() }
                ?: obj["summary"]?.jsonPrimitiveOrNull()?.takeIf { it.isNotBlank() }
        }
    return texts.joinToString("").takeIf { it.isNotBlank() }
}

/** Image-producing tools do not consistently include a MIME field in their file parts. */
internal fun imageMime(
    declaredMime: String?,
    url: String,
): String? {
    declaredMime?.takeIf { it.startsWith("image/") }?.let { return it }
    // A data URL has no file extension to read: the payload is base64, and looking for one inside it
    // copied the whole payload (see dataImageMime).
    if (url.startsWith("data:")) return dataImageMime(url)
    val extension = url.substringBefore('?').substringBefore('#').substringAfterLast('.').lowercase()
    return when (extension) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "svg" -> "image/svg+xml"
        else -> null
    }
}

/**
 * Maps an index into [ChatUiState.attachments] onto its index in [ChatUiState.imagePreviews],
 * or null when the attachment carries no preview.
 *
 * The two lists are not parallel: a file picked with the paperclip appends an attachment without a
 * preview bitmap, so the previews line up with the *image* attachments in attachment order rather
 * than with every attachment. Removing attachment 2 must not drop preview 2 when the images sit at
 * different offsets.
 */
internal fun previewIndexForAttachment(
    attachments: List<PromptAttachment>,
    attachmentIndex: Int,
): Int? {
    val attachment = attachments.getOrNull(attachmentIndex) ?: return null
    if (!attachment.mime.startsWith("image/")) return null
    return attachments.take(attachmentIndex).count { it.mime.startsWith("image/") }
}

/** Inverse of [previewIndexForAttachment]: the attachment behind the preview thumbnail at [previewIndex]. */
internal fun attachmentIndexForPreview(
    attachments: List<PromptAttachment>,
    previewIndex: Int,
): Int? = attachments.indices.filter { attachments[it].mime.startsWith("image/") }.getOrNull(previewIndex)

/**
 * Appends the message-level error reported by the runtime when the turn itself carries no error
 * part. A failed provider request is persisted with the error on the message (`info.error`) and
 * often nothing else, so without this the transcript would silently drop the failed turn.
 *
 * User-initiated aborts are excluded: OpenCode records them as `MessageAbortedError`, and stopping
 * a turn is not a failure the chat should flag red.
 */
internal fun List<ChatPart>.withMessageError(
    messageId: String,
    error: OpenCodeMessageError?,
): List<ChatPart> {
    if (error == null || error.isAbort) return this
    val message = error.message ?: return this
    if (any { it is ChatPart.Error }) return this
    return this + ChatPart.Error("$messageId-error", message)
}

private fun JsonElement.jsonPrimitiveOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull ?: (this as? JsonPrimitive)?.content

/** The model the last reply that names one ran on. */
internal fun lastReplyModel(messages: List<OpenCodeMessage>): OpenCodeModelReference? =
    messages.asReversed().firstNotNullOfOrNull { message ->
        message.info
            .takeUnless { it.role.equals("user", ignoreCase = true) }
            ?.effectiveModel
            ?.takeIf { it.modelId.isNotBlank() }
    }

internal fun parseToolStatus(value: String?): ToolStatus =
    when (value) {
        "pending" -> ToolStatus.PENDING
        "running" -> ToolStatus.RUNNING
        "completed" -> ToolStatus.COMPLETED
        "error" -> ToolStatus.ERROR
        else -> ToolStatus.UNKNOWN
    }

private fun formatToolInput(input: JsonElement?): String? {
    val obj = input as? JsonObject ?: return null
    if (obj.isEmpty()) return null
    obj["command"]?.jsonPrimitiveOrNull()?.let { return it }
    obj["filePath"]?.jsonPrimitiveOrNull()?.let { path ->
        val extra = obj.entries.filterNot { it.key == "filePath" }
        return if (extra.isEmpty()) {
            path
        } else {
            path + "\n" + extra.joinToString("\n") { (key, value) -> "$key: ${value.jsonPrimitiveOrNull() ?: value}" }
        }
    }
    return obj.entries.joinToString("\n") { (key, value) -> "$key: ${value.jsonPrimitiveOrNull() ?: value}" }
}

private fun parseTodosFromInput(input: JsonElement?): List<TodoItem> {
    val obj = input as? JsonObject ?: return emptyList()
    val todosArray = obj["todos"] as? JsonArray ?: return emptyList()
    return todosArray.mapNotNull { element ->
        val todoObj = element as? JsonObject ?: return@mapNotNull null
        TodoItem(
            content = todoObj["content"]?.jsonPrimitiveOrNull() ?: return@mapNotNull null,
            status = todoObj["status"]?.jsonPrimitiveOrNull() ?: "pending",
            priority = todoObj["priority"]?.jsonPrimitiveOrNull() ?: "medium",
        )
    }
}

private fun extractPatchFiles(state: Map<String, JsonElement>): List<String> {
    return when (val files = state["files"]) {
        is JsonArray ->
            files.mapNotNull { entry ->
                when (entry) {
                    is JsonPrimitive -> entry.content
                    is JsonObject ->
                        entry["path"]?.jsonPrimitiveOrNull()
                            ?: entry["file"]?.jsonPrimitiveOrNull()
                            ?: entry["filename"]?.jsonPrimitiveOrNull()
                    else -> null
                }
            }
        is Map<*, *> -> files.keys.mapNotNull { it?.toString() }
        else -> emptyList()
    }
}

/** The session a subagent conversation was started from, used to walk back to the main agent. */
data class ParentSessionRef(
    val id: String,
    val title: String = "",
    val directory: String? = null,
)

data class ChatUiState(
    val backendName: String = "",
    val sessionId: String? = null,
    /**
     * Counts chat changes, so a choice captured for one chat is not applied to another.
     *
     * A blank chat has no session id to identify it by - that is the whole reason the draft below
     * exists - so this stands in. A send captures it alongside the draft and the draft is applied
     * only if it still matches: tapping Send and then starting another blank chat lets that send's
     * `createSession` land on the new chat, and the abandoned chat's preset must not follow it there.
     */
    val chatGeneration: Long = 0,
    /**
     * System-prompt preset chosen for this chat before it had a session to record it on.
     *
     * A chat's session is not created until its first message, so this holds the composer's choice
     * until [ChatViewModel] can write it to that session. It lives here, rather than on the agent,
     * because it belongs to this chat alone: it dies with this view model when the runtime changes,
     * is cleared when the composer moves to another chat, survives a trip to Settings and back, and
     * cannot be picked up by a session that some other entry point - a schedule, voice, the
     * quick-input widget - happens to create in the meantime.
     */
    val draftSystemPrompt: StagedSystemPrompt? = null,
    val sessionTitle: String = "",
    /** Non-null while the open session is a subagent session spawned by [ParentSessionRef.id]. */
    val parentSession: ParentSessionRef? = null,
    /**
     * The model the open chat's own replies ran on, from its transcript. A sub-agent chat's chip shows
     * this rather than the model it inherited from the chat that started it (#1038); null until a
     * reply names one.
     */
    val ranModel: OpenCodeModelReference? = null,
    /**
     * True while viewing a read-only subagent transcript (such as a Codex subagent thread whose
     * lifecycle is owned by its parent agent). Hides the composer and rejects sends/edits.
     */
    val isReadOnly: Boolean = false,
    /** An inline Claude run shares its session and event stream with the parent. */
    val inlineSubagentCallId: String? = null,
    val messages: List<ChatMessage> = emptyList(),
    val permissions: List<PermissionRequest> = emptyList(),
    val pendingQuestions: List<PendingQuestionUi> = emptyList(),
    val isConnected: Boolean = false,
    val isRunning: Boolean = false,
    val processingStartedAt: Long? = null,
    val isLoadingHistory: Boolean = false,
    /** The initial transcript read failed or timed out, so the error card offers a retry (#652). */
    val historyLoadFailed: Boolean = false,
    val isListening: Boolean = false,
    val isSpeechProcessing: Boolean = false,
    val isThinking: Boolean = false,
    val isSpeaking: Boolean = false,
    val partialText: String = "",
    val contextTokensUsed: Long = 0L,
    /**
     * The open chat's context window as its runtime reports it, or 0 when it reports none and the
     * selected model's limit applies (#819).
     */
    val contextWindowSize: Long = 0L,
    /** What the open chat has used so far, from its messages; null until read, or when none reported usage. */
    val sessionUsage: SessionUsage? = null,
    val effort: SessionEffort? = null,
    /**
     * The level last picked for each model in any chat, by provider and model (#1007). A chat with no
     * level of its own for the selected model shows and sends this one; its own saved level wins.
     */
    val lastUsedVariants: Map<Pair<String, String>, String> = emptyMap(),
    /**
     * Whether the selected model offers Codex's fast service tier. Only Codex sets this, and only
     * for a model that lists the tier, so the toggle is hidden everywhere else.
     */
    val fastModeAvailable: Boolean = false,
    /** Effective fast-mode state: the user's choice, or the model's own default when there is none. */
    val fastModeEnabled: Boolean = false,
    /** The server's own description of the fast tier, shown under the fast mode switch in Run settings. */
    val fastModeDescription: String? = null,
    val attachments: List<PromptAttachment> = emptyList(),
    val imagePreviews: List<Bitmap> = emptyList(),
    val selectedProviderId: String? = null,
    val selectedModelId: String? = null,
    val selectedAgentId: String? = null,
    val selectedWorkspacePath: String? = null,
    /** Workspace directory of the open session, learned from the backend when it was opened. */
    val sessionDirectory: String? = null,
    val slashCommands: List<OpenCodeCommand> = emptyList(),
    val slashSkills: List<OpenCodeSkill> = emptyList(),
    val offlineQueue: List<String> = emptyList(),
    val isOfflineQueued: Boolean = false,
    /** Prompts waiting in the active queue to be sent once the current turn finishes. */
    val unconfirmedSteer: ChatMessage? = null,
    val queuedMessages: List<QueuedMessageUi> = emptyList(),
    val connectionQuality: ConnectionQuality? = null,
    /** Pull requests linked in this chat, newest first, for the badges above the composer. */
    val pullRequests: List<ChatPullRequest> = emptyList(),
    /**
     * Id of the [TimelineEntry.Todo] the user closed with the sticky bar's dismiss button.
     * [groupConversationTimeline] gives each `todowrite` update a distinct entry id -- even ones
     * that reuse a tool part id across a retry -- so the next task list always gets an id
     * different from this one and reopens the bar instead of staying suppressed for the rest of
     * the session.
     */
    val dismissedTodoBarId: String? = null,
    /**
     * Set while the running turn has gone quiet for longer than [STALL_THRESHOLD_MS], carrying the
     * best available answer to "is this still working, and if not, why not".
     */
    val stall: StallDiagnosis? = null,
    /**
     * Set while the runtime is waiting out a failing provider call before trying it again, and
     * cleared by the first output of the run or its end. Without it a rate-limited or overloaded
     * model looks exactly like a slow one: the chat sits on "Thinking" for as long as the retries
     * last, which has no upper bound.
     */
    val retry: RunRetry? = null,
    /**
     * The last reply that stopped on a rate limit or quota error and was sent again to a backup
     * model (#1081). Shown until the next prompt the user sends, so the switch is never silent.
     */
    val backupModelSwitch: BackupModelSwitch? = null,
    /** Backup models from settings (#1081), as `runtimeId|providerId/modelId` keys, for the model picker. */
    val backupModelKeys: List<String> = emptyList(),
    /** True when the chat's runtime has no backup model, so a rate-limit card says how to add one. */
    val showBackupModelHint: Boolean = false,
    /** The part the last stream update changed. It need not be the last one in [messages]. */
    val latestPartId: String? = null,
    val error: String? = null,
    /**
     * True once the automatic reconnect attempts for a transient [error] have all failed (#578).
     * The card then stops claiming it is reconnecting and offers a manual retry instead: before
     * this, the spinner stayed up forever after the loop had quietly given up.
     */
    val reconnectStalled: Boolean = false,
    /**
     * Set by [ChatViewModel.editLastUserMessage] to the text of the message it just removed, so the
     * composer can drop it back into the input for editing. One-shot: the screen clears it with
     * [ChatViewModel.consumeEditDraft] once it has copied the text into its own input state, the
     * same handoff [partialText] uses for dictation.
     */
    val editDraft: String? = null,
    /** Set while a send waits for the user to decide about compacting first. */
    val compactionQuestion: CompactionQuestion? = null,
    /** The diff dialog open on a tapped [ChatPart.Patch] card, or null when none is open. */
    val patchDiff: PatchDiffState? = null,
) {
    val selectedVariant: String?
        get() {
            val own = effort?.takeIf { it.matches(selectedProviderId, selectedModelId) }
            if (own != null) return own.variant
            val provider = selectedProviderId ?: return null
            val model = selectedModelId ?: return null
            return lastUsedVariants[provider to model]
        }
}

/**
 * Conversation carried into a chat after the user switched to another agent mid-session.
 *
 * The visible transcript stays in place, and its context is prefixed to the next prompt so the new
 * agent can pick up where the previous one stopped.
 */
data class ChatContinuation(
    val messages: List<ChatMessage>,
    val sourceLabel: String = "",
    val title: String = "",
    val directory: String? = null,
)

/**
 * The `serviceTier` a prompt carries for a model whose fast tier is [fastTier], given the user's
 * [fastMode] choice: null when the model has no fast tier or the choice still follows the model's
 * default (Codex decides), the tier when fast mode is on, and `"default"` when it was turned off on a
 * model that would otherwise run fast.
 */
internal fun codexServiceTier(
    fastTier: String?,
    fastMode: Boolean?,
): String? {
    fastTier ?: return null
    return when (fastMode) {
        null -> null
        true -> fastTier
        false -> "default"
    }
}

@Suppress("LongParameterList")
class ChatViewModel(
    private val backend: OpenCodeBackend? = null,
    private val eventFlow: Flow<OpenCodeEvent>? = null,
    private val onPermissionResolved: (String) -> Unit = {},
    /** Reports a question that was answered or declined, so its notification can be cancelled. */
    private val onQuestionResolved: (String) -> Unit = {},
    private val onSessionCreated: () -> Unit = {},
    /**
     * Records [ChatUiState.draftSystemPrompt] against the session the first message just created.
     *
     * Injected rather than reached for directly so this stays backend-agnostic: only Claude Code
     * carries a system prompt, and only the app knows how to route it there.
     */
    private val onApplySystemPrompt: (sessionId: String, presetId: String?) -> Unit = { _, _ -> },
    /**
     * Reports whether this chat is working, so the drawer shows real state even when no stream
     * events arrive. Deriving it from events alone left every chat on the idle marker.
     */
    private val onRunStateChanged: (String, Boolean) -> Unit = { _, _ -> },
    /**
     * Receives the last answer of each turn that this chat watched run, once, so the app can read
     * it aloud when the user asked for that (#873).
     */
    private val onTurnAnswered: (sessionId: String, answer: String) -> Unit = { _, _ -> },
    /** Called with each stretch of reply text the agent finishes before a later step of a turn (#873). */
    private val onTurnProgress: (sessionId: String, text: String) -> Unit = { _, _ -> },
    /** Whether [onTurnProgress] is wanted now; while it is not, the reply text is not gathered for it. */
    private val wantsTurnProgress: () -> Boolean = { false },
    /** Called with the error a watched turn ended on, so it can be read out (#873). Not for errors the chat recovers from. */
    private val onTurnFailed: (sessionId: String, message: String) -> Unit = { _, _ -> },
    private val onSessionAborted: (String) -> Unit = {},
    private val draftRepo: DraftStore? = null,
    /**
     * Starts the periodic connection probe. It runs an unbounded polling loop, which a virtual
     * test clock advances through forever, so it stays off unless the real app asks for it.
     */
    private val monitorConnectionQuality: Boolean = false,
    private val resolvedPermissionFlow: Flow<String>? = null,
    /** Absent in tests and previews, where the pull request badges stay unresolved. */
    private val pullRequestStatuses: PullRequestStatusRepository? = null,
    /**
     * Starts the stall watchdog. Like [monitorConnectionQuality] it polls for as long as a turn
     * runs, so it stays off unless the real app asks for it; tests drive [checkForStall] directly.
     */
    private val monitorStalls: Boolean = false,
    /**
     * Publishes each chat state's latest todo entry for the floating todo overlay, and applies the
     * overlay's dismissals through [dismissTodoBar] so both surfaces share one dismissal. Off
     * unless the real app asks: the publish collector re-derives the timeline on every state
     * change, which tests driving the view model with a virtual clock do not need. Publishing
     * itself also waits for [floatingTodoOverlayEnabledFlow]: re-deriving the timeline per
     * streamed token is only worth paying for a user who turned the overlay on.
     *
     * [onFloatingTodoSnapshot] receives this view model's stable [floatingTodoKey] with each
     * snapshot, so one chat's state cannot overwrite another's card; [onFloatingTodoClear] drops
     * that key when this view model is cleared.
     */
    private val publishFloatingTodoOverlay: Boolean = false,
    private val onFloatingTodoSnapshot: (key: String, snapshot: FloatingTodoChatSnapshot) -> Unit = { _, _ -> },
    private val onFloatingTodoClear: (key: String) -> Unit = {},
    private val floatingTodoOverlayEnabledFlow: Flow<Boolean> = flowOf(false),
    /**
     * The floating overlay's most recent dismissal as entry id to a sequence number (null before
     * the first); see [dismissTodoBar]. A state flow, not a one-shot event, so a dismissal
     * reported while this view model is not collecting is still applied when it next runs, and
     * the sequence keeps a repeat dismissal of the same entry (after a chat reopen cleared
     * [ChatUiState.dismissedTodoBarId]) from being conflated away.
     */
    private val floatingTodoDismissals: Flow<Pair<String, Int>?> = emptyFlow(),
    /** The event stream's last failure, so a silent run can be blamed on a dead stream. */
    private val streamErrorFlow: Flow<String?>? = null,
    /** Wall clock, replaced in tests by the virtual one the watchdog is advanced against. */
    private val now: () -> Long = System::currentTimeMillis,
    /**
     * Suspends until the app is back in the foreground. Gates the connection probe and the stall
     * watchdog, both of which poll on a fixed interval for as long as a chat is open; without this
     * they keep doing so while the app is backgrounded, for a result the user cannot see. The
     * no-op default keeps every existing test - which drives these loops with a virtual clock that
     * would otherwise never return from a real wait - running unattended.
     */
    private val awaitForeground: suspend () -> Unit = {},
    /** Returns true on metered (cellular) networks so background probes back off. */
    private val isMeteredNetwork: () -> Boolean = { false },
    /**
     * Shown when a video attachment reaches the send path. Videos are converted to image
     * frames at attach time, so this only fires for stale or queued attachments that slipped
     * through. Injected the same way as WorkspaceViewModel.incompleteConnectionMessage so
     * the real app shows a localized string while tests keep the English default.
     */
    private val videoNotSupportedMessage: String =
        "Video files cannot be sent directly. Remove the video and attach images instead.",
    /**
     * Shown when the initial transcript read exceeds [HISTORY_LOAD_TIMEOUT_MS]. Injected the same
     * way as [videoNotSupportedMessage] so the app passes the localized string while tests keep the
     * English default.
     */
    private val historyLoadTimeoutMessage: String =
        "Loading the chat history took too long. Check the connection and try again.",
    /**
     * Template (one `%s`) telling the agent where a non-sendable attachment was copied inside the
     * workspace. Injected the same way as [videoNotSupportedMessage]; the app passes the string
     * resource (kept English-only, since it is a prompt fragment for the model) while tests keep
     * the same default. The note goes out in the prompt text only: bubbles show the sender's own
     * words, so [stripWorkspaceAttachmentRefs] removes it again from anything drawn on screen.
     */
    private val workspaceAttachmentNoteTemplate: String = "[Attached file available in the workspace: %s]",
    /**
     * Title of a Claude subagent view whose run names no description or type. Injected like
     * [videoNotSupportedMessage] so the app shows the localized string.
     */
    private val subagentDefaultTitle: String = "Subagent",
    /** Persists the Codex fast-mode choice (null = follow the model default). */
    private val onCodexFastModeChanged: (Boolean?) -> Unit = {},
    /** The user's saved Codex fast-mode choice, read when the ViewModel starts. */
    private val initialCodexFastMode: Boolean? = null,
    /** The user's saved send behavior ("interrupt" or "queue"), read when the ViewModel starts. */
    private val initialSendBehavior: String = "interrupt",
    /** Read at each send, so a change in Settings applies to the next prompt. */
    private val compactionPolicy: () -> CompactionPolicy = { CompactionPolicy() },
    /**
     * The active runtime's model catalogue, or null when it cannot be tied to this chat's runtime.
     * Read at the moment a transcript is restored because a model that a newer runtime no longer
     * offers would otherwise be sent on the next prompt and fail with `ProviderModelNotFoundError`.
     */
    private val runtimeCatalogue: () -> RuntimeModelCatalogue? = { null },
    /**
     * Whether a session already has a run in flight, learned from the app's activity store.
     *
     * Opening such a chat used to leave [ChatUiState.isRunning] false, so a send there was treated
     * as idle and went straight to the runtime. Antigravity cannot interrupt a one-shot turn (it
     * kills the process), so that send silently discarded the run the user was watching.
     */
    private val isSessionRunning: (String) -> Boolean = { false },
    /**
     * The provider retry the runtime last reported for a session, so a chat opened while its run is
     * waiting one out shows why at once instead of only after the next attempt (#1084).
     */
    private val sessionRetry: (String) -> RunRetry? = { null },
    private val shouldAutoAccept: () -> Boolean = { false },
    private val pendingPermissions: (String) -> List<PermissionRequest> = { emptyList() },
    /** Prior conversation carried here by an in-session agent switch. */
    private val continuation: ChatContinuation? = null,
    /** Keeps the pre-switch transcript attached to the session created on the new agent. */
    private val continuityStore: SessionContinuityStore? = null,
    private val effortStore: SessionEffortRepository = SessionEffortRepository(InMemorySharedPreferences()),
) : ViewModel() {
    /** [workspaceAttachmentNoteTemplate] split around its placeholder, or null when it has none. */
    private val workspaceNoteAffixes: Pair<String, String>? = workspaceNoteAffixesFor(workspaceAttachmentNoteTemplate)

    /** Identifies this chat's slot in the process-wide floating todo registry. */
    private val floatingTodoKey: String = UUID.randomUUID().toString()

    /**
     * Messages from before the agent switch, kept ahead of everything the new backend returns.
     * Ids are namespaced so they can never collide with ids minted by the new runtime.
     */
    private val continuationMessages: List<ChatMessage> =
        continuation?.messages.orEmpty().map { message ->
            message.copy(id = carriedMessageId(message.id), isStreaming = false)
        }
    private var transcriptPrefix: List<ChatMessage> = continuationMessages
    private var continuationSourceLabel: String = continuation?.sourceLabel.orEmpty()
    private var continuationTitle: String? =
        continuation?.title?.takeIf { it.isNotBlank() && continuationMessages.isNotEmpty() }

    /** Handoff block waiting to be prefixed to the first prompt sent on the new agent. */
    private var pendingHandoffContext: String? =
        continuation
            ?.takeIf { it.messages.isNotEmpty() }
            ?.let { buildHandoffContext(continuationMessages, sourceLabel = it.sourceLabel) }

    private val _uiState =
        MutableStateFlow(
            ChatUiState(
                backendName = backend?.displayName.orEmpty(),
                sessionTitle = continuationTitle.orEmpty(),
                messages = continuationMessages,
                selectedWorkspacePath = continuation?.directory,
                lastUsedVariants = backend?.let { effortStore.lastUsedVariants(it.id) }.orEmpty(),
            ),
        )
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    private val _sendBehavior = MutableStateFlow(initialSendBehavior)
    val sendBehavior: StateFlow<String> = _sendBehavior.asStateFlow()

    private val _workspaceTitleSource = MutableStateFlow("title")
    val workspaceTitleSource: StateFlow<String> = _workspaceTitleSource.asStateFlow()

    private val pullRequestRefs = MutableStateFlow<List<PullRequestRef>>(emptyList())

    /**
     * Pull requests the user hid with [dismissPullRequest]. Scanning re-derives the refs from the
     * transcript on every message change, so without this set every refetch would put the dismissed
     * badge back. Like [dismissedQuestionIds] it is cleared when the composer moves to another chat:
     * the dismissal belongs to the chat it was made in, and opening a chat is an explicit act of
     * attention that offers its badges again.
     */
    private val dismissedPullRequestKeys = mutableSetOf<String>()

    /**
     * Sessions whose idles currently belong to a run this chat interrupted rather than to the prompt
     * sent in its place.
     *
     * OpenCode reports one cancelled run as both `session.status: idle` and the deprecated
     * `session.idle`, so counting idles would not do; the window instead stays open until the
     * replacement run reports itself busy, and is closed by [closeInterruptWindow] if that turn ends
     * without ever getting there.
     */
    private val pendingInterrupts = mutableSetOf<String>()

    /**
     * Chats compacting before a prompt (#819). The compaction turn's idle must not drain the queue
     * over the prompt still waiting to be sent, and a stop during it cancels that prompt too.
     */
    private val compactingBeforePrompt = mutableSetOf<String>()
    private val stoppedWhileCompacting = mutableSetOf<String>()

    private class SteeringSession {
        val lock = Mutex()
        val jobs = mutableSetOf<Job>()
    }

    private val steering = mutableMapOf<String, SteeringSession>()

    private data class RunningChat(
        val startedAt: Long?,
        val steeredIds: Set<String>,
    )

    private val runningChats = mutableMapOf<String, RunningChat>()
    private val unconfirmed = mutableMapOf<String, MutableList<ChatMessage>>()
    private val messageQueue = MutableStateFlow<List<QueuedPrompt>>(emptyList())
    private val offlineMessageQueue = MutableStateFlow<List<QueuedPrompt>>(emptyList())
    private val undeliveredPrompts = MutableStateFlow<List<UndeliveredPrompt>>(emptyList())

    /** Prompt/command jobs launched for the current chat, cancelled when [continueFrom] replaces it. */
    private val activeTurnJobs = mutableSetOf<Job>()

    /**
     * Incremented only when [continueFrom] reassigns this view model to a different carried
     * conversation. Ordinary chat switches keep pre-existing behavior for sends that were already
     * creating their own session.
     */
    private var continuationEpoch: Long = 0L

    /** What the agent last got ready for in [onComposerEdited], and when. */
    private var preparedChat: List<Any?>? = null
    private var preparedAt = 0L

    private var eventJob: Job? = null
    private var tts: TextToSpeech? = null

    /** The answer last handed to [onTurnAnswered] per session, so a repeated idle does not hand it over again. */
    private val answeredIds = mutableMapOf<String, String>()

    /** The stretches of the running turn already handed to [onTurnProgress], per session. */
    private val progressSpoken = mutableMapOf<String, MutableSet<String>>()
    private var contextLimit: Long = 0L

    /** Codex fast-mode user choice; null follows the selected model's own default. */
    private var codexFastMode: Boolean? = initialCodexFastMode

    /** The selected model's Codex fast tier id, or null when that model offers no fast mode. */
    private var selectedFastServiceTier: String? = null

    /** Whether the selected model's Codex fast tier is on by default. */
    private var selectedFastByDefault: Boolean = false
    private var recoveringTransiently = false
    private val streamedParts = mutableMapOf<String, LinkedHashMap<String, ChatPart>>()

    /** Arguments of the most recent [openSession], so a failed history load can be retried as-is. */
    private var lastOpenedSessionId: String? = null
    private var lastOpenedTitle: String = ""
    private var lastOpenedParent: ParentSessionRef? = null
    private var lastOpenedDirectory: String? = null
    private var lastOpenedReadOnly: Boolean = false

    /** Message id to role, learned from `message.updated`, so user echoes can be skipped. */
    private val messageRoles = mutableMapOf<String, String>()

    /**
     * Maps subagent session IDs to their parent session ID so progress emitted by a child run
     * keeps the open parent chat's stall clock fresh while it waits on the subagent.
     */
    private val sessionParents = mutableMapOf<String, String>()

    /**
     * Replies a runtime handed over while still writing them (the local ACP live snapshot). Their
     * parts keep the ids the stream uses, so later stream events build on what was restored, the
     * same way Codex turns do, instead of replacing the reply with only the newest part.
     */
    private val liveReplyIds = mutableSetOf<String>()

    /**
     * Questions the user hid with [dismissQuestion]. A recovery fetch must not resurrect them:
     * they are still open server-side, so without this every refetch would put the card back.
     */
    private val dismissedQuestionIds = mutableSetOf<String>()
    private val connectionMonitor =
        ConnectionQualityMonitor(
            scope = viewModelScope,
            awaitForeground = awaitForeground,
            isMeteredNetwork = isMeteredNetwork,
        )

    // The three fields below are read and written only from the main thread: every writer is either
    // a viewModelScope coroutine (main-dispatched) or a UI callback, and [checkForStall] is called
    // from the watchdog and from the card's button, both of which are on it too.

    /** When the running turn last produced something the chat could see. */
    private var lastProgressAt: Long = now()

    /** Guards against a slow probe being started again by the next watchdog tick. */
    private var stallCheckRunning = false

    /** Guards against double-tapping Fork creating duplicate sessions while in flight. */
    private var isForking = false

    /** When the runtime was last asked about a quiet run, so the watchdog can space its probes. */
    private var lastStallProbeAt: Long = 0L

    /** Last failure reported by the event stream, or null while it is healthy. */
    private var streamError: String? = null
    private var stickySessionError: String? = null
    private var backupModelKeys: List<String> = emptyList()
    private var backupModelTurn: BackupModelTurn? = null

    /** A backup send waiting for the failed turn's idle, so that idle is not taken for the new turn's end. */
    private var pendingBackupRetry: QueuedPrompt? = null
    private var pendingBackupRetryJob: Job? = null

    init {
        if (backend is CodexTarget) trackCodexUsage(backend)
        pullRequestStatuses?.let(::trackPullRequests)
        streamErrorFlow?.let { flow ->
            viewModelScope.launch { flow.collect { streamError = it } }
        }
        // A permission answered from the notification (or the activity screen) never comes back
        // as an event, so without this the chat keeps showing a card for a settled request.
        resolvedPermissionFlow?.let { flow ->
            viewModelScope.launch {
                flow.collect { removeAnsweredPermission(it) }
            }
        }
        if (publishFloatingTodoOverlay) {
            // The overlay lives outside this chat screen, so the chats dismissal and the overlay's
            // share one via this flow: a dismissal from either surface lands in
            // [ChatUiState.dismissedTodoBarId] and re-publishes, hiding the other surface too.
            viewModelScope.launch {
                floatingTodoDismissals.collect { dismissal -> dismissal?.first?.let(::dismissTodoBar) }
            }
            viewModelScope.launch {
                floatingTodoOverlayEnabledFlow.collectLatest { enabled ->
                    if (!enabled) return@collectLatest
                    uiState
                        .map { state ->
                            val latest = latestTodoEntry(state.messages)
                            FloatingTodoChatSnapshot(
                                sessionId = state.sessionId,
                                runtimeId = backend?.id,
                                entryId = latest?.id,
                                todos = latest?.todos.orEmpty(),
                                dismissedTodoBarId = state.dismissedTodoBarId,
                                isRunning = state.isRunning,
                            )
                        }.distinctUntilChanged()
                        .conflate()
                        .collect { snapshot -> onFloatingTodoSnapshot(floatingTodoKey, snapshot) }
                }
            }
        }
        if (backend != null) {
            viewModelScope.launch {
                // Only real transitions are reported, so merely opening an idle chat is not
                // mistaken for a run that just ended.
                var runningSession: String? = null
                uiState
                    .map { it.sessionId to it.isRunning }
                    .distinctUntilChanged()
                    .collect { (sessionId, running) ->
                        if (sessionId == null) return@collect
                        // Only a run of the chat that is still on screen can be tracked here, so
                        // moving to another chat hands the old one to the runtime's own stream
                        // rather than reporting it finished. Reporting it finished on navigation
                        // cleared the drawer spinner for a turn that was still in flight, and a
                        // runtime that emits no busy status (Antigravity) never put it back until
                        // the next streamed token - so the drawer showed the chat as idle mid-run.
                        // The activity store still settles the session on the runtime's idle (or
                        // its watchdog if that never arrives).
                        runningSession?.let { previous ->
                            if (previous == sessionId && !running) {
                                onRunStateChanged(previous, false)
                                runningSession = null
                            } else if (previous != sessionId) {
                                runningSession = null
                            }
                        }
                        if (running && runningSession != sessionId) {
                            runningSession = sessionId
                            onRunStateChanged(sessionId, true)
                        }
                    }
            }
            eventJob =
                viewModelScope.launch {
                    (eventFlow ?: backend.events())
                        .catch { error -> reportError(error) }
                        .collect(::handleEvent)
                }
            viewModelScope.launch {
                var lastError: String? = null
                repeat(HEALTH_CHECK_ATTEMPTS) {
                    runCatching { backend.health() }
                        .onSuccess { health ->
                            _uiState.update {
                                it.copy(
                                    isConnected = health.healthy,
                                    backendName = "${backend.displayName} · ${health.version}",
                                    error = null,
                                )
                            }
                            refreshSlashCatalog()
                            return@launch
                        }
                        .onFailure { error -> lastError = error.safeMessage() }
                    delay(HEALTH_CHECK_DELAY_MS)
                }
                reportError(lastError)
            }
            if (monitorConnectionQuality) {
                connectionMonitor.startMonitoring { backend.health() }
                viewModelScope.launch {
                    connectionMonitor.quality.collect { quality ->
                        _uiState.update { it.copy(connectionQuality = quality) }
                    }
                }
            }
            viewModelScope.launch {
                uiState
                    .map { it.isRunning }
                    .distinctUntilChanged()
                    .collectLatest { running ->
                        if (!running) {
                            // Whatever the run was doing, it is not doing it any more.
                            if (inlineSubagentCallId == null) dismissedQuestionIds.clear()
                            _uiState.update { it.copy(stall = null, retry = null, processingStartedAt = null) }
                            return@collectLatest
                        }
                        recordProgress()
                        if (!monitorStalls) return@collectLatest
                        while (true) {
                            awaitForeground()
                            delay(STALL_CHECK_INTERVAL_MS)
                            // The wait between probes is applied here rather than to the delay
                            // itself, so a run that recovers and goes quiet again is measured on
                            // the short interval immediately instead of finishing out a long sleep
                            // that started while the warning was still up.
                            val waited = now() - lastStallProbeAt
                            if (_uiState.value.stall != null && waited < STALL_RECHECK_INTERVAL_MS) continue
                            checkForStall()
                        }
                    }
            }
        }
    }

    /**
     * Keeps the pull request badges above the composer in step with the transcript.
     *
     * Scanning is conflated rather than run per update: a streaming answer rewrites the message
     * list many times a second, and the links it contains do not change that fast. State and links
     * are combined separately so a badge appears the moment its link is printed, then fills in with
     * the diff size and state once GitHub answers.
     */
    private fun trackPullRequests(statuses: PullRequestStatusRepository) {
        viewModelScope.launch {
            uiState
                .map { it.sessionId to it.messages }
                .distinctUntilChanged()
                .conflate()
                .collect { (sessionId, messages) ->
                    // Record the chat's pull requests before applying any dismissal: the drawer's
                    // badge is about what the chat produced, not what the user hid in the composer.
                    val refs = pullRequestRefsIn(messages)
                    sessionId?.let { statuses.trackSession(it, refs) }
                    val visible = refs.filterNot { it.key in dismissedPullRequestKeys }
                    pullRequestRefs.value = visible
                    statuses.track(visible)
                    delay(PULL_REQUEST_SCAN_THROTTLE_MS)
                }
        }
        viewModelScope.launch {
            combine(pullRequestRefs, statuses.statuses) { refs, byKey ->
                refs.map { ref -> ChatPullRequest(ref, byKey[ref.key]) }
            }
                .distinctUntilChanged()
                .collect { pullRequests -> _uiState.update { it.copy(pullRequests = pullRequests) } }
        }
    }

    /**
     * Refetches any pull request state that has gone stale. The chat screen calls this on a timer
     * while it is on screen, so a badge follows a pull request that is merged or closed elsewhere.
     */
    fun refreshPullRequests() {
        pullRequestStatuses?.track(pullRequestRefs.value)
    }

    /**
     * Hides one pull request's badges above the composer. Nothing server-side tracks this — the
     * badge is a view over the transcript, and the transcript keeps its link — so this is purely a
     * local "stop showing me this": the ref is dropped from the composer here and stays dismissed
     * for as long as this chat is open. The drawer still shows the chat's pull request, because it
     * tracks the transcript independently of this dismissal.
     */
    fun dismissPullRequest(key: String) {
        dismissedPullRequestKeys += key
        pullRequestRefs.value = pullRequestRefs.value.filterNot { it.key == key }
    }

    /**
     * Loads the backend's slash commands and skills so the composer's `/` popup can offer them.
     */
    fun refreshSlashCatalog() {
        val currentBackend = backend ?: return
        viewModelScope.launch {
            runCatching { currentBackend.commands() }
                .onSuccess { commands ->
                    if (backend == currentBackend) {
                        _uiState.update { it.copy(slashCommands = commands) }
                    }
                }
            runCatching { currentBackend.skills() }
                .onSuccess { skills ->
                    if (backend == currentBackend) {
                        _uiState.update { it.copy(slashSkills = skills) }
                    }
                }
        }
    }

    fun selectWorkspace(path: String?) {
        if (_uiState.value.sessionId != null) return
        _uiState.update { it.copy(selectedWorkspacePath = path) }
    }

    /**
     * The user's own pick, as the settings effect last passed it. Opening a chat replaces the
     * selection with that chat's transcript model, so a new chat goes back to this one (#661).
     */
    private var preferredConfiguration: ModelConfiguration? = null
    private var selectionRevision = 0L

    private data class ModelConfiguration(
        val providerId: String?,
        val modelId: String?,
        val agentId: String?,
        val contextLimit: Long,
        val fastServiceTier: String?,
        val fastByDefault: Boolean,
        val fastDescription: String?,
    )

    fun selectConfiguration(
        providerId: String?,
        modelId: String?,
        agentId: String?,
        contextLimit: Long = 0L,
        fastServiceTier: String? = null,
        fastByDefault: Boolean = false,
        fastDescription: String? = null,
        fromPreferences: Boolean = false,
    ) {
        val preferred =
            ModelConfiguration(providerId, modelId, agentId, contextLimit, fastServiceTier, fastByDefault, fastDescription)
        preferredConfiguration = preferred
        val state = _uiState.value
        // A catalogue refresh replays the global preference. It must not replace a restored
        // session model (or the fallback model the user just picked an effort for).
        val changed = providerId != state.selectedProviderId || modelId != state.selectedModelId
        val replacingEffort = changed && state.effort != null
        val replay = fromPreferences && replacingEffort
        val codex = (backend as? RuntimeTarget)?.agent == LocalAgent.CODEX
        val keepSelection = providerId != null || codex || runtimeCatalogue() != null
        if (replay && keepSelection) {
            _uiState.update { it.copy(selectedAgentId = agentId) }
            revalidateModelSelection()
            return
        }
        var restoredEffort: SessionEffort? = null
        if (!fromPreferences || replacingEffort) {
            selectionRevision++
            if (changed && !state.isReadOnly) {
                restoredEffort = resolveEffortForModelSwitch(state.sessionId, providerId, modelId, fromPreferences)
            }
        }
        applyConfiguration(preferred, restoredEffort = restoredEffort)
    }

    private fun applyConfiguration(
        configuration: ModelConfiguration,
        restoredEffort: SessionEffort? = null,
    ) {
        val providerId = configuration.providerId
        val modelId = configuration.modelId
        val agentId = configuration.agentId
        val fastDescription = configuration.fastDescription
        this.contextLimit = configuration.contextLimit
        selectedFastServiceTier = configuration.fastServiceTier
        selectedFastByDefault = configuration.fastByDefault
        _uiState.update {
            val modelChanged = providerId != it.selectedProviderId || modelId != it.selectedModelId
            it.copy(
                selectedProviderId = providerId,
                selectedModelId = modelId,
                selectedAgentId = agentId,
                effort = if (modelChanged) restoredEffort else it.effort,
                fastModeDescription = fastDescription,
            )
        }
        refreshFastMode()
    }

    /**
     * Derives the three fast-mode fields from the model and the user's choice. Fast mode exists only
     * for a model that lists a fast tier, so every other model reads as unavailable.
     */
    private fun refreshFastMode() {
        val available = selectedFastServiceTier != null
        _uiState.update {
            it.copy(
                fastModeAvailable = available,
                fastModeEnabled = available && (codexFastMode ?: selectedFastByDefault),
            )
        }
    }

    /**
     * Sets the Codex fast-mode choice and persists it. Passing null returns to the model's default.
     */
    fun setFastMode(enabled: Boolean?) {
        codexFastMode = enabled
        onCodexFastModeChanged(enabled)
        refreshFastMode()
    }

    /**
     * The `serviceTier` for a prompt on the selected model: null when fast mode is unavailable or
     * still follows the default (Codex then chooses), the model's fast tier when the user turned it
     * on, and `"default"` when they turned it off on a model that would otherwise be fast.
     */
    private fun serviceTierForPrompt(): String? = codexServiceTier(selectedFastServiceTier, codexFastMode)

    fun setSendBehavior(behavior: String) {
        _sendBehavior.value = behavior
    }

    /** The backup models from settings, as `runtimeId|providerId/modelId` keys in the order they are tried (#1081). */
    fun setBackupModels(keys: List<String>) {
        backupModelKeys = keys
        val target = backend as? RuntimeTarget
        _uiState.update {
            it.copy(
                backupModelKeys = keys,
                showBackupModelHint = target != null && backupModelsFor(target.id, keys).isEmpty(),
            )
        }
    }

    fun setWorkspaceTitleSource(source: String) {
        _workspaceTitleSource.value = source
    }

    /**
     * Keeps unsent composer text for [sessionId]. Blank text clears the entry instead, so emptying
     * the field never leaves an empty draft behind to be "restored" later.
     */
    fun saveDraft(
        sessionId: String,
        text: String,
        model: String? = null,
        agent: String? = null,
    ) {
        if (text.isBlank()) {
            draftRepo?.clear(sessionId)
        } else {
            draftRepo?.save(sessionId, Draft(text, emptyList(), model, agent))
        }
    }

    fun loadDraft(sessionId: String): Draft? = draftRepo?.load(sessionId)

    fun clearDraft(sessionId: String) {
        draftRepo?.clear(sessionId)
    }

    fun selectVariant(
        variant: String?,
        providerId: String? = _uiState.value.selectedProviderId,
        modelId: String? = _uiState.value.selectedModelId,
    ) {
        val state = _uiState.value
        if (state.isReadOnly || providerId == null || modelId == null) return
        selectionRevision++
        val effort = SessionEffort(providerId, modelId, variant)
        // The composer may be showing a catalogue fallback before a preference has been saved.
        _uiState.update {
            it.copy(
                selectedProviderId = providerId,
                selectedModelId = modelId,
                effort = effort,
                lastUsedVariants = it.lastUsedVariants.withLastUsed(providerId, modelId, variant),
            )
        }
        state.sessionId?.let { saveEffort(it, effort) }
        backend?.let { effortStore.rememberLastUsed(it.id, effort) }
    }

    private fun clearSessionEffort(sessionId: String?) {
        if (backend != null && sessionId != null) effortStore.clear(backend.id, sessionId)
    }

    private fun clearActiveSessionEffort(sessionId: String?) {
        if (backend != null && sessionId != null) effortStore.clearActive(backend.id, sessionId)
    }

    private fun loadModelEffort(
        sessionId: String,
        providerId: String,
        modelId: String,
    ): SessionEffort? = backend?.let { effortStore.loadForModel(it.id, sessionId, providerId, modelId) }

    private fun resolveEffortForModelSwitch(
        sessionId: String?,
        providerId: String?,
        modelId: String?,
        fromPreferences: Boolean,
    ): SessionEffort? {
        if (sessionId == null) return null
        if (fromPreferences && providerId == null && modelId == null) {
            clearSessionEffort(sessionId)
            return null
        }
        val restored =
            if (providerId != null && modelId != null) {
                loadModelEffort(sessionId, providerId, modelId)?.validated(backend?.id, runtimeCatalogue())
            } else {
                null
            }
        if (restored != null) {
            saveEffort(sessionId, restored)
        } else {
            clearActiveSessionEffort(sessionId)
        }
        return restored
    }

    private fun saveEffort(
        sessionId: String,
        effort: SessionEffort,
    ) {
        backend?.let { effortStore.save(it.id, sessionId, effort) }
    }

    fun addAttachment(attachment: PromptAttachment) {
        _uiState.update { it.copy(attachments = it.attachments + attachment) }
    }

    fun addImageAttachment(
        attachment: PromptAttachment,
        preview: Bitmap,
    ) {
        _uiState.update {
            it.copy(
                attachments = it.attachments + attachment,
                imagePreviews = it.imagePreviews + preview,
            )
        }
    }

    /**
     * Drops the attachment at [index], along with its preview thumbnail when it has one.
     *
     * The preview bitmap is dropped, never recycled: the same instance is still referenced by the
     * composer row Compose is drawing this frame (and, once sent, by the optimistic message in the
     * transcript and by any queued prompt), so recycling it here crashed the next draw pass with
     * "Canvas: trying to use a recycled bitmap". Since API 26 the pixels live on the native heap
     * and are freed with the bitmap by the GC, so letting the last reference go is enough.
     */
    fun removeAttachment(index: Int) {
        _uiState.update { state ->
            val previewIndex = previewIndexForAttachment(state.attachments, index)
            state.copy(
                attachments = state.attachments.filterIndexed { i, _ -> i != index },
                imagePreviews =
                    previewIndex?.let { removed -> state.imagePreviews.filterIndexed { i, _ -> i != removed } }
                        ?: state.imagePreviews,
            )
        }
    }

    // The cumulative ledger is independent of context occupancy and can change after idle.
    private fun trackCodexUsage(target: CodexTarget) {
        viewModelScope.launch {
            // StateFlow can conflate A -> B -> A. Opening B cleared the usage even if we
            // never observed B, so reopening A must trigger a new read.
            uiState
                .map { it.sessionId to it.chatGeneration }
                .distinctUntilChanged()
                .collectLatest { (id, generation) ->
                    if (id == null) return@collectLatest
                    target.observeUsage(id).collect { rows ->
                        val usage = summarizeTokenUsage(rows.map { it.tokens })
                        _uiState.update {
                            if (it.sessionId == id && it.chatGeneration == generation) it.copy(sessionUsage = usage) else it
                        }
                    }
                }
        }
    }

    private fun refreshContextUsage(sessionId: String) {
        val currentBackend = backend ?: return
        val revision = selectionRevision
        viewModelScope.launch {
            runCatching {
                val messages = currentBackend.listMessages(sessionId)
                // The runtime's own count wins: an estimate from message tokens can miss cached
                // tokens. Without either, nothing is known: the session's own totals add up every
                // turn it ever had, not what is in the context now, so they made an empty-looking
                // chat count as full and compact before every prompt (#819).
                val reported = currentBackend.contextWindowUsage(sessionId)
                val used =
                    reported?.used ?: messages.asReversed()
                        .firstNotNullOfOrNull { message ->
                            message.info.tokens?.contextUsed
                                ?.takeIf { it > 0 && !message.info.role.equals("user", ignoreCase = true) }
                        }
                        ?: 0L
                Triple(used, reported?.size ?: 0L, summarizeSessionUsage(messages) to lastReplyModel(messages))
            }.onSuccess { (used, windowSize, usageAndModel) ->
                val (usage, ran) = usageAndModel
                _uiState.update {
                    // Only onto the chat it was read for: a slow read must not give another chat
                    // these totals or its context-window token count.
                    if (it.sessionId != sessionId) {
                        it
                    } else {
                        // A sub-agent chat opened before its first reply learns its model here (#1038).
                        val unsettled = it.parentSession != null && it.ranModel == null
                        val restorable = revision == selectionRevision && it.effort == null
                        val adopt = ran?.takeIf { unsettled && restorable }
                        it.copy(
                            contextTokensUsed = used,
                            contextWindowSize = windowSize,
                            sessionUsage = if (currentBackend is CodexTarget) it.sessionUsage else usage,
                            ranModel = ran ?: it.ranModel,
                            selectedProviderId = adopt?.providerId ?: it.selectedProviderId,
                            selectedModelId = adopt?.modelId ?: it.selectedModelId,
                        )
                    }
                }
            }
        }
    }

    // A createSession call may outlive its draft. Each turn keeps its own reference, so even
    // several creations finishing out of order cannot read a later chat's selection.
    private class DraftEffort {
        var onLeave: SessionEffort? = null
    }

    private var draftEffort = DraftEffort()

    private fun leaveChat() {
        withdrawCompactionQuestion()
        forgetBackupModelTurn()
        rememberRunningChat()
        draftEffort.onLeave = _uiState.value.effort
        draftEffort = DraftEffort()
    }

    // The transcript knows neither when the local queue dispatched a prompt nor which user
    // bubbles steered it. Keep these display hints across navigation while the turn is active.
    private fun rememberRunningChat() {
        val state = _uiState.value
        runningChats.keys.removeAll { it != state.sessionId && !isSessionRunning(it) }
        val sessionId = state.sessionId ?: return
        if (state.inlineSubagentCallId != null) return
        if (!state.isRunning) {
            runningChats.remove(sessionId)
            return
        }
        if (state.isLoadingHistory) return
        val ids = state.messages.filter { it.steered }.mapTo(mutableSetOf()) { it.id }
        runningChats[sessionId] = RunningChat(state.processingStartedAt, ids)
    }

    /**
     * @param parent the session this one was spawned from when the caller already knows it
     * (subagent drill-in). When null the parent is resolved from the backend so a subagent session
     * opened from anywhere else still offers a way back to the main agent.
     */
    @Suppress("LongMethod")
    fun openSession(
        sessionId: String,
        title: String = "",
        parent: ParentSessionRef? = null,
        directory: String? = null,
        readOnly: Boolean = false,
        initialDraft: String? = null,
    ) {
        val currentBackend = backend ?: return
        // A blank id is not a session: loading it would ask the runtime for `session//message` and
        // render its parameter error in place of the transcript. Open an empty chat instead.
        if (sessionId.isBlank()) {
            newSession()
            return
        }
        leaveChat()
        lastOpenedSessionId = sessionId
        lastOpenedTitle = title
        lastOpenedParent = parent
        lastOpenedDirectory = directory
        lastOpenedReadOnly = readOnly
        continuationTitle = null
        val record = continuityStore?.load(currentBackend.id, sessionId)
        transcriptPrefix = record?.messages.orEmpty().mapNotNull(::fromContinuityMessage)
        continuationSourceLabel = record?.sourceLabel.orEmpty()
        pendingHandoffContext =
            record
                ?.takeIf { !it.delivered && transcriptPrefix.isNotEmpty() }
                ?.let { buildHandoffContext(transcriptPrefix, sourceLabel = it.sourceLabel) }
        // Switching away from whatever chat was previously loaded here must drop its running
        // state too — otherwise the composer opens the new chat already stuck on the stop button
        // because the old chat happened to be mid-turn when the user navigated away.
        val switchingSession = _uiState.value.sessionId != sessionId
        // Opening a chat whose run is still in flight (started before this client opened it) must
        // not look idle: a send there would reach the runtime as an interrupt, which on Antigravity
        // kills the one-shot process instead of cancelling anything.
        val alreadyRunning = switchingSession && isSessionRunning(sessionId)
        if (switchingSession) pendingInterrupts.clear()
        // The composer is moving to another chat, so a preset chosen for the one it is leaving -
        // which never got a session to record it on - stops applying here.
        _uiState.update {
            it.copy(
                chatGeneration = it.chatGeneration + 1,
                draftSystemPrompt = null,
                // Another chat's totals until this one's are read would be wrong, not just stale.
                sessionUsage = if (switchingSession) null else it.sessionUsage,
            )
        }
        streamedParts.clear()
        messageRoles.clear()
        // Opening the chat is an explicit act of attention, so questions the user hid earlier are
        // offered again rather than staying suppressed by a stale dismissal.
        dismissedQuestionIds.clear()
        dismissedPullRequestKeys.clear()
        val offlineTexts =
            offlineMessageQueue.value
                .filter { it.sessionId == sessionId }
                .map { stripWorkspaceAttachmentRefs(it.previewText).first }
        // Prompts queued for this chat (their bubbles are not persisted yet) must be back on screen
        // when it is reopened, and prompts queued for another chat must not leak into it.
        val queuedBubbles = queuedUserMessages(sessionId)
        val saved = effortStore.load(currentBackend.id, sessionId)
        _uiState.update {
            it.copy(
                sessionId = sessionId,
                // The composer stays active while history loads. Restore the saved selection
                // together so even an immediate send belongs to the newly opened chat.
                selectedProviderId = saved?.providerId ?: it.selectedProviderId,
                selectedModelId = saved?.modelId ?: it.selectedModelId,
                effort = saved,
                sessionTitle = title,
                parentSession = parent,
                ranModel = it.ranModel.takeUnless { switchingSession },
                isReadOnly = readOnly,
                inlineSubagentCallId = null,
                retry = if (switchingSession) sessionRetry(sessionId).takeIf { alreadyRunning } else it.retry,
                latestPartId = null,
                isLoadingHistory = true,
                historyLoadFailed = false,
                messages = transcriptPrefix + queuedBubbles,
                permissions = pendingPermissions(sessionId),
                pendingQuestions = emptyList(),
                sessionDirectory = directory?.takeIf { dir -> dir.isNotBlank() },
                offlineQueue = offlineTexts,
                isOfflineQueued = offlineTexts.isNotEmpty(),
                unconfirmedSteer = unconfirmed[sessionId]?.firstOrNull(),
                queuedMessages = queuedMessagesFor(sessionId),
                isRunning = if (switchingSession) alreadyRunning else it.isRunning,
                processingStartedAt = if (switchingSession) runningChats[sessionId]?.startedAt else it.processingStartedAt,
                isThinking = if (switchingSession) alreadyRunning else it.isThinking,
                dismissedTodoBarId = null,
                editDraft = initialDraft ?: if (switchingSession) null else it.editDraft,
                error = null,
                // Another chat's window must not size this chat's meter while its usage loads;
                // the usage read below sets it again.
                contextWindowSize = 0L,
            )
        }
        if (saved != null) revalidateModelSelection()
        if (alreadyRunning) recordProgress()
        if (parent == null) resolveParentSession(sessionId)
        refreshPendingQuestions(sessionId)
        // Snapshotted before the load so a drain below (which removes the prompt from the queue)
        // cannot make the in-flight reload drop the bubble it had already drawn.
        val retainedQueuedTexts = heldQueuedTexts(sessionId)
        loadSessionHistory(currentBackend, sessionId, retainedQueuedTexts, readOnly)
    }

    /**
     * The bounded transcript read [openSession] launches: timeout, session guards, model
     * restore, and the held-prompt drain once the transcript is back (#652).
     */
    private fun loadSessionHistory(
        currentBackend: OpenCodeBackend,
        sessionId: String,
        retainedQueuedTexts: Set<String>,
        readOnly: Boolean,
    ) {
        val generation = _uiState.value.chatGeneration
        val revision = selectionRevision
        viewModelScope.launch {
            runCatching {
                withTimeoutOrNull(HISTORY_LOAD_TIMEOUT_MS) { currentBackend.listMessages(sessionId) }
                    ?: throw IllegalStateException(historyLoadTimeoutMessage)
            }
                .onSuccess { messages ->
                    if (_uiState.value.chatGeneration != generation || _uiState.value.sessionId != sessionId) return@onSuccess
                    val selectedModel = messages.asReversed().firstNotNullOfOrNull { it.info.model }
                    val ranModel = lastReplyModel(messages)
                    // A choice made after the last turn may already be newer than the transcript.
                    val restore = revision == selectionRevision && _uiState.value.effort == null
                    val reloaded = messages.mapNotNull(::toUiMessage).map(::restoreCodexStream)
                    // Restored bubbles of prompts recorded meanwhile are left out of the merge.
                    pruneUndeliveredRecordedIn(sessionId, reloaded)
                    val retainedSentIds =
                        undeliveredPrompts.value.filter { it.sessionId == sessionId }.mapTo(mutableSetOf()) { it.bubble.id }
                    _uiState.update {
                        // Those still waiting are known not to be in the transcript, so they are kept
                        // out of the merge, where they could be taken for an earlier message with the
                        // same text (or an earlier image), and go after it: they were sent last.
                        val (stillWaiting, restored) = it.messages.partition { message -> message.id in retainedSentIds }
                        // A sub-agent chat runs on the model its replies ran on, not the inherited choice.
                        val fromHistory = ((if (it.parentSession != null) ranModel else null) ?: selectedModel)?.takeIf { restore }
                        it.copy(
                            isLoadingHistory = false,
                            historyLoadFailed = false,
                            messages =
                                mergeSessionMessages(
                                    reloaded,
                                    restored,
                                    retainUserTexts = retainedQueuedTexts,
                                    retainIds =
                                        streamedParts.keys.filterTo(mutableSetOf()) { id ->
                                            id.startsWith(CODEX_TURN_PREFIX) || id in liveReplyIds
                                        },
                                ) + stillWaiting,
                            selectedProviderId = fromHistory?.providerId ?: it.selectedProviderId,
                            selectedModelId = fromHistory?.modelId ?: it.selectedModelId,
                            ranModel = ranModel,
                        )
                    }
                    // A transcript can name a model its provider no longer offers.
                    revalidateModelSelection()
                    refreshContextUsage(sessionId)
                    // A turn that ended while another chat was on screen never reached this chat's
                    // idle handler, so drain its held prompts here when it is reopened - after the
                    // selection above has been restored from this chat's own transcript, so the
                    // held prompt does not go out under the model of the chat we just left.
                    if (_uiState.value.sessionId == sessionId &&
                        !readOnly &&
                        _uiState.value.isConnected &&
                        !_uiState.value.isRunning
                    ) {
                        drainOfflineQueue()
                        drainQueue()
                    }
                }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    // A load that fails after the user switched chats must not clear the new
                    // chat's spinner or show the old chat's error there (#652).
                    if (_uiState.value.chatGeneration != generation || _uiState.value.sessionId != sessionId) return@onFailure
                    _uiState.update {
                        it.copy(
                            isLoadingHistory = false,
                            historyLoadFailed = true,
                            error = error.safeMessage("OpenCode operation failed"),
                        )
                    }
                }
        }
    }

    /** Re-runs the most recent [openSession] as-is, for the retry offer after a failed history load. */
    fun retryHistoryLoad() {
        val sessionId = lastOpenedSessionId ?: return
        openSession(
            sessionId = sessionId,
            title = lastOpenedTitle,
            parent = lastOpenedParent,
            directory = lastOpenedDirectory,
            readOnly = lastOpenedReadOnly,
        )
    }

    // History can restore a different model before its catalogue arrives. Never borrow the
    // previous model's fast tier or context limit while waiting for the matching entry.
    private fun refreshRestoredModel() {
        val state = _uiState.value
        val providerId = state.selectedProviderId
        val modelId = state.selectedModelId
        val preferred = preferredConfiguration
        if (preferred != null && preferred.providerId == providerId && preferred.modelId == modelId) {
            applyConfiguration(preferred.copy(agentId = state.selectedAgentId))
            return
        }
        applyCatalogueModel(providerId, modelId)
    }

    private fun applyCatalogueModel(
        providerId: String?,
        modelId: String?,
        restoredEffort: SessionEffort? = null,
    ) {
        val model = catalogueModel(providerId, modelId)
        applyConfiguration(
            ModelConfiguration(
                providerId,
                modelId,
                _uiState.value.selectedAgentId,
                contextLimit = model?.limit?.context ?: 0L,
                fastServiceTier = model?.codexFastServiceTier,
                fastByDefault = model?.codexFastByDefault == true,
                fastDescription = model?.codexFastDescription,
            ),
            restoredEffort = restoredEffort,
        )
    }

    /**
     * Replaces a selection the runtime's catalogue no longer lists. A history load can race the
     * catalogue, so this runs after the load and again from the UI when the catalogue settles. Only
     * a catalogue that belongs to this runtime and is not refreshing proves a model is gone.
     */
    fun revalidateModelSelection() {
        refreshRestoredModel()
        validateCatalogueSelection()
    }

    private fun validateCatalogueSelection() {
        val state = _uiState.value
        val catalogue = runtimeCatalogue() ?: return
        // A level a model no longer offers is not carried into other chats (#1007).
        val offered = state.lastUsedVariants.offeredBy(backend?.id, catalogue)
        if (offered != state.lastUsedVariants) _uiState.update { it.copy(lastUsedVariants = offered) }
        val validated = state.effort?.validated(backend?.id, catalogue)
        if (validated != null && validated != state.effort) {
            _uiState.update { it.copy(effort = validated) }
            if (!state.isReadOnly) state.sessionId?.let { saveEffort(it, validated) }
        }
        val corrected =
            selectionAfterCatalogueValidation(
                selection = ModelSelection(state.selectedProviderId, state.selectedModelId),
                runtimeId = backend?.id,
                agent = (backend as? RuntimeTarget)?.agent,
                catalogue = catalogue,
            ) ?: return
        selectionRevision++
        val restoredEffort =
            if (!state.isReadOnly) {
                resolveEffortForModelSwitch(state.sessionId, corrected.providerId, corrected.modelId, fromPreferences = false)
            } else {
                null
            }
        // A fallback belongs to this chat. Keep the global preference unchanged.
        applyCatalogueModel(corrected.providerId, corrected.modelId, restoredEffort = restoredEffort)
    }

    private val inlineSubagentCallId: String? get() = _uiState.value.inlineSubagentCallId

    /**
     * The parent chat's run state while a Claude subagent is shown inline: whether it was running
     * when the subagent opened, and whether its turn ended meanwhile. The idle is held back until
     * the parent is shown again, since its work (draining queued prompts, refreshing usage) acts
     * on the parent and a read-only view would drop a queued prompt.
     */
    private var parentRunStateBeforeInline: Pair<Boolean, Boolean>? = null
    private var parentIdledWhileInline = false

    /** Opens a subagent session started by the open chat, remembering the session to return to. */
    fun openSubagentSession(
        sessionId: String,
        title: String = "",
        directory: String? = null,
        readOnly: Boolean = false,
    ) {
        val current = _uiState.value
        val parent = current.sessionId?.let { ParentSessionRef(it, current.sessionTitle, current.sessionDirectory) }
        openSession(sessionId, title, parent, directory, readOnly = readOnly)
    }

    /**
     * Opens any [SubagentMeta] card in the shared read-only subagent view: external Codex threads
     * load via [openSubagentSession], while Claude `Task`/`Agent` runs project their grouped parts
     * inline and stay live while the parent turn streams.
     */
    fun openSubagent(meta: SubagentMeta) {
        when (meta) {
            is SubagentMeta.CodexActivity, is SubagentMeta.CodexCollabCall -> {
                val threadId = meta.targetThreadId ?: return
                openSubagentSession(
                    sessionId = threadId,
                    title = meta.displayTitle ?: threadId,
                    directory = _uiState.value.sessionDirectory,
                    readOnly = true,
                )
            }
            is SubagentMeta.ClaudeRun -> openInlineSubagent(meta)
        }
    }

    /**
     * Opens a Claude Code subagent's grouped conversation in the shared read-only chat view,
     * showing [SubagentSessionBanner] to return to the parent chat and updating live as child
     * events arrive on the parent session stream.
     */
    fun openInlineSubagent(meta: SubagentMeta.ClaudeRun) {
        withdrawCompactionQuestion()
        rememberRunningChat()
        val current = _uiState.value
        val parent =
            current.parentSession
                ?: current.sessionId?.let { ParentSessionRef(it, current.sessionTitle, current.sessionDirectory) }
        if (inlineSubagentCallId == null) {
            parentRunStateBeforeInline = current.isRunning to current.isThinking
            parentIdledWhileInline = false
        }
        _uiState.update {
            it.copy(
                sessionTitle = meta.displayTitle ?: meta.subagentType ?: subagentDefaultTitle,
                parentSession = parent,
                // The run's own model isn't in its grouped parts, so the chip says it isn't known.
                ranModel = null,
                isReadOnly = true,
                inlineSubagentCallId = meta.callId,
                isLoadingHistory = false,
                messages = meta.toChatMessages(),
                isRunning = meta.state == SubagentState.STARTED,
                isThinking = false,
                error = null,
            )
        }
    }

    /** Returns from a subagent session to the session that spawned it. */
    fun openParentSession() {
        val parent = _uiState.value.parentSession ?: return
        val wasInline = inlineSubagentCallId != null
        val savedRunState = parentRunStateBeforeInline
        val idled = parentIdledWhileInline
        parentRunStateBeforeInline = null
        parentIdledWhileInline = false
        openSession(parent.id, parent.title, directory = parent.directory)
        if (!wasInline) return
        if (idled) {
            handleSessionIdle(parent.id)
        } else if (savedRunState != null) {
            // Reopening the same session keeps the subagent view's run state; put the parent's back.
            _uiState.update {
                it.copy(
                    isRunning = savedRunState.first,
                    isThinking = savedRunState.second,
                    processingStartedAt = runningChats[parent.id]?.startedAt,
                )
            }
        }
    }

    /**
     * Asks the backend whether the open session is a subagent session. Failures leave the return
     * affordance hidden rather than surfacing an error the user cannot act on.
     */
    private fun resolveParentSession(sessionId: String) {
        val currentBackend = backend ?: return
        val isCodexBackend = (currentBackend as? RuntimeTarget)?.agent == LocalAgent.CODEX
        val revision = selectionRevision
        viewModelScope.launch {
            val parentId =
                runCatching { currentBackend.session(sessionId) }.getOrNull()?.parentId
                    ?: return@launch
            val parentSession = runCatching { currentBackend.session(parentId) }.getOrNull()
            val parentTitle = parentSession?.title.orEmpty()
            _uiState.update { state ->
                if (state.sessionId != sessionId) {
                    state
                } else {
                    // History may have landed first, before it was known to be a sub-agent chat (#1038).
                    val adopt = state.ranModel?.takeIf { revision == selectionRevision && state.effort == null }
                    state.copy(
                        parentSession = ParentSessionRef(parentId, parentTitle, parentSession?.directory),
                        isReadOnly = state.isReadOnly || isCodexBackend,
                        selectedProviderId = adopt?.providerId ?: state.selectedProviderId,
                        selectedModelId = adopt?.modelId ?: state.selectedModelId,
                    )
                }
            }
        }
    }

    /**
     * Picks a system-prompt preset for this chat.
     *
     * Recorded on the session when there is one, and held as [ChatUiState.draftSystemPrompt] until
     * the first message creates one when there is not.
     */
    fun selectSystemPrompt(presetId: String?) {
        val sessionId = _uiState.value.sessionId
        if (sessionId == null) {
            _uiState.update { it.copy(draftSystemPrompt = StagedSystemPrompt(presetId)) }
            return
        }
        onApplySystemPrompt(sessionId, presetId)
    }

    /**
     * Writes the preset [draft] onto the session this send just created, and consumes it.
     *
     * Called inside the send's own coroutine, before the turn is dispatched, because the send path
     * reads the session's preset when it builds the process arguments - doing this from a
     * recomposition instead would race the message it is meant to accompany.
     *
     * Only the chat's identity is captured by the caller, not the choice itself: a preset belongs to
     * a session, not to a turn - `ClaudeCodeTarget` reads one `promptId` off the session record for
     * every turn it sends - so while the session is still being created there is one choice to make
     * about it, and the last tap before it exists is that choice. Reading the draft here is what
     * makes the chip's answer and the session's answer the same thing.
     *
     * [generation] is what the caller does capture. If the composer has moved to another chat since,
     * the session this send just created belongs to that chat, and the abandoned chat's preset would
     * be applied to a conversation it was never chosen for - so it is dropped instead. The draft is
     * consumed only once applied, so a failed `createSession` leaves it in place for the retry.
     */
    private fun applyDraftSystemPrompt(
        sessionId: String,
        generation: Long,
    ) {
        if (_uiState.value.chatGeneration != generation) return
        val draft = _uiState.value.draftSystemPrompt ?: return
        onApplySystemPrompt(sessionId, draft.id)
        _uiState.update { it.copy(draftSystemPrompt = null) }
    }

    fun newSession() {
        leaveChat()
        // A fresh chat has no failed load to retry: forget the last open so a later generic
        // error cannot resurrect its retry button or reopen the session that failed (#652).
        lastOpenedSessionId = null
        lastOpenedTitle = ""
        lastOpenedParent = null
        lastOpenedDirectory = null
        lastOpenedReadOnly = false
        transcriptPrefix = emptyList()
        continuationSourceLabel = ""
        continuationTitle = null
        pendingHandoffContext = null
        streamedParts.clear()
        messageRoles.clear()
        dismissedQuestionIds.clear()
        dismissedPullRequestKeys.clear()
        pendingInterrupts.clear()
        val offlineTexts =
            offlineMessageQueue.value
                .filter { it.sessionId == null }
                .map { stripWorkspaceAttachmentRefs(it.previewText).first }
        _uiState.update {
            it.copy(
                editDraft = null,
                chatGeneration = it.chatGeneration + 1,
                draftSystemPrompt = null,
                sessionUsage = null,
                contextWindowSize = 0L,
                sessionId = null,
                effort = null,
                sessionTitle = "",
                parentSession = null,
                ranModel = null,
                isReadOnly = false,
                inlineSubagentCallId = null,
                messages = emptyList(),
                permissions = emptyList(),
                pendingQuestions = emptyList(),
                sessionDirectory = null,
                offlineQueue = offlineTexts,
                isOfflineQueued = offlineTexts.isNotEmpty(),
                unconfirmedSteer = null,
                queuedMessages = emptyList(),
                isRunning = false,
                processingStartedAt = null,
                isThinking = false,
                isListening = false,
                isSpeechProcessing = false,
                partialText = "",
                imagePreviews = emptyList(),
                dismissedTodoBarId = null,
                error = null,
                isLoadingHistory = false,
                historyLoadFailed = false,
            )
        }
        // The chat just left may have put its own transcript model in place of the user's pick.
        preferredConfiguration?.let(::applyConfiguration)
    }

    /**
     * Replaces this runtime's chat state with a conversation carried over from another agent.
     *
     * Used instead of creating another keyed view model per switch, so each runtime keeps one
     * instance with one event subscription and a long session of switching back and forth does
     * not accumulate abandoned view models.
     */
    fun continueFrom(continuation: ChatContinuation) {
        leaveChat()
        // This view model is being reassigned to a different conversation. Work started for the
        // previous one must not resume later and consume this one's pending context or state.
        continuationEpoch++
        cancelActiveTurns()
        steering.values.forEach { session -> session.jobs.toList().forEach { it.cancel() } }
        steering.clear()
        pendingSteers.clear()
        unconfirmed.clear()
        val seedMessages =
            continuation.messages.map { message ->
                message.copy(id = carriedMessageId(message.id), isStreaming = false)
            }
        transcriptPrefix = seedMessages
        continuationSourceLabel = continuation.sourceLabel
        continuationTitle = continuation.title.takeIf { it.isNotBlank() && seedMessages.isNotEmpty() }
        pendingHandoffContext =
            continuation
                .takeIf { it.messages.isNotEmpty() }
                ?.let { buildHandoffContext(seedMessages, sourceLabel = it.sourceLabel) }
        lastOpenedSessionId = null
        lastOpenedTitle = ""
        lastOpenedParent = null
        lastOpenedDirectory = null
        lastOpenedReadOnly = false
        streamedParts.clear()
        messageRoles.clear()
        parentRunStateBeforeInline = null
        parentIdledWhileInline = false
        dismissedQuestionIds.clear()
        dismissedPullRequestKeys.clear()
        pendingInterrupts.clear()
        isForking = false
        stickySessionError = null
        messageQueue.update { queue -> queue.filterNot { it.sessionId == null } }
        offlineMessageQueue.update { queue -> queue.filterNot { it.sessionId == null } }
        _uiState.update {
            it.copy(
                chatGeneration = it.chatGeneration + 1,
                draftSystemPrompt = null,
                sessionUsage = null,
                sessionId = null,
                effort = null,
                sessionTitle = continuationTitle.orEmpty(),
                parentSession = null,
                ranModel = null,
                isReadOnly = false,
                inlineSubagentCallId = null,
                messages = seedMessages,
                permissions = emptyList(),
                pendingQuestions = emptyList(),
                sessionDirectory = null,
                selectedWorkspacePath = continuation.directory,
                offlineQueue = emptyList(),
                isOfflineQueued = false,
                unconfirmedSteer = null,
                queuedMessages = emptyList(),
                isRunning = false,
                processingStartedAt = null,
                isThinking = false,
                isListening = false,
                isSpeechProcessing = false,
                partialText = "",
                attachments = emptyList(),
                imagePreviews = emptyList(),
                dismissedTodoBarId = null,
                stall = null,
                retry = null,
                error = null,
                reconnectStalled = false,
                editDraft = null,
                patchDiff = null,
                isLoadingHistory = false,
                historyLoadFailed = false,
                contextTokensUsed = 0L,
                contextWindowSize = 0L,
            )
        }
        // The chat just left may have put its own transcript model in place of the user's pick.
        preferredConfiguration?.let(::applyConfiguration)
    }

    /**
     * Removes the last user message from the open session — and anything the runtime already
     * replied with since — so its text can be corrected and resent: the "edit & resend" affordance
     * other chat UIs offer for undoing what you just sent (see issue #269).
     *
     * Only available while the backend can actually delete a message server-side
     * ([com.yugahashimoto.andcode.runtime.RuntimeCapabilities.editMessages]) and the turn is idle —
     * OpenCode itself refuses to delete out of a busy session, and a chat mid-turn has nothing
     * settled yet to edit. The removed messages are dropped from [ChatUiState.messages]
     * optimistically so the edit feels instant; a delete call that fails is surfaced through
     * [ChatUiState.error], and the transcript is immediately reloaded from the backend so any
     * message it refused to delete reappears instead of staying gone on screen. If that reload
     * itself fails, the failure is also surfaced through [ChatUiState.error] rather than left
     * silent — there is nothing left to reconcile the optimistic deletion against.
     *
     * The original text comes back through [ChatUiState.editDraft] rather than a return value, so it
     * reaches the composer the same one-shot way [ChatUiState.partialText] carries dictation in —
     * see [consumeEditDraft].
     */
    fun editLastUserMessage() {
        val currentBackend = backend ?: return
        val sessionId = _uiState.value.sessionId ?: return
        if (_uiState.value.isRunning || _uiState.value.isReadOnly) return
        if ((currentBackend as? RuntimeTarget)?.capabilities?.editMessages != true) return
        val messages = _uiState.value.messages
        val lastUserIndex = messages.indexOfLast { it.isUser }
        if (lastUserIndex < 0) return
        // Messages carried from another agent exist only on this client, not in this session.
        if (isCarriedMessageId(messages[lastUserIndex].id)) return
        val toRemove = messages.subList(lastUserIndex, messages.size).toList()
        val originalText = messages[lastUserIndex].text
        val idsToRemove = toRemove.map { it.id }.toSet()
        _uiState.update {
            it.copy(
                messages = it.messages.filterNot { message -> message.id in idsToRemove },
                editDraft = originalText,
            )
        }
        viewModelScope.launch {
            deleteTranscriptTail(currentBackend, sessionId, toRemove)
        }
    }

    /**
     * Removes the user message [messageId] and everything after it from the open session: the
     * "delete from here" action (#683), for a sent prompt that should never have been sent — a typo,
     * the wrong prompt, or one a provider refusal (see issue #682) left poisoning the context.
     *
     * Deleting only the tapped message would strand the replies to it in the transcript with nothing
     * to answer, so the tail from that message on goes together, exactly as [editLastUserMessage]
     * removes its tail. Same gates and failure handling as editing: the backend must be able to
     * delete server-side ([com.yugahashimoto.andcode.runtime.RuntimeCapabilities.editMessages]) and
     * the turn must be idle, the messages are dropped optimistically, and a refused delete reloads
     * the transcript so the screen never shows less than the backend kept.
     */
    fun deleteMessagesFrom(messageId: String) {
        val currentBackend = backend ?: return
        val sessionId = _uiState.value.sessionId ?: return
        if (_uiState.value.isRunning || _uiState.value.isReadOnly) return
        if ((currentBackend as? RuntimeTarget)?.capabilities?.editMessages != true) return
        if (isCarriedMessageId(messageId)) return
        val messages = _uiState.value.messages
        val index = messages.indexOfFirst { it.id == messageId }
        if (index < 0 || !messages[index].isUser) return
        val toRemove = messages.subList(index, messages.size).toList()
        if (toRemove.any { isCarriedMessageId(it.id) }) return
        val idsToRemove = toRemove.map { it.id }.toSet()
        _uiState.update {
            it.copy(messages = it.messages.filterNot { message -> message.id in idsToRemove })
        }
        viewModelScope.launch {
            deleteTranscriptTail(currentBackend, sessionId, toRemove)
        }
    }

    /**
     * Deletes [toRemove] from the backend newest-first, then reloads the transcript if any delete
     * was refused.
     *
     * Newest first: if a later delete fails, the ones already gone still leave a clean, shorter
     * transcript instead of a surviving message stranded ahead of a gap. A refused delete leaves
     * the backend holding messages the screen already dropped optimistically, so the reload puts
     * the transcript back in line with what the backend actually kept instead of silently lying to
     * the user. If the reload itself fails there is nothing left to reconcile with, so that failure
     * is also surfaced through [ChatUiState.error] rather than left silent.
     */
    private suspend fun deleteTranscriptTail(
        currentBackend: OpenCodeBackend,
        sessionId: String,
        toRemove: List<ChatMessage>,
    ) {
        if (toRemove.any { isCarriedMessageId(it.id) }) return
        var anyDeleteFailed = false
        toRemove.asReversed().forEach { message ->
            runCatching { currentBackend.deleteMessage(sessionId, message.id) }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    anyDeleteFailed = true
                    reportError(error)
                }
                .onSuccess { deleted ->
                    // The server signals real failures as thrown HTTP errors, so a `false`
                    // body is unlikely in practice - but deleteMessage's return value is
                    // treated as meaningful elsewhere, so a `false` here should not silently
                    // look like success either. There is no thrown error to report, so just
                    // fall into the same reconciliation reload a thrown failure triggers.
                    if (!deleted) anyDeleteFailed = true
                }
        }
        if (anyDeleteFailed) {
            runCatching { reloadMessages(currentBackend, sessionId) }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    reportError(error)
                }
        }
    }

    /**
     * Forks the active session into a new chat that ends with [messageId], and opens it.
     *
     * Backends with [com.yugahashimoto.andcode.runtime.RuntimeCapabilities.forkSessions] (OpenCode)
     * perform a native server-side fork. Other agents (Claude Code, Codex, Antigravity) create a
     * new session in the same workspace and pre-fill the composer with the transcript up to
     * [messageId] so the user can continue the branched conversation seamlessly.
     */
    fun forkSessionAt(messageId: String) {
        val currentBackend = backend ?: return
        val sessionId = _uiState.value.sessionId ?: return
        if (_uiState.value.isRunning || _uiState.value.isReadOnly || isForking) return
        if (isCarriedMessageId(messageId)) return
        val nativeFork = (currentBackend as? RuntimeTarget)?.capabilities?.forkSessions == true
        val snapshotMessages = _uiState.value.messages
        val generation = _uiState.value.chatGeneration
        val currentTitle = _uiState.value.sessionTitle
        val currentDirectory = _uiState.value.sessionDirectory ?: _uiState.value.selectedWorkspacePath
        isForking = true
        viewModelScope.launch {
            try {
                if (nativeFork) {
                    val boundary = forkBoundaryAfter(snapshotMessages, messageId)
                    runCatching { currentBackend.forkSession(sessionId, boundary) }
                        .onSuccess { forked ->
                            onSessionCreated()
                            // The user may have opened another chat while the fork was in flight;
                            // the new chat still appears in the list, but it must not replace what
                            // they are reading.
                            if (_uiState.value.chatGeneration != generation) return@onSuccess
                            openSession(
                                sessionId = forked.id,
                                title = forked.title.orEmpty(),
                                directory = forked.directory,
                            )
                        }
                        .onFailure { error ->
                            if (error is CancellationException) throw error
                            reportError(error)
                        }
                } else {
                    val targetMessageId = messageId.takeIf { it.isNotBlank() }
                    val forkedTitle = formatForkedTitle(currentTitle)
                    val contextPrompt = buildForkContextPrompt(snapshotMessages, targetMessageId)
                    runCatching { currentBackend.createSession(title = forkedTitle, directory = currentDirectory) }
                        .onSuccess { created ->
                            onSessionCreated()
                            if (_uiState.value.chatGeneration != generation) return@onSuccess
                            openSession(
                                sessionId = created.id,
                                title = created.title.orEmpty(),
                                directory = created.directory,
                                initialDraft = contextPrompt.takeIf(String::isNotBlank),
                            )
                        }
                        .onFailure { error ->
                            if (error is CancellationException) throw error
                            reportError(error)
                        }
                }
            } finally {
                isForking = false
            }
        }
    }

    /**
     * Fetches and shows the diff for a tapped [ChatPart.Patch] card, or the "diff unavailable"
     * state straight away when the backend cannot produce one at all
     * ([com.yugahashimoto.andcode.runtime.RuntimeCapabilities.diffCapable]) — a backend that cannot
     * produce a diff skips the round trip entirely rather than being called when it is already known
     * to have nothing to return.
     *
     * A git-capable backend can still come back empty for a workspace that turns out not to be a
     * git repository (see [ClaudeCodeTarget.sessionDiff]'s own git fallback); that is treated the
     * same as [RuntimeCapabilities.diffCapable] being false, since [ChatPart.Patch.files] is only
     * ever non-empty when the event stream already reported real changes, so an empty diff response
     * in that situation is itself the "can't diff here" signal rather than "nothing changed".
     */
    fun openPatchDiff(patch: ChatPart.Patch) {
        _uiState.update { it.copy(patchDiff = PatchDiffState.Loading(patch.id, patch.files)) }
        val currentBackend = backend
        if (currentBackend !is RuntimeTarget || !currentBackend.capabilities.diffCapable) {
            _uiState.update { it.copy(patchDiff = PatchDiffState.Unavailable(patch.id, patch.files)) }
            return
        }
        val sessionId = _uiState.value.sessionId
        if (sessionId == null) {
            _uiState.update { it.copy(patchDiff = PatchDiffState.Unavailable(patch.id, patch.files)) }
            return
        }
        val directory = _uiState.value.sessionDirectory
        viewModelScope.launch {
            val changes =
                runCatching { currentBackend.sessionDiff(sessionId, directory, patch.messageId) }
                    .getOrDefault(emptyList())
            // A dialog dismissed and reopened on a different patch while this fetch was still in
            // flight must not have its answer land on the wrong card.
            _uiState.update {
                if (it.patchDiff?.partId != patch.id) return@update it
                it.copy(
                    patchDiff =
                        if (changes.isEmpty()) {
                            PatchDiffState.Unavailable(patch.id, patch.files)
                        } else {
                            PatchDiffState.Loaded(patch.id, patch.files, changes)
                        },
                )
            }
        }
    }

    fun dismissPatchDiff() {
        _uiState.update { it.copy(patchDiff = null) }
    }

    /**
     * Re-fetches [sessionId]'s transcript from the backend and reconciles it into
     * [ChatUiState.messages], the same merge [openSession] does on its initial load. Used to bring
     * the on-screen transcript back in line with the backend after an optimistic change it turns out
     * the backend did not actually apply.
     *
     * Throws if the fetch itself fails; callers decide how to surface that.
     */
    private suspend fun reloadMessages(
        currentBackend: OpenCodeBackend,
        sessionId: String,
    ) {
        val messages = currentBackend.listMessages(sessionId)
        val reloaded = messages.mapNotNull(::toUiMessage)
        // Read outside the update below: it also drops prompts that are no longer waiting.
        val retainUserTexts = pendingQueuedTexts(sessionId)
        val retainUserIds = pendingUndeliveredIds(sessionId)
        _uiState.update { state ->
            if (state.sessionId != sessionId) {
                state
            } else {
                state.copy(
                    messages =
                        mergeSessionMessages(
                            reloaded,
                            state.messages,
                            retainUserTexts = retainUserTexts,
                            retainUserIds = retainUserIds,
                        ),
                )
            }
        }
    }

    /** Clears [ChatUiState.editDraft] once the composer has copied it into its own input state. */
    fun consumeEditDraft() {
        _uiState.update { it.copy(editDraft = null) }
    }

    /**
     * The inline parts of a prompt for [providerId]/[modelId]. A file that model's catalogue entry
     * says it cannot take (a PDF on a text+image model, issue #644) is left out when it has a
     * workspace copy, because the server would reject the whole turn for that one part; the prompt's
     * path note points the agent at the copy. The guest path itself is never sent.
     */
    private fun requestAttachments(
        attachments: List<PromptAttachment>,
        providerId: String?,
        modelId: String?,
    ): List<PromptAttachment> {
        val model = catalogueModel(providerId, modelId)
        return attachments
            .filterNot { it.hasWorkspaceCopy() && model.refuses(it.mime) }
            .map { it.copy(workspacePath = null) }
    }

    /** [modelId]'s entry in this runtime's catalogue, or null when it is not known. */
    private fun catalogueModel(
        providerId: String?,
        modelId: String?,
    ): OpenCodeModel? {
        if (modelId == null) return null
        return runtimeCatalogue()
            ?.takeIf { catalogue -> catalogue.runtimeId == backend?.id }
            ?.providers
            ?.all
            ?.firstOrNull { it.id == providerId }
            ?.models
            ?.get(modelId)
    }

    /**
     * Appends a reference for every [PromptAttachment] that only exists as a workspace file, so the
     * agent knows to read it from disk. Returns [text] unchanged when there is nothing to reference.
     */
    private fun appendWorkspaceAttachmentRefs(
        text: String,
        attachments: List<PromptAttachment>,
    ): String {
        if (attachments.isEmpty()) return text
        val refs =
            attachments.joinToString("\n") { attachment ->
                workspaceAttachmentNoteTemplate.format(attachment.workspacePath.orEmpty())
            }
        return if (text.isBlank()) refs else "$text\n\n$refs"
    }

    /** [template] split around its `%s`/`%1$s` placeholder, or null when it has none. */
    private fun workspaceNoteAffixesFor(template: String): Pair<String, String>? {
        val indexedPlaceholder = "%1" + '$' + "s"
        val placeholder = if (template.contains(indexedPlaceholder)) indexedPlaceholder else "%s"
        val at = template.indexOf(placeholder)
        return if (at < 0) null else template.substring(0, at) to template.substring(at + placeholder.length)
    }

    /**
     * The [text] as its sender wrote it, with the trailing workspace path notes
     * [appendWorkspaceAttachmentRefs] added for the agent removed again, plus the paths those
     * notes named (in the order they were appended). Notes written by another client, or typed
     * by the user as the last line, are removed the same way: the note is a prompt fragment for
     * the model, never part of what a bubble should read.
     */
    private fun stripWorkspaceAttachmentRefs(text: String): Pair<String, List<String>> {
        // An empty prefix would make every trailing line a note.
        if (workspaceNoteAffixes?.first.isNullOrEmpty()) return text to emptyList()
        var visible = text
        val paths = mutableListOf<String>()
        while (true) {
            val trimmed = visible.trimEnd('\n', '\r')
            val lineStart = trimmed.lastIndexOf('\n') + 1
            val path = workspaceNotePath(trimmed.substring(lineStart)) ?: break
            paths += path
            visible = trimmed.substring(0, lineStart)
        }
        paths.reverse()
        return visible.trimEnd('\n', '\r') to paths
    }

    /** The bubble drawn for a send before the runtime records it: [displayText], unless it is blank, plus the attachments. */
    private fun optimisticBubble(
        displayText: String,
        attachments: List<PromptAttachment>,
        imagePreviews: List<Bitmap>,
    ): ChatMessage =
        ChatMessage(
            isUser = true,
            parts =
                displayText.takeIf { it.isNotEmpty() }?.let {
                    listOf(ChatPart.Text(id = UUID.randomUUID().toString(), text = it))
                }.orEmpty(),
            attachments = attachments,
            imagePreviews = imagePreviews,
        )

    /** What a bubble drawn for a send shows: the preview text, or the text as normalized, without path notes. */
    private fun visiblePromptText(
        queuedPreviewText: String?,
        normalized: String,
    ): String = stripWorkspaceAttachmentRefs(queuedPreviewText ?: normalized).first

    /** The path named by [line] when it is a workspace path note, or null when it is not one. */
    private fun workspaceNotePath(line: String): String? {
        val (prefix, suffix) = workspaceNoteAffixes ?: return null
        if (!line.startsWith(prefix) || (suffix.isNotEmpty() && !line.endsWith(suffix))) return null
        return line.removePrefix(prefix).removeSuffix(suffix).takeIf { it.isNotBlank() }
    }

    fun sendMessage(text: String) {
        sendMessage(text, fromQueue = false)
    }

    /** Send just the card answer. Never consume the composer or interrupt the current turn. */
    fun sendAsyncReply(
        sessionId: String,
        text: String,
    ): Boolean {
        val state = _uiState.value
        if (state.sessionId != sessionId || state.isReadOnly || !state.isConnected) return false
        val target = backend as? RuntimeTarget ?: return false
        val bubble = optimisticBubble(text, emptyList(), emptyList())
        if (state.isRunning) {
            if (!target.capabilities.supportsSteering) return false
            submitSteer(target, PromptRequest(text = text), bubble, text, preserveComposer = true)
        } else {
            val prompt =
                QueuedPrompt(
                    text = text,
                    attachments = emptyList(),
                    imagePreviews = emptyList(),
                    sessionId = sessionId,
                    draftGeneration = state.chatGeneration,
                    drawn = false,
                    preserveComposer = true,
                )
            startPrompt(target, prompt, bubble)
        }
        return true
    }

    fun sendWithBehavior(
        text: String,
        behavior: SendBehavior,
    ) {
        sendMessage(text, fromQueue = false, overrideBehavior = behavior)
    }

    /** Restore only on an explicit tap. Never overwrite a draft typed while the RPC was in flight. */
    fun resolveUnconfirmedSteer(
        id: String,
        restore: Boolean,
    ) {
        val state = _uiState.value
        val sessionId = state.sessionId ?: draftSteerKey(state.chatGeneration)
        val pending = unconfirmed[sessionId] ?: return
        val message = pending.firstOrNull()?.takeIf { it.id == id } ?: return
        pending.removeAt(0)
        if (pending.isEmpty()) unconfirmed.remove(sessionId)
        _uiState.update {
            val next = it.copy(unconfirmedSteer = pending.firstOrNull())
            if (restore) {
                next.copy(editDraft = message.text, attachments = message.attachments, imagePreviews = message.imagePreviews)
            } else {
                next
            }
        }
    }

    private data class PendingSteer(
        var sessionId: String?,
        val generation: Long,
        val target: RuntimeTarget,
        val request: PromptRequest,
        val draft: ChatMessage,
    )

    private val pendingSteers = mutableListOf<PendingSteer>()

    private fun draftSteerKey(generation: Long) = "draft-steer:$generation"

    private fun expireSteer(pending: PendingSteer) {
        if (!pendingSteers.remove(pending)) return
        keepUnconfirmed(pending.sessionId ?: draftSteerKey(pending.generation), pending.draft)
    }

    private fun handleSessionStatus(event: OpenCodeEvent.SessionStatusChanged) {
        val activeSession = _uiState.value.sessionId
        if (event.status == "busy") flushSteers(event.sessionId)
        if (event.status == "idle" && event.sessionId !in pendingInterrupts) {
            runningChats.remove(event.sessionId)
            expireWaitingSteers(event.sessionId)
        }
        // session.idle is deprecated in favour of session.status; treat idle the same way,
        // and let a busy status pick up a run that was started from another client.
        if (event.sessionId != activeSession) return
        when (event.status) {
            "idle" -> handleSessionIdle(event.sessionId)
            "busy", "retry" -> {
                closeInterruptWindow(event.sessionId)
                if (!_uiState.value.isRunning) {
                    _uiState.update { it.copy(isRunning = true, processingStartedAt = now()) }
                }
                // Kept through the busy that starts each new attempt and only cleared by
                // output or the end of the run, so the card does not flicker back to
                // "Thinking" between failures.
                event.retry?.let { retry ->
                    _uiState.update { it.copy(retry = retry) }
                    leaveProviderRetryForBackup(event.sessionId, retry)
                }
            }
        }
    }

    /**
     * OpenCode waits out a rate limit or an exhausted free allowance by retrying the same model on
     * its own, so the turn never fails and no error reaches the chat (#1084). When a backup model is
     * set and the reply has not started, that wait is given up: the run is stopped and the request
     * goes to the next backup once the stop has settled, as after a turn error (#1081).
     */
    private fun leaveProviderRetryForBackup(
        sessionId: String,
        retry: RunRetry,
    ) {
        if (pendingBackupRetry != null) return
        val currentBackend = backend ?: return
        if (!retryWithBackupModel(sessionId, classifyChatError(retry.message), afterIdle = true)) return
        viewModelScope.launch {
            onSessionAborted(sessionId)
            runCatching { currentBackend.abortSession(sessionId) }
        }
    }

    private fun expireWaitingSteers(sessionId: String) {
        pendingSteers.filter { it.sessionId == sessionId }.forEach(::expireSteer)
    }

    // Capture the turn as soon as it exists. Never retry a write that may have reached the server.
    private fun flushSteers(sessionId: String) {
        for (pending in pendingSteers.filter { it.sessionId == sessionId }) {
            val deliver = pending.target.prepareSteer(sessionId, pending.request) ?: break
            if (pendingSteers.remove(pending)) launchSteer(sessionId, pending.draft, deliver)
        }
    }

    private fun attachCreatedSession(
        session: OpenCodeSession,
        draftGeneration: Long,
        draft: DraftEffort,
    ) {
        val state = _uiState.value
        val current = state.chatGeneration == draftGeneration
        val latest = if (current) state.effort else draft.onLeave
        latest?.let { saveEffort(session.id, it) }
        if (current) {
            applyDraftSystemPrompt(session.id, draftGeneration)
            _uiState.update {
                it.copy(
                    sessionId = session.id,
                    sessionTitle = session.title.ifBlank { it.sessionTitle },
                    sessionDirectory = session.directory?.takeIf { dir -> dir.isNotBlank() } ?: it.selectedWorkspacePath,
                )
            }
        }
        adoptUnassignedQueuedPrompts(session.id, draftGeneration)
    }

    /**
     * Keeps the transcript from before an agent switch attached to the session just created on the
     * new runtime, so reopening it from the drawer does not show only the post-switch half.
     */
    private fun saveContinuationPrefix(
        sessionId: String,
        prefix: List<ChatMessage>,
        sourceLabel: String,
    ) {
        val store = continuityStore ?: return
        val runtimeId = backend?.id ?: return
        if (prefix.isEmpty()) return
        val stored = prefix.mapNotNull(::toContinuityMessage)
        if (stored.isEmpty()) return
        store.save(
            runtimeId,
            sessionId,
            ContinuityRecord(
                messages = stored,
                sourceLabel = sourceLabel,
                delivered = false,
            ),
        )
    }

    /** Records that the first prompt carrying the pre-switch context reached the new backend. */
    private fun markContinuationDelivered(sessionId: String) {
        val store = continuityStore ?: return
        val runtimeId = backend?.id ?: return
        val record = store.load(runtimeId, sessionId) ?: return
        if (!record.delivered) {
            store.save(runtimeId, sessionId, record.copy(delivered = true))
        }
    }

    private fun toContinuityMessage(message: ChatMessage): ContinuityMessage? {
        val text = message.text
        val attachments =
            message.attachments.map { attachment ->
                ContinuityAttachment(
                    filename = attachment.filename,
                    mime = attachment.mime,
                    url =
                        attachment.url.takeUnless { url ->
                            url.startsWith("data:") && url.length > MAX_CONTINUITY_URL_CHARS
                        }.orEmpty(),
                )
            }
        if (text.isBlank() && attachments.isEmpty()) return null
        return ContinuityMessage(
            id = message.id,
            isUser = message.isUser,
            text = text,
            timestamp = message.timestamp,
            completedAt = message.completedAt,
            attachments = attachments,
        )
    }

    private fun fromContinuityMessage(stored: ContinuityMessage): ChatMessage? {
        val attachments = stored.attachments.map { PromptAttachment(it.filename, it.mime, it.url) }
        if (stored.text.isBlank() && attachments.isEmpty()) return null
        return ChatMessage(
            id = stored.id,
            isUser = stored.isUser,
            parts =
                stored.text.takeIf { it.isNotBlank() }?.let {
                    listOf(ChatPart.Text(id = "${stored.id}:text", text = it))
                }.orEmpty(),
            attachments = attachments,
            timestamp = stored.timestamp,
            completedAt = stored.completedAt,
            isStreaming = false,
        )
    }

    /**
     * Reconciles a backend transcript with what is on screen while keeping the carried transcript
     * ahead of the new runtime's segment. An empty backend result keeps the current view, matching
     * [mergeReloadedMessages].
     */
    private fun mergeSessionMessages(
        reloaded: List<ChatMessage>,
        existing: List<ChatMessage>,
        previewsByFilename: Map<String, Bitmap> = emptyMap(),
        retainIds: Set<String> = emptySet(),
        retainUserTexts: Set<String> = emptySet(),
        retainUserIds: Set<String> = emptySet(),
        retainMissingAssistant: Boolean = false,
    ): List<ChatMessage> {
        if (reloaded.isEmpty()) return existing
        val withPrefix = if (transcriptPrefix.isEmpty()) reloaded else transcriptPrefix + reloaded
        return mergeReloadedMessages(
            reloaded = withPrefix,
            existing = existing,
            previewsByFilename = previewsByFilename,
            retainIds = retainIds,
            retainUserTexts = retainUserTexts,
            retainUserIds = retainUserIds,
            retainMissingAssistant = retainMissingAssistant,
        )
    }

    private fun takePendingHandoffContext(): String? {
        val context = pendingHandoffContext ?: return null
        pendingHandoffContext = null
        return context
    }

    private fun restorePendingHandoffContext(context: String?) {
        if (context != null && pendingHandoffContext == null) {
            pendingHandoffContext = context
        }
    }

    private fun bindSteers(
        sessionId: String,
        generation: Long,
    ) {
        unconfirmed.remove(draftSteerKey(generation))?.let { drafts ->
            drafts.forEach { keepUnconfirmed(sessionId, it) }
        }
        pendingSteers.filter { it.sessionId == null && it.generation == generation }.forEach {
            it.sessionId = sessionId
            trackUndelivered(sessionId, it.draft.id)
        }
    }

    private fun submitSteer(
        target: RuntimeTarget,
        request: PromptRequest,
        userMessage: ChatMessage,
        normalized: String,
        preserveComposer: Boolean = false,
    ) {
        val state = _uiState.value
        val draft = userMessage.copy(parts = listOf(ChatPart.Text(id = userMessage.id, text = normalized)))
        _uiState.update {
            it.copy(
                messages = it.messages + userMessage.copy(steered = true),
                attachments = if (preserveComposer) it.attachments else emptyList(),
                imagePreviews = if (preserveComposer) it.imagePreviews else emptyList(),
            )
        }
        val pending = PendingSteer(state.sessionId, state.chatGeneration, target, request, draft)
        pendingSteers.add(pending)
        state.sessionId?.let { id ->
            trackUndelivered(id, userMessage.id)
            if (!preserveComposer) clearDraft(id)
            flushSteers(id)
        }
        if (pending in pendingSteers) {
            viewModelScope.launch {
                delay(STEER_TIMEOUT_MS)
                expireSteer(pending)
            }
        }
    }

    private fun launchSteer(
        sessionId: String,
        draft: ChatMessage,
        deliver: suspend () -> Unit,
    ) {
        val session = steering.getOrPut(sessionId) { SteeringSession() }
        val epochSnapshot = continuationEpoch
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                runCatching {
                    session.lock.withLock {
                        checkNotNull(withTimeoutOrNull(STEER_TIMEOUT_MS) { deliver() })
                    }
                }.onFailure { error ->
                    // A failed or cancelled write could already have reached the server, except
                    // when continueFrom replaced this chat; then its draft belongs to no screen.
                    if (continuationEpoch == epochSnapshot) keepUnconfirmed(sessionId, draft)
                    if (error is CancellationException) throw error
                }
            }
        session.jobs.add(job)
        job.invokeOnCompletion {
            session.jobs.remove(job)
            if (session.jobs.isEmpty()) steering.remove(sessionId, session)
        }
        job.start()
    }

    private fun trackOutgoingPrompt(
        sessionId: String?,
        bubbleId: String?,
        target: RuntimeTarget?,
        interrupting: Boolean,
    ) {
        // Codex may still return the previous transcript while turn/start is pending.
        if (sessionId != null && (interrupting || target?.agent == LocalAgent.CODEX)) {
            trackUndelivered(sessionId, bubbleId)
        }
    }

    private fun keepUnconfirmed(
        sessionId: String,
        draft: ChatMessage,
    ) {
        forgetUndelivered(draft.id)
        val pending = unconfirmed.getOrPut(sessionId) { mutableListOf() }
        pending.add(draft)
        _uiState.update { state ->
            if ((state.sessionId ?: draftSteerKey(state.chatGeneration)) != sessionId) return@update state
            state.copy(messages = state.messages.filterNot { it.id == draft.id }, unconfirmedSteer = pending.first())
        }
    }

    /** A waiting OpenCode V2 prompt would otherwise wake a session after Stop. */
    private fun cancelSteers(sessionId: String) {
        expireWaitingSteers(sessionId)
        steering.remove(sessionId)?.jobs?.toList()?.asReversed()?.forEach { it.cancel() }
    }

    /**
     * [fromQueue] means the prompt comes off the send queue. [alreadyDrawn] says whether it has a
     * bubble already (see [QueuedPrompt.drawn]), so sending it now does not add a second copy.
     */
    private fun sendMessage(
        text: String,
        fromQueue: Boolean,
        queuedMessageId: String? = null,
        queuedPreviewText: String? = null,
        overrideBehavior: SendBehavior? = null,
        alreadyDrawn: Boolean = fromQueue,
        compactFirst: Boolean? = null,
    ) {
        val state = _uiState.value
        if (state.isReadOnly) return
        val normalized = text.trim()
        val pendingAttachments = state.attachments
        if (normalized.isEmpty() && pendingAttachments.isEmpty()) return
        // Video file parts are rejected by most providers
        // ("'file part media type video/mp4' functionality not supported"), failing the
        // whole turn. Videos are converted to image frames at attach time, so reaching
        // here means a stale/queued attachment slipped through: block the send with a
        // clear error instead of breaking the session.
        if (pendingAttachments.any { VideoAttachmentHelper.isVideoMime(it.mime) }) {
            _uiState.update { it.copy(error = videoNotSupportedMessage) }
            return
        }
        // On a local runtime every attachment was copied into the workspace at attach time, and the
        // outgoing text points the agent at each copy. Only those that still carry inline content
        // reach the runtime as file parts: a MIME a provider would reject was copied with a blank url
        // and stays visible as a chip only. They keep their guest path until the request is built
        // (see [requestAttachments]), so a prompt held in a queue can still fall back to its copy. A
        // held prompt's text already carries the path notes, so they are not appended twice.
        val modelAttachments = pendingAttachments.filter { it.url.isNotBlank() }
        val workspaceAttachments = pendingAttachments.filterNot { it.workspacePath.isNullOrBlank() }
        val outgoingText = if (fromQueue) normalized else appendWorkspaceAttachmentRefs(normalized, workspaceAttachments)
        // What the bubble shows: the sender's own words, without the path notes the agent gets.
        // A prompt drained from the queue arrives carrying its notes in [normalized], so its
        // preview text (the words as first sent) wins when there is one.
        val displayText = visiblePromptText(queuedPreviewText, normalized)
        val currentBackend = backend
        if (currentBackend == null) {
            _uiState.update { it.copy(error = "OpenCode connection is not configured") }
            return
        }

        // A known backend command or skill is executed through the runtime's own command handling
        // (OpenCode expands the template server-side) rather than sent as a plain prompt.
        val target = currentBackend as? RuntimeTarget
        val behavior = resolveSendBehavior(_sendBehavior.value, target?.capabilities, overrideBehavior)
        val slashCommand = matchSlashCommand(normalized)
        if (slashCommand != null) {
            sendSlashCommand(slashCommand.first, slashCommand.second, fromQueue, queuedMessageId, alreadyDrawn, behavior)
            return
        }

        val prompt =
            QueuedPrompt(
                draftGeneration = state.chatGeneration,
                messageId = if (alreadyDrawn) queuedMessageId else null,
                text = outgoingText,
                previewText = displayText,
                attachments = modelAttachments,
                imagePreviews = state.imagePreviews,
                sessionId = state.sessionId,
                drawn = alreadyDrawn,
                compactFirst = compactFirst,
            )
        if (!state.isConnected) {
            holdOfflinePrompt(prompt, pendingAttachments)
            return
        }
        val userMessage = optimisticBubble(displayText, pendingAttachments, state.imagePreviews)
        if (state.isRunning && behavior != SendBehavior.INTERRUPT) {
            submitDuringTurn(prompt, userMessage, normalized, target, behavior, fromQueue)
            return
        }
        // Only a prompt the user is sending right now is worth a question; a queued one goes as is.
        if (mayAskToCompact(prompt, fromQueue) && shouldAskToCompact()) {
            val question = CompactionQuestion(normalized, overrideBehavior, state.chatGeneration)
            _uiState.update { it.copy(compactionQuestion = question) }
            return
        }
        startPrompt(currentBackend, prompt, userMessage)
    }

    private fun mayAskToCompact(
        prompt: QueuedPrompt,
        fromQueue: Boolean,
    ): Boolean = !fromQueue && prompt.compactFirst == null && prompt.sessionId != null

    private fun holdOfflinePrompt(
        prompt: QueuedPrompt,
        pendingAttachments: List<PromptAttachment>,
    ) {
        val userMessage =
            ChatMessage(
                isUser = true,
                parts = listOf(ChatPart.Text(id = UUID.randomUUID().toString(), text = prompt.previewText)),
                queuedOffline = true,
                attachments = pendingAttachments,
                imagePreviews = prompt.imagePreviews,
            )
        offlineMessageQueue.update {
            it + prompt.copy(messageId = if (prompt.drawn) prompt.messageId else userMessage.id, drawn = true)
        }
        _uiState.update {
            it.copy(
                messages = if (prompt.drawn) it.messages else it.messages + userMessage,
                offlineQueue = it.offlineQueue + prompt.previewText,
                isOfflineQueued = true,
                attachments = emptyList(),
                imagePreviews = emptyList(),
            )
        }
    }

    private fun submitDuringTurn(
        prompt: QueuedPrompt,
        userMessage: ChatMessage,
        normalized: String,
        target: RuntimeTarget?,
        behavior: SendBehavior,
        fromQueue: Boolean,
    ) {
        if (behavior == SendBehavior.STEER && !fromQueue && target != null) {
            val state = _uiState.value
            val request =
                PromptRequest(
                    text = prompt.text,
                    attachments = requestAttachments(prompt.attachments, state.selectedProviderId, state.selectedModelId),
                )
            submitSteer(target, request, userMessage, normalized)
            return
        }
        // A queued prompt gets a bubble when sent. An offline prompt keeps its existing bubble.
        updateMessageQueue { it + prompt }
        _uiState.update { it.copy(attachments = emptyList(), imagePreviews = emptyList()) }
    }

    private fun startPrompt(
        currentBackend: OpenCodeBackend,
        prompt: QueuedPrompt,
        userMessage: ChatMessage,
    ) {
        // A send, queue drain or card reply can beat the UI effect for a catalogue update.
        validateCatalogueSelection()
        // If the user stops this turn, the agent has to get ready again for the next message.
        preparedChat = null
        val live = _uiState.value
        val state = if (prompt.preserveComposer) live.copy(attachments = emptyList(), imagePreviews = emptyList()) else live
        val target = currentBackend as? RuntimeTarget
        val messageIdsBeforeSend = state.messages.map { it.id }.toSet()
        val pendingPreviewsByFilename = previewsByFilename(state.attachments, state.imagePreviews)
        val interrupting = state.isRunning
        dismissedQuestionIds.clear()
        val startedAt = now()
        // A request of the user's own replaces a backup send still waiting for the failed turn.
        if (prompt.backupModel == null) dropPendingBackupRetry()
        rememberBackupModelTurn(prompt, if (prompt.drawn) prompt.messageId else userMessage.id, state)

        _uiState.update {
            it.copy(
                backupModelSwitch = if (prompt.backupModel == null) null else it.backupModelSwitch,
                messages = if (prompt.drawn) it.messages else it.messages + userMessage,
                attachments = if (prompt.preserveComposer) it.attachments else emptyList(),
                imagePreviews = if (prompt.preserveComposer) it.imagePreviews else emptyList(),
                isRunning = true,
                processingStartedAt = startedAt,
                isThinking = true,
                retry = null,
                partialText = "",
                error = null,
            )
        }
        val bubbleId = if (prompt.drawn) prompt.messageId else userMessage.id
        trackOutgoingPrompt(_uiState.value.sessionId, bubbleId, target, interrupting)
        // A turn that replaces or queues behind a running one leaves isRunning true, so the stall
        // clock has to be restarted here rather than only on the idle-to-running transition.
        recordProgress()

        // Which chat asked, captured here because the coroutine below does not begin until the
        // dispatcher runs it - long enough for another chat to have been started. See
        // applyDraftSystemPrompt.
        launchPrompt(currentBackend, prompt, bubbleId, state, messageIdsBeforeSend, pendingPreviewsByFilename)
    }

    /** Tracks a prompt or command job so [continueFrom] can cancel work for the replaced chat. */
    private fun launchTurn(block: suspend CoroutineScope.() -> Unit) {
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) { block() }
        synchronized(activeTurnJobs) { activeTurnJobs += job }
        job.invokeOnCompletion {
            synchronized(activeTurnJobs) { activeTurnJobs.remove(job) }
        }
        job.start()
    }

    private fun cancelActiveTurns() {
        val jobs =
            synchronized(activeTurnJobs) {
                activeTurnJobs.toList().also { activeTurnJobs.clear() }
            }
        jobs.forEach { it.cancel() }
    }

    /**
     * Creates the session a prompt or command is about to use, or keeps the existing one.
     * Returns null when this send belongs to a chat that has since been replaced.
     */
    private suspend fun prepareTurnSession(
        currentBackend: OpenCodeBackend,
        existingSessionId: String?,
        workspacePath: String?,
        titleSnapshot: String?,
        prefixSnapshot: List<ChatMessage>,
        sourceLabelSnapshot: String,
        draftGeneration: Long,
        draft: DraftEffort,
        expectedContinuationEpoch: Long,
    ): PreparedTurnSession? {
        if (continuationEpoch != expectedContinuationEpoch) return null
        val session =
            if (existingSessionId == null) {
                currentBackend.createSession(
                    // A carried chat keeps its title; otherwise let OpenCode generate one.
                    title = titleSnapshot,
                    directory = workspacePath,
                )
            } else {
                null
            }
        if (session != null && continuationEpoch != expectedContinuationEpoch) {
            runCatching { currentBackend.deleteSession(session.id) }
            return null
        }
        val targetSessionId = existingSessionId ?: requireNotNull(session).id
        if (session != null) {
            attachCreatedSession(session, draftGeneration, draft)
            saveContinuationPrefix(session.id, prefixSnapshot, sourceLabelSnapshot)
            if (_uiState.value.chatGeneration == draftGeneration) continuationTitle = null
            bindSteers(session.id, draftGeneration)
            onSessionCreated()
        }
        return PreparedTurnSession(targetSessionId, created = session != null)
    }

    private fun launchPrompt(
        currentBackend: OpenCodeBackend,
        prompt: QueuedPrompt,
        bubbleId: String?,
        state: ChatUiState,
        messageIdsBeforeSend: Set<String>,
        pendingPreviewsByFilename: Map<String, Bitmap>,
    ) {
        val draftGeneration = prompt.draftGeneration
        val interrupting = state.isRunning
        val target = currentBackend as? RuntimeTarget
        val pendingAttachments = state.attachments
        val pendingPreviews = state.imagePreviews
        val workspacePath = state.selectedWorkspacePath
        val prefixSnapshot = transcriptPrefix
        val titleSnapshot = continuationTitle
        val sourceLabelSnapshot = continuationSourceLabel
        val continuationEpochSnapshot = continuationEpoch
        val handoffContextSnapshot = takePendingHandoffContext()
        val request = promptRequest(state, prompt, handoffContextSnapshot)
        val summarize = prompt.sessionId != null && (prompt.compactFirst ?: shouldSummarizeBeforePrompt())
        val draft = draftEffort
        launchTurn {
            // Captured once the target session is known so onFailure below can tell whether the
            // failure still concerns the chat currently on screen.
            var capturedSessionId: String? = null
            var handoffContextSent = false
            runCatching {
                val existingSessionId = prompt.sessionId
                val prepared =
                    prepareTurnSession(
                        currentBackend = currentBackend,
                        existingSessionId = existingSessionId,
                        workspacePath = workspacePath,
                        titleSnapshot = titleSnapshot,
                        prefixSnapshot = prefixSnapshot,
                        sourceLabelSnapshot = sourceLabelSnapshot,
                        draftGeneration = draftGeneration,
                        draft = draft,
                        expectedContinuationEpoch = continuationEpochSnapshot,
                    ) ?: return@runCatching
                val targetSessionId = prepared.sessionId
                capturedSessionId = targetSessionId
                if (prepared.created) {
                    trackOutgoingPrompt(targetSessionId, bubbleId, target, interrupting)
                }
                if (summarize) {
                    if (!compactBeforePrompt(currentBackend, targetSessionId, request)) {
                        returnStoppedPrompt(targetSessionId, bubbleId, prompt)
                        return@runCatching
                    }
                    if (continuationEpoch != continuationEpochSnapshot) return@runCatching
                    refreshContextUsage(targetSessionId)
                }
                if (interrupting) interruptRunningTurn(currentBackend, targetSessionId)
                if (continuationEpoch != continuationEpochSnapshot) return@runCatching
                currentBackend.sendMessage(targetSessionId, request)
                handoffContextSent = true
                if (handoffContextSnapshot != null) markContinuationDelivered(targetSessionId)
                if (continuationEpoch != continuationEpochSnapshot) return@runCatching
                flushSteers(targetSessionId)
                refreshSentTitle(currentBackend, targetSessionId)
                if (!prompt.preserveComposer) clearDraft(targetSessionId)
                pollSentMessage(currentBackend, targetSessionId, messageIdsBeforeSend, pendingPreviewsByFilename)
            }.onFailure { error ->
                if (error is CancellationException) throw error
                if (!handoffContextSent && _uiState.value.chatGeneration == draftGeneration) {
                    restorePendingHandoffContext(handoffContextSnapshot)
                }
                onSendFailed(
                    error = error,
                    sentSessionId = capturedSessionId,
                    bubbleId = bubbleId,
                    draftGeneration = draftGeneration,
                    pendingAttachments = pendingAttachments,
                    pendingPreviews = pendingPreviews,
                )
            }
        }
    }

    /** Freeze the active chat's choices at dispatch, before session creation or summarization can suspend. */
    private fun promptRequest(
        state: ChatUiState,
        prompt: QueuedPrompt,
        handoffContext: String?,
    ): PromptRequest {
        val backup = prompt.backupModel
        val settings =
            requestSettings(state).let { chosen ->
                // A backup model has its own reasoning levels and tiers: the chat's do not carry over.
                if (backup == null) {
                    chosen
                } else {
                    chosen.copy(providerId = backup.providerId, modelId = backup.modelId, variant = null, serviceTier = null)
                }
            }
        return settings.copy(
            text = handoffContext?.let { appendHandoffContext(it, prompt.text) } ?: prompt.text,
            attachments = requestAttachments(prompt.attachments, settings.providerId, settings.modelId),
        )
    }

    /** The chat's current choices as a request without a message. */
    private fun requestSettings(state: ChatUiState): PromptRequest =
        PromptRequest(
            text = "",
            providerId = state.selectedProviderId,
            modelId = state.selectedModelId,
            agent = state.selectedAgentId,
            // Keep the saved choice while metadata is missing, but don't send an unlisted level.
            variant =
                state.selectedVariant?.takeUnless {
                    catalogueModel(state.selectedProviderId, state.selectedModelId)?.variants?.isEmpty() == true
                },
            serviceTier = serviceTierForPrompt(),
        )

    /** The user is writing a message. An agent that needs seconds to start can use the time until it is sent. */
    fun onComposerEdited() {
        val state = _uiState.value
        val currentBackend = backend ?: return
        if (state.isReadOnly || state.isRunning || !state.isConnected) return
        // A new chat's own system prompt reaches the agent only once that chat exists.
        if (state.draftSystemPrompt != null) return
        val request = requestSettings(state)
        val chat = listOf(currentBackend.id, state.sessionId ?: state.chatGeneration, state.selectedWorkspacePath, request)
        if (chat == preparedChat && now() - preparedAt < PREPARE_AGAIN_MILLIS) return
        preparedChat = chat
        preparedAt = now()
        viewModelScope.launch {
            runCatching { currentBackend.prepareMessage(state.sessionId, state.selectedWorkspacePath, request) }
        }
    }

    private fun applyRefreshedMessages(
        messages: List<ChatMessage>,
        messageIdsBeforeSend: Set<String> = emptySet(),
    ) {
        val state = _uiState.value
        if (messages == state.messages) return
        // Reconnecting can reveal output before the next poll. Compare the content the user
        // sees, ignoring metadata such as streaming flags, so both clocks agree on progress.
        if (state.isRunning) {
            val previous = state.messages.associateBy { it.id }
            val hasOutput =
                messages.any { message ->
                    val old = previous[message.id]
                    !message.isUser && message.id !in messageIdsBeforeSend &&
                        (old == null || message.parts != old.parts || message.attachments != old.attachments)
                }
            if (hasOutput) recordProgress()
        }
        _uiState.update { it.copy(messages = messages) }
    }

    private suspend fun pollSentMessage(
        currentBackend: OpenCodeBackend,
        targetSessionId: String,
        messageIdsBeforeSend: Set<String>,
        pendingPreviewsByFilename: Map<String, Bitmap>,
    ) {
        var sessionCompleted = false

        // Every update below is guarded on the chat still being on screen: if the user
        // switches to another session, this poll must not keep overwriting its transcript
        // or clearing its running state with data that belongs to the old one.
        fun isStillActive() = _uiState.value.sessionId == targetSessionId
        val pollFinished =
            withTimeoutOrNull(RESPONSE_POLL_TIMEOUT_MS) {
                while (isStillActive() && _uiState.value.isRunning) {
                    delay(RESPONSE_POLL_INTERVAL_MS)
                    // The turn can end while this slept; the idle handler owns the
                    // transcript then. Another fetch here would merge against a stream
                    // cache it has already cleared and drop what only this client has.
                    if (!isStillActive() || !_uiState.value.isRunning) return@withTimeoutOrNull
                    // Snapshotted before the fetch: the idle can clear the stream cache
                    // while it is in flight, and merging against an empty live view would
                    // drop what only this client has.
                    val retainIds = streamedParts.keys.toSet()
                    runCatching { currentBackend.listMessages(targetSessionId) }
                        .onSuccess { serverMessages ->
                            if (!isStillActive()) return@onSuccess
                            val uiMessages =
                                mergeSessionMessages(
                                    serverMessages.mapNotNull(::toUiMessage),
                                    _uiState.value.messages,
                                    pendingPreviewsByFilename,
                                    retainIds,
                                    retainUserTexts = pendingQueuedTexts(targetSessionId),
                                    retainUserIds = pendingUndeliveredIds(targetSessionId),
                                    retainMissingAssistant = true,
                                )
                            if (uiMessages.isNotEmpty()) applyRefreshedMessages(uiMessages, messageIdsBeforeSend)
                            // Completion is read off the transcript. A session object
                            // carries no completion time — only assistant messages do — so
                            // polling the session never ended the run and the composer sat
                            // on the stop button until the 2 minute timeout expired.
                            if (turnFinished(serverMessages, messageIdsBeforeSend)) {
                                sessionCompleted = true
                                _uiState.update { it.copy(isRunning = false, isThinking = false) }
                            }
                        }
                }
            }
        closeInterruptWindow(targetSessionId)
        // Some runtimes deliver the final message but drop session.idle. Do not
        // leave the UI in the running state when the bounded fallback poll ends — but
        // only when the transcript holds nothing still in flight. An assistant message
        // that merely exists is not enough: a turn running a tool call has its preamble
        // persisted, and settling on that ended a live run on screen two minutes in,
        // leaving the tool card on "running" while the agent worked on.
        if (isStillActive() && (sessionCompleted || pollFinished == null)) {
            settleTurnAfterPoll(
                currentBackend = currentBackend,
                targetSessionId = targetSessionId,
                messageIdsBeforeSend = messageIdsBeforeSend,
                previewsByFilename = pendingPreviewsByFilename,
                sessionCompleted = sessionCompleted,
                stillOpen = ::isStillActive,
            )
        }
    }

    /**
     * Compacts [sessionId] before a prompt goes out (#819). Returns false when the user stopped
     * the compaction, so the prompt it was for must not be sent either.
     */
    private suspend fun compactBeforePrompt(
        currentBackend: OpenCodeBackend,
        sessionId: String,
        request: PromptRequest,
    ): Boolean {
        compactingBeforePrompt += sessionId
        return try {
            runCatching {
                currentBackend.summarizeSession(
                    sessionId = sessionId,
                    providerId = request.providerId.orEmpty(),
                    modelId = request.modelId.orEmpty(),
                )
            }.onFailure { if (it is CancellationException) throw it }
            !stoppedWhileCompacting.remove(sessionId)
        } finally {
            compactingBeforePrompt -= sessionId
            stoppedWhileCompacting -= sessionId
        }
    }

    /**
     * Puts a prompt whose pre-prompt compaction was stopped back in the composer, unsent (#819):
     * the stop was for the whole send, not only for the compaction in front of it.
     */
    private fun returnStoppedPrompt(
        sessionId: String,
        bubbleId: String?,
        prompt: QueuedPrompt,
    ) {
        bubbleId?.let(::forgetUndelivered)
        if (_uiState.value.sessionId != sessionId) return
        _uiState.update { state ->
            state.copy(
                messages = if (bubbleId == null) state.messages else state.messages.filterNot { it.id == bubbleId },
                editDraft = prompt.text.takeIf(String::isNotBlank) ?: state.editDraft,
                attachments = state.attachments.ifEmpty { prompt.attachments },
                imagePreviews = if (state.attachments.isEmpty()) prompt.imagePreviews else state.imagePreviews,
            )
        }
    }

    /**
     * Puts the composer back the way the send found it after a prompt could not be delivered.
     *
     * Only the chat that asked is restored: a draft that belongs to another chat, or one the user
     * has retyped since (a newer [draftGeneration]), keeps whatever it has now.
     */
    private fun onSendFailed(
        error: Throwable,
        sentSessionId: String?,
        bubbleId: String?,
        draftGeneration: Long,
        pendingAttachments: List<PromptAttachment>,
        pendingPreviews: List<Bitmap>,
    ) {
        sentSessionId?.let(::closeInterruptWindow)
        pendingSteers.filter { it.sessionId == sentSessionId && it.generation == draftGeneration }.forEach(::expireSteer)
        bubbleId?.let(::forgetUndelivered)
        if (_uiState.value.chatGeneration != draftGeneration) return
        if (retryWithBackupModel(sentSessionId, classifyChatError(error), afterIdle = false)) return
        if (sentSessionId == null || _uiState.value.sessionId == sentSessionId) {
            // A prompt the runtime refused starts no turn, so no turn error will announce it.
            if (classifyChatError(error) != ChatErrorKind.TRANSIENT_CONNECTION) {
                handOverFailure(sentSessionId ?: _uiState.value.sessionId, error.safeMessage("OpenCode operation failed"))
            }
            _uiState.update {
                it.copy(
                    attachments = it.attachments.ifEmpty { pendingAttachments },
                    imagePreviews = if (it.attachments.isEmpty()) pendingPreviews else it.imagePreviews,
                    isRunning = false,
                    isThinking = false,
                )
            }
        }
        reportError(error)
    }

    /**
     * Keeps the prompt a turn starts from, so a rate limit or quota error can send it again to a
     * backup model (#1081). A backup send carries on the models already tried for the same request.
     */
    private fun rememberBackupModelTurn(
        prompt: QueuedPrompt,
        bubbleId: String?,
        state: ChatUiState,
    ) {
        val chosen = state.selectedProviderId?.let { provider -> state.selectedModelId?.let { "$provider/$it" } }
        val model = prompt.backupModel?.key ?: chosen
        val carried = backupModelTurn?.takeIf { prompt.backupModel != null }?.tried.orEmpty()
        backupModelTurn =
            BackupModelTurn(
                sessionId = prompt.sessionId ?: state.sessionId,
                prompt = prompt.copy(backupModel = null),
                bubbleId = bubbleId,
                tried = carried + listOfNotNull(model),
            )
    }

    private fun markBackupModelTurnProgressed() {
        val turn = backupModelTurn ?: return
        if (!turn.progressed) backupModelTurn = turn.copy(progressed = true)
    }

    /**
     * Sends the current turn's prompt again to the next backup model when the reply stopped on a
     * rate limit or quota error before showing anything (#1081). Returns false, leaving the error to
     * be shown as usual, when no backup model is set or left, the reply had already started (sending
     * it again could run its tools twice), or the error belongs to another chat.
     */
    private fun retryWithBackupModel(
        sessionId: String?,
        kind: ChatErrorKind?,
        afterIdle: Boolean,
    ): Boolean {
        val limited = kind == ChatErrorKind.RATE_LIMITED || kind == ChatErrorKind.ZEN_FREE_QUOTA
        val turnSessionId = backupModelTurn?.sessionId ?: _uiState.value.sessionId
        val sameSession = sessionId == null || sessionId == turnSessionId
        val alreadyWaiting = afterIdle && limited && pendingBackupRetry != null
        if (alreadyWaiting && sameSession) return true
        val target = backend as? RuntimeTarget
        val retry = target?.let { backupRetryFor(it, sessionId, kind) }
        when {
            retry == null -> Unit
            !afterIdle -> startPrompt(target, retry, optimisticBubble(retry.previewText, emptyList(), emptyList()))
            else -> {
                // A turn error is followed by the runtime's idle for that turn. Sent before it, the new
                // turn would be taken as finished by that idle, so the send waits for it, with a short
                // limit in case a runtime sends no idle after an error.
                pendingBackupRetry = retry
                scheduleBackupRetry(BACKUP_RETRY_IDLE_WAIT_MS)
            }
        }
        return retry != null
    }

    /**
     * The current turn's prompt addressed to the next backup model, with the chat told about the
     * switch, or null when the error is not a rate limit or quota, the turn belongs to another chat or
     * already showed something, or no backup model is set or left.
     */
    private fun backupRetryFor(
        target: RuntimeTarget,
        sessionId: String?,
        kind: ChatErrorKind?,
    ): QueuedPrompt? {
        val turn = backupModelTurn
        val state = _uiState.value
        val limited = kind == ChatErrorKind.RATE_LIMITED || kind == ChatErrorKind.ZEN_FREE_QUOTA
        val sameChat = turn != null && (sessionId == null || turn.sessionId == null || sessionId == turn.sessionId)
        val usable = limited && sameChat && state.isConnected && !state.isReadOnly
        val next =
            turn
                ?.takeIf { usable && !it.progressed && !state.showsReplyAfter(it.bubbleId) }
                ?.let { nextBackupModel(target.id, backupModelKeys, it.tried, ::backupModelOffered) }
        if (turn == null || next == null) return null
        val from = turn.tried.lastOrNull()?.let(::backupModelLabel) ?: state.selectedModelId.orEmpty()
        _uiState.update { it.copy(backupModelSwitch = BackupModelSwitch(from = from, to = backupModelLabel(next.key))) }
        return turn.prompt.copy(
            messageId = turn.bubbleId,
            sessionId = state.sessionId ?: turn.sessionId,
            drawn = true,
            compactFirst = false,
            preserveComposer = true,
            backupModel = next,
        )
    }

    private fun sendPendingBackupRetry() {
        val retry = pendingBackupRetry ?: return
        dropPendingBackupRetry()
        val state = _uiState.value
        val target = backend as? RuntimeTarget ?: return
        // The user may have opened another chat while the send waited; it belongs to the old one.
        if (state.isReadOnly || !retry.belongsTo(state.sessionId, state.chatGeneration)) return
        // A run stopped for a provider retry (#1084) can still show text or run a tool before its
        // stop lands, and sending then would repeat that work on the backup.
        val turn = backupModelTurn
        if (turn != null && (turn.progressed || state.showsReplyAfter(turn.bubbleId))) {
            _uiState.update { it.copy(backupModelSwitch = null) }
            return
        }
        startPrompt(target, retry, optimisticBubble(retry.previewText, emptyList(), emptyList()))
    }

    private fun scheduleBackupRetry(waitMs: Long) {
        pendingBackupRetryJob?.cancel()
        pendingBackupRetryJob =
            viewModelScope.launch {
                delay(waitMs)
                sendPendingBackupRetry()
            }
    }

    /** Leaving a chat ends its backup tracking: its later events are not watched, so a resend could repeat work. */
    private fun forgetBackupModelTurn() {
        dropPendingBackupRetry()
        backupModelTurn = null
        _uiState.update { it.copy(backupModelSwitch = null) }
    }

    private fun dropPendingBackupRetry() {
        pendingBackupRetry = null
        // Called from the job itself when the wait runs out; cancelling it then is harmless.
        pendingBackupRetryJob?.cancel()
        pendingBackupRetryJob = null
    }

    /**
     * Whether the runtime still offers a backup model. Only a settled catalogue of this runtime can
     * say it is gone; without one the model is tried, and a refusal moves on to the next backup.
     */
    private fun backupModelOffered(model: BackupModel): Boolean {
        val catalogue = runtimeCatalogue()?.takeIf { it.runtimeId == backend?.id && !it.isRefreshing } ?: return true
        return catalogue.providers.all.firstOrNull { it.id == model.providerId }?.models?.containsKey(model.modelId) == true
    }

    /** A model's name from the runtime's catalogue for a `providerId/modelId` key, or the key itself. */
    private fun backupModelLabel(key: String): String {
        val providerId = key.substringBefore('/')
        val modelId = key.substringAfter('/')
        return catalogueModel(providerId, modelId)?.name?.takeIf(String::isNotBlank) ?: key
    }

    /**
     * Sends a slash command or skill through the runtime's command handling.
     *
     * OpenCode expands the command's template server-side and runs it as a turn; Claude Code and
     * Antigravity receive `/name` as a prompt and interpret it themselves. The turn is completed and
     * polled exactly like [sendMessage], so the same completion signals drive the UI.
     */
    fun sendSlashCommand(
        command: String,
        arguments: String,
    ) {
        val behavior = resolveSendBehavior(_sendBehavior.value, (backend as? RuntimeTarget)?.capabilities)
        sendSlashCommand(command, arguments, fromQueue = false, behavior = behavior)
    }

    private fun sendSlashCommand(
        command: String,
        arguments: String,
        fromQueue: Boolean,
        queuedMessageId: String? = null,
        alreadyDrawn: Boolean = fromQueue,
        behavior: SendBehavior,
    ) {
        if (_uiState.value.isReadOnly) return
        val currentBackend = backend
        if (currentBackend == null) {
            _uiState.update { it.copy(error = "OpenCode connection is not configured") }
            return
        }
        val displayText = "/$command${arguments.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()}"
        val messageIdsBeforeSend = _uiState.value.messages.map { it.id }.toSet()

        val userMessage =
            ChatMessage(
                isUser = true,
                parts = listOf(ChatPart.Text(id = UUID.randomUUID().toString(), text = displayText)),
            )
        val offline = !_uiState.value.isConnected
        // Slash commands use a separate endpoint and cannot steer.
        if (offline || (behavior != SendBehavior.INTERRUPT && _uiState.value.isRunning)) {
            holdCommand(userMessage, alreadyDrawn, queuedMessageId, offline)
            return
        }
        val interrupting = _uiState.value.isRunning
        dismissedQuestionIds.clear()
        val startedAt = now()

        _uiState.update {
            it.copy(
                messages = if (alreadyDrawn) it.messages else it.messages + userMessage,
                isRunning = true,
                processingStartedAt = startedAt,
                isThinking = true,
                retry = null,
                partialText = "",
                error = null,
            )
        }
        // A turn that replaces or queues behind a running one leaves isRunning true, so the stall
        // clock has to be restarted here rather than only on the idle-to-running transition.
        recordProgress()

        launchCommand(currentBackend, command, arguments, interrupting, messageIdsBeforeSend)
    }

    private fun holdCommand(
        message: ChatMessage,
        alreadyDrawn: Boolean,
        queuedMessageId: String?,
        offline: Boolean,
    ) {
        val prompt =
            QueuedPrompt(
                draftGeneration = _uiState.value.chatGeneration,
                messageId = if (alreadyDrawn) queuedMessageId else message.id.takeIf { offline },
                text = message.text,
                attachments = emptyList(),
                imagePreviews = emptyList(),
                sessionId = _uiState.value.sessionId,
                drawn = offline || alreadyDrawn,
            )
        if (!offline) {
            updateMessageQueue { it + prompt }
            return
        }
        offlineMessageQueue.update { it + prompt }
        _uiState.update {
            it.copy(
                messages = if (alreadyDrawn) it.messages else it.messages + message.copy(queuedOffline = true),
                offlineQueue = it.offlineQueue + message.text,
                isOfflineQueued = true,
            )
        }
    }

    private fun launchCommand(
        currentBackend: OpenCodeBackend,
        command: String,
        arguments: String,
        interrupting: Boolean,
        messageIdsBeforeSend: Set<String>,
    ) {
        // As in sendMessage - which chat asked, so a preset is not applied to a different one.
        val draftGeneration = _uiState.value.chatGeneration
        val existingSessionIdSnapshot = _uiState.value.sessionId
        val workspacePathSnapshot = _uiState.value.selectedWorkspacePath
        val prefixSnapshot = transcriptPrefix
        val titleSnapshot = continuationTitle
        val sourceLabelSnapshot = continuationSourceLabel
        val continuationEpochSnapshot = continuationEpoch
        val draft = draftEffort
        launchTurn {
            var capturedSessionId: String? = null
            runCatching {
                val prepared =
                    prepareTurnSession(
                        currentBackend = currentBackend,
                        existingSessionId = existingSessionIdSnapshot,
                        workspacePath = workspacePathSnapshot,
                        titleSnapshot = titleSnapshot,
                        prefixSnapshot = prefixSnapshot,
                        sourceLabelSnapshot = sourceLabelSnapshot,
                        draftGeneration = draftGeneration,
                        draft = draft,
                        expectedContinuationEpoch = continuationEpochSnapshot,
                    ) ?: return@runCatching
                val targetSessionId = prepared.sessionId
                capturedSessionId = targetSessionId

                if (interrupting) interruptRunningTurn(currentBackend, targetSessionId)
                if (continuationEpoch != continuationEpochSnapshot) return@runCatching

                // Commands run through the runtime's command endpoint without a handoff prefix;
                // any pending context stays queued for the next plain prompt (the continuity record
                // remains undelivered until that send succeeds).
                // The command endpoint on OpenCode runs the whole turn before answering, so it is
                // fired in its own coroutine: the poll loop below (and the SSE stream) drive the UI
                // without waiting on an HTTP call that may outlive a long turn.
                launch {
                    runCatching {
                        currentBackend.executeCommand(
                            sessionId = targetSessionId,
                            command = command,
                            arguments = arguments,
                        )
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        reportError(error)
                    }
                }

                if (continuationEpoch != continuationEpochSnapshot) return@runCatching
                refreshSentTitle(currentBackend, targetSessionId)
                clearDraft(targetSessionId)
                pollCommand(currentBackend, targetSessionId, messageIdsBeforeSend)
            }.onFailure { error ->
                if (error is CancellationException) throw error
                onSendFailed(
                    error = error,
                    sentSessionId = capturedSessionId,
                    bubbleId = null,
                    draftGeneration = draftGeneration,
                    pendingAttachments = emptyList(),
                    pendingPreviews = emptyList(),
                )
            }
        }
    }

    private suspend fun refreshSentTitle(
        currentBackend: OpenCodeBackend,
        targetSessionId: String,
    ) {
        runCatching { currentBackend.session(targetSessionId).title }
            .onSuccess { title ->
                if (_uiState.value.sessionId == targetSessionId && title.isNotBlank() && title != _uiState.value.sessionTitle) {
                    _uiState.update { it.copy(sessionTitle = title) }
                    // Local runtimes like Claude Code derive the stand-in title from the
                    // first prompt inside sendMessage, after the createSession refresh
                    // above already populated the drawer with the default name.
                    onSessionCreated()
                }
            }
    }

    private suspend fun pollCommand(
        currentBackend: OpenCodeBackend,
        targetSessionId: String,
        messageIdsBeforeSend: Set<String>,
    ) {
        var sessionCompleted = false

        fun isStillActive() = _uiState.value.sessionId == targetSessionId
        val pollFinished =
            withTimeoutOrNull(RESPONSE_POLL_TIMEOUT_MS) {
                while (isStillActive() && _uiState.value.isRunning) {
                    delay(RESPONSE_POLL_INTERVAL_MS)
                    // The turn can end while this slept; the idle handler owns the
                    // transcript then. Another fetch here would merge against a stream
                    // cache it has already cleared and drop what only this client has.
                    if (!isStillActive() || !_uiState.value.isRunning) return@withTimeoutOrNull
                    sessionCompleted = refreshCommandMessages(currentBackend, targetSessionId, messageIdsBeforeSend)
                }
            }
        closeInterruptWindow(targetSessionId)
        if (isStillActive() && (sessionCompleted || pollFinished == null)) {
            settleCommand(currentBackend, targetSessionId, messageIdsBeforeSend, sessionCompleted)
        }
    }

    private suspend fun refreshCommandMessages(
        currentBackend: OpenCodeBackend,
        targetSessionId: String,
        messageIdsBeforeSend: Set<String>,
    ): Boolean {
        var completed = false
        // Snapshotted before the fetch: the idle can clear the stream cache
        // while it is in flight, and merging against an empty live view would
        // drop what only this client has.
        val retainIds = streamedParts.keys.toSet()
        runCatching { currentBackend.listMessages(targetSessionId) }
            .onSuccess { serverMessages ->
                if (_uiState.value.sessionId != targetSessionId) return@onSuccess
                val uiMessages =
                    mergeSessionMessages(
                        serverMessages.mapNotNull(::toUiMessage),
                        _uiState.value.messages,
                        retainIds = retainIds,
                        retainUserTexts = pendingQueuedTexts(targetSessionId),
                        retainUserIds = pendingUndeliveredIds(targetSessionId),
                        retainMissingAssistant = true,
                    )
                if (uiMessages.isNotEmpty()) applyRefreshedMessages(uiMessages, messageIdsBeforeSend)
                if (turnFinished(serverMessages, messageIdsBeforeSend)) {
                    completed = true
                    _uiState.update { it.copy(isRunning = false, isThinking = false) }
                }
            }
        return completed
    }

    private suspend fun settleCommand(
        currentBackend: OpenCodeBackend,
        targetSessionId: String,
        messageIdsBeforeSend: Set<String>,
        sessionCompleted: Boolean,
    ) {
        // See sendMessage: a command's fallback has the same rule as a prompt's, so a command
        // still running its tools is not settled when the poll times out.
        settleTurnAfterPoll(
            currentBackend = currentBackend,
            targetSessionId = targetSessionId,
            messageIdsBeforeSend = messageIdsBeforeSend,
            previewsByFilename = emptyMap(),
            sessionCompleted = sessionCompleted,
            stillOpen = { _uiState.value.sessionId == targetSessionId },
        )
    }

    /**
     * Ends the turn on screen for a runtime that delivered its final message but dropped
     * `session.idle`, once the bounded poll behind [sendMessage] or a slash command has given up.
     *
     * Shared by both paths because they settled the same way for the same reason, and both had
     * the same defect: they took any assistant message as proof the turn was over, which a turn
     * still working satisfies on its first persisted line.
     */
    private suspend fun settleTurnAfterPoll(
        currentBackend: OpenCodeBackend,
        targetSessionId: String,
        messageIdsBeforeSend: Set<String>,
        previewsByFilename: Map<String, Bitmap>,
        sessionCompleted: Boolean,
        stillOpen: () -> Boolean,
    ) {
        val serverMessages =
            runCatching { currentBackend.listMessages(targetSessionId) }.getOrNull() ?: return
        // Probing is not instant: the user may have left the chat, or another turn may have taken
        // it over, while this request was in flight.
        if (!stillOpen()) return
        if (!sessionCompleted && !turnIsOver(serverMessages, messageIdsBeforeSend)) return
        // Captured before the stream cache is cleared: the final reload must keep what this
        // client streamed that the transcript still does not carry, not drop it the way it
        // otherwise would.
        val retainedIds = streamedParts.keys.toSet()
        streamedParts.clear()
        // Re-attach the in-memory previews the same way the polling loop does: the final reload
        // otherwise drops them, and a runtime whose attachment URLs are not inlineable data URLs
        // would lose the just-sent image the moment the send completed.
        val uiMessages =
            mergeSessionMessages(
                serverMessages.mapNotNull(::toUiMessage),
                _uiState.value.messages,
                previewsByFilename,
                retainedIds,
                retainUserTexts = pendingQueuedTexts(targetSessionId),
                retainUserIds = pendingUndeliveredIds(targetSessionId),
                retainMissingAssistant = true,
            )
        _uiState.update {
            it.copy(
                messages = uiMessages,
                isRunning = false,
                isThinking = false,
            )
        }
        // Refresh after the final assistant message is persisted. The pre-send refresh only
        // contains the previous turn's tokens.
        refreshContextUsage(targetSessionId)
        // The turn ended through this fallback rather than the runtime's own idle, so the idle
        // handler will not drain the queue: a prompt sent while the run was going would wait
        // forever.
        drainQueue()
    }

    /**
     * If [text] invokes a command or skill the backend knows about, returns it as `(name, arguments)`.
     *
     * App-level commands (`/new`, `/clear`, …) are not backend commands, so they are left alone and
     * keep their existing handling.
     */
    private fun matchSlashCommand(text: String): Pair<String, String>? {
        if (!text.startsWith("/")) return null
        val firstLineEnd = text.indexOf('\n')
        val firstLine = if (firstLineEnd == -1) text else text.substring(0, firstLineEnd)
        val tokens = firstLine.split(" ")
        val rawName = tokens.firstOrNull()?.trimStart('/')?.trim().orEmpty()
        if (rawName.isEmpty()) return null
        val restOfLine = tokens.drop(1).joinToString(" ")
        val restOfInput = if (firstLineEnd == -1) "" else text.substring(firstLineEnd + 1)
        val arguments =
            when {
                restOfLine.isNotEmpty() && restOfInput.isNotEmpty() -> "$restOfLine\n$restOfInput"
                else -> restOfLine + restOfInput
            }
        val state = _uiState.value
        val known =
            state.slashCommands.any { it.name == rawName } || state.slashSkills.any { it.name == rawName }
        return if (known) rawName to arguments else null
    }

    /**
     * True once the assistant has answered this prompt and marked its reply finished.
     *
     * The newest message being a completed assistant turn is the signal every runtime reports;
     * requiring a reply that did not exist before the prompt keeps the previous turn's completion
     * from ending the new one instantly.
     *
     * A provider failure recorded on the reply ends the turn too. OpenCode persists a dropped
     * provider stream (ECONNRESET and friends) as `info.error` and often never stamps
     * `time.completed` on it, so waiting for the timestamp left the failed turn's red card in the
     * transcript under a spinner that only the two-minute fallback timeout cleared.
     */
    private fun turnFinished(
        messages: List<OpenCodeMessage>,
        messageIdsBeforeSend: Set<String>,
    ): Boolean {
        val newest = messages.lastOrNull()?.info ?: return false
        if (newest.role == "user") return false
        val answeredThisPrompt =
            messages.any { it.info.role != "user" && it.info.id !in messageIdsBeforeSend }
        // A completed timestamp next to a tool call still in flight is not the end of the turn.
        val completed = newest.time.completed != null && !inspectRun(messages).hasRunningTool
        return answeredThisPrompt && (newest.error != null || completed)
    }

    /**
     * Whether the bounded post-send poll, and the slash-command equivalent behind it, may end the
     * turn on screen now that they have stopped polling.
     *
     * They exist for the runtimes that deliver the final message but drop `session.idle`, and they
     * used to settle as soon as *any* assistant message existed for the prompt, which a turn still
     * working passes on its very first line: "running your command, will reply when it finishes"
     * is persisted as an assistant message within seconds. A long tool call therefore looked
     * finished the moment the two-minute poll ran out, and the chat dropped the run, freed the
     * composer, stopped draining the queue and left the tool card spinning while the agent worked
     * on — the mid-session stop this exists to prevent.
     *
     * What the transcript can prove is smaller than "the turn is over": only that the newest
     * assistant message has nothing in flight. That is the test used here, and deliberately so. A
     * completion stamp is not available from every runtime — Claude Code never writes one, and
     * Codex only writes one when its history is backfilled after the fact — so requiring one would
     * leave a chat whose idle was lost stuck on the stop button with no fallback at all.
     */
    private fun turnIsOver(
        messages: List<OpenCodeMessage>,
        messageIdsBeforeSend: Set<String>,
    ): Boolean {
        val answeredThisPrompt =
            messages.any { it.info.role == "assistant" && it.info.id !in messageIdsBeforeSend }
        // A runtime that marks the reply in flight says it is still being written: the poll ran
        // out, not the turn.
        if (!answeredThisPrompt || messages.lastOrNull()?.info?.inFlight == true) return false
        val signals = inspectRun(messages)
        // A failure the provider recorded ends the turn whatever else it left behind: a tool the
        // failure stranded on "running" is not evidence of work.
        if (signals.providerFailed) return true
        val state = _uiState.value
        // Prompts the run is waiting on do not show up as anything in flight in the transcript.
        if (state.permissions.isNotEmpty() || state.pendingQuestions.isNotEmpty()) return false
        // A tool still in flight, or a retry the runtime announced, is the run working. The
        // transcript says so whatever the timestamps do.
        return !signals.hasRunningTool && state.retry == null
    }

    private fun shouldSummarizeBeforePrompt(): Boolean {
        val policy = compactionPolicy()
        return policy.mode == CompactionMode.AUTOMATIC && isContextNearlyFull(policy)
    }

    private fun shouldAskToCompact(): Boolean {
        val policy = compactionPolicy()
        return policy.mode == CompactionMode.ASK && isContextNearlyFull(policy)
    }

    private fun isContextNearlyFull(policy: CompactionPolicy): Boolean {
        // The window the runtime reports is the one the session runs in, which need not be the
        // selected model's (#819).
        val state = _uiState.value
        val limit = state.contextWindowSize.takeIf { it > 0L } ?: contextLimit
        val outputLimit = catalogueModel(state.selectedProviderId, state.selectedModelId)?.limit?.output ?: 0L
        return policy.isNearlyFull(state.contextTokensUsed, limit, outputLimit)
    }

    /** Sends the prompt [CompactionQuestion] held back, compacting first when [compact] is true. */
    fun answerCompactionQuestion(compact: Boolean) {
        val question = takeCompactionQuestion() ?: return
        sendMessage(question.text, fromQueue = false, overrideBehavior = question.behavior, compactFirst = compact)
    }

    /**
     * Drops the question when the screen is about to show something else, keeping the held text as
     * the draft of the chat it was typed in: the composer was already cleared by the send.
     */
    private fun withdrawCompactionQuestion() {
        val state = _uiState.value
        val question = state.compactionQuestion ?: return
        state.sessionId?.let { saveDraft(it, question.text) }
        // Attachments stay in the composer, as they do on any chat switch. editDraft covers
        // reopening the same chat, where the stored draft is not read again.
        _uiState.update { it.copy(compactionQuestion = null, editDraft = question.text) }
    }

    /** Puts the held prompt back in the composer, unsent. Attachments never left it. */
    fun dismissCompactionQuestion() {
        val question = takeCompactionQuestion() ?: return
        _uiState.update { it.copy(editDraft = question.text) }
        drainQueue()
    }

    private fun takeCompactionQuestion(): CompactionQuestion? {
        val state = _uiState.value
        val question = state.compactionQuestion ?: return null
        _uiState.update { it.copy(compactionQuestion = null) }
        return question.takeIf { it.chatGeneration == state.chatGeneration }
    }

    /**
     * The in-memory previews of the attachments about to be sent, keyed by filename, so a reload
     * driven by the transcript can put them back on the bubbles the runtime has not echoed yet.
     *
     * Only images carry a preview, and [previews] holds them in the order the images were attached,
     * so the pairing is positional over the image attachments alone.
     */
    private fun previewsByFilename(
        attachments: List<PromptAttachment>,
        previews: List<Bitmap>,
    ): Map<String, Bitmap> =
        attachments
            .filter { it.mime.startsWith("image/") }
            .mapIndexedNotNull { index, attachment ->
                previews.getOrNull(index)?.let { attachment.filename to it }
            }.toMap()

    private fun removeAnsweredPermission(permissionId: String) {
        if (_uiState.value.permissions.none { it.id == permissionId }) return
        recordProgress()
        _uiState.update { state ->
            state.copy(permissions = state.permissions.filterNot { it.id == permissionId })
        }
    }

    fun respondToPermission(
        permissionId: String,
        response: PermissionResponse,
        remember: Boolean,
    ) {
        val currentBackend = backend ?: return
        val permission = _uiState.value.permissions.firstOrNull { it.id == permissionId } ?: return
        viewModelScope.launch {
            runCatching {
                currentBackend.respondToPermission(
                    permission.sessionId,
                    permission.id,
                    response,
                    remember,
                )
            }.onSuccess { accepted ->
                if (accepted) {
                    removeAnsweredPermission(permissionId)
                    onPermissionResolved(permissionId)
                } else {
                    _uiState.update { it.copy(error = "OpenCode could not apply that permission response") }
                }
            }.onFailure { error ->
                _uiState.update { it.copy(error = error.safeMessage("OpenCode operation failed")) }
            }
        }
    }

    fun selectQuestionAnswer(
        questionId: String,
        questionIndex: Int,
        answer: String,
    ) {
        _uiState.update { state ->
            state.copy(
                pendingQuestions =
                    state.pendingQuestions.map { pending ->
                        if (pending.request.id != questionId) return@map pending
                        val prompt = pending.request.questions.getOrNull(questionIndex) ?: return@map pending
                        val updatedAnswers = pending.selectedAnswers.toMutableList()
                        updatedAnswers[questionIndex] =
                            updateQuestionAnswerSelection(
                                prompt = prompt,
                                current = pending.selectedAnswers.getOrElse(questionIndex) { emptyList() },
                                answer = answer,
                                multiple = prompt.multiple,
                            )
                        pending.copy(selectedAnswers = updatedAnswers, error = null)
                    },
            )
        }
    }

    fun submitQuestion(questionId: String) {
        sendQuestionResponse(questionId, McpDecision.ACCEPT)
    }

    private fun PendingQuestionUi.answersForSubmission(): List<List<String>> {
        if (request.elicitation != null) return selectedAnswers
        return request.questions.mapIndexed { index, prompt ->
            sanitizeQuestionAnswer(prompt, selectedAnswers.getOrElse(index) { emptyList() }, prompt.multiple)
        }
    }

    private fun updateQuestion(
        id: String,
        transform: (PendingQuestionUi) -> PendingQuestionUi,
    ) {
        _uiState.update { state ->
            state.copy(pendingQuestions = state.pendingQuestions.map { if (it.request.id == id) transform(it) else it })
        }
    }

    private fun sendQuestionResponse(
        questionId: String,
        decision: McpDecision,
    ) {
        val currentBackend = backend ?: return
        val pendingQuestion = _uiState.value.pendingQuestions.firstOrNull { it.request.id == questionId } ?: return
        if (pendingQuestion.isSubmitting) return
        val form = pendingQuestion.request.elicitation
        val answers = pendingQuestion.answersForSubmission()
        if (form == null && answers.any { it.isEmpty() }) {
            updateQuestion(questionId) { it.copy(error = "Answer required") }
            return
        }

        updateQuestion(questionId) { it.copy(isSubmitting = true, error = null) }

        viewModelScope.launch {
            runCatching {
                if (form != null) {
                    currentBackend.respondToElicitation(questionId, decision, answers)
                } else {
                    currentBackend.answerQuestion(
                        requestId = questionId,
                        answers = answers,
                        directory = pendingQuestion.workspaceDirectory(),
                    )
                }
            }.onSuccess { accepted ->
                if (accepted) {
                    if (_uiState.value.pendingQuestions.any { it.request.id == questionId }) recordProgress()
                    onQuestionResolved(questionId)
                }
                _uiState.update { state ->
                    if (accepted) {
                        state.copy(
                            pendingQuestions = state.pendingQuestions.filterNot { it.request.id == questionId },
                        )
                    } else {
                        state.copy(
                            pendingQuestions =
                                state.pendingQuestions.map { pending ->
                                    if (pending.request.id == questionId) {
                                        pending.copy(isSubmitting = false, error = "OpenCode question failed")
                                    } else {
                                        pending
                                    }
                                },
                        )
                    }
                }
            }.onFailure { error ->
                _uiState.update { state ->
                    state.copy(
                        pendingQuestions =
                            state.pendingQuestions.map { pending ->
                                if (pending.request.id == questionId) {
                                    pending.copy(isSubmitting = false, error = error.safeMessage("OpenCode operation failed"))
                                } else {
                                    pending
                                }
                            },
                    )
                }
            }
        }
    }

    /**
     * The directory the question routes have to be scoped to. What the event stream reported is
     * authoritative; the open session's own directory is the next best source; the selected
     * workspace is the last fallback for the older per-instance `/event` stream, whose frames
     * carry no directory.
     */
    private fun PendingQuestionUi.workspaceDirectory(): String? =
        request.directory
            ?: _uiState.value.sessionDirectory
            ?: _uiState.value.selectedWorkspacePath

    /**
     * Recovers questions that are already waiting for an answer. A question reaches the chat as an
     * event and nowhere else, so one asked while this client was not listening — in another chat,
     * before the app opened the session, or across a dropped event stream — would otherwise leave
     * the turn blocked with nothing on screen to unblock it.
     *
     * The question routes are scoped to the instance that owns the session, so the directory is
     * resolved from the session itself: the workspace the composer happens to have selected often
     * belongs to another project entirely, and querying with it finds nothing.
     */
    private fun refreshPendingQuestions(sessionId: String) {
        val currentBackend = backend ?: return
        viewModelScope.launch {
            val sessionDirectory =
                runCatching { currentBackend.session(sessionId).directory }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
            if (sessionDirectory != null && _uiState.value.sessionId == sessionId) {
                _uiState.update { it.copy(sessionDirectory = sessionDirectory) }
            }
            val directory = sessionDirectory ?: _uiState.value.sessionDirectory ?: _uiState.value.selectedWorkspacePath
            var fetched: List<QuestionRequest>? = null
            for (attempt in 0 until PENDING_QUESTION_REFRESH_ATTEMPTS) {
                if (_uiState.value.sessionId != sessionId) return@launch
                fetched = runCatching { currentBackend.pendingQuestions(directory) }.getOrNull()
                if (fetched != null) break
                if (attempt < PENDING_QUESTION_REFRESH_ATTEMPTS - 1) delay(PENDING_QUESTION_REFRESH_RETRY_DELAY_MS)
            }
            val pending = (fetched ?: return@launch).filter { it.sessionId == sessionId }
            if (pending.isEmpty()) return@launch
            _uiState.update { state ->
                if (state.sessionId != sessionId) return@update state
                val known = state.pendingQuestions.map { it.request.id }.toSet()
                state.copy(
                    pendingQuestions =
                        state.pendingQuestions +
                            pending
                                .filterNot { it.id in known || it.id in dismissedQuestionIds }
                                .map(PendingQuestionUi::from),
                )
            }
        }
    }

    /**
     * Hides the question card and leaves the turn alone, so the user can ignore the question and
     * just keep typing. The request stays open on the OpenCode side; this only affects what the
     * chat shows.
     */
    fun dismissQuestion(questionId: String) {
        if (_uiState.value.pendingQuestions.any { it.request.id == questionId && it.request.elicitation != null }) {
            sendQuestionResponse(questionId, McpDecision.CANCEL)
            return
        }
        dismissedQuestionIds += questionId
        _uiState.update { state ->
            state.copy(
                pendingQuestions = state.pendingQuestions.filterNot { it.request.id == questionId },
            )
        }
    }

    /**
     * Closes the sticky todo bar for one `todowrite` update. Nothing server-side tracks this — the
     * agent has no "todo list closed" event, and deleting its scratch file on disk never reaches the
     * app either — so this is purely a local "stop showing me this" the user can always reach, even
     * when the agent never reports the list as finished.
     */
    fun dismissTodoBar(entryId: String) {
        _uiState.update { it.copy(dismissedTodoBarId = entryId) }
    }

    /**
     * Declines the question. OpenCode fails the waiting tool call with "the user dismissed this
     * question", which the agent can react to — unlike [dismissQuestion], which only clears the
     * card and leaves the request open.
     */
    fun cancelQuestion(questionId: String) {
        if (_uiState.value.pendingQuestions.any { it.request.id == questionId && it.request.elicitation != null }) {
            sendQuestionResponse(questionId, McpDecision.DECLINE)
            return
        }
        val pendingQuestion = _uiState.value.pendingQuestions.firstOrNull { it.request.id == questionId } ?: return
        _uiState.update { state ->
            state.copy(
                pendingQuestions = state.pendingQuestions.filterNot { it.request.id == questionId },
            )
        }
        val currentBackend = backend ?: return
        viewModelScope.launch {
            runCatching {
                currentBackend.rejectQuestion(
                    requestId = questionId,
                    directory = pendingQuestion.workspaceDirectory(),
                )
            }.onSuccess { rejected ->
                if (rejected) onQuestionResolved(questionId)
            }.onFailure { error ->
                _uiState.update { it.copy(error = error.safeMessage()) }
            }
        }
    }

    fun abort() {
        // Stop also stands for a backup send that is still waiting to go (#1081).
        val cancelledBackupRetry = pendingBackupRetry != null
        dropPendingBackupRetry()
        backupModelTurn = null
        if (cancelledBackupRetry) {
            _uiState.update { it.copy(backupModelSwitch = null) }
        }
        val state = _uiState.value
        if (state.sessionId == null) {
            pendingSteers.filter { it.sessionId == null && it.generation == state.chatGeneration }.forEach(::expireSteer)
            return
        }
        val currentBackend = backend ?: return
        val sessionId = _uiState.value.sessionId ?: return
        cancelSteers(sessionId)
        if (sessionId in compactingBeforePrompt) stoppedWhileCompacting += sessionId
        // Stopping by hand ends the turn outright, so the idle it produces is the one the chat is
        // waiting for rather than a leftover to skip past.
        closeInterruptWindow(sessionId)
        viewModelScope.launch {
            onSessionAborted(sessionId)
            runCatching { currentBackend.abortSession(sessionId) }
                .onSuccess {
                    // Claude Code ends together with everything it was running, and nothing reports that any more.
                    val endsItsTools = (currentBackend as? RuntimeTarget)?.agent == LocalAgent.CLAUDE_CODE
                    _uiState.update { state ->
                        if (state.sessionId != sessionId) return@update state
                        val messages =
                            if (endsItsTools) {
                                state.messages.map { it.copy(parts = it.parts.map(ChatPart::stopped), isStreaming = false) }
                            } else {
                                state.messages
                            }
                        state.copy(isRunning = false, isThinking = false, messages = messages)
                    }
                }
                .onFailure { error ->
                    _uiState.update { it.copy(error = error.safeMessage("OpenCode operation failed")) }
                }
        }
    }

    /**
     * Ends the turn in flight before the prompt that replaces it is sent.
     *
     * Sending alone is not enough on a runtime that drops a prompt arriving mid-turn (see
     * [com.yugahashimoto.andcode.runtime.RuntimeCapabilities.abortsBeforeInterrupt]): OpenCode
     * stores the message, hands it to a session runner that is already running, and never starts a
     * run for it. That is the "sent a message and nothing came back" case, and it is why stopping
     * the wedged turn by hand and then sending again worked. Aborting here does that stop
     * automatically.
     */
    private suspend fun interruptRunningTurn(
        currentBackend: OpenCodeBackend,
        sessionId: String,
    ) {
        cancelSteers(sessionId)
        // Reported whether or not this runtime is aborted below: a runtime that instead queues the
        // prompt on the turn in flight still ends that turn with an idle of its own (Claude Code
        // emits one per `result`), and announcing it as a completed run would be announcing the turn
        // the user just replaced.
        onSessionAborted(sessionId)
        if ((currentBackend as? RuntimeTarget)?.capabilities?.abortsBeforeInterrupt != true) return
        val aborted = runCatching { currentBackend.abortSession(sessionId) }.getOrDefault(false)
        // A backend that had nothing to cancel reports no run aborted and emits no idle for one, so
        // opening the window then would only cost the replacement turn its own end-of-turn idle.
        if (!aborted) return
        pendingInterrupts += sessionId
        // Settling the cancelled run's bubble is normally the idle's job, and that idle is about to
        // be skipped, so it is done here instead rather than leaving it spinning over work that has
        // already stopped.
        if (_uiState.value.sessionId != sessionId) return
        _uiState.update { state ->
            state.copy(
                messages = state.messages.map { if (it.isStreaming) it.copy(isStreaming = false) else it },
            )
        }
    }

    /**
     * Stops treating [sessionId]'s idles as leftovers of an interrupted run, so a turn that ends
     * without the replacement run ever reporting busy cannot leave idles ignored for good.
     */
    private fun closeInterruptWindow(sessionId: String) {
        pendingInterrupts -= sessionId
    }

    /**
     * Notes that the running turn produced something, which resets the stall clock and takes down
     * a warning the chat may already be showing.
     */
    private fun recordProgress() {
        lastProgressAt = now()
        if (_uiState.value.stall != null) _uiState.update { it.copy(stall = null) }
    }

    /** Read the display clock on the main thread without probing the runtime or recording progress. */
    internal fun quietDurationMs(sessionId: String?): Long? {
        val state = _uiState.value
        if (sessionId == null || sessionId != state.sessionId || !state.isRunning) return null
        if (state.permissions.isNotEmpty() || state.pendingQuestions.isNotEmpty()) return null
        if (dismissedQuestionIds.isNotEmpty()) return null
        return (now() - lastProgressAt).coerceAtLeast(0L)
    }

    /**
     * Asks the runtime what became of a turn that has produced nothing for [STALL_THRESHOLD_MS].
     *
     * A run that dies in the background looks exactly like one that is thinking hard — same
     * spinner, same stop button, no message either way — and that is the whole problem this
     * answers. The verdict either settles the turn (it finished unheard, or it failed) or is
     * published as [ChatUiState.stall] for the chat to show, along with what the runtime blames
     * it on.
     */
    fun checkForStall() {
        val currentBackend = backend ?: return
        val state = _uiState.value
        val sessionId = state.sessionId ?: return
        if (!state.isRunning || stallCheckRunning) return
        val silentFor = now() - lastProgressAt
        if (silentFor < STALL_THRESHOLD_MS) return
        stallCheckRunning = true
        lastStallProbeAt = now()
        viewModelScope.launch {
            try {
                diagnoseSilentRun(currentBackend, sessionId, silentFor)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                // Nothing here is worth crashing the app over: this coroutine has no handler above
                // it, and a feature whose whole job is to report that something went wrong is the
                // last thing that should take the chat down when it does. Any verdict already on
                // screen is left alone — it is still the best answer anyone has — and the next tick
                // tries again.
            } finally {
                stallCheckRunning = false
            }
        }
    }

    private suspend fun diagnoseSilentRun(
        currentBackend: OpenCodeBackend,
        sessionId: String,
        silentFor: Long,
    ) {
        val health = runCatching { currentBackend.health() }
        val transcript = runCatching { currentBackend.listMessages(sessionId) }
        // Probing is not instant. Anything it learned about a turn that has ended in the meantime,
        // about a chat the user has since left, or about a run that came back to life while the
        // probe was in flight, is no longer this chat's business.
        val state = _uiState.value
        if (state.sessionId != sessionId || !state.isRunning) return
        if (now() - lastProgressAt < STALL_THRESHOLD_MS) return
        val diagnosis =
            diagnoseStall(
                StallEvidence(
                    silentForMillis = silentFor,
                    runtimeReachable = health.getOrNull()?.healthy == true,
                    runtimeError = health.exceptionOrNull()?.safeMessage(),
                    streamConnected = streamError == null,
                    streamError = streamError,
                    awaitingPermission = state.permissions.isNotEmpty(),
                    awaitingQuestion = state.pendingQuestions.isNotEmpty(),
                    retry = state.retry,
                    transcript = transcript.map(::inspectRun).getOrDefault(RunSignals()),
                ),
            )
        when (diagnosis.reason) {
            // The turn is over and the app simply never heard about it; settle it the way the idle
            // that went missing would have.
            StallReason.COMPLETION_MISSED -> handleSessionIdle(sessionId)
            StallReason.PROVIDER_ERROR -> {
                _uiState.update {
                    it.copy(isRunning = false, isThinking = false, stall = null, error = diagnosis.detail)
                }
                refreshMessages(sessionId)
            }
            else -> {
                val previous = _uiState.value.stall?.reason
                _uiState.update { it.copy(stall = diagnosis) }
                // A question the app never received blocks the turn for good. Fetching the open
                // ones puts the card back, so answering it can get the run moving again. Only worth
                // doing when the verdict is new: re-probing an unchanged one just costs requests.
                if (diagnosis.reason == StallReason.NO_OUTPUT && previous != StallReason.NO_OUTPUT) {
                    refreshPendingQuestions(sessionId)
                }
            }
        }
    }

    private fun handleEvent(event: OpenCodeEvent) {
        recordEventProgress(event)
        when (event) {
            OpenCodeEvent.ServerConnected -> handleServerConnected()
            is OpenCodeEvent.MessageUpdated -> handleMessageUpdated(event)
            is OpenCodeEvent.MessagePartUpdated -> handleMessagePartUpdated(event)
            is OpenCodeEvent.MessagePartDelta -> handleMessagePartDelta(event)
            is OpenCodeEvent.PermissionAsked -> handlePermissionAsked(event)
            is OpenCodeEvent.QuestionAsked -> handleQuestionAsked(event)
            is OpenCodeEvent.QuestionReplied -> handleQuestionReplied(event)
            is OpenCodeEvent.PermissionReplied -> handlePermissionReplied(event)
            is OpenCodeEvent.SessionStatusChanged -> handleSessionStatus(event)
            is OpenCodeEvent.SessionIdle -> handleIdleEvent(event)
            is OpenCodeEvent.SessionError -> handleSessionError(event)
            is OpenCodeEvent.SessionUpdated -> handleSessionUpdated(event)
            // A new sub-chat is listed under its chat in the drawer (#604), which reads the catalog.
            is OpenCodeEvent.SessionCreated ->
                if (rememberSessionParent(event.session.id, event.session.parentId)) onSessionCreated()
            is OpenCodeEvent.Unknown -> Unit
        }
    }

    private fun recordEventProgress(event: OpenCodeEvent) {
        val activeSession = _uiState.value.sessionId ?: return
        if (!event.provesRunProgress()) return
        val eventSessionId = event.sessionIdOrNull() ?: return
        if (eventSessionId == activeSession || isDescendantOf(eventSessionId, activeSession)) {
            recordProgress()
        }
    }

    /** Returns true when [childId]'s parent was not known before. */
    private fun rememberSessionParent(
        childId: String,
        parentId: String?,
    ): Boolean {
        val child = childId.trim()
        val parent = parentId?.trim().orEmpty()
        if (child.isEmpty() || parent.isEmpty() || child == parent) return false
        return sessionParents.put(child, parent) != parent
    }

    private fun isDescendantOf(
        sessionId: String,
        ancestorId: String,
    ): Boolean {
        val visited = mutableSetOf<String>()
        var current = sessionParents[sessionId]
        while (current != null && visited.add(current)) {
            if (current == ancestorId) return true
            current = sessionParents[current]
        }
        return false
    }

    private fun handleServerConnected() {
        _uiState.update { state ->
            // Reconnecting resolves connection errors, not session-scoped failures such as
            // a local server restart interrupting an in-flight turn.
            val keepError = state.error != null && state.error == stickySessionError
            state.copy(isConnected = true, error = if (keepError) state.error else null)
        }
        val session = _uiState.value.sessionId
        val currentBackend = backend
        if (session != null && currentBackend != null && inlineSubagentCallId == null) {
            viewModelScope.launch {
                runCatching { currentBackend.listMessages(session) }
                    .onSuccess { messages -> applyReconnectMessages(session, messages) }
            }
            refreshPendingQuestions(session)
        }
        drainOfflineQueue()
    }

    private fun handleMessageUpdated(event: OpenCodeEvent.MessageUpdated) {
        if (event.info.sessionId != _uiState.value.sessionId) return
        messageRoles[event.info.id] = event.info.role
    }

    private fun handlePermissionAsked(event: OpenCodeEvent.PermissionAsked) {
        if (shouldAutoAccept()) {
            val request = event.request
            val autoBackend = backend ?: return
            viewModelScope.launch {
                runCatching {
                    autoBackend.respondToPermission(
                        request.sessionId,
                        request.id,
                        PermissionResponse.ONCE,
                        false,
                    )
                }.onSuccess { accepted ->
                    if (accepted) onPermissionResolved(request.id)
                }
            }
            return
        }
        if (event.request.sessionId != _uiState.value.sessionId) return
        _uiState.update { state ->
            state.copy(
                permissions = state.permissions.filterNot { it.id == event.request.id } + event.request,
                isThinking = false,
            )
        }
    }

    private fun handleQuestionAsked(event: OpenCodeEvent.QuestionAsked) {
        if (event.request.sessionId != _uiState.value.sessionId) return
        if (event.request.id in dismissedQuestionIds) return
        _uiState.update { state ->
            state.copy(
                pendingQuestions =
                    state.pendingQuestions
                        .filterNot { it.request.id == event.request.id } + PendingQuestionUi.from(event.request),
                isThinking = false,
            )
        }
    }

    private fun handleQuestionReplied(event: OpenCodeEvent.QuestionReplied) {
        // Answered or cancelled elsewhere — another device, the TUI, or a turn stop. Drop the stale card.
        if (event.sessionId != _uiState.value.sessionId) return
        dismissedQuestionIds.remove(event.requestId)
        onQuestionResolved(event.requestId)
        _uiState.update { state ->
            state.copy(
                pendingQuestions = state.pendingQuestions.filterNot { it.request.id == event.requestId },
            )
        }
    }

    private fun handlePermissionReplied(event: OpenCodeEvent.PermissionReplied) {
        // Answered elsewhere — another device, or the TUI. Drop the stale card.
        if (event.sessionId != _uiState.value.sessionId) return
        _uiState.update { state ->
            state.copy(permissions = state.permissions.filterNot { it.id == event.requestId })
        }
    }

    private fun handleIdleEvent(event: OpenCodeEvent.SessionIdle) {
        if (event.sessionId !in pendingInterrupts) {
            runningChats.remove(event.sessionId)
            expireWaitingSteers(event.sessionId)
        }
        if (event.sessionId != _uiState.value.sessionId) return
        val activeInlineCallId = inlineSubagentCallId
        if (activeInlineCallId != null) {
            parentIdledWhileInline = true
            _uiState.update { it.copy(isRunning = false, isThinking = false) }
            return
        }
        handleSessionIdle(event.sessionId)
    }

    private fun handleSessionUpdated(event: OpenCodeEvent.SessionUpdated) {
        rememberSessionParent(event.session.id, event.session.parentId)
        if (event.session.id == _uiState.value.sessionId &&
            event.session.title.isNotBlank() &&
            event.session.title != _uiState.value.sessionTitle
        ) {
            _uiState.update { it.copy(sessionTitle = event.session.title) }
            onSessionCreated()
        }
    }

    private fun handleMessagePartUpdated(event: OpenCodeEvent.MessagePartUpdated) {
        val activeSession = _uiState.value.sessionId
        val part = event.part
        if (part.sessionId != activeSession) return
        val messageId = part.messageId ?: part.id ?: return
        // The server echoes the user's own prompt back as parts too; rendering those
        // would duplicate the bubble the composer already added.
        if (messageRoles[messageId] == "user") return
        val partId = part.id ?: messageId
        val chatPart = part.toChatPart(messageId) ?: return
        if (chatPart.isReplyProgress()) markBackupModelTurnProgressed()
        if (activeSession != null) {
            (chatPart as? ChatPart.Tool)?.subagent?.targetThreadId?.let { childId ->
                rememberSessionParent(childId, activeSession)
            }
        }
        val activeInlineCallId = inlineSubagentCallId
        when {
            activeInlineCallId != null -> if (partId == activeInlineCallId) updateInlineRun(chatPart)
            event.settled -> updateSettledPart(messageId, partId, chatPart)
            else -> mergeStreamPart(messageId, partId, chatPart)
        }
    }

    private fun updateInlineRun(chatPart: ChatPart) {
        val run = (chatPart as? ChatPart.Tool)?.subagent as? SubagentMeta.ClaudeRun ?: return
        _uiState.update {
            it.copy(
                messages = run.toChatMessages(),
                isRunning = run.state == SubagentState.STARTED,
                isThinking = false,
            )
        }
    }

    private fun mergeStreamPart(
        messageId: String,
        partId: String,
        chatPart: ChatPart,
    ) {
        if (messageId !in streamedParts && (chatPart as? ChatPart.Tool)?.subagent != null &&
            updateSettledPart(messageId, partId, chatPart)
        ) {
            return
        }
        val messageParts = streamPartsFor(messageId)
        // Deltas can arrive before the part event that introduces them (see issue #26924):
        // they are accumulated under the same part id, and the late snapshot must not wipe
        // them out with its own (often empty) initial text.
        // A subagent can report progress while the main agent writes; that is not the turn's latest step.
        val isSubagentProgress = partId in messageParts && (chatPart as? ChatPart.Tool)?.subagent != null
        val previous = messageParts[partId]
        val merged = mergePartSnapshot(previous, chatPart)
        recordSnapshotGrowth(previous, merged)
        messageParts[partId] = merged
        updateStreamingMessage(messageId, partId.takeUnless { isSubagentProgress }, messageParts.values.toList())
    }

    /**
     * Feeds the speed readout from runtimes that stream whole snapshots instead of deltas, as ACP
     * does for OpenCode (#945). Only text that extends what was there counts, so a runtime that
     * sends deltas and then a matching snapshot is not counted twice.
     */
    private fun recordSnapshotGrowth(
        previous: ChatPart?,
        merged: ChatPart,
    ) {
        snapshotGrowth(previous, merged)?.let(connectionMonitor::recordStreamText)
    }

    private fun mergePartSnapshot(
        existing: ChatPart?,
        snapshot: ChatPart,
    ): ChatPart {
        val accumulated =
            when (existing) {
                is ChatPart.Text -> existing.text
                is ChatPart.Reasoning -> existing.text
                else -> return snapshot
            }
        if (accumulated.isBlank()) return snapshot
        // A delta without a part type starts as Text. The snapshot may identify it as reasoning.
        return when {
            snapshot is ChatPart.Text && snapshot.text.isBlank() -> existing
            snapshot is ChatPart.Reasoning && snapshot.text.isBlank() ->
                if (existing is ChatPart.Reasoning) existing else snapshot.copy(text = accumulated)
            else -> snapshot
        }
    }

    private fun handleMessagePartDelta(event: OpenCodeEvent.MessagePartDelta) {
        val activeSession = _uiState.value.sessionId
        if (inlineSubagentCallId != null) return
        // OpenCode streams both text and reasoning deltas with field="text"; the Claude
        // bridge uses field="reasoning" for thinking deltas. Anything else carries no
        // displayable text.
        if (event.sessionId != activeSession || (event.field != "text" && event.field != "reasoning")) return
        if (event.delta.isNotBlank()) markBackupModelTurnProgressed()
        connectionMonitor.recordStreamText(event.delta)
        val messageParts = streamPartsFor(event.messageId)
        val updatedPart =
            when (val existing = messageParts[event.partId]) {
                is ChatPart.Text -> existing.copy(text = event.textAfter(existing.text))
                is ChatPart.Reasoning -> existing.copy(text = existing.text + event.delta)
                // A delta can outrun the part event that introduces it; start the part here
                // rather than dropping the text on the floor.
                null ->
                    if (event.field == "reasoning") {
                        ChatPart.Reasoning(event.partId, event.delta)
                    } else {
                        ChatPart.Text(event.partId, event.textAfter(""))
                    }
                else -> return
            }
        messageParts[event.partId] = updatedPart
        updateStreamingMessage(event.messageId, event.partId, messageParts.values.toList())
    }

    private fun handleSessionError(event: OpenCodeEvent.SessionError) {
        val activeSession = _uiState.value.sessionId
        // A background abort may be the only end signal. A foreground interrupt, however,
        // can be the acknowledgement of a turn we have already replaced.
        if (!event.isAbort || event.sessionId != activeSession) event.sessionId?.let(runningChats::remove)
        if (event.sessionId != null && event.sessionId != activeSession) return
        // Stopping a run on purpose - the stop button, or a replacement prompt sent
        // mid-turn - makes the runtime emit this same event carrying an abort error.
        // That is a decision, not a failure: painting it red left the card up forever,
        // outliving every later turn, and nothing the turn did next ever cleared it.
        // The abort paths settle their own state; there is nothing to report here.
        if (event.isAbort) return
        event.sessionId?.let(::closeInterruptWindow)
        val message = event.message ?: "OpenCode session failed"
        if (retryWithBackupModel(event.sessionId, classifyChatError(message), afterIdle = true)) return
        backupModelTurn = null
        // Errors the chat recovers from on its own must not outlive the reconnect.
        val transient = isSafeToAutoResume(message)
        stickySessionError = if (transient) null else message
        val restarted = event.name == RuntimeActivityRepository.RUNTIME_RESTARTED_ERROR_NAME
        if (!transient && !restarted) handOverFailure(activeSession, message)
        _uiState.update {
            it.copy(
                isRunning = false,
                isThinking = false,
                error = message,
            )
        }
        if (restarted && activeSession != null && event.sessionId == activeSession) {
            _uiState.value.pendingQuestions.forEach { onQuestionResolved(it.request.id) }
            _uiState.update { it.copy(pendingQuestions = emptyList(), permissions = emptyList()) }
            refreshMessages(activeSession, settleStreamingMessages(), afterRestart = true)
            return
        }
        // A provider-fetch failure that arrives as session.error (e.g. issue #306:
        // "Cannot connect to API: Unable to connect...") left a static red card with
        // no recovery: only reinstall cleared it. Route transient ones - dropped
        // connections, but also provider overloads and gateway failures that the
        // repository resumes - through the same reconnect loop as send failures so the
        // chat clears its card instead of dying.
        if (transient) {
            scheduleTransientRecovery()
        }
    }

    private fun handleSessionIdle(sessionId: String) {
        val turnSessionId = backupModelTurn?.sessionId ?: _uiState.value.sessionId
        // The failed turn has ended: its backup send can go now, and this idle is not the new turn's.
        if (pendingBackupRetry != null && sessionId == turnSessionId) {
            // Some runtimes end a turn with more than one idle signal. The send waits until they
            // have all arrived, so a second one is not taken for the end of the backup reply.
            scheduleBackupRetry(BACKUP_RETRY_SETTLE_MS)
            return
        }
        val turnMatches = backupModelTurn != null && sessionId == turnSessionId
        if (turnMatches && sessionId !in pendingInterrupts && sessionId !in compactingBeforePrompt) {
            backupModelTurn = null
        }
        // An idle answering an interrupt belongs to the run that was just cancelled, not to the
        // prompt sent in its place; acting on it would park the composer on the send button and
        // drain another queued prompt over a turn that is only starting.
        if (sessionId in pendingInterrupts) return
        // A compaction before a prompt ends with an idle of its own, but the send is not over: the
        // prompt goes out next. Staying "running" keeps Stop on screen and the queue held (#819).
        if (sessionId in compactingBeforePrompt) {
            refreshContextUsage(sessionId)
            return
        }
        // Only a turn this chat watched has an answer to hand over; an idle for a chat that was not
        // running (a reconnect, a reopened chat) must not bring back an old one.
        val watchedTurn = _uiState.value.isRunning && _uiState.value.sessionId == sessionId
        val handOver = { messages: List<ChatMessage> -> handOverAnswer(sessionId, messages) }.takeIf { watchedTurn }
        val retainedIds = settleStreamingMessages()
        refreshContextUsage(sessionId)
        refreshMessages(sessionId, retainedIds, onReloaded = handOver)
        // The title is generated while the turn runs, after the read right after sending, and some
        // runtimes never announce it (on-device OpenCode, #757); read it again now the turn is over.
        backend?.let { currentBackend -> viewModelScope.launch { refreshSentTitle(currentBackend, sessionId) } }
        onSessionCreated()
        drainQueue()
    }

    private fun settleStreamingMessages(): Set<String> {
        // Captured before the stream cache is cleared: a bubble this client streamed that the
        // transcript still does not carry (an interrupted turn some runtimes never persist) must
        // survive the reload below, not vanish with the cache.
        val retainedIds = streamedParts.keys.toSet()
        streamedParts.clear()
        _uiState.update { state ->
            state.copy(
                messages =
                    state.messages.map { message ->
                        if (message.isStreaming) message.copy(isStreaming = false) else message
                    },
                isRunning = false,
                isThinking = false,
            )
        }
        return retainedIds
    }

    /** Hands over the error a turn this chat watched ended on, unless the user is dictating. */
    private fun handOverFailure(
        sessionId: String?,
        message: String,
    ) {
        val state = _uiState.value
        val dictating = state.isListening || state.isSpeechProcessing
        if (sessionId == null || !state.isRunning || dictating) return
        progressSpoken.remove(sessionId)
        onTurnFailed(sessionId, spokenFailure(message))
    }

    private fun handOverAnswer(
        sessionId: String,
        messages: List<ChatMessage>,
    ) {
        val answer = lastAnswer(messages) ?: return
        if (answeredIds[sessionId] == answer.id) return
        // Read out while the user dictates, the answer would end up in the message box.
        val state = _uiState.value
        if (state.isListening || state.isSpeechProcessing) return
        answeredIds[sessionId] = answer.id
        progressSpoken.remove(sessionId)
        onTurnAnswered(sessionId, spokenAnswer(answer))
    }

    /**
     * Hands over the newest stretch of text the running turn has finished. Each stretch goes once,
     * also across leaving and reopening the chat. A chat first seen mid-run takes the stretches it
     * already has as heard, and an update that closes several at once (a reload) hands over only
     * the last of them.
     */
    private fun handOverProgress() {
        val state = _uiState.value
        val sessionId = state.sessionId ?: return
        if (!state.isRunning || !wantsTurnProgress()) return
        val finished = finishedStretches(state.messages)
        val spoken = progressSpoken.getOrPut(sessionId) { finished.mapTo(mutableSetOf()) { it.key } }
        val fresh = finished.filter { spoken.add(it.key) }
        // Read out while the user dictates, the text would end up in the message box.
        if (state.isListening || state.isSpeechProcessing) return
        fresh.lastOrNull()?.let { onTurnProgress(sessionId, it.text) }
    }

    private fun refreshMessages(
        sessionId: String,
        retainIds: Set<String> = emptySet(),
        afterRestart: Boolean = false,
        /** Gets the chat's messages once the reload has settled, or the ones on screen if it failed. */
        onReloaded: ((List<ChatMessage>) -> Unit)? = null,
    ) {
        val currentBackend = backend ?: return
        // Captured before the launch: the idle handler drains the queue right after calling this,
        // so reading it inside the coroutine would already see the queue emptied and drop the
        // just-queued bubble from the reload.
        val retainUserTexts = pendingQueuedTexts(sessionId)
        val retainUserIds = pendingUndeliveredIds(sessionId)
        viewModelScope.launch {
            // A normal ACP reload respawns the process and replays stale running tools under new ids.
            runCatching {
                if (afterRestart && currentBackend is RuntimeTarget) {
                    currentBackend.listMessagesForScan(sessionId).orEmpty()
                } else {
                    currentBackend.listMessages(sessionId)
                }
            }.onSuccess { messages ->
                val reloaded = messages.mapNotNull(::toUiMessage)
                val expectedSticky = stickySessionError
                var clearedSticky = false
                _uiState.update { state ->
                    clearedSticky = false
                    if (state.sessionId != sessionId) {
                        state
                    } else {
                        val uiMessages =
                            mergeSessionMessages(
                                reloaded,
                                state.messages,
                                retainIds = retainIds,
                                retainUserTexts = retainUserTexts,
                                retainUserIds = retainUserIds,
                                retainMissingAssistant = true,
                            )
                        // When the reloaded turn already carries the runtime-stopped card, drop the
                        // redundant top-level restart banner so the chat shows one notice per turn (#1036).
                        val dropRestartBanner =
                            afterRestart &&
                                state.error != null &&
                                state.error == expectedSticky &&
                                hasRuntimeStoppedCard(uiMessages)
                        clearedSticky = dropRestartBanner
                        val nextError = if (dropRestartBanner) null else state.error
                        if (uiMessages.isNotEmpty()) state.copy(messages = uiMessages, error = nextError) else state
                    }
                }
                if (clearedSticky && stickySessionError == expectedSticky) {
                    stickySessionError = null
                }
            }
            // A turn that started while the reload was out is not the one that finished: its
            // reply is still being written, and a later idle hands it over once it is complete.
            val state = _uiState.value
            if (onReloaded != null && state.sessionId == sessionId && !state.isRunning) onReloaded(state.messages)
        }
    }

    private fun hasRuntimeStoppedCard(messages: List<ChatMessage>): Boolean {
        val last = messages.lastOrNull() ?: return false
        return !last.isUser &&
            last.parts.any { part ->
                part is ChatPart.Error && classifyChatError(part.message) == ChatErrorKind.RUNTIME_STOPPED
            }
    }

    /**
     * Updates a tool or subagent card in place after its turn ends.
     *
     * A subagent can outlive the turn that launched it (Antigravity children keep running after
     * the parent's process exits), so its card keeps changing after SessionIdle cleared the stream
     * cache. Taking the streaming path then would rebuild the message from that empty cache:
     * the reply text and every other part would be replaced by the lone card, and the chat would
     * show the turn as running again. Returns false when this is not such an update.
     */
    private fun updateSettledPart(
        messageId: String,
        partId: String,
        chatPart: ChatPart,
    ): Boolean {
        var applied = false
        _uiState.update { state ->
            val index = state.messages.indexOfFirst { it.id == messageId }
            val message = state.messages.getOrNull(index)?.takeUnless { it.isStreaming } ?: return@update state
            val partIndex = message.parts.indexOfFirst { it.id == partId }
            val parts = message.parts.toMutableList().apply { if (partIndex >= 0) this[partIndex] = chatPart else add(chatPart) }
            applied = true
            state.copy(messages = state.messages.toMutableList().apply { this[index] = message.copy(parts = parts) })
        }
        return applied
    }

    // Opening a chat clears the live map. Seed from the restored bubble on the first
    // event, then update the same map for every following part of the turn.
    private fun streamPartsFor(messageId: String): LinkedHashMap<String, ChatPart> =
        streamedParts.getOrPut(messageId) {
            val restored =
                if (messageId.startsWith(CODEX_TURN_PREFIX) || messageId in liveReplyIds) {
                    _uiState.value.messages.lastOrNull { it.id == messageId && !it.isUser }
                } else {
                    null
                }
            restored?.parts.orEmpty().associateByTo(linkedMapOf()) { it.id }
        }

    // The first delta may beat the history read. Reconcile immediately so the earlier
    // text is visible even when no further event follows that delta.
    private fun restoreCodexStream(message: ChatMessage): ChatMessage {
        if (message.isUser || !(message.id.startsWith(CODEX_TURN_PREFIX) || message.id in liveReplyIds)) return message
        val live = streamedParts[message.id] ?: return message
        val merged = message.parts.associateByTo(linkedMapOf()) { it.id }
        for ((id, part) in live) {
            val saved = merged[id]
            merged[id] =
                when {
                    saved !is ChatPart.Text || part !is ChatPart.Text -> part
                    part.text.startsWith(saved.text) -> part
                    saved.text.startsWith(part.text) -> saved
                    else -> saved.copy(text = saved.text + part.text)
                }
        }
        streamedParts[message.id] = merged
        return message.copy(parts = merged.values.toList(), isStreaming = true)
    }

    private fun updateStreamingMessage(
        messageId: String,
        latestPartId: String?,
        parts: List<ChatPart>,
    ) {
        _uiState.update { state ->
            // Some remote runs first announce themselves with output, without a busy event.
            // The last user bubble still belongs to the previous turn in that case.
            val startedAt = if (state.isRunning) state.processingStartedAt else now()
            val index = state.messages.indexOfFirst { it.id == messageId }
            if (index >= 0) {
                val existing = state.messages[index]
                val updated =
                    state.messages.toMutableList().apply {
                        this[index] =
                            existing.copy(
                                parts = parts,
                                isStreaming = !existing.isUser,
                            )
                    }
                return@update state.copy(
                    messages = updated,
                    isRunning = true,
                    processingStartedAt = startedAt,
                    isThinking = false,
                    retry = null,
                    latestPartId = latestPartId ?: state.latestPartId,
                )
            }

            val incomingText = parts.filterIsInstance<ChatPart.Text>().joinToString("") { it.text }
            // An echo of the sender's prompt arrives with its workspace path notes still in it,
            // and the first prompt after an agent switch also carries the handoff context block;
            // the bubble on screen shows the sender's words only.
            val visibleIncomingText = stripWorkspaceAttachmentRefs(stripHandoffContext(incomingText)).first
            val userEchoIndex = state.messages.indexOfLast { it.isUser && it.text == visibleIncomingText }
            if (incomingText.isNotBlank() && userEchoIndex >= 0) {
                val updated =
                    state.messages.toMutableList().apply {
                        this[userEchoIndex] = this[userEchoIndex].copy(id = messageId)
                    }
                return@update state.copy(messages = updated)
            }

            state.copy(
                messages =
                    state.messages +
                        ChatMessage(
                            id = messageId,
                            isUser = false,
                            parts = parts,
                            isStreaming = true,
                        ),
                isRunning = true,
                processingStartedAt = startedAt,
                isThinking = false,
                retry = null,
                latestPartId = latestPartId ?: state.latestPartId,
            )
        }
        handOverProgress()
    }

    private fun toUiMessage(message: OpenCodeMessage): ChatMessage? {
        messageRoles[message.info.id] = message.info.role
        val isUser = message.info.role == "user"
        if (message.info.inFlight && !isUser) liveReplyIds += message.info.id
        // The transcript carries the workspace path notes the prompt went out with; they are for
        // the agent, so a reloaded bubble shows only the sender's words. A stripped note whose
        // file is not already in the transcript as a part may be the only trace of its attachment
        // (a workspace-only copy never reaches the transcript as a part), so it comes back as a
        // named chip below. Matching is by file name, so a runtime that renames the file part
        // can leave a duplicate chip next to the part it renamed.
        var referencedPaths = emptyList<String>()
        val mappedParts = message.parts.mapNotNull { it.toChatPart(message.info.id) }
        val parts =
            if (isUser) {
                mappedParts
                    .map { part ->
                        if (part !is ChatPart.Text) {
                            part
                        } else {
                            val (visible, paths) = stripWorkspaceAttachmentRefs(stripHandoffContext(part.text))
                            referencedPaths = referencedPaths + paths
                            part.copy(text = visible)
                        }
                    }.filterNot { it is ChatPart.Text && it.text.isBlank() }
            } else {
                mappedParts
            }.withMessageError(message.info.id, message.info.error)
        val fileAttachments =
            message.parts.mapNotNull { part ->
                if (part.type != "file") return@mapNotNull null
                PromptAttachment(
                    filename = part.filename ?: "attachment",
                    mime = part.mime ?: "application/octet-stream",
                    url = part.url ?: "",
                )
            }
        val representedFilenames =
            (
                fileAttachments.map { it.filename } +
                    mappedParts.filterIsInstance<ChatPart.Image>().mapNotNull { it.filename }
            ).toSet()
        val referencedChips =
            if (isUser) {
                referencedPaths
                    .map { path -> path.substringAfterLast('/').ifBlank { "attachment" } }
                    .filterNot { it in representedFilenames }
                    .map { filename ->
                        PromptAttachment(
                            filename = filename,
                            mime = "application/octet-stream",
                            url = "",
                        )
                    }
            } else {
                emptyList()
            }
        val attachments = fileAttachments + referencedChips
        if (parts.isEmpty() && attachments.isEmpty()) return null
        return ChatMessage(
            id = message.info.id,
            isUser = message.info.role == "user",
            parts = parts,
            attachments = attachments,
            timestamp = message.info.time.created,
            completedAt = message.info.time.completed,
            steered = isUser && message.info.id in runningChats[message.info.sessionId]?.steeredIds.orEmpty(),
            isStreaming = false,
        )
    }

    fun setTTS(textToSpeech: TextToSpeech) {
        tts = textToSpeech
    }

    fun startListening() {
        _uiState.update {
            it.copy(
                isListening = true,
                isSpeechProcessing = false,
                partialText = "",
                error = null,
            )
        }
    }

    fun updateSpeechPartial(text: String) {
        _uiState.update {
            it.copy(
                isListening = true,
                isSpeechProcessing = false,
                partialText = text,
            )
        }
    }

    fun showSpeechProcessing() {
        _uiState.update {
            it.copy(
                isListening = false,
                isSpeechProcessing = true,
                partialText = it.partialText,
            )
        }
    }

    fun reportSpeechError(message: String) {
        _uiState.update {
            it.copy(
                isListening = false,
                isSpeechProcessing = false,
                error = message,
            )
        }
    }

    fun stopListening() {
        _uiState.update {
            it.copy(
                isListening = false,
                isSpeechProcessing = false,
                partialText = it.partialText,
            )
        }
    }

    fun stopSpeaking() {
        tts?.stop()
        _uiState.update { it.copy(isSpeaking = false) }
    }

    fun copyMessageContent(messageId: String): String? {
        return _uiState.value.messages.firstOrNull { it.id == messageId }?.text
    }

    /**
     * Prompts waiting in [messageQueue] for [sessionId], by text. A transcript reload must keep
     * their optimistic bubbles on screen even though the runtime has not been given them yet, and
     * only for the chat they belong to: another chat's held prompt must not be drawn into this
     * transcript. Prompts still listed above the composer count too: the idle reload snapshots this
     * just before the drain draws the first of them, and must not erase that bubble. Matched
     * against what bubbles show: the preview text without the workspace path notes.
     */
    private fun pendingQueuedTexts(sessionId: String? = _uiState.value.sessionId): Set<String> =
        messageQueue.value.filter { it.sessionId == sessionId }.mapTo(mutableSetOf()) {
            stripWorkspaceAttachmentRefs(it.previewText).first
        }

    /**
     * Bubble ids of [sessionId]'s prompts that were sent but are not recorded yet
     * ([UndeliveredPrompt]), for a transcript reload to keep on screen.
     */
    private fun pendingUndeliveredIds(sessionId: String?): Set<String> = liveUndelivered(sessionId).mapTo(mutableSetOf()) { it.bubble.id }

    /**
     * Notes that the prompt drawn as [bubbleId] was handed to [sessionId], so the bubble outlives
     * the reloads that come before the runtime records it. See [UndeliveredPrompt].
     */
    private fun trackUndelivered(
        sessionId: String,
        bubbleId: String?,
    ) {
        val messages = _uiState.value.messages
        val bubble = messages.lastOrNull { it.id == bubbleId } ?: return
        // An image sent without text is held the same way, so only an empty bubble is skipped.
        if (bubble.text.isBlank() && bubble.attachments.isEmpty()) return
        undeliveredPrompts.update { list ->
            val others = list.filterNot { it.bubble.id == bubble.id }
            val onScreen = messages.mapTo(mutableSetOf()) { it.id }
            others +
                UndeliveredPrompt(
                    sessionId = sessionId,
                    bubble = bubble,
                    recordedAtSend = recordedUserCount(messages) - 1,
                    // Only those still drawn as this client's own bubble: one the runtime's copy has
                    // already replaced is counted in recordedAtSend and is not waited on.
                    waitingAhead = others.count { it.sessionId == sessionId && it.bubble.id in onScreen },
                )
        }
    }

    /** User messages in [messages] that are not this client's own bubbles for unrecorded prompts. */
    private fun recordedUserCount(messages: List<ChatMessage>): Int {
        val localIds =
            undeliveredPrompts.value.mapTo(mutableSetOf()) { it.bubble.id } +
                (messageQueue.value + offlineMessageQueue.value).mapNotNull { it.messageId }
        return messages.count { it.isUser && it.id !in localIds }
    }

    private fun forgetUndelivered(bubbleId: String) {
        undeliveredPrompts.update { list -> list.filterNot { it.bubble.id == bubbleId } }
    }

    /**
     * [sessionId]'s prompts that are still waiting to be recorded. Checked against the chat on
     * screen, so reading it also drops the ones that are done: a bubble the last reload replaced
     * with the runtime's own copy (or removed), and a prompt the runtime has recorded under other
     * wording (see [UndeliveredPrompt.waitingAhead]).
     */
    private fun liveUndelivered(sessionId: String?): List<UndeliveredPrompt> {
        if (sessionId == null) return emptyList()
        if (sessionId == _uiState.value.sessionId) {
            val messages = _uiState.value.messages
            val onScreen = messages.mapTo(mutableSetOf()) { it.id }
            val recordedNow = recordedUserCount(messages)

            fun recorded(prompt: UndeliveredPrompt): Boolean =
                prompt.bubble.id !in onScreen || recordedNow - prompt.recordedAtSend > prompt.waitingAhead

            undeliveredPrompts.update { list -> list.filterNot { it.sessionId == sessionId && recorded(it) } }
        }
        return undeliveredPrompts.value.filter { it.sessionId == sessionId }
    }

    /**
     * The optimistic bubbles for [sessionId]'s prompts that are not persisted yet: sent but not
     * recorded, or held while offline. Reopening a chat shows them again, since the transcript alone
     * would read as if the send had been swallowed.
     */
    private fun queuedUserMessages(sessionId: String?): List<ChatMessage> {
        // Sent but not recorded yet (see [UndeliveredPrompt]), so the transcript alone lacks them.
        val sent = undeliveredPrompts.value.filter { it.sessionId == sessionId }.map { it.bubble }
        // Prompts still waiting behind a running turn are listed above the composer instead.
        val held =
            (messageQueue.value + offlineMessageQueue.value)
                .filter { it.sessionId == sessionId && it.drawn }
                .map { queued ->
                    ChatMessage(
                        id = queued.messageId ?: UUID.randomUUID().toString(),
                        queuedOffline = true,
                        isUser = true,
                        parts =
                            stripWorkspaceAttachmentRefs(queued.previewText).first.takeIf { it.isNotEmpty() }?.let {
                                listOf(ChatPart.Text(id = UUID.randomUUID().toString(), text = it))
                            }.orEmpty(),
                        attachments = queued.attachments,
                        imagePreviews = queued.imagePreviews,
                    )
                }
        return sent + held
    }

    /** Texts held for [sessionId] in either queue, for retaining their bubbles through a reload. */
    private fun heldQueuedTexts(sessionId: String?): Set<String> =
        (messageQueue.value + offlineMessageQueue.value)
            .filter { it.sessionId == sessionId }
            .mapTo(mutableSetOf()) { stripWorkspaceAttachmentRefs(it.previewText).first }

    /**
     * Drops [sessionId]'s unrecorded prompts that the freshly loaded [transcript] already carries.
     * A chat reopened after the runtime recorded one under other wording would otherwise show the
     * restored bubble beside the runtime's copy, and nothing reloads an idle chat to clear it. The
     * runtime's copy is told apart by count, as in [liveUndelivered]; the transcript holds only
     * recorded messages, so all of its user messages count.
     */
    private fun pruneUndeliveredRecordedIn(
        sessionId: String,
        transcript: List<ChatMessage>,
    ) {
        val recordedNow = transcript.count { it.isUser }
        undeliveredPrompts.update { list ->
            list.filterNot { it.sessionId == sessionId && recordedNow - it.recordedAtSend > it.waitingAhead }
        }
    }

    /**
     * Prompts queued while a brand-new chat was still creating its session carry no id yet. Once
     * the session exists they belong to it, so tag them before they are drained.
     */
    private fun adoptUnassignedQueuedPrompts(
        sessionId: String,
        generation: Long,
    ) {
        updateMessageQueue { queue ->
            queue.map { if (it.belongsTo(null, generation)) it.copy(sessionId = sessionId) else it }
        }
    }

    /** Cancels a single queued prompt before it is sent, removing its optimistic user bubble. */
    fun cancelQueuedMessage(id: String) {
        val removed = messageQueue.value.firstOrNull { it.id == id } ?: return
        updateMessageQueue { list -> list.filterNot { it.id == id } }
        val messageId = removed.messageId ?: return
        _uiState.update { state ->
            state.copy(messages = state.messages.filterNot { it.id == messageId })
        }
    }

    private fun queuedMessagesFor(
        sessionId: String?,
        queue: List<QueuedPrompt> = messageQueue.value,
    ): List<QueuedMessageUi> =
        queue
            .filter { it.belongsTo(sessionId, _uiState.value.chatGeneration) }
            .map { QueuedMessageUi(id = it.id, text = stripWorkspaceAttachmentRefs(it.previewText).first) }

    private fun updateMessageQueue(transform: (List<QueuedPrompt>) -> List<QueuedPrompt>) {
        val updated = messageQueue.updateAndGet(transform)
        _uiState.update { state ->
            state.copy(queuedMessages = queuedMessagesFor(state.sessionId, updated))
        }
    }

    private fun drainQueue() {
        // A read-only subagent view cannot send; the queue waits for the parent chat.
        if (_uiState.value.isReadOnly) return
        // Only the chat whose turn just ended drains, and only its own held prompts. Draining the
        // head of a queue shared across chats sent one chat's prompt into whichever chat happened
        // to be idle.
        // Nor while a send waits on the user: a queued prompt would replace its attachments.
        if (_uiState.value.isRunning || _uiState.value.compactionQuestion != null) return
        val activeSession = _uiState.value.sessionId
        activeSession?.let(::expireWaitingSteers)
        val queued = messageQueue.value
        val index = queued.indexOfFirst { it.belongsTo(activeSession, _uiState.value.chatGeneration) }
        if (index < 0) return
        val prompt = queued[index]
        updateMessageQueue { list -> list.filterNot { it.id == prompt.id } }
        sendQueued(prompt)
    }

    private fun drainOfflineQueue() {
        // A read-only subagent view cannot send; the queue waits for the parent chat.
        if (_uiState.value.isReadOnly) return
        // Prompts held while offline belong to the chat that composed them, so only drain the ones
        // for the chat on screen; the rest wait until that chat is opened.
        val activeSession = _uiState.value.sessionId
        val queued = offlineMessageQueue.value
        val mine = queued.filter { it.sessionId == activeSession }
        if (mine.isEmpty()) return
        offlineMessageQueue.value = queued.filterNot { it.sessionId == activeSession }
        // Hand them to the live queue so a running turn defers them and later idles drain them in
        // order, instead of firing them all at once.
        updateMessageQueue { list -> list + mine.map { it.copy(draftGeneration = _uiState.value.chatGeneration) } }
        _uiState.update { it.copy(offlineQueue = emptyList(), isOfflineQueued = false) }
        drainQueue()
    }

    /**
     * Sends one held prompt and leaves the rest of the queue for the next idle.
     *
     * Firing a whole queue at once only worked while a send could not interrupt: the first prompt
     * marks the chat as running, so every prompt after it would now abort the turn the one before it
     * just started and take its place. See [interruptRunningTurn].
     */
    private fun sendQueued(queuedPrompt: QueuedPrompt) {
        // The queued prompt borrows the composer's attachment slots; whatever the user has waiting
        // there, such as a send they just declined to decide on, is put back afterwards.
        val composer = _uiState.value
        _uiState.update {
            it.copy(
                attachments = queuedPrompt.attachments,
                imagePreviews = queuedPrompt.imagePreviews,
            )
        }
        // A prompt that already has a bubble (one held while offline) is not drawn a second time.
        sendMessage(
            queuedPrompt.text,
            fromQueue = true,
            queuedMessageId = queuedPrompt.messageId,
            queuedPreviewText = queuedPrompt.previewText,
            compactFirst = queuedPrompt.compactFirst,
            alreadyDrawn = queuedPrompt.drawn,
        )
        _uiState.update { it.copy(attachments = composer.attachments, imagePreviews = composer.imagePreviews) }
    }

    override fun onCleared() {
        // Preview bitmaps are deliberately not recycled here either: the composition that draws
        // them can outlive the ViewModel during teardown, and the GC reclaims them anyway.
        // The overlay registry is process-wide and outlives this view model; leaving this chat's
        // key behind would keep showing its card after the chat is gone.
        if (publishFloatingTodoOverlay) onFloatingTodoClear(floatingTodoKey)
        eventJob?.cancel()
        tts?.stop()
        tts = null
        super.onCleared()
    }

    private fun reportError(throwable: Throwable) {
        _uiState.update { it.copy(error = throwable.safeMessage("OpenCode operation failed")) }
        if (classifyChatError(throwable) == ChatErrorKind.TRANSIENT_CONNECTION) {
            scheduleTransientRecovery()
        }
    }

    private fun reportError(message: String?) {
        _uiState.update { it.copy(error = message) }
        if (classifyChatError(message) == ChatErrorKind.TRANSIENT_CONNECTION) {
            scheduleTransientRecovery()
        }
    }

    /**
     * Starts the reconnect loop again after it gave up ([ChatUiState.reconnectStalled]). For the
     * on-device runtime the first health probe also starts the server if it is down.
     */
    fun retryReconnect() {
        if (!stillDisconnected()) return
        scheduleTransientRecovery(initialDelayMs = 0L)
    }

    /**
     * Keeps probing the runtime until it is reachable again. The previous implementation ran a
     * single health check five seconds after the failure and then stopped, so a runtime that came
     * back any later was never noticed: the "reconnecting" card stayed up forever even though no
     * reconnection was happening. After [TRANSIENT_RECOVERY_MAX_ATTEMPTS] failed probes it stops
     * and sets [ChatUiState.reconnectStalled], so the card can offer [retryReconnect] instead.
     */
    private fun scheduleTransientRecovery(initialDelayMs: Long = TRANSIENT_RECOVERY_DELAY_MS) {
        if (recoveringTransiently) return
        recoveringTransiently = true
        _uiState.update { it.copy(reconnectStalled = false) }
        viewModelScope.launch {
            try {
                delay(initialDelayMs)
                val currentBackend = backend ?: return@launch
                if (!stillDisconnected()) return@launch
                var backoffMs = TRANSIENT_RECOVERY_RETRY_DELAY_MS
                repeat(TRANSIENT_RECOVERY_MAX_ATTEMPTS) { attempt ->
                    val recovered =
                        runCatching { currentBackend.health() }.getOrNull()?.healthy == true &&
                            restoreConnection(currentBackend)
                    if (recovered) return@launch
                    // A successful stream reconnect (ServerConnected), a fresh send, or a non
                    // transient error superseding the failure all mean the recovery is over.
                    if (!stillDisconnected()) return@launch
                    if (attempt == TRANSIENT_RECOVERY_MAX_ATTEMPTS - 1) {
                        // Out of attempts: say so rather than leave the spinner up for good.
                        _uiState.update { it.copy(reconnectStalled = true) }
                        return@launch
                    }
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(TRANSIENT_RECOVERY_MAX_BACKOFF_MS)
                }
            } finally {
                recoveringTransiently = false
            }
        }
    }

    /**
     * True while the chat is still reporting the transient failure that triggered recovery.
     *
     * [ChatUiState.isConnected] is deliberately not consulted: it is a sticky "has ever connected"
     * flag that stays true after a mid-run send failure, so keying on it would stop recovery before
     * the runtime is actually reachable again.
     */
    private fun stillDisconnected(): Boolean {
        val error = _uiState.value.error ?: return false
        return isSafeToAutoResume(error)
    }

    /**
     * Re-syncs the transcript after the runtime is healthy again. Returns false when the transcript
     * is not reachable yet, in which case the reconnecting card is left up and recovery retries.
     */
    private suspend fun restoreConnection(currentBackend: OpenCodeBackend): Boolean {
        val session = _uiState.value.sessionId
        val refreshed =
            if (session != null) {
                runCatching { currentBackend.listMessages(session) }
                    .onSuccess { messages -> applyReconnectMessages(session, messages) }
                    .isSuccess
            } else {
                true
            }
        if (refreshed) {
            _uiState.update {
                it.copy(error = null, isConnected = true, reconnectStalled = false, historyLoadFailed = false)
            }
            drainOfflineQueue()
        }
        return refreshed
    }

    private fun applyReconnectMessages(
        session: String,
        messages: List<OpenCodeMessage>,
    ) {
        if (_uiState.value.sessionId != session) return
        val retainedIds = streamedParts.keys.toSet()
        streamedParts.clear()
        val reloaded = messages.mapNotNull(::toUiMessage)
        // Read outside the update below: it also drops prompts that are no longer waiting.
        val retainUserTexts = pendingQueuedTexts(session)
        val retainUserIds = pendingUndeliveredIds(session)
        val uiMessages =
            mergeSessionMessages(
                reloaded,
                _uiState.value.messages,
                retainIds = retainedIds,
                retainUserTexts = retainUserTexts,
                retainUserIds = retainUserIds,
                retainMissingAssistant = true,
            )
        applyRefreshedMessages(uiMessages)
    }
}

private fun updateQuestionAnswerSelection(
    prompt: QuestionPrompt,
    current: List<String>,
    answer: String,
    multiple: Boolean,
): List<String> {
    // Keep the raw text while the user is typing — trimming here would strip a trailing space
    // the moment it's typed, since this feeds straight back into the (controlled) text field's
    // value and silently joins words together. Trimming happens once, at submit time, in
    // sanitizeQuestionAnswer.
    val optionLabels = prompt.options.map { it.label }.toSet()
    if (prompt.options.isEmpty()) {
        return answer.takeIf { it.isNotEmpty() }?.let(::listOf).orEmpty()
    }

    val optionAnswers = current.filter { it in optionLabels }
    val fallback = current.lastOrNull { it !in optionLabels }
    if (answer in optionLabels) {
        return if (multiple) {
            val toggled =
                if (answer in optionAnswers) {
                    optionAnswers.filterNot { it == answer }
                } else {
                    optionAnswers + answer
                }
            toggled + listOfNotNull(fallback?.takeIf { it.isNotEmpty() })
        } else {
            listOf(answer)
        }
    }

    val nextFallback = answer.takeIf { it.isNotEmpty() }
    return if (multiple) {
        optionAnswers + listOfNotNull(nextFallback)
    } else {
        listOfNotNull(nextFallback)
    }
}

private fun sanitizeQuestionAnswer(
    prompt: QuestionPrompt,
    answers: List<String>,
    multiple: Boolean,
): List<String> {
    val normalizedAnswers = answers.map(String::trim).filter { it.isNotEmpty() }
    if (prompt.options.isEmpty()) {
        return normalizedAnswers.take(1)
    }

    val optionLabels = prompt.options.map { it.label }.toSet()
    val selectedOptions = normalizedAnswers.filter { it in optionLabels }.distinct()
    // A prompt with `custom` off only accepts its own options, so never submit a typed answer.
    val fallback = normalizedAnswers.lastOrNull { it !in optionLabels }?.takeIf { prompt.custom }
    return if (multiple) {
        selectedOptions + listOfNotNull(fallback)
    } else {
        selectedOptions.firstOrNull()?.let(::listOf)
            ?: fallback?.let(::listOf)
            ?: emptyList()
    }
}

/**
 * The `messageID` to send to OpenCode's fork endpoint so the fork keeps [messageId] itself.
 *
 * OpenCode copies only the messages strictly before the given boundary, so forking "at" a response
 * means passing the id of the message after it. Null (copy everything) when [messageId] is the last
 * message; [messageId] itself when it is not in [messages], which keeps the server's own behaviour.
 */
internal fun forkBoundaryAfter(
    messages: List<ChatMessage>,
    messageId: String,
): String? {
    if (messageId.isBlank()) return null
    val index = messages.indexOfFirst { it.id == messageId }
    if (index < 0) return messageId
    return messages.getOrNull(index + 1)?.id
}

private fun PromptAttachment.hasWorkspaceCopy(): Boolean = !workspacePath.isNullOrBlank()

/** True only when the model's catalogue entry says it cannot take a file of [mime] as input. */
private fun OpenCodeModel?.refuses(mime: String): Boolean {
    val normalized = mime.substringBefore(';').trim().lowercase()
    val kind =
        when {
            normalized == "application/pdf" -> "pdf"
            normalized.startsWith("image/") -> "image"
            else -> return false
        }
    return this?.acceptsInput(kind) == false
}

/**
 * The text a streamed snapshot adds to [previous], for the speed readout (#945), or null when it adds none. The first
 * snapshot of a part counts as none: on a chat opened mid-run it holds everything so far.
 */
internal fun snapshotGrowth(
    previous: ChatPart?,
    merged: ChatPart,
): String? {
    val before = (previous as? ChatPart.Text)?.text ?: (previous as? ChatPart.Reasoning)?.text ?: return null
    val after = (merged as? ChatPart.Text)?.text ?: (merged as? ChatPart.Reasoning)?.text ?: return null
    return if (after.length > before.length && after.startsWith(before)) after.substring(before.length) else null
}
