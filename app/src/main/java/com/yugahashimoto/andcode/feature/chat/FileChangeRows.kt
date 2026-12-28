package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.local.RUNTIME_STOPPED_TOOL_MESSAGE
import com.yugahashimoto.andcode.ui.components.RunningSpinner
import com.yugahashimoto.andcode.ui.theme.AppShapes
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily
import com.yugahashimoto.andcode.ui.theme.LocalThemeColors
import com.yugahashimoto.andcode.ui.theme.Spacing

/** At most this many files show as rows; a line under them counts the rest. */
internal const val MAX_FILE_ROWS = 8

/**
 * The files one tool call wrote, edited or deleted, a line each (#1032): the file's name, what was
 * done to it, the lines added and removed where the call says, and the call's state. Tapping opens
 * the call's detail, as the collapsed activity row does.
 */
@Composable
fun FileChangeRows(
    part: ChatPart.Tool?,
    changes: List<FileChange>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().testTag("file-change-rows"),
        shape = AppShapes.md,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Column {
            // A patch can touch hundreds of files; the rest are in the detail the row opens.
            changes.take(MAX_FILE_ROWS).forEachIndexed { index, change ->
                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                FileChangeLine(change, status = part?.status, stopped = part?.error == RUNTIME_STOPPED_TOOL_MESSAGE)
            }
            if (changes.size > MAX_FILE_ROWS) {
                Text(
                    text = stringResource(R.string.chat_file_more, changes.size - MAX_FILE_ROWS),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.md, vertical = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun FileChangeLine(
    change: FileChange,
    status: ToolStatus?,
    stopped: Boolean,
) {
    val running = status == ToolStatus.RUNNING || status == ToolStatus.PENDING
    val failed = status == ToolStatus.ERROR && !stopped
    Row(
        modifier = Modifier.padding(horizontal = Spacing.md, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            when (change.op) {
                FileOp.WROTE -> Icons.Default.Description
                FileOp.EDITED -> Icons.Default.Edit
                FileOp.DELETED -> Icons.Default.Delete
            },
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = change.name,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = CodeFontFamily,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Text(
            text = stringResource(change.op.labelRes()),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.weight(1f),
        )
        change.added?.let { LineCount("+$it", LocalThemeColors.current.success) }
        change.removed?.let { LineCount("−$it", MaterialTheme.colorScheme.error) }
        when {
            running -> RunningSpinner(color = MaterialTheme.colorScheme.primary)
            // The runtime ended before the call finished, so the change may not have happened (#1016).
            stopped -> ToolStatusChip(ToolStatus.ERROR, stopped = true)
            failed ->
                Icon(
                    Icons.Default.ErrorOutline,
                    contentDescription = stringResource(R.string.tool_status_error),
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(16.dp),
                )
        }
    }
}

@Composable
private fun LineCount(
    text: String,
    color: Color,
) {
    Text(text, style = MaterialTheme.typography.labelSmall, fontFamily = CodeFontFamily, color = color)
}

private fun FileOp.labelRes(): Int =
    when (this) {
        FileOp.WROTE -> R.string.chat_file_wrote
        FileOp.EDITED -> R.string.chat_file_edited
        FileOp.DELETED -> R.string.chat_file_deleted
    }
