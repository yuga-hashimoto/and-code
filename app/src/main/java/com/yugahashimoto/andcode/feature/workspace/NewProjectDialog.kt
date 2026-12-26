package com.yugahashimoto.andcode.feature.workspace

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import com.yugahashimoto.andcode.R

/**
 * Names a new, empty project (#917). The folder it will get in the workspace is shown under the
 * field as the user types, and a folder that is already there is reported in place instead of the
 * dialog closing on nothing.
 */
@Composable
internal fun NewProjectDialog(
    onCreate: (String) -> NewProjectResult,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var failure by remember { mutableStateOf<NewProjectResult?>(null) }
    val folder = WorkspaceFolders.projectFolderName(name)
    val create: () -> Unit = {
        val result = onCreate(name)
        if (result == NewProjectResult.CREATED) {
            onDismiss()
        } else {
            failure = result
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.workspace_new_project_title)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = {
                    name = it
                    failure = null
                },
                label = { Text(stringResource(R.string.workspace_new_project_name)) },
                singleLine = true,
                isError = failure != null,
                supportingText = { Text(newProjectHint(folder, failure)) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth().testTag("new-project-name"),
            )
        },
        confirmButton = {
            Button(onClick = create, enabled = folder != null, modifier = Modifier.testTag("new-project-create")) {
                Text(stringResource(R.string.workspace_new_project_create))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun newProjectHint(
    folder: String?,
    failure: NewProjectResult?,
): String =
    when {
        folder == null -> ""
        failure == NewProjectResult.EXISTS -> stringResource(R.string.workspace_new_project_exists, folder)
        failure == NewProjectResult.FAILED -> stringResource(R.string.workspace_new_project_failed)
        else -> stringResource(R.string.workspace_new_project_path, WorkspaceFolders.childOf(WorkspaceFolders.WORKSPACE_ROOT, folder))
    }
