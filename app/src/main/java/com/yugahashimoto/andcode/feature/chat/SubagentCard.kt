package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.runtime.local.ANTIGRAVITY_SUBAGENT_TOOL
import com.yugahashimoto.andcode.runtime.local.CODEX_COLLAB_AGENT_TOOL
import com.yugahashimoto.andcode.runtime.local.CODEX_SUBAGENT_ACTIVITY_TOOL
import com.yugahashimoto.andcode.runtime.local.ClaudeStreamJsonParser
import com.yugahashimoto.andcode.runtime.local.codexAgentBasename
import com.yugahashimoto.andcode.ui.theme.LocalThemeColors
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** User-facing lifecycle state shared by Codex and Claude subagent cards. */
enum class SubagentState {
    STARTED,
    FINISHED,
    FAILED,
}

/** Plain-word collaboration actions matching Codex 0.172's `CollabAgentTool` enum. */
enum class SubagentCollabAction {
    SPAWN,
    SEND_INPUT,
    SEND_MESSAGE,
    FOLLOWUP_TASK,
    RESUME,
    WAIT,
    CLOSE,
    INTERRUPT,
    LIST,
    UNKNOWN,
}

/**
 * Unified structured representation of a subagent invocation across runtimes:
 * - Codex `subAgentActivity` and `collabAgentToolCall` items;
 * - Claude Code `Task` / `Agent` tool calls with grouped `parent_tool_use_id` / sidechain parts;
 * - Antigravity `invoke_subagent` steps, with the child's transcript steps as the grouped parts.
 *
 * Carried on [ChatPart.Tool.subagent] rather than as separate parallel fields or new [ChatPart]
 * subtypes so persistence, activity grouping, and [ToolCategory.SUBAGENT] summaries share one path.
 */
sealed interface SubagentMeta {
    val state: SubagentState
    val model: String?
    val reasoningEffort: String?

    /** External thread id opened via backend history (Codex), or null for inline runs (Claude). */
    val targetThreadId: String?

    /** Title shown in the chat top bar when the subagent conversation is opened. */
    val displayTitle: String?

    /** True when tapping the card can open a subagent conversation view. */
    val canOpen: Boolean

    /** A Codex `subAgentActivity` lifecycle event (`started`, `interacted`, `interrupted`, `completed`). */
    data class CodexActivity(
        val agentName: String?,
        val agentPath: String?,
        val kind: String?,
        override val state: SubagentState,
        override val model: String?,
        override val reasoningEffort: String?,
        override val targetThreadId: String?,
    ) : SubagentMeta {
        override val displayTitle: String?
            get() = agentName ?: targetThreadId

        override val canOpen: Boolean
            get() = !targetThreadId.isNullOrBlank()
    }

    /** A Codex `collabAgentToolCall` action (`spawnAgent`, `wait`, `sendInput`, `closeAgent`, ...). */
    data class CodexCollabCall(
        val action: SubagentCollabAction,
        val rawTool: String?,
        override val state: SubagentState,
        val prompt: String?,
        override val model: String?,
        override val reasoningEffort: String?,
        val receiverThreadIds: List<String>,
    ) : SubagentMeta {
        override val targetThreadId: String?
            get() = receiverThreadIds.firstOrNull()

        override val displayTitle: String?
            get() = receiverThreadIds.firstOrNull()

        override val canOpen: Boolean
            get() = !targetThreadId.isNullOrBlank()
    }

