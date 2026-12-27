package com.yugahashimoto.andcode.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R

/**
 * The chats whose folded sub-chats the user opened. Kept above the lists, so a chat's choice survives
 * its row leaving the list for a while: a search, selection mode, or its sub-chats finishing while the
 * user is in another chat. The drawer provides one that survives rotation.
 */
internal val LocalOpenSubchatFamilies = staticCompositionLocalOf { mutableStateOf(emptyList<String>()) }

/** How many sub-chats [session] has, and how many of them are running, for its folded row (#996). */
internal fun subchatGroupCounts(session: DrawerRecentSession): Pair<Int, Int> =
    session.subchats.size to session.subchats.count { it.isActive }

/** A chat with more sub-chats than this shows them behind one row (#982). */
internal const val DRAWER_SUBCHAT_FOLD_ABOVE = 2

/**
 * The sub-chats drawn under a chat in the drawer. Up to [DRAWER_SUBCHAT_FOLD_ABOVE] are listed as
 * they are; more fold behind one row, "52 sub-agents · 1 running", closed until it is tapped. Whether
 * a chat's row is open is kept per chat in [LocalOpenSubchatFamilies].
 */
@Composable
internal fun DrawerSubchats(
    session: DrawerRecentSession,
    currentSessionId: String?,
    indented: Boolean,
    onOpenSession: (DrawerRecentSession) -> Unit,
) {
    val subchats = visibleSubchats(session, currentSessionId)
    if (subchats.isEmpty()) return
    val folds = subchats.size > DRAWER_SUBCHAT_FOLD_ABOVE
    var openFamilies by LocalOpenSubchatFamilies.current
    val open = session.id in openFamilies
    if (folds) {
        // The row names every sub-chat, not just the ones drawn: outside the chat only the running
        // ones are listed, and counting those made the number drop each time one finished (#996).
        val (count, running) = subchatGroupCounts(session)
        DrawerSubchatGroupRow(
            count = count,
            running = running,
            open = open,
            indented = indented,
            onToggle = { openFamilies = if (open) openFamilies - session.id else openFamilies + session.id },
        )
    }
    if (!folds || open) {
        subchats.forEach { subchat ->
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

@Composable
private fun DrawerSubchatGroupRow(
    count: Int,
    running: Int,
    open: Boolean,
    indented: Boolean,
    onToggle: () -> Unit,
) {
    val countLabel = pluralStringResource(R.plurals.subagent_group_count, count, count)
    val label = if (running > 0) stringResource(R.string.subagent_group_running, countLabel, running) else countLabel
    val state = stringResource(if (open) R.string.state_expanded else R.string.state_collapsed)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 1.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onToggle)
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    stateDescription = state
                }
                .heightIn(min = 40.dp)
                .padding(start = (if (indented) 14.dp else 10.dp) + 20.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(modifier = Modifier.width(16.dp), contentAlignment = Alignment.Center) {
            Icon(
                Icons.Default.Hub,
                contentDescription = null,
                tint = if (running > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(
            if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}
