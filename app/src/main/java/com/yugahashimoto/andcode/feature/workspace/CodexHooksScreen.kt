package com.yugahashimoto.andcode.feature.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.local.CodexHook
import com.yugahashimoto.andcode.runtime.local.CodexHooksListing
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily
import kotlinx.coroutines.CancellationException

private sealed interface HooksState {
    data object Loading : HooksState

    data object Unavailable : HooksState

    data object Failed : HooksState

    data class Loaded(val listing: CodexHooksListing) : HooksState
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CodexHooksScreen(
    directory: String,
    loadHooks: suspend (String) -> CodexHooksListing?,
    onBack: () -> Unit,
    onOpenTerminal: () -> Unit,
) {
    var refresh by remember(directory) { mutableIntStateOf(0) }
    val state by produceState<HooksState>(HooksState.Loading, directory, refresh) {
        value = HooksState.Loading
        value =
            runCatching { loadHooks(directory) }
                .onFailure { if (it is CancellationException) throw it }
                .fold(
                    onSuccess = { listing -> listing?.let { HooksState.Loaded(it) } ?: HooksState.Unavailable },
                    onFailure = { HooksState.Failed },
                )
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.codex_hooks_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.nav_back))
                    }
                },
                actions = {
                    IconButton(onClick = onOpenTerminal) {
                        Icon(Icons.Default.Terminal, contentDescription = stringResource(R.string.tab_type_terminal))
                    }
                    IconButton(onClick = { refresh++ }, enabled = state != HooksState.Loading) {
                        Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.refresh))
                    }
                },
            )
        },
    ) { padding ->
        CodexHooksContent(state, directory, Modifier.fillMaxSize().padding(padding))
    }
}

@Composable
private fun CodexHooksContent(
    state: HooksState,
    directory: String,
    modifier: Modifier,
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(directory, style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(R.string.codex_hooks_review_hint, "codex", "/hooks"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        when (state) {
            HooksState.Loading -> item { CircularProgressIndicator() }
            HooksState.Unavailable -> item { Text(stringResource(R.string.codex_hooks_unavailable)) }
            HooksState.Failed -> item { Text(stringResource(R.string.codex_hooks_load_failed)) }
            is HooksState.Loaded -> {
                val listing = state.listing
                if (listing.hooks.isEmpty() && listing.errors.isEmpty()) {
                    item { Text(stringResource(R.string.codex_hooks_empty)) }
                }
                items(listing.errors) { error ->
                    Text(error.path, style = MaterialTheme.typography.bodySmall)
                    Text(error.message, color = MaterialTheme.colorScheme.error)
                }
                items(listing.warnings) { warning -> Text(warning) }
                items(listing.hooks) { hook -> CodexHookCard(hook) }
            }
        }
    }
}

@Composable
private fun CodexHookCard(hook: CodexHook) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(hook.eventName, style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(R.string.codex_hooks_source, hook.source, hook.sourcePath),
                style = MaterialTheme.typography.bodySmall,
            )
            val handler =
                when (hook.handlerType) {
                    "command" -> hook.command ?: hook.handlerType
                    "mcpTool" -> listOfNotNull(hook.server, hook.tool).joinToString(" / ").ifEmpty { hook.handlerType }
                    else -> hook.handlerType
                }
            SelectionContainer {
                Text(handler, style = MaterialTheme.typography.bodyMedium, fontFamily = CodeFontFamily)
            }
            Text(stringResource(R.string.codex_hooks_timeout, hook.timeoutSec), style = MaterialTheme.typography.bodySmall)
            if (hook.async) {
                Text(stringResource(R.string.codex_hooks_async), style = MaterialTheme.typography.bodySmall)
            }
            hook.trustStatus?.let { status ->
                val label =
                    when (status) {
                        "trusted" -> stringResource(R.string.codex_hooks_trusted)
                        "untrusted" -> stringResource(R.string.codex_hooks_untrusted)
                        "modified" -> stringResource(R.string.codex_hooks_modified)
                        "managed" -> stringResource(R.string.codex_hooks_managed)
                        else -> status
                    }
                Text(stringResource(R.string.codex_hooks_trust, label), style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}
