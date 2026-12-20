package com.yugahashimoto.andcode.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.core.api.ConfiguredProvider
import com.yugahashimoto.andcode.core.api.OpenCodeCommand
import com.yugahashimoto.andcode.core.api.OpenCodeSkill
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.local.AgentMcpConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

data class ServerInfoUiState(
    val configJson: String? = null,
    val configProviders: List<ConfiguredProvider> = emptyList(),
    val commands: List<OpenCodeCommand> = emptyList(),
    val skills: List<OpenCodeSkill> = emptyList(),
    val isLoading: Boolean = false,
    val error: String? = null,
    val configEditDraft: String? = null,
    val isSaving: Boolean = false,
    val saveSuccess: Boolean = false,
    /** False when the runtime cannot take config writes (OpenCode V2); the editor is then not offered. */
    val configEditable: Boolean = true,
    /** A config pasted to import (#824), or null while the import dialog is closed. */
    val importDraft: String? = null,
    /** What importing [importDraft] would change, once it has been read; shown for confirmation. */
    val importPlan: ConfigImportPlan? = null,
)

class ServerInfoViewModel(
    private val registry: RuntimeRegistry,
    private val invalidImportTemplate: String = "This isn't a valid config: %1\$s",
) : ViewModel() {
    private val _state = MutableStateFlow(ServerInfoUiState())
    val state: StateFlow<ServerInfoUiState> = _state.asStateFlow()
    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    init {
        refresh()
    }

    fun refresh() {
        val backend = registry.selected.value ?: return
        val editable = runCatching { registry.selected.value?.capabilities?.configEditing }.getOrNull() ?: false
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true, error = null, configEditable = editable) }
            runCatching {
                val config = backend.config()
                val providers = runCatching { backend.configProviders() }.getOrDefault(emptyList())
                val commands = runCatching { backend.commands() }.getOrDefault(emptyList())
                val skills = runCatching { backend.skills() }.getOrDefault(emptyList())
                config to Triple(providers, commands, skills)
            }.onSuccess { (config, data) ->
                val (providers, commands, skills) = data
                _state.update {
                    it.copy(
                        configJson = config.toString(),
                        configProviders = providers,
                        commands = commands,
                        skills = skills,
                        isLoading = false,
                    )
                }
            }.onFailure { e ->
                _state.update { it.copy(error = e.message, isLoading = false) }
            }
        }
    }

    fun startEditConfig() {
        if (!_state.value.configEditable) return
        _state.update { it.copy(configEditDraft = it.configJson) }
    }

    fun updateConfigDraft(value: String) {
        _state.update { it.copy(configEditDraft = value) }
    }

    fun cancelEdit() {
        _state.update { it.copy(configEditDraft = null) }
    }

    fun saveConfig() {
        val backend = registry.selected.value ?: return
        val draft = _state.value.configEditDraft ?: return
        viewModelScope.launch {
            _state.update { it.copy(isSaving = true) }
            runCatching {
                val patch = json.parseToJsonElement(draft).jsonObject
                backend.updateConfig(patch)
            }.onSuccess { result ->
                _state.update {
                    it.copy(
                        configJson = result.toString(),
                        configEditDraft = null,
                        isSaving = false,
                        saveSuccess = true,
                    )
                }
            }.onFailure { e ->
                _state.update { it.copy(error = e.message, isSaving = false) }
            }
        }
    }

    fun startImport() {
        if (!_state.value.configEditable || _state.value.isSaving) return
        _state.update { it.copy(importDraft = "", importPlan = null) }
    }

    fun updateImportDraft(value: String) {
        _state.update { it.copy(importDraft = value, importPlan = null) }
    }

    fun cancelImport() {
        // An import being saved closes the dialog itself; cancelling now would let a new draft be
        // cleared by that save.
        if (_state.value.isSaving) return
        _state.update { it.copy(importDraft = null, importPlan = null) }
    }

    /** Reads the pasted config and works out what it would change, without saving anything. */
    fun reviewImport() {
        val draft = _state.value.importDraft ?: return
        val current =
            runCatching { json.parseToJsonElement(_state.value.configJson ?: "{}").jsonObject }
                .getOrDefault(JsonObject(emptyMap()))
        ConfigImport.parse(draft)
            .onSuccess { imported ->
                _state.update { it.copy(importPlan = ConfigImport.plan(current, imported, AgentMcpConfig.BUILT_IN)) }
            }.onFailure { e ->
                _state.update { it.copy(error = invalidImportTemplate.format(e.message)) }
            }
    }

    /** Merges the reviewed import into the runtime's config. */
    fun confirmImport() {
        val backend = registry.selected.value ?: return
        val plan = _state.value.importPlan ?: return
        if (plan.patch.isEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(isSaving = true) }
            runCatching { backend.updateConfig(plan.patch) }
                .onSuccess { result ->
                    _state.update {
                        it.copy(
                            configJson = result.toString(),
                            importDraft = null,
                            importPlan = null,
                            isSaving = false,
                            saveSuccess = true,
                        )
                    }
                }.onFailure { e ->
                    _state.update { it.copy(error = e.message, isSaving = false) }
                }
        }
    }

    fun consumeSaveSuccess() {
        _state.update { it.copy(saveSuccess = false) }
    }

    fun clearError() {
        _state.update { it.copy(error = null) }
    }
}
