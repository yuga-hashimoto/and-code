package com.yugahashimoto.andcode.feature.chat

import android.os.SystemClock
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.yugahashimoto.andcode.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private const val SHOW_QUIET_AFTER_MS = 30_000L
private const val DOT_INTERVAL_MS = 400L
private const val DOTS = "..."
private const val THINKING_MORE_AFTER_S = 20L
private const val DEEP_THOUGHT_AFTER_S = 60L

// Inline children share the parent's progress clock and rebuild their synthetic prompt on each update.
internal fun ChatUiState.hasIndependentRunClock(): Boolean = inlineSubagentCallId == null

internal fun ChatUiState.processingStartTime(): Long? = processingStartedAt ?: processingStartTime(messages)

/** The prompt that began the current turn. Messages sent into a running turn do not begin a new one. */
internal fun turnPromptIndex(messages: List<ChatMessage>): Int =
    messages.indexOfLast { it.isUser && !it.steered && !it.queuedOffline && !isCarriedMessageId(it.id) }

internal fun processingStartTime(messages: List<ChatMessage>): Long? {
    // A remote run such as manual compaction need not add a prompt. Do not time it from
    // the last finished turn. A step can carry a completion stamp while its tool still runs.
    val prompt = turnPromptIndex(messages)
    if (prompt < 0) return null
    val reply = messages.indexOfLast { !it.isUser }
    if (reply > prompt && messages[reply].completedAt != null) {
        val liveTool =
            messages[reply].parts.any {
                it is ChatPart.Tool && (it.status == ToolStatus.PENDING || it.status == ToolStatus.RUNNING)
            }
        if (!liveTool) return null
    }
    return messages[prompt].timestamp.takeIf { it > 0L }
}

internal fun processingDotCount(animationMs: Long): Int = 1 + (animationMs / DOT_INTERVAL_MS % DOTS.length).toInt()

internal fun processingSeconds(
    start: Long,
    now: Long,
): Long = (now - start).coerceAtLeast(0L) / 1_000L

internal fun processingQuietSeconds(quietMs: Long?): Long? = quietMs?.takeIf { it >= SHOW_QUIET_AFTER_MS }?.div(1_000L)

/** The animation is local to this row. It never reports progress to the stall monitor. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatProcessingIndicator(
    sessionId: String?,
    start: Long?,
    quietDurationMs: (String?) -> Long?,
    activity: RunActivity = RunActivity.Waiting,
    outputTokens: Int = 0,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val readQuietDuration by rememberUpdatedState(quietDurationMs)
    var dotCount by remember { mutableStateOf(1) }
    var seconds by remember(sessionId, start) { mutableStateOf(start?.let { processingSeconds(it, System.currentTimeMillis()) }) }
    var quietSeconds by remember(sessionId, start) { mutableStateOf<Long?>(null) }
    LaunchedEffect(lifecycle, sessionId, start) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val origin = SystemClock.elapsedRealtime()
            while (isActive) {
                val animationMs = SystemClock.elapsedRealtime() - origin
                dotCount = processingDotCount(animationMs)
                val untilDot = DOT_INTERVAL_MS - animationMs % DOT_INTERVAL_MS
                val now = System.currentTimeMillis()
                seconds = start?.let { processingSeconds(it, now) }
                val untilSecond = 1_000L - (now - (start ?: now)).coerceAtLeast(0L) % 1_000L
                val quietMs = sessionId?.let { readQuietDuration(it) }
                quietSeconds = processingQuietSeconds(quietMs)
                val untilQuietSecond = 1_000L - (quietMs ?: 0L) % 1_000L
                delay(minOf(untilDot, untilSecond, untilQuietSecond))
            }
        }
    }

    var thinkingSeconds by remember(activity) { mutableStateOf(0L) }
    val activitySince = remember(activity) { SystemClock.elapsedRealtime() }
    LaunchedEffect(lifecycle, activity) {
        if (activity != RunActivity.Thinking) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                thinkingSeconds = (SystemClock.elapsedRealtime() - activitySince) / 1_000L
                delay(1_000L)
            }
        }
    }
    val label = activityLabel(activity, thinkingSeconds).removeSuffix("…").removeSuffix(DOTS)
    val style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum")
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text =
                buildAnnotatedString {
                    append(label)
                    append(DOTS.take(dotCount))
                    // Reserve all three positions so the time stays put as dots appear.
                    withStyle(SpanStyle(color = Color.Transparent)) { append(DOTS.drop(dotCount)) }
                    seconds?.let { append("  " + DateUtils.formatElapsedTime(it)) }
                },
            style = style,
            color = color,
        )
        if (outputTokens > 0) {
            Text(
                text = "· " + stringResource(R.string.chat_activity_tokens, formatUsageTokens(outputTokens.toLong())),
                style = style,
                color = color,
            )
        }
        quietSeconds?.let {
            Text(
                text = "· " + stringResource(R.string.chat_processing_quiet_seconds, it),
                style = style,
                color = color,
            )
        }
    }
}

@Composable
private fun activityLabel(
    activity: RunActivity,
    thinkingSeconds: Long,
): String =
    when (activity) {
        RunActivity.Waiting -> stringResource(R.string.processing)
        RunActivity.Writing -> stringResource(R.string.chat_activity_writing)
        is RunActivity.UsingTool -> stringResource(R.string.chat_activity_tool, activity.name)
        RunActivity.Thinking ->
            stringResource(
                when {
                    thinkingSeconds >= DEEP_THOUGHT_AFTER_S -> R.string.chat_activity_thinking_deep
                    thinkingSeconds >= THINKING_MORE_AFTER_S -> R.string.chat_activity_thinking_more
                    else -> R.string.thinking
                },
            )
    }
