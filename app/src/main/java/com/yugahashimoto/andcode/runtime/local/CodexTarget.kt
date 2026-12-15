package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.McpDecision
import com.yugahashimoto.andcode.core.api.McpServer
import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeFileChange
import com.yugahashimoto.andcode.core.api.OpenCodeFileContent
import com.yugahashimoto.andcode.core.api.OpenCodeFileNode
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeSearchMatch
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeVcsInfo
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderAuthAuthorization
import com.yugahashimoto.andcode.core.api.ProviderAuthMethod
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeCapabilities
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.SubscriptionRateLimit
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File

/**
 * Adapts [CodexRuntime] to this app's [RuntimeTarget]/`OpenCodeBackend` interface.
 *
 * File browsing reuses [ClaudeWorkspaceFiles] the same way [AntigravityTarget] does: Codex shares
 * the same `/workspace` bind mount as every other local agent, so it needs no target-specific file
 * API. The same holds for VCS status/diff: rather than guess at an unverified app-server route,
 * those are read from the sandbox's own `git`, exactly like [ClaudeCodeTarget]. MCP servers, skills,
 * commands and config editing are left at `OpenCodeBackend`'s `unsupported()` defaults - the
 * app-server protocol has equivalents for some of these (`mcpServerStatus/list`, `skills/list`,
 * `config/read`), but none were exercised against a live, signed-in account (see docs/CODEX.md), so
 * wiring them up is left for a follow-up rather than guessed at.
 */
