package com.yugahashimoto.andcode.feature.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeDiagnostics
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeOperationResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class LocalRuntimeManagementUiState(
    val diagnostics: LocalRuntimeDiagnostics? = null,
    val runtimeStatus: LocalRuntimeStatus = LocalRuntimeStatus.NotInstalled,
    val lastOperation: LocalRuntimeOperationResult? = null,
    val isLoading: Boolean = true,
    val isDeleting: Boolean = false,
    val runtimeEnvironmentInstalled: Boolean = false,
    val fullDevelopmentToolsInstalled: Boolean = false,
    val showDeleteConfirmation: Boolean = false,
    val deleteCompleted: Boolean = false,
    val error: String? = null,
)

class LocalRuntimeManagementViewModel(
    private val runtimeState: StateFlow<LocalRuntimeStatus>,
    lastOperationState: StateFlow<LocalRuntimeOperationResult?>,
    private val diagnosticsProvider: suspend (Boolean, (LocalRuntimeDiagnostics) -> Unit) -> LocalRuntimeDiagnostics,
    private val repairAction: () -> Unit,
    private val installFullDevelopmentToolsAction: () -> Unit = {},
    private val runtimeEnvironmentInstalledProvider: () -> Boolean = { false },
    private val fullDevelopmentToolsInstalledProvider: () -> Boolean = { false },
    private val deleteAction: () -> Unit,
    private val getString: (Int) -> String,
    private val deleteTimeoutMillis: Long = 30_000L,
) : ViewModel() {
    init {
        require(deleteTimeoutMillis > 0L)
    }

    private val mutableState =
        MutableStateFlow(
            LocalRuntimeManagementUiState(
                runtimeStatus = runtimeState.value,
                lastOperation = lastOperationState.value,
            ),
        )
    val state: StateFlow<LocalRuntimeManagementUiState> = mutableState.asStateFlow()
    private var diagnosticsJob: Job? = null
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
        mutableState.update {
            it.copy(
                isLoading = true,
                error = null,
                runtimeEnvironmentInstalled = runtimeEnvironmentInstalledProvider(),
                fullDevelopmentToolsInstalled = fullDevelopmentToolsInstalledProvider(),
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
                        mutableState.update {
                            it.copy(
                                diagnostics = diagnostics.copy(status = it.runtimeStatus),
                                runtimeEnvironmentInstalled = runtimeEnvironmentInstalledProvider(),
                                fullDevelopmentToolsInstalled = fullDevelopmentToolsInstalledProvider(),
                                isLoading = false,
                                error = null,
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

    fun installFullDevelopmentTools() {
        dispatchAction(
            getString(R.string.runtime_full_development_tools_start_failed),
            installFullDevelopmentToolsAction,
        )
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

private fun LocalRuntimeStatus.isBusy(): Boolean =
    this is LocalRuntimeStatus.Installing ||
        this is LocalRuntimeStatus.Starting ||
        this is LocalRuntimeStatus.Updating

private fun LocalRuntimeStatus.isTerminal(): Boolean =
    this is LocalRuntimeStatus.Ready ||
        this is LocalRuntimeStatus.Stopped ||
        this is LocalRuntimeStatus.Broken ||
        this is LocalRuntimeStatus.NotInstalled ||
        this is LocalRuntimeStatus.UnsupportedAbi
