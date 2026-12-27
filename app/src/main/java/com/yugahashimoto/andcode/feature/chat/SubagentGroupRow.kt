package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R

/** One row for many sub-agent runs, "52 sub-agents · 1 running", that opens to their cards. */
@Composable
internal fun SubagentGroupRow(
    group: TimelineEntry.SubagentGroup,
    open: Boolean,
    onToggle: () -> Unit,
    onOpenSubagent: (SubagentMeta) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val count = pluralStringResource(R.plurals.subagent_group_count, group.runs.size, group.runs.size)
        val label = if (group.running > 0) stringResource(R.string.subagent_group_running, count, group.running) else count
        Surface(
            onClick = onToggle,
            modifier = Modifier.fillMaxWidth().testTag("chat-subagent-group"),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    Icons.Default.Hub,
                    contentDescription = null,
                    tint = if (group.running > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = stringResource(R.string.cd_expand_collapse),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        if (open) {
            group.runs.forEach { run ->
                key(run.id) { SubagentCard(meta = run.meta, onOpen = { onOpenSubagent(run.meta) }) }
            }
        }
    }
}

/** Keeps which groups are open, per chat, across a trip to another screen or a rotation. */
internal val OpenGroupsSaver: Saver<SnapshotStateMap<String, Set<String>>, Any> =
    listSaver(
        save = { groups -> groups.flatMap { (chat, ids) -> ids.map { id -> "$chat\n$id" } } },
        restore = { saved ->
            mutableStateMapOf<String, Set<String>>().apply {
                saved.groupBy({ it.substringBefore('\n') }, { it.substringAfter('\n') }).forEach { (chat, ids) -> put(chat, ids.toSet()) }
            }
        },
    )
