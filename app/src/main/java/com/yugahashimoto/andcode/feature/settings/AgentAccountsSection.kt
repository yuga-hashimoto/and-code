package com.yugahashimoto.andcode.feature.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.local.AgentAccountsProblem
import com.yugahashimoto.andcode.runtime.local.AgentAccountsState
import com.yugahashimoto.andcode.runtime.local.SavedAgentAccount
import com.yugahashimoto.andcode.ui.theme.Spacing

/**
 * The saved accounts of Claude Code or Codex (#877): switch to one, forget one, or keep the account
 * signed in now and sign in with another. Switching is manual only.
 */
@Composable
internal fun AgentAccountsSection(
    state: AgentAccountsState,
    signedIn: Boolean,
    actions: AgentAccountActions,
) {
    var removing by remember { mutableStateOf<SavedAgentAccount?>(null) }
    SettingsSection(title = stringResource(R.string.agent_accounts_section)) {
        state.accounts.forEach { account ->
            AccountRow(
                account = account,
                enabled = !state.working,
                onSwitch = { actions.onSwitch(account.id) },
                onRemove = { removing = account },
            )
            SettingsDivider()
        }
        AddAccountRow(enabled = signedIn && !state.working, onClick = actions.onAdd)
        state.problem?.let { problem ->
            Text(
                text = stringResource(problem.messageRes()),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm),
            )
        }
    }
    removing?.let { account ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.agent_accounts_remove_title)) },
            text = {
                // Removing only forgets the saved copy, so the account signed in now, and its models, stay (#925).
                val body = if (account.active) R.string.agent_accounts_remove_body_active else R.string.agent_accounts_remove_body
                Text(stringResource(body, account.label))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        actions.onRemove(account.id)
                        removing = null
                    },
                ) { Text(stringResource(R.string.agent_accounts_remove_confirm)) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun AccountRow(
    account: SavedAgentAccount,
    enabled: Boolean,
    onSwitch: () -> Unit,
    onRemove: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = Spacing.md, end = Spacing.xs, top = Spacing.xs, bottom = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        SettingsIconTile {
            Icon(Icons.Default.AccountCircle, contentDescription = null, modifier = Modifier.size(20.dp))
        }
        Text(
            account.label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (account.active) {
            Text(
                stringResource(R.string.agent_accounts_active),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        } else {
            TextButton(onClick = onSwitch, enabled = enabled) { Text(stringResource(R.string.agent_accounts_switch)) }
        }
        IconButton(onClick = onRemove, enabled = enabled) {
            Icon(
                Icons.Default.Delete,
                contentDescription = stringResource(R.string.agent_accounts_remove_cd, account.label),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun AddAccountRow(
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onClick)
                .padding(horizontal = Spacing.md, vertical = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        SettingsIconTile {
            Icon(Icons.Default.PersonAdd, contentDescription = null, modifier = Modifier.size(20.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                stringResource(R.string.agent_accounts_add),
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(R.string.agent_accounts_add_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun AgentAccountsProblem.messageRes(): Int =
    when (this) {
        AgentAccountsProblem.BUSY -> R.string.agent_accounts_busy
        AgentAccountsProblem.UNKNOWN_ACCOUNT -> R.string.agent_accounts_unknown
        AgentAccountsProblem.FAILED -> R.string.agent_accounts_failed
    }
