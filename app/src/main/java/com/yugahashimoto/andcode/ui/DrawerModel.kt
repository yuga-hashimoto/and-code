package com.yugahashimoto.andcode.ui

import com.yugahashimoto.andcode.core.api.PullRequestStatus
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.runtime.isSystemWorkspacePath
import com.yugahashimoto.andcode.ui.components.SessionStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Unpinned chats beyond this many are left out of the drawer; pinned chats are always kept. */
internal const val MAX_UNPINNED_SESSIONS = 25

/** How long a removal waits for the session catalog to catch up before letting the row reappear. */
internal const val REMOVAL_REFRESH_WAIT_MILLIS = 5_000L

/** A match cap for the non-lazy search list; the count above it is still reported. */
internal const val MAX_SEARCH_RESULTS = 50

data class DrawerRecentSession(
    val id: String,
    val title: String,
    val relativeTime: String,
    val directory: String? = null,
    val isActive: Boolean = false,
    val hasUnread: Boolean = false,
    val status: SessionStatus = SessionStatus.IDLE,
    val hasAttention: Boolean = false,
    /** The runtime that owns this chat - opening it has to switch to that runtime first. */
    val runtimeId: String? = null,
    /** Null for a remote runtime, which is not one of the three local agents. */
    val agent: LocalAgent? = null,
    /** The newest pull request this chat linked, once GitHub has reported its state. */
    val pullRequest: PullRequestStatus? = null,
    /** Pinned chats live in their own section and are exempt from the unpinned cap. */
    val isPinned: Boolean = false,
    /** The owning runtime project, when the runtime reported one; worktree leaves share the repo's. */
    val projectId: String? = null,
    /** Canonical directory of [projectId], resolved from known projects; null when unknown. */
    val projectPath: String? = null,
    /** Display name of [projectId], resolved from known projects; null when unknown. */
    val projectName: String? = null,
    /** Chats this one spawned (subagents), shown nested under it; see [visibleSubchats]. */
    val subchats: List<DrawerRecentSession> = emptyList(),
)

/**
 * The sub-chats to draw under [session] (issue #604): all of them while the user is in that chat or
 * one of them, otherwise only those still running, so finished subagents don't crowd the list.
 */
internal fun visibleSubchats(
    session: DrawerRecentSession,
    currentSessionId: String?,
): List<DrawerRecentSession> {
    val inFamily = session.id == currentSessionId || session.subchats.any { it.id == currentSessionId }
    return if (inFamily) session.subchats else session.subchats.filter { it.isActive }
}

/** An agent offered by the drawer's switcher. */
data class DrawerAgent(
    val runtimeId: String,
    val agent: LocalAgent,
)

/**
 * The project ID worth grouping by, or null when there is none. `"global"` is the server's
 * sentinel for project-less sessions, not a project: grouping by it would merge unrelated
 * folders into one section.
 */
private fun String?.normalizedProjectId(): String? = this?.takeIf { it.isNotBlank() && it != "global" }

/** Mount points that are not a project folder a chat can belong to. */
private val NON_PROJECT_PATHS = setOf("/", "/root", "/workspace")

/**
 * [keepSystemPaths] is for a remote runtime: the app's sandbox folders (`/root/.config` and the
 * like) exist only on the device, so on a remote machine such a folder is an ordinary project.
 */
private fun String?.usableProjectPath(keepSystemPaths: Boolean = false): String? =
    this?.trim()?.trimEnd('/')?.takeIf {
        it.isNotBlank() && it !in NON_PROJECT_PATHS && (keepSystemPaths || !isSystemWorkspacePath(it))
    }

private fun drawerSessionStatus(
    id: String,
    activeSessionIds: Set<String>,
    completedSessionIds: Set<String>,
): SessionStatus =
    when (id) {
        in activeSessionIds -> SessionStatus.RUNNING
        in completedSessionIds -> SessionStatus.COMPLETED_UNREAD
        else -> SessionStatus.IDLE
    }

/**
 * Turns the catalog into drawer rows. Top-level chats, each carrying its sub-chats, and pinned ones are kept regardless of
 * the cap so pinning one never has to push another chat out to stay visible. Catalog order is
 * preserved for both groups.
 */
