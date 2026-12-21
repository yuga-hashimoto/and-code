package com.yugahashimoto.andcode.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.data.connection.SecureSettingsRepository
import com.yugahashimoto.andcode.feature.chat.FreeAssistMemory
import com.yugahashimoto.andcode.feature.chat.FreeAssistMemoryStore
import kotlinx.coroutines.launch

/** An OpenAI-compatible service that can be picked with one tap. */
internal data class MemoryProviderPreset(
    val name: String,
    val baseUrl: String,
)

internal val MEMORY_PROVIDER_PRESETS =
    listOf(
        MemoryProviderPreset("Groq", "https://api.groq.com/openai/v1"),
        MemoryProviderPreset("OpenRouter", "https://openrouter.ai/api/v1"),
        MemoryProviderPreset("Google Gemini", "https://generativelanguage.googleapis.com/v1beta/openai"),
        MemoryProviderPreset("Cerebras", "https://api.cerebras.ai/v1"),
        MemoryProviderPreset("Mistral", "https://api.mistral.ai/v1"),
    )

/** Splits a multi-line text field into trimmed, non-blank entries. */
internal fun linesOf(text: String): List<String> = text.lines().map { it.trim() }.filter { it.isNotEmpty() }

/** Builds a memory from the form fields; tasks are kept from [base] because the form has no editor for them. */
internal fun memoryFromForm(
    base: FreeAssistMemory,
    currentTask: String,
    summary: String,
    nextSteps: String,
    decisions: String,
): FreeAssistMemory =
    base.copy(
        currentTask = currentTask.trim(),
        summary = summary.trim(),
        nextSteps = linesOf(nextSteps),
        decisions = linesOf(decisions),
    )

/** Editable copy of the text fields of one loaded memory. */
private class MemoryFormState(
    val base: FreeAssistMemory,
) {
    var currentTask by mutableStateOf(base.currentTask)
    var summary by mutableStateOf(base.summary)
    var nextSteps by mutableStateOf(base.nextSteps.joinToString("\n"))
    var decisions by mutableStateOf(base.decisions.joinToString("\n"))

    fun toMemory(): FreeAssistMemory = memoryFromForm(base, currentTask, summary, nextSteps, decisions)
}

/**
 * Lets the user view and correct the memory that is handed to the next agent. The memory is stored
 * per project folder path, the same key the chat uses when it builds a handoff.
 */
@Composable
fun ProjectMemoryScreen(
    store: FreeAssistMemoryStore,
    settings: SecureSettingsRepository,
    onBack: () -> Unit,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val savedMessage = stringResource(R.string.freeassist_memory_saved)
    val failedMessage = stringResource(R.string.freeassist_memory_save_failed)
    val showResult: (Boolean) -> Unit = { ok ->
        scope.launch { snackbarHostState.showSnackbar(if (ok) savedMessage else failedMessage) }
    }

    SettingsScaffold(
        title = stringResource(R.string.freeassist_memory_title),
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
                    text = stringResource(R.string.freeassist_memory_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            item { AiModelSettings(settings, onSaved = { showResult(true) }) }
            item { MemoryEditor(store, showResult) }
        }
    }
}

@Composable
private fun AiModelSettings(
    settings: SecureSettingsRepository,
    onSaved: () -> Unit,
) {
    var apiUrl by remember { mutableStateOf(settings.memoryApiUrl) }
    var apiModel by remember { mutableStateOf(settings.memoryModel) }
    var apiKey by remember { mutableStateOf(settings.memoryApiKey) }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(
            text = stringResource(R.string.freeassist_model_warning),
            style = MaterialTheme.typography.bodyMedium,
        )
        ProviderPresets { preset ->
            // A key belongs to one provider: never carry it over to another address.
            val isSaved = preset.baseUrl == settings.memoryApiUrl
            apiUrl = preset.baseUrl
            apiModel = if (isSaved) settings.memoryModel else ""
            apiKey = if (isSaved) settings.memoryApiKey else ""
        }
        OutlinedTextField(
            value = apiUrl,
            onValueChange = { apiUrl = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.freeassist_model_url)) },
            singleLine = true,
        )
        OutlinedTextField(
            value = apiModel,
            onValueChange = { apiModel = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.freeassist_model_name)) },
            singleLine = true,
        )
        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.freeassist_model_key)) },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
        )
        Button(
            onClick = {
                settings.memoryApiUrl = apiUrl.trim()
                settings.memoryModel = apiModel.trim()
                settings.memoryApiKey = apiKey.trim()
                onSaved()
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.freeassist_model_save))
        }
    }
}

@Composable
private fun ProviderPresets(onPick: (MemoryProviderPreset) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        MEMORY_PROVIDER_PRESETS.forEach { preset ->
            OutlinedButton(
                onClick = { onPick(preset) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(preset.name)
            }
        }
    }
}

@Composable
private fun MemoryEditor(
    store: FreeAssistMemoryStore,
    onResult: (Boolean) -> Unit,
) {
    var projectPath by remember { mutableStateOf(store.lastProject()) }
    var form by remember { mutableStateOf<MemoryFormState?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        OutlinedTextField(
            value = projectPath,
            onValueChange = {
                projectPath = it
                form = null
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.freeassist_memory_project)) },
            singleLine = true,
        )
        OutlinedButton(
            onClick = { form = MemoryFormState(store.load(projectPath.trim())) },
            enabled = projectPath.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.freeassist_memory_load))
        }
        form?.let { current ->
            MemoryFields(current)
            Button(
                onClick = { onResult(store.save(projectPath.trim(), current.toMemory())) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.freeassist_memory_save))
            }
        }
    }
}

@Composable
private fun MemoryFields(form: MemoryFormState) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        MemoryField(form.currentTask, R.string.freeassist_memory_current_task, 1) { form.currentTask = it }
        MemoryField(form.summary, R.string.freeassist_memory_summary, 4) { form.summary = it }
        MemoryField(form.nextSteps, R.string.freeassist_memory_next_steps, 3) { form.nextSteps = it }
        MemoryField(form.decisions, R.string.freeassist_memory_decisions, 3) { form.decisions = it }
    }
}

@Composable
private fun MemoryField(
    value: String,
    labelRes: Int,
    minLines: Int,
    onValueChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(labelRes)) },
        minLines = minLines,
        maxLines = 12,
    )
}
