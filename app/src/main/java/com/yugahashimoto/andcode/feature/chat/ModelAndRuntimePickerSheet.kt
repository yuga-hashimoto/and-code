package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.data.settings.backupModelsFor
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.ui.runtimeAgentIcon
import com.yugahashimoto.andcode.ui.runtimeTargetLabel
import com.yugahashimoto.andcode.ui.theme.AppShapes
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily
import com.yugahashimoto.andcode.ui.theme.Spacing

private const val MAX_RECENT_MODELS = 3

internal fun isModelPickerDismissAllowed(
    targetValue: SheetValue,
    isListAtTop: Boolean,
): Boolean = targetValue != SheetValue.Hidden || isListAtTop

/**
 * Codex returns models in priority order. The Claude Code catalog lists the CLI's aliases (normally
 * the newest model of each family) before full model ids; sorting by name buried them under older
 * models. Other runtimes use case-insensitive name order.
 */
internal fun List<OpenCodeModel>.inPickerOrder(runtimeId: String?): List<OpenCodeModel> =
    when (runtimeId) {
        LocalAgent.CODEX.targetId, LocalAgent.CLAUDE_CODE.targetId -> this
        else -> sortedBy { it.name.lowercase() }
    }

/**
 * Whether a provider group is shown collapsed (#1015). A search opens every matching group. Otherwise
 * the user's own open or close of the group wins; without one, only the group holding the selected
 * model is open, or the only group there is, so a provider with hundreds of models does not bury
 * the others.
 */
internal fun isProviderGroupCollapsed(
    groupKey: String,
    groupChoices: Map<String, Boolean>,
    holdsSelection: Boolean,
    onlyGroup: Boolean,
    query: String,
): Boolean {
    if (query.isNotBlank()) return false
    val expanded = groupChoices[groupKey] ?: (holdsSelection || onlyGroup)
    return !expanded
}

/** [this] with the group under [groupKey] opened if it was [collapsed], closed otherwise. */
internal fun Map<String, Boolean>.withGroupToggled(
    groupKey: String,
    collapsed: Boolean,
): Map<String, Boolean> = this + (groupKey to collapsed)

/** The groups the user opened or closed, kept while the app runs so each opening of the picker starts as they left it. */
internal object ProviderGroupChoices {
    var choices by mutableStateOf(emptyMap<String, Boolean>())
}

/** A model row's second line: its id, after its provider's name where the row is outside that provider's group. */
internal fun modelRowSubtitle(
    providerName: String?,
    modelId: String,
): String = providerName?.takeIf(String::isNotBlank)?.let { "$it · $modelId" } ?: modelId

/**
 * Adds or removes a backup model (#1081) for the chat's runtime. Provided around the chat screen
 * rather than passed through it: that screen's function is at the size the Android verifier accepts.
 */
val LocalToggleBackupModel = staticCompositionLocalOf<((providerId: String, modelId: String) -> Unit)?> { null }

/**
 * Bottom sheet opened from the chat screen's model chip. Lets the user pick both
 * the execution target (this Android device or a registered remote runtime) and
 * the model to use from the currently selected provider's catalog.
 */
@Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelAndRuntimePickerSheet(
    runtimeTargets: List<RuntimeTarget>,
    selectedRuntimeId: String?,
    onSelectRuntime: (String) -> Unit,
    providers: List<OpenCodeProvider>,
    selectedProviderId: String?,
    selectedModelId: String?,
    onSelectModel: (String, String) -> Unit,
    // Required, with no default: every row draws a star. A caller that forgot these used to get an
    // empty set and a no-op, so its stars rendered but did nothing when tapped.
    favoriteModelKeys: Set<String>,
    onToggleFavorite: (String, String) -> Unit,
    recentModelKeys: List<String> = emptyList(),
    hiddenModelKeys: Set<String> = emptySet(),
    /** True while a conversation is open, where switching runtime continues it instead of starting over. */
    midConversation: Boolean = false,
    /** Backup models as stored in settings (#1081); only the selected runtime's are shown. */
    backupModelKeys: List<String> = emptyList(),
    /** Adds or removes a backup model for the selected runtime; null where backups do not apply. */
    onToggleBackupModel: ((String, String) -> Unit)? = LocalToggleBackupModel.current,
    onConnectProvider: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    val backupKeys =
        remember(backupModelKeys, selectedRuntimeId) {
            selectedRuntimeId?.let { runtimeId -> backupModelsFor(runtimeId, backupModelKeys).map { it.key } }.orEmpty()
        }
    val backupPosition: (String, String) -> Int? = { providerId, modelId ->
        backupKeys.indexOf("$providerId/$modelId").takeIf { it >= 0 }?.plus(1)
    }
    val sheetState =
        rememberModalBottomSheetState(
            confirmValueChange = { targetValue ->
                isModelPickerDismissAllowed(
                    targetValue = targetValue,
                    isListAtTop =
                        listState.firstVisibleItemIndex == 0 &&
                            listState.firstVisibleItemScrollOffset == 0,
                )
            },
        )
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        LazyColumn(
            state = listState,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            item {
                Column {
                    Text(
                        text = stringResource(R.string.picker_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.picker_caption),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item(key = "section_runtime") {
                Column(modifier = Modifier.padding(top = Spacing.md)) {
                    Text(
                        text = stringResource(R.string.section_runtime),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(Spacing.sm))
                    // Matches the drawer's agent switcher: the chosen tab spells out its name,
                    // the others stay compact icons, and a long target list scrolls horizontally.
                    val scrollable = runtimeTargets.size > 4 || runtimeTargets.any { it.agent == null }
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .then(if (scrollable) Modifier.horizontalScroll(rememberScrollState()) else Modifier),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        runtimeTargets.forEach { target ->
                            val selected = target.id == selectedRuntimeId
                            RuntimeTab(
                                target = target,
                                selected = selected,
                                fillRemaining = !scrollable && selected,
                                onClick = { onSelectRuntime(target.id) },
                            )
                        }
                    }
                    if (midConversation) {
                        Spacer(Modifier.height(Spacing.xs))
                        Text(
                            text = stringResource(R.string.picker_continue_caption),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().padding(top = Spacing.md),
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.picker_search)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    shape = AppShapes.pill,
                    colors =
                        OutlinedTextFieldDefaults.colors(
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                            unfocusedBorderColor = Color.Transparent,
                        ),
                )
            }

            item {
                Column {
                    Spacer(Modifier.height(8.dp))
                    HorizontalDivider()
                    SheetSectionHeader(stringResource(R.string.section_model))
                }
            }

            if (providers.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.picker_no_providers),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                }
            } else {
                data class FavoriteEntry(
                    val provider: OpenCodeProvider,
                    val model: OpenCodeModel,
                )

                // By provider first, so same-name models from different providers are not one block (#1014).
                val favoriteEntries =
                    providers.flatMap { provider ->
                        provider.models.values
                            .filter { "${provider.id}/${it.id}" in favoriteModelKeys }
                            .filter { "${provider.id}/${it.id}" !in hiddenModelKeys }
                            .filter { it.status != "deprecated" }
                            .filter { query.isBlank() || it.name.contains(query, true) || it.id.contains(query, true) }
                            .map { FavoriteEntry(provider, it) }
                    }.sortedWith(compareBy({ it.provider.name.lowercase() }, { it.model.name.lowercase() }))

                val recentEntries =
                    recentModelKeys.mapNotNull { key ->
                        val providerId = key.substringBefore('/')
                        val modelId = key.substringAfter('/')
                        val provider = providers.firstOrNull { it.id == providerId } ?: return@mapNotNull null
                        val model = provider.models[modelId] ?: return@mapNotNull null
                        FavoriteEntry(provider, model)
                    }.filter { entry -> "${entry.provider.id}/${entry.model.id}" !in favoriteModelKeys }
                        .filter { entry -> "${entry.provider.id}/${entry.model.id}" !in hiddenModelKeys }
                        .filter { entry -> entry.model.status != "deprecated" }
                        .filter { query.isBlank() || it.model.name.contains(query, true) || it.model.id.contains(query, true) }
                        .take(MAX_RECENT_MODELS)

                if (favoriteEntries.isNotEmpty()) {
                    item {
                        Text(
                            text = stringResource(R.string.section_favorites),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                        )
                    }
                    items(favoriteEntries, key = { "fav-${it.provider.id}-${it.model.id}" }) { entry ->
                        ModelRow(
                            model = entry.model,
                            providerName = entry.provider.name,
                            selected = entry.provider.id == selectedProviderId && entry.model.id == selectedModelId,
                            isFavorite = true,
                            onClick = { onSelectModel(entry.provider.id, entry.model.id) },
                            onToggleFavorite = { onToggleFavorite(entry.provider.id, entry.model.id) },
                            backupPosition = backupPosition(entry.provider.id, entry.model.id),
                            onToggleBackup = onToggleBackupModel?.let { toggle -> { toggle(entry.provider.id, entry.model.id) } },
                        )
                    }
                    item {
                        HorizontalDivider(modifier = Modifier.padding(top = 4.dp))
                    }
                }

                if (recentEntries.isNotEmpty()) {
                    item {
                        Text(
                            text = stringResource(R.string.section_recent),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                        )
                    }
                    items(recentEntries, key = { "recent-${it.provider.id}-${it.model.id}" }) { entry ->
                        ModelRow(
                            model = entry.model,
                            providerName = entry.provider.name,
                            selected = entry.provider.id == selectedProviderId && entry.model.id == selectedModelId,
                            isFavorite = "${entry.provider.id}/${entry.model.id}" in favoriteModelKeys,
                            onClick = { onSelectModel(entry.provider.id, entry.model.id) },
                            onToggleFavorite = { onToggleFavorite(entry.provider.id, entry.model.id) },
                            backupPosition = backupPosition(entry.provider.id, entry.model.id),
                            onToggleBackup = onToggleBackupModel?.let { toggle -> { toggle(entry.provider.id, entry.model.id) } },
                        )
                    }
                    item {
                        HorizontalDivider(modifier = Modifier.padding(top = 4.dp))
                    }
                }

                val groups =
                    providers.map { provider ->
                        provider to
                            provider.models.values
                                // Keep preview and beta models selectable; hide only deprecated entries.
                                .filter { it.status != "deprecated" }
                                .filter { "${provider.id}/${it.id}" !in hiddenModelKeys }
                                .filter { query.isBlank() || it.name.contains(query, true) || it.id.contains(query, true) }
                                .inPickerOrder(selectedRuntimeId)
                    }.filter { (_, models) -> models.isNotEmpty() }
                groups.forEach { (provider, models) ->
                    val groupKey = "$selectedRuntimeId/${provider.id}"
                    val collapsed =
                        isProviderGroupCollapsed(
                            groupKey,
                            ProviderGroupChoices.choices,
                            holdsSelection = provider.id == selectedProviderId,
                            onlyGroup = groups.size == 1,
                            query = query,
                        )
                    item(key = "provider-header-${provider.id}") {
                        ProviderPickerHeader(
                            name = provider.name,
                            modelCount = models.size,
                            collapsed = collapsed,
                            onToggleCollapsed = {
                                // While searching every group is forced open; a tap then would only
                                // flip a hidden flag that surprises the user once the query is cleared.
                                if (query.isBlank()) {
                                    ProviderGroupChoices.choices = ProviderGroupChoices.choices.withGroupToggled(groupKey, collapsed)
                                }
                            },
                        )
                    }
                    if (!collapsed) {
                        items(models, key = { "model-${provider.id}-${it.id}" }) { model ->
                            ModelRow(
                                model = model,
                                selected = provider.id == selectedProviderId && model.id == selectedModelId,
                                isFavorite = "${provider.id}/${model.id}" in favoriteModelKeys,
                                onClick = { onSelectModel(provider.id, model.id) },
                                onToggleFavorite = { onToggleFavorite(provider.id, model.id) },
                                backupPosition = backupPosition(provider.id, model.id),
                                onToggleBackup = onToggleBackupModel?.let { toggle -> { toggle(provider.id, model.id) } },
                            )
                        }
                    }
                }
            }

            if (onConnectProvider != null) {
                item {
                    TextButton(
                        onClick = onConnectProvider,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    ) {
                        Text(stringResource(R.string.picker_connect_provider))
                    }
                }
            }

            item {
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun ProviderPickerHeader(
    name: String,
    modelCount: Int,
    collapsed: Boolean,
    onToggleCollapsed: () -> Unit,
) {
    val stateLabel = stringResource(if (collapsed) R.string.state_collapsed else R.string.state_expanded)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(top = Spacing.sm)
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClick = onToggleCollapsed)
                .semantics { stateDescription = stateLabel }
                .padding(vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Icon(
            imageVector = if (collapsed) Icons.Default.ChevronRight else Icons.Default.ExpandMore,
            contentDescription = stringResource(R.string.cd_expand_collapse),
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = "$name ($modelCount)",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SheetSectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
    )
}

@Composable
private fun RowScope.RuntimeTab(
    target: RuntimeTarget,
    selected: Boolean,
    fillRemaining: Boolean,
    onClick: () -> Unit,
) {
    val label = runtimeTargetLabel(target)
    // Local agents have distinct icons, so only the selected one needs a name. Remote targets share
    // one generic icon and keep their label so separate PCs stay distinguishable.
    val showLabel = selected || target.agent == null
    Surface(
        onClick = onClick,
        modifier =
            Modifier
                .heightIn(min = 44.dp)
                .then(
                    when {
                        fillRemaining -> Modifier.weight(1f)
                        showLabel -> Modifier
                        else -> Modifier.width(44.dp)
                    },
                )
                .semantics { this.selected = selected },
        shape = AppShapes.md,
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        border = if (selected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)) else null,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            Icon(
                painter = painterResource(runtimeAgentIcon(target.agent)),
                contentDescription = if (showLabel) null else label,
                modifier = Modifier.size(18.dp),
            )
            if (showLabel) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * The selected row is tinted and ticked rather than marked by one filled radio among many: in a
 * list of thirty models the current one should be findable at a glance.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PickerRowSurface(
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val clickModifier =
        if (onLongClick == null) {
            Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
        } else {
            Modifier
                .semantics { this.selected = selected }
                .combinedClickable(
                    role = Role.RadioButton,
                    onClick = onClick,
                    onLongClick = onLongClick,
                    onLongClickLabel = onLongClickLabel,
                )
        }
    Surface(
        modifier = Modifier.fillMaxWidth().clip(AppShapes.md).then(clickModifier),
        shape = AppShapes.md,
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            // At least the 48 dp touch target; an agent row has a single line of text.
            modifier = Modifier.heightIn(min = 48.dp).padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.md),
            content = content,
        )
    }
}

/** Marks a model in the runtime's backup list (#1081) with its place in the order they are tried. */
@Composable
private fun BackupModelBadge(position: Int) {
    Text(
        stringResource(R.string.picker_backup_model_badge, position),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.primary,
        maxLines = 1,
    )
}

@Composable
private fun SelectedCheck(selected: Boolean) {
    if (selected) {
        Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
    } else {
        Spacer(Modifier.size(20.dp))
    }
}

@Composable
private fun ModelRow(
    model: OpenCodeModel,
    selected: Boolean,
    isFavorite: Boolean,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit,
    // Outside a provider's own group (Favorites, Recent) the row names its provider (#1014).
    providerName: String? = null,
    /** Where the model stands in the runtime's backup list (#1081), from 1, or null when it is not in it. */
    backupPosition: Int? = null,
    /** Long-press adds the model to the backup list or takes it out; null where backups do not apply. */
    onToggleBackup: (() -> Unit)? = null,
) {
    val backupLabel =
        stringResource(if (backupPosition == null) R.string.picker_backup_model_add else R.string.picker_backup_model_remove)
    PickerRowSurface(selected = selected, onClick = onClick, onLongClick = onToggleBackup, onLongClickLabel = backupLabel) {
        SelectedCheck(selected)
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
            ) {
                Text(
                    model.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                backupPosition?.let { BackupModelBadge(it) }
                // Flags a model whose `variants` map is non-empty, i.e. one that exposes
                // reasoning-effort variants. The actual control lives in the composer's Run
                // settings sheet, which offers it under the exact same condition, so this icon is
                // just a hint for models the sheet already surfaces.
                if (model.variants.isNotEmpty()) {
                    Icon(
                        imageVector = Icons.Default.Psychology,
                        contentDescription = stringResource(R.string.cd_thinking),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp),
                    )
                }
                // The same kind of hint for a Codex model with a fast tier, so the sheet's fast
                // switch is not a surprise that only shows up after the model is picked.
                if (model.codexFastServiceTier != null) {
                    Icon(
                        imageVector = Icons.Default.Bolt,
                        contentDescription = stringResource(R.string.cd_fast_mode),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
            Text(
                modelRowSubtitle(providerName, model.id),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = CodeFontFamily,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        IconButton(onClick = onToggleFavorite, modifier = Modifier.size(36.dp)) {
            Icon(
                imageVector = if (isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                contentDescription = stringResource(R.string.cd_favorite),
                // Primary rather than the amber warning colour, which is too faint on a light background.
                tint = if (isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
