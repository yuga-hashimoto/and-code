package com.yugahashimoto.andcode.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.feature.workspace.ClaudeCodeCard
import com.yugahashimoto.andcode.feature.workspace.CodexCard
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import com.yugahashimoto.andcode.runtime.local.AgentAccountsState
import com.yugahashimoto.andcode.runtime.local.AntigravityAuthCoordinator
import com.yugahashimoto.andcode.runtime.local.AntigravityControllerState
import com.yugahashimoto.andcode.runtime.local.AntigravityInstallStatus
import com.yugahashimoto.andcode.runtime.local.ClaudeAuthCoordinator
import com.yugahashimoto.andcode.runtime.local.ClaudeCodeUiState
import com.yugahashimoto.andcode.runtime.local.ClaudeInstallStatus
import com.yugahashimoto.andcode.runtime.local.ClaudePermissionMode
import com.yugahashimoto.andcode.runtime.local.CodexInstallStatus
import com.yugahashimoto.andcode.runtime.local.CodexUiState
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeUpdateCheck
import com.yugahashimoto.andcode.ui.components.RuntimeOperationResultCard
import com.yugahashimoto.andcode.ui.components.RuntimeUpdateProgressCard
import com.yugahashimoto.andcode.ui.components.SectionCard
import com.yugahashimoto.andcode.ui.components.formatRuntimeBytes
import com.yugahashimoto.andcode.ui.components.systemPromptPresetLabel
import com.yugahashimoto.andcode.ui.runtimeAgentIcon
import com.yugahashimoto.andcode.ui.theme.Spacing

/**
 * Lists the agents so their settings sit under the agent they belong to.
 *
 * Provider credentials, the model catalogue and MCP servers are all OpenCode's, and having them at
 * the top level implied they applied to every agent.
 */
@Composable
fun AgentSettingsScreen(
    onOpenOpenCode: () -> Unit,
    onOpenClaudeCode: () -> Unit,
    onOpenAntigravity: () -> Unit,
    onOpenCodex: () -> Unit,
    onBack: () -> Unit,
) {
    AgentSettingsScaffold(title = stringResource(R.string.settings_agents_row), onBack = onBack) {
        SettingsSection(title = stringResource(R.string.settings_agents_section)) {
            AgentRow(LocalAgent.OPEN_CODE, onOpenOpenCode)
            SettingsDivider()
            AgentRow(LocalAgent.CLAUDE_CODE, onOpenClaudeCode)
            SettingsDivider()
            AgentRow(LocalAgent.ANTIGRAVITY, onOpenAntigravity)
            SettingsDivider()
            AgentRow(LocalAgent.CODEX, onOpenCodex)
        }
    }
}

/** What the Codex sign-in dialog can do; the same callbacks [ProviderAuthDialog] takes for OpenCode's providers. */
data class CodexSignInActions(
    val onOpen: () -> Unit,
    val onSelectMethod: (Int) -> Unit,
    val onApiKeyChange: (String) -> Unit,
    val onSubmit: () -> Unit,
    val onDismiss: () -> Unit,
    val onLaunchBrowser: (String) -> Unit,
)

/** What the accounts list can ask of its agent (#877). */
data class AgentAccountActions(
    val onAdd: () -> Unit,
    val onSwitch: (String) -> Unit,
    val onRemove: (String) -> Unit,
)

