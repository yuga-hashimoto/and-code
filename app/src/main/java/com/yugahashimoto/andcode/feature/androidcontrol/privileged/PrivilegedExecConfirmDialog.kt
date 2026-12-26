package com.yugahashimoto.andcode.feature.androidcontrol.privileged

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily

/**
 * Per-call confirmation dialog for privileged commands (`android_su_exec` and `android_termux_exec`).
 *
 * Always shows the complete command verbatim in a scrollable monospace block and never honors
 * `autoAcceptPermissions`. Dismissing the dialog denies execution.
 */
@Composable
fun PrivilegedExecConfirmDialog(
    prompt: PrivilegedExecPrompt,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
) {
    val titleRes =
        when {
            prompt.source == PrivilegedExecSource.SU -> R.string.privileged_confirm_root_title
            prompt.invokesRootInTermux -> R.string.privileged_confirm_termux_root_title
            else -> R.string.privileged_confirm_termux_title
        }
    val warningRes =
        when {
            prompt.source == PrivilegedExecSource.SU -> R.string.privileged_confirm_root_warning
            prompt.invokesRootInTermux -> R.string.privileged_confirm_termux_root_warning
            else -> R.string.privileged_confirm_termux_warning
        }

    val confirmButtonRes =
        if (prompt.grantsSessionOnApprove) {
            R.string.privileged_confirm_allow_session
        } else {
            R.string.privileged_confirm_allow_once
        }

    AlertDialog(
        onDismissRequest = onDeny,
        title = { Text(stringResource(titleRes)) },
        text = { PrivilegedExecDialogBody(prompt = prompt, warningRes = warningRes) },
        confirmButton = {
            Button(onClick = onAllow) {
                Text(stringResource(confirmButtonRes))
            }
        },
        dismissButton = {
            TextButton(onClick = onDeny) {
                Text(stringResource(R.string.privileged_confirm_deny))
            }
        },
    )
}

@Composable
private fun PrivilegedExecDialogBody(
    prompt: PrivilegedExecPrompt,
    @StringRes warningRes: Int,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = stringResource(warningRes),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        prompt.destructiveCategory?.let { category ->
            Text(
                text =
                    stringResource(
                        R.string.privileged_confirm_destructive_reason,
                        stringResource(destructiveCategoryLabelRes(category)),
                    ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = prompt.command,
                fontFamily = CodeFontFamily,
                style = MaterialTheme.typography.bodySmall,
                modifier =
                    Modifier
                        .heightIn(max = 220.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(10.dp),
            )
        }
        prompt.workingDirectory?.let { cwd ->
            Text(
                text = stringResource(R.string.privileged_confirm_cwd, cwd),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = stringResource(R.string.privileged_confirm_timeout, prompt.timeoutSeconds),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@StringRes
private fun destructiveCategoryLabelRes(category: DestructiveRootCategory): Int =
    when (category) {
        DestructiveRootCategory.FILE_DELETION -> R.string.privileged_destructive_file_deletion
        DestructiveRootCategory.FILE_MODIFICATION -> R.string.privileged_destructive_file_modification
        DestructiveRootCategory.OUTPUT_REDIRECTION -> R.string.privileged_destructive_output_redirection
        DestructiveRootCategory.FILESYSTEM_MOUNT -> R.string.privileged_destructive_filesystem_mount
        DestructiveRootCategory.PERMISSION_SELINUX -> R.string.privileged_destructive_permission_selinux
        DestructiveRootCategory.ANDROID_SYSTEM_MUTATION -> R.string.privileged_destructive_android_system_mutation
        DestructiveRootCategory.LOW_LEVEL_CONTROL -> R.string.privileged_destructive_low_level_control
        DestructiveRootCategory.DYNAMIC_EXECUTION -> R.string.privileged_destructive_dynamic_execution
    }
