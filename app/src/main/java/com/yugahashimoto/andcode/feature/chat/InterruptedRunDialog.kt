package com.yugahashimoto.andcode.feature.chat

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R

/** The sentence naming why Android closed the app, or null when the reason is unknown. */
@StringRes
fun interruptedRunReasonText(reason: ProcessExitReason?): Int? =
    when (reason) {
        ProcessExitReason.LOW_MEMORY -> R.string.interrupted_run_reason_low_memory
        ProcessExitReason.KILLED_BY_SYSTEM -> R.string.interrupted_run_reason_killed
        ProcessExitReason.CRASH -> R.string.interrupted_run_reason_crash
        ProcessExitReason.NOT_RESPONDING -> R.string.interrupted_run_reason_not_responding
        ProcessExitReason.USER_STOPPED, ProcessExitReason.OTHER, null -> null
    }

@Composable
fun InterruptedRunDialog(
    notice: InterruptedRunNotice,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.Info, contentDescription = null) },
        title = { Text(stringResource(R.string.interrupted_run_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.interrupted_run_body))
                interruptedRunReasonText(notice.reason)?.let { reason ->
                    Text(stringResource(reason), style = MaterialTheme.typography.bodyMedium)
                }
                Text(
                    text = stringResource(R.string.interrupted_run_tip),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.interrupted_run_ok)) }
        },
    )
}
