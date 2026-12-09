package com.yugahashimoto.andcode.feature.workspace

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.OpenCodeFileNode
import kotlinx.coroutines.launch
import java.io.File

/**
 * What the Files tab can do with a file besides opening it. Only given for a runtime whose files are
 * on this device; a remote OpenCode server has no way to hand over a file's bytes or delete one.
 */
class ExplorerFileActions(
    val localFile: suspend (OpenCodeFileNode) -> File?,
    val delete: (OpenCodeFileNode) -> Unit,
)

enum class FileAction { SHARE, SAVE, DELETE }

/** The action picked from a row's menu, waiting for [FileActionsHost] to carry it out. */
@Stable
class FileActionState {
    var pending by mutableStateOf<Pair<OpenCodeFileNode, FileAction>?>(null)
}

/** The menu at the end of a file's row: Share, Save to device and Delete. */
@Composable
internal fun FileActionMenu(onAction: (FileAction) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.file_actions))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            FileActionItem(R.string.file_action_share, Icons.Default.Share) {
                expanded = false
                onAction(FileAction.SHARE)
            }
            FileActionItem(R.string.file_action_save, Icons.Default.Download) {
                expanded = false
                onAction(FileAction.SAVE)
            }
            FileActionItem(R.string.delete, Icons.Default.Delete) {
                expanded = false
                onAction(FileAction.DELETE)
            }
        }
    }
}

@Composable
private fun FileActionItem(
    @StringRes label: Int,
    icon: ImageVector,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        text = { Text(stringResource(label)) },
        leadingIcon = { Icon(icon, contentDescription = null) },
        onClick = onClick,
    )
}

/**
 * Carries out the action in [state]: the share sheet, the system's save dialog, or a confirmation
 * before deleting. It draws only that dialog, so it can sit next to the list.
 */
@Composable
internal fun FileActionsHost(
    actions: ExplorerFileActions,
    state: FileActionState,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // A path rather than the file, so the save still lands if the activity is recreated while the
    // system's save dialog is open.
    var savingPath by rememberSaveable { mutableStateOf<String?>(null) }
    val saveLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(WorkspaceFileExport.SAVE_MIME_TYPE)) { uri ->
            val file = savingPath?.let(::File)
            savingPath = null
            if (uri != null && file != null) {
                scope.launch {
                    val saved = WorkspaceFileExport.saveTo(context, file, uri)
                    context.toast(if (saved) R.string.file_saved else R.string.file_save_failed)
                }
            }
        }
    val request = state.pending
    LaunchedEffect(request) {
        val (node, action) = request ?: return@LaunchedEffect
        if (action == FileAction.DELETE) return@LaunchedEffect
        // Cleared only at the end: clearing it first would change this effect's key and cancel it
        // before the file is found.
        val file = actions.localFile(node)
        when {
            file == null -> context.toast(R.string.file_unavailable)
            action == FileAction.SHARE ->
                runCatching { context.startActivity(WorkspaceFileExport.shareIntent(context, file)) }
                    .onFailure { context.toast(R.string.file_share_failed) }
            else -> {
                savingPath = file.path
                runCatching { saveLauncher.launch(file.name) }.onFailure {
                    savingPath = null
                    context.toast(R.string.file_save_failed)
                }
            }
        }
        state.pending = null
    }
    val deleting = request?.takeIf { it.second == FileAction.DELETE }?.first ?: return
    AlertDialog(
        onDismissRequest = { state.pending = null },
        title = { Text(stringResource(R.string.file_delete_title, deleting.name)) },
        text = { Text(stringResource(R.string.file_delete_message)) },
        confirmButton = {
            TextButton(
                onClick = {
                    state.pending = null
                    actions.delete(deleting)
                },
            ) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { state.pending = null }) { Text(stringResource(R.string.cancel)) } },
    )
}

private fun Context.toast(
    @StringRes message: Int,
) {
    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
