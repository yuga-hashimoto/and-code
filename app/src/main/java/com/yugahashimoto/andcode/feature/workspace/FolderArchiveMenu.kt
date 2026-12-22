package com.yugahashimoto.andcode.feature.workspace

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R

/** What the Files tab's folder menu calls. Only given for a runtime whose files are on this device. */
class ExplorerArchiveActions(
    val export: (directory: String, output: Uri) -> Unit,
    val import: (directory: String, name: String, input: Uri) -> Unit,
    val dismissStatus: () -> Unit,
)

private val ZIP_TYPES = arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")

/** The menu beside the current folder's path: export it as a ZIP, or import one into it. */
@Suppress("LongMethod")
@Composable
internal fun FolderArchiveMenu(
    directory: String,
    status: ArchiveStatus?,
    actions: ExplorerArchiveActions,
) {
    val context = LocalContext.current
    ArchiveStatusToast(status, actions.dismissStatus)
    // Saved, so the choice still lands if the activity is recreated while the system picker is open.
    var chosenDirectory by rememberSaveable { mutableStateOf(directory) }
    val exportLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri != null) actions.export(chosenDirectory, uri)
        }
    val importLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) actions.import(chosenDirectory, displayName(context, uri), uri)
        }
    if (status == ArchiveStatus.Exporting || status == ArchiveStatus.Importing) {
        CircularProgressIndicator(modifier = Modifier.size(24.dp))
        return
    }
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.folder_actions))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            // The root holds the whole Linux system, which is not a project to back up.
            if (directory != WorkspaceFolders.GUEST_ROOT) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.folder_export_zip)) },
                    onClick = {
                        expanded = false
                        chosenDirectory = directory
                        runCatching { exportLauncher.launch("${directory.substringAfterLast('/')}.zip") }
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.folder_import_zip)) },
                onClick = {
                    expanded = false
                    chosenDirectory = directory
                    runCatching { importLauncher.launch(ZIP_TYPES) }
                },
            )
        }
    }
}

@Composable
private fun ArchiveStatusToast(
    status: ArchiveStatus?,
    dismiss: () -> Unit,
) {
    val message =
        when (status) {
            is ArchiveStatus.Exported ->
                if (status.skipped == 0) {
                    stringResource(R.string.folder_exported)
                } else {
                    stringResource(R.string.folder_exported_skipped, status.skipped)
                }
            is ArchiveStatus.Imported -> stringResource(R.string.folder_imported, status.folder)
            ArchiveStatus.Failed -> stringResource(R.string.folder_archive_failed)
            ArchiveStatus.Exporting, ArchiveStatus.Importing, null -> null
        }
    val context = LocalContext.current
    LaunchedEffect(status) {
        if (message != null) {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            dismiss()
        }
    }
}

private fun displayName(
    context: Context,
    uri: Uri,
): String =
    runCatching {
        context.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull() ?: uri.lastPathSegment.orEmpty()