/** Codex's own settings: install and sign-in, the latter through the same dialog OpenCode's providers use. */
@Suppress("LongParameterList")
@Composable
fun CodexAgentSettingsScreen(
    codex: CodexUiState,
    signInDialog: ProviderAuthDialogState?,
    signIn: CodexSignInActions,
    onInstall: () -> Unit,
    onUpdate: () -> Unit,
    onSignOut: () -> Unit,
    onOpenMcp: () -> Unit,
    onBack: () -> Unit,
    onRemove: () -> Unit = {},
    accounts: AgentAccountsState? = null,
    accountActions: AgentAccountActions? = null,
) {
    AgentSettingsScaffold(title = stringResource(LocalAgent.CODEX.displayNameRes), onBack = onBack) {
        AgentCardSection {
            AgentSettingsStatusCard(
                status =
                    agentStatusLabel(
                        installing = codex.install is CodexInstallStatus.Installing,
                        failed = codex.install is CodexInstallStatus.Failed,
                        installed = codex.installed,
                        ready = codex.ready,
                    ),
                active = codex.ready,
                version = codex.version,
            ) {
                CodexCard(
                    codex = codex,
                    onInstall = onInstall,
                    onUpdate = onUpdate,
                    onSignIn = signIn.onOpen,
                    onSignOut = onSignOut,
                )
            }
            if (codex.installed && codex.install !is CodexInstallStatus.Installing) {
                RemoveAgentSection(LocalAgent.CODEX, codex.removal, onRemove)
            }
        }
        if (codex.installed && accounts != null && accountActions != null) {
            AgentAccountsSection(state = accounts, signedIn = codex.signedIn, actions = accountActions)
            Spacer(Modifier.height(Spacing.lg))
        }
        // The same agent-scoped section Claude Code and Antigravity have, so every agent's MCP
        // servers are configured from that agent's own screen.
        SettingsSection(title = stringResource(R.string.settings_agents_section)) {
            AgentMcpSettingsRow(onOpenMcp)
        }
    }
    if (signInDialog != null) {
        ProviderAuthDialog(
            state = signInDialog,
            onSelectMethod = signIn.onSelectMethod,
            // Neither Codex method has prompts, and its OAuth method needs no pasted code.
            onInputChange = { _, _ -> },
            onApiKeyChange = signIn.onApiKeyChange,
            onSubmit = signIn.onSubmit,
            onCompleteCode = {},
            onLaunchBrowser = signIn.onLaunchBrowser,
            onDismiss = signIn.onDismiss,
        )
    }
}

/** Antigravity's own settings: the same install, sign-in and permission controls as the setup guide. */
@Composable
fun AntigravityAgentSettingsScreen(
    antigravity: AntigravityControllerState,
    onInstall: () -> Unit,
    onUpdate: () -> Unit,
    onSelectPermissionMode: (com.yugahashimoto.andcode.runtime.local.AntigravityPermissionMode) -> Unit,
    onSignIn: () -> Unit,
    onSubmitCode: (String) -> Unit,
    onCancelSignIn: () -> Unit,
    onSignOut: () -> Unit,
    onOpenMcp: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onBack: () -> Unit,
    onRemove: () -> Unit = {},
) {
    AgentSettingsScaffold(title = stringResource(LocalAgent.ANTIGRAVITY.displayNameRes), onBack = onBack) {
        AgentCardSection {
            AgentSettingsStatusCard(
                status =
                    agentStatusLabel(
                        installing = antigravity.install is AntigravityInstallStatus.Installing,
                        failed = antigravity.install is AntigravityInstallStatus.Failed,
                        installed = antigravity.installed || antigravity.install is AntigravityInstallStatus.Ready,
                        ready = antigravity.isReady(),
                    ),
                active = antigravity.isReady(),
                version = antigravity.version,
            ) {
                com.yugahashimoto.andcode.feature.workspace.AntigravityCard(
                    antigravity = antigravity,
                    onInstall = onInstall,
                    onUpdate = onUpdate,
                    onSelectPermissionMode = onSelectPermissionMode,
                    onSignIn = onSignIn,
                    onSubmitCode = onSubmitCode,
                    onCancelSignIn = onCancelSignIn,
                    onSignOut = onSignOut,
                    onOpenUrl = onOpenUrl,
                    showVersion = false,
                )
            }
            if (antigravity.installed && antigravity.install !is AntigravityInstallStatus.Installing) {
                RemoveAgentSection(LocalAgent.ANTIGRAVITY, antigravity.removal, onRemove)
            }
        }
        SettingsSection(title = stringResource(R.string.settings_agents_section)) {
            AgentMcpSettingsRow(onOpenMcp)
        }
    }
}

