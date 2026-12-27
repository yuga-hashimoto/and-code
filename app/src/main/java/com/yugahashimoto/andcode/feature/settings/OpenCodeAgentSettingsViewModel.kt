package com.yugahashimoto.andcode.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeOperationResult
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeUpdateCheck
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class OpenCodeAgentUiState(
    val status: LocalRuntimeStatus = LocalRuntimeStatus.NotInstalled,
    val updateCheck: LocalRuntimeUpdateCheck? = null,
    val rollbackVersion: String? = null,
    val lastOperation: LocalRuntimeOperationResult? = null,
    val freeBytes: Long = 0L,
    val isCheckingUpdate: Boolean = false,
    val showUpdateConfirmation: Boolean = false,
    val showRollbackConfirmation: Boolean = false,
    val updateError: String? = null,
    val error: String? = null,
    /** The model the sub-agents run on, or null for the chat's own model (#929). */
    val subagentModel: String? = null,
    /** The models to pick from; null until the picker has loaded them. */
    val subagentModelChoices: List<SubagentModelChoice>? = null,
    val showSubagentModelPicker: Boolean = false,
) {
    /** True while an operation owns the runtime, so no other action may be dispatched. */
    val busy: Boolean
        get() =
            status is LocalRuntimeStatus.Installing ||
                status is LocalRuntimeStatus.Updating

    val installed: Boolean
        get() = status !is LocalRuntimeStatus.NotInstalled && status !is LocalRuntimeStatus.UnsupportedAbi

    val version: String?
        get() =
            when (val current = status) {
                is LocalRuntimeStatus.Ready -> current.version
                is LocalRuntimeStatus.Updating -> current.currentVersion
                else -> null
            }
}

/**
 * Drives the OpenCode agent settings screen.
 *
 * OpenCode runs on-demand over ACP stdio with no persistent local HTTP server or port, so this
 * screen focuses on installation status, release updates, rollback, providers, and MCP servers.
 */
class OpenCodeAgentSettingsViewModel(
    runtimeState: StateFlow<LocalRuntimeStatus>,
    lastOperationState: StateFlow<LocalRuntimeOperationResult?>,
    private val updateCheckProvider: suspend () -> Result<LocalRuntimeUpdateCheck>,
    private val rollbackVersionProvider: suspend () -> String?,
    private val freeBytesProvider: () -> Long,
    private val updateAction: () -> Unit,
    private val rollbackAction: () -> Unit,
    private val getString: (Int) -> String,
    private val subagentModels: SubagentModelStore? = null,
) : ViewModel() {
    private val mutableState =
        MutableStateFlow(
            OpenCodeAgentUiState(
                status = runtimeState.value,
                lastOperation = lastOperationState.value,
            ),
        )
    val state: StateFlow<OpenCodeAgentUiState> = mutableState.asStateFlow()

    init {
        refresh()
        viewModelScope.launch {
            runtimeState.collect { status ->
                val settled = mutableState.value.busy && status.isTerminal()
                mutableState.update { it.copy(status = status) }
                if (settled) refresh()
            }
        }
        viewModelScope.launch {
            lastOperationState.collect { operation ->
                mutableState.update { it.copy(lastOperation = operation) }
            }
        }
    }

    fun refresh() {
        viewModelScope.launch {
            val rollbackVersion = runCatching { rollbackVersionProvider() }.getOrNull()
            val freeBytes = runCatching { freeBytesProvider() }.getOrDefault(0L)
            mutableState.update {
                it.copy(rollbackVersion = rollbackVersion, freeBytes = freeBytes.coerceAtLeast(0L))
            }
            val subagentModel = runCatching { subagentModels?.current() }.getOrNull()
            mutableState.update { it.copy(subagentModel = subagentModel) }
        }
        checkForUpdate()
    }

    fun openSubagentModelPicker() {
        val store = subagentModels ?: return
        mutableState.update { it.copy(showSubagentModelPicker = true, subagentModelChoices = null) }
        viewModelScope.launch {
            val choices = runCatching { store.choices() }.getOrDefault(emptyList())
            mutableState.update { it.copy(subagentModelChoices = choices) }
        }
    }

    fun dismissSubagentModelPicker() {
        mutableState.update { it.copy(showSubagentModelPicker = false) }
    }

    fun chooseSubagentModel(model: String?) {
        val store = subagentModels ?: return
        mutableState.update { it.copy(showSubagentModelPicker = false) }
        viewModelScope.launch {
            runCatching { store.set(model) }
                .onSuccess { mutableState.update { it.copy(subagentModel = model, error = null) } }
                .onFailure { error -> mutableState.update { it.copy(error = error.messageOr(R.string.subagent_model_save_failed)) } }
        }
    }

    fun checkForUpdate() {
        if (mutableState.value.isCheckingUpdate) return
        mutableState.update { it.copy(isCheckingUpdate = true, updateError = null) }
        viewModelScope.launch {
            runCatching { updateCheckProvider() }
                .getOrElse { Result.failure(it) }
                .onSuccess { check ->
                    mutableState.update {
                        it.copy(updateCheck = check, isCheckingUpdate = false, updateError = null)
                    }
                }.onFailure { error ->
                    mutableState.update {
                        it.copy(
                            isCheckingUpdate = false,
                            updateError = error.messageOr(R.string.runtime_update_check_failed),
                        )
                    }
                }
        }
    }

    fun requestUpdate() {
        if (mutableState.value.updateCheck !is LocalRuntimeUpdateCheck.Available) return
        if (mutableState.value.busy) return
        mutableState.update { it.copy(showUpdateConfirmation = true) }
    }

    fun dismissUpdate() {
        mutableState.update { it.copy(showUpdateConfirmation = false) }
    }

    fun confirmUpdate() {
        mutableState.update { it.copy(showUpdateConfirmation = false, error = null) }
        dispatch(R.string.runtime_update_start_failed, updateAction)
    }

    fun requestRollback() {
        if (mutableState.value.rollbackVersion.isNullOrBlank()) return
        if (mutableState.value.busy) return
        mutableState.update { it.copy(showRollbackConfirmation = true) }
    }

    fun dismissRollback() {
        mutableState.update { it.copy(showRollbackConfirmation = false) }
    }

    fun confirmRollback() {
        mutableState.update { it.copy(showRollbackConfirmation = false, error = null) }
        dispatch(R.string.runtime_rollback_start_failed, rollbackAction)
    }

    private fun dispatch(
        fallbackMessageRes: Int,
        action: () -> Unit,
    ) {
        runCatching(action).onFailure { error ->
            mutableState.update { it.copy(error = error.messageOr(fallbackMessageRes)) }
        }
    }

    private fun Throwable.messageOr(fallbackRes: Int): String = message?.takeIf(String::isNotBlank) ?: getString(fallbackRes)
}

private fun LocalRuntimeStatus.isTerminal(): Boolean =
    this is LocalRuntimeStatus.Ready ||
        this is LocalRuntimeStatus.Broken ||
        this is LocalRuntimeStatus.NotInstalled ||
        this is LocalRuntimeStatus.UnsupportedAbi
