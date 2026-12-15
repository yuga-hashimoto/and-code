package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeSessionTokens
import java.util.Locale

/**
 * Running totals for one chat: every assistant turn's tokens and, where the runtime reports it, what
 * the provider charged. The context ring answers "how full is the window right now"; this answers
 * "what has this chat used so far", the way Claude Code's `/cost` or Cline's task header do.
 */
data class SessionUsage(
    val inputTokens: Long,
    val outputTokens: Long,
    val reasoningTokens: Long,
    val cacheReadTokens: Long,
    /**
     * Input written to the prompt cache. With Claude, most new input lands here rather than in
     * [inputTokens], so leaving it out would make a chat look as if it read almost nothing new.
     */
    val cacheWriteTokens: Long = 0L,
    /** Null when no turn carried a cost, as opposed to a known zero (a free model). */
    val costUsd: Double?,
) {
    val totalTokens: Long get() = inputTokens + outputTokens + reasoningTokens + cacheReadTokens + cacheWriteTokens

    /** Everything the model read: fresh input, cache writes and cache reads. */
    val readTokens: Long get() = inputTokens + cacheWriteTokens + cacheReadTokens
}

/** Null when no assistant turn reported tokens at all, so the UI can hide the row. */
internal fun summarizeSessionUsage(messages: List<OpenCodeMessage>): SessionUsage? {
    val assistant = messages.filterNot { it.info.role.equals("user", ignoreCase = true) }
    val withTokens = assistant.mapNotNull { it.info.tokens }
    val costs = assistant.mapNotNull { it.info.cost }
    return summarizeTokenUsage(withTokens, costs.takeIf { it.isNotEmpty() }?.sum())
}

internal fun summarizeTokenUsage(
    withTokens: List<OpenCodeSessionTokens>,
    cost: Double? = null,
): SessionUsage? {
    if (withTokens.isEmpty()) return null
    return SessionUsage(
        inputTokens = withTokens.sumOf { it.input },
        outputTokens = withTokens.sumOf { it.output },
        reasoningTokens = withTokens.sumOf { it.reasoning },
        cacheReadTokens = withTokens.sumOf { it.cache?.read ?: 0L },
        cacheWriteTokens = withTokens.sumOf { it.cache?.write ?: 0L },
        costUsd = cost,
    )
}

/** `950`, `12.3k`, `4.1M`: compact enough for a menu row. */
internal fun formatUsageTokens(count: Long): String =
    when {
        count < 1_000 -> count.toString()
        count < 1_000_000 -> String.format(Locale.US, "%.1fk", count / 1_000.0)
        else -> String.format(Locale.US, "%.1fM", count / 1_000_000.0)
    }

/** Cents for anything a cent or more, four decimals below that so a cheap turn isn't shown as $0.00. */
internal fun formatUsd(amount: Double): String =
    if (amount >= 0.01 || amount == 0.0) {
        String.format(Locale.US, "$%.2f", amount)
    } else {
        String.format(Locale.US, "$%.4f", amount)
    }
