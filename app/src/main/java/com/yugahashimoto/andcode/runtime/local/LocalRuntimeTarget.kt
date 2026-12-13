package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeFileChange
import com.yugahashimoto.andcode.core.api.OpenCodeFileContent
import com.yugahashimoto.andcode.core.api.OpenCodeFileNode
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodePathInfo
import com.yugahashimoto.andcode.core.api.OpenCodeProject
import com.yugahashimoto.andcode.core.api.OpenCodeProtocol
import com.yugahashimoto.andcode.core.api.OpenCodeSearchMatch
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTodo
import com.yugahashimoto.andcode.core.api.OpenCodeVcsInfo
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderAuthAuthorization
import com.yugahashimoto.andcode.core.api.ProviderAuthMethod
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeCapabilities
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.runtime.mergeSessionLists
import com.yugahashimoto.andcode.runtime.mergeWorkspaceRefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Suppress("TooManyFunctions") // A runtime target implements one method per RuntimeTarget call.
class LocalRuntimeTarget(
    private val runtimeManager: LocalRuntimeManager,
    private val backend: LocalOpenCodeBackend = LocalOpenCodeBackend(runtimeManager),
    private val messages: LocalRuntimeMessages = LocalRuntimeMessages,
    /**
     * Host-side access to the workspace folders. Used for direct file listing, search, editing,
     * and deletion so the local explorer always reads the live on-device directory tree (matching
     * the other local agents and avoiding stale server-side listings after delete/re-import).
     * Null falls back to HTTP reads and leaves the file viewer read-only.
     */
    private val files: ClaudeWorkspaceFiles? = null,
    private val allowPassiveAutoStart: () -> Boolean = { false },
    private val onDemandStart: (suspend (explicitUserAction: Boolean) -> Result<LocalRuntimeStatus.Ready>)? = null,
    private val onAfterLocalRestart: () -> Unit = {},
    /**
     * Where servers added from the app are saved (`opencode.json` in the OpenCode rootfs). OpenCode's
     * add endpoint only registers a server with the running process, so without this a server is
     * gone after the next restart or update. Null keeps the old runtime-only behavior.
     */
    private val mcpConfig: McpConfigStore? = null,
) : RuntimeTarget,
    SavedMcpServers {
    override val id: String = LocalAgent.OPEN_CODE.targetId
    override val displayName: String = "OpenCode"
    override val agent: LocalAgent = LocalAgent.OPEN_CODE
    override val type: RuntimeType = RuntimeType.LOCAL
    override val kind: BackendKind = BackendKind.LOCAL

    /**
     * Reads the detected protocol so a V2 server behind the local port hides raw HTTP config
     * editing and MCP OAuth just like a remote V2 target. Custom providers remain available on
     * local V2 because [CustomProviderStore] syncs them into `opencode.json` on restart.
     * [LocalOpenCodeBackend.protocol] is null until the runtime is installed.
     */
    override val capabilities: RuntimeCapabilities
        get() =
            RuntimeCapabilities(
                permissions = true,
                questions = true,
                providerModelList = true,
                abortsBeforeInterrupt = true,
                supportsSteering = backend.protocol == OpenCodeProtocol.V2,
                editMessages = backend.protocol != OpenCodeProtocol.V2,
                forkSessions = true,
                diffCapable = true,
                configEditing = backend.protocol != OpenCodeProtocol.V2,
                customProviders = true,
                mcpOAuth = backend.protocol != OpenCodeProtocol.V2,
                fileEditing = files != null,
            )

    private val mutableState = MutableStateFlow(mapStatus(runtimeManager.status()))
    override val state: StateFlow<RuntimeState> = mutableState.asStateFlow()
    override val processExits: Flow<Unit>
        get() = runtimeManager.processExits
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        scope.launch {
            runtimeManager.state.collect { status ->
                if (status !is LocalRuntimeStatus.Ready) {
                    backend.invalidate()
                }
                mutableState.value = mapStatus(status)
            }
        }
    }

    fun refreshLocalState(): RuntimeState =
        mapStatus(runtimeManager.status()).also {
            mutableState.value = it
        }

    private suspend fun ensureReady(explicitUserAction: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val current = runtimeManager.status()
            if (current is LocalRuntimeStatus.Ready) return@withContext true
            val starter = onDemandStart
            val canStart =
                starter != null &&
                    (current is LocalRuntimeStatus.Stopped || current is LocalRuntimeStatus.Starting) &&
                    (explicitUserAction || allowPassiveAutoStart())
            if (!canStart) return@withContext false
            if (mutableState.value !is RuntimeState.Connected) {
                mutableState.value = RuntimeState.Connecting
            }
            val started = starter.invoke(explicitUserAction).isSuccess
            if (started) {
                backend.invalidate()
            } else {
                mutableState.value = mapStatus(runtimeManager.status())
            }
            started
        }

    override suspend fun applyLocalConfigChange() {
        runtimeManager.restart().getOrThrow()
        backend.invalidate()
        onAfterLocalRestart()
    }

    override suspend fun connect(): Result<OpenCodeHealth> {
        ensureReady(explicitUserAction = false)
        val localStatus = withContext(Dispatchers.IO) { runtimeManager.status() }
        if (localStatus !is LocalRuntimeStatus.Ready) {
            val state = mapStatus(localStatus)
            mutableState.value = state
            return Result.failure(IllegalStateException(state.describe()))
        }

        // Keep an already connected runtime connected while re-checking health, otherwise every
        // catalog refresh restarts the event stream and drops in-flight replies.
        if (mutableState.value !is RuntimeState.Connected) {
            mutableState.value = RuntimeState.Connecting
        }
        return runCatching { backend.health() }
            .onSuccess { health ->
                mutableState.value =
                    if (health.healthy) {
                        RuntimeState.Connected(health.version)
                    } else {
                        RuntimeState.Failed(messages.localRuntimeUnhealthy)
                    }
            }
            .onFailure { error ->
                mutableState.value = RuntimeState.Failed(error.message?.takeIf(String::isNotBlank) ?: messages.localRuntimeConnectionFailed)
            }
    }

    override fun disconnect() {
        mutableState.value = mapStatus(runtimeManager.status())
    }

    override suspend fun listWorkspaces(): List<WorkspaceRef> {
        val current = runCatching { backend.pathInfo().directory }.getOrNull()
        val sessions = backend.listSessions()
        val projects = runCatching { backend.listProjects() }.getOrDefault(emptyList())
        return mergeWorkspaceRefs(current, sessions, projects, excludeSystemPaths = true)
    }

    override suspend fun health(): OpenCodeHealth {
        ensureReady(explicitUserAction = false)
        return backend.health()
    }

    override suspend fun listSessions(directory: String?): List<OpenCodeSession> {
        if (directory != null) return backend.listSessions(directory)
        return acrossProjects(unscoped = { backend.listSessions() }, project = backend::listProjectSessions)
    }

    override suspend fun listArchivedSessions(directory: String?): List<OpenCodeSession> {
        if (directory != null) return backend.listArchivedSessions(directory)
        return acrossProjects(unscoped = { backend.listArchivedSessions() }, project = backend::listArchivedSessions)
    }

    /**
     * Sessions are scoped to a directory on the server, so a list across the whole runtime asks for
     * the [unscoped] list plus the [project] list of each known project, and merges them.
     *
     * One unreadable project leaves the rest of the list, but when every read failed the server is
     * stopped or still starting, and that failure is thrown rather than reported as no chats: the
     * drawer keeps the chats it last listed only for a read that failed (issue #645).
     */
    private suspend fun acrossProjects(
        unscoped: suspend () -> List<OpenCodeSession>,
        project: suspend (String) -> List<OpenCodeSession>,
    ): List<OpenCodeSession> {
        val projects = runCatching { backend.listProjects() }.getOrDefault(emptyList())
        val directories =
            buildList<String?> {
                add(null)
                projects
                    .asSequence()
                    .filterNot { it.id == "global" }
                    .map { it.worktree }
                    .filter { it.isNotBlank() && it != "/" }
                    .forEach(::add)
            }.distinct()
        val reads =
            directories.map { scopedDirectory ->
                runCatching {
                    if (scopedDirectory == null) unscoped() else project(scopedDirectory)
                }
            }
        if (reads.all { it.isFailure }) reads.first().getOrThrow()
        return mergeSessionLists(reads.map { it.getOrDefault(emptyList()) })
    }

    override suspend fun listProjectSessions(directory: String): List<OpenCodeSession> = backend.listProjectSessions(directory)

    override suspend fun createSession(
        title: String?,
        directory: String?,
    ): OpenCodeSession {
        ensureReady(explicitUserAction = true)
        return backend.createSession(title, directory)
    }

    override suspend fun session(sessionId: String): OpenCodeSession {
        ensureReady(explicitUserAction = false)
        return backend.session(sessionId)
    }

    override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> {
        ensureReady(explicitUserAction = false)
        return backend.listMessages(sessionId)
    }

    // Background scans (PR discovery, message search, usage) must never wake a stopped server.
    override suspend fun listMessagesForScan(sessionId: String): List<OpenCodeMessage>? =
        withContext(Dispatchers.IO) {
            if (runtimeManager.status() is LocalRuntimeStatus.Ready) backend.listMessages(sessionId) else null
        }

    override suspend fun deleteMessage(
        sessionId: String,
        messageId: String,
    ): Boolean = backend.deleteMessage(sessionId, messageId)

    override suspend fun forkSession(
        sessionId: String,
        messageId: String?,
    ): OpenCodeSession = backend.forkSession(sessionId, messageId)

    override suspend fun listProviders(): ProviderCatalog {
        ensureReady(explicitUserAction = false)
        return backend.listProviders()
    }

    override suspend fun listAgents(): List<OpenCodeAgent> {
        ensureReady(explicitUserAction = false)
        return backend.listAgents()
    }

    override suspend fun providerAuthMethods(): Map<String, List<ProviderAuthMethod>> {
        ensureReady(explicitUserAction = false)
        return backend.providerAuthMethods()
    }

    override suspend fun authorizeProvider(
        providerId: String,
        methodIndex: Int,
        inputs: Map<String, String>,
    ): ProviderAuthAuthorization {
        ensureReady(explicitUserAction = true)
        return backend.authorizeProvider(providerId, methodIndex, inputs)
    }

    override suspend fun setProviderApiKey(
        providerId: String,
        apiKey: String,
        metadata: Map<String, String>,
    ): Boolean {
        ensureReady(explicitUserAction = true)
        return backend.setProviderApiKey(providerId, apiKey, metadata)
    }

    override suspend fun removeProviderAuth(providerId: String): Boolean = backend.removeProviderAuth(providerId)

    override suspend fun completeProviderOAuth(
        providerId: String,
        methodIndex: Int,
        code: String?,
    ): Boolean {
        ensureReady(explicitUserAction = true)
        return backend.completeProviderOAuth(providerId, methodIndex, code)
    }

    override suspend fun listProjects(directory: String?): List<OpenCodeProject> {
        ensureReady(explicitUserAction = false)
        return backend.listProjects(directory)
    }

    override suspend fun currentProject(directory: String?): OpenCodeProject {
        ensureReady(explicitUserAction = false)
        return backend.currentProject(directory)
    }

    override suspend fun pathInfo(directory: String?): OpenCodePathInfo {
        ensureReady(explicitUserAction = false)
        return backend.pathInfo(directory)
    }

    override suspend fun listFiles(
        directory: String,
        path: String,
    ): List<OpenCodeFileNode> {
        val hostFiles = files
        if (hostFiles != null) {
            return withContext(Dispatchers.IO) { hostFiles.list(directory, path) }
        }
        ensureReady(explicitUserAction = false)
        return backend.listFiles(directory, path)
    }

    override suspend fun readFile(
        directory: String,
        path: String,
    ): OpenCodeFileContent {
        val hostFiles = files
        if (hostFiles != null) {
            return withContext(Dispatchers.IO) { hostFiles.read(directory, path) }
        }
        ensureReady(explicitUserAction = false)
        return backend.readFile(directory, path)
    }

    override suspend fun readFileForEditing(
        directory: String,
        path: String,
    ): String {
        val hostFiles = files ?: return super.readFileForEditing(directory, path)
        return withContext(Dispatchers.IO) { hostFiles.readForEditing(directory, path) }
    }

    override suspend fun writeFile(
        directory: String,
        path: String,
        content: String,
        expectedContent: String?,
    ) {
        val hostFiles = files ?: return super.writeFile(directory, path, content, expectedContent)
        withContext(Dispatchers.IO) { hostFiles.write(directory, path, content, expectedContent) }
    }

    override suspend fun localFile(
        directory: String,
        path: String,
    ): File? {
        val hostFiles = files ?: return null
        return withContext(Dispatchers.IO) { hostFiles.localFile(directory, path) }
    }

    override suspend fun deleteFile(
        directory: String,
        path: String,
    ) {
        val hostFiles = files ?: return super.deleteFile(directory, path)
        withContext(Dispatchers.IO) { hostFiles.delete(directory, path) }
    }

    override suspend fun fileStatus(directory: String): List<OpenCodeFileChange> {
        ensureReady(explicitUserAction = false)
        return backend.fileStatus(directory)
    }

    override suspend fun searchText(
        directory: String,
        pattern: String,
    ): List<OpenCodeSearchMatch> {
        val hostFiles = files
        if (hostFiles != null) {
            return withContext(Dispatchers.IO) { hostFiles.search(directory, pattern) }
        }
        ensureReady(explicitUserAction = false)
        return backend.searchText(directory, pattern)
    }

    override suspend fun findFiles(
        directory: String,
        query: String,
        includeDirectories: Boolean?,
        type: String?,
        limit: Int?,
    ): List<String> {
        val hostFiles = files
        if (hostFiles != null) {
            return withContext(Dispatchers.IO) { hostFiles.find(directory, query, includeDirectories, limit) }
        }
        ensureReady(explicitUserAction = false)
        return backend.findFiles(directory, query, includeDirectories, type, limit)
    }

    override suspend fun vcsInfo(directory: String): OpenCodeVcsInfo {
        ensureReady(explicitUserAction = false)
        return backend.vcsInfo(directory)
    }

    override suspend fun vcsStatus(directory: String): List<OpenCodeFileChange> {
        ensureReady(explicitUserAction = false)
        return backend.vcsStatus(directory)
    }

    override suspend fun vcsDiff(
        directory: String,
        mode: String,
        context: Int?,
    ): List<OpenCodeFileChange> {
        ensureReady(explicitUserAction = false)
        return backend.vcsDiff(directory, mode, context)
    }

    override suspend fun sessionDiff(
        sessionId: String,
        directory: String?,
        messageId: String?,
    ): List<OpenCodeFileChange> {
        ensureReady(explicitUserAction = false)
        return backend.sessionDiff(sessionId, directory, messageId)
    }

    override suspend fun sessionTodo(
        sessionId: String,
        directory: String?,
    ): List<OpenCodeTodo> {
        ensureReady(explicitUserAction = false)
        return backend.sessionTodo(sessionId, directory)
    }

    override suspend fun sendMessage(
        sessionId: String,
        request: PromptRequest,
    ) {
        ensureReady(explicitUserAction = true)
        backend.sendMessage(sessionId, request)
    }

    override suspend fun abortSession(sessionId: String): Boolean = backend.abortSession(sessionId)

    override suspend fun renameSession(
        sessionId: String,
        title: String,
    ): OpenCodeSession = backend.renameSession(sessionId, title)

    override suspend fun deleteSession(sessionId: String): Boolean = backend.deleteSession(sessionId)

    override suspend fun respondToPermission(
        sessionId: String,
        permissionId: String,
        response: PermissionResponse,
        remember: Boolean,
    ): Boolean = backend.respondToPermission(sessionId, permissionId, response, remember)

    override suspend fun archiveSession(sessionId: String): OpenCodeSession = backend.archiveSession(sessionId)

    override suspend fun unarchiveSession(sessionId: String): OpenCodeSession = backend.unarchiveSession(sessionId)

    /** Servers removed since the runtime started: OpenCode has no delete endpoint, so they stay loaded until a restart. */
    private val removedMcpServers = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Whether added servers are saved, so the MCP screen can offer editing and removal. */
    override val savesMcpServers: Boolean get() = mcpConfig != null

    override suspend fun mcpServers(): List<com.yugahashimoto.andcode.core.api.McpServer> {
        ensureReady(explicitUserAction = false)
        val servers = backend.mcpServers()
        if (removedMcpServers.isEmpty()) return servers
        // A removed name that is saved again (re-added here or by an agent) is shown again.
        for (name in removedMcpServers.toList()) {
            if (savedMcpServer(name) != null) removedMcpServers.remove(name)
        }
        return servers.filterNot { it.name in removedMcpServers }
    }

    /**
     * Saves the server into `opencode.json` first, then registers it with the running OpenCode, which
     * replaces a server of the same name; the same call is therefore also how an edit is applied.
     */
    override suspend fun addMcpServer(body: kotlinx.serialization.json.JsonObject): com.yugahashimoto.andcode.core.api.McpServer {
        ensureReady(explicitUserAction = true)
        mcpConfig?.let { store ->
            val spec = OpenCodeMcpBody.toSpec(body)
            withContext(Dispatchers.IO) { store.add(spec) }
            removedMcpServers.remove(spec.name)
        }
        return backend.addMcpServer(body)
    }

    /** The saved definition of [name], for prefilling an edit; null when it was not added from the app. */
    override suspend fun savedMcpServer(name: String): McpServerSpec? =
        mcpConfig?.let { store -> withContext(Dispatchers.IO) { store.entry(name, AgentMcpConfig.OPENCODE) } }

    /**
     * Deletes [name] from `opencode.json` and disconnects it. OpenCode cannot unload a server, so it
     * is hidden from [mcpServers] until the next restart, when the saved config no longer has it.
     */
    override suspend fun removeMcpServer(name: String): Boolean {
        val removed = mcpConfig?.let { store -> withContext(Dispatchers.IO) { store.remove(name, setOf(AgentMcpConfig.OPENCODE)) } } ?: 0
        val disconnected = runCatching { backend.disconnectMcpServer(name) }.getOrDefault(false)
        if (removed > 0 || disconnected) removedMcpServers.add(name)
        return removed > 0 || disconnected
    }

    override suspend fun connectMcpServer(name: String): Boolean {
        ensureReady(explicitUserAction = true)
        return backend.connectMcpServer(name)
    }

    override suspend fun disconnectMcpServer(name: String): Boolean = backend.disconnectMcpServer(name)

    override suspend fun removeMcpAuth(name: String): com.yugahashimoto.andcode.core.api.McpAuthRemoval = backend.removeMcpAuth(name)

    override suspend fun mcpAuth(name: String): com.yugahashimoto.andcode.core.api.McpAuthStart = backend.mcpAuth(name)

    override suspend fun mcpAuthCallback(
        name: String,
        code: String,
    ): com.yugahashimoto.andcode.core.api.McpAuthStatus = backend.mcpAuthCallback(name, code)

    override suspend fun config(): kotlinx.serialization.json.JsonElement {
        ensureReady(explicitUserAction = false)
        return backend.config()
    }

    override suspend fun updateConfig(patch: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonElement {
        ensureReady(explicitUserAction = true)
        return backend.updateConfig(patch)
    }

    override suspend fun configProviders(): List<com.yugahashimoto.andcode.core.api.ConfiguredProvider> {
        ensureReady(explicitUserAction = false)
        return backend.configProviders()
    }

    override suspend fun commands(): List<com.yugahashimoto.andcode.core.api.OpenCodeCommand> {
        ensureReady(explicitUserAction = false)
        return backend.commands()
    }

    override suspend fun skills(): List<com.yugahashimoto.andcode.core.api.OpenCodeSkill> {
        ensureReady(explicitUserAction = false)
        return backend.skills()
    }

    override suspend fun executeCommand(
        sessionId: String,
        command: String,
        arguments: String,
    ) {
        ensureReady(explicitUserAction = true)
        backend.executeCommand(sessionId, command, arguments)
    }

    override suspend fun summarizeSession(
        sessionId: String,
        providerId: String,
        modelId: String,
    ): Boolean {
        ensureReady(explicitUserAction = true)
        return backend.summarizeSession(sessionId, providerId, modelId)
    }

    override suspend fun answerQuestion(
        requestId: String,
        answers: List<List<String>>,
        directory: String?,
    ): Boolean = backend.answerQuestion(requestId, answers, directory)

    override suspend fun rejectQuestion(
        requestId: String,
        directory: String?,
    ): Boolean = backend.rejectQuestion(requestId, directory)

    override suspend fun pendingQuestions(directory: String?): List<QuestionRequest> {
        ensureReady(explicitUserAction = false)
        return backend.pendingQuestions(directory)
    }

    override fun events(): Flow<OpenCodeEvent> = backend.events()

    fun destroy() {
        scope.cancel()
    }

    private fun mapStatus(status: LocalRuntimeStatus): RuntimeState =
        when (status) {
            LocalRuntimeStatus.NotInstalled -> RuntimeState.Unavailable(messages.notInstalled)
            is LocalRuntimeStatus.UnsupportedAbi -> RuntimeState.Unavailable(messages.unsupportedAbi(status.abi))
            is LocalRuntimeStatus.Installing -> RuntimeState.Connecting
            is LocalRuntimeStatus.Starting -> RuntimeState.Connecting
            is LocalRuntimeStatus.Updating -> RuntimeState.Connecting
            is LocalRuntimeStatus.Stopped -> RuntimeState.Disconnected
            is LocalRuntimeStatus.Broken -> RuntimeState.Failed(status.reason)
            is LocalRuntimeStatus.Ready -> RuntimeState.Connected(status.version)
        }

    private fun RuntimeState.describe(): String =
        when (this) {
            RuntimeState.Disconnected -> messages.runtimeStopped
            RuntimeState.Connecting -> messages.runtimeConnecting
            is RuntimeState.Connected -> "OpenCode $version"
            is RuntimeState.Unavailable -> reason
            is RuntimeState.Failed -> message
        }
}
