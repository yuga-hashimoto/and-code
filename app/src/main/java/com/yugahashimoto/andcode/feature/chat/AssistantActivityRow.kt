package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.PendingActions
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.local.RUNTIME_STOPPED_TOOL_MESSAGE
import com.yugahashimoto.andcode.ui.components.CopyButton
import com.yugahashimoto.andcode.ui.components.RunningSpinner
import com.yugahashimoto.andcode.ui.theme.AppShapes
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily
import com.yugahashimoto.andcode.ui.theme.LocalThemeColors
import com.yugahashimoto.andcode.ui.theme.Spacing

/**
 * One collapsed line standing in for a whole run of reasoning/tool calls.
 *
 * While a step is still in flight the row names that step so the user can see what the agent is
 * doing; once the run settles it collapses to per-category counts.
 */
@Composable
fun AssistantActivityRow(
    parts: List<ChatPart>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (parts.isEmpty()) return
    val summary = summarizeActivity(parts)
    if (summary.isEmpty) return

    val running = summary.running
    val accent =
        when {
            summary.hasError -> MaterialTheme.colorScheme.error
            running != null -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }

    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = AppShapes.md,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
    ) {
        // As tall as the status chip that a running step shows, so the row keeps its height when the
        // run ends and the chip gives way to the counts (#950).
        val chipHeight = with(LocalDensity.current) { MaterialTheme.typography.labelSmall.lineHeight.toDp() } + 6.dp
        Row(
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = 10.dp).heightIn(min = chipHeight),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (running != null) {
                RunningSpinner(color = accent)
            } else {
                Icon(
                    if (summary.hasError) Icons.Default.ErrorOutline else Icons.Default.AutoAwesome,
                    // Only an error is worth saying: the sentence after it already describes the run, and
                    // "Completed" could be wrong while reasoning still streams (reasoning has no status).
                    contentDescription = if (summary.hasError) stringResource(R.string.tool_status_error) else null,
                    tint = accent,
                    modifier = Modifier.size(16.dp),
                )
            }
            if (running != null) {
                Text(
                    text = shortToolName(running.name),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    // Bounded, not weighted, so the subtitle gets whatever width a short name leaves.
                    modifier = Modifier.widthIn(max = 160.dp),
                )
                Text(
                    text = runningSubtitle(running.name, running.title),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                ToolStatusChip(running.status)
            } else {
                ActivityCounts(summary, accent, Modifier.weight(1f))
            }
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = stringResource(R.string.activity_details_open),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * Full step-by-step breakdown of one activity run. Hosted at screen level rather than inside the
 * message list item, so scrolling the message off screen cannot dismiss an open sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AssistantActivitySheet(
    parts: List<ChatPart>,
    onDismiss: () -> Unit,
    /** Whether reasoning cards should start expanded, per the auto-expand reasoning setting. */
    autoExpandReasoning: Boolean = false,
    /** Opens the diff dialog for a tapped patch card. */
    onOpenDiff: (ChatPart.Patch) -> Unit = {},
    /** Opens a subagent conversation in the read-only chat view when a subagent card is tapped. */
    onOpenSubagent: (SubagentMeta) -> Unit = {},
) {
    val summary = summarizeActivity(parts)
    val title = if (summary.isEmpty) stringResource(R.string.activity_details_title) else activitySummaryText(summary)
    // Blank reasoning has no content to expand; the timeline already filters it, but the sheet
    // re-resolves its parts from the live messages, so filter again as defense in depth.
    val visibleParts = remember(parts) { parts.filterNot { it is ChatPart.Reasoning && it.text.isBlank() } }
    val partKeys = remember(visibleParts) { activityPartKeys(visibleParts) }
    // Held here rather than in each card: a lazy row that scrolls away is disposed with its state,
    // and a streaming reasoning card would otherwise snap back to collapsed (#670).
    val expandedReasoning = remember { mutableStateMapOf<String, Boolean>() }
    // Tool cards too: one the user opened stays open when its tool finishes (#950).
    val expandedTools = remember { mutableStateMapOf<String, Boolean>() }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onDismiss) {
                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.activity_details_close))
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(visibleParts, key = { index, _ -> partKeys[index] }) { index, part ->
                when (part) {
                    is ChatPart.Reasoning -> {
                        val key = partKeys[index]
                        val expanded = expandedReasoning[key] ?: autoExpandReasoning
                        ReasoningCard(part, expanded = expanded, onToggle = { expandedReasoning[key] = !expanded })
                    }
                    is ChatPart.Tool ->
                        part.subagent?.let { meta ->
                            SubagentCard(
                                meta = meta,
                                onOpen = {
                                    onDismiss()
                                    onOpenSubagent(meta)
                                },
                            )
                        } ?: run {
                            val key = partKeys[index]
                            val expanded = expandedTools[key] ?: false
                            ToolCard(part, expanded = expanded, onToggle = { expandedTools[key] = !expanded })
                        }
                    is ChatPart.Patch -> PatchCard(part, onClick = { onOpenDiff(part) })
                    is ChatPart.Text -> Unit
                    is ChatPart.Image -> Unit
                    is ChatPart.Error -> Unit
                }
            }
            item { Column(modifier = Modifier.padding(bottom = 32.dp)) {} }
        }
    }
}

