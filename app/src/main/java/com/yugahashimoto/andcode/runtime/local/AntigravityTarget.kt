package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.*
import com.yugahashimoto.andcode.core.storage.DeviceStorage
import com.yugahashimoto.andcode.runtime.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.UUID

class AntigravityTarget(internal val runtime: AntigravityRuntime) : RuntimeTarget {
    override val id = LocalAgent.ANTIGRAVITY.targetId

    // Every other on-device agent is named after the agent alone ("OpenCode", "Claude Code"), so the
    // "· Local" suffix here read as a separate, third kind of target in the agent pickers.
    override val displayName = "Antigravity"
    override val agent = LocalAgent.ANTIGRAVITY
    override val kind = BackendKind.LOCAL
    override val type = RuntimeType.LOCAL
    override val capabilities =
        // The one-shot --print bridge now reads `--output-format stream-json`, so the reply streams
        // in and tool calls surface as parts; toolEvents advertises exactly that. Permission prompts
        // and questions are still no-ops (respond()/answer() return false), so those stay off rather
        // than make the UI offer interactions the process cannot answer. forcesQueue is set because
        // each turn is a fresh one-shot `agy` process (see AntigravityRuntime.send): sending while one
        // is still running would "interrupt" it by killing that process outright, which surfaced to
        // the user as "agy exited with 137" instead of a clean cancellation.
        RuntimeCapabilities(toolEvents = true, forcesQueue = true, diffCapable = true, fileEditing = true)
    private val mutableState = MutableStateFlow<RuntimeState>(RuntimeState.Disconnected)
    override val state: StateFlow<RuntimeState> = mutableState.asStateFlow()

    override val rateLimits: StateFlow<SubscriptionRateLimit?>
        get() = runtime.rateLimits

    override val supportsRateLimits: Boolean = true
    override val canRefreshRateLimits: Boolean = true

    override suspend fun refreshRateLimits() {
        runtime.refreshRateLimits()
    }

    private val files =
        ClaudeWorkspaceFiles(
            workspaceHostDir = File(runtime.runtimeDirectory, "workspace"),
            rootfsHostDir = File(runtime.runtimeDirectory, "environment/rootfs"),
            deviceStorage = DeviceStorage::mounts,
        )
    private val titleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val auth get() = runtime.auth()

    private val modeFile = File(runtime.runtimeDirectory, "antigravity-permission-mode")
    private val mutableDefaultPermissionMode =
        MutableStateFlow(AntigravityPermissionMode.fromCliValue(runCatching { modeFile.readText().trim() }.getOrNull()))
    val defaultPermissionMode: StateFlow<AntigravityPermissionMode> = mutableDefaultPermissionMode.asStateFlow()

    /** Applies [mode] to new sessions, and to [sessionId] when one is given - same as Claude Code. */
    fun setPermissionMode(
        mode: AntigravityPermissionMode,
        sessionId: String? = null,
    ) {
        mutableDefaultPermissionMode.value = mode
        runCatching {
            modeFile.parentFile?.mkdirs()
            modeFile.writeText(mode.cliValue)
        }
        if (sessionId != null) runtime.setSessionMode(sessionId, mode)
    }

