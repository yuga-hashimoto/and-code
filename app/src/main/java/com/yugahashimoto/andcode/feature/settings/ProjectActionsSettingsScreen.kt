package com.yugahashimoto.andcode.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.feature.actions.ProjectActionSource
import com.yugahashimoto.andcode.feature.actions.ProjectActionsParse
import com.yugahashimoto.andcode.feature.actions.ProjectActionsParser
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily
import kotlinx.coroutines.launch

/**
 * Edits the project actions that apply to every project (issue #469).
 *
 * The list is the same JSON a project's `.and-code/actions.json` holds, so one format is documented
 * and an action can be moved between the two by copying it. Text that does not parse cannot be
 * saved, so the Tools panel never has to guess what a broken global list meant.
 */
@Composable
fun ProjectActionsSettingsScreen(
    savedJson: String,
    onSave: (String) -> Unit,
    onBack: () -> Unit,
) {
    var draft by rememberSaveable(savedJson) { mutableStateOf(savedJson) }
    val valid = remember(draft) { ProjectActionsParser.parse(draft, ProjectActionSource.GLOBAL) is ProjectActionsParse.Parsed }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val savedMessage = stringResource(R.string.project_actions_settings_saved)

    SettingsScaffold(
        title = stringResource(R.string.project_actions_settings_title),
        onBack = onBack,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Text(
                    text = stringResource(R.string.project_actions_settings_description, ProjectActionsParser.FILE_RELATIVE_PATH),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            item {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp).testTag("project-actions-json"),
                    label = { Text(stringResource(R.string.project_actions_settings_label)) },
                    placeholder = { Text(EXAMPLE, fontFamily = CodeFontFamily) },
                    textStyle = TextStyle(fontFamily = CodeFontFamily),
                    isError = !valid,
                    supportingText =
                        if (valid) {
                            null
                        } else {
                            { Text(stringResource(R.string.project_actions_settings_invalid)) }
                        },
                    minLines = 8,
                    maxLines = 20,
                )
            }
            item {
                Button(
                    onClick = {
                        onSave(draft)
                        scope.launch { snackbarHostState.showSnackbar(savedMessage) }
                    },
                    enabled = valid && draft != savedJson,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.project_actions_settings_save))
                }
            }
        }
    }
}

private const val EXAMPLE = """{"actions": [
  {"label": "Pull", "command": "git pull --ff-only"},
  {"label": "Test", "command": "npm test"}
]}"""
