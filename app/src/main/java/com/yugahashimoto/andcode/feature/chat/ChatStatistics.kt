package com.yugahashimoto.andcode.feature.chat

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import kotlin.math.roundToInt

/** What the open chat's transcript holds, counted from the messages the app has loaded (#1032). */
internal data class ChatStatistics(
    val userMessages: Int = 0,
    val replies: Int = 0,
    val toolCalls: Int = 0,
    val edits: Int = 0,
    val commands: Int = 0,
    val reads: Int = 0,
    val subagents: Int = 0,
    val userChars: Long = 0,
    val replyChars: Long = 0,
    val toolOutputChars: Long = 0,
    /** Whether any tool output is held shortened, so its share is counted at the shortened size. */
    val toolOutputShortened: Boolean = false,
    /** Time from each reply's start to its end, for the replies that ended. */
    val replyMillis: Long = 0,
) {
    val textChars: Long get() = userChars + replyChars + toolOutputChars
}

internal fun chatStatistics(messages: List<ChatMessage>): ChatStatistics = messages.fold(ChatStatistics(), ChatStatistics::plus)

private operator fun ChatStatistics.plus(message: ChatMessage): ChatStatistics {
    var stats =
        if (message.isUser) {
            copy(userMessages = userMessages + 1)
        } else {
            val took = message.completedAt?.let { (it - message.timestamp).coerceAtLeast(0) } ?: 0
            copy(replies = replies + 1, replyMillis = replyMillis + took)
        }
    message.parts.forEach { part -> stats = stats.plus(part, message.isUser) }
    return stats
}

private fun ChatStatistics.plus(
    part: ChatPart,
    fromUser: Boolean,
): ChatStatistics =
    when (part) {
        is ChatPart.Text ->
            if (fromUser) copy(userChars = userChars + part.text.length) else copy(replyChars = replyChars + part.text.length)
        is ChatPart.Tool -> {
            val counted =
                copy(
                    toolCalls = toolCalls + 1,
                    toolOutputChars = toolOutputChars + (part.output?.length ?: 0),
                    toolOutputShortened = toolOutputShortened || part.outputTruncated,
                )
            when (part.name.toToolCategory()) {
                ToolCategory.EDIT -> counted.copy(edits = edits + 1)
                ToolCategory.COMMAND -> counted.copy(commands = commands + 1)
                ToolCategory.READ -> counted.copy(reads = reads + 1)
                ToolCategory.SUBAGENT -> counted.copy(subagents = subagents + 1)
                ToolCategory.OTHER -> counted
            }
        }
        else -> this
    }

/** [part] of [whole] as a whole percentage, 0 when there is nothing to divide. */
internal fun percentOf(
    part: Long,
    whole: Long,
): Int = if (whole <= 0) 0 else (part * 100.0 / whole).roundToInt()

/**
 * The open chat's statistics, opened from the context meter (#1032). Tokens and cost come from the
 * same [SessionUsage] as the tools panel, so the two never disagree. The rest is counted from the
 * loaded transcript; nothing is estimated that the runtime does not report.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatStatisticsSheet(
    usage: SessionUsage?,
    messages: List<ChatMessage>,
    onDismiss: () -> Unit,
) {
    val stats = remember(messages) { chatStatistics(messages) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 24.dp, end = 24.dp, bottom = 24.dp)
                    .testTag("chat-statistics"),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(stringResource(R.string.chat_stats_title), style = MaterialTheme.typography.titleLarge)
            usage?.let { UsageSection(it) }
            // A sub-agent runs in a chat of its own, whose usage is counted there (#1038).
            if (usage != null && stats.subagents > 0) {
                Text(
                    stringResource(R.string.chat_stats_subagents_excluded),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            StatsHeader(stringResource(R.string.chat_stats_messages))
            Text(
                stringResource(R.string.chat_stats_messages_value, stats.userMessages, stats.replies),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (stats.replyMillis > 0) {
                StatRow(stringResource(R.string.chat_stats_reply_time), DateUtils.formatElapsedTime(stats.replyMillis / 1_000))
            }
            if (stats.toolCalls > 0) {
                StatRow(stringResource(R.string.chat_stats_tools), stats.toolCalls.toString())
                Text(
                    stringResource(R.string.chat_stats_tools_breakdown, stats.edits, stats.commands, stats.reads),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (stats.textChars > 0) {
                StatsHeader(stringResource(R.string.chat_stats_text_share))
                Text(
                    stringResource(
                        R.string.chat_stats_text_share_value,
                        percentOf(stats.userChars, stats.textChars),
                        percentOf(stats.replyChars, stats.textChars),
                        percentOf(stats.toolOutputChars, stats.textChars),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (stats.toolOutputShortened) {
                    Text(
                        stringResource(R.string.chat_stats_text_share_shortened),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun UsageSection(usage: SessionUsage) {
    StatsHeader(stringResource(R.string.chat_usage_title))
    StatRow(stringResource(R.string.chat_stats_read), formatUsageTokens(usage.readTokens))
    StatRow(stringResource(R.string.chat_stats_written), formatUsageTokens(usage.outputTokens))
    if (usage.reasoningTokens > 0) StatRow(stringResource(R.string.chat_stats_reasoning), formatUsageTokens(usage.reasoningTokens))
    if (usage.cacheReadTokens > 0) StatRow(stringResource(R.string.chat_stats_cache_read), formatUsageTokens(usage.cacheReadTokens))
    if (usage.cacheWriteTokens > 0) StatRow(stringResource(R.string.chat_stats_cache_write), formatUsageTokens(usage.cacheWriteTokens))
    usage.costUsd?.let { StatRow(stringResource(R.string.chat_stats_cost), formatUsd(it)) }
    if (usage.byModel.isNotEmpty()) {
        StatsHeader(stringResource(R.string.chat_stats_by_model))
        usage.byModel.forEach { model ->
            val value = listOfNotNull(formatUsageTokens(model.tokens), model.costUsd?.let(::formatUsd)).joinToString(" · ")
            StatRow(model.model, value)
        }
    }
}

@Composable
private fun StatsHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 10.dp),
    )
}

@Composable
private fun StatRow(
    label: String,
    value: String,
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
