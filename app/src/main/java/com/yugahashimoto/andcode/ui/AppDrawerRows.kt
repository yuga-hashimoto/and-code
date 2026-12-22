package com.yugahashimoto.andcode.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ManageSearch
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.PullRequestStatus
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.ui.components.HapticEvent
import com.yugahashimoto.andcode.ui.components.SessionStatus
import com.yugahashimoto.andcode.ui.components.StatusDot
import com.yugahashimoto.andcode.ui.components.color
import com.yugahashimoto.andcode.ui.components.icon
import com.yugahashimoto.andcode.ui.components.labelRes
import com.yugahashimoto.andcode.ui.components.rememberHaptics
import com.yugahashimoto.andcode.ui.theme.AppShapes
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily
import com.yugahashimoto.andcode.ui.theme.LocalThemeColors
import com.yugahashimoto.andcode.ui.theme.Spacing

@Composable
internal fun DrawerHeader() {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Image(
            painter = painterResource(R.drawable.andcode_logo),
            contentDescription = stringResource(R.string.cd_app_logo),
            modifier = Modifier.size(22.dp),
        )
        Text(
            text = stringResource(R.string.app_name),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun NewChatRow(onClick: () -> Unit) {
    // The one thing the drawer exists to start, so it is the one filled, accent-coloured control.
    // Material3 keeps the touch target at 48dp even though the pill is drawn at 44dp.
    Button(
        onClick = onClick,
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .height(44.dp),
        shape = RoundedCornerShape(100.dp),
        contentPadding = PaddingValues(horizontal = 16.dp),
    ) {
        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.new_chat),
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

@Composable
internal fun DrawerSectionHeader(
    text: String,
    collapsed: Boolean = false,
    onToggle: () -> Unit = {},
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClick = onToggle)
                .padding(start = 18.dp, end = 16.dp, top = 18.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        trailing?.invoke()
        Icon(
            imageVector = if (collapsed) Icons.Default.ChevronRight else Icons.Default.ExpandMore,
            contentDescription = stringResource(R.string.cd_expand_collapse),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
internal fun DrawerSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    hint: String = stringResource(R.string.drawer_search_hint),
) {
    val keyboardController = LocalSoftwareKeyboardController.current
    // The visible field stays compact while the clear button keeps a full 48dp touch target that
    // may extend slightly past the rounded surface.
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(42.dp),
            shape = RoundedCornerShape(100.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
        ) {
            Row(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(start = 14.dp, end = if (query.isEmpty()) 12.dp else 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (query.isEmpty()) {
                        Text(
                            text = hint,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = onQueryChange,
                        modifier = Modifier.fillMaxWidth(),
                        textStyle =
                            MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                        singleLine = true,
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { keyboardController?.hide() }),
                    )
                }
            }
        }
        if (query.isNotEmpty()) {
            IconButton(
                onClick = { onQueryChange("") },
                modifier =
                    Modifier
                        .align(Alignment.CenterEnd)
                        .size(48.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.drawer_search_clear),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
internal fun SelectionActionBar(
    selectedCount: Int,
    allSelectedPinned: Boolean,
    onCancel: () -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
    onTogglePin: () -> Unit,
    /** Offered only while one chat is selected; a name is given to one chat at a time. */
    onRename: (() -> Unit)? = null,
) {
    // Two tiers: the drawer is 288dp wide, and Cancel, the count and four 48dp action buttons do not
    // fit on one line (the count got a few dp and wrapped letter by letter, worse in Japanese).
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.cancel))
            }
            Spacer(Modifier.width(4.dp))
            Text(
                text = stringResource(R.string.drawer_selected_count, selectedCount),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            onRename?.let { rename ->
                SelectionActionButton(Icons.Default.Edit, stringResource(R.string.rename_session), onClick = rename)
            }
            SelectionActionButton(
                icon = Icons.Default.PushPin,
                description =
                    stringResource(
                        if (allSelectedPinned) R.string.drawer_unpin_session else R.string.drawer_pin_session,
                    ),
                onClick = onTogglePin,
            )
            SelectionActionButton(Icons.Default.Archive, stringResource(R.string.drawer_archive_session), onClick = onArchive)
            SelectionActionButton(
                icon = Icons.Default.Delete,
                description = stringResource(R.string.delete_session),
                tint = MaterialTheme.colorScheme.error,
                onClick = onDelete,
            )
        }
    }
}

@Composable
private fun SelectionActionButton(
    icon: ImageVector,
    description: String,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onClick: () -> Unit,
) {
    IconButton(onClick = onClick) {
        Icon(icon, contentDescription = description, tint = tint, modifier = Modifier.size(20.dp))
    }
}

@Composable
internal fun DrawerRecentProjectHeader(
    label: String,
    collapsed: Boolean = false,
    onToggle: () -> Unit = {},
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClick = onToggle)
                .padding(start = 18.dp, end = 16.dp, top = 14.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            Icons.Default.Folder,
            contentDescription = stringResource(R.string.cd_folder),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontFamily = CodeFontFamily,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(
            imageVector = if (collapsed) Icons.Default.ChevronRight else Icons.Default.ExpandMore,
            contentDescription = stringResource(R.string.cd_expand_collapse),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(14.dp),
        )
    }
}

/** Row menu callbacks; the row itself owns the dropdown so it is anchored to that chat. */
internal data class DrawerChatMenuActions(
    val isPinned: Boolean,
    val onTogglePinned: () -> Unit,
    val onRename: () -> Unit,
    val onSelect: () -> Unit,
    val onArchive: () -> Unit,
    val onDelete: () -> Unit,
)

@Suppress("LongMethod", "LongParameterList")
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DrawerChatRow(
    title: String,
    relativeTime: String,
    status: SessionStatus = SessionStatus.IDLE,
    hasAttention: Boolean = false,
    isActive: Boolean = false,
    /** The chat the user is looking at right now; its row is tinted to anchor the drawer. */
    isCurrent: Boolean = false,
    hasUnread: Boolean = false,
    isSelected: Boolean = false,
    selectionMode: Boolean = false,
    indented: Boolean = false,
    /** A sub-chat, stepped in further than the chat that spawned it. */
    nested: Boolean = false,
    /** Null for a remote runtime; the list now spans every agent, so rows have to say which. */
    agent: LocalAgent? = null,
    /** The newest pull request this chat linked, once GitHub has reported its state. */
    pullRequest: PullRequestStatus? = null,
    menuActions: DrawerChatMenuActions? = null,
    onClick: () -> Unit,
    onToggleSelection: () -> Unit = {},
) {
    var menuExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(selectionMode) {
        if (selectionMode) menuExpanded = false
    }
    val actions = menuActions
    val haptics = rememberHaptics()

    Box(modifier = Modifier.fillMaxWidth()) {
        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 1.dp),
            shape = RoundedCornerShape(12.dp),
            color = if (isCurrent || isSelected) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .combinedClickable(
                            onClick = if (selectionMode) onToggleSelection else onClick,
                            onLongClick =
                                if (!selectionMode && actions != null) {
                                    {
                                        haptics.perform(HapticEvent.LONG_PRESS)
                                        menuExpanded = true
                                    }
                                } else {
                                    null
                                },
                        )
                        // TalkBack reads the title, agent and time as one row instead of three stops.
                        .semantics(mergeDescendants = true) {}
                        .padding(
                            start = (if (indented) 14.dp else 10.dp) + if (nested) 20.dp else 0.dp,
                            end = 12.dp,
                            top = 8.dp,
                            bottom = 8.dp,
                        ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (selectionMode) {
                    Checkbox(
                        checked = isSelected,
                        onCheckedChange = { onToggleSelection() },
                        modifier = Modifier.size(20.dp),
                    )
                }
                Box(modifier = Modifier.width(16.dp), contentAlignment = Alignment.Center) {
                    StatusDot(status = status, size = 7.dp)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (hasUnread || isActive) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (agent != null) {
                            Icon(
                                painter = painterResource(agent.iconRes),
                                // The name is written right beside it.
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(12.dp),
                            )
                            Text(
                                text = stringResource(agent.displayNameRes),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (relativeTime.isNotBlank()) {
                            if (agent != null) {
                                Text(
                                    text = "·",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    // A separator only; TalkBack should not read it out.
                                    modifier = Modifier.clearAndSetSemantics {},
                                )
                            }
                            Text(
                                text = relativeTime,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                // The chat's pull request state, so "where did that PR end up" is answerable from
                // the drawer itself instead of opening every conversation.
                pullRequest?.let { tracked ->
                    Icon(
                        imageVector = tracked.state.icon(),
                        contentDescription =
                            stringResource(
                                R.string.cd_pull_request_status,
                                tracked.ref.number,
                                stringResource(tracked.state.labelRes()),
                            ),
                        tint = tracked.state.color(),
                        modifier = Modifier.size(16.dp),
                    )
                }
                // The status dot already turns amber for an approval; the extra marker is for
                // attention the status does not show.
                if (hasAttention) {
                    Box(
                        modifier =
                            Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.error),
                    )
                }
            }
        }

        if (actions != null) {
            DrawerChatRowMenu(
                expanded = menuExpanded,
                actions = actions,
                onDismiss = { menuExpanded = false },
            )
        }
    }
}

@Composable
private fun DrawerChatRowMenu(
    expanded: Boolean,
    actions: DrawerChatMenuActions,
    onDismiss: () -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
    ) {
        DrawerChatMenuItem(
            icon = Icons.Default.PushPin,
            label =
                stringResource(
                    if (actions.isPinned) R.string.drawer_unpin_session else R.string.drawer_pin_session,
                ),
            onClick = {
                onDismiss()
                actions.onTogglePinned()
            },
        )
        DrawerChatMenuItem(
            icon = Icons.Default.Edit,
            label = stringResource(R.string.rename_session),
            onClick = {
                onDismiss()
                actions.onRename()
            },
        )
        DrawerChatMenuItem(
            icon = Icons.Default.Checklist,
            label = stringResource(R.string.select),
            onClick = {
                onDismiss()
                actions.onSelect()
            },
        )
        DrawerChatMenuItem(
            icon = Icons.Default.Archive,
            label = stringResource(R.string.drawer_archive_session),
            onClick = {
                onDismiss()
                actions.onArchive()
            },
        )
        DrawerChatMenuItem(
            icon = Icons.Default.Delete,
            label = stringResource(R.string.delete_session),
            destructive = true,
            onClick = {
                onDismiss()
                actions.onDelete()
            },
        )
    }
}

@Composable
private fun DrawerChatMenuItem(
    icon: ImageVector,
    label: String,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val contentColor = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    DropdownMenuItem(
        text = { Text(text = label, color = contentColor) },
        onClick = onClick,
        leadingIcon = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint =
                    if (destructive) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                modifier = Modifier.size(20.dp),
            )
        },
    )
}

@Suppress("LongMethod")
@Composable
internal fun DrawerChatRows(
    sessions: List<DrawerRecentSession>,
    selectedSessionIds: Set<String>,
    selectionMode: Boolean,
    indented: Boolean,
    menuActions: (DrawerRecentSession) -> DrawerChatMenuActions,
    onOpenSession: (DrawerRecentSession) -> Unit,
    onToggleSelection: (String) -> Unit,
    currentSessionId: String? = null,
) {
    Column {
        sessions.forEach { session ->
            key(session.id) {
                DrawerChatRow(
                    title = session.title.ifBlank { session.id },
                    relativeTime = session.relativeTime,
                    status = session.status,
                    hasAttention = session.hasAttention,
                    isActive = session.isActive,
                    isCurrent = session.id == currentSessionId,
                    hasUnread = session.hasUnread,
                    isSelected = session.id in selectedSessionIds,
                    selectionMode = selectionMode,
                    indented = indented,
                    agent = session.agent,
                    pullRequest = session.pullRequest,
                    menuActions = menuActions(session),
                    onClick = { onOpenSession(session) },
                    onToggleSelection = { onToggleSelection(session.id) },
                )
                // Left out while selecting: the bulk actions act on top-level chats.
                if (!selectionMode) {
                    visibleSubchats(session, currentSessionId).forEach { subchat ->
                        key(subchat.id) {
                            DrawerChatRow(
                                title = subchat.title,
                                relativeTime = subchat.relativeTime,
                                status = subchat.status,
                                isActive = subchat.isActive,
                                isCurrent = subchat.id == currentSessionId,
                                hasUnread = subchat.hasUnread,
                                indented = indented,
                                nested = true,
                                onClick = { onOpenSession(subchat) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DrawerDestinationRow(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier =
            modifier
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onClick)
                .heightIn(min = 48.dp)
                .padding(horizontal = 4.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        // Four share the row, so a long label ("Programaciones", "Использование") wraps rather
        // than being cut short.
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
internal fun DeleteSelectionDialog(
    selectedCount: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.delete_session_title)) },
        text = { Text(stringResource(R.string.drawer_delete_selected_body, selectedCount)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
internal fun DrawerSearchMessagesRow(
    query: String,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            Icons.AutoMirrored.Filled.ManageSearch,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = stringResource(R.string.drawer_search_messages, query),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The way into the inbox, with what is in it at a glance: how many chats wait on the user and how
 * many are running, across every agent - so a run on another agent is not out of sight.
 */
@Composable
internal fun InboxRow(
    waiting: Int,
    running: Int,
    onClick: () -> Unit,
) {
    val tc = LocalThemeColors.current
    val label = stringResource(R.string.inbox_title)
    val description = stringResource(R.string.inbox_row_description, waiting, running)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.sm)
                .clip(AppShapes.md)
                .clickable(onClick = onClick)
                .semantics(mergeDescendants = true) { contentDescription = description }
                .padding(horizontal = Spacing.md, vertical = 10.dp)
                .testTag("drawer-inbox"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        Icon(
            Icons.Outlined.Inbox,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        if (running > 0) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                StatusDot(SessionStatus.RUNNING, size = 6.dp)
                Text(
                    running.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = CodeFontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (waiting > 0) {
            Surface(shape = AppShapes.pill, color = tc.warning, contentColor = MaterialTheme.colorScheme.surface) {
                Text(
                    text = waiting.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp),
                )
            }
        }
    }
}

/**
 * Explicit action shown only when the user opts into importing Claude Code terminal sessions.
 *
 * Keeps transcript scanning strictly on-demand rather than running automatically on every drawer
 * refresh.
 */
@Composable
internal fun ImportFromTerminalRow(
    importing: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.sm)
                .clip(AppShapes.md)
                .clickable(enabled = !importing, onClick = onClick)
                .padding(horizontal = Spacing.md, vertical = 10.dp)
                .testTag("drawer-import-terminal"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        Icon(
            Icons.Default.Terminal,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = stringResource(R.string.drawer_import_from_terminal),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        if (importing) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
            )
        }
    }
}
