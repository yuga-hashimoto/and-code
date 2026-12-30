package com.yugahashimoto.andcode.feature.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import com.yugahashimoto.andcode.runtime.local.DevelopmentToolGroup
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeDiagnostics
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeEnvironmentState
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeOperationResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class DevelopmentToolGroupActions(
    val onToggleGroup: (DevelopmentToolGroup) -> Unit,
    val onToggleInstallForAntigravity: () -> Unit,
    val onApply: () -> Unit,
)

data class LocalRuntimeManagementUiState(
    val diagnostics: LocalRuntimeDiagnostics? = null,
    val runtimeStatus: LocalRuntimeStatus = LocalRuntimeStatus.NotInstalled,
    val lastOperation: LocalRuntimeOperationResult? = null,
    val isLoading: Boolean = true,
    val isDeleting: Boolean = false,
    val isApplyingToolGroups: Boolean = false,
    val environmentState: LocalRuntimeEnvironmentState = LocalRuntimeEnvironmentState(),
    val selectedToolGroups: Set<DevelopmentToolGroup> = defaultSelectedToolGroups(LocalRuntimeEnvironmentState()),
    val installForAntigravity: Boolean = false,
    val showDeleteConfirmation: Boolean = false,
    val deleteCompleted: Boolean = false,
    val error: String? = null,
) {
    val runtimeEnvironmentInstalled: Boolean
        get() = environmentState.environmentInstalled

    val newlySelectedToolGroups: Set<DevelopmentToolGroup>
        get() = selectedToolGroups - environmentState.installedAlpineToolGroups

    val pendingExcludedToolGroupsOnRebuild: Set<DevelopmentToolGroup>
        get() = environmentState.installedAlpineToolGroups - selectedToolGroups

    val missingDebianToolGroups: Set<DevelopmentToolGroup>
        get() =
            if (environmentState.includesDebian) {
                (environmentState.installedAlpineToolGroups - pendingExcludedToolGroupsOnRebuild) -
                    environmentState.installedDebianToolGroups
            } else {
                emptySet()
            }

    val groupsToInstall: Set<DevelopmentToolGroup>
        get() =
            if (installForAntigravity) {
                newlySelectedToolGroups + missingDebianToolGroups
            } else {
                newlySelectedToolGroups
            }

    val hasToolGroupChanges: Boolean
        get() =
            groupsToInstall.isNotEmpty() ||
                pendingExcludedToolGroupsOnRebuild != environmentState.excludedToolGroupsOnRebuild
}

/**
 * Goes by the Alpine groups, which hold the user's choice: Debian's never have more, and have none right
 * after Antigravity was added, which must not tick groups the user left out.
 */
internal fun defaultSelectedToolGroups(environmentState: LocalRuntimeEnvironmentState): Set<DevelopmentToolGroup> =
    if (environmentState.installedAlpineToolGroups.isEmpty() && !environmentState.toolGroupsChosen) {
        DevelopmentToolGroup.ALL
    } else {
        environmentState.installedAlpineToolGroups - environmentState.excludedToolGroupsOnRebuild
    }

