package com.yugahashimoto.andcode.feature.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.McpServer
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.ui.ViewModelFactory
import com.yugahashimoto.andcode.ui.components.StatusChip
import com.yugahashimoto.andcode.ui.theme.Spacing

@Composable
fun McpScreen(
    registry: RuntimeRegistry,
    agent: LocalAgent = LocalAgent.OPEN_CODE,
    onOpenBrowser: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val viewModel: McpViewModel =
        viewModel(
            key = "mcp-${agent.id}",
            factory =
                ViewModelFactory {
                    McpViewModel(
                        registry,
                        agent,
                        authNotRemovedMessage = context.getString(R.string.mcp_auth_not_removed),
                        authFailedTemplate = context.getString(R.string.mcp_auth_failed_status),
                        invalidHeaderTemplate = context.getString(R.string.mcp_invalid_header),
                        invalidEnvironmentTemplate = context.getString(R.string.mcp_invalid_environment),
                    )
                },
        )
    val state by viewModel.state.collectAsState()
    var pendingRemoval by rememberSaveable { mutableStateOf<String?>(null) }

    SettingsScaffold(
        title = stringResource(R.string.mcp_title),
        onBack = onBack,
        actions = {
            IconButton(onClick = viewModel::refresh) {
                Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.refresh))
            }
        },
        floatingActionButton = {
            FloatingActionButton(onClick = viewModel::showAddDialog) {
                Icon(Icons.Default.Add, contentDescription = stringResource(R.string.mcp_add_server))
            }
        },
    ) { padding ->
        if (state.isLoading && state.servers.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(padding),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator()
            }
        } else if (state.servers.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(padding),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    stringResource(R.string.mcp_no_servers),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding =
                    PaddingValues(
                        start = Spacing.lg,
                        end = Spacing.lg,
                        top = padding.calculateTopPadding() + Spacing.sm,
                        bottom = padding.calculateBottomPadding() + 88.dp,
                    ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(state.servers, key = { it.name }) { server ->
                    McpServerCard(
                        server = server,
                        onConnect = { viewModel.connect(server.name) },
                        onDisconnect = { viewModel.disconnect(server.name) },
                        onRemoveAuth = { viewModel.removeAuth(server.name) },
                        onAuthenticate = { viewModel.startAuth(server.name, onOpenBrowser) },
                        supportsConnectToggle = state.supportsConnectToggle,
                        supportsOAuth = state.supportsOAuth,
                        isAuthenticating = state.isAuthenticating,
                        savedActions =
                            if (server.name in state.savedServers) {
                                McpSavedServerActions(
                                    onEdit = { viewModel.startEdit(server.name) },
                                    onRemove = { pendingRemoval = server.name },
                                )
                            } else {
                                null
                            },
                    )
                }
            }
        }
    }

    if (state.showAddDialog) {
        McpAddDialog(
            state = state,
            onNameChange = viewModel::updateAddName,
            onCommandChange = viewModel::updateAddCommand,
            onUrlChange = viewModel::updateAddUrl,
            onHeadersChange = viewModel::updateAddHeaders,
            onEnvironmentChange = viewModel::updateAddEnvironment,
            onConfirm = viewModel::addServer,
            onDismiss = viewModel::dismissAddDialog,
        )
    }

    pendingRemoval?.let { name ->
        AlertDialog(
            onDismissRequest = { pendingRemoval = null },
            title = { Text(stringResource(R.string.mcp_remove_confirm_title, name)) },
            text = { Text(stringResource(R.string.mcp_remove_confirm_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingRemoval = null
                        viewModel.remove(name)
                    },
                ) {
                    Text(stringResource(R.string.mcp_remove_server), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRemoval = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    val oauthServerName = state.oauthServerName
    if (oauthServerName != null) {
        McpAuthCodeDialog(
            serverName = oauthServerName,
            code = state.oauthCode,
            isSubmitting = state.isAuthenticating,
            onCodeChange = viewModel::updateOAuthCode,
            onConfirm = viewModel::completeAuth,
            onDismiss = viewModel::dismissAuth,
        )
    }

    state.error?.let { error ->
        AlertDialog(
            onDismissRequest = viewModel::clearError,
            title = { Text(stringResource(R.string.operation_failed_title)) },
            text = { Text(error) },
            confirmButton = {
                TextButton(onClick = viewModel::clearError) {
                    Text(stringResource(R.string.close_description))
                }
            },
        )
    }
}

@Composable
private fun McpServerCard(
    server: McpServer,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onRemoveAuth: () -> Unit,
    onAuthenticate: () -> Unit,
    supportsConnectToggle: Boolean,
    supportsOAuth: Boolean,
    isAuthenticating: Boolean,
    savedActions: McpSavedServerActions? = null,
) {
    val isConnected = server.status == "connected" || server.status == "running"
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    server.name,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                StatusChip(
                    text = server.status ?: "unknown",
                    active = isConnected,
                )
            }
            server.url?.let {
                Spacer(Modifier.height(Spacing.xs))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            server.command?.let {
                Spacer(Modifier.height(Spacing.xs))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (server.tools.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    stringResource(R.string.mcp_tools_count, server.tools.size),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            server.error?.let {
                Spacer(Modifier.height(Spacing.xs))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(10.dp))
            // The connection action spans the card width on its own row instead of a
            // content-width pill floating at the left (#585); secondary actions follow below.
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                McpConnectionButton(
                    server = server,
                    isConnected = isConnected,
                    supportsConnectToggle = supportsConnectToggle,
                    supportsOAuth = supportsOAuth,
                    isAuthenticating = isAuthenticating,
                    onConnect = onConnect,
                    onDisconnect = onDisconnect,
                    onAuthenticate = onAuthenticate,
                )
                if (supportsOAuth) {
                    OutlinedButton(
                        onClick = onRemoveAuth,
                        enabled = !isAuthenticating,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.mcp_remove_auth))
                    }
                }
                savedActions?.let { McpSavedServerButtons(it) }
            }
        }
    }
}

/** Edit and Remove, offered only for a server the app saved. */
private class McpSavedServerActions(
    val onEdit: () -> Unit,
    val onRemove: () -> Unit,
)

@Composable
private fun McpSavedServerButtons(actions: McpSavedServerActions) {
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        OutlinedButton(onClick = actions.onEdit, modifier = Modifier.weight(1f)) {
            Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.size(Spacing.xs))
            Text(stringResource(R.string.mcp_edit_server))
        }
        TextButton(onClick = actions.onRemove) {
            Icon(
                Icons.Default.Delete,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.error,
            )
            Spacer(Modifier.size(Spacing.xs))
            Text(stringResource(R.string.mcp_remove_server), color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun McpConnectionButton(
    server: McpServer,
    isConnected: Boolean,
    supportsConnectToggle: Boolean,
    supportsOAuth: Boolean,
    isAuthenticating: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onAuthenticate: () -> Unit,
) {
    // An agent that always connects to what it is configured with has nothing to toggle;
    // it offers removal instead, so the label matches what the button really does.
    if (supportsOAuth && server.status == "needs_auth") {
        OutlinedButton(
            onClick = onAuthenticate,
            enabled = !isAuthenticating,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.mcp_authenticate))
        }
    } else if (!supportsConnectToggle) {
        OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) {
            Icon(
                Icons.Default.LinkOff,
                contentDescription = stringResource(R.string.cd_disconnect),
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.size(Spacing.xs))
            Text(stringResource(R.string.mcp_remove_server))
        }
    } else if (isConnected) {
        OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) {
            Icon(
                Icons.Default.LinkOff,
                contentDescription = stringResource(R.string.cd_disconnect),
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.size(Spacing.xs))
            Text(stringResource(R.string.mcp_disconnect))
        }
    } else {
        OutlinedButton(onClick = onConnect, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.Link, contentDescription = stringResource(R.string.cd_connect), modifier = Modifier.size(16.dp))
            Spacer(Modifier.size(Spacing.xs))
            Text(stringResource(R.string.mcp_connect))
        }
    }
}

