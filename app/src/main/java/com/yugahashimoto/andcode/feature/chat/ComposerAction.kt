package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ComposerAction(
    isRunning: Boolean,
    hasContent: Boolean,
    supportsSteering: Boolean,
    forcesQueue: Boolean,
    onSend: (SendBehavior?) -> Unit,
    onAbort: () -> Unit,
) {
    if (isRunning && !hasContent) {
        FilledIconButton(onClick = onAbort, modifier = Modifier.size(38.dp)) {
            Icon(Icons.Default.Stop, contentDescription = stringResource(R.string.stop_run))
        }
        return
    }
    var expanded by remember(isRunning, supportsSteering, forcesQueue) { mutableStateOf(false) }
    val canChoose = isRunning && !forcesQueue
    val colors = MaterialTheme.colorScheme
    Box {
        Box(
            modifier =
                Modifier.size(38.dp)
                    .clip(RoundedCornerShape(19.dp))
                    .background(if (hasContent) colors.primary else colors.onSurface.copy(alpha = 0.12f))
                    .combinedClickable(
                        enabled = hasContent,
                        role = androidx.compose.ui.semantics.Role.Button,
                        onLongClick = if (canChoose) ({ expanded = true }) else null,
                        onClick = { onSend(null) },
                    ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.AutoMirrored.Filled.Send,
                contentDescription = stringResource(R.string.send_description),
                tint = if (hasContent) colors.onPrimary else colors.onSurface.copy(alpha = 0.38f),
                modifier = Modifier.size(20.dp),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            SendBehavior.entries.filter { supportsSteering || it != SendBehavior.STEER }.forEach { mode ->
                DropdownMenuItem(
                    text = { Text(stringResource(mode.label)) },
                    onClick = {
                        expanded = false
                        onSend(mode)
                    },
                )
            }
        }
    }
}
