package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.ui.theme.AndCodeTheme

private const val MAX_VISIBLE_QUEUED_MESSAGES = 3

@Composable
internal fun QueuedMessagesBar(
    queuedMessages: List<QueuedMessageUi>,
    onCancel: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val visibleMessages = queuedMessages.take(MAX_VISIBLE_QUEUED_MESSAGES)
    val overflowCount = (queuedMessages.size - visibleMessages.size).coerceAtLeast(0)
    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .testTag("queued-messages-bar"),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Schedule,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = stringResource(R.string.queued_messages_header, queuedMessages.size),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.height(4.dp))
            visibleMessages.forEachIndexed { index, item ->
                if (index > 0) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    )
                }
                QueuedMessageRow(item, index, onCancel)
            }
            if (overflowCount > 0) {
                Text(
                    text = stringResource(R.string.queued_messages_more, overflowCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun QueuedMessageRow(
    item: QueuedMessageUi,
    index: Int,
    onCancel: (String) -> Unit,
) {
    val preview =
        item.text
            .replace('\n', ' ')
            .trim()
            .ifEmpty { stringResource(R.string.queued_message_attachment_fallback) }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "${index + 1}. $preview",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color =
                if (index == 0) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
        )
        IconButton(
            onClick = { onCancel(item.id) },
            modifier =
                Modifier
                    .size(32.dp)
                    .testTag("cancel-queued-message-${item.id}"),
        ) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = stringResource(R.string.cd_cancel_queued_message),
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Preview(showBackground = true, widthDp = 360)
@Composable
internal fun ChatHomeScreenQueuedPreview() {
    AndCodeTheme {
        ChatHomeScreen(
            state =
                ChatUiState(
                    backendName = "Antigravity",
                    isConnected = true,
                    isRunning = true,
                    queuedMessages =
                        listOf(
                            QueuedMessageUi("q1", "Fix the layout so the stop button stays visible"),
                            QueuedMessageUi("q2", "Run the tests to verify"),
                        ),
                ),
            providers = emptyList(),
            agents = emptyList(),
            selectedProviderId = null,
            selectedModelId = null,
            selectedAgentId = null,
            runtimeTargets = emptyList(),
            selectedRuntimeId = null,
            forcesQueue = true,
            onSelectRuntime = {},
            onSelectModel = { _, _ -> },
            onSelectAgent = {},
            onSelectQuestionAnswer = { _, _, _ -> },
            onSubmitQuestion = {},
            onSendMessage = {},
            onPermission = { _, _, _ -> },
            onAbort = {},
            onMic = {},
            onNewChat = {},
            onOpenLocalSetup = {},
            onOpenRemoteSetup = {},
            onOpenDrawer = {},
        )
    }
}