/**
 * A settled run as an icon and a count per kind of step (commands, reads, edits, reasoning): quicker
 * to scan than a sentence. They wrap to a second line rather than
 * squeeze on a narrow screen or at a large font size. TalkBack reads the sentence instead of the
 * numbers, as part of the row it can tap.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActivityCounts(
    summary: ActivitySummary,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val description = activitySummaryText(summary, alwaysIncludeReasoning = true)
    FlowRow(
        modifier = modifier.clearAndSetSemantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        ToolCategory.entries.forEach { category ->
            val count = summary.counts[category] ?: return@forEach
            ActivityCount(toolCategoryIcon(category), count, tint)
        }
        if (summary.reasoningCount > 0) ActivityCount(Icons.Default.Psychology, summary.reasoningCount, tint)
    }
}

@Composable
private fun ActivityCount(
    icon: ImageVector,
    count: Int,
    tint: Color,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(15.dp))
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelMedium,
            fontFamily = CodeFontFamily,
            color = tint,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * The run as a sentence. Reasoning is named only when no tool ran, unless [alwaysIncludeReasoning]:
 * the row's spoken description needs it whenever its count is on screen.
 */
@Composable
private fun activitySummaryText(
    summary: ActivitySummary,
    alwaysIncludeReasoning: Boolean = false,
): String {
    val phrases = mutableListOf<String>()
    ToolCategory.entries.forEach { category ->
        val count = summary.counts[category] ?: return@forEach
        phrases += pluralStringResource(category.summaryPluralsRes(), count, count)
    }
    if ((alwaysIncludeReasoning || phrases.isEmpty()) && summary.reasoningCount > 0) {
        phrases += pluralStringResource(R.plurals.activity_summary_reasoning, summary.reasoningCount, summary.reasoningCount)
    }
    return phrases.joinToString(stringResource(R.string.activity_summary_separator))
}

private fun ToolCategory.summaryPluralsRes(): Int =
    when (this) {
        ToolCategory.COMMAND -> R.plurals.activity_summary_commands
        ToolCategory.READ -> R.plurals.activity_summary_reads
        ToolCategory.EDIT -> R.plurals.activity_summary_edits
        ToolCategory.SUBAGENT -> R.plurals.activity_summary_subagents
        ToolCategory.OTHER -> R.plurals.activity_summary_tools
    }

internal fun toolCategoryIcon(category: ToolCategory): ImageVector =
    when (category) {
        ToolCategory.COMMAND -> Icons.Default.Terminal
        ToolCategory.READ -> Icons.Default.Visibility
        ToolCategory.EDIT -> Icons.Default.Edit
        ToolCategory.SUBAGENT -> Icons.Default.Hub
        ToolCategory.OTHER -> Icons.Default.Build
    }

@Composable
fun ReasoningCard(
    part: ChatPart.Reasoning,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    // Reasoning streams token by token, so its newest end is what the user is reading. Bound the
    // layout work without touching the recorded part, which actions elsewhere still read in full.
    val boundedText = remember(part.text) { boundTextForDisplay(part.text, keepTail = true) }
    Card(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle),
        shape = RoundedCornerShape(14.dp),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
            ),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.Psychology,
                    contentDescription = stringResource(R.string.cd_reasoning),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.padding(horizontal = 4.dp))
                Text(
                    text = stringResource(R.string.reasoning_card_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = stringResource(R.string.cd_expand_collapse),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = boundedText.text.ifBlank { stringResource(R.string.reasoning_empty) },
                    style =
                        MaterialTheme.typography.bodySmall.copy(
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                            // Content-based paragraph direction for mixed RTL/LTR prose (issue #341).
                            textDirection = TextDirection.Content,
                        ),
                )
                if (boundedText.shortened) {
                    ChatDisplayShortenedNote()
                }
            }
        }
    }
}

/**
 * One tool call in the activity sheet. [expanded] shows its input and output; it stays closed until
 * the user opens it, running or not, because a card that opened itself while its tool ran snapped
 * shut when the tool finished (#950).
 */