class LocalRuntimeManagementViewModel(
    private val runtimeState: StateFlow<LocalRuntimeStatus>,
    lastOperationState: StateFlow<LocalRuntimeOperationResult?>,
    private val diagnosticsProvider: suspend (Boolean, (LocalRuntimeDiagnostics) -> Unit) -> LocalRuntimeDiagnostics,
    private val repairAction: () -> Unit,
    private val applyToolGroupsAction: suspend (
        toInstall: Set<DevelopmentToolGroup>,
        excludedOnRebuild: Set<DevelopmentToolGroup>,
    ) -> Boolean = { _, _ -> true },
    private val environmentStateProvider: () -> LocalRuntimeEnvironmentState = { LocalRuntimeEnvironmentState() },
    private val deleteAction: () -> Unit,
    private val getString: (Int) -> String,
    private val deleteTimeoutMillis: Long = 30_000L,
) : ViewModel() {
    init {
        require(deleteTimeoutMillis > 0L)
    }

    private val mutableState =
        environmentStateProvider().let { initialEnvironment ->
            MutableStateFlow(
                LocalRuntimeManagementUiState(
                    runtimeStatus = runtimeState.value,
                    lastOperation = lastOperationState.value,
                    environmentState = initialEnvironment,
                    selectedToolGroups = defaultSelectedToolGroups(initialEnvironment),
                ),
            )
        }
    val state: StateFlow<LocalRuntimeManagementUiState> = mutableState.asStateFlow()
    private var diagnosticsJob: Job? = null
    private var applyToolGroupsJob: Job? = null
    private var deleteTimeoutJob: Job? = null

    init {
        loadDiagnostics(force = false)
        viewModelScope.launch {
            runtimeState.collect { status ->
                val previous = mutableState.value.runtimeStatus
                mutableState.update {
                    it.copy(
                        runtimeStatus = status,
                        diagnostics = it.diagnostics?.copy(status = status),
                    )
                }
                when {
                    status is LocalRuntimeStatus.NotInstalled && mutableState.value.isDeleting -> {
                        deleteTimeoutJob?.cancel()
                        deleteTimeoutJob = null
                        mutableState.update {
                            it.copy(
                                isDeleting = false,
                                deleteCompleted = true,
                                error = null,
                            )
                        }
                    }
                    status is LocalRuntimeStatus.Broken && mutableState.value.isDeleting -> {
                        deleteTimeoutJob?.cancel()
                        deleteTimeoutJob = null
                        mutableState.update {
                            it.copy(
                                isDeleting = false,
                                error = status.reason,
                            )
                        }
                    }
                }
                if (previous.isBusy() && status.isTerminal()) {
                    refresh()
                }
            }
        }
        viewModelScope.launch {
            lastOperationState.collect { operation ->
                mutableState.update { it.copy(lastOperation = operation) }
            }
        }
    }

    fun refresh() = loadDiagnostics(force = true)

    private fun loadDiagnostics(force: Boolean) {
        diagnosticsJob?.cancel()
        val environmentBefore = environmentStateProvider()
        mutableState.update { current ->
            mergeEnvironmentState(
                current = current.copy(isLoading = true, error = null),
                next = environmentBefore,
            )
        }
        diagnosticsJob =
            viewModelScope.launch {
                runCatching {
                    diagnosticsProvider(force) { partial ->
                        if (isActive) mutableState.update { it.copy(diagnostics = partial.copy(status = it.runtimeStatus)) }
                    }
                }
                    .onSuccess { diagnostics ->
                        val environmentAfter = environmentStateProvider()
                        mutableState.update { current ->
                            mergeEnvironmentState(
                                current =
                                    current.copy(
                                        diagnostics = diagnostics.copy(status = current.runtimeStatus),
                                        isLoading = false,
                                        error = null,
                                    ),
                                next = environmentAfter,
                            )
                        }
                    }
                    .onFailure { error ->
                        if (!isActive) return@launch
                        mutableState.update {
                            it.copy(
                                diagnostics = null,
                                isLoading = false,
                                error =
                                    error.message?.takeIf(String::isNotBlank)
                                        ?: getString(R.string.runtime_diagnostics_failed),
                            )
                        }
                    }
            }
    }

    fun repair() {
        dispatchAction(getString(R.string.runtime_repair_start_failed), repairAction)
    }

    fun toggleToolGroup(group: DevelopmentToolGroup) {
        val current = mutableState.value
        if (current.isToolGroupsBusy()) return
        mutableState.update { state ->
            val updated =
                if (group in state.selectedToolGroups) {
                    state.selectedToolGroups - group
                } else {
                    state.selectedToolGroups + group
                }
            val next = state.copy(selectedToolGroups = updated)
            if (next.missingDebianToolGroups.isEmpty()) next.copy(installForAntigravity = false) else next
        }
    }

    fun toggleInstallForAntigravity() {
        val current = mutableState.value
        if (current.isToolGroupsBusy() || current.missingDebianToolGroups.isEmpty()) return
        mutableState.update { it.copy(installForAntigravity = !it.installForAntigravity) }
    }

    fun applyToolGroups() {
        val current = mutableState.value
        if (current.isToolGroupsBusy() || !current.hasToolGroupChanges) return
        if (applyToolGroupsJob?.isActive == true) return
        val toInstall = current.groupsToInstall
        val excludedOnRebuild = current.pendingExcludedToolGroupsOnRebuild
        mutableState.update { it.copy(isApplyingToolGroups = true, error = null) }
        applyToolGroupsJob =
            viewModelScope.launch {
                try {
                    runCatching {
                        applyToolGroupsAction(toInstall, excludedOnRebuild)
                    }.onSuccess { started ->
                        val updated = environmentStateProvider()
                        mutableState.update { state ->
                            val merged =
                                mergeEnvironmentState(
                                    current = state.copy(isApplyingToolGroups = false),
                                    next = updated,
                                    // Keep newly ticked groups selected while their install runs or if it fails.
                                    resetSelectionWhenChanged = started && toInstall.isEmpty(),
                                )
                            if (started) {
                                merged
                            } else {
                                merged.copy(error = getString(R.string.runtime_full_development_tools_start_failed))
                            }
                        }
                    }.onFailure { error ->
                        val updated = environmentStateProvider()
                        mutableState.update { state ->
                            mergeEnvironmentState(
                                current = state.copy(isApplyingToolGroups = false),
                                next = updated,
                                resetSelectionWhenChanged = false,
                            ).copy(
                                error =
                                    error.message?.takeIf(String::isNotBlank)
                                        ?: getString(R.string.runtime_full_development_tools_start_failed),
                            )
                        }
                    }
                } finally {
                    mutableState.update { if (it.isApplyingToolGroups) it.copy(isApplyingToolGroups = false) else it }
                }
            }
    }

    fun requestDelete() {
        if (mutableState.value.runtimeStatus.isBusy()) return
        mutableState.update { it.copy(showDeleteConfirmation = true) }
    }

    fun dismissDelete() {
        mutableState.update { it.copy(showDeleteConfirmation = false) }
    }

    fun confirmDelete() {
        mutableState.update {
            it.copy(
                showDeleteConfirmation = false,
                isDeleting = true,
                error = null,
            )
        }
        runCatching(deleteAction)
            .onSuccess { startDeleteTimeout() }
            .onFailure { error ->
                deleteTimeoutJob?.cancel()
                deleteTimeoutJob = null
                mutableState.update {
                    it.copy(
                        isDeleting = false,
                        error =
                            error.message?.takeIf(String::isNotBlank)
                                ?: getString(R.string.runtime_delete_failed),
                    )
                }
            }
    }

    fun consumeDeleteCompleted() {
        mutableState.update { it.copy(deleteCompleted = false) }
    }

    private fun mergeEnvironmentState(
        current: LocalRuntimeManagementUiState,
        next: LocalRuntimeEnvironmentState,
        resetSelectionWhenChanged: Boolean = true,
    ): LocalRuntimeManagementUiState {
        val toolStateChanged =
            current.environmentState.installedAlpineToolGroups != next.installedAlpineToolGroups ||
                current.environmentState.installedDebianToolGroups != next.installedDebianToolGroups ||
                current.environmentState.excludedToolGroupsOnRebuild != next.excludedToolGroupsOnRebuild ||
                current.environmentState.includesDebian != next.includesDebian
        val resetSelection = resetSelectionWhenChanged && toolStateChanged && !current.isApplyingToolGroups
        val merged =
            current.copy(
                environmentState = next,
                selectedToolGroups = if (resetSelection) defaultSelectedToolGroups(next) else current.selectedToolGroups,
                installForAntigravity = if (resetSelection) false else current.installForAntigravity,
            )
        return if (merged.missingDebianToolGroups.isEmpty() && !merged.isApplyingToolGroups) {
            merged.copy(installForAntigravity = false)
        } else {
            merged
        }
    }

    private fun dispatchAction(
        fallbackMessage: String,
        action: () -> Unit,
    ) {
        runCatching(action).onFailure { error ->
            mutableState.update {
                it.copy(
                    error = error.message?.takeIf(String::isNotBlank) ?: fallbackMessage,
                )
            }
        }
    }

    private fun startDeleteTimeout() {
        deleteTimeoutJob?.cancel()
        deleteTimeoutJob =
            viewModelScope.launch {
                delay(deleteTimeoutMillis)
                if (mutableState.value.isDeleting) {
                    mutableState.update {
                        it.copy(
                            isDeleting = false,
                            error = getString(R.string.runtime_delete_timeout),
                        )
                    }
                }
                deleteTimeoutJob = null
            }
    }
}

private fun LocalRuntimeManagementUiState.isToolGroupsBusy(): Boolean = runtimeStatus.isBusy() || isDeleting || isApplyingToolGroups

private fun LocalRuntimeStatus.isBusy(): Boolean =
    this is LocalRuntimeStatus.Installing ||
        this is LocalRuntimeStatus.Updating

private fun LocalRuntimeStatus.isTerminal(): Boolean =
    this is LocalRuntimeStatus.Ready ||
        this is LocalRuntimeStatus.Broken ||
        this is LocalRuntimeStatus.NotInstalled ||
        this is LocalRuntimeStatus.UnsupportedAbi
