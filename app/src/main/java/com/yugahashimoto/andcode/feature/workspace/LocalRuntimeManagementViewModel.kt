package com.yugahashimoto.andcode.feature.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import com.yugahashimoto.andcode.runtime.local.AdbConnectionState
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeDiagnostics
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeOperationResult
import com.yugahashimoto.andcode.runtime.local.cleanAdbOutput
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
    val adbState: AdbConnectionState = AdbConnectionState.Disconnected,
    val showAdbPairDialog: Boolean = false,
    /** Why the last pair attempt failed, shown inside the pair dialog where the user is looking. */
    val adbPairError: String? = null,
    val isAdbPairing: Boolean = false,
    val isAdbConnecting: Boolean = false,
)

class LocalRuntimeManagementViewModel(
    private val runtimeState: StateFlow<LocalRuntimeStatus>,
    lastOperationState: StateFlow<LocalRuntimeOperationResult?>,
    private val diagnosticsProvider: suspend () -> LocalRuntimeDiagnostics,
    private val repairAction: () -> Unit,
    private val installFullDevelopmentToolsAction: () -> Unit = {},
    private val runtimeEnvironmentInstalledProvider: () -> Boolean = { false },
    private val fullDevelopmentToolsInstalledProvider: () -> Boolean = { false },
    private val deleteAction: () -> Unit,
    private val getString: (Int) -> String,
    private val deleteTimeoutMillis: Long = 30_000L,
    adbState: StateFlow<AdbConnectionState>? = null,
    private val adbPairAction: (suspend (Int, String) -> Result<Unit>)? = null,
    private val adbConnectAction: (suspend (Int) -> Result<Unit>)? = null,
    private val adbDisconnectAction: (suspend () -> Result<Unit>)? = null,
    private val adbRefreshConnection: (suspend () -> Unit)? = null,
    private val adbStartDiscovery: (() -> Unit)? = null,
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
    private var deleteTimeoutJob: Job? = null

    init {
        refresh()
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
                    refreshAfterRuntimeOperation()
                }
            }
        }
        viewModelScope.launch {
            lastOperationState.collect { operation ->
                mutableState.update { it.copy(lastOperation = operation) }
            }
        }
        // Start looking for wireless debugging as soon as this screen exists, so a device that is
        // already paired can connect from the card without opening the pair dialog first (#606).
        adbStartDiscovery?.invoke()
        adbState?.let { adb ->
            viewModelScope.launch {
                adb.collect { state ->
                    mutableState.update { it.copy(adbState = state) }
                }
            }
        }
    }

    fun refresh() {
        adbRefreshConnection?.let { check -> viewModelScope.launch { check() } }
        mutableState.update { it.copy(isLoading = true, error = null) }
        viewModelScope.launch {
            runCatching { diagnosticsProvider() }
                .onSuccess { diagnostics ->
                    mutableState.update {
                        it.copy(
                            diagnostics = diagnostics,
                            runtimeStatus = diagnostics.status,
                            runtimeEnvironmentInstalled = runtimeEnvironmentInstalledProvider(),
                            fullDevelopmentToolsInstalled = fullDevelopmentToolsInstalledProvider(),
                            isLoading = false,
                            error = null,
                        )
                    }
                }
                .onFailure { error ->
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

    fun showAdbPairDialog() {
        adbStartDiscovery?.invoke()
        mutableState.update { it.copy(showAdbPairDialog = true, adbPairError = null) }
    }

    fun dismissAdbPairDialog() {
        mutableState.update { it.copy(showAdbPairDialog = false, adbPairError = null) }
    }

    fun adbPair(
        pairingPort: Int,
        pairingCode: String,
    ) {
        val action = adbPairAction ?: return
        mutableState.update { it.copy(isAdbPairing = true, adbPairError = null) }
        viewModelScope.launch {
            action(pairingPort, pairingCode)
                .onSuccess {
                    mutableState.update { it.copy(isAdbPairing = false, showAdbPairDialog = false) }
                }.onFailure { error ->
                    mutableState.update {
                        it.copy(isAdbPairing = false, adbPairError = adbPairErrorMessage(error.message))
                    }
                }
        }
    }

    /**
     * adb reports an expired or closed pairing session only as a protocol fault, which happens when
     * the Settings pairing dialog is closed (for example by switching back here), so say that plainly.
     */
    private fun adbPairErrorMessage(raw: String?): String {
        // Drop adb's own chatter (the prompt echo and the daemon start-up lines) around the error.
        val message = raw?.let(::cleanAdbOutput)?.takeIf(String::isNotBlank) ?: return getString(R.string.adb_pair_failed)
        return if (message.contains("protocol fault", ignoreCase = true)) {
            message + "\n\n" + getString(R.string.adb_pair_code_expired_hint)
        } else {
            message
        }
    }

    fun adbConnect(port: Int) {
        val action = adbConnectAction ?: return
        mutableState.update { it.copy(isAdbConnecting = true) }
        viewModelScope.launch {
            action(port)
                .onSuccess {
                    mutableState.update { it.copy(isAdbConnecting = false) }
                }.onFailure { error ->
                    mutableState.update {
                        it.copy(
                            isAdbConnecting = false,
                            error = error.message?.takeIf(String::isNotBlank) ?: getString(R.string.adb_connect_failed),
                        )
                    }
                }
        }
    }

    fun adbDisconnect() {
        val action = adbDisconnectAction ?: return
        viewModelScope.launch { action() }
    }

    private fun refreshAfterRuntimeOperation() {
        viewModelScope.launch {
            val diagnostics = runCatching { diagnosticsProvider() }.getOrNull()
            mutableState.update {
                it.copy(
                    diagnostics = diagnostics ?: it.diagnostics,
                    runtimeEnvironmentInstalled =
                        if (diagnostics == null) {
                            it.runtimeEnvironmentInstalled
                        } else {
                            runtimeEnvironmentInstalledProvider()
                        },
                    fullDevelopmentToolsInstalled =
                        if (diagnostics == null) {
                            it.fullDevelopmentToolsInstalled
                        } else {
                            fullDevelopmentToolsInstalledProvider()
                        },
                    error = if (diagnostics == null) it.error else null,
                )
            }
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