@Composable
fun ToolCard(
    part: ChatPart.Tool,
    expanded: Boolean = false,
    onToggle: () -> Unit = {},
) {
    Card(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle),
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(
                    toolCategoryIcon(part.name.toToolCategory()),
                    contentDescription = stringResource(R.string.cd_tool),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = part.name,
                    fontWeight = FontWeight.Medium,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    modifier = Modifier.weight(1f, fill = false),
                )
                part.title?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                ToolStatusChip(part.status, stopped = part.error == RUNTIME_STOPPED_TOOL_MESSAGE)
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = stringResource(R.string.cd_expand_collapse),
                    modifier = Modifier.size(18.dp),
                )
            }
            if (expanded) {
                part.input?.let { input ->
                    val boundedInput = remember(input) { boundTextForDisplay(input) }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.tool_input_label),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = boundedInput.text,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(vertical = 4.dp),
                        fontFamily = CodeFontFamily,
                        // Tool input is a command: always LTR (issue #341).
                        style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                    )
                    if (boundedInput.shortened) {
                        ChatDisplayShortenedNote()
                    }
                }
                part.output?.let { output ->
                    Spacer(Modifier.height(6.dp))
                    val outputLabel = stringResource(R.string.tool_output_label)
                    // The output's title with a copy button beside it: a test failure or a path is
                    // something to paste elsewhere, and selecting text in a scrolling box is fiddly.
                    // What is copied is what the card holds, the output's last part when it was cut.
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = outputLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        CopyButton(
                            text = { output },
                            contentDescription = stringResource(R.string.tool_copy_block, outputLabel),
                            iconSize = 16.dp,
                            modifier = Modifier.size(32.dp),
                        )
                    }
                    Text(
                        text = output,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = 240.dp)
                                .verticalScroll(rememberScrollState())
                                .horizontalScroll(rememberScrollState())
                                .padding(vertical = 4.dp),
                        fontFamily = CodeFontFamily,
                        // Tool output can be RTL prose; resolve from content (issue #341).
                        style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
                    )
                    if (part.outputTruncated) {
                        Text(
                            text = stringResource(R.string.tool_output_truncated),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                part.error?.let { raw ->
                    // The runtime's own marker for a tool its process ending stopped is shown in the user's language (#1016).
                    val error = if (raw == RUNTIME_STOPPED_TOOL_MESSAGE) stringResource(R.string.tool_error_runtime_stopped) else raw
                    val boundedError = remember(error) { boundTextForDisplay(error) }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = boundedError.text,
                        color = MaterialTheme.colorScheme.error,
                        fontFamily = CodeFontFamily,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (boundedError.shortened) {
                        ChatDisplayShortenedNote()
                    }
                }
            }
        }
    }
}

@Composable
fun ToolStatusChip(
    status: ToolStatus,
    // A tool the local runtime's end stopped did not fail; it reads as stopped (#1016).
    stopped: Boolean = false,
) {
    val (label, color) =
        if (stopped) stringResource(R.string.tool_status_stopped) to MaterialTheme.colorScheme.onSurfaceVariant else toolStatusLabel(status)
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
fun PatchCard(
    part: ChatPart.Patch,
    onClick: () -> Unit = {},
) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.Edit,
                    contentDescription = stringResource(R.string.cd_file_changes),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.padding(horizontal = 3.dp))
                Text(
                    stringResource(R.string.file_changes_title),
                    fontWeight = FontWeight.Medium,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = stringResource(R.string.activity_details_open),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
            Spacer(Modifier.height(6.dp))
            if (part.files.isEmpty()) {
                Text(
                    text = stringResource(R.string.file_changes_generic),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                part.files.forEach { file ->
                    Text(file, fontFamily = CodeFontFamily, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
fun TodoTimelineCard(todos: List<TodoItem>) {
    if (todos.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    val completedCount = todos.count { it.status == "completed" }
    val totalCount = todos.size

    Card(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded },
        shape = RoundedCornerShape(14.dp),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
            ),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.CheckCircle,
                    contentDescription = stringResource(R.string.cd_task_status),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.padding(horizontal = 4.dp))
                Text(
                    text = stringResource(R.string.todo_timeline_progress, completedCount, totalCount),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = stringResource(R.string.cd_expand_collapse),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                Spacer(Modifier.height(8.dp))
                todos.forEach { todo ->
                    val isCompleted = todo.status == "completed"
                    val isInProgress = todo.status == "in_progress"
                    Row(
                        modifier = Modifier.padding(vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector =
                                when {
                                    isCompleted -> Icons.Default.CheckCircle
                                    isInProgress -> Icons.Default.PendingActions
                                    else -> Icons.Default.RadioButtonUnchecked
                                },
                            contentDescription = stringResource(R.string.cd_task_status),
                            tint =
                                when {
                                    isCompleted -> MaterialTheme.colorScheme.secondary
                                    isInProgress -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = todo.content,
                            style = MaterialTheme.typography.bodySmall,
                            color =
                                if (isCompleted) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            textDecoration = if (isCompleted) TextDecoration.LineThrough else TextDecoration.None,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun toolStatusLabel(status: ToolStatus): Pair<String, Color> =
    when (status) {
        ToolStatus.PENDING -> stringResource(R.string.tool_status_pending) to MaterialTheme.colorScheme.onSurfaceVariant
        ToolStatus.RUNNING -> stringResource(R.string.tool_status_running) to MaterialTheme.colorScheme.primary
        ToolStatus.COMPLETED -> stringResource(R.string.tool_status_completed) to LocalThemeColors.current.success
        ToolStatus.ERROR -> stringResource(R.string.tool_status_error) to MaterialTheme.colorScheme.error
        ToolStatus.UNKNOWN -> stringResource(R.string.tool_status_pending) to MaterialTheme.colorScheme.onSurfaceVariant
    }

/** The title, unless it only repeats the first line of the name, as when a runtime names a call by its command. */
internal fun runningSubtitle(
    name: String,
    title: String?,
): String {
    val subtitle = title?.trim().orEmpty()
    val nameLine = name.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    return if (subtitle == nameLine) "" else subtitle
}