/** Claude Code's own settings: the same install, sign-in and permission controls as Workspaces. */
@Suppress("LongParameterList")
@Composable
fun ClaudeCodeAgentSettingsScreen(
    claude: ClaudeCodeUiState,
    onInstall: () -> Unit,
    onUpdate: () -> Unit,
    onSelectPermissionMode: (ClaudePermissionMode) -> Unit,
    onSignIn: () -> Unit,
    onSubmitCode: (String) -> Unit,
    onCancelSignIn: () -> Unit,
    onSignOut: () -> Unit,
    onOpenSystemPrompt: () -> Unit,
    onOpenMcp: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onBack: () -> Unit,
    importTerminalSessionsEnabled: Boolean = false,
    onToggleImportTerminalSessions: (Boolean) -> Unit = {},
    modStatusLineEnabled: Boolean = false,
    onToggleModStatusLine: (Boolean) -> Unit = {},
    onRemove: () -> Unit = {},
    accounts: AgentAccountsState? = null,
    accountActions: AgentAccountActions? = null,
) {
    AgentSettingsScaffold(title = stringResource(LocalAgent.CLAUDE_CODE.displayNameRes), onBack = onBack) {
        AgentCardSection {
            AgentSettingsStatusCard(
                status =
                    agentStatusLabel(
                        installing = claude.install is ClaudeInstallStatus.Installing,
                        failed = claude.install is ClaudeInstallStatus.Failed,
                        installed = claude.installed || claude.install is ClaudeInstallStatus.Ready,
                        ready = claude.isReady(),
                    ),
                active = claude.isReady(),
                version = claude.version,
            ) {
                ClaudeCodeCard(
                    claude = claude,
                    onInstall = onInstall,
                    onUpdate = onUpdate,
                    onSelectPermissionMode = onSelectPermissionMode,
                    onSignIn = onSignIn,
                    onSubmitCode = onSubmitCode,
                    onCancelSignIn = onCancelSignIn,
                    onSignOut = onSignOut,
                    onOpenUrl = onOpenUrl,
                    showVersion = false,
                )
            }
            if (claude.installed && claude.install !is ClaudeInstallStatus.Installing) {
                RemoveAgentSection(LocalAgent.CLAUDE_CODE, claude.removal, onRemove)
            }
        }
        if (claude.installed && accounts != null && accountActions != null) {
            AgentAccountsSection(
                state = accounts,
                signedIn = claude.signedInAccount != null || claude.auth is ClaudeAuthCoordinator.State.SignedIn,
                actions = accountActions,
            )
            Spacer(Modifier.height(Spacing.lg))
        }
        SettingsSection(title = stringResource(R.string.settings_agents_section)) {
            SettingsRow(
                icon = Icons.Default.Psychology,
                title = stringResource(R.string.system_prompt_settings_row),
                value =
                    claude.systemPromptPresets.firstOrNull { it.id == claude.systemPromptId }
                        ?.let { systemPromptPresetLabel(it) }
                        ?: stringResource(R.string.system_prompt_none),
                onClick = onOpenSystemPrompt,
            )
            SettingsDivider()
            AgentMcpSettingsRow(onOpenMcp)
            SettingsDivider()
            SettingsToggleRow(
                icon = Icons.Default.Terminal,
                title = stringResource(R.string.claude_import_terminal_sessions_title),
                subtitle = stringResource(R.string.claude_import_terminal_sessions_subtitle),
                checked = importTerminalSessionsEnabled,
                onCheckedChange = onToggleImportTerminalSessions,
            )
            SettingsDivider()
            SettingsToggleRow(
                icon = Icons.Default.Extension,
                title = stringResource(R.string.claude_mod_status_line_title),
                subtitle = stringResource(R.string.claude_mod_status_line_subtitle),
                checked = modStatusLineEnabled,
                onCheckedChange = onToggleModStatusLine,
            )
        }
    }
}