@Suppress("LongMethod")
internal fun drawerRecentSessions(
    allSessions: List<RuntimeSessionRef>,
    activeSessionIds: Set<String>,
    completedSessionIds: Set<String>,
    pinnedSessionIds: Set<String>,
    pendingRemoval: Set<String>,
    maxUnpinned: Int = MAX_UNPINNED_SESSIONS,
    pullRequestStatuses: Map<String, List<PullRequestStatus>> = emptyMap(),
    projectWorkspaces: List<WorkspaceRef> = emptyList(),
    timeLabel: (Long) -> String,
): List<DrawerRecentSession> {
    // A session's own directory may be a worktree leaf of its project; the known project
    // workspaces resolve it back to the project's canonical folder so grouping and labels
    // follow the project, not wherever the chat happened to be started.
    val projectById =
        projectWorkspaces
            .mapNotNull { workspace ->
                workspace.projectId.normalizedProjectId()?.let { it to workspace }
            }
            .toMap()
    val childrenByParent =
        allSessions
            .filter { it.session.parentId != null && it.session.id !in pendingRemoval }
            .groupBy { it.runtimeId to it.session.parentId }

    fun subchatsOf(ref: RuntimeSessionRef): List<DrawerRecentSession> =
        childrenByParent[ref.runtimeId to ref.session.id].orEmpty().map { child ->
            val id = child.session.id
            DrawerRecentSession(
                id = id,
                title = child.session.title.ifBlank { child.session.slug ?: id },
                relativeTime = timeLabel(child.session.time.updated ?: child.session.time.created),
                directory = child.session.directory,
                isActive = id in activeSessionIds,
                hasUnread = id in completedSessionIds,
                status = drawerSessionStatus(id, activeSessionIds, completedSessionIds),
                runtimeId = child.runtimeId,
                agent = child.agent,
            )
        }

    var unpinnedCount = 0
    return allSessions.mapNotNull { ref ->
        val session = ref.session
        if (session.parentId != null || session.id in pendingRemoval) return@mapNotNull null

        val pinned = session.id in pinnedSessionIds
        if (!pinned) {
            if (unpinnedCount >= maxUnpinned) return@mapNotNull null
            unpinnedCount++
        }

        val resolvedProjectId = session.projectId.normalizedProjectId()
        DrawerRecentSession(
            id = session.id,
            title = session.title.ifBlank { session.slug ?: session.id },
            relativeTime = timeLabel(session.time.updated ?: session.time.created),
            directory = session.directory,
            isActive = session.id in activeSessionIds,
            hasUnread = session.id in completedSessionIds,
            status = drawerSessionStatus(session.id, activeSessionIds, completedSessionIds),
            runtimeId = ref.runtimeId,
            agent = ref.agent,
            pullRequest = pullRequestStatuses[session.id]?.firstOrNull(),
            isPinned = pinned,
            projectId = resolvedProjectId,
            projectPath = resolvedProjectId?.let { projectById[it]?.path },
            projectName = resolvedProjectId?.let { projectById[it]?.name },
            subchats = subchatsOf(ref),
        )
    }
}

/**
 * Every term has to appear somewhere in the title, directory, or resolved project, so "fix
 * api" narrows the list and a misplaced worktree chat still matches its project's name.
 */
internal fun filterDrawerSessions(
    sessions: List<DrawerRecentSession>,
    query: String,
): List<DrawerRecentSession> {
    val terms = query.split(Regex("\\s+")).filter { it.isNotBlank() }
    if (terms.isEmpty()) return sessions
    return sessions.filter { session ->
        val haystack =
            listOf(
                session.title,
                session.directory.orEmpty(),
                session.projectName.orEmpty(),
                session.projectPath.orEmpty(),
            ).joinToString(" ")
        terms.all { term -> haystack.contains(term, ignoreCase = true) }
    }
}

/** Projects whose name contains [query], ignoring case; all of them while [query] is blank. */
internal fun filterDrawerProjects(
    workspaces: List<WorkspaceRef>,
    query: String,
): List<WorkspaceRef> {
    val needle = query.trim()
    val matching = if (needle.isEmpty()) workspaces else workspaces.filter { it.name.contains(needle, ignoreCase = true) }
    // By name, so the list reads the same every time instead of in the order the runtime found the
    // folders in (#919).
    return matching.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, WorkspaceRef::name).thenBy(WorkspaceRef::path))
}

