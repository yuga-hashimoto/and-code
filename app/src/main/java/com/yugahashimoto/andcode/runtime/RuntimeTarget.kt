package com.yugahashimoto.andcode.runtime

import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeProject
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class RuntimeType {
    LOCAL,
    REMOTE,
}

sealed interface RuntimeState {
    data object Disconnected : RuntimeState

    data object Connecting : RuntimeState

    data class Connected(val version: String) : RuntimeState

    data class Unavailable(val reason: String) : RuntimeState

    data class Failed(val message: String) : RuntimeState
}

data class WorkspaceRef(
    val id: String,
    val name: String,
    val path: String,
    /** The runtime project this folder belongs to, when the runtime reported one. */
    val projectId: String? = null,
)

internal fun mergeWorkspaceRefs(
    currentDirectory: String?,
    sessions: List<OpenCodeSession>,
    projects: List<OpenCodeProject>,
): List<WorkspaceRef> {
    val workspaces = linkedMapOf<String, WorkspaceRef>()

    fun normalize(path: String?): String? =
        path?.trim()?.trimEnd('/', '\\')?.takeIf { it.isNotEmpty() && it != "/" }

    // A project's canonical root owns every session under it: a subdirectory, or a
    // `.worktree/<branch>` leaf of the same repository, is a chat of that project, not a
    // workspace of its own. The bare mount points own nothing — `/workspace` would otherwise
    // swallow every project beneath it.
    val projectRoots =
        projects
            .filterNot { it.id == "global" }
            .mapNotNull { project -> normalize(project.worktree)?.let { it to project } }
            .filter { (root, _) -> root != "/workspace" && root != "/root" }

    fun owningProject(path: String): OpenCodeProject? =
        projectRoots
            .filter { (root, _) -> path == root || path.startsWith("$root/") }
            .maxByOrNull { it.first.length }
            ?.second

    // A session that already knows its project folds into it even from a misplaced sibling
    // worktree outside the canonical root. Broad roots are allowed here: the session asked
    // for this project by ID, unlike the prefix match above.
    val projectsById =
        projects
            .filterNot { it.id == "global" }
            .filter { normalize(it.worktree) != null }
            .associateBy { it.id }

    // Without a matching project (the project list failed to load), a `.worktree/<branch>`
    // leaf still folds back to the repository root it was cut from.
    fun withoutWorktreeLeaf(path: String): String {
        val marker = "/.worktree/"
        val index = path.indexOf(marker)
        return if (index > 0) path.substring(0, index) else path
    }

    fun add(
        path: String?,
        preferredName: String? = null,
        projectId: String? = null,
    ) {
        val raw = normalize(path) ?: return
        // "global" (and blank) IDs mark project-less sessions; stamping them would merge
        // unrelated folders into whichever workspace happens to carry that ID.
        val resolvedProjectId =
            projectId?.takeIf { it.isNotBlank() && it != "global" }
        val owner = resolvedProjectId?.let { projectsById[it] } ?: owningProject(raw)
        val normalized = owner?.let { normalize(it.worktree) } ?: withoutWorktreeLeaf(raw)
        val existing = workspaces[normalized]
        val name =
            preferredName?.trim()?.takeIf(String::isNotEmpty)
                ?: existing?.name
                ?: normalized.substringAfterLast('/').substringAfterLast('\\').ifBlank { normalized }
        workspaces[normalized] =
            WorkspaceRef(
                id = normalized,
                name = name,
                path = normalized,
                projectId =
                    resolvedProjectId
                        ?: owner?.id?.takeIf { it.isNotBlank() && it != "global" }
                        ?: existing?.projectId,
            )
    }

    add(currentDirectory)
    sessions.forEach { add(it.directory, projectId = it.projectId) }
    projects
        .asSequence()
        .filterNot { it.id == "global" }
        .forEach { add(it.worktree, it.name, projectId = it.id) }

    return workspaces.values.toList()
}

internal fun mergeSessionLists(sessionLists: List<List<OpenCodeSession>>): List<OpenCodeSession> {
    val byId = linkedMapOf<String, OpenCodeSession>()
    sessionLists.flatten().forEach { session ->
        val existing = byId[session.id]
        val sessionUpdatedAt = session.time.updated ?: session.time.created
        val existingUpdatedAt = existing?.let { it.time.updated ?: it.time.created } ?: Long.MIN_VALUE
        if (existing == null || sessionUpdatedAt >= existingUpdatedAt) {
            byId[session.id] = session
        }
    }
    return byId.values.sortedByDescending { it.time.updated ?: it.time.created }
}

interface RuntimeTarget : OpenCodeBackend {
    val type: RuntimeType
    val state: StateFlow<RuntimeState>

    /**
     * Which Android-local agent this target drives, or null for remote targets.
     *
     * The UI branches on this rather than on [id] so that adding an agent never means hunting for
     * hardcoded id comparisons.
     */
    val agent: LocalAgent?
        get() = null

    val capabilities: RuntimeCapabilities
        get() = RuntimeCapabilities()

    /** Latest known subscription rate-limit snapshot for this target, or null when unsupported/unknown. */
    val rateLimits: StateFlow<SubscriptionRateLimit?>
        get() = emptyRateLimits

    /** True when this target can report subscription rate limits (actively or passively). */
    val supportsRateLimits: Boolean
        get() = false

    /** True when [refreshRateLimits] can actively fetch updated rate limits on demand. */
    val canRefreshRateLimits: Boolean
        get() = false

    /** Refreshes [rateLimits] on demand when supported; no-op otherwise. */
    suspend fun refreshRateLimits() {}

    /**
     * Applies changes written to the target's local configuration store when the server cannot
     * take general config patches over HTTP (e.g. an on-device OpenCode V2 runtime).
     * Targets that apply changes over [updateConfig] do nothing here.
     */
    suspend fun applyLocalConfigChange() {}

    suspend fun connect(): Result<OpenCodeHealth>

    fun disconnect()

    suspend fun listWorkspaces(): List<WorkspaceRef>

    /**
     * [listMessages] for a background scan over chats the user has not opened. A target whose
     * [listMessages] fetches and stores history overrides this to read only what it already holds.
     * Null when it holds nothing for the chat yet, so the caller can look again later.
     */
    suspend fun listMessagesForScan(sessionId: String): List<OpenCodeMessage>? = listMessages(sessionId)
}

private val emptyRateLimits: StateFlow<SubscriptionRateLimit?> = MutableStateFlow<SubscriptionRateLimit?>(null).asStateFlow()

interface RuntimeConnectionStore {
    var selectedRuntimeId: String?

    fun connections(): List<com.yugahashimoto.andcode.data.connection.ConnectionProfile>

    fun upsertConnection(profile: com.yugahashimoto.andcode.data.connection.ConnectionProfile)

    fun deleteConnection(id: String)
}
