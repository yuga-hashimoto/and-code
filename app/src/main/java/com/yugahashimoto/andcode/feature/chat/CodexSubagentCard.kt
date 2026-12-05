package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.local.CODEX_COLLAB_AGENT_TOOL
import com.yugahashimoto.andcode.runtime.local.CODEX_SUBAGENT_ACTIVITY_TOOL
import com.yugahashimoto.andcode.runtime.local.codexAgentBasename
import com.yugahashimoto.andcode.ui.theme.LocalThemeColors
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** User-facing lifecycle state for Codex `subAgentActivity` and `collabAgentToolCall` cards. */
enum class CodexSubagentState {
    STARTED,
    FINISHED,
    FAILED,
}

/** Plain-word collaboration actions matching Codex 0.172's `CollabAgentTool` enum. */
enum class CodexCollabAction {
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
 * Structured representation of Codex's `subAgentActivity` and `collabAgentToolCall` items.
 *
 * Carried on [ChatPart.Tool.codexSubagent] rather than as a new [ChatPart] subtype so existing
 * persistence, activity grouping, and [ToolCategory.SUBAGENT] summaries continue to work without
 * modifying every `when (part)` site across the chat timeline.
 */
sealed interface CodexSubagentMeta {
    val state: CodexSubagentState
    val model: String?
    val reasoningEffort: String?

    /** Subagent thread id opened when the card is tapped, when available. */
    val targetThreadId: String?

    /** Title shown in the chat top bar when [targetThreadId] is opened. */
    val displayTitle: String?

    /** A `subAgentActivity` lifecycle event (`started`, `interacted`, `interrupted`, `completed`). */
    data class Activity(
        val agentName: String?,
        val agentPath: String?,
        val kind: String?,
        override val state: CodexSubagentState,
        override val model: String?,
        override val reasoningEffort: String?,
        override val targetThreadId: String?,
    ) : CodexSubagentMeta {
        override val displayTitle: String?
            get() = agentName ?: targetThreadId
    }

