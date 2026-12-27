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
    /** The OpenCode version this build of the app ships with, the floor it installs and updates to. */
    val bundledVersion: String? = null,
    /** Whether the user keeps OpenCode on the version it has, so no newer release is looked for (#994). */
    val versionHeld: Boolean = false,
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
@Suppress("LongParameterList") // Each provider is one thing the screen reads, kept apart so tests can fake it.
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
    private val bundledVersionProvider: () -> String? = { null },
    private val versionHold: VersionHold = VersionHold(),
) : ViewModel() {
    /** Where the "stay on this version" choice is kept. */
    class VersionHold(
        val held: () -> Boolean = { false },
        val setHeld: (Boolean) -> Unit = {},
    )

    private val mutableState =
        MutableStateFlow(
            OpenCodeAgentUiState(
                status = runtimeState.value,
                lastOperation = lastOperationState.value,
                versionHeld = runCatching { versionHold.held() }.getOrDefault(false),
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
            val bundledVersion = runCatching { bundledVersionProvider() }.getOrNull()
            mutableState.update {
                it.copy(
                    rollbackVersion = rollbackVersion,
                    freeBytes = freeBytes.coerceAtLeast(0L),
                    bundledVersion = bundledVersion,
                )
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

    /** Keeps OpenCode on the version it has, or lets the page look for newer releases again. */
    fun setVersionHeld(held: Boolean) {
        runCatching { versionHold.setHeld(held) }
            .onFailure { error -> mutableState.update { it.copy(error = error.messageOr(R.string.operation_failed_title)) } }
            .onSuccess {
                mutableState.update { it.copy(versionHeld = held, updateCheck = null, updateError = null) }
                if (!held) checkForUpdate()
            }
    }

    fun checkForUpdate() {
        // A held version looks for nothing newer, so no release can be offered.
        if (mutableState.value.versionHeld) return
        if (mutableState.value.isCheckingUpdate) return
        mutableState.update { it.copy(isCheckingUpdate = true, updateError = null) }
        viewModelScope.launch {
            runCatching { updateCheckProvider() }
                .getOrElse { Result.failure(it) }
                .onSuccess { check ->
                    mutableState.update {
                        // A hold turned on while this check ran wins: the page offers no release then.
                        it.copy(updateCheck = check.takeUnless { _ -> it.versionHeld }, isCheckingUpdate = false, updateError = null)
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
