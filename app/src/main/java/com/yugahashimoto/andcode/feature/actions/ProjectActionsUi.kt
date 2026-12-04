package com.yugahashimoto.andcode.feature.actions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.local.ProjectActionOutcome
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily

/** The trust and confirm dialogs and the output sheet for project actions, drawn over the chat. */
@Composable
fun ProjectActionsOverlay(
    state: ProjectActionsUiState,
    viewModel: ProjectActionsViewModel,
) {
    when (val prompt = state.prompt) {
        is ProjectActionPrompt.Trust ->
            ProjectActionTrustDialog(prompt, onAccept = viewModel::acceptTrust, onDismiss = viewModel::dismissPrompt)
        is ProjectActionPrompt.Confirm ->
            ProjectActionConfirmDialog(prompt, onConfirm = viewModel::confirm, onDismiss = viewModel::dismissPrompt)
        null -> Unit
    }
    state.run?.let { run -> ProjectActionRunSheet(run, onStop = viewModel::stop, onDismiss = viewModel::dismissRun) }
}

@Composable
private fun ProjectActionTrustDialog(
    prompt: ProjectActionPrompt.Trust,
    onAccept: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scroll = rememberScrollState()
    // A list taller than the dialog hid its last commands below the fold with nothing to say so; on
    // re-trust after an edit, that was often the command just added. Trusting is enabled only once
    // the list has been seen to the end. maxValue is Int.MAX_VALUE until the first layout.
    val atEnd by remember { derivedStateOf { scroll.maxValue != Int.MAX_VALUE && !scroll.canScrollForward } }
    var seenAll by remember(prompt) { mutableStateOf(false) }
    LaunchedEffect(atEnd) { if (atEnd) seenAll = true }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.project_actions_trust_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(
                    modifier = Modifier.heightIn(max = 360.dp).verticalScroll(scroll),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        stringResource(
                            R.string.project_actions_trust_body,
                            ProjectActionsParser.FILE_RELATIVE_PATH,
                            ProjectActionCommand.projectName(prompt.projectPath),
                        ),
                    )
                    // Every command the file holds, as written: trusting is for the whole file.
                    prompt.commands.forEach { action ->
                        Column {
                            Text(action.label, style = MaterialTheme.typography.labelLarge)
                            CommandText(action.command)
                        }
                    }
                }
                if (!seenAll) {
                    Text(
                        stringResource(R.string.project_actions_trust_scroll_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onAccept, enabled = seenAll, modifier = Modifier.testTag("project-action-trust")) {
                Text(stringResource(R.string.project_actions_trust_accept))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun ProjectActionConfirmDialog(
    prompt: ProjectActionPrompt.Confirm,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.project_actions_confirm_title, prompt.action.label)) },
        text = { CommandText(prompt.command) },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("project-action-confirm")) {
                Text(stringResource(R.string.project_actions_run))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/**
 * The output of a running or finished action, newest at the bottom, with the exit code once it ends.
 * A running command cannot be swiped away, only stopped: closing the sheet would otherwise leave a
 * build running with no way back to it.
 */
@Composable
private fun ProjectActionRunSheet(
    run: ProjectActionRunState,
    onStop: () -> Unit,
    onDismiss: () -> Unit,
) {
    val running by rememberUpdatedState(run.status == ProjectActionRunStatus.Running)
    val sheetState =
        rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            confirmValueChange = { target -> !running || target != SheetValue.Hidden },
        )
    val scroll = rememberScrollState()
    // Follows the output like a terminal does. Keyed on the text, not its length: once the output
    // reaches its cap the oldest part is dropped and the length stops changing.
    LaunchedEffect(run.output) { scroll.animateScrollTo(scroll.maxValue) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !running),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(run.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            CommandText(run.command)
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                SelectionContainer(
                    modifier = Modifier.heightIn(min = 120.dp, max = 420.dp).verticalScroll(scroll).padding(12.dp),
                ) {
                    Text(
                        text =
                            when {
                                run.output.isNotEmpty() -> run.output
                                run.status == ProjectActionRunStatus.Running -> ""
                                else -> stringResource(R.string.project_actions_no_output)
                            },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = CodeFontFamily,
                        modifier = Modifier.testTag("project-action-output"),
                    )
                }
            }
            if (run.truncated) {
                Text(
                    stringResource(R.string.project_actions_truncated),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (run.status == ProjectActionRunStatus.Running) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                }
                Text(
                    text = statusText(run.status),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f).testTag("project-action-status"),
                )
                if (run.status == ProjectActionRunStatus.Running) {
                    OutlinedButton(onClick = onStop) { Text(stringResource(R.string.project_actions_stop)) }
                } else {
                    Button(onClick = onDismiss) { Text(stringResource(R.string.project_actions_close)) }
                }
            }
            Spacer(Modifier.size(16.dp))
        }
    }
}

@Composable
private fun statusText(status: ProjectActionRunStatus): String =
    when (status) {
        ProjectActionRunStatus.Running -> stringResource(R.string.project_actions_running)
        ProjectActionRunStatus.Stopped -> stringResource(R.string.project_actions_stopped)
        is ProjectActionRunStatus.Finished ->
            when (val outcome = status.outcome) {
                is ProjectActionOutcome.Exited -> stringResource(R.string.project_actions_exit_code, outcome.exitCode)
                // The text names the limit: ProjectActionRunner.DEFAULT_TIMEOUT_MILLIS, keep the two in step.
                ProjectActionOutcome.TimedOut -> stringResource(R.string.project_actions_timed_out)
                ProjectActionOutcome.NotInstalled -> stringResource(R.string.project_actions_not_installed)
                is ProjectActionOutcome.StartFailed ->
                    stringResource(R.string.project_actions_start_failed, outcome.detail.orEmpty())
            }
    }

@Composable
private fun CommandText(command: String) {
    Text(
        text = command,
        style = MaterialTheme.typography.bodySmall,
        fontFamily = CodeFontFamily,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