    /** A Claude Code `Task` / `Agent` subagent run with its grouped child parts. */
    data class ClaudeRun(
        val callId: String,
        val subagentType: String?,
        val description: String?,
        val prompt: String?,
        val agentId: String? = null,
        override val state: SubagentState,
        override val model: String? = null,
        override val reasoningEffort: String? = null,
        val parts: List<ChatPart> = emptyList(),
        val resultPreview: String? = null,
        val error: String? = null,
    ) : SubagentMeta {
        override val targetThreadId: String?
            get() = null

        override val displayTitle: String?
            get() =
                description?.takeIf(String::isNotBlank)
                    ?: subagentType?.takeIf(String::isNotBlank)
                    ?: prompt?.lineSequence()?.firstOrNull()?.trim()?.take(60)?.takeIf(String::isNotBlank)

        override val canOpen: Boolean
            get() =
                parts.isNotEmpty() ||
                    !prompt.isNullOrBlank() ||
                    !resultPreview.isNullOrBlank() ||
                    !error.isNullOrBlank()

        val tools: List<ChatPart.Tool>
            get() = parts.filterIsInstance<ChatPart.Tool>()

        val runningTool: ChatPart.Tool?
            get() = tools.lastOrNull { it.status == ToolStatus.RUNNING || it.status == ToolStatus.PENDING }

        val lastTool: ChatPart.Tool?
            get() = tools.lastOrNull()
    }
}

private val subagentPartsJson = Json { ignoreUnknownKeys = true }

/**
 * Parses [SubagentMeta] from a `tool` part's [state] map for both Codex and Claude Code subagents.
 *
 * For Codex, reads the structured fields produced by `CodexItemParser` and falls back to
 * `state["input"]` when decoding a transcript saved by an older build. For Claude Code, reads
 * `Task`/`Agent` input metadata alongside any grouped `subagent_parts`.
 */
internal fun parseSubagentMeta(
    partId: String,
    toolName: String,
    state: Map<String, JsonElement>,
    status: ToolStatus = parseToolStatus(state.string("status")),
    output: String? = state.string("output"),
    error: String? = state.string("error"),
): SubagentMeta? =
    when {
        toolName == CODEX_SUBAGENT_ACTIVITY_TOOL -> parseCodexActivityMeta(state)
        toolName == CODEX_COLLAB_AGENT_TOOL -> parseCodexCollabCallMeta(state)
        // Antigravity maps onto the Claude run: it likewise groups the child's parts under the card.
        ClaudeStreamJsonParser.isSubagentToolName(toolName) || toolName == ANTIGRAVITY_SUBAGENT_TOOL ->
            parseClaudeRunMeta(partId, state, status, output, error)
        else -> null
    }

private fun parseCodexActivityMeta(state: Map<String, JsonElement>): SubagentMeta.CodexActivity {
    val legacy = state["input"] as? JsonObject
    val kind = state.string("kind") ?: legacy?.string("kind")
    val agentPath = state.string("agentPath") ?: legacy?.string("agentPath")
    val agentName = state.string("agentName") ?: codexAgentBasename(agentPath)
    val agentThreadId = state.string("agentThreadId") ?: legacy?.string("agentThreadId")
    val model = state.string("model") ?: legacy?.string("model")
    val effort = state.string("reasoningEffort") ?: legacy?.string("reasoningEffort")
    return SubagentMeta.CodexActivity(
        agentName = agentName,
        agentPath = agentPath,
        kind = kind,
        state = subagentActivityState(kind, state.string("status")),
        model = model,
        reasoningEffort = effort,
        targetThreadId = agentThreadId,
    )
}