@Composable
private fun McpAuthCodeDialog(
    serverName: String,
    code: String,
    isSubmitting: Boolean,
    onCodeChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.mcp_auth_title, serverName)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.mcp_auth_help))
                OutlinedTextField(
                    value = code,
                    onValueChange = onCodeChange,
                    label = { Text(stringResource(R.string.mcp_auth_code_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = code.isNotBlank() && !isSubmitting) {
                if (isSubmitting) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Text(stringResource(R.string.mcp_auth_complete))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isSubmitting) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun McpEntryLinesField(
    value: String,
    onValueChange: (String) -> Unit,
    @StringRes labelRes: Int,
    placeholder: String,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(stringResource(labelRes)) },
        placeholder = { Text(placeholder) },
        modifier = Modifier.fillMaxWidth(),
        minLines = 2,
        maxLines = 5,
    )
}

@Composable
private fun McpAddDialog(
    state: McpUiState,
    onNameChange: (String) -> Unit,
    onCommandChange: (String) -> Unit,
    onUrlChange: (String) -> Unit,
    onHeadersChange: (String) -> Unit,
    onEnvironmentChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val editing = state.editingName != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (editing) R.string.mcp_edit_title else R.string.mcp_add_server)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = state.addName,
                    onValueChange = onNameChange,
                    label = { Text(stringResource(R.string.mcp_name_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    // The name is the key in the config: renaming would leave the old entry behind.
                    enabled = !editing,
                )
                OutlinedTextField(
                    value = state.addCommand,
                    onValueChange = onCommandChange,
                    label = { Text(stringResource(R.string.mcp_command_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = state.addUrl,
                    onValueChange = onUrlChange,
                    label = { Text(stringResource(R.string.mcp_url_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                // Headers go with a remote server and environment variables with a local one,
                // both OpenCode only.
                when {
                    !state.supportsHeaders -> Unit
                    state.addUrl.isNotBlank() ->
                        McpEntryLinesField(state.addHeaders, onHeadersChange, R.string.mcp_headers_hint, "Authorization: Bearer …")
                    else -> McpEntryLinesField(state.addEnvironment, onEnvironmentChange, R.string.mcp_environment_hint, "API_KEY=…")
                }
                Text(
                    stringResource(R.string.mcp_add_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(R.string.risk_warning_mcp_server_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled =
                    !state.isAdding &&
                        state.addName.isNotBlank() &&
                        (state.addCommand.isNotBlank() || state.addUrl.isNotBlank()),
            ) {
                if (state.isAdding) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Text(stringResource(if (editing) R.string.mcp_save_server else R.string.mcp_add_server))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
