package com.yugahashimoto.andcode.feature.archive

import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.ui.components.HapticEvent
import com.yugahashimoto.andcode.ui.components.rememberHaptics
import com.yugahashimoto.andcode.ui.theme.AppShapes
import com.yugahashimoto.andcode.ui.theme.Spacing

/** Which chats a "delete forever" confirmation is about. */
private sealed interface DeleteRequest {
    val chats: List<ArchivedChat>

    data class Some(override val chats: List<ArchivedChat>) : DeleteRequest

    data class All(override val chats: List<ArchivedChat>) : DeleteRequest
}

/**
 * Every archived chat, across all agents, in one place: search them, open one to read it, restore
 * it to the drawer, or delete it for good. Long-press starts a multi-select for doing either to
 * several at once. Deleting from here is permanent, so it always asks first.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArchiveScreen(
    state: ArchiveUiState,
    relativeTime: (Long) -> String,
    onOpen: (ArchivedChat) -> Unit,
    onRestore: (List<ArchivedChat>) -> Unit,
    onDeleteForever: (List<ArchivedChat>) -> Unit,
    onConsumeOutcome: () -> Unit,
    onOpenAutoArchiveSettings: () -> Unit,
    onBack: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var selectedKeys by rememberSaveable { mutableStateOf(setOf<String>()) }
    var menuOpen by remember { mutableStateOf(false) }
    var deleteRequest by remember { mutableStateOf<DeleteRequest?>(null) }
    val visible = filterArchivedChats(state.chats, query)
    // A chat restored or deleted while selected drops out of the selection with it.
    val selected = state.chats.filter { it.key in selectedKeys }
    val selectionMode = selected.isNotEmpty()
    val haptics = rememberHaptics()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current

    LaunchedEffect(state.outcome) {
        val outcome = state.outcome ?: return@LaunchedEffect
        // Shown before it is consumed: consuming first changes this effect's key, which cancels the
        // snackbar while it is still on screen.
        snackbarHostState.showSnackbar(outcomeMessage(context, outcome))
        onConsumeOutcome()
    }

    fun toggle(chat: ArchivedChat) {
        selectedKeys = if (chat.key in selectedKeys) selectedKeys - chat.key else selectedKeys + chat.key
    }

    Scaffold(
        // The window is drawn edge-to-edge (MainActivity), so it no longer shrinks for the keyboard.
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (selectionMode) {
                            stringResource(R.string.drawer_selected_count, selected.size)
                        } else {
                            stringResource(R.string.archive_title)
                        },
                    )
                },
                navigationIcon = {
                    if (selectionMode) {
                        IconButton(onClick = { selectedKeys = emptySet() }) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.cancel))
                        }
                    } else {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.nav_back))
                        }
                    }
                },
                actions = {
                    if (selectionMode) {
                        IconButton(
                            enabled = !state.busy,
                            onClick = {
                                onRestore(selected)
                                selectedKeys = emptySet()
                            },
                        ) {
                            Icon(Icons.Default.Unarchive, contentDescription = stringResource(R.string.archive_restore))
                        }
                        IconButton(enabled = !state.busy, onClick = { deleteRequest = DeleteRequest.Some(selected) }) {
                            Icon(Icons.Default.DeleteForever, contentDescription = stringResource(R.string.archive_delete_forever))
                        }
                    } else if (state.chats.isNotEmpty()) {
                        Box {
                            IconButton(onClick = { menuOpen = true }) {
                                Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.archive_more_actions))
                            }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.archive_delete_all)) },
                                    leadingIcon = { Icon(Icons.Default.DeleteForever, contentDescription = null) },
                                    enabled = !state.busy,
                                    onClick = {
                                        menuOpen = false
                                        deleteRequest = DeleteRequest.All(state.chats)
                                    },
                                )
                            }
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        when {
            state.loading ->
                Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            state.chats.isEmpty() ->
                ArchiveEmptyState(
                    onOpenAutoArchiveSettings = onOpenAutoArchiveSettings,
                    modifier = Modifier.fillMaxSize().padding(padding),
                )
            else ->
                LazyColumn(modifier = Modifier.fillMaxSize().padding(padding).testTag("archive-list")) {
                    item(key = "search") {
                        ArchiveSearchField(
                            query = query,
                            onQueryChange = { newQuery ->
                                query = newQuery
                                // As in the drawer: a bulk action only ever reaches chats on screen.
                                val shown = filterArchivedChats(state.chats, newQuery).mapTo(HashSet()) { it.key }
                                selectedKeys = selectedKeys.intersect(shown)
                            },
                        )
                    }
                    if (visible.isEmpty()) {
                        item(key = "no-results") {
                            Text(
                                text = stringResource(R.string.drawer_search_no_results),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = Spacing.screenEdge, vertical = Spacing.lg),
                            )
                        }
                    }
                    items(visible, key = { it.key }) { chat ->
                        val archivedAt = chat.session.time.archived
                        ArchivedChatRow(
                            chat = chat,
                            // Codex and older Claude Code and Antigravity archives have no archive time;
                            // those show their last activity, plain, as the drawer does.
                            archivedLabel =
                                if (archivedAt != null) {
                                    stringResource(R.string.archive_archived_ago, relativeTime(archivedAt))
                                } else {
                                    relativeTime(chat.session.time.updated ?: chat.session.time.created)
                                },
                            selected = chat.key in selectedKeys,
                            selectionMode = selectionMode,
                            enabled = !state.busy,
                            onClick = { if (selectionMode) toggle(chat) else onOpen(chat) },
                            onLongClick = {
                                haptics.perform(HapticEvent.LONG_PRESS)
                                toggle(chat)
                            },
                            onRestore = { onRestore(listOf(chat)) },
                            onDelete = { deleteRequest = DeleteRequest.Some(listOf(chat)) },
                        )
                        HorizontalDivider()
                    }
                    item(key = "end") { Spacer(Modifier.height(Spacing.xxl)) }
                }
        }
    }

    deleteRequest?.let { request ->
        DeleteForeverDialog(
            request = request,
            onConfirm = {
                onDeleteForever(request.chats)
                selectedKeys = emptySet()
                deleteRequest = null
            },
            onDismiss = { deleteRequest = null },
        )
    }
}

private fun outcomeMessage(
    context: Context,
    outcome: ArchiveOutcome,
): String {
    val resources = context.resources
    if (outcome.failed == 0) {
        val plural = if (outcome.action == ArchiveAction.RESTORE) R.plurals.archive_restored else R.plurals.archive_deleted
        return resources.getQuantityString(plural, outcome.succeeded, outcome.succeeded)
    }
    val reason =
        when (outcome.failure) {
            ArchiveFailure.UNSUPPORTED -> context.getString(R.string.archive_reason_unsupported)
            ArchiveFailure.ERROR, null -> outcome.errorMessage ?: context.getString(R.string.error_opencode_operation)
        }
    val failed = if (outcome.action == ArchiveAction.RESTORE) R.string.archive_restore_failed else R.string.archive_delete_failed
    return context.getString(failed, outcome.failed, reason)
}

@Composable
private fun DeleteForeverDialog(
    request: DeleteRequest,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val chats = request.chats
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                when {
                    request is DeleteRequest.All -> stringResource(R.string.archive_delete_all_title)
                    chats.size == 1 -> stringResource(R.string.archive_delete_one_title, archivedTitle(chats.first()))
                    else -> pluralStringResource(R.plurals.archive_delete_many_title, chats.size, chats.size)
                },
            )
        },
        text = { Text(stringResource(R.string.archive_delete_body)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.archive_delete_forever), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun archivedTitle(chat: ArchivedChat): String = chat.session.title.ifBlank { stringResource(R.string.new_chat) }

@Composable
private fun ArchiveEmptyState(
    onOpenAutoArchiveSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = Spacing.xxl).testTag("archive-empty"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Surface(shape = AppShapes.pill, color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)) {
            Icon(
                Icons.Default.Inventory2,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(Spacing.lg).size(32.dp),
            )
        }
        Spacer(Modifier.height(Spacing.lg))
        Text(stringResource(R.string.archive_empty_title), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(Spacing.sm))
        Text(
            stringResource(R.string.archive_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(Spacing.xl))
        FilledTonalButton(onClick = onOpenAutoArchiveSettings) {
            Text(stringResource(R.string.archive_auto_archive_settings))
        }
    }
}

@Composable
private fun ArchiveSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.screenEdge, vertical = Spacing.sm),
        placeholder = { Text(stringResource(R.string.archive_search_hint)) },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Default.Clear, contentDescription = stringResource(R.string.drawer_search_clear))
                }
            }
        },
        singleLine = true,
        shape = AppShapes.md,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ArchivedChatRow(
    chat: ArchivedChat,
    archivedLabel: String,
    selected: Boolean,
    selectionMode: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onRestore: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .combinedClickable(onClick = onClick, onLongClick = if (selectionMode) null else onLongClick)
                // TalkBack reads the title, agent and time as one row instead of three stops.
                .semantics(mergeDescendants = true) {}
                .padding(start = Spacing.screenEdge, end = Spacing.xs, top = Spacing.sm, bottom = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        if (selectionMode) {
            Checkbox(checked = selected, onCheckedChange = { onClick() })
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = archivedTitle(chat),
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                chat.agent?.let { agent ->
                    Icon(
                        painter = painterResource(agent.iconRes),
                        contentDescription = stringResource(agent.displayNameRes),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp),
                    )
                }
                Text(
                    text = listOfNotNull(archivedProjectName(chat), archivedLabel).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!selectionMode) {
            Box {
                IconButton(enabled = enabled, onClick = { menuOpen = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.archive_more_actions))
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.archive_restore)) },
                        leadingIcon = { Icon(Icons.Default.Unarchive, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onRestore()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.archive_delete_forever), color = MaterialTheme.colorScheme.error) },
                        leadingIcon = {
                            Icon(Icons.Default.DeleteForever, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                        },
                        onClick = {
                            menuOpen = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}