    /** A `collabAgentToolCall` action (`spawnAgent`, `wait`, `sendInput`, `closeAgent`, ...). */
    data class CollabCall(
        val action: CodexCollabAction,
        val rawTool: String?,
        override val state: CodexSubagentState,
        val prompt: String?,
        override val model: String?,
        override val reasoningEffort: String?,
        val receiverThreadIds: List<String>,
    ) : CodexSubagentMeta {
        override val targetThreadId: String?
            get() = receiverThreadIds.firstOrNull()

        override val displayTitle: String?
            get() = receiverThreadIds.firstOrNull()
    }
}

/**
 * Parses [CodexSubagentMeta] from a `tool` part's [state] map.
 *
 * Reads the structured fields produced by `CodexItemParser`, and falls back to `state["input"]`
 * when decoding a transcript saved by an older build that stored the raw item JSON.
 */
internal fun parseCodexSubagentMeta(
    toolName: String,
    state: Map<String, JsonElement>,
): CodexSubagentMeta? =
    when (toolName) {
        CODEX_SUBAGENT_ACTIVITY_TOOL -> parseSubagentActivityMeta(state)
        CODEX_COLLAB_AGENT_TOOL -> parseCollabAgentCallMeta(state)
        else -> null
    }

private fun parseSubagentActivityMeta(state: Map<String, JsonElement>): CodexSubagentMeta.Activity {
    val legacy = state["input"] as? JsonObject
    val kind = state.string("kind") ?: legacy?.string("kind")
    val agentPath = state.string("agentPath") ?: legacy?.string("agentPath")
    val agentName = state.string("agentName") ?: codexAgentBasename(agentPath)
    val agentThreadId = state.string("agentThreadId") ?: legacy?.string("agentThreadId")
    val model = state.string("model") ?: legacy?.string("model")
    val effort = state.string("reasoningEffort") ?: legacy?.string("reasoningEffort")
    return CodexSubagentMeta.Activity(
        agentName = agentName,
        agentPath = agentPath,
        kind = kind,
        state = subagentActivityState(kind, state.string("status")),
        model = model,
        reasoningEffort = effort,
        targetThreadId = agentThreadId,
    )
}

private fun parseCollabAgentCallMeta(state: Map<String, JsonElement>): CodexSubagentMeta.CollabCall {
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
    return CodexSubagentMeta.CollabCall(
        action = parseCollabAction(rawTool),
        rawTool = rawTool,
        state = collabCallState(effectiveStatus),
        prompt = prompt,
        model = model,
        reasoningEffort = effort,
        receiverThreadIds = receivers,
    )
}

internal fun subagentActivityState(
    kind: String?,
    fallbackStatus: String? = null,
): CodexSubagentState =
    when (kind) {
        "completed" -> CodexSubagentState.FINISHED
        "interrupted", "failed", "error" -> CodexSubagentState.FAILED
        "started", "interacted" -> CodexSubagentState.STARTED
        else ->
            when (fallbackStatus) {
                "error", "failed" -> CodexSubagentState.FAILED
                "completed" -> CodexSubagentState.FINISHED
                else -> CodexSubagentState.STARTED
            }
    }

internal fun collabCallState(status: String?): CodexSubagentState =
    when (status) {
        "completed" -> CodexSubagentState.FINISHED
        "failed", "interrupted", "error", "declined" -> CodexSubagentState.FAILED
        else -> CodexSubagentState.STARTED
    }

internal fun parseCollabAction(rawTool: String?): CodexCollabAction =
    when (rawTool) {
        "spawnAgent" -> CodexCollabAction.SPAWN
        "sendInput" -> CodexCollabAction.SEND_INPUT
        "sendMessage" -> CodexCollabAction.SEND_MESSAGE
        "followupTask" -> CodexCollabAction.FOLLOWUP_TASK
        "resumeAgent" -> CodexCollabAction.RESUME
        "wait" -> CodexCollabAction.WAIT
        "closeAgent" -> CodexCollabAction.CLOSE
        "interruptAgent" -> CodexCollabAction.INTERRUPT
        "listAgents" -> CodexCollabAction.LIST
        else -> CodexCollabAction.UNKNOWN
    }

/** Formats model and reasoning effort into a single compact metadata line, e.g. `gpt-5.4 · low`. */
internal fun formatCodexSubagentModelLine(
    model: String?,
    reasoningEffort: String?,
): String? {
    val parts = listOfNotNull(model?.takeIf(String::isNotBlank), reasoningEffort?.takeIf(String::isNotBlank))
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/**
 * Readable card for a Codex `subAgentActivity` or `collabAgentToolCall` step inside the activity
 * sheet. Tapping a card that carries a subagent thread id opens that thread as a read-only chat.
 */
@Composable
fun CodexSubagentCard(
    meta: CodexSubagentMeta,
    onOpenThread: (threadId: String, title: String) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
) {
    val title =
        when (meta) {
            is CodexSubagentMeta.Activity -> meta.agentName ?: stringResource(R.string.codex_subagent_unnamed)
            is CodexSubagentMeta.CollabCall -> collabActionLabel(meta.action, meta.rawTool)
        }
    val modelLine = remember(meta.model, meta.reasoningEffort) { formatCodexSubagentModelLine(meta.model, meta.reasoningEffort) }
    val targetThreadId = meta.targetThreadId
    val openTitle = meta.displayTitle?.takeIf(String::isNotBlank) ?: title
    val cardModifier =
        if (targetThreadId != null) {
            modifier.fillMaxWidth().clickable { onOpenThread(targetThreadId, openTitle) }
        } else {
            modifier.fillMaxWidth()
        }

    Card(
        modifier = cardModifier,
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    Icons.Default.Hub,
                    // Decorative: the state badge beside it says Started, Finished or Failed.
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = title,
                    fontWeight = FontWeight.Medium,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                CodexSubagentStateChip(meta.state)
                if (targetThreadId != null) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = stringResource(R.string.codex_subagent_open_chat),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            if (modelLine != null || targetThreadId != null) {
                Spacer(Modifier.height(4.dp))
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
                    if (targetThreadId != null) {
                        Text(
                            text = stringResource(R.string.codex_subagent_open_chat),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
            if (meta is CodexSubagentMeta.CollabCall && !meta.prompt.isNullOrBlank()) {
                val boundedPrompt = remember(meta.prompt) { boundTextForDisplay(meta.prompt) }
                Spacer(Modifier.height(4.dp))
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
    }
}

@Composable
private fun CodexSubagentStateChip(state: CodexSubagentState) {
    val (label, color) =
        when (state) {
            CodexSubagentState.STARTED -> stringResource(R.string.codex_subagent_state_started) to MaterialTheme.colorScheme.primary
            CodexSubagentState.FINISHED -> stringResource(R.string.codex_subagent_state_finished) to LocalThemeColors.current.success
            CodexSubagentState.FAILED -> stringResource(R.string.codex_subagent_state_failed) to MaterialTheme.colorScheme.error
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
    action: CodexCollabAction,
    rawTool: String?,
): String =
    when (action) {
        CodexCollabAction.SPAWN -> stringResource(R.string.codex_collab_spawn)
        CodexCollabAction.SEND_INPUT -> stringResource(R.string.codex_collab_send_input)
        CodexCollabAction.SEND_MESSAGE -> stringResource(R.string.codex_collab_send_message)
        CodexCollabAction.FOLLOWUP_TASK -> stringResource(R.string.codex_collab_followup_task)
        CodexCollabAction.RESUME -> stringResource(R.string.codex_collab_resume)
        CodexCollabAction.WAIT -> stringResource(R.string.codex_collab_wait)
        CodexCollabAction.CLOSE -> stringResource(R.string.codex_collab_close)
        CodexCollabAction.INTERRUPT -> stringResource(R.string.codex_collab_interrupt)
        CodexCollabAction.LIST -> stringResource(R.string.codex_collab_list)
        CodexCollabAction.UNKNOWN -> rawTool?.takeIf(String::isNotBlank) ?: stringResource(R.string.codex_collab_action_fallback)
    }

/**
 * Footer shown in place of the composer while viewing a read-only Codex subagent transcript.
 *
 * Codex subagent threads are owned and driven by their parent agent via `collabAgentToolCall`, and
 * `thread/list` omits them from the main drawer by default; keeping the view read-only prevents
 * sending orphaned turns directly into a child thread.
 */
@Composable
fun CodexSubagentReadOnlyBar(modifier: Modifier = Modifier) {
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