class CodexTarget(
    private val runtime: CodexRuntime,
    private val messages: CodexMessages = CodexMessages.Default,
) : RuntimeTarget, DeviceWorkspaceFileActions {
    override val id = LocalAgent.CODEX.targetId
    override val displayName = "Codex"
    override val agent = LocalAgent.CODEX
    override val kind = BackendKind.LOCAL
    override val type = RuntimeType.LOCAL

    // permissions and questions are unconditionally true, unlike ClaudeCodeTarget's bridge-gated
    // flags: Codex's command/file-change/permissions approvals and item/tool/requestUserInput
    // prompts work whenever the app-server process is up, with no separate bridge-install step.
    // toolEvents is true because CodexItemParser streams commandExecution/fileChange/mcpToolCall
    // items as live "tool" part updates the same way ClaudeStreamJsonParser does. Each turn is a
    // multiplexed RPC call rather than a fresh process, so forcesQueue does not apply the way it
    // does for Antigravity.
    override val capabilities =
        RuntimeCapabilities(
            supportsSteering = true,
            abortsBeforeInterrupt = true,
            permissions = true,
            questions = true,
            toolEvents = true,
            providerModelList = true,
            diffCapable = true,
            fileEditing = true,
        )

    /** The ChatGPT sign-in [completeProviderOAuth] is waiting on, set by [authorizeProvider]. */
    @Volatile private var activeLoginId: String? = null

    private val mutableState = MutableStateFlow<RuntimeState>(RuntimeState.Disconnected)
    override val state: StateFlow<RuntimeState> = mutableState.asStateFlow()

    override val rateLimits: StateFlow<SubscriptionRateLimit?>
        get() = runtime.rateLimits

    override val supportsRateLimits: Boolean = true
    override val canRefreshRateLimits: Boolean = true

    override suspend fun refreshRateLimits() {
        withContext(Dispatchers.IO) { runtime.refreshRateLimits() }
    }

    private val files =
        ClaudeWorkspaceFiles(
            workspaceHostDir = File(runtime.runtimeDirectory, "workspace"),
            rootfsHostDir = File(runtime.runtimeDirectory, "environment/rootfs"),
        )

    override val deviceFiles: ClaudeWorkspaceFiles get() = files

    override suspend fun connect(): Result<OpenCodeHealth> =
        withContext(Dispatchers.IO) {
            runCatching {
                val version = runtime.version() ?: error("Codex is not installed or incompatible with this ABI")
                val wasConnected = mutableState.value is RuntimeState.Connected
                mutableState.value = RuntimeState.Connected(version)
                // A chat opened while Codex was unusable (not yet installed, or an install that
                // predates the code-mode host) checked health once, failed, and then sat
                // disconnected: a message sent there went to the offline queue and never left it.
                // ServerConnected is what the chat listens for to recover and drain that queue.
                if (!wasConnected) runtime.announceConnected()
                OpenCodeHealth(true, version)
            }.onFailure { mutableState.value = RuntimeState.Unavailable(it.message ?: "Codex unavailable") }
        }

    override fun disconnect() {
        runtime.stopAll()
        mutableState.value = RuntimeState.Disconnected
    }

    override suspend fun health(): OpenCodeHealth = connect().getOrElse { OpenCodeHealth(false, "") }

    override suspend fun listSessions(directory: String?): List<OpenCodeSession> = withContext(Dispatchers.IO) { runtime.listSessions() }

    override suspend fun createSession(
        title: String?,
        directory: String?,
    ): OpenCodeSession = withContext(Dispatchers.IO) { runtime.createSession(title, directory ?: "/workspace") }

    override suspend fun renameSession(
        sessionId: String,
        title: String,
    ): OpenCodeSession =
        withContext(Dispatchers.IO) {
            // Unlike createSession, this can't return a locally-patched copy instead of a second round
            // trip: thread/name/set's own response (ThreadSetNameResponse) is an empty object per the
            // protocol schema, so the only way to get back an OpenCodeSession reflecting the new title
            // is to ask the server for it.
            runtime.renameSession(sessionId, title)
            runtime.session(sessionId)
        }

    override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> =
        withContext(Dispatchers.IO) { runtime.listMessages(sessionId) }

    // Subscribe before the initial read so a write during a session switch cannot be missed.
    internal fun observeUsage(sessionId: String): Flow<List<CodexTurnUsage>> =
        runtime.usage.updates
            .onSubscription { emit(sessionId) }
            .filter { it == sessionId }
            .map {
                try {
                    recordedUsage(sessionId)
                } catch (error: java.io.IOException) {
                    emptyList()
                } catch (error: IllegalArgumentException) {
                    emptyList()
                }
            }

    internal suspend fun recordedUsage(sessionId: String): List<CodexTurnUsage> =
        withContext(Dispatchers.IO) { runtime.usage.read(sessionId) }

    // listMessages backfills a chat's whole history into the message store, which keeps every chat
    // in memory: reading it for each listed chat is not something a background scan may cause.
    override suspend fun listMessagesForScan(sessionId: String): List<OpenCodeMessage>? =
        withContext(Dispatchers.IO) { runtime.storedMessages(sessionId).ifEmpty { null } }

    /** Each model's defaults from the last catalogue this target built, so a turn can state them. */
    @Volatile private var knownModels: Map<String, OpenCodeModel> = emptyMap()

    /** The `isDefault` model from the last `model/list`, for a turn that names no model. */
    @Volatile private var knownDefaultModelId: String? = null

    /** Whether [sendMessage] already re-read `model/list` successfully for a model it did not know. */
    @Volatile private var modelsRefreshed = false

    override suspend fun listProviders(): ProviderCatalog =
        withContext(Dispatchers.IO) {
            // Two independent app-server round trips: run them concurrently rather than doubling
            // the latency of a call this app makes on every runtime selection and catalogue refresh.
            val models = async { runtime.modelList() }
            val signedIn = async { runtime.isSignedIn() }
            val listing = models.await()
            rememberModels(listing)
            CodexModels.catalog(listing, connected = signedIn.await())
        }

    private fun rememberModels(listing: JsonObject) {
        val catalog = CodexModels.catalog(listing, connected = false)
        knownModels = catalog.all.single().models
        knownDefaultModelId = CodexModels.defaultModelId(listing)
    }

    override suspend fun listAgents(): List<OpenCodeAgent> = CodexModels.agents()

    // Index 0 is the ChatGPT browser sign-in, 1 the API key: authorizeProvider and setProviderApiKey
    // answer for exactly these two, and the dialog that lists them is the one OpenCode's providers use.
    override suspend fun providerAuthMethods(): Map<String, List<ProviderAuthMethod>> =
        mapOf(
            CodexModels.PROVIDER_ID to
                listOf(
                    ProviderAuthMethod(type = "oauth", label = messages.signInChatgptLabel),
                    ProviderAuthMethod(type = "api", label = messages.signInApiKeyLabel),
                ),
        )

    override suspend fun setProviderApiKey(
        providerId: String,
        apiKey: String,
        metadata: Map<String, String>,
    ): Boolean {
        if (providerId != CodexModels.PROVIDER_ID) return false
        return withContext(Dispatchers.IO) { runtime.loginWithApiKey(apiKey).isSuccess }
    }

    override suspend fun removeProviderAuth(providerId: String): Boolean {
        if (providerId != CodexModels.PROVIDER_ID) return false
        withContext(Dispatchers.IO) { runtime.logout() }
        return true
    }

    override suspend fun authorizeProvider(
        providerId: String,
        methodIndex: Int,
        inputs: Map<String, String>,
    ): ProviderAuthAuthorization {
        require(providerId == CodexModels.PROVIDER_ID && methodIndex == CHATGPT_METHOD_INDEX) {
            "Codex has no browser sign-in for provider '$providerId' method $methodIndex"
        }
        val login = withContext(Dispatchers.IO) { runtime.startChatgptLogin() }
        activeLoginId = login.loginId
        // "auto": the UI opens the URL, then polls completeProviderOAuth until the browser has been
        // through Codex's local callback - the same shape as OpenCode's own OAuth providers.
        return ProviderAuthAuthorization(
            url = login.authUrl,
            method = "auto",
            instructions = messages.signInBrowserInstructions,
        )
    }

    override suspend fun mcpServers(): List<McpServer> = runtime.mcpServers()

    /**
     * Adds a server through `codex mcp add`. The dialog sends the same `{name, url | command}` body
     * it sends Claude Code and Antigravity, so it is translated here rather than given its own form.
     */
    override suspend fun addMcpServer(body: JsonObject): McpServer {
        val name = body.text("name")?.trim()?.takeIf(String::isNotEmpty) ?: error("An MCP server needs a name")
        runtime.addMcpServer(name, body.text("url"), body.text("command"))
        return runtime.mcpServers().firstOrNull { it.name == name } ?: McpServer(name = name)
    }

    /**
     * Deletes the server's configuration. Codex, like Claude Code, uses every server it has
     * configured, so there is no disconnect to offer - removal is the only operation (see
     * McpUiState.supportsConnectToggle).
     */
    override suspend fun disconnectMcpServer(name: String): Boolean = runtime.removeMcpServer(name)

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    /** Abandons a browser sign-in that [authorizeProvider] started and the user never finished. */
    suspend fun cancelSignIn() {
        val loginId = activeLoginId ?: return
        activeLoginId = null
        withContext(Dispatchers.IO) { runtime.cancelChatgptLogin(loginId) }
    }

    override suspend fun completeProviderOAuth(
        providerId: String,
        methodIndex: Int,
        code: String?,
    ): Boolean {
        val loginId = activeLoginId ?: return false
        return when (val outcome = runtime.chatgptLoginOutcome(loginId)) {
            null -> false
            CodexLoginTracker.Outcome.Succeeded -> {
                activeLoginId = null
                runtime.forgetChatgptLogin(loginId)
                true
            }
            is CodexLoginTracker.Outcome.Failed -> {
                activeLoginId = null
                runtime.forgetChatgptLogin(loginId)
                throw IllegalStateException(outcome.message)
            }
        }
    }

    override fun prepareSteer(
        sessionId: String,
        request: PromptRequest,
    ): (suspend () -> Unit)? {
        val turnId = runtime.activeTurnId(sessionId) ?: return null
        return {
            withContext(Dispatchers.IO) {
                runtime.steer(sessionId, turnId, request.text, request.attachments)
            }
        }
    }

    override suspend fun sendMessage(
        sessionId: String,
        request: PromptRequest,
    ) {
        withContext(Dispatchers.IO) {
            // Only this target's own provider may supply a model. The voice assistant and schedules
            // can pair a stored provider/model with a different runtime, and forwarding another
            // agent's id made Codex reject the turn (for example Claude's "fable" alias).
            val forwarded = request.forwardedModel(CodexModels.PROVIDER_ID)
            val requestedModelId = forwarded.modelId?.takeIf(String::isNotBlank)
            var model = resolveKnownModel(requestedModelId)
            if (model == null && !modelsRefreshed) {
                // Once per target: the catalogue may simply not have been built yet (a turn sent
                // before the picker loaded), and that read also fills in the default model id. Only a
                // successful read counts, so a server still starting up is asked again next turn.
                runCatching { rememberModels(runtime.modelList()) }.onSuccess { modelsRefreshed = true }
                model = resolveKnownModel(requestedModelId)
            }
            val settings = resolveCodexTurnSettings(forwarded.variant, forwarded.serviceTier, model)
            runtime.send(
                sessionId = sessionId,
                prompt = request.text,
                model = forwarded.modelId,
                effort = settings.effort,
                serviceTier = settings.serviceTier,
                attachments = request.attachments,
            )
        }
    }

    /** The cached model for [modelId], or for Codex's default model when the turn names none. */
    private fun resolveKnownModel(modelId: String?): OpenCodeModel? = (modelId ?: knownDefaultModelId)?.let(knownModels::get)

    internal suspend fun reconcileIdle(sessionId: String): Boolean =
        withContext(Dispatchers.IO) {
            val turnId = runtime.activeTurnId(sessionId) ?: return@withContext false
            runtime.reconcileIdle(sessionId, turnId)
        }

    override suspend fun abortSession(sessionId: String): Boolean = withContext(Dispatchers.IO) { runtime.abort(sessionId) }

    override suspend fun deleteSession(sessionId: String): Boolean = withContext(Dispatchers.IO) { runtime.deleteSession(sessionId) }

    override suspend fun archiveSession(sessionId: String): OpenCodeSession =
        withContext(Dispatchers.IO) { runtime.archiveSession(sessionId) }

    /** `thread/read` finds archived threads too, unlike the default lookup through [listSessions]. */
    override suspend fun session(sessionId: String): OpenCodeSession = withContext(Dispatchers.IO) { runtime.session(sessionId) }

    override suspend fun listArchivedSessions(directory: String?): List<OpenCodeSession> =
        withContext(Dispatchers.IO) { runtime.listArchivedSessions() }.filter { directory == null || it.directory == directory }

    override suspend fun unarchiveSession(sessionId: String): OpenCodeSession =
        withContext(Dispatchers.IO) { runtime.unarchiveSession(sessionId) }

    override suspend fun respondToPermission(
        sessionId: String,
        permissionId: String,
        response: PermissionResponse,
        remember: Boolean,
    ): Boolean = withContext(Dispatchers.IO) { runtime.respondToPermission(permissionId, response, remember) }

    override suspend fun answerQuestion(
        requestId: String,
        answers: List<List<String>>,
        directory: String?,
    ): Boolean = withContext(Dispatchers.IO) { runtime.answerQuestion(requestId, answers) }

    override suspend fun respondToElicitation(
        requestId: String,
        decision: McpDecision,
        answers: List<List<String>>,
    ): Boolean = withContext(Dispatchers.IO) { runtime.elicitations.respond(requestId, decision, answers) }

    override suspend fun rejectQuestion(
        requestId: String,
        directory: String?,
    ): Boolean = withContext(Dispatchers.IO) { runtime.rejectQuestion(requestId) }

    override suspend fun pendingQuestions(directory: String?): List<QuestionRequest> =
        withContext(Dispatchers.IO) { runtime.pendingQuestions() }

    override fun events(): Flow<OpenCodeEvent> = runtime.events()

    override suspend fun listFiles(
        directory: String,
        path: String,
    ): List<OpenCodeFileNode> = withContext(Dispatchers.IO) { files.list(directory, path) }

    override suspend fun readFile(
        directory: String,
        path: String,
    ): OpenCodeFileContent = withContext(Dispatchers.IO) { files.read(directory, path) }

    override suspend fun readFileForEditing(
        directory: String,
        path: String,
    ): String = withContext(Dispatchers.IO) { files.readForEditing(directory, path) }

    override suspend fun writeFile(
        directory: String,
        path: String,
        content: String,
        expectedContent: String?,
    ) = withContext(Dispatchers.IO) { files.write(directory, path, content, expectedContent) }

    override suspend fun findFiles(
        directory: String,
        query: String,
        includeDirectories: Boolean?,
        type: String?,
        limit: Int?,
    ): List<String> = withContext(Dispatchers.IO) { files.find(directory, query, includeDirectories, limit) }

    override suspend fun searchText(
        directory: String,
        pattern: String,
    ): List<OpenCodeSearchMatch> = withContext(Dispatchers.IO) { files.search(directory, pattern) }

    // Codex has no VCS protocol, but the shared Alpine sandbox has git and the workspace is mounted
    // into it - the same fallback [ClaudeCodeTarget] uses for the questions its protocol lacks.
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

    override suspend fun fileStatus(directory: String): List<OpenCodeFileChange> = vcsStatus(directory)

    override suspend fun sessionDiff(
        sessionId: String,
        directory: String?,
        messageId: String?,
    ): List<OpenCodeFileChange> {
        // The callers name the chat's folder, but a direct caller may not: fall back to the thread's
        // own cwd the way Claude Code and Antigravity use their session records, and only then to
        // /workspace. A missing thread must not fail the diff, just leave it empty.
        val dir =
            directory
                ?: withContext(Dispatchers.IO) {
                    runCatching { runtime.session(sessionId).directory }.getOrNull()
                }
                ?: WORKSPACE_ROOT
        return vcsDiff(dir, mode = "unified", context = 3)
    }

    override suspend fun listWorkspaces(): List<WorkspaceRef> = listOf(WorkspaceRef("/workspace", "workspace", "/workspace"))

    private companion object {
        const val WORKSPACE_ROOT = "/workspace"

        /** Position of the ChatGPT sign-in in [providerAuthMethods]; the API key follows it. */
        const val CHATGPT_METHOD_INDEX = 0
    }
}
