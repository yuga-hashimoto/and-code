package com.yugahashimoto.andcode.feature.usage

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.feature.chat.formatUsageTokens
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily
import com.yugahashimoto.andcode.ui.theme.Spacing

/** The top chats, each with its sub-chats folded under it; [open] holds the keys of the chats whose sub-chats are shown. */
internal fun LazyListScope.topChats(
    report: UsageReport,
    open: List<String>,
    onToggle: (String) -> Unit,
    onOpenChat: (ChatUsageRow) -> Unit,
) {
    items(report.topChats, key = { it.key }) { row ->
        ChatFamily(
            row = row,
            total = report.totals.tokens,
            open = row.key in open,
            onToggle = { onToggle(row.key) },
            onOpenChat = onOpenChat,
        )
    }
}

internal fun List<String>.toggled(key: String): List<String> = if (key in this) this - key else this + key

/**
 * A main chat with its sub-chats folded under one row (#983): the chat shows its own use, and the
 * row shows how many sub-chats there are and what they used together, closed until it is tapped.
 */
@Composable
private fun ChatFamily(
    row: ChatUsageRow,
    total: Long,
    open: Boolean,
    onToggle: () -> Unit,
    onOpenChat: (ChatUsageRow) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        ChatRow(row, total, onClick = { onOpenChat(row) })
        if (row.subchats.isNotEmpty()) {
            SubchatsRow(row, open, onToggle)
            if (open) {
                row.subchats.forEach { subchat ->
                    key(subchat.key) {
                        ChatRow(subchat, total, onClick = { onOpenChat(subchat) }, modifier = Modifier.padding(start = Spacing.lg))
                    }
                }
            }
        }
    }
}

@Composable
private fun SubchatsRow(
    row: ChatUsageRow,
    open: Boolean,
    onToggle: () -> Unit,
) {
    val state = stringResource(if (open) R.string.state_expanded else R.string.state_collapsed)
    Surface(
        onClick = onToggle,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(start = Spacing.lg)
                .semantics {
                    role = Role.Button
                    stateDescription = state
                },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            Icon(
                Icons.Default.Hub,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            Text(
                pluralStringResource(R.plurals.usage_subchats, row.subchats.size, row.subchats.size),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            Text(formatUsageTokens(row.subchatTotals.tokens), style = MaterialTheme.typography.bodySmall, fontFamily = CodeFontFamily)
            Icon(
                if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
