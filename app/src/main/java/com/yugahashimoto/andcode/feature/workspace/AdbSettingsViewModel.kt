package com.yugahashimoto.andcode.feature.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.local.AdbConnectionState
import com.yugahashimoto.andcode.runtime.local.cleanAdbOutput
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class AdbSettingsState(
    val error: String? = null,
    val adbState: AdbConnectionState = AdbConnectionState.Disconnected,
    val showAdbPairDialog: Boolean = false,
    /** Why the last pair attempt failed, shown inside the pair dialog where the user is looking. */
    val adbPairError: String? = null,
    val isAdbPairing: Boolean = false,
    val isAdbConnecting: Boolean = false,
)

internal class AdbSettingsViewModel(
    private val getString: (Int) -> String,
    adbState: StateFlow<AdbConnectionState>,
    private val adbPairAction: (suspend (Int, String) -> Result<Unit>),
    private val adbConnectAction: (suspend (Int) -> Result<Unit>),
    private val adbDisconnectAction: (suspend () -> Result<Unit>),
    private val adbRefreshConnection: (suspend () -> Unit),
    private val adbStartDiscovery: () -> Unit,
    private val adbStopDiscovery: () -> Unit,
) : ViewModel() {
    private val mutableState = MutableStateFlow(AdbSettingsState(adbState = adbState.value))
    val state = mutableState.asStateFlow()
    private var refreshJob: Job? = null

    init {
        adbStartDiscovery()
        viewModelScope.launch {
            adbState.collect { connection ->
                mutableState.update { it.copy(adbState = connection) }
            }
        }
    }

    override fun onCleared() {
        adbStopDiscovery()
    }

    fun refresh() {
        if (refreshJob?.isActive == true) return
        refreshJob =
            viewModelScope.launch {
                mutableState.update { it.copy(error = null) }
                adbRefreshConnection()
            }
    }

    fun showAdbPairDialog() {
        adbStartDiscovery()
        mutableState.update { it.copy(showAdbPairDialog = true, adbPairError = null) }
    }

    fun dismissAdbPairDialog() {
        mutableState.update { it.copy(showAdbPairDialog = false, adbPairError = null) }
    }

    fun adbPair(
        pairingPort: Int,
        pairingCode: String,
    ) {
        mutableState.update { it.copy(isAdbPairing = true, adbPairError = null) }
        viewModelScope.launch {
            adbPairAction(pairingPort, pairingCode)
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
        mutableState.update { it.copy(isAdbConnecting = true, error = null) }
        viewModelScope.launch {
            adbConnectAction(port)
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
        viewModelScope.launch { adbDisconnectAction() }
    }
}