/** A chat of a remote runtime, which is not one of the local agents. */
private val DrawerRecentSession.isRemote: Boolean get() = agent == null

// Only the device has the app's sandbox folders, so a remote chat in such a folder is an ordinary
// project chat and keeps its group.
private fun DrawerRecentSession.isSystemDirectorySession(): Boolean =
    !isRemote &&
        (
            projectPath?.let(::isSystemWorkspacePath) == true ||
                // A broad root such as /workspace is not a project folder either, so the chat's own
                // directory decides there too.
                (projectPath.usableProjectPath() == null && directory?.let(::isSystemWorkspacePath) == true)
        )

/**
 * The project a chat belongs to, or an empty key for chats without a usable project. The
 * project's canonical folder wins when it is known, so chats started in the main tree, in a
 * `.worktree/<branch>` leaf, or in a misplaced sibling worktree of the same repository all
 * group together under the project (and with chats from runtimes that report no project ID
 * but the same folder). Without a known folder, the project ID itself is the key.
 */
internal fun DrawerRecentSession.projectKey(): String {
    val resolvedProjectId = projectId.normalizedProjectId()
    val resolvedPath = if (resolvedProjectId == null) null else projectPath.usableProjectPath(keepSystemPaths = isRemote)
    return when {
        resolvedPath != null -> resolvedPath
        isSystemDirectorySession() -> ""
        resolvedProjectId != null -> "project:${runtimeId.orEmpty()}:$resolvedProjectId"
        else -> projectKeyOf(directory, keepSystemPaths = isRemote)
    }
}

/**
 * The project folder of a chat started in [directory], or an empty key when it has no usable
 * one. A `.worktree/<branch>` leaf folds back to the repository root it was cut from, which
 * is also where chats of runtimes without a project ID (Claude/Codex) are started.
 */
internal fun projectKeyOf(
    directory: String?,
    keepSystemPaths: Boolean = false,
): String {
    val usable = directory.usableProjectPath(keepSystemPaths).orEmpty()
    val marker = "/.worktree/"
    val index = usable.indexOf(marker)
    return if (index > 0) usable.substring(0, index) else usable
}

/** The name of the chat's project, falling back to [defaultLabel]. */
internal fun DrawerRecentSession.projectLabel(defaultLabel: String): String {
    if (isSystemDirectorySession()) return defaultLabel
    val hasProject = projectId.normalizedProjectId() != null
    val named = if (hasProject) projectName?.trim()?.takeIf { it.isNotEmpty() } else null
    val keyPath =
        if (hasProject) {
            projectPath.usableProjectPath(keepSystemPaths = isRemote) ?: projectKeyOf(directory, keepSystemPaths = isRemote)
        } else {
            projectKeyOf(directory, keepSystemPaths = isRemote)
        }
    return named ?: keyPath.substringAfterLast('/').takeIf { it.isNotBlank() } ?: defaultLabel
}

/**
 * The label for a whole project group. A chat whose project resolved by name anywhere in the
 * group names it, so the heading does not flip between the project name and a folder name as
 * chats move within the group.
 */
internal fun projectGroupLabel(
    sessions: List<DrawerRecentSession>,
    defaultLabel: String,
): String {
    val named =
        sessions.firstOrNull {
            !it.isSystemDirectorySession() &&
                it.projectId.normalizedProjectId() != null &&
                !it.projectName.isNullOrBlank() &&
                it.projectKey().isNotEmpty()
        }
    return (named ?: sessions.firstOrNull())?.projectLabel(defaultLabel) ?: defaultLabel
}

/**
 * Chats grouped by project, in the order their newest chat appears in [sessions] (which the drawer
 * keeps newest first). Within a group, chats waiting on attention stay on top without disturbing the
 * order of the rest.
 */
internal fun groupedByProject(sessions: List<DrawerRecentSession>): List<Pair<String, List<DrawerRecentSession>>> =
    // groupBy keeps first-occurrence order, which for a newest-first list is "project of the newest chat first".
    sessions
        .groupBy { it.projectKey() }
        .map { (key, group) ->
            val (attention, rest) = group.partition { it.hasAttention }
            key to (attention + rest)
        }

