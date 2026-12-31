package com.yugahashimoto.andcode.feature.workspace

import android.text.format.DateFormat
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import com.yugahashimoto.andcode.runtime.local.DevelopmentToolGroup
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeDiagnostics
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeDiagnosticsCollector
import com.yugahashimoto.andcode.ui.components.InstallStepDetails
import com.yugahashimoto.andcode.ui.components.RuntimeOperationResultCard
import com.yugahashimoto.andcode.ui.components.RuntimeUpdateProgressCard
import com.yugahashimoto.andcode.ui.components.SectionCard
import com.yugahashimoto.andcode.ui.components.StatusChip
import com.yugahashimoto.andcode.ui.components.displayName
import com.yugahashimoto.andcode.ui.components.formatRuntimeBytes
import com.yugahashimoto.andcode.ui.components.formatRuntimeDuration
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily
import java.util.Date

@Composable
fun LocalRuntimeManagementScreen(
    state: LocalRuntimeManagementUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onRepair: () -> Unit,
    toolGroupActions: DevelopmentToolGroupActions,
    onRequestDelete: () -> Unit,
    onDismissDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
) {
    val busy = state.runtimeStatus.isBusy() || state.isDeleting
    Scaffold(
        // The window is drawn edge-to-edge (MainActivity), so it no longer shrinks for the keyboard.
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.local_runtime_screen_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.nav_back))
                    }
                },
                actions = {
                    IconButton(
                        onClick = onRefresh,
                        enabled = !state.isLoading && !busy,
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.refresh_diagnostics_description))
                    }
                },
            )
        },
    ) { paddingValues ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            RuntimeStatusBannerCards(state)
            RuntimeSummaryCard(state.runtimeStatus, state.diagnostics)
            RuntimeStorageCard(state.diagnostics, state.isLoading)
            if (state.runtimeEnvironmentInstalled) {
                DevelopmentToolsCard(
                    state = state,
                    busy = busy || state.isApplyingToolGroups,
                    actions = toolGroupActions,
                )
            }
            RuntimeToolsCard(state)
            RuntimeLogsCard(state.diagnostics?.logTail, state.isLoading)
            if (state.runtimeStatus.isInstalled()) {
                RuntimeManagementCard(
                    busy = busy || state.isLoading,
                    isDeleting = state.isDeleting,
                    onRepair = onRepair,
                    onRequestDelete = onRequestDelete,
                )
            }
            state.error?.let { error ->
                RuntimeErrorCard(stringResource(R.string.operation_failed_title), error)
            }
        }
    }
    if (state.showDeleteConfirmation) {
        RuntimeDeleteConfirmationDialog(onDismissDelete = onDismissDelete, onConfirmDelete = onConfirmDelete)
    }
}

@Composable
private fun RuntimeStatusBannerCards(state: LocalRuntimeManagementUiState) {
    (state.runtimeStatus as? LocalRuntimeStatus.Updating)?.let { status ->
        RuntimeUpdateProgressCard(status)
    }
    (state.runtimeStatus as? LocalRuntimeStatus.Installing)?.let { status ->
        SectionCard {
            InstallStepDetails(
                step = status.step,
                overallProgress = status.progress,
                headingStyle = MaterialTheme.typography.bodyLarge,
                headingWeight = FontWeight.Medium,
            )
        }
    }
    state.lastOperation?.let { operation ->
        RuntimeOperationResultCard(operation)
    }
}

