package com.yugahashimoto.andcode.runtime

import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeProject
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.PromptRequest
import kotlinx.coroutines.flow.Flow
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
    excludeSystemPaths: Boolean = false,
): List<WorkspaceRef> {
    val merger = WorkspaceRefMerger(projects, excludeSystemPaths)
    merger.add(currentDirectory)
    sessions.forEach { merger.add(it.directory, projectId = it.projectId) }
    projects
        .asSequence()
        .filterNot { it.id == GLOBAL_PROJECT_ID }
        .forEach { merger.add(it.worktree, it.name, projectId = it.id) }
    return merger.workspaces()
}

/** The server's project-less sentinel ID. */
private const val GLOBAL_PROJECT_ID = "global"

/** Bare mount points that must never own the folders beneath them by prefix alone. */
private val BROAD_WORKSPACE_ROOTS = setOf("/", "/workspace", "/root")

/**
 * Internal app, runtime, and XDG state directories inside the sandbox that are never user
 * projects (for example `/workspace/.andcode/terminal` or `/root/.config/opencode`).
 */
private val SYSTEM_WORKSPACE_PREFIXES =
    listOf(
        "/workspace/.andcode",
        "/workspace/.and-code",
        "/workspace/.andcode-attachments",
        "/workspace/.andcode-prompts",
        "/root/.andcode",
        "/root/.and-code",
        "/root/.config",
        "/root/.cache",
        "/root/.local",
        "/root/.claude",
        "/root/.codex",
        "/root/.gemini",
        "/root/.android",
    )

internal fun isSystemWorkspacePath(path: String): Boolean {
    val segments = ArrayDeque<String>()
    path
        .trim()
        .replace('\\', '/')
        .split('/')
        .forEach { segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> segments.removeLastOrNull()
                else -> segments.addLast(segment)
            }
        }
    val normalized = segments.joinToString(separator = "/", prefix = "/")
    return SYSTEM_WORKSPACE_PREFIXES.any { prefix ->
        normalized == prefix || normalized.startsWith("$prefix/")
    }
}

private fun normalizedWorkspacePath(path: String?): String? = path?.trim()?.trimEnd('/', '\\')?.takeIf { it.isNotEmpty() && it != "/" }

/** GLOBAL_PROJECT_ID (and blank) IDs mark project-less sessions, not a project worth grouping by. */
private fun String?.validProjectId(): String? = this?.takeIf { it.isNotBlank() && it != GLOBAL_PROJECT_ID }

// Without a matching project (the project list failed to load), a `.worktree/<branch>`
// leaf still folds back to the repository root it was cut from.
private fun withoutWorktreeLeaf(path: String): String {
    val marker = "/.worktree/"
    val index = path.indexOf(marker)
    return if (index > 0) path.substring(0, index) else path
}

// Only the on-device sandbox has app-owned state under these paths. On a remote server the same
// paths (for example a dotfiles repo in /root/.config) can be real projects, so the caller opts in.
private class WorkspaceRefMerger(
    projects: List<OpenCodeProject>,
    private val excludeSystemPaths: Boolean,
) {
    private val workspaces = linkedMapOf<String, WorkspaceRef>()

    // A project's canonical root owns every session under it: a subdirectory, or a
    // `.worktree/<branch>` leaf of the same repository, is a chat of that project, not a
    // workspace of its own. The bare mount points own nothing by prefix — `/workspace`
    // would otherwise swallow every project beneath it.
    private val projectRoots =
        projects
            .filterNot { it.id == GLOBAL_PROJECT_ID }
            .mapNotNull { project ->
                normalizedWorkspacePath(project.worktree)?.let { it to project }
            }
            .filter { (root, _) -> root !in BROAD_WORKSPACE_ROOTS }

    // A session that already knows its project folds into it even from a misplaced sibling
    // worktree outside the canonical root. Broad roots are allowed here: the session asked
    // for this project by ID, unlike the prefix match above.
    private val projectsById =
        projects
            .filterNot { it.id == GLOBAL_PROJECT_ID }
            .filter { normalizedWorkspacePath(it.worktree) != null }
            .associateBy { it.id }

    fun workspaces(): List<WorkspaceRef> = workspaces.values.toList()

    fun add(
        path: String?,
        preferredName: String? = null,
        projectId: String? = null,
    ) {
        val raw = normalizedWorkspacePath(path) ?: return
        val resolvedProjectId = projectId.validProjectId()
        val owner = resolvedProjectId?.let { projectsById[it] } ?: owningProject(raw)
        val normalized =
            owner?.let { normalizedWorkspacePath(it.worktree) } ?: withoutWorktreeLeaf(raw)
        if (excludeSystemPaths && isSystemWorkspacePath(normalized)) return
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
                    resolvedProjectId ?: owner?.id?.validProjectId() ?: existing?.projectId,
            )
    }

    private fun owningProject(path: String): OpenCodeProject? =
        projectRoots
            .filter { (root, _) -> path == root || path.startsWith("$root/") }
            .maxByOrNull { it.first.length }
            ?.second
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
     * Emits whenever the server process backing this target exits or restarts, ending any
     * in-flight turns whose server-side loop died with it without sending `session.idle` or
     * `session.error`.
     */
    val processExits: Flow<Unit>?
        get() = null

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

    /**
     * Capture the destination at tap time. OpenCode V2 defaults to steer on its normal prompt
     * endpoint. Omitting agent and model keeps the active session settings unchanged.
     * A null action means the turn is not ready yet. The caller holds the steering request
     * and retries delivery once the turn is ready.
     */
    fun prepareSteer(
        sessionId: String,
        request: PromptRequest,
    ): (suspend () -> Unit)? =
        if (capabilities.supportsSteering) {
            { sendMessage(sessionId, request) }
        } else {
            null
        }

    /** Latest known subscription rate-limit snapshot for this target, or null when unsupported/unknown. */
    val rateLimits: StateFlow<SubscriptionRateLimit?>
        get() = emptyRateLimits

    /** What the agent's mods draw above the message box, by chat id (#896); empty for agents without mods. */
    val modStatusLines: StateFlow<Map<String, ModStatusLine>>
        get() = noModStatusLines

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

private val noModStatusLines: StateFlow<Map<String, ModStatusLine>> = MutableStateFlow(emptyMap<String, ModStatusLine>()).asStateFlow()

interface RuntimeConnectionStore {
    var selectedRuntimeId: String?

    fun connections(): List<com.yugahashimoto.andcode.data.connection.ConnectionProfile>

    fun upsertConnection(profile: com.yugahashimoto.andcode.data.connection.ConnectionProfile)

    fun deleteConnection(id: String)
}