    override suspend fun connect(): Result<OpenCodeHealth> =
        // runtime.version() reads through installer.installedRuntime(), which blocks on
        // LocalRuntimeAccessCoordinator's write lock and does file I/O. This is polled from
        // ConnectionQualityMonitor's health check on the caller's own dispatcher (main, for the
        // chat), so left unswitched it froze the UI thread for as long as an install/update held
        // the lock - long enough for the OS to report an ANR.
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val version = runtime.version() ?: error("Antigravity is not installed or incompatible with this ABI")
                mutableState.value = RuntimeState.Connected(version)
                OpenCodeHealth(true, version)
            }.onFailure { mutableState.value = RuntimeState.Unavailable(it.message ?: "Antigravity unavailable") }
        }

    override fun disconnect() {
        runtime.abortAll()
        mutableState.value = RuntimeState.Disconnected
    }

    override suspend fun health(): OpenCodeHealth = connect().getOrElse { OpenCodeHealth(false, "") }

    override suspend fun listSessions(directory: String?): List<OpenCodeSession> = runtime.listSessions(directory).map { it.toSession() }

    override suspend fun createSession(
        title: String?,
        directory: String?,
    ): OpenCodeSession {
        val id = UUID.randomUUID().toString()
        // Same as ClaudeCodeTarget: the mode settings shows is what a new chat runs in. Leaving the
        // record's own default here is what made a full-access setting start chats in accept-edits.
        // Creating the record writes the session list to disk, so this stays off the caller's
        // (usually main) thread - left inline the write blocked the UI long enough for Crashlytics
        // to see it as an ANR once the list grew.
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            runtime.create(id, directory ?: "/workspace", title, mutableDefaultPermissionMode.value)
        }
        return OpenCodeSession(
            id,
            directory = directory ?: "/workspace",
            title = title ?: DEFAULT_TITLE,
            time = OpenCodeTime(System.currentTimeMillis(), System.currentTimeMillis()),
        )
    }

    override suspend fun renameSession(
        sessionId: String,
        title: String,
    ): OpenCodeSession {
        withContext(kotlinx.coroutines.Dispatchers.IO) { runtime.setSessionTitle(sessionId, title) }
        val record = runtime.findSession(sessionId) ?: error("Antigravity session not found")
        return record.toSession()
    }

    /** Same as [ClaudeCodeTarget.listMessages]: names the model for chats held before it was stored. */
    override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> {
        // The store's lock is held while the whole history is flushed, so reading (and remapping a
        // long transcript) on the chat's dispatcher (main) could block the UI for the length of a
        // write.
        return withContext(Dispatchers.IO) {
            val messages = runtime.listMessages(sessionId)
            val model = runtime.findSession(sessionId)?.model ?: return@withContext messages
            val reference = OpenCodeModelReference(AntigravityModels.PROVIDER_ID, model)
            messages.map { message ->
                if (message.info.role == "assistant" && message.info.model == null) {
                    message.copy(info = message.info.copy(model = reference))
                } else {
                    message
                }
            }
        }
    }

    override suspend fun listProviders(): ProviderCatalog =
        withContext(kotlinx.coroutines.Dispatchers.IO) { AntigravityModels.catalog(runtime.models()) }

    /**
     * The CLI has one agent; its permission mode is not one.
     *
     * The modes were offered here so the composer's mode chip could switch them, but that chip
     * reads the agent id the app remembers globally, across runtimes - a "plan" picked once under
     * OpenCode named Antigravity's plan mode and silently outranked the mode settings chose. The
     * composer now shows the same dedicated permission-mode chip Claude Code does, fed by
     * [defaultPermissionMode], and a stale agent id no longer matches anything here.
     */
    override suspend fun listAgents(): List<OpenCodeAgent> = listOf(OpenCodeAgent("antigravity", "Antigravity", "primary", true))

    override suspend fun sendMessage(
        sessionId: String,
        request: PromptRequest,
    ) {
        val record = runtime.findSession(sessionId) ?: error("Antigravity session not found")
        // The CLI does not name its conversations, so every chat would sit in the drawer as
        // "Antigravity" - the same gap ClaudeCodeTarget fills, filled the same way. The prompt stands
        // in at once so the drawer is never left showing the tool's name.
        val needsTitle = record.title == null
        if (needsTitle) {
            titleFromPrompt(request.text)?.let { title ->
                withContext(kotlinx.coroutines.Dispatchers.IO) { runtime.setSessionTitle(sessionId, title) }
            }
        }
        val forwarded = request.forwardedModel(AntigravityModels.PROVIDER_ID, record.model, record.variant)
        val model = forwarded.modelId
        val variant = forwarded.variant
        // A request from another agent's provider forwards the remembered values, so it never
        // overwrites the model this Antigravity chat had chosen before.
        if (model != record.model || variant != record.variant) {
            withContext(kotlinx.coroutines.Dispatchers.IO) { runtime.setSessionModel(sessionId, model, variant) }
        }
        // The session's own mode: set when the chat was created from the default settings shows, and
        // changed from either the composer's chip or the settings screen.
        val permissionMode = AntigravityPermissionMode.fromCliValue(record.permissionMode)
        runtime.send(
            sessionId,
            record.workspace,
            request.text,
            record.conversationId,
            model,
            variant,
            permissionMode,
            request.attachments,
        ).getOrThrow()
        // Claude Code summarises while its answer is still streaming; here it waits for the send to
        // finish because [AntigravityRuntime.summarizeTitle] refuses while any turn is in flight.
        // Failure is silent: the prompt-derived name set above is already in the drawer and simply
        // stays.
        if (needsTitle) {
            titleScope.launch {
                val summary = withContext(kotlinx.coroutines.Dispatchers.IO) { runtime.summarizeTitle(request.text) }
                if (summary != null) runtime.setSessionTitle(sessionId, summary)
            }
        }
    }

    /** The chat's stand-in name: the prompt's first line, shortened. */
    private fun titleFromPrompt(prompt: String): String? {
        val firstLine = prompt.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty) ?: return null
        return if (firstLine.length <= TITLE_LENGTH) firstLine else firstLine.take(TITLE_LENGTH).trimEnd() + "…"
    }

    override suspend fun mcpServers(): List<McpServer> =
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            val rootfs = runtime.currentRootfs() ?: return@withContext emptyList()
            AntigravityMcp.read(rootfs)
        }

    override suspend fun addMcpServer(body: JsonObject): McpServer =
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            val rootfs = runtime.currentRootfs() ?: error("Linux environment is not installed")
            AntigravityMcp.add(rootfs, body)
        }

    override suspend fun disconnectMcpServer(name: String): Boolean =
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            val rootfs = runtime.currentRootfs() ?: return@withContext false
            AntigravityMcp.remove(rootfs, name)
        }

    override suspend fun abortSession(sessionId: String): Boolean {
        runtime.abort(sessionId)
        return true
    }

    override suspend fun deleteSession(sessionId: String): Boolean =
        withContext(kotlinx.coroutines.Dispatchers.IO) { runtime.remove(sessionId) }

    /**
     * Hides the chat from the drawer while keeping its transcript - the same semantics the
     * OpenCode server's archive endpoint gives. The CLI has no archive of its own, so the flag
     * lives on the session record; without this override the auto-archive settings (and the
     * drawer's archive action) hit the backend's "unsupported" for every Antigravity chat and
     * silently did nothing, so stale and over-cap chats piled up forever.
     */
    override suspend fun archiveSession(sessionId: String): OpenCodeSession {
        val record = withContext(kotlinx.coroutines.Dispatchers.IO) { runtime.archive(sessionId) } ?: error("Antigravity session not found")
        return record.toSession()
    }

    /** Archived chats included, so an archived chat opened to read still resolves. */
    override suspend fun session(sessionId: String): OpenCodeSession =
        runtime.findSession(sessionId)?.toSession() ?: error("Session not found: $sessionId")

    override suspend fun listArchivedSessions(directory: String?): List<OpenCodeSession> =
        runtime.listArchivedSessions(directory).map { it.toSession() }

    override suspend fun unarchiveSession(sessionId: String): OpenCodeSession {
        val record = withContext(Dispatchers.IO) { runtime.unarchive(sessionId) } ?: error("Antigravity session not found")
        return record.toSession()
    }

    private fun AntigravitySessionRecord.toSession(): OpenCodeSession =
        OpenCodeSession(
            appSessionId,
            directory = workspace,
            title = title ?: DEFAULT_TITLE,
            time = OpenCodeTime(createdAt, updatedAt, archived = archivedAt),
        )

    override suspend fun respondToPermission(
        sessionId: String,
        permissionId: String,
        response: PermissionResponse,
        remember: Boolean,
    ): Boolean = runtime.respond(permissionId, response, remember)

    override suspend fun answerQuestion(
        requestId: String,
        answers: List<List<String>>,
        directory: String?,
    ): Boolean = runtime.answer(requestId, answers)

    override fun events(): Flow<OpenCodeEvent> = runtime.events()

    // The merged Claude runtime added the local workspace explorer because a local agent has no
    // HTTP file API. Antigravity uses the same /workspace bind mount, so expose the same safe,
    // canonicalized read/search surface instead of falling back to OpenCodeBackend.unsupported().
    override suspend fun listFiles(
        directory: String,
        path: String,
    ): List<OpenCodeFileNode> = withContext(kotlinx.coroutines.Dispatchers.IO) { files.list(directory, path) }

    override suspend fun readFile(
        directory: String,
        path: String,
    ): OpenCodeFileContent = withContext(kotlinx.coroutines.Dispatchers.IO) { files.read(directory, path) }

    override suspend fun readFileForEditing(
        directory: String,
        path: String,
    ): String = withContext(kotlinx.coroutines.Dispatchers.IO) { files.readForEditing(directory, path) }

    override suspend fun writeFile(
        directory: String,
        path: String,
        content: String,
        expectedContent: String?,
    ) = withContext(kotlinx.coroutines.Dispatchers.IO) { files.write(directory, path, content, expectedContent) }

    override suspend fun localFile(
        directory: String,
        path: String,
    ): File? = withContext(kotlinx.coroutines.Dispatchers.IO) { files.localFile(directory, path) }

    override suspend fun deleteFile(
        directory: String,
        path: String,
    ) = withContext(kotlinx.coroutines.Dispatchers.IO) { files.delete(directory, path) }

    override suspend fun findFiles(
        directory: String,
        query: String,
        includeDirectories: Boolean?,
        type: String?,
        limit: Int?,
    ): List<String> = withContext(kotlinx.coroutines.Dispatchers.IO) { files.find(directory, query, includeDirectories, limit) }

    override suspend fun searchText(
        directory: String,
        pattern: String,
    ): List<OpenCodeSearchMatch> = withContext(kotlinx.coroutines.Dispatchers.IO) { files.search(directory, pattern) }

    // The CLI has no git integration of its own, but the Debian rootfs already contains git and the
    // workspace is mounted into it - the same fallback [ClaudeCodeTarget] uses for the questions its
    // protocol lacks. A workspace that is not a git repository still reads as "not a git repository"
    // to callers, which the Explorer's Changes tab and the chat's diff view both recognize.
    override suspend fun vcsInfo(directory: String): OpenCodeVcsInfo =
        withContext(Dispatchers.IO) {
            val output =
                runtime.runInWorkspace(directory, WorkspaceGit.INFO_SCRIPT)
                    ?: error("$directory is not a git repository")
            WorkspaceGit.parseInfo(output)
        }

    override suspend fun vcsStatus(directory: String): List<OpenCodeFileChange> =
        withContext(Dispatchers.IO) {
            val status = runtime.runInWorkspace(directory, WorkspaceGit.STATUS_SCRIPT).orEmpty()
            // Counts come from a second command because `git status` does not carry them; a
            // repository with no commits has nothing to diff against, hence the empty fallback.
            val counts =
                WorkspaceGit.parseNumstat(runtime.runInWorkspace(directory, WorkspaceGit.NUMSTAT_SCRIPT).orEmpty())
            WorkspaceGit.parseStatus(status, counts).map { change ->
                // An untracked file has nothing to diff against, so git reports no counts for it.
                // Its own length is the addition, which is what OpenCode's server reports too.
                if (change.status != "added" || change.added > 0) return@map change
                val lines = change.path?.let { files.countLines(directory, it) } ?: return@map change
                change.copy(added = lines, additions = lines.toDouble())
            }
        }

    override suspend fun vcsDiff(
        directory: String,
        mode: String,
        context: Int?,
    ): List<OpenCodeFileChange> =
        withContext(Dispatchers.IO) {
            WorkspaceGit.parseDiff(runtime.runInWorkspace(directory, WorkspaceGit.diffScript(context)).orEmpty())
        }

    override suspend fun sessionDiff(
        sessionId: String,
        directory: String?,
        messageId: String?,
    ): List<OpenCodeFileChange> {
        val dir = directory ?: runtime.findSession(sessionId)?.workspace ?: WORKSPACE_ROOT
        return vcsDiff(dir, mode = "unified", context = 3)
    }

    override suspend fun fileStatus(directory: String): List<OpenCodeFileChange> = vcsStatus(directory)

    override suspend fun listWorkspaces(): List<WorkspaceRef> =
        runtime.workspacePaths().map {
            WorkspaceRef(it, it.substringAfterLast('/').ifBlank { it }, it)
        }.distinctBy { it.id }

    private companion object {
        const val WORKSPACE_ROOT = "/workspace"

        /** Shown only until the chat's first prompt names it. */
        const val DEFAULT_TITLE = "Antigravity"
        const val TITLE_LENGTH = 40
    }
}