/**
 * How many chats each project chip holds, by the chip's path (#947). A chat counts under the chip whose project it
 * belongs to, else under the chip for the folder it ran in or the nearest folder above it, so a chat started in a
 * subfolder or a `.worktree/<branch>` leaf still counts; the bare roots such as `/workspace` count only the chats
 * started there (#966).
 */
internal fun chatCountsByWorkspace(
    sessions: List<DrawerRecentSession>,
    workspaces: List<WorkspaceRef>,
): Map<String, Int> {
    val byPath = workspaces.mapNotNull { workspace -> countPath(workspace.path)?.let { it to workspace.path } }
    val byProjectId =
        workspaces
            .mapNotNull { workspace -> workspace.projectId.normalizedProjectId()?.let { it to workspace.path } }
            .toMap()

    fun chipOf(chat: DrawerRecentSession): String? {
        chat.projectId.normalizedProjectId()?.let { id -> byProjectId[id]?.let { return it } }
        val folder = countPath(chat.projectPath) ?: countPath(chat.directory) ?: return null
        return byPath
            .filter { (path, _) -> folder == path || (path !in NON_PROJECT_PATHS && folder.startsWith("$path/")) }
            .maxByOrNull { (path, _) -> path.length }
            ?.second
    }
    return sessions.mapNotNull(::chipOf).groupingBy { it }.eachCount()
}

private fun countPath(path: String?): String? =
    path?.trim()?.trimEnd('/')?.let { trimmed ->
        val marker = "/.worktree/"
        val index = trimmed.indexOf(marker)
        if (index > 0) trimmed.substring(0, index) else trimmed
    }?.takeIf { it.isNotEmpty() && !isSystemWorkspacePath(it) }

internal fun toggledSection(
    collapsed: Set<String>,
    section: String,
): Set<String> = if (section in collapsed) collapsed - section else collapsed + section

/** Unpinned chats [browsableSessions] leaves out at [maxUnpinned], offered behind "Show older chats" (#666). */
internal fun olderChatCount(
    sessions: List<DrawerRecentSession>,
    maxUnpinned: Int = MAX_UNPINNED_SESSIONS,
): Int = (sessions.count { !it.isPinned } - maxUnpinned).coerceAtLeast(0)

/**
 * The browse view starts at the same cap the catalog builder used to apply, without hiding search
 * hits. The drawer raises [maxUnpinned] when the user asks for older chats.
 */
internal fun browsableSessions(
    sessions: List<DrawerRecentSession>,
    maxUnpinned: Int = MAX_UNPINNED_SESSIONS,
): List<DrawerRecentSession> {
    var unpinnedCount = 0
    return sessions.filter { session ->
        if (session.isPinned) {
            true
        } else if (unpinnedCount < maxUnpinned) {
            unpinnedCount++
            true
        } else {
            false
        }
    }
}

/** Drops selected chats that the current search no longer shows; a blank query shows them all. */
internal fun retainVisibleSelection(
    selectedSessionIds: Set<String>,
    sessions: List<DrawerRecentSession>,
    query: String,
): Set<String> {
    if (query.isBlank()) return selectedSessionIds
    val visibleIds = filterDrawerSessions(sessions, query).map { it.id }.toSet()
    return selectedSessionIds.intersect(visibleIds)
}

data class SearchResults(
    val shown: List<DrawerRecentSession>,
    val totalCount: Int,
)

/** Caps the rows handed to the non-lazy search list while keeping the pre-cap match count. */
internal fun searchResults(
    sessions: List<DrawerRecentSession>,
    query: String,
    max: Int = MAX_SEARCH_RESULTS,
): SearchResults {
    val matches = filterDrawerSessions(sessions, query)
    return SearchResults(shown = matches.take(max), totalCount = matches.size)
}

/**
 * Suspends until [sessions] no longer lists [id], or [timeoutMillis] passes (the removal did not
 * take). The caller keeps its pending-removal mark until this returns, so a slow catalog cannot
 * flash the removed row back into the drawer.
 */
internal suspend fun awaitSessionGone(
    sessions: Flow<List<RuntimeSessionRef>>,
    id: String,
    timeoutMillis: Long = REMOVAL_REFRESH_WAIT_MILLIS,
): Boolean =
    withTimeoutOrNull(timeoutMillis) {
        sessions.first { refs -> refs.none { it.session.id == id } }
        true
    } ?: false
