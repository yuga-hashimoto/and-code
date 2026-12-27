package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.McpServer
import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeCommand
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeFileChange
import com.yugahashimoto.andcode.core.api.OpenCodeFileContent
import com.yugahashimoto.andcode.core.api.OpenCodeFileNode
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodePathInfo
import com.yugahashimoto.andcode.core.api.OpenCodeProject
import com.yugahashimoto.andcode.core.api.OpenCodeSearchMatch
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeSkill
import com.yugahashimoto.andcode.core.api.OpenCodeTodo
import com.yugahashimoto.andcode.core.api.OpenCodeVcsInfo
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderAuthMethod
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.ContextWindowUsage
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeCapabilities
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.WorkspaceRef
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File

@Suppress("TooManyFunctions") // A runtime target implements one method per RuntimeTarget call.
class LocalRuntimeTarget(
    private val runtimeManager: LocalRuntimeManager,
    private val backend: LocalOpenCodeBackend,
    private val messages: LocalRuntimeMessages = LocalRuntimeMessages,
    /**
     * Host-side access to the workspace folders. Used for direct file listing, search, editing,
     * and deletion so the local explorer always reads the live on-device directory tree (matching
     * the other local agents and avoiding stale server-side listings after delete/re-import).
     * Null falls back to the backend's own reads and leaves the file viewer read-only.
     */
    private val files: ClaudeWorkspaceFiles? = null,
    /**
     * Where servers added from the app are saved (`opencode.json` in the OpenCode rootfs).
     */
    private val mcpConfig: McpConfigStore? = null,
    private val stopBackendProcess: suspend () -> Unit = { backend.stopProcess() },
) : RuntimeTarget,
    SavedMcpServers {
    override val id: String = LocalAgent.OPEN_CODE.targetId
    override val displayName: String = "OpenCode"
    override val agent: LocalAgent = LocalAgent.OPEN_CODE
    override val type: RuntimeType = RuntimeType.LOCAL
    override val kind: BackendKind = BackendKind.LOCAL

    override val capabilities: RuntimeCapabilities
        get() =
            RuntimeCapabilities(
                permissions = true,
                questions = true,
                toolEvents = true,
                providerModelList = true,
                abortsBeforeInterrupt = true,
                editMessages = true,
                forkSessions = true,
                diffCapable = true,
                configEditing = true,
                customProviders = true,
                mcpOAuth = true,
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
                // Updating is published before the download starts and restored to Ready when it
                // fails, so stopping here would kill a running chat for a download that never
                // touched the runtime. Update/rollback stop the process only when they apply.
                if (status !is LocalRuntimeStatus.Ready && status !is LocalRuntimeStatus.Updating) {
                    runCatching { stopBackendProcess() }
                }
                mutableState.value = mapStatus(status)
            }
        }
    }

    fun refreshLocalState(): RuntimeState =
        mapStatus(runtimeManager.status()).also {
            mutableState.value = it
        }

    override suspend fun applyLocalConfigChange() {
        runtimeManager.restart().getOrThrow()
    }

    override suspend fun connect(): Result<OpenCodeHealth> {
        val localStatus = withContext(Dispatchers.IO) { runtimeManager.status() }
        if (localStatus !is LocalRuntimeStatus.Ready) {
            val state = mapStatus(localStatus)
            mutableState.value = state
            return Result.failure(IllegalStateException(state.describe()))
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
                mutableState.value =
                    RuntimeState.Failed(
                        error.message?.takeIf(String::isNotBlank) ?: messages.localRuntimeConnectionFailed,
                    )
            }
    }

    override fun disconnect() {
        scope.launch(Dispatchers.IO) { runCatching { backend.stopProcess() } }
        mutableState.value = mapStatus(runtimeManager.status())
    }

    override suspend fun listWorkspaces(): List<WorkspaceRef> {
        val current = runCatching { backend.pathInfo().directory }.getOrNull()
        val sessions = runCatching { backend.listSessions() }.getOrDefault(emptyList())
        val projects = runCatching { backend.listProjects() }.getOrDefault(emptyList())
        return mergeWorkspaceRefs(current, sessions, projects, excludeSystemPaths = true)
    }

    override suspend fun health(): OpenCodeHealth = backend.health()

    override suspend fun listSessions(directory: String?): List<OpenCodeSession> = backend.listSessions(directory)

    override suspend fun listArchivedSessions(directory: String?): List<OpenCodeSession> = backend.listArchivedSessions(directory)

    override suspend fun listProjectSessions(directory: String): List<OpenCodeSession> = backend.listProjectSessions(directory)

    override suspend fun createSession(
        title: String?,
        directory: String?,
    ): OpenCodeSession = backend.createSession(title, directory)

    override suspend fun session(sessionId: String): OpenCodeSession = backend.session(sessionId)

    override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = backend.listMessages(sessionId)

    internal suspend fun recordedUsage(sessionId: String): Map<String, RecordedTurnUsage> =
        withContext(Dispatchers.IO) { backend.recordedUsage(sessionId) }

    // Background scans (PR discovery, message search, usage) must not spawn an ACP process.
    override suspend fun listMessagesForScan(sessionId: String): List<OpenCodeMessage>? =
        withContext(Dispatchers.IO) {
            backend.storedMessages(sessionId).ifEmpty { null }
        }

    override suspend fun forkSession(
        sessionId: String,
        messageId: String?,
    ): OpenCodeSession = backend.forkSession(sessionId, messageId)

    override suspend fun deleteMessage(
        sessionId: String,
        messageId: String,
    ): Boolean = backend.deleteMessage(sessionId, messageId)

    override suspend fun listProviders(): ProviderCatalog = backend.listProviders()

    override suspend fun listAgents(): List<OpenCodeAgent> = backend.listAgents()

    override suspend fun providerAuthMethods(): Map<String, List<ProviderAuthMethod>> = backend.providerAuthMethods()

    override suspend fun authorizeProvider(
        providerId: String,
        methodIndex: Int,
        inputs: Map<String, String>,
    ): com.yugahashimoto.andcode.core.api.ProviderAuthAuthorization = backend.authorizeProvider(providerId, methodIndex, inputs)

    override suspend fun completeProviderOAuth(
        providerId: String,
        methodIndex: Int,
        code: String?,
    ): Boolean = backend.completeProviderOAuth(providerId, methodIndex, code)

    override suspend fun setProviderApiKey(
        providerId: String,
        apiKey: String,
        metadata: Map<String, String>,
    ): Boolean = backend.setProviderApiKey(providerId, apiKey, metadata)

    override suspend fun removeProviderAuth(providerId: String): Boolean = backend.removeProviderAuth(providerId)

    override suspend fun listProjects(directory: String?): List<OpenCodeProject> = backend.listProjects(directory)

    override suspend fun currentProject(directory: String?): OpenCodeProject = backend.currentProject(directory)

    override suspend fun pathInfo(directory: String?): OpenCodePathInfo = backend.pathInfo(directory)

    override suspend fun listFiles(
        directory: String,
        path: String,
    ): List<OpenCodeFileNode> {
        val hostFiles = files
        if (hostFiles != null) {
            return withContext(Dispatchers.IO) { hostFiles.list(directory, path) }
        }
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

    override suspend fun localDirectory(directory: String): File? {
        val hostFiles = files ?: return null
        return withContext(Dispatchers.IO) { hostFiles.localDirectory(directory) }
    }

    override suspend fun deleteFile(
        directory: String,
        path: String,
    ) {
        val hostFiles = files ?: return super.deleteFile(directory, path)
        withContext(Dispatchers.IO) { hostFiles.delete(directory, path) }
    }

    override suspend fun fileStatus(directory: String): List<OpenCodeFileChange> = backend.fileStatus(directory)

    override suspend fun searchText(
        directory: String,
        pattern: String,
    ): List<OpenCodeSearchMatch> {
        val hostFiles = files
        if (hostFiles != null) {
            return withContext(Dispatchers.IO) { hostFiles.search(directory, pattern) }
        }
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
        return backend.findFiles(directory, query, includeDirectories, type, limit)
    }

    override suspend fun vcsInfo(directory: String): OpenCodeVcsInfo = backend.vcsInfo(directory)

    override suspend fun vcsStatus(directory: String): List<OpenCodeFileChange> = backend.vcsStatus(directory)

    override suspend fun vcsDiff(
        directory: String,
        mode: String,
        context: Int?,
    ): List<OpenCodeFileChange> = backend.vcsDiff(directory, mode, context)

    override suspend fun sessionDiff(
        sessionId: String,
        directory: String?,
        messageId: String?,
    ): List<OpenCodeFileChange> = backend.sessionDiff(sessionId, directory, messageId)

    override suspend fun sessionTodo(
        sessionId: String,
        directory: String?,
    ): List<OpenCodeTodo> = backend.sessionTodo(sessionId, directory)

    override suspend fun sendMessage(
        sessionId: String,
        request: PromptRequest,
    ) = backend.sendMessage(sessionId, request)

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

    override val savesMcpServers: Boolean get() = mcpConfig != null

    override suspend fun mcpServers(): List<McpServer> = backend.mcpServers()

    override suspend fun addMcpServer(body: JsonObject): McpServer {
        mcpConfig?.let { store ->
            val spec = OpenCodeMcpBody.toSpec(body)
            withContext(Dispatchers.IO) { store.add(spec) }
            runCatching { backend.stopProcess() }
        }
        return backend.addMcpServer(body)
    }

    override suspend fun savedMcpServer(name: String): McpServerSpec? =
        mcpConfig?.let { store -> withContext(Dispatchers.IO) { store.entry(name, AgentMcpConfig.OPENCODE) } }

    override suspend fun removeMcpServer(name: String): Boolean {
        val removed =
            mcpConfig?.let { store ->
                withContext(Dispatchers.IO) { store.remove(name, setOf(AgentMcpConfig.OPENCODE)) }
            } ?: 0
        if (removed > 0) {
            runCatching { backend.stopProcess() }
            return true
        }
        return backend.disconnectMcpServer(name)
    }

    override suspend fun connectMcpServer(name: String): Boolean = backend.connectMcpServer(name)

    override suspend fun disconnectMcpServer(name: String): Boolean = backend.disconnectMcpServer(name)

    override suspend fun mcpAuth(name: String): com.yugahashimoto.andcode.core.api.McpAuthStart = backend.mcpAuth(name)

    override suspend fun mcpAuthCallback(
        name: String,
        code: String,
    ): com.yugahashimoto.andcode.core.api.McpAuthStatus = backend.mcpAuthCallback(name, code)

    override suspend fun removeMcpAuth(name: String): com.yugahashimoto.andcode.core.api.McpAuthRemoval = backend.removeMcpAuth(name)

    override suspend fun config(): JsonElement = backend.config()

    override suspend fun updateConfig(patch: JsonObject): JsonElement = backend.updateConfig(patch)

    override suspend fun configProviders() = backend.configProviders()

    override suspend fun commands(): List<OpenCodeCommand> = backend.commands()

    override suspend fun skills(): List<OpenCodeSkill> = backend.skills()

    override suspend fun executeCommand(
        sessionId: String,
        command: String,
        arguments: String,
    ) = backend.executeCommand(sessionId, command, arguments)

    override suspend fun summarizeSession(
        sessionId: String,
        providerId: String,
        modelId: String,
    ): Boolean = backend.summarizeSession(sessionId, providerId, modelId)

    override suspend fun contextWindowUsage(sessionId: String): ContextWindowUsage? = backend.contextWindowUsage(sessionId)

    override suspend fun answerQuestion(
        requestId: String,
        answers: List<List<String>>,
        directory: String?,
    ): Boolean = backend.answerQuestion(requestId, answers, directory)

    override suspend fun rejectQuestion(
        requestId: String,
        directory: String?,
    ): Boolean = backend.rejectQuestion(requestId, directory)

    override suspend fun pendingQuestions(directory: String?): List<QuestionRequest> = backend.pendingQuestions(directory)

    override fun events(): Flow<OpenCodeEvent> = backend.events()

    fun destroy() {
        scope.cancel()
    }

    private fun mapStatus(status: LocalRuntimeStatus): RuntimeState =
        when (status) {
            LocalRuntimeStatus.NotInstalled -> RuntimeState.Unavailable(messages.notInstalled)
            is LocalRuntimeStatus.UnsupportedAbi -> RuntimeState.Unavailable(messages.unsupportedAbi(status.abi))
            is LocalRuntimeStatus.Installing -> RuntimeState.Connecting
            is LocalRuntimeStatus.Updating -> RuntimeState.Connecting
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