/**
 * OpenCode's own settings.
 *
 * Shaped like the other agents' screens: whether OpenCode is installed and usable, its version,
 * and the update and rollback that move it. The local server behind it is an implementation
 * detail — the runtime target brings it up on demand (selection, sending, provider screens,
 * foreground return) and the idle auto-stop takes it down — so, like Claude Code, Codex and
 * Antigravity, this screen offers no start/stop controls and shows no port. Process-level facts
 * (PID, port, logs) stay on the shared local runtime diagnostics screen.
 */
@Composable
fun OpenCodeAgentSettingsScreen(
    state: OpenCodeAgentUiState,
    onCheckForUpdate: () -> Unit,
    onRequestUpdate: () -> Unit,
    onDismissUpdate: () -> Unit,
    onConfirmUpdate: () -> Unit,
    onRequestRollback: () -> Unit,
    onDismissRollback: () -> Unit,
    onConfirmRollback: () -> Unit,
    onOpenSetup: () -> Unit,
    onOpenProviderSettings: () -> Unit,
    onOpenModelVisibility: () -> Unit,
    onOpenSystemPrompt: () -> Unit,
    systemPromptLabel: String,
    onOpenMcp: () -> Unit,
    onBack: () -> Unit,
    subagentModel: SubagentModelActions? = null,
    onToggleVersionHold: (Boolean) -> Unit = {},
) {
    AgentSettingsScaffold(title = stringResource(LocalAgent.OPEN_CODE.displayNameRes), onBack = onBack) {
        AgentCardSection {
            (state.status as? LocalRuntimeStatus.Updating)?.let { RuntimeUpdateProgressCard(it) }
            state.lastOperation?.let { RuntimeOperationResultCard(it) }

            AgentSettingsStatusCard(
                status =
                    agentStatusLabel(
                        installing = state.busy,
                        failed = state.status is LocalRuntimeStatus.Broken,
                        installed = state.installed,
                        ready = state.installed,
                    ),
                active = state.installed && !state.busy && state.status !is LocalRuntimeStatus.Broken,
                version = state.version,
            ) {
                if (!state.installed) {
                    Text(
                        stringResource(R.string.opencode_not_installed_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = onOpenSetup, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Build, contentDescription = null)
                        Spacer(Modifier.padding(horizontal = Spacing.xs))
                        Text(stringResource(R.string.opencode_open_setup_button))
                    }
                }
            }

            if (state.installed) {
                OpenCodeUpdateCard(state, onCheckForUpdate, onRequestUpdate, onRequestRollback)
            }

            state.error?.let { error ->
                SectionCard {
                    Text(
                        stringResource(R.string.operation_failed_title),
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(error, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        SettingsSection(title = stringResource(R.string.settings_agents_section)) {
            SettingsRow(
                icon = Icons.Default.Key,
                title = stringResource(R.string.provider_settings_row),
                onClick = onOpenProviderSettings,
            )
            SettingsDivider()
            SettingsRow(
                icon = Icons.Default.Visibility,
                title = stringResource(R.string.model_visibility_row),
                onClick = onOpenModelVisibility,
            )
            if (subagentModel != null && state.installed) {
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.Hub,
                    title = stringResource(R.string.subagent_model_row),
                    value =
                        subagentModelLabel(state.subagentModel, state.subagentModelChoices)
                            ?: stringResource(R.string.subagent_model_same),
                    onClick = subagentModel.onOpen,
                )
            }
            SettingsDivider()
            SettingsRow(
                icon = Icons.Default.Psychology,
                title = stringResource(R.string.system_prompt_settings_row),
                value = systemPromptLabel,
                onClick = onOpenSystemPrompt,
            )
            SettingsDivider()
            AgentMcpSettingsRow(onOpenMcp)
            if (state.installed) {
                SettingsDivider()
                SettingsToggleRow(
                    icon = Icons.Default.Lock,
                    title = stringResource(R.string.opencode_hold_version_title),
                    subtitle = stringResource(R.string.opencode_hold_version_body),
                    checked = state.versionHeld,
                    onCheckedChange = onToggleVersionHold,
                )
            }
        }
    }

    val available = state.updateCheck as? LocalRuntimeUpdateCheck.Available
    if (state.showUpdateConfirmation && available != null) {
        AlertDialog(
            onDismissRequest = onDismissUpdate,
            title = { Text(stringResource(R.string.update_confirm_title, available.release.version)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Text(stringResource(R.string.update_confirm_body1))
                    Text(stringResource(R.string.update_confirm_body2, available.currentVersion))
                    Text(
                        stringResource(R.string.required_free_space, formatRuntimeBytes(available.release.asset.requiredFreeBytes)),
                        fontWeight = FontWeight.Medium,
                    )
                }
            },
            confirmButton = { TextButton(onClick = onConfirmUpdate) { Text(stringResource(R.string.update_confirm_button)) } },
            dismissButton = { TextButton(onClick = onDismissUpdate) { Text(stringResource(R.string.cancel)) } },
        )
    }

    if (subagentModel != null && state.showSubagentModelPicker) {
        SubagentModelDialog(
            selected = state.subagentModel,
            choices = state.subagentModelChoices,
            onSelect = subagentModel.onSelect,
            onDismiss = subagentModel.onDismiss,
        )
    }

    if (state.showRollbackConfirmation && !state.rollbackVersion.isNullOrBlank()) {
        AlertDialog(
            onDismissRequest = onDismissRollback,
            title = { Text(stringResource(R.string.rollback_confirm_title, state.rollbackVersion)) },
            text = { Text(stringResource(R.string.rollback_confirm_body)) },
            confirmButton = { TextButton(onClick = onConfirmRollback) { Text(stringResource(R.string.rollback_button)) } },
            dismissButton = { TextButton(onClick = onDismissRollback) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** OpenCode's release controls: what is installed, what is available and what it can go back to. */
@Composable
private fun OpenCodeUpdateCard(
    state: OpenCodeAgentUiState,
    onCheckForUpdate: () -> Unit,
    onRequestUpdate: () -> Unit,
    onRequestRollback: () -> Unit,
) {
    SectionCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                stringResource(R.string.opencode_update_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            if (state.isCheckingUpdate) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            }
        }
        Spacer(Modifier.padding(vertical = Spacing.xs))
        // The app ships one version and installs it into a new environment; an update moves past it (#994).
        // Worded as what a new install starts with, so it does not read as a version on offer.
        val bundled = state.bundledVersion
        if (!bundled.isNullOrBlank() && bundled != state.version) {
            AgentMetricRow(stringResource(R.string.opencode_bundled_version_metric), bundled)
            Spacer(Modifier.padding(vertical = Spacing.xs))
        }

        val check = state.updateCheck
        when {
            check == null && state.versionHeld -> {
                Text(
                    stringResource(R.string.opencode_version_held_note, state.version.orEmpty()),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            check == null -> {
                Text(stringResource(R.string.check_update_source_note), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.padding(vertical = 5.dp))
                OutlinedButton(
                    onClick = onCheckForUpdate,
                    enabled = !state.isCheckingUpdate && !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.cd_check_update))
                    Spacer(Modifier.padding(horizontal = Spacing.xs))
                    Text(stringResource(R.string.check_for_update_button))
                }
            }
            check is LocalRuntimeUpdateCheck.UpToDate -> {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Default.CheckCircle,
                        contentDescription = stringResource(R.string.cd_up_to_date),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(stringResource(R.string.up_to_date_label, check.currentVersion), fontWeight = FontWeight.Medium)
                }
                Spacer(Modifier.padding(vertical = Spacing.xs))
                OutlinedButton(
                    onClick = onCheckForUpdate,
                    enabled = !state.isCheckingUpdate && !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.recheck_button))
                }
            }
            check is LocalRuntimeUpdateCheck.Available -> {
                val requiredBytes = check.release.asset.requiredFreeBytes
                val enoughSpace = state.freeBytes >= requiredBytes
                Text(
                    stringResource(R.string.update_available_label, check.release.version),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.padding(vertical = 3.dp))
                AgentMetricRow(stringResource(R.string.current_version_metric), check.currentVersion)
                AgentMetricRow(stringResource(R.string.download_size_label), formatRuntimeBytes(check.release.asset.sizeBytes))
                AgentMetricRow(stringResource(R.string.required_free_space_metric), formatRuntimeBytes(requiredBytes))
                if (!enoughSpace) {
                    Text(
                        stringResource(R.string.insufficient_space, formatRuntimeBytes(state.freeBytes)),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (check.release.releaseNotes.isNotBlank()) {
                    Spacer(Modifier.padding(vertical = 5.dp))
                    Text(stringResource(R.string.release_notes_label), fontWeight = FontWeight.Medium)
                    Text(
                        check.release.releaseNotes,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Spacer(Modifier.padding(vertical = 6.dp))
                Button(
                    onClick = onRequestUpdate,
                    enabled = !state.busy && !state.isCheckingUpdate && enoughSpace,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.SystemUpdate, contentDescription = stringResource(R.string.cd_update))
                    Spacer(Modifier.padding(horizontal = Spacing.xs))
                    Text(stringResource(R.string.update_to_button, check.release.version))
                }
            }
        }

        state.updateError?.let { error ->
            Spacer(Modifier.padding(vertical = Spacing.xs))
            Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        if (state.rollbackVersion == null) {
            Spacer(Modifier.padding(vertical = 7.dp))
            HorizontalDivider()
            Spacer(Modifier.padding(vertical = 7.dp))
            Text(stringResource(R.string.previous_version_label), fontWeight = FontWeight.Medium)
            Text(stringResource(R.string.opencode_no_rollback_note), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        state.rollbackVersion?.let { rollbackVersion ->
            Spacer(Modifier.padding(vertical = 7.dp))
            HorizontalDivider()
            Spacer(Modifier.padding(vertical = 7.dp))
            Text(stringResource(R.string.previous_version_label), fontWeight = FontWeight.Medium)
            Text(
                stringResource(R.string.revert_available_note, rollbackVersion),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.padding(vertical = Spacing.xs))
            OutlinedButton(
                onClick = onRequestRollback,
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Default.History, contentDescription = stringResource(R.string.cd_rollback))
                Spacer(Modifier.padding(horizontal = Spacing.xs))
                Text(stringResource(R.string.rollback_to_button, rollbackVersion))
            }
        }
    }
}

@Composable
private fun ClaudeCodeUiState.isReady(): Boolean =
    (installed || install is ClaudeInstallStatus.Ready) &&
        (auth is ClaudeAuthCoordinator.State.SignedIn || !signedInAccount.isNullOrBlank())

@Composable
private fun AntigravityControllerState.isReady(): Boolean =
    (installed || install is AntigravityInstallStatus.Ready) &&
        auth is AntigravityAuthCoordinator.State.SignedIn

/** Wraps the status cards so every agent screen indents them the same way as its rows. */
@Composable
private fun AgentCardSection(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier.padding(bottom = Spacing.lg),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        content()
    }
}

@Composable
private fun AgentRow(
    agent: LocalAgent,
    onClick: () -> Unit,
) {
    SettingsRow(
        painter = painterResource(runtimeAgentIcon(agent)),
        title = stringResource(agent.displayNameRes),
        onClick = onClick,
    )
}

@Composable
private fun AgentSettingsScaffold(
    title: String,
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    SettingsScaffold(title = title, onBack = onBack, titleFontWeight = FontWeight.SemiBold) { padding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(start = Spacing.xl, end = Spacing.xl, top = 6.dp, bottom = 28.dp),
        ) {
            content()
        }
    }
}
