package com.yugahashimoto.andcode.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.local.AgentRemoval
import com.yugahashimoto.andcode.ui.theme.Spacing

/**
 * The status text every agent settings card shows.
 *
 * Codex, Claude Code and Antigravity each carried their own `statusLabel()` extension with the same
 * five cases in the same order; this is the one place they are decided, so a new install state only
 * has to be described once.
 */
@Composable
internal fun agentStatusLabel(
    installing: Boolean,
    failed: Boolean,
    installed: Boolean,
    ready: Boolean,
): String =
    when {
        installing -> stringResource(R.string.runtime_status_setting_up)
        failed -> stringResource(R.string.agent_status_install_failed)
        !installed -> stringResource(R.string.runtime_status_not_installed)
        ready -> stringResource(R.string.agent_status_ready)
        else -> stringResource(R.string.agent_status_sign_in_required)
    }

/** The installed-version metric, omitted entirely while the version is unknown. */
@Composable
internal fun agentVersionMetrics(version: String?): List<AgentMetric> =
    version
        ?.takeIf(String::isNotBlank)
        ?.let { listOf(AgentMetric(stringResource(R.string.agent_version_label), it)) }
        .orEmpty()

/** The status card every agent settings screen opens with, with its version metric filled in. */
@Composable
internal fun AgentSettingsStatusCard(
    status: String,
    active: Boolean,
    version: String?,
    extraMetrics: List<AgentMetric> = emptyList(),
    content: @Composable ColumnScope.() -> Unit,
) {
    AgentStatusCard(
        status = status,
        active = active,
        metrics = agentVersionMetrics(version) + extraMetrics,
        content = content,
    )
}

/** The MCP row every agent screen carries; it is always the same destination and wording. */
@Composable
internal fun AgentMcpSettingsRow(onOpenMcp: () -> Unit) {
    SettingsRow(
        icon = Icons.Default.Extension,
        title = stringResource(R.string.mcp_settings_row),
        onClick = onOpenMcp,
    )
}

/**
 * Removes an installed agent from the device (#602), after a confirmation that says what goes and
 * what stays. Shown only while the agent is installed and no install or update is running.
 */
@Composable
internal fun RemoveAgentSection(
    agent: LocalAgent,
    removal: AgentRemoval,
    onRemove: () -> Unit,
) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    val name = stringResource(agent.displayNameRes)
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        OutlinedButton(
            onClick = { confirming = true },
            enabled = !removal.removing,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
        ) {
            if (removal.removing) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(Spacing.sm))
                Text(stringResource(R.string.agent_removing, name))
            } else {
                Icon(Icons.Default.Delete, contentDescription = null)
                Spacer(Modifier.width(Spacing.sm))
                Text(stringResource(R.string.agent_remove_button, name))
            }
        }
        removal.error?.let { error ->
            Text(
                stringResource(R.string.agent_remove_failed, error),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.agent_remove_title, name)) },
            text = {
                Text(
                    if (agent == LocalAgent.ANTIGRAVITY) {
                        stringResource(R.string.agent_remove_message_antigravity)
                    } else {
                        stringResource(R.string.agent_remove_message_keeps_sign_in, name)
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirming = false
                        onRemove()
                    },
                ) { Text(stringResource(R.string.agent_remove_confirm), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
