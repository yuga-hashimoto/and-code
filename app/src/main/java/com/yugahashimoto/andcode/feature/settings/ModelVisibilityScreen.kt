package com.yugahashimoto.andcode.feature.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.ui.theme.Spacing

@Composable
fun ModelVisibilityScreen(
    providers: List<OpenCodeProvider>,
    hiddenModelKeys: Set<String>,
    onToggleModelVisibility: (String, String) -> Unit,
    onSetModelsVisible: (String, List<String>, Boolean) -> Unit,
    onBack: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var collapsedProviderIds by rememberSaveable { mutableStateOf(listOf<String>()) }

    SettingsScaffold(
        title = stringResource(R.string.model_visibility_title),
        onBack = onBack,
    ) { padding ->
        LazyColumn(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.hairline),
        ) {
            item {
                ModelVisibilityIntro(query = query, onQueryChange = { query = it })
            }

            providers.forEach { provider ->
                val models =
                    provider.models.values
                        .filter { it.status != "deprecated" }
                        .filter { query.isBlank() || it.name.contains(query, true) || it.id.contains(query, true) }
                        .sortedBy { it.name.lowercase() }

                if (models.isNotEmpty()) {
                    // A search shows its matches even inside a collapsed provider.
                    val collapsed = query.isBlank() && provider.id in collapsedProviderIds
                    val visibleCount = models.count { "${provider.id}/${it.id}" !in hiddenModelKeys }
                    item(key = "vis-header-${provider.id}") {
                        ProviderVisibilityHeader(
                            name = provider.name,
                            visibleCount = visibleCount,
                            total = models.size,
                            collapsed = collapsed,
                            onToggleCollapsed = {
                                // Search forces every group open; ignore taps so no hidden flag flips.
                                if (query.isBlank()) collapsedProviderIds = collapsedProviderIds.toggled(provider.id)
                            },
                            onSetAllVisible = { visible ->
                                onSetModelsVisible(provider.id, models.map { it.id }, visible)
                            },
                        )
                    }
                    if (!collapsed) {
                        items(models, key = { "vis-${provider.id}-${it.id}" }) { model ->
                            ModelVisibilityRow(
                                name = model.name,
                                id = model.id,
                                visible = "${provider.id}/${model.id}" !in hiddenModelKeys,
                                onToggle = { onToggleModelVisibility(provider.id, model.id) },
                            )
                        }
                    }
                    item(key = "vis-divider-${provider.id}") {
                        HorizontalDivider(modifier = Modifier.padding(top = Spacing.xs))
                    }
                }
            }

            item {
                Spacer(Modifier.padding(bottom = Spacing.xxl))
            }
        }
    }
}

@Composable
private fun ProviderVisibilityHeader(
    name: String,
    visibleCount: Int,
    total: Int,
    collapsed: Boolean,
    onToggleCollapsed: () -> Unit,
    onSetAllVisible: (Boolean) -> Unit,
) {
    val state = providerVisibilityState(visibleCount, total)
    val toggleAllLabel = stringResource(R.string.model_visibility_toggle_all, name)
    val stateLabel = stringResource(if (collapsed) R.string.state_collapsed else R.string.state_expanded)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(top = Spacing.lg)
                .clickable(role = Role.Button, onClick = onToggleCollapsed)
                .semantics { stateDescription = stateLabel },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        Icon(
            imageVector = if (collapsed) Icons.Default.ChevronRight else Icons.Default.ExpandMore,
            contentDescription = stringResource(R.string.cd_expand_collapse),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = "$name ($visibleCount/$total)",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        TriStateCheckbox(
            state = state,
            onClick = { onSetAllVisible(showAllOnToggle(state)) },
            modifier = Modifier.semantics { contentDescription = toggleAllLabel },
        )
    }
}

@Composable
private fun ModelVisibilityRow(
    name: String,
    id: String,
    visible: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        Checkbox(checked = visible, onCheckedChange = { onToggle() })
        Column(modifier = Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            Text(
                id,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

private fun List<String>.toggled(id: String): List<String> = if (id in this) this - id else this + id

@Composable
private fun ModelVisibilityIntro(
    query: String,
    onQueryChange: (String) -> Unit,
) {
    Column {
        Text(
            text = stringResource(R.string.model_visibility_caption),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = Spacing.sm),
        )
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = stringResource(R.string.cd_search)) },
            label = { Text(stringResource(R.string.picker_search)) },
        )
    }
}

internal fun providerVisibilityState(
    visibleCount: Int,
    total: Int,
): ToggleableState =
    when (visibleCount) {
        total -> ToggleableState.On
        0 -> ToggleableState.Off
        else -> ToggleableState.Indeterminate
    }

/** Like other parent checkboxes, a mixed group shows all of its models; a fully shown group hides them all. */
internal fun showAllOnToggle(state: ToggleableState): Boolean = state != ToggleableState.On