private fun parseCodexCollabCallMeta(state: Map<String, JsonElement>): SubagentMeta.CodexCollabCall {
    val legacy = state["input"] as? JsonObject
    val rawTool = state.string("collabTool") ?: legacy?.string("tool")
    // `settleRunningTools` rewrites stale `"running"` parts to `"error"` without updating
    // `rawStatus`, so a settled `"error"` status must take precedence over `"inProgress"`.
    val settledStatus = state.string("status")
    val effectiveStatus =
        if (settledStatus == "error") {
            settledStatus
        } else {
            state.string("rawStatus") ?: legacy?.string("status") ?: settledStatus
        }
    val receivers =
        (state["receiverThreadIds"] as? JsonArray ?: legacy?.get("receiverThreadIds") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
            .orEmpty()
            .ifEmpty { listOfNotNull(state.string("agentThreadId")) }
    val prompt = state.string("prompt") ?: legacy?.string("prompt")
    val model = state.string("model") ?: legacy?.string("model")
    val effort = state.string("reasoningEffort") ?: legacy?.string("reasoningEffort")
    return SubagentMeta.CodexCollabCall(
        action = parseCollabAction(rawTool),
        rawTool = rawTool,
        state = collabCallState(effectiveStatus),
        prompt = prompt,
        model = model,
        reasoningEffort = effort,
        receiverThreadIds = receivers,
    )
}

private fun parseClaudeRunMeta(
    partId: String,
    state: Map<String, JsonElement>,
    status: ToolStatus,
    output: String?,
    error: String?,
): SubagentMeta.ClaudeRun {
    val input = state["input"] as? JsonObject
    val subagentType =
        input?.string("subagent_type")
            ?: input?.string("agent_type")
            ?: state.string(ClaudeStreamJsonParser.SUBAGENT_TYPE_STATE_KEY)
    val description = input?.string("description")
    val prompt = input?.string("prompt")
    val model = state.string(ClaudeStreamJsonParser.SUBAGENT_MODEL_STATE_KEY) ?: input?.string("model")
    val agentId = state.string(ClaudeStreamJsonParser.SUBAGENT_AGENT_ID_STATE_KEY)
    val rawChildren = state[ClaudeStreamJsonParser.SUBAGENT_PARTS_STATE_KEY] as? JsonArray
    val childParts =
        rawChildren
            ?.mapNotNull { element ->
                runCatching {
                    val decoded = subagentPartsJson.decodeFromJsonElement(OpenCodePart.serializer(), element)
                    decoded.toChatPart(decoded.messageId ?: partId)
                }.getOrNull()
            }
            .orEmpty()
    val subagentState =
        when (status) {
            ToolStatus.PENDING, ToolStatus.RUNNING, ToolStatus.UNKNOWN -> SubagentState.STARTED
            ToolStatus.COMPLETED -> SubagentState.FINISHED
            ToolStatus.ERROR -> SubagentState.FAILED
        }
    return SubagentMeta.ClaudeRun(
        callId = partId,
        subagentType = subagentType,
        description = description,
        prompt = prompt,
        agentId = agentId ?: output?.let(::subagentReportAgentId),
        state = subagentState,
        model = model,
        parts = childParts,
        resultPreview = output?.let(::cleanSubagentReport)?.takeIf(String::isNotBlank),
        error = error?.takeIf(String::isNotBlank),
    )
}

/**
 * Projects a Claude subagent run into [ChatMessage]s for the read-only chat view so tapping a
 * subagent card reuses the full chat timeline, activity rows, markdown renderer, and banner.
 */
internal fun SubagentMeta.ClaudeRun.toChatMessages(): List<ChatMessage> =
    buildList {
        val taskPrompt = prompt?.takeIf(String::isNotBlank) ?: description?.takeIf(String::isNotBlank)
        if (taskPrompt != null) {
            add(
                ChatMessage(
                    id = "$callId-prompt",
                    isUser = true,
                    parts = listOf(ChatPart.Text(id = "$callId-prompt-text", text = taskPrompt)),
                ),
            )
        }
        val assistantParts =
            buildList {
                addAll(parts)
                val hasMatchingText =
                    resultPreview != null &&
                        parts.any { it is ChatPart.Text && it.text.trim() == resultPreview.trim() }
                if (!hasMatchingText && !resultPreview.isNullOrBlank()) {
                    if (state == SubagentState.FAILED && error == null) {
                        add(ChatPart.Error(id = "$callId-result-error", message = resultPreview))
                    } else {
                        add(ChatPart.Text(id = "$callId-result-text", text = resultPreview))
                    }
                }
                if (!error.isNullOrBlank()) {
                    add(ChatPart.Error(id = "$callId-error", message = error))
                }
            }
        if (assistantParts.isNotEmpty()) {
            add(
                ChatMessage(
                    id = "$callId-assistant",
                    isUser = false,
                    parts = assistantParts,
                ),
            )
        }
    }

internal fun subagentActivityState(
    kind: String?,
    fallbackStatus: String? = null,
): SubagentState =
    when (kind) {
        "completed" -> SubagentState.FINISHED
        "interrupted", "failed", "error" -> SubagentState.FAILED
        "started", "interacted" -> SubagentState.STARTED
        else ->
            when (fallbackStatus) {
                "error", "failed" -> SubagentState.FAILED
                "completed" -> SubagentState.FINISHED
                else -> SubagentState.STARTED
            }
    }

internal fun collabCallState(status: String?): SubagentState =
    when (status) {
        "completed" -> SubagentState.FINISHED
        "failed", "interrupted", "error", "declined" -> SubagentState.FAILED
        else -> SubagentState.STARTED
    }

internal fun parseCollabAction(rawTool: String?): SubagentCollabAction =
    when (rawTool) {
        "spawnAgent" -> SubagentCollabAction.SPAWN
        "sendInput" -> SubagentCollabAction.SEND_INPUT
        "sendMessage" -> SubagentCollabAction.SEND_MESSAGE
        "followupTask" -> SubagentCollabAction.FOLLOWUP_TASK
        "resumeAgent" -> SubagentCollabAction.RESUME
        "wait" -> SubagentCollabAction.WAIT
        "closeAgent" -> SubagentCollabAction.CLOSE
        "interruptAgent" -> SubagentCollabAction.INTERRUPT
        "listAgents" -> SubagentCollabAction.LIST
        else -> SubagentCollabAction.UNKNOWN
    }

/** Formats model and reasoning effort into a single compact metadata line, e.g. `gpt-5.4 · low`. */
internal fun formatSubagentModelLine(
    model: String?,
    reasoningEffort: String?,
): String? {
    val parts = listOfNotNull(model?.takeIf(String::isNotBlank), reasoningEffort?.takeIf(String::isNotBlank))
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/**
 * Shared subagent card rendered for both Codex (`subAgentActivity` / `collabAgentToolCall`) and
 * Claude Code (`Task` / `Agent`) subagents. Tapping an openable card opens its full conversation
 * in the read-only chat view.
 */
@Composable
fun SubagentCard(
    meta: SubagentMeta,
    onOpen: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val isRunning = meta.state == SubagentState.STARTED
    val isFailed = meta.state == SubagentState.FAILED
    val accent =
        when {
            isFailed -> MaterialTheme.colorScheme.error
            isRunning -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
    val border =
        if (meta is SubagentMeta.ClaudeRun) {
            when {
                isFailed -> BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f))
                isRunning -> BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f))
                else -> null
            }
        } else {
            null
        }
    val title =
        when (meta) {
            is SubagentMeta.CodexActivity -> meta.agentName ?: stringResource(R.string.codex_subagent_unnamed)
            is SubagentMeta.CodexCollabCall -> collabActionLabel(meta.action, meta.rawTool)
            is SubagentMeta.ClaudeRun -> meta.subagentType ?: stringResource(R.string.subagent_default_type)
        }
    val modelLine = remember(meta.model, meta.reasoningEffort) { formatSubagentModelLine(meta.model, meta.reasoningEffort) }
    val cardModifier =
        if (meta.canOpen) {
            modifier.fillMaxWidth().clickable(onClick = onOpen)
        } else {
            modifier.fillMaxWidth()
        }

    Card(
        modifier = cardModifier,
        shape = RoundedCornerShape(12.dp),
        border = border,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isRunning && meta is SubagentMeta.ClaudeRun) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = accent)
                } else {
                    Icon(
                        imageVector = if (isFailed) Icons.Default.ErrorOutline else Icons.Default.Hub,
                        // Only a failure is worth saying: the state badge and title beside it describe the
                        // rest, as on the activity row's status icon.
                        contentDescription = if (isFailed) stringResource(R.string.tool_status_error) else null,
                        tint = if (meta is SubagentMeta.ClaudeRun) accent else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                }
                if (meta is SubagentMeta.ClaudeRun) {
                    Surface(
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                        contentColor = MaterialTheme.colorScheme.primary,
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                    Spacer(Modifier.weight(1f))
                } else {
                    Text(
                        text = title,
                        fontWeight = FontWeight.Medium,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                SubagentStateChip(meta.state)
                if (meta.canOpen) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = stringResource(R.string.codex_subagent_open_chat),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            if (modelLine != null || (meta !is SubagentMeta.ClaudeRun && meta.canOpen)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (modelLine != null) {
                        Text(
                            text = modelLine,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    if (meta !is SubagentMeta.ClaudeRun && meta.canOpen) {
                        Text(
                            text = stringResource(R.string.codex_subagent_open_chat),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }

            when (meta) {
                is SubagentMeta.CodexActivity -> Unit
                is SubagentMeta.CodexCollabCall -> {
                    val prompt = meta.prompt
                    if (!prompt.isNullOrBlank()) {
                        val boundedPrompt = remember(prompt) { boundTextForDisplay(prompt) }
                        Text(
                            text = boundedPrompt.text,
                            style =
                                MaterialTheme.typography.bodySmall.copy(
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textDirection = TextDirection.Content,
                                ),
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                is SubagentMeta.ClaudeRun -> {
                    ClaudeSubagentCardBody(meta = meta, isRunning = isRunning, isFailed = isFailed)
                }
            }
        }
    }
}

@Composable
private fun ClaudeSubagentCardBody(
    meta: SubagentMeta.ClaudeRun,
    isRunning: Boolean,
    isFailed: Boolean,
) {
    val taskSummary = meta.description?.takeIf(String::isNotBlank) ?: meta.prompt?.takeIf(String::isNotBlank)
    if (taskSummary != null) {
        val bounded = remember(taskSummary) { boundTextForDisplay(taskSummary) }
        Text(
            text = bounded.text,
            style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }

    val tools = meta.tools
    val runningTool = meta.runningTool
    val statusLine =
        when {
            runningTool != null -> {
                val detail = runningTool.title?.takeIf(String::isNotBlank)
                if (detail != null) {
                    stringResource(R.string.subagent_running_tool_detail, runningTool.name, detail)
                } else {
                    stringResource(R.string.subagent_running_tool, runningTool.name)
                }
            }
            tools.isNotEmpty() -> {
                val countText = pluralStringResource(R.plurals.subagent_tools_count, tools.size, tools.size)
                val lastName = meta.lastTool?.name
                if (lastName != null) {
                    stringResource(R.string.subagent_tools_with_last, countText, lastName)
                } else {
                    countText
                }
            }
            isRunning -> stringResource(R.string.subagent_working)
            else -> null
        }
    if (statusLine != null) {
        Text(
            text = statusLine,
            style = MaterialTheme.typography.labelSmall,
            color = if (isRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }

    val preview = meta.error ?: meta.resultPreview
    if (!preview.isNullOrBlank()) {
        val boundedPreview = remember(preview) { boundTextForDisplay(preview) }
        Text(
            text = boundedPreview.text,
            style =
                MaterialTheme.typography.bodySmall.copy(
                    color = if (isFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    textDirection = TextDirection.Content,
                ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SubagentStateChip(state: SubagentState) {
    val (label, color) =
        when (state) {
            SubagentState.STARTED -> stringResource(R.string.codex_subagent_state_started) to MaterialTheme.colorScheme.primary
            SubagentState.FINISHED -> stringResource(R.string.codex_subagent_state_finished) to LocalThemeColors.current.success
            SubagentState.FAILED -> stringResource(R.string.codex_subagent_state_failed) to MaterialTheme.colorScheme.error
        }
    Surface(
        color = color.copy(alpha = 0.14f),
        contentColor = color,
        shape = RoundedCornerShape(100.dp),
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun collabActionLabel(
    action: SubagentCollabAction,
    rawTool: String?,
): String =
    when (action) {
        SubagentCollabAction.SPAWN -> stringResource(R.string.codex_collab_spawn)
        SubagentCollabAction.SEND_INPUT -> stringResource(R.string.codex_collab_send_input)
        SubagentCollabAction.SEND_MESSAGE -> stringResource(R.string.codex_collab_send_message)
        SubagentCollabAction.FOLLOWUP_TASK -> stringResource(R.string.codex_collab_followup_task)
        SubagentCollabAction.RESUME -> stringResource(R.string.codex_collab_resume)
        SubagentCollabAction.WAIT -> stringResource(R.string.codex_collab_wait)
        SubagentCollabAction.CLOSE -> stringResource(R.string.codex_collab_close)
        SubagentCollabAction.INTERRUPT -> stringResource(R.string.codex_collab_interrupt)
        SubagentCollabAction.LIST -> stringResource(R.string.codex_collab_list)
        SubagentCollabAction.UNKNOWN -> rawTool?.takeIf(String::isNotBlank) ?: stringResource(R.string.codex_collab_action_fallback)
    }

/**
 * Footer shown in place of the composer while viewing a read-only subagent conversation
 * (both Codex subagent threads and Claude Code subagent runs).
 */
@Composable
fun SubagentReadOnlyBar(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Default.Lock,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = stringResource(R.string.codex_subagent_readonly_notice),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private fun Map<String, JsonElement>.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)

// Each envelope piece is matched only where Claude Code puts it, so a report that itself quotes
// one of them (an XML sample, a log line) keeps it.
private val LEADING_TOOLS_USED = Regex("""^\s*<tools-used-before-summary>.*?</tools-used-before-summary>""", RegexOption.DOT_MATCHES_ALL)
private val TRAILING_USAGE = Regex("""<usage>[^<]*</usage>\s*$""")

// At column 0 (the report's own lines are indented) and naming SendMessage.
private val HAND_BACK_AGENT_ID = Regex("""(?m)^agentId:\s*([A-Za-z0-9_-]+)\s*\(use SendMessage[^\n]*$""")
private const val HAND_BACK_MARKER = "[Subagent hand-back]"
private const val REPORT_FOLLOWS = "The report follows:"

/**
 * The report a Claude subagent handed back, without the envelope Claude Code wraps it in for the
 * main agent: the leading `<tools-used-before-summary>` tag, the "[Subagent hand-back] … The
 * report follows:" preamble (after which every report line is indented), the closing `agentId: …
 * (use SendMessage …)` hint and the trailing `<usage>` block. Text without that envelope is
 * returned trimmed.
 */
internal fun cleanSubagentReport(raw: String): String {
    var text = raw.replace(LEADING_TOOLS_USED, "").replace(TRAILING_USAGE, "")
    HAND_BACK_AGENT_ID.findAll(text).lastOrNull()?.let { text = text.removeRange(it.range) }
    val marker = text.indexOf(HAND_BACK_MARKER)
    if (marker >= 0) {
        val follows = text.indexOf(REPORT_FOLLOWS, marker)
        if (follows >= 0) text = text.substring(follows + REPORT_FOLLOWS.length)
        text = text.trimEnd().trimStart('\n', '\r').trimIndent()
    }
    return text.trim()
}

/** The `agentId` Claude Code names in a subagent's hand-back, which `SendMessage` can continue. */
internal fun subagentReportAgentId(raw: String): String? = HAND_BACK_AGENT_ID.findAll(raw).lastOrNull()?.groupValues?.get(1)