@Composable
private fun RuntimeDeleteConfirmationDialog(
    onDismissDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismissDelete,
        title = { Text(stringResource(R.string.delete_runtime_confirm_title)) },
        text = { Text(stringResource(R.string.delete_runtime_confirm_body)) },
        confirmButton = {
            TextButton(onClick = onConfirmDelete) {
                Text(stringResource(R.string.delete_completely), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissDelete) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun DevelopmentToolsCard(
    state: LocalRuntimeManagementUiState,
    busy: Boolean,
    actions: DevelopmentToolGroupActions,
) {
    val environment = state.environmentState
    val hasInstalledGroups = environment.installedAlpineToolGroups.isNotEmpty()
    val hasInstalls = state.groupsToInstall.isNotEmpty()
    val hasExclusionChanges = state.pendingExcludedToolGroupsOnRebuild != environment.excludedToolGroupsOnRebuild
    val missingForAntigravity = DevelopmentToolGroup.entries.filter { it in state.missingDebianToolGroups }
    val buttonLabel =
        when {
            hasInstalls && hasExclusionChanges -> stringResource(R.string.tool_groups_apply_button)
            hasInstalls -> stringResource(R.string.tool_groups_install_selected_button)
            else -> stringResource(R.string.tool_groups_save_selection_button)
        }
    SectionCard {
        Text(
            stringResource(R.string.full_development_tools_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.full_development_tools_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        DevelopmentToolGroup.entries.forEach { group ->
            DevelopmentToolGroupRow(
                group = group,
                checked = group in state.selectedToolGroups,
                installed = group in environment.installedAlpineToolGroups,
                excludedOnRebuild = group in environment.excludedToolGroupsOnRebuild,
                includesDebian = environment.includesDebian,
                enabled = !busy,
                onToggle = { actions.onToggleGroup(group) },
            )
        }
        if (missingForAntigravity.isNotEmpty()) {
            AntigravityToolGroupsRow(
                missingGroups = missingForAntigravity,
                checked = state.installForAntigravity,
                enabled = !busy,
                onToggle = actions.onToggleInstallForAntigravity,
            )
        }
        if (hasInstalledGroups) {
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.tool_groups_untick_rebuild_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(10.dp))
        Button(
            onClick = actions.onApply,
            enabled = !busy && state.hasToolGroupChanges,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Default.Build, contentDescription = null)
            Spacer(Modifier.padding(horizontal = 4.dp))
            Text(buttonLabel)
        }
    }
}

@Composable
private fun AntigravityToolGroupsRow(
    missingGroups: List<DevelopmentToolGroup>,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    val groupNames = missingGroups.map { stringResource(it.displayNameRes) }.joinToString(", ")
    val debianSizeMb = missingGroups.sumOf(DevelopmentToolGroup::debianSizeMb)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Checkbox,
                    onValueChange = { onToggle() },
                )
                .padding(vertical = 8.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.tool_groups_install_for_antigravity_title),
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = stringResource(R.string.tool_groups_install_for_antigravity_summary, groupNames, debianSizeMb),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DevelopmentToolGroupRow(
    group: DevelopmentToolGroup,
    checked: Boolean,
    installed: Boolean,
    excludedOnRebuild: Boolean,
    includesDebian: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Checkbox,
                    onValueChange = { onToggle() },
                )
                .padding(vertical = 8.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
        )
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(group.displayNameRes),
                    modifier = Modifier.weight(1f),
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = stringResource(R.string.tool_group_approx_size_mb, group.approximateSizeMb(includesDebian)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = stringResource(group.contentsRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (installed) {
                Spacer(Modifier.height(2.dp))
                DevelopmentToolGroupStatusLine(excludedOnRebuild = excludedOnRebuild)
            }
        }
    }
}

@Composable
private fun DevelopmentToolGroupStatusLine(excludedOnRebuild: Boolean) {
    val tint =
        if (excludedOnRebuild) {
            MaterialTheme.colorScheme.onSurfaceVariant
        } else {
            MaterialTheme.colorScheme.primary
        }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = if (excludedOnRebuild) Icons.Default.Schedule else Icons.Default.CheckCircle,
            contentDescription = null,
            modifier = Modifier.size(14.dp),
            tint = tint,
        )
        Text(
            text =
                stringResource(
                    if (excludedOnRebuild) {
                        R.string.tool_group_status_excluded_on_rebuild
                    } else {
                        R.string.tool_group_status_installed
                    },
                ),
            style = MaterialTheme.typography.labelSmall,
            color = tint,
        )
    }
}

@Composable
private fun RuntimeSummaryCard(
    status: LocalRuntimeStatus,
    diagnostics: LocalRuntimeDiagnostics?,
) {
    SectionCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                stringResource(R.string.opencode_service_status),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            StatusChip(
                text = status.displayName(),
                active = status is LocalRuntimeStatus.Ready,
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            stringResource(R.string.local_runtime_shared_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        MetricRow("ABI", diagnostics?.abi ?: android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
        diagnostics?.process?.let { process ->
            MetricRow("PID", process.pid?.toString() ?: stringResource(R.string.unavailable_value))
            MetricRow(
                stringResource(R.string.memory_label),
                process.rssBytes?.let(::formatRuntimeBytes) ?: stringResource(R.string.unavailable_value),
            )
            MetricRow(stringResource(R.string.uptime_label), formatRuntimeDuration(process.uptimeMillis))
            if (process.restartCount > 0) {
                MetricRow(stringResource(R.string.runtime_restarts_label), process.restartCount.toString())
            }
            val exitCode = process.lastExitCode
            val exitAt = process.lastExitAtMillis
            if (exitCode != null && exitAt != null) {
                val time = DateFormat.getTimeFormat(LocalContext.current).format(Date(exitAt))
                MetricRow(
                    stringResource(R.string.runtime_last_exit_label),
                    stringResource(R.string.runtime_last_exit_value, exitCode, time),
                )
            }
        }
    }
}

@Composable
private fun RuntimeStorageCard(
    diagnostics: LocalRuntimeDiagnostics?,
    loading: Boolean,
) {
    SectionCard {
        Text(stringResource(R.string.storage_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(10.dp))
        val waiting = if (loading) stringResource(R.string.runtime_scanning) else "—"
        MetricRow(
            stringResource(R.string.runtime_usage_label),
            diagnostics?.runtimeBytes?.let(::formatRuntimeBytes) ?: waiting,
            scanning = diagnostics?.storageScanning == true,
        )
        MetricRow(stringResource(R.string.device_free_space_label), diagnostics?.freeBytes?.let(::formatRuntimeBytes) ?: "—")
    }
}

@Composable
private fun RuntimeToolsCard(state: LocalRuntimeManagementUiState) {
    SectionCard {
        Text(stringResource(R.string.required_tools_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        val results = state.diagnostics?.tools.orEmpty()
        val tools = LocalRuntimeDiagnosticsCollector.toolDefinitions(state.environmentState.installedAlpineToolGroups)
        tools.forEachIndexed { index, definition ->
            val tool = results.getOrNull(index)?.takeIf { it.id == definition.id }
            val checking = state.isLoading && state.diagnostics != null && index == results.size
            val pending =
                when {
                    !state.isLoading -> "—"
                    checking -> stringResource(R.string.runtime_check_active)
                    else -> stringResource(R.string.runtime_check_pending)
                }
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when {
                    tool != null ->
                        Icon(
                            imageVector = if (tool.available) Icons.Default.CheckCircle else Icons.Default.Error,
                            contentDescription = stringResource(R.string.cd_tool_status),
                            tint = if (tool.available) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                    checking -> CircularProgressIndicator(modifier = Modifier.size(24.dp).padding(2.dp), strokeWidth = 2.dp)
                    else -> Icon(Icons.Default.Schedule, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Column(modifier = Modifier.weight(1f)) {
                    val label =
                        if (definition.id == "ca-certificates") {
                            stringResource(
                                R.string.diagnostics_tool_ca_certificates,
                            )
                        } else {
                            definition.label
                        }
                    Text(label, fontWeight = FontWeight.Medium)
                    Text(
                        tool?.detail ?: pending,
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun RuntimeLogsCard(
    logTail: String?,
    loading: Boolean,
) {
    SectionCard {
        Text(stringResource(R.string.latest_logs_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        if (logTail == null && loading) {
            Text(stringResource(R.string.runtime_loading))
        } else if (logTail.isNullOrBlank()) {
            Text(stringResource(R.string.no_logs), color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(240.dp),
            ) {
                Text(
                    text = logTail,
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState()),
                    fontFamily = CodeFontFamily,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun RuntimeManagementCard(
    busy: Boolean,
    isDeleting: Boolean,
    onRepair: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    SectionCard {
        Text(stringResource(R.string.management_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(10.dp))
        Button(
            onClick = onRepair,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Default.Build, contentDescription = stringResource(R.string.cd_repair))
            Spacer(Modifier.padding(horizontal = 4.dp))
            Text(stringResource(R.string.repair_and_resetup_button))
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = onRequestDelete,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (isDeleting) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                Icon(
                    Icons.Default.DeleteForever,
                    contentDescription = stringResource(R.string.cd_delete_runtime),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.padding(horizontal = 4.dp))
            Text(
                if (isDeleting) stringResource(R.string.deleting_label) else stringResource(R.string.delete_runtime_completely_button),
                color = MaterialTheme.colorScheme.error,
            )
        }
        Text(
            stringResource(R.string.delete_runtime_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun RuntimeErrorCard(
    title: String,
    detail: String,
) {
    SectionCard {
        Text(title, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
        Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun MetricRow(
    label: String,
    value: String,
    scanning: Boolean = false,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            label,
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (scanning) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
        }
        Text(
            value,
            modifier = Modifier.weight(1f),
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
        )
    }
}

private fun LocalRuntimeStatus.isInstalled(): Boolean =
    this !is LocalRuntimeStatus.NotInstalled && this !is LocalRuntimeStatus.UnsupportedAbi

private fun LocalRuntimeStatus.isBusy(): Boolean =
    this is LocalRuntimeStatus.Installing ||
        this is LocalRuntimeStatus.Updating
