package com.yugahashimoto.andcode.feature.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.local.AdbConnectionState
import com.yugahashimoto.andcode.ui.components.SectionCard

@Composable
internal fun AdbSettingsScreen(
    state: AdbSettingsState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onShowAdbPairDialog: () -> Unit,
    onDismissAdbPairDialog: () -> Unit,
    onAdbPair: (Int, String) -> Unit,
    onAdbConnect: (Int) -> Unit,
    onAdbDisconnect: () -> Unit,
) {
    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.android_adb_settings_row)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.nav_back))
                    }
                },
                actions = {
                    IconButton(onClick = onRefresh, enabled = !state.isAdbPairing && !state.isAdbConnecting) {
                        Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.refresh))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            AdbSetupCard(
                adbState = state.adbState,
                isPairing = state.isAdbPairing,
                isConnecting = state.isAdbConnecting,
                onShowPairDialog = onShowAdbPairDialog,
                onConnect = onAdbConnect,
                onDisconnect = onAdbDisconnect,
            )
            state.error?.let { RuntimeErrorCard(stringResource(R.string.operation_failed_title), it) }
        }
    }
    if (state.showAdbPairDialog) {
        AdbPairDialog(
            isPairing = state.isAdbPairing,
            error = state.adbPairError,
            onDismiss = onDismissAdbPairDialog,
            onPair = onAdbPair,
        )
    }
}

@Composable
private fun adbStatusText(state: AdbConnectionState): String =
    when (state) {
        is AdbConnectionState.Disconnected, is AdbConnectionState.ManuallyDisconnected -> stringResource(R.string.adb_status_disconnected)
        is AdbConnectionState.Discovered -> stringResource(R.string.adb_status_discovered, state.port)
        is AdbConnectionState.Pairing -> stringResource(R.string.adb_pairing_in_progress)
        is AdbConnectionState.Connected -> stringResource(R.string.adb_status_connected, state.port)
        is AdbConnectionState.Error -> state.message
    }

private fun AdbConnectionState.connectPort(): Int? =
    when (this) {
        is AdbConnectionState.Discovered -> port
        is AdbConnectionState.ManuallyDisconnected -> retryPort
        is AdbConnectionState.Error -> retryPort
        else -> null
    }

@Composable
private fun AdbSetupCard(
    adbState: AdbConnectionState,
    isPairing: Boolean,
    isConnecting: Boolean,
    onShowPairDialog: () -> Unit,
    onConnect: (Int) -> Unit,
    onDisconnect: () -> Unit,
) {
    SectionCard {
        Text(
            stringResource(R.string.adb_setup_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.adb_setup_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        val isError = adbState is AdbConnectionState.Error
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (adbState is AdbConnectionState.Connected) Icons.Default.CheckCircle else Icons.Default.Warning,
                contentDescription = null,
                tint =
                    when {
                        adbState is AdbConnectionState.Connected -> MaterialTheme.colorScheme.primary
                        isError -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                modifier = Modifier.size(18.dp),
            )
            Text(
                adbStatusText(adbState),
                style = MaterialTheme.typography.bodyMedium,
                color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when (adbState) {
                is AdbConnectionState.Disconnected,
                is AdbConnectionState.ManuallyDisconnected,
                is AdbConnectionState.Error,
                is AdbConnectionState.Discovered,
                -> {
                    val connectPort = adbState.connectPort()
                    if (connectPort != null) {
                        Button(
                            onClick = { onConnect(connectPort) },
                            enabled = !isConnecting,
                        ) {
                            if (isConnecting) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.size(6.dp))
                            }
                            Text(stringResource(R.string.adb_connect_button))
                        }
                    }
                    OutlinedButton(onClick = onShowPairDialog, enabled = !isPairing) {
                        Text(stringResource(R.string.adb_pair_button))
                    }
                }
                is AdbConnectionState.Pairing -> {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
                is AdbConnectionState.Connected -> {
                    OutlinedButton(onClick = onDisconnect) {
                        Text(stringResource(R.string.adb_disconnect_button))
                    }
                }
            }
        }
    }
}

@Composable
private fun AdbPairDialog(
    isPairing: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onPair: (Int, String) -> Unit,
) {
    var portText by rememberSaveable { mutableStateOf("") }
    var codeText by rememberSaveable { mutableStateOf("") }
    val port = portText.toIntOrNull()
    val canPair = port != null && port in 1..65535 && codeText.length == 6 && !isPairing

    AlertDialog(
        modifier = Modifier.imePadding(),
        onDismissRequest = { if (!isPairing) onDismiss() },
        title = { Text(stringResource(R.string.adb_pair_dialog_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(R.string.adb_pair_dialog_instructions),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                    label = { Text(stringResource(R.string.adb_pair_port_label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = codeText,
                    onValueChange = { codeText = it.filter(Char::isDigit).take(6) },
                    label = { Text(stringResource(R.string.adb_pair_code_label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (canPair) port?.let { onPair(it, codeText) } }),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (isPairing) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text(stringResource(R.string.adb_pairing_in_progress), style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (error != null && !isPairing) {
                    Text(
                        error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { port?.let { onPair(it, codeText) } },
                enabled = canPair,
            ) {
                Text(stringResource(R.string.adb_pair_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isPairing) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
