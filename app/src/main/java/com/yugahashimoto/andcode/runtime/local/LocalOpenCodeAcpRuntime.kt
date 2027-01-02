package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.acp.AcpAvailableCommand
import com.yugahashimoto.andcode.core.acp.AcpConfigOption
import com.yugahashimoto.andcode.core.acp.AcpEventTranslator
import com.yugahashimoto.andcode.core.acp.AcpPromptResult
import com.yugahashimoto.andcode.core.acp.AcpProtocolCodec
import com.yugahashimoto.andcode.core.acp.AcpRpcException
import com.yugahashimoto.andcode.core.acp.AcpSessionInfo
import com.yugahashimoto.andcode.core.acp.AcpSessionUpdate
import com.yugahashimoto.andcode.core.acp.AcpStdioClient
import com.yugahashimoto.andcode.core.acp.acpToolNameForKind
import com.yugahashimoto.andcode.core.api.ConfiguredProvider
import com.yugahashimoto.andcode.core.api.McpAuthRemoval
import com.yugahashimoto.andcode.core.api.McpAuthStart
import com.yugahashimoto.andcode.core.api.McpAuthStatus
import com.yugahashimoto.andcode.core.api.McpServer
import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeApi
import com.yugahashimoto.andcode.core.api.OpenCodeApiException
import com.yugahashimoto.andcode.core.api.OpenCodeCommand
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeFileChange
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageError
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeModelLimit
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeSessionTokens
import com.yugahashimoto.andcode.core.api.OpenCodeSkill
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.OpenCodeTodo
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderAuthAuthorization
import com.yugahashimoto.andcode.core.api.ProviderAuthMethod
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.core.api.hasConnectedModels
import com.yugahashimoto.andcode.runtime.ContextWindowUsage
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

/**
 * Drives the on-device OpenCode CLI over ACP (`opencode acp` stdio JSON-RPC 2.0) without a
 * persistent `opencode serve` HTTP daemon or fixed local port.
 *
 * The child process is spawned lazily on the first ACP call and multiplexes all local OpenCode
 * sessions over stdin/stdout. Operations not covered by ACP (provider catalog metadata, auth file
 * edits, MCP config management, workspace git/files) use official OpenCode CLI commands and the
 * guest config files directly.
 */
@Suppress("TooManyFunctions", "LargeClass", "LongParameterList")
class LocalOpenCodeAcpRuntime(
    internal val runtimeDirectory: File,
    private val installedRuntimeProvider: () -> LocalRuntimeInstaller.InstalledRuntime?,
    private val processStarter: (LocalRuntimeInstaller.InstalledRuntime) -> AcpProcessHandle,
    private val commandRunner: (
        commandText: String,
        timeoutSeconds: Long,
        workspaceDirectory: File?,
    ) -> LocalRuntimeCommandResult = { _, _, _ ->
        LocalRuntimeCommandResult(exitCode = 1, output = "")
    },
    private val providerCredentials: LocalProviderCredentialStore? = null,
    private val customProviders: CustomProviderStore? = null,
    private val systemPrompt: () -> String? = { null },
    private val clientVersion: String = "1.0.0",
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val providerCatalogReadyTimeoutMillis: Long = PROVIDER_CATALOG_READY_TIMEOUT_MS,
    private val ephemeralHttp: EphemeralOpenCodeHttpBridge =
        DefaultEphemeralOpenCodeHttpBridge(
            runtimeDirectory = runtimeDirectory,
            installedRuntimeProvider = installedRuntimeProvider,
        ),
    private val beforeLaunch: suspend () -> Unit = {},
    /** Where this runtime's runs are logged for sharing from Diagnostics (#1051); none in tests. */
    private val sessionLog: RuntimeSessionLog? = null,
    /** The app, device and Android versions written at the top of each run's log. */
    private val runLogDetails: () -> List<String> = { emptyList() },
) {
    interface AcpProcessHandle {
        val stdin: OutputStream
        val stdout: InputStream
        val pid: Long?
        val isAlive: Boolean

        /** The exit status once the child has ended; 128 plus the signal when a signal killed it. */
        val exitCode: Int? get() = null

        fun destroy()
    }

    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val eventFlow = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 256)

    /** Every event goes out through here, so the run log sees the same retries and errors as the chat. */
    private val events =
        object {
            fun tryEmit(event: OpenCodeEvent): Boolean {
                logEvent(event)
                return eventFlow.tryEmit(event)
            }
        }

    /** The last retry attempt logged per session, so a repeated announcement is logged once. */
    private val loggedRetryAttempts = ConcurrentHashMap<String, Int>()
    private val processLock = Mutex()

    /**
     * One fallback delete at a time: each starts its own `opencode serve` inside PRoot, and the phone
     * cannot carry several. Two drawer batches confirmed back to back, or a batch beside a single
     * delete, would otherwise start them in parallel (issue #811).
     */
    private val httpDeleteLock = Mutex()
    private val processStateLock = Any()
    private val translator = AcpEventTranslator(idGenerator = idGenerator)
    private val usageLedger = TurnUsageLedger(File(runtimeDirectory, "opencode-usage"))
    private val messageStore =
        ClaudeMessageStore(File(runtimeDirectory, "opencode-acp-messages.json"), json).also { scope.launch { it.preload() } }
    private val archivedSessionStore = ArchivedSessionIdsStore(File(runtimeDirectory, "opencode-archived-sessions.json"))
    private val sessionTitleStore = SessionTitlesStore(File(runtimeDirectory, "opencode-session-titles.json"))

    private val sessionDirectories = ConcurrentHashMap<String, String>()
    private val sessionTitles = ConcurrentHashMap<String, String>()
    private val sessionModels = ConcurrentHashMap<String, OpenCodeModelReference>()
    private val attachedSessions = ConcurrentHashMap.newKeySet<String>()
    private val activeTurns = ConcurrentHashMap<String, ActiveTurn>()

    /** Held from writing a session's `session/prompt` until the agent answers it; see [promptWhenAgentIsFree]. */
    private val promptLocks = ConcurrentHashMap<String, Mutex>()
    private val replayCollectors = ConcurrentHashMap<String, ReplayCollector>()
    private val historyReplays = ConcurrentHashMap<String, Deferred<List<OpenCodeMessage>>>()
    private val promptsAwaitingHistory = ConcurrentHashMap<String, MutableSet<CompletableDeferred<Unit>>>()
    private val liveAssistantMessages = ConcurrentHashMap<String, LiveAssistantMessage>()
    private val todosBySession = ConcurrentHashMap<String, List<OpenCodeTodo>>()

    /** The last `usage_update` per session: what the server itself counts in its context (#819). */
    private val contextUsageBySession = ConcurrentHashMap<String, ContextWindowUsage>()

    @Volatile private var latestConfigOptions: List<AcpConfigOption> = emptyList()

    /**
     * The last model catalog the CLI returned. A new chat has no ACP session yet, so there are no
     * `configOptions` to fall back on; keeping the last good listing lets the picker still show
     * models when a later CLI call fails or times out.
     */
    @Volatile private var lastCliModels: Map<String, Map<String, OpenCodeModel>> = emptyMap()

    /**
     * The last provider catalog an OpenCode 2.x server returned over HTTP. 2.x has no
     * `models --verbose`, and its catalog also lists the providers that are not connected yet,
     * which the settings screen offers to connect.
     */
    @Volatile private var lastHttpCatalog: ProviderCatalog? = null

    /** 1.x: every provider the server can connect, fetched once; see [v1ProviderDirectory]. */
    @Volatile private var v1ProviderDirectory: ProviderCatalog? = null

    @Volatile private var v1ProviderDirectoryFailedAtMillis: Long? = null

    /** Overlapping refreshes share one fetch: each would start a server of its own. */
    private val v1ProviderDirectoryLock = Mutex()

    @Volatile private var latestCommands: List<AcpAvailableCommand> = emptyList()

    @Volatile private var activeProcess: ActiveAcpProcess? = null

    @Volatile private var lastVersion: String? = null

    @Volatile private var startedAtMillis: Long? = null

    @Volatile private var restartCount: Int = 0

    @Volatile private var lastExitCode: Int? = null

    @Volatile private var lastExitAtMillis: Long? = null

    private val mutableNeedsForeground = MutableStateFlow(false)
    val needsForeground: StateFlow<Boolean> = mutableNeedsForeground.asStateFlow()

    private data class ActiveAcpProcess(
        val handle: AcpProcessHandle,
        val client: AcpStdioClient,
        val readerJob: Job,
    ) {
        /** Set only after [AcpStdioClient.initialize] succeeds; readers must wait until then. */
        @Volatile var initialized: Boolean = false

        /** This process's run in [sessionLog], so its exit is written to its own run. */
        @Volatile var logRun: Int? = null

        /**
         * Whether this ACP server supports `session/delete` (`true`/`false` when advertised in
         * `sessionCapabilities`, `null` when omitted and discovered on first call).
         */
        @Volatile var supportsSessionDelete: Boolean? = null
    }

    private data class ActiveTurn(
        val turnId: String,
        val job: Job,
        val liveMessage: LiveAssistantMessage,
        /** [PROMPT_WAITING] until its `session/prompt` is written, then [PROMPT_SENT]; [PROMPT_STOPPED] if stopped first. */
        val promptState: AtomicInteger = AtomicInteger(PROMPT_WAITING),
    )

    fun events(): Flow<OpenCodeEvent> = eventFlow

    fun announceConnected() {
        events.tryEmit(OpenCodeEvent.ServerConnected)
    }

    fun isProcessRunning(): Boolean = activeProcess?.handle?.isAlive == true

    fun metrics(): LocalRuntimeProcessMetrics? {
        val current = activeProcess?.handle?.takeIf { it.isAlive }
        val pid = current?.pid
        val rssBytes =
            pid?.let { rootPid ->
                totalResidentSetBytes(
                    rootPid = rootPid,
                    statusReader = { processId ->
                        runCatching { File("/proc/$processId/status").readText() }.getOrNull()
                    },
                    childrenReader = ::readDirectChildPids,
                )
            }
        val uptime =
            if (current != null) (nowMillis() - (startedAtMillis ?: nowMillis())).coerceAtLeast(0L) else 0L
        val (exitCode, exitAt) = synchronized(processStateLock) { lastExitCode to lastExitAtMillis }
        if (current == null && exitCode == null) return null
        return LocalRuntimeProcessMetrics(
            pid = pid,
            rssBytes = rssBytes,
            uptimeMillis = uptime,
            restartCount = restartCount,
            lastExitCode = exitCode,
            lastExitAtMillis = exitAt,
        )
    }

    suspend fun health(): OpenCodeHealth =
        withContext(Dispatchers.IO) {
            val installed = installedRuntimeProvider()
            val version =
                installed?.metadata?.version?.takeIf(String::isNotBlank)
                    ?: lastVersion
                    ?: return@withContext OpenCodeHealth(healthy = false, version = "")
            val hasBinary = installed?.openCode?.isFile == true
            if (!hasBinary) return@withContext OpenCodeHealth(healthy = false, version = "")
            OpenCodeHealth(healthy = true, version = version)
        }

    suspend fun stop() {
        processLock.withLock {
            stopLocked()
        }
    }

    private suspend fun stopLocked() {
        val current =
            synchronized(processStateLock) {
                val existing = activeProcess ?: return
                activeProcess = null
                existing
            }
        attachedSessions.clear()
        sessionLog?.append("runtime stopped", current.logRun)
        val runningTurns = activeTurns.entries.toList()
        runningTurns.forEach { (sessionId, turn) ->
            if (activeTurns.remove(sessionId, turn)) {
                // Saved before the cancel, so the turn's own cancellation cannot save it first without the mark.
                settleInterruptedTurn(sessionId, turn.liveMessage, clearTranslator = true, runtimeStopped = true)
                turn.job.cancel()
                events.tryEmit(runtimeRestarted(sessionId))
            }
        }
        refreshForegroundNeed()
        runCatching { current.client.close() }
        runCatching { current.readerJob.cancel() }
        runCatching { current.handle.destroy() }
        runCatching { ephemeralHttp.resetAuthSession() }
        startedAtMillis = null
    }

    private suspend fun stopIfIdle() {
        processLock.withLock {
            if (activeTurns.isEmpty()) {
                stopLocked()
            }
        }
    }

    private suspend fun ensureClient(): AcpStdioClient {
        activeProcess?.takeIf { it.isUsable() }?.let { return it.client }
        // Recovery must run outside processLock: manager operations hold operationMutex and then
        // stop the ACP process (taking processLock), so calling the manager from inside processLock
        // would invert that order and deadlock.
        runBeforeLaunch()
        return processLock.withLock {
            activeProcess?.takeIf { it.isUsable() }?.let { return@withLock it.client }
            stopLocked()
            val installed =
                installedRuntimeProvider()
                    ?: error("Android local OpenCode runtime is not installed")
            require(installed.openCode?.isFile == true) { "Local OpenCode binary is missing" }
            applyOpenCodeSystemPrompt(installed.rootfs, systemPrompt())
            val handle = processStarter(installed)
            val logRun = sessionLog?.startRun(runLogDetails() + listOfNotNull(handle.pid?.let { "pid $it" }))
            loggedRetryAttempts.clear()
            val activeRef = AtomicReference<ActiveAcpProcess?>(null)
            val client =
                AcpStdioClient(
                    output = handle.stdin,
                    codec = AcpProtocolCodec(json),
                    json = json,
                    onSessionUpdate = ::handleSessionUpdate,
                    onPermissionRequest = ::handlePermissionRequest,
                    onElicitationRequest = ::handleElicitationRequest,
                    onReaderFailure = { error -> activeRef.get()?.let { handleProcessEnded(it, error) } },
                )
            val readerJob = client.startReader(scope, handle.stdout)
            val created = ActiveAcpProcess(handle, client, readerJob).also { it.logRun = logRun }
            activeRef.set(created)
            synchronized(processStateLock) {
                activeProcess = created
            }
            startedAtMillis = nowMillis()
            readerJob.invokeOnCompletion { cause -> handleProcessEnded(created, cause) }
            try {
                val init = client.initialize(clientVersion = clientVersion, supportsElicitationForm = true)
                init.agentInfo?.version?.takeIf(String::isNotBlank)?.let { lastVersion = it }
                if (logRun != null) {
                    val version = init.agentInfo?.version?.takeIf(String::isNotBlank) ?: "version unknown"
                    sessionLog?.appendHeader(logRun, "OpenCode $version")
                }
                created.supportsSessionDelete = init.supportsSessionDelete
                events.tryEmit(OpenCodeEvent.ServerConnected)
                created.initialized = true
                client
            } finally {
                if (!created.initialized) {
                    stopLocked()
                }
            }
        }
    }

    private fun ActiveAcpProcess.isUsable(): Boolean = initialized && handle.isAlive && !client.isClosed

    private suspend fun runBeforeLaunch() {
        try {
            beforeLaunch()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            // Recovery is best-effort; a failed attempt must not block launching the ACP child.
        }
    }

    private fun logEvent(event: OpenCodeEvent) {
        val log = sessionLog ?: return
        when (event) {
            is OpenCodeEvent.SessionStatusChanged -> {
                val retry = event.retry
                if (retry != null) {
                    if (loggedRetryAttempts.put(event.sessionId, retry.attempt) == retry.attempt) return
                    log.append(
                        "session ${event.sessionId} retry, attempt ${retry.attempt}" +
                            (retry.message?.takeIf(String::isNotBlank)?.let { ": $it" } ?: ""),
                    )
                } else if (event.status == STATUS_IDLE || event.status == STATUS_BUSY) {
                    loggedRetryAttempts.remove(event.sessionId)
                }
            }
            is OpenCodeEvent.SessionError -> {
                event.sessionId?.let(loggedRetryAttempts::remove)
                log.append(
                    if (event.isAbort) {
                        "session ${event.sessionId} stopped by the user"
                    } else {
                        "session ${event.sessionId} error ${event.name ?: "unnamed"}" +
                            (event.message?.takeIf(String::isNotBlank)?.let { ": $it" } ?: "")
                    },
                )
            }
            is OpenCodeEvent.SessionIdle -> {
                loggedRetryAttempts.remove(event.sessionId)
                log.append("session ${event.sessionId} idle")
            }
            else -> Unit
        }
    }

    private fun handleProcessEnded(
        ended: ActiveAcpProcess,
        cause: Throwable? = null,
    ) {
        synchronized(processStateLock) {
            if (activeProcess !== ended) return
            attachedSessions.clear()
            restartCount++
            activeProcess = null
        }
        runCatching { if (cause != null) ended.client.close(cause) else ended.client.close() }
        runCatching { ended.handle.destroy() }
        // Kept for the runtime screen, so a kill by the system (137) can be told from an exit the child chose.
        val exitCode = runCatching { ended.handle.exitCode }.getOrNull()
        synchronized(processStateLock) {
            // Written together, so the screen never pairs one exit's code with another exit's time.
            lastExitCode = exitCode
            lastExitAtMillis = nowMillis()
        }
        sessionLog?.append(
            buildString {
                append("process ended, exit code ").append(exitCode?.toString() ?: "unknown")
                cause?.message?.takeIf(String::isNotBlank)?.let { append(": ").append(it) }
            },
            ended.logRun,
        )
        val inFlight = activeTurns.entries.toList()
        inFlight.forEach { (sessionId, turn) ->
            if (activeTurns.remove(sessionId, turn)) {
                // Saved before the cancel, so the turn's own cancellation cannot save it first without the mark.
                settleInterruptedTurn(sessionId, turn.liveMessage, clearTranslator = true, runtimeStopped = true)
                turn.job.cancel()
                events.tryEmit(runtimeRestarted(sessionId))
            }
        }
        refreshForegroundNeed()
    }

    private fun expirePendingRequests(sessionId: String) {
        translator.clearPendingForSession(sessionId).forEach { events.tryEmit(it) }
    }

    /**
     * Saves the streaming reply at most every [LIVE_REPLY_CHECKPOINT_MS]. A process kill skips every
     * path that closes a turn, and without this the reply and its tool cards would vanish (#992). A
     * change inside the window is saved when the window ends, so a tool that then runs quietly is kept.
     */
    private fun checkpointLiveReply(live: LiveAssistantMessage) {
        val wait = live.claimCheckpoint(nowMillis()) ?: return
        scope.launch {
            if (wait > 0) delay(wait)
            live.checkpointTaken(nowMillis())
            if (liveAssistantMessages[live.sessionId] !== live) return@launch
            messageStore.upsertUnlessFinished(live.sessionId, live.toOpenCodeMessage(completedAt = null))
            messageStore.flush()
        }
    }

    /** Closes replies a killed process left mid-turn as interrupted, keeping what they showed (#992). */
    private fun settleLeftBehindReplies(sessionId: String) {
        val live = liveAssistantMessages[sessionId]
        if (activeTurns.containsKey(sessionId)) return
        // A killed turn's reply is always the chat's last message; nothing earlier is taken for one.
        val leftBehind =
            messageStore.list(sessionId).lastOrNull()?.takeIf { it.isLeftBehindReply() && it.info.id != live?.messageId } ?: return
        messageStore.upsert(sessionId, leftBehind.settledAsInterrupted(nowMillis()))
        messageStore.settleRunningTools(sessionId, INTERRUPTED_TURN_MESSAGE)
        messageStore.flush()
    }

    private fun settleInterruptedTurn(
        sessionId: String,
        liveMessage: LiveAssistantMessage,
        clearTranslator: Boolean,
        runtimeStopped: Boolean = false,
    ) {
        if (liveAssistantMessages.remove(sessionId, liveMessage)) {
            val now = nowMillis()
            val closed = liveMessage.toOpenCodeMessage(completedAt = now)
            // A reply the runtime's end cut off reads as interrupted, with Continue, not as finished (#1016).
            messageStore.upsert(sessionId, if (runtimeStopped) closed.settledAsInterrupted(now, RUNTIME_STOPPED_TURN_MESSAGE) else closed)
            messageStore.flush()
        }
        if (clearTranslator) {
            messageStore.settleRunningTools(sessionId, RUNTIME_STOPPED_TOOL_MESSAGE)
            expirePendingRequests(sessionId)
        }
    }

    private suspend fun fetchAllSessions(
        client: AcpStdioClient,
        directory: String?,
    ): List<AcpSessionInfo> {
        val all = mutableListOf<AcpSessionInfo>()
        var cursor: String? = null
        var pages = 0
        do {
            val page = client.listSessions(cwd = directory, cursor = cursor)
            all += page.sessions
            cursor = page.nextCursor?.takeIf(String::isNotBlank)
            pages++
        } while (cursor != null && pages < MAX_SESSION_PAGES)
        return all
    }

    suspend fun listSessions(directory: String? = null): List<OpenCodeSession> =
        withContext(Dispatchers.IO) {
            val client = ensureClient()
            val archived = archivedSessionStore.all()
            val customTitles = sessionTitleStore.all()
            // One clock reading for the whole list: a chat with no time of its own then keeps the
            // place the agent listed it in, rather than each later one looking newer (#1003).
            val listedAt = nowMillis()
            fetchAllSessions(client, directory).mapIndexed { index, info ->
                val cwd = info.cwd?.takeIf(String::isNotBlank) ?: directory ?: WORKSPACE_ROOT
                sessionDirectories[info.sessionId] = cwd
                val resolvedTitle = customTitles[info.sessionId]?.takeIf(String::isNotBlank) ?: info.title.orEmpty()
                if (resolvedTitle.isNotBlank()) sessionTitles[info.sessionId] = resolvedTitle
                toOpenCodeSession(
                    info,
                    archivedAt = archived[info.sessionId],
                    customTitle = customTitles[info.sessionId],
                    unknownTimeFallback = listedAt - index,
                )
            }.filter { it.time.archived == null }
        }

    suspend fun listArchivedSessions(directory: String? = null): List<OpenCodeSession> =
        withContext(Dispatchers.IO) {
            val archived = archivedSessionStore.all()
            if (archived.isEmpty()) return@withContext emptyList()
            val customTitles = sessionTitleStore.all()
            val client = ensureClient()
            fetchAllSessions(client, directory)
                .filter { it.sessionId in archived }
                .map { info ->
                    toOpenCodeSession(
                        info,
                        archivedAt = archived[info.sessionId],
                        customTitle = customTitles[info.sessionId],
                    )
                }
        }

    suspend fun session(sessionId: String): OpenCodeSession =
        withContext(Dispatchers.IO) {
            val archived = archivedSessionStore.all()[sessionId]
            val customTitle = sessionTitleStore.get(sessionId)
            val client = ensureClient()
            val found = fetchAllSessions(client, directory = null).firstOrNull { it.sessionId == sessionId }
            if (found != null) {
                val cwd = found.cwd?.takeIf(String::isNotBlank) ?: WORKSPACE_ROOT
                sessionDirectories[found.sessionId] = cwd
                val resolvedTitle = customTitle?.takeIf(String::isNotBlank) ?: found.title.orEmpty()
                if (resolvedTitle.isNotBlank()) sessionTitles[found.sessionId] = resolvedTitle
                return@withContext toOpenCodeSession(found, archivedAt = archived, customTitle = customTitle)
            }
            val knownCwd = sessionDirectories[sessionId]
            if (knownCwd != null) {
                return@withContext OpenCodeSession(
                    id = sessionId,
                    directory = knownCwd,
                    title = customTitle ?: sessionTitles[sessionId].orEmpty(),
                    time = OpenCodeTime(created = nowMillis(), archived = archived),
                )
            }
            error("Session not found: $sessionId")
        }

    suspend fun createSession(
        title: String? = null,
        directory: String? = null,
    ): OpenCodeSession =
        withContext(Dispatchers.IO) {
            val client = ensureClient()
            val cwd = normalizeGuestCwd(directory)
            val result = client.newSession(cwd = cwd, mcpServers = emptyList())
            if (result.configOptions.isNotEmpty()) {
                latestConfigOptions = result.configOptions
                rememberSessionModel(result.sessionId, result.configOptions)
            }
            sessionDirectories[result.sessionId] = cwd
            val resolvedTitle = title?.takeIf(String::isNotBlank).orEmpty()
            if (resolvedTitle.isNotEmpty()) {
                sessionTitles[result.sessionId] = resolvedTitle
                sessionTitleStore.set(result.sessionId, resolvedTitle)
            }
            attachedSessions.add(result.sessionId)
            val now = nowMillis()
            OpenCodeSession(
                id = result.sessionId,
                directory = cwd,
                title = resolvedTitle,
                time = OpenCodeTime(created = now, updated = now),
            )
        }

    suspend fun forkSession(
        sessionId: String,
        messageId: String? = null,
    ): OpenCodeSession =
        withContext(Dispatchers.IO) {
            if (!messageId.isNullOrBlank()) {
                val forked =
                    ephemeralHttp.withClient { api ->
                        val remote = api.messages(sessionId)
                        val boundary = resolveRemoteBoundaryIndex(remote, messageStore.list(sessionId), messageId)
                        // Past the end, the whole history comes along. An id neither side knows is
                        // passed through so the server decides, as before.
                        val remoteId = if (boundary == null) messageId else remote.getOrNull(boundary)?.info?.id
                        api.forkSession(sessionId, remoteId)
                    }
                val resolvedDir = forked.directory?.takeIf(String::isNotBlank) ?: resolveSessionCwd(sessionId)
                sessionDirectories[forked.id] = resolvedDir
                return@withContext forked.copy(directory = resolvedDir)
            }
            val client = ensureClient()
            val cwd = resolveSessionCwd(sessionId)
            var resolvedCwd = cwd
            val result =
                try {
                    client.forkSession(sessionId = sessionId, cwd = cwd)
                } catch (error: AcpRpcException) {
                    val corrected = extractDirectoryFromRpcError(error)
                    if (corrected != null && corrected != cwd) {
                        sessionDirectories[sessionId] = corrected
                        resolvedCwd = corrected
                        client.forkSession(sessionId = sessionId, cwd = corrected)
                    } else {
                        throw error
                    }
                }
            if (result.configOptions.isNotEmpty()) {
                latestConfigOptions = result.configOptions
                rememberSessionModel(result.sessionId, result.configOptions)
            }
            sessionDirectories[result.sessionId] = resolvedCwd
            attachedSessions.add(result.sessionId)
            val now = nowMillis()
            OpenCodeSession(
                id = result.sessionId,
                directory = resolvedCwd,
                title = sessionTitles[sessionId].orEmpty(),
                time = OpenCodeTime(created = now, updated = now),
            )
        }

    suspend fun deleteMessage(
        sessionId: String,
        messageId: String,
    ): Boolean =
        withContext(Dispatchers.IO) {
            // The chat only ever deletes its tail, newest first, so each call truncates OpenCode's
            // copy from the start of the tapped message's part of the turn. OpenCode can split one
            // reply into several assistant messages, so mapping one local message to one remote
            // message would leave the rest of the reply behind (or delete the wrong one).
            val deleted =
                ephemeralHttp.withClient { api ->
                    val remote = api.messages(sessionId)
                    val local = messageStore.list(sessionId)
                    val boundary = resolveRemoteBoundaryIndex(remote, local, messageId) ?: return@withClient false
                    val start = remote.getOrNull(boundary) ?: return@withClient true
                    val targetIsUser = local.firstOrNull { it.info.id == messageId }?.info?.role == ROLE_USER
                    // A reply with no remote counterpart left: the later turn at the boundary is not its to delete.
                    if (!targetIsUser && start.info.role == ROLE_USER) return@withClient true
                    api.deleteMessagesFrom(sessionId, start.info.id)
                }
            if (deleted) {
                messageStore.removeMessage(sessionId, messageId)
                attachedSessions.remove(sessionId)
                todosBySession.remove(sessionId)
            }
            deleted
        }

    suspend fun sessionDiff(
        sessionId: String,
        directory: String?,
        messageId: String,
    ): List<OpenCodeFileChange> =
        withContext(Dispatchers.IO) {
            ephemeralHttp.withClient { api ->
                val remoteId = resolveOpenCodeMessageId(api, sessionId, messageId) ?: return@withClient emptyList()
                api.sessionDiff(sessionId, directory, remoteId)
            }
        }

    private suspend fun resolveOpenCodeMessageId(
        api: OpenCodeApi,
        sessionId: String,
        localMessageId: String,
    ): String? {
        val remoteMessages = api.messages(sessionId)
        if (remoteMessages.any { it.info.id == localMessageId }) {
            return localMessageId
        }
        val localMessages = messageStore.list(sessionId)
        val targetIndex = localMessages.indexOfFirst { it.info.id == localMessageId }
        if (targetIndex < 0) return null
        val target = localMessages[targetIndex]
        val targetRole = target.info.role
        val targetText = messageText(target)
        val targetRoleIndex = localMessages.take(targetIndex + 1).count { it.info.role == targetRole } - 1

        val matchedByText =
            if (targetText.isNotEmpty()) {
                val sameRoleAndTextIndices =
                    remoteMessages.indices.filter { idx ->
                        val remote = remoteMessages[idx]
                        remote.info.role == targetRole && messageText(remote) == targetText
                    }
                sameRoleAndTextIndices
                    .minByOrNull { remoteIdx ->
                        val remoteRoleIndex =
                            remoteMessages.take(remoteIdx + 1).count { it.info.role == targetRole } - 1
                        abs(remoteRoleIndex - targetRoleIndex)
                    }
                    ?.let { remoteMessages[it].info.id }
            } else {
                null
            }

        return matchedByText
            ?: remoteMessages.filter { it.info.role == targetRole }.getOrNull(targetRoleIndex)?.info?.id
            ?: remoteMessages.getOrNull(targetIndex)?.takeIf { it.info.role == targetRole }?.info?.id
    }

    suspend fun listMessages(sessionId: String): List<OpenCodeMessage> =
        withContext(Dispatchers.IO) {
            if (activeTurns.containsKey(sessionId)) {
                return@withContext messagesWithLiveAssistant(sessionId)
            }
            settleLeftBehindReplies(sessionId)
            val cached = messageStore.list(sessionId)
            if (cached.isNotEmpty() && sessionId in attachedSessions) {
                return@withContext withSessionModel(sessionId, cached)
            }
            // Replay persisted history from OpenCode via ACP `session/load`. This works for both
            // sessions created by ACP and pre-existing sessions created by `opencode serve`. The
            // replay runs on the runtime's own scope, so a caller that gives up early (the chat's
            // load timeout) no longer stops it halfway, where the rest of the replayed history would
            // stream into the chat as if it were a new turn (#862). A chat that already has saved
            // messages shows them when the replay is slow or fails, and the replay still saves the
            // fuller history for the next time the chat opens.
            val replay = historyReplay(sessionId)
            val replayed =
                try {
                    if (cached.isEmpty()) replay.await() else withTimeoutOrNull(CACHED_HISTORY_WAIT_MS) { replay.await() }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    // With nothing saved there is nothing else to show, so the chat shows the error.
                    if (cached.isEmpty()) throw error
                    null
                }
            when {
                activeTurns.containsKey(sessionId) -> messagesWithLiveAssistant(sessionId)
                replayed != null -> replayed
                else -> withSessionModel(sessionId, messageStore.list(sessionId))
            }
        }

    /** The one `session/load` replay of [sessionId], started or joined, so two never overlap. */
    private fun historyReplay(sessionId: String): Deferred<List<OpenCodeMessage>> {
        val replay =
            historyReplays.computeIfAbsent(sessionId) {
                scope.async(start = CoroutineStart.LAZY) { replayAndStoreHistory(sessionId) }
            }
        replay.invokeOnCompletion { historyReplays.remove(sessionId, replay) }
        replay.start()
        return replay
    }

    private suspend fun replayAndStoreHistory(sessionId: String): List<OpenCodeMessage> {
        // No timeout of its own: giving up here would not stop OpenCode's replay, and the rest of it
        // would then arrive as a live reply. A replay ends when OpenCode answers or its process ends.
        val replayed = loadSessionHistory(sessionId)
        val cached = messageStore.list(sessionId)
        if (replayed.isEmpty()) return withSessionModel(sessionId, cached)
        // A turn started while the replay ran owns the stored transcript now.
        if (activeTurns.containsKey(sessionId)) return messagesWithLiveAssistant(sessionId)
        val merged =
            mergePreservedModels(
                replayed = keepInterruptedReplies(mergePreservedAttachments(replayed, cached), cached),
                existing = cached,
                fallbackModel = sessionModels[sessionId],
            )
        // The replayed replies carry no counts: what the stored ones used goes to the ledger first.
        keepRecordedUsage(sessionId, cached)
        messageStore.remove(sessionId)
        merged.forEach { messageStore.upsert(sessionId, it) }
        messageStore.flush()
        return merged
    }

    /**
     * Waits for a running history replay of [sessionId] before a prompt goes out, because updates
     * that arrive while a replay runs are taken for history and the prompt's reply would vanish.
     * Stopping the chat meanwhile ([abortSession]) drops the prompt instead of sending it later.
     */
    private suspend fun awaitHistoryReplay(sessionId: String) {
        val replay = historyReplays[sessionId] ?: return
        val stop = CompletableDeferred<Unit>()
        val waiting = promptsAwaitingHistory.computeIfAbsent(sessionId) { ConcurrentHashMap.newKeySet() }
        waiting += stop
        val stopped =
            try {
                select {
                    // onJoin, not onAwait: a failed replay leaves the chat unattached, and the
                    // prompt then attaches it as usual.
                    replay.onJoin { false }
                    stop.onJoin { true }
                }
            } finally {
                waiting -= stop
            }
        if (stopped) throw CancellationException("The chat was stopped before this prompt was sent")
    }

    /** Stops every prompt of [sessionId] that is still waiting for its history; true when any was. */
    private fun stopPromptsAwaitingHistory(sessionId: String): Boolean {
        val waiting = promptsAwaitingHistory[sessionId]?.toList().orEmpty()
        waiting.forEach { it.complete(Unit) }
        return waiting.isNotEmpty()
    }

    /**
     * Returns persisted messages plus the in-flight assistant snapshot (when it already has parts)
     * so mid-turn transcript reads (stall diagnosis, chat reconnects, re-opening an active chat)
     * see streaming text and running tool calls instead of stopping at the user prompt.
     */
    private fun messagesWithLiveAssistant(sessionId: String): List<OpenCodeMessage> {
        val live =
            liveAssistantMessages[sessionId]
                ?.toOpenCodeMessage(completedAt = null)
                ?.takeIf { it.parts.isNotEmpty() }
        val stored = withSessionModel(sessionId, messageStore.list(sessionId))
        if (live == null) return stored
        val saved = stored.indexOfFirst { it.info.id == live.info.id }
        return when {
            saved < 0 -> stored + live
            // A save made while the reply streamed (#992) is older than the reply itself.
            stored[saved].isLeftBehindReply() -> stored.toMutableList().also { it[saved] = live }
            else -> stored
        }
    }

    /**
     * Usage scans read this without attaching sessions. Chats from before models were recorded get
     * the session's model once they are attached or opened; a model learned at that point is also
     * written back to the store.
     */
    fun storedMessages(sessionId: String): List<OpenCodeMessage> = withSessionModel(sessionId, messageStore.list(sessionId))

    /** What each finished turn of [sessionId] used, by reply message ID, including turns a compaction dropped. */
    internal fun recordedUsage(sessionId: String): Map<String, RecordedTurnUsage> = usageLedger.read(sessionId)

    private fun recordUsage(
        sessionId: String,
        reply: OpenCodeMessage,
        tokens: OpenCodeSessionTokens,
    ) {
        usageLedger.record(sessionId, mapOf(reply.info.id to recordedTurn(sessionId, reply, tokens)))
    }

    /** Keeps the counts of [stored] replies the ledger lacks, such as those from before it was kept, before they are replaced. */
    private fun keepRecordedUsage(
        sessionId: String,
        stored: List<OpenCodeMessage>,
    ) {
        val recorded = usageLedger.read(sessionId)
        val missing =
            stored
                .filter { it.info.role == ROLE_ASSISTANT && it.info.id !in recorded }
                .mapNotNull { reply ->
                    reply.info.tokens
                        ?.takeIf { it.input + it.output + it.reasoning + (it.cache?.read ?: 0L) + (it.cache?.write ?: 0L) > 0 }
                        ?.let { reply.info.id to recordedTurn(sessionId, reply, it) }
                }.toMap()
        if (missing.isNotEmpty()) usageLedger.record(sessionId, missing)
    }

    private fun recordedTurn(
        sessionId: String,
        reply: OpenCodeMessage,
        tokens: OpenCodeSessionTokens,
    ): RecordedTurnUsage {
        val model = (reply.info.effectiveModel ?: sessionModels[sessionId])?.takeIf { it.providerId.isNotBlank() }
        return RecordedTurnUsage(reply.info.time.created, model?.let { "${it.providerId}/${it.modelId}" }, tokens)
    }

    private fun rememberSessionModel(
        sessionId: String,
        options: List<AcpConfigOption>,
    ) {
        modelReferenceFrom(options)?.let { rememberSessionModel(sessionId, it) }
    }

    private fun rememberSessionModel(
        sessionId: String,
        model: OpenCodeModelReference,
    ) {
        if (model.providerId.isBlank() || model.modelId.isBlank()) return
        sessionModels[sessionId] = model
        messageStore.backfillAssistantModel(sessionId, model)
    }

    /** Names assistant messages that carry no model with the session's remembered model. */
    private fun withSessionModel(
        sessionId: String,
        messages: List<OpenCodeMessage>,
    ): List<OpenCodeMessage> {
        val model = sessionModels[sessionId] ?: return messages
        return messages.map { message ->
            val hasModel =
                message.info.effectiveModel?.let { it.providerId.isNotBlank() && it.modelId.isNotBlank() } == true
            if (message.info.role == ROLE_ASSISTANT && !hasModel) {
                message.copy(info = message.info.copy(model = model))
            } else {
                message
            }
        }
    }

    private suspend fun loadSessionHistory(sessionId: String): List<OpenCodeMessage> {
        val client = ensureClient()
        val cwd = resolveSessionCwd(sessionId)
        val collector = ReplayCollector(sessionId = sessionId, nowMillis = nowMillis)
        replayCollectors[sessionId] = collector
        return try {
            val result =
                try {
                    client.loadSession(sessionId = sessionId, cwd = cwd)
                } catch (error: AcpRpcException) {
                    val corrected = extractDirectoryFromRpcError(error)
                    if (corrected != null && corrected != cwd) {
                        sessionDirectories[sessionId] = corrected
                        collector.reset()
                        client.loadSession(sessionId = sessionId, cwd = corrected)
                    } else {
                        throw error
                    }
                }
            if (result.configOptions.isNotEmpty()) {
                latestConfigOptions = result.configOptions
                rememberSessionModel(sessionId, result.configOptions)
            }
            attachedSessions.add(sessionId)
            collector.buildMessages()
        } finally {
            replayCollectors.remove(sessionId, collector)
        }
    }

    private suspend fun ensureSessionAttached(sessionId: String) {
        if (sessionId in attachedSessions) return
        val client = ensureClient()
        val cwd = resolveSessionCwd(sessionId)
        val result =
            try {
                client.resumeSession(sessionId = sessionId, cwd = cwd)
            } catch (error: AcpRpcException) {
                val corrected = extractDirectoryFromRpcError(error)
                if (corrected != null && corrected != cwd) {
                    sessionDirectories[sessionId] = corrected
                    client.resumeSession(sessionId = sessionId, cwd = corrected)
                } else {
                    throw error
                }
            }
        if (result.configOptions.isNotEmpty()) {
            latestConfigOptions = result.configOptions
            rememberSessionModel(sessionId, result.configOptions)
        }
        attachedSessions.add(sessionId)
    }

    private suspend fun resolveSessionCwd(sessionId: String): String {
        sessionDirectories[sessionId]?.let { return it }
        val listed = runCatching { listSessions() }.getOrDefault(emptyList())
        return listed.firstOrNull { it.id == sessionId }?.directory
            ?.takeIf(String::isNotBlank)
            ?: WORKSPACE_ROOT
    }

    suspend fun sendMessage(
        sessionId: String,
        request: PromptRequest,
    ): Unit =
        withContext(Dispatchers.IO) {
            val client = ensureClient()
            awaitHistoryReplay(sessionId)
            ensureSessionAttached(sessionId)

            // Cancel any stale in-flight turn on the same session so it cannot finish or clobber
            // the new turn's live assistant message or emit a premature idle event.
            activeTurns.remove(sessionId)?.let { previous ->
                // The agent has to end its side too, or it keeps the prompt open and rejects the next one (#946).
                // A turn still waiting to send has nothing on the agent's side, and now never sends.
                if (previous.promptState.getAndSet(PROMPT_STOPPED) == PROMPT_SENT) runCatching { client.cancel(sessionId) }
                previous.job.cancel()
                settleInterruptedTurn(sessionId, previous.liveMessage, clearTranslator = true)
            }

            val model = applySessionConfigForPrompt(client, sessionId, request)
            recordUserPromptMessage(sessionId, request)

            val blocks = buildPromptBlocks(request)
            val turnId = idGenerator()
            val beginEvents = translator.beginTurn(sessionId)
            val assistantMsgId =
                beginEvents.filterIsInstance<OpenCodeEvent.MessageUpdated>().firstOrNull()?.info?.id ?: idGenerator()
            val liveMessage =
                LiveAssistantMessage(
                    messageId = assistantMsgId,
                    sessionId = sessionId,
                    createdAt = nowMillis(),
                    agent = request.agent?.takeIf(String::isNotBlank),
                    initialModel = model,
                )
            liveAssistantMessages[sessionId] = liveMessage
            beginEvents.forEach { events.tryEmit(it) }
            events.tryEmit(OpenCodeEvent.SessionStatusChanged(sessionId = sessionId, status = STATUS_BUSY))

            val promptState = AtomicInteger(PROMPT_WAITING)
            val job =
                scope.launch(start = CoroutineStart.LAZY) {
                    executePromptTurn(client, sessionId, blocks, turnId, liveMessage, promptState)
                }
            activeTurns[sessionId] = ActiveTurn(turnId = turnId, job = job, liveMessage = liveMessage, promptState = promptState)
            refreshForegroundNeed()
            job.start()
            Unit
        }

    private fun recordUserPromptMessage(
        sessionId: String,
        request: PromptRequest,
    ) {
        val userMessageId = idGenerator()
        val now = nowMillis()
        val userParts =
            buildList {
                if (request.text.isNotEmpty()) {
                    add(
                        OpenCodePart(
                            id = "$userMessageId:text",
                            sessionId = sessionId,
                            messageId = userMessageId,
                            type = KEY_TEXT,
                            text = request.text,
                        ),
                    )
                }
                request.attachments.forEachIndexed { index, attachment ->
                    add(
                        OpenCodePart(
                            id = "$userMessageId:file:$index",
                            sessionId = sessionId,
                            messageId = userMessageId,
                            type = PART_TYPE_FILE,
                            filename = attachment.filename,
                            mime = attachment.mime,
                            url = attachment.url.ifBlank { attachment.workspacePath },
                        ),
                    )
                }
            }
        val userInfo =
            OpenCodeMessageInfo(
                id = userMessageId,
                sessionId = sessionId,
                role = ROLE_USER,
                time = OpenCodeTime(created = now, completed = now),
                agent = request.agent,
            )
        messageStore.upsert(sessionId, OpenCodeMessage(info = userInfo, parts = userParts))
        messageStore.flush()
        events.tryEmit(OpenCodeEvent.MessageUpdated(userInfo))
        userParts.forEach { events.tryEmit(OpenCodeEvent.MessagePartUpdated(it)) }
    }

    @Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException")
    private suspend fun executePromptTurn(
        client: AcpStdioClient,
        sessionId: String,
        blocks: List<JsonObject>,
        turnId: String,
        liveMessage: LiveAssistantMessage,
        promptState: AtomicInteger,
    ) {
        try {
            val response = promptWhenAgentIsFree(client, sessionId, blocks, promptState)
            val finishedAt = nowMillis()
            val tokens = response.usage?.toSessionTokens()
            val ownsTurn = activeTurns[sessionId]?.turnId == turnId
            if (liveAssistantMessages.remove(sessionId, liveMessage)) {
                val finalized = liveMessage.toOpenCodeMessage(completedAt = finishedAt, tokens = tokens)
                messageStore.upsert(sessionId, finalized)
                messageStore.flush()
                if (tokens != null) recordUsage(sessionId, finalized, tokens)
                events.tryEmit(OpenCodeEvent.MessageUpdated(finalized.info))
            }
            if (ownsTurn) {
                if (response.stopReason == STOP_REASON_CANCELLED) {
                    expirePendingRequests(sessionId)
                    events.tryEmit(
                        OpenCodeEvent.SessionError(
                            sessionId = sessionId,
                            message = "Aborted",
                            name = "MessageAbortedError",
                        ),
                    )
                }
                translator.endTurn(sessionId).forEach { events.tryEmit(it) }
                events.tryEmit(OpenCodeEvent.SessionStatusChanged(sessionId = sessionId, status = STATUS_IDLE))
            }
        } catch (error: Exception) {
            if (error is CancellationException) {
                val ownsTurn = activeTurns[sessionId]?.turnId == turnId
                settleInterruptedTurn(sessionId, liveMessage, clearTranslator = ownsTurn)
                if (ownsTurn) {
                    events.tryEmit(OpenCodeEvent.SessionIdle(sessionId))
                    events.tryEmit(OpenCodeEvent.SessionStatusChanged(sessionId = sessionId, status = STATUS_IDLE))
                }
                throw error
            }
            // EOF fails pending requests before the reader's completion callback can claim the turn.
            if (client.isClosed) {
                val turn = activeTurns[sessionId]
                if (turn != null && turn.turnId == turnId && activeTurns.remove(sessionId, turn)) {
                    settleInterruptedTurn(sessionId, liveMessage, clearTranslator = true, runtimeStopped = true)
                    events.tryEmit(runtimeRestarted(sessionId))
                }
            } else {
                handlePromptTurnError(sessionId, turnId, liveMessage, error)
            }
        } finally {
            activeTurns[sessionId]
                ?.takeIf { it.turnId == turnId && it.job === coroutineContext[Job] }
                ?.let { activeTurns.remove(sessionId, it) }
            refreshForegroundNeed()
        }
    }

    /**
     * Sends [blocks] once the agent has answered the session's previous `session/prompt` (#946).
     *
     * The agent takes one prompt per session at a time and rejects a second with "Session already
     * has an active ACP prompt". A turn the app stops no longer waits for its answer, but the agent
     * may still be winding it down after `session/cancel`. So the request runs on [scope] and the
     * session's lock is released only when the agent has answered it, however the turn that sent it
     * ended. An agent that never answers holds a new prompt back for [PROMPT_SETTLE_TIMEOUT_MS] at most.
     */
    private suspend fun promptWhenAgentIsFree(
        client: AcpStdioClient,
        sessionId: String,
        blocks: List<JsonObject>,
        promptState: AtomicInteger,
    ): AcpPromptResult {
        val lock = promptLocks.getOrPut(sessionId) { Mutex() }
        // Polled rather than awaited under a timeout, which can return after taking the lock and leak it.
        val giveUpAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PROMPT_SETTLE_TIMEOUT_MS)
        var locked = lock.tryLock()
        while (!locked && System.nanoTime() < giveUpAt) {
            delay(PROMPT_LOCK_POLL_MS)
            locked = lock.tryLock()
        }
        // A stop that came while this waited wins: the agent must not start a prompt the user stopped.
        if (!promptState.compareAndSet(PROMPT_WAITING, PROMPT_SENT)) {
            if (locked) lock.unlock()
            throw CancellationException("The turn was stopped before its prompt was sent")
        }
        val call = scope.async { client.promptBlocks(sessionId = sessionId, blocks = blocks) }
        if (locked) call.invokeOnCompletion { lock.unlock() }
        return call.await()
    }

    private fun handlePromptTurnError(
        sessionId: String,
        turnId: String,
        liveMessage: LiveAssistantMessage,
        error: Throwable,
    ) {
        val errorName = extractErrorName(error)
        val message = error.message?.takeIf(String::isNotBlank) ?: error.javaClass.simpleName
        val ownsTurn = activeTurns[sessionId]?.turnId == turnId
        if (liveAssistantMessages.remove(sessionId, liveMessage)) {
            val failed =
                liveMessage.toOpenCodeMessage(
                    completedAt = nowMillis(),
                    error =
                        OpenCodeMessageError(
                            name = errorName,
                            data = mapOf("message" to JsonPrimitive(message)),
                        ),
                )
            messageStore.upsert(sessionId, failed)
            messageStore.flush()
            events.tryEmit(OpenCodeEvent.MessageUpdated(failed.info))
        }
        if (ownsTurn) {
            expirePendingRequests(sessionId)
            events.tryEmit(OpenCodeEvent.SessionError(sessionId = sessionId, message = message, name = errorName))
            events.tryEmit(OpenCodeEvent.SessionIdle(sessionId))
            events.tryEmit(OpenCodeEvent.SessionStatusChanged(sessionId = sessionId, status = STATUS_IDLE))
        }
    }

    private suspend fun applySessionConfigForPrompt(
        client: AcpStdioClient,
        sessionId: String,
        request: PromptRequest,
    ): OpenCodeModelReference? {
        var selected = sessionModels[sessionId]
        val providerId = request.providerId?.takeIf(String::isNotBlank)
        val modelId = request.modelId?.takeIf(String::isNotBlank)
        if (providerId != null && modelId != null) {
            val baseModel = "$providerId/$modelId"
            // A missing/renamed model must fail the turn instead of silently prompting with the
            // session's previous model while the picker keeps showing the requested one.
            val result = client.setConfigOption(sessionId, KEY_MODEL, baseModel)
            if (result.configOptions.isNotEmpty()) {
                latestConfigOptions = result.configOptions
            }
            selected =
                modelReferenceFrom(result.configOptions)
                    ?: OpenCodeModelReference(providerId = providerId, modelId = modelId)
            rememberSessionModel(sessionId, selected)
        }
        val variant = request.variant?.takeIf(String::isNotBlank)
        if (variant != null) {
            runCatching { client.setConfigOption(sessionId, "effort", variant) }
        }
        sessionLog?.append(
            "session $sessionId prompt, model " +
                (selected?.let { "${it.providerId}/${it.modelId}" } ?: "default") +
                (variant?.let { " ($it)" } ?: ""),
        )
        val agent = request.agent?.takeIf(String::isNotBlank)
        if (agent != null) {
            runCatching { client.setMode(sessionId, agent) }
        }
        return selected
    }

    suspend fun abortSession(sessionId: String): Boolean =
        withContext(Dispatchers.IO) {
            val stoppedWaiting = stopPromptsAwaitingHistory(sessionId)
            val client = activeProcess?.client ?: return@withContext stoppedWaiting
            val active = activeTurns[sessionId]
            val sent = runCatching { client.cancel(sessionId) }.isSuccess
            if (active != null) {
                // A turn still waiting to send has nothing to settle on the agent's side.
                val neverSent = active.promptState.compareAndSet(PROMPT_WAITING, PROMPT_STOPPED)
                val settled = !neverSent && withTimeoutOrNull(ABORT_SETTLE_TIMEOUT_MS) { active.job.join() } != null
                if (!settled && active.job.isActive) {
                    active.job.cancel()
                    active.job.join()
                }
            }
            sent || active != null || stoppedWaiting
        }

    suspend fun renameSession(
        sessionId: String,
        title: String,
    ): OpenCodeSession =
        withContext(Dispatchers.IO) {
            sessionTitles[sessionId] = title
            sessionTitleStore.set(sessionId, title)
            val current = session(sessionId)
            val updated = current.copy(title = title)
            events.tryEmit(OpenCodeEvent.SessionUpdated(updated))
            updated
        }

    private enum class RemoteDeleteResult {
        DELETED,
        NOT_FOUND,
        FAILED,
    }

    suspend fun deleteSession(sessionId: String): Boolean =
        withContext(Dispatchers.IO) {
            val client = ensureClient()
            val directory = sessionDirectories[sessionId]
            val process = activeProcess?.takeIf { it.client === client }
            val result =
                if (process?.supportsSessionDelete == false) {
                    deleteSessionViaHttp(sessionId, directory)
                } else {
                    try {
                        client.deleteSession(sessionId)
                        RemoteDeleteResult.DELETED
                    } catch (rpc: AcpRpcException) {
                        when {
                            rpc.isMethodNotFound -> {
                                process?.supportsSessionDelete = false
                                deleteSessionViaHttp(sessionId, directory)
                            }
                            rpc.isSessionNotFound() -> RemoteDeleteResult.NOT_FOUND
                            else -> throw rpc
                        }
                    }
                }
            when (result) {
                RemoteDeleteResult.DELETED -> {
                    clearLocalSessionState(sessionId)
                    true
                }
                RemoteDeleteResult.NOT_FOUND -> clearLocalSessionState(sessionId)
                RemoteDeleteResult.FAILED -> false
            }
        }

    private suspend fun deleteSessionViaHttp(
        sessionId: String,
        directory: String?,
    ): RemoteDeleteResult =
        httpDeleteLock.withLock {
            try {
                if (ephemeralHttp.withClient { api -> api.deleteSession(sessionId, directory) }) {
                    RemoteDeleteResult.DELETED
                } else {
                    RemoteDeleteResult.FAILED
                }
            } catch (error: OpenCodeApiException) {
                if (error.statusCode == HTTP_NOT_FOUND) RemoteDeleteResult.NOT_FOUND else throw error
            }
        }

    private fun clearLocalSessionState(sessionId: String): Boolean {
        val removedAttached = attachedSessions.remove(sessionId)
        val removedDirectory = sessionDirectories.remove(sessionId) != null
        val removedTitle = sessionTitles.remove(sessionId) != null
        val removedModel = sessionModels.remove(sessionId) != null
        val removedStoredTitle = sessionTitleStore.remove(sessionId)
        val removedArchived = archivedSessionStore.unarchive(sessionId)
        val hadStoredMessages = messageStore.list(sessionId).isNotEmpty()
        messageStore.remove(sessionId)
        usageLedger.remove(sessionId)
        val removedTodos = todosBySession.remove(sessionId) != null
        contextUsageBySession.remove(sessionId)
        historyReplays.remove(sessionId)?.cancel()
        return removedAttached ||
            removedDirectory ||
            removedTitle ||
            removedModel ||
            removedStoredTitle ||
            removedArchived ||
            hadStoredMessages ||
            removedTodos
    }

    private fun AcpRpcException.isSessionNotFound(): Boolean = !isMethodNotFound && message.contains("not found", ignoreCase = true)

    suspend fun archiveSession(sessionId: String): OpenCodeSession =
        withContext(Dispatchers.IO) {
            val existing = session(sessionId)
            val now = nowMillis()
            archivedSessionStore.archive(sessionId, now)
            existing.copy(time = existing.time.copy(archived = now))
        }

    suspend fun unarchiveSession(sessionId: String): OpenCodeSession =
        withContext(Dispatchers.IO) {
            val existing = session(sessionId)
            archivedSessionStore.unarchive(sessionId)
            existing.copy(time = existing.time.copy(archived = null))
        }

    suspend fun respondToPermission(
        sessionId: String,
        permissionId: String,
        response: PermissionResponse,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val client = activeProcess?.client ?: return@withContext false
            val (rpcId, optionId) = translator.takePermissionResponse(permissionId, response) ?: return@withContext false
            client.respondPermission(rpcId, optionId)
            events.tryEmit(OpenCodeEvent.PermissionReplied(sessionId = sessionId, requestId = permissionId))
            true
        }

    suspend fun answerQuestion(
        requestId: String,
        answers: List<List<String>>,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val client = activeProcess?.client ?: return@withContext false
            val (rpcId, content) = translator.takeElicitationAnswer(requestId, answers) ?: return@withContext false
            client.respondElicitation(rpcId, action = "accept", content = content)
            true
        }

    suspend fun rejectQuestion(requestId: String): Boolean =
        withContext(Dispatchers.IO) {
            val client = activeProcess?.client ?: return@withContext false
            val rpcId = translator.takeElicitationRejection(requestId) ?: return@withContext false
            client.respondElicitation(rpcId, action = "decline")
            true
        }

    fun pendingQuestions(sessionId: String? = null): List<QuestionRequest> = translator.pendingQuestions(sessionId)

    suspend fun executeCommand(
        sessionId: String,
        command: String,
        arguments: String,
    ) {
        val text =
            buildString {
                append('/')
                append(command.trim().removePrefix("/"))
                if (arguments.isNotBlank()) {
                    append(' ')
                    append(arguments.trim())
                }
            }
        sendMessage(sessionId, PromptRequest(text = text))
    }

    /**
     * Compacts [sessionId] and returns once the compaction turn has ended. A prompt sent right
     * after cancels the turn in flight, so returning as soon as `/compact` was sent let the
     * pre-prompt compaction cancel itself (issue #819).
     */
    suspend fun summarizeSession(sessionId: String): Boolean {
        executeCommand(sessionId, "compact", "")
        activeTurns[sessionId]?.job?.join()
        return true
    }

    fun contextWindowUsage(sessionId: String): ContextWindowUsage? = contextUsageBySession[sessionId]

    fun commands(): List<OpenCodeCommand> =
        latestCommands.map { cmd ->
            OpenCodeCommand(name = cmd.name, description = cmd.description)
        }

    suspend fun skills(): List<OpenCodeSkill> =
        withContext(Dispatchers.IO) {
            val roots =
                buildList {
                    installedRuntimeProvider()?.rootfs?.let { rootfs ->
                        add(File(rootfs, "root/.config/opencode"))
                        add(File(rootfs, "root/.agents"))
                        add(File(rootfs, "root/.claude"))
                    }
                    val workspaceHost = File(runtimeDirectory, "workspace")
                    add(File(workspaceHost, ".opencode"))
                    add(File(workspaceHost, ".agents"))
                    add(File(workspaceHost, ".claude"))
                }
            ClaudeCommandCatalog.skills(roots)
        }

    fun todos(sessionId: String): List<OpenCodeTodo> {
        todosBySession[sessionId]?.let { return it }
        val fromStore = extractTodosFromMessages(messageStore.list(sessionId))
        if (fromStore.isNotEmpty()) {
            todosBySession[sessionId] = fromStore
        }
        return fromStore
    }

    /**
     * Prefer official CLI `opencode models --verbose` for rich model metadata (context limits,
     * names, providers). Falls back to the last good CLI listing; the caller then falls back to ACP
     * configOptions. A brand-new chat has no ACP session yet, so the CLI is the only source there.
     */
    private fun cliModels(): Map<String, Map<String, OpenCodeModel>> {
        val cliResult =
            runCatching { commandRunner("/usr/local/bin/opencode models --verbose", MODELS_CLI_TIMEOUT_SECONDS, null) }
                .getOrNull()
        val parsedCli =
            if (cliResult != null && cliResult.exitCode == 0) {
                parseModelsVerboseOutput(cliResult.output)
            } else {
                emptyMap()
            }
        return if (parsedCli.isNotEmpty()) {
            lastCliModels = parsedCli
            parsedCli
        } else {
            lastCliModels
        }
    }

    /**
     * OpenCode 2.x answers `/api/info` before its provider and model catalogues are ready. On a
     * cold start `/api/provider` and `/api/model` can both be empty for a moment; adopting that
     * first response left the model picker empty until something else refreshed the catalogue.
     * A request that fails while the server is still coming up counts as "not ready" too, so a
     * cold start keeps retrying on the same ephemeral server instead of settling on nothing.
     * Returns the last response seen, ready or not, when the deadline passes.
     */
    private suspend fun providerCatalogWhenReady(api: OpenCodeApi): ProviderCatalog? {
        val deadline = nowMillis() + providerCatalogReadyTimeoutMillis
        var latest: ProviderCatalog? = null
        while (true) {
            try {
                latest = api.providers()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Not up yet; the same retry budget covers a transient failure.
            }
            if (latest?.hasConnectedModels() == true || nowMillis() >= deadline) return latest
            delay(PROVIDER_CATALOG_POLL_INTERVAL_MS)
        }
    }

    /**
     * OpenCode 2.x's own catalog over HTTP, or the last good one while the server is starting or
     * after a failed request. A partial response must not replace a catalogue that was usable.
     */
    private suspend fun httpProviderCatalog(): ProviderCatalog? {
        val fresh =
            try {
                ephemeralHttp.withClient { api -> providerCatalogWhenReady(api) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
        if (fresh == null || !fresh.hasConnectedModels()) return lastHttpCatalog ?: fresh
        lastHttpCatalog = fresh
        return fresh
    }

    /**
     * Drops the remembered catalogue after the user changes which providers are connected. The
     * fallback only bridges a server that is still starting; once the connected set has really
     * changed, the old catalogue is wrong. Without this, disconnecting the last provider left it
     * connected (and its models in the picker) until the app restarted, because every later
     * catalogue has no connected model and so would keep falling back to the stale one.
     */
    private fun forgetHttpCatalog() {
        lastHttpCatalog = null
    }

    /**
     * Every provider a 1.x server can connect, connected or not (#867). `models --verbose` lists
     * only providers that already have a key, so without this a phone with none connected showed
     * OpenCode's own provider and nothing else to connect. The server's `/provider` lists them all.
     * It changes only with the models.dev data, so it is fetched once, and a failed fetch is not
     * retried for a while, since each one starts a server of its own.
     */
    private suspend fun v1ProviderDirectory(): ProviderCatalog? {
        v1ProviderDirectory?.let { return it }
        return v1ProviderDirectoryLock.withLock { v1ProviderDirectory ?: fetchV1ProviderDirectory() }
    }

    private suspend fun fetchV1ProviderDirectory(): ProviderCatalog? {
        val failedAt = v1ProviderDirectoryFailedAtMillis
        if (failedAt != null && nowMillis() - failedAt < V1_PROVIDER_DIRECTORY_RETRY_MILLIS) return null
        val fetched =
            try {
                ephemeralHttp.withClient { api -> api.providers() }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
        if (fetched != null && fetched.all.isNotEmpty()) {
            v1ProviderDirectory = fetched
            v1ProviderDirectoryFailedAtMillis = null
        } else {
            v1ProviderDirectoryFailedAtMillis = nowMillis()
        }
        return fetched
    }

    /** 2.x's own catalog, or on 1.x the directory of every provider it can connect. */
    private suspend fun serverProviderCatalog(
        v2: Boolean,
        rootfs: File?,
    ): ProviderCatalog? = if (v2) httpProviderCatalog() else rootfs?.let { v1ProviderDirectory() }

    private fun connectedProviderIds(
        fromAuth: Collection<String>,
        fromServer: Collection<String>,
        hasOpenCode: Boolean,
        customDefs: List<CustomProviderDefinition>,
    ): List<String> =
        buildSet {
            addAll(fromAuth)
            addAll(fromServer)
            if (hasOpenCode) add("opencode")
            customDefs.forEach { def -> if (providerCredentials?.hasCredential(def.id) == true) add(def.id) }
        }.toList()

    suspend fun listProviders(): ProviderCatalog =
        withContext(Dispatchers.IO) {
            val rootfs = installedRuntimeProvider()?.rootfs
            val connectedFromAuth = readConnectedProviderIds(rootfs)
            val customDefs = customProviders?.definitions().orEmpty()
            val v2 = isOpenCodeV2()
            val httpCatalog = serverProviderCatalog(v2, rootfs)
            // 2.x has no `models --verbose`; its HTTP catalog carries the same metadata.
            val fromCli = if (v2) emptyMap() else cliModels()

            val fromAcp = parseModelsFromConfigOptions(latestConfigOptions)
            val mergedProviders = linkedMapOf<String, MutableMap<String, OpenCodeModel>>()
            val providerNames = linkedMapOf<String, String>()

            fromCli.forEach { (providerId, models) ->
                mergedProviders.getOrPut(providerId) { linkedMapOf() }.putAll(models)
            }
            httpCatalog?.all?.forEach { provider ->
                if (provider.name.isNotBlank()) providerNames.putIfAbsent(provider.id, provider.name)
                val bucket = mergedProviders.getOrPut(provider.id) { linkedMapOf() }
                provider.models.forEach { (modelId, model) -> bucket.putIfAbsent(modelId, model) }
            }
            fromAcp.forEach { (providerId, pair) ->
                val (displayName, models) = pair
                if (displayName.isNotBlank()) providerNames[providerId] = displayName
                val bucket = mergedProviders.getOrPut(providerId) { linkedMapOf() }
                models.forEach { (modelId, model) -> bucket.putIfAbsent(modelId, model) }
            }
            customDefs.forEach { def ->
                providerNames[def.id] = def.name
                val bucket = mergedProviders.getOrPut(def.id) { linkedMapOf() }
                def.models.forEach { modelId ->
                    bucket.putIfAbsent(modelId, OpenCodeModel(id = modelId, providerId = def.id, name = modelId))
                }
            }

            val allProviders =
                mergedProviders.entries.map { (providerId, models) ->
                    OpenCodeProvider(
                        id = providerId,
                        name = providerNames[providerId] ?: defaultProviderDisplayName(providerId),
                        models = models,
                    )
                }
            val connected =
                connectedProviderIds(
                    fromAuth = connectedFromAuth,
                    // The 1.x directory is kept across credential changes, so its own list of
                    // connected providers can be stale; auth.json answers that on 1.x.
                    fromServer = if (v2) httpCatalog?.connected.orEmpty() else emptyList(),
                    hasOpenCode = "opencode" in mergedProviders,
                    customDefs = customDefs,
                )

            val defaults =
                latestConfigOptions
                    .firstOrNull { it.id == KEY_MODEL }
                    ?.currentValue
                    ?.takeIf { '/' in it }
                    ?.let { value ->
                        val providerId = value.substringBefore('/')
                        val modelId = value.substringAfter('/')
                        mapOf(providerId to modelId)
                    }
                    ?: httpCatalog?.default.orEmpty()

            ProviderCatalog(all = allProviders, default = defaults, connected = connected)
        }

    /** Whether the installed OpenCode is 2.x, whose HTTP API, CLI and credential store differ from 1.x. */
    private fun isOpenCodeV2(): Boolean =
        installedRuntimeProvider()
            ?.metadata
            ?.version
            ?.trim()
            ?.removePrefix("v")
            ?.substringBefore('.')
            ?.toIntOrNull()
            ?.let { it >= 2 } == true

    suspend fun listAgents(): List<OpenCodeAgent> =
        withContext(Dispatchers.IO) {
            val fromAcp =
                latestConfigOptions
                    .firstOrNull { it.id == "mode" }
                    ?.options
                    ?.map { option -> OpenCodeAgent(name = option.value, description = option.name, mode = AGENT_MODE_PRIMARY) }
                    .orEmpty()
            if (fromAcp.isNotEmpty()) return@withContext fromAcp
            // OpenCode 2.x has no `agent list` command (it prints usage and fails), so ask its server.
            if (isOpenCodeV2()) {
                // A cancelled read must stop here, not fall through to the CLI below.
                val fromHttp =
                    runCatching { ephemeralHttp.withClient { it.agents() } }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrNull()
                        .orEmpty()
                if (fromHttp.isNotEmpty()) return@withContext fromHttp
            }

            val cliResult = runCatching { commandRunner("/usr/local/bin/opencode agent list", 20L, null) }.getOrNull()
            val fromCli =
                if (cliResult != null && cliResult.exitCode == 0) {
                    parseAgentListOutput(cliResult.output)
                } else {
                    emptyList()
                }
            fromCli.ifEmpty {
                listOf(
                    OpenCodeAgent(name = "build", mode = AGENT_MODE_PRIMARY, native = true),
                    OpenCodeAgent(name = "plan", mode = AGENT_MODE_PRIMARY, native = true),
                )
            }
        }

    /**
     * Queries the ephemeral `opencode serve` HTTP bridge for provider auth methods (including
     * browser OAuth flows) and falls back to API-key auth if the runtime is unavailable or fails.
     */
    suspend fun providerAuthMethods(): Map<String, List<ProviderAuthMethod>> =
        withContext(Dispatchers.IO) {
            val fromHttp =
                runCatching { ephemeralHttp.withClient { it.providerAuthMethods() } }
                    .getOrNull()
                    ?.takeIf { it.isNotEmpty() }
            if (fromHttp != null) return@withContext fromHttp
            val catalog = runCatching { listProviders() }.getOrDefault(ProviderCatalog())
            catalog.all.associate { provider ->
                provider.id to listOf(ProviderAuthMethod(type = "api", label = "API key"))
            }
        }

    suspend fun authorizeProvider(
        providerId: String,
        methodIndex: Int,
        inputs: Map<String, String> = emptyMap(),
    ): ProviderAuthAuthorization =
        withContext(Dispatchers.IO) {
            ephemeralHttp.beginAuthSession { it.authorizeProvider(providerId, methodIndex, inputs) }
        }

    suspend fun completeProviderOAuth(
        providerId: String,
        methodIndex: Int,
        code: String? = null,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val ok = ephemeralHttp.finishAuthSession { it.completeProviderOAuth(providerId, methodIndex, code) }
            if (ok) {
                forgetHttpCatalog()
                stopIfIdle()
            }
            ok
        }

    suspend fun setProviderApiKey(
        providerId: String,
        apiKey: String,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val rootfs = installedRuntimeProvider()?.rootfs ?: return@withContext false
            val custom = customProviders?.isCustom(providerId) == true
            // 2.x keeps credentials in its database and reads auth.json only once, when it first
            // migrates, so a key written there later never reaches it. A provider defined in
            // opencode.json has no integration there (the call answers 404); its key goes into
            // the provider's own options in opencode.json instead.
            if (isOpenCodeV2() && !custom && !ephemeralHttp.withClient { it.setProviderApiKey(providerId, apiKey) }) {
                return@withContext false
            }
            providerCredentials?.setCredential(providerId, apiKey)
            if (providerCredentials != null) {
                providerCredentials.syncToRuntime(rootfs)
            } else {
                writeAuthEntry(rootfs, providerId, apiKey)
            }
            if (custom) customProviders?.syncToRuntime(rootfs)
            forgetHttpCatalog()
            stopIfIdle()
            true
        }

    suspend fun removeProviderAuth(providerId: String): Boolean =
        withContext(Dispatchers.IO) {
            val rootfs = installedRuntimeProvider()?.rootfs ?: return@withContext false
            val custom = customProviders?.isCustom(providerId) == true
            if (isOpenCodeV2() && !custom && !ephemeralHttp.withClient { it.removeProviderAuth(providerId) }) {
                return@withContext false
            }
            providerCredentials?.clearCredential(providerId)
            removeAuthEntry(rootfs, providerId)
            if (custom) customProviders?.syncToRuntime(rootfs)
            forgetHttpCatalog()
            stopIfIdle()
            true
        }

    suspend fun config(): JsonElement =
        withContext(Dispatchers.IO) {
            val rootfs = installedRuntimeProvider()?.rootfs ?: return@withContext JsonObject(emptyMap())
            val file = File(rootfs, OPENCODE_CONFIG_PATH)
            if (!file.isFile) return@withContext JsonObject(emptyMap())
            val parsed = runCatching { json.parseToJsonElement(file.readText()) }.getOrDefault(JsonObject(emptyMap()))
            // Shown as-is on the config screen, so provider keys must not appear in it.
            (parsed as? JsonObject)?.let(::redactProviderApiKeys) ?: parsed
        }

    suspend fun updateConfig(patch: JsonObject): JsonElement =
        withContext(Dispatchers.IO) {
            val rootfs = installedRuntimeProvider()?.rootfs ?: error("Android local OpenCode runtime is not installed")
            val file = File(rootfs, OPENCODE_CONFIG_PATH)
            val existing =
                if (file.isFile) {
                    runCatching { json.parseToJsonElement(file.readText()).jsonObject }.getOrDefault(JsonObject(emptyMap()))
                } else {
                    JsonObject(emptyMap())
                }
            // A config edited from the redacted view carries the placeholder; keep the real key.
            val merged = mergeConfigPatch(existing, dropRedactedProviderApiKeys(patch))
            file.parentFile?.mkdirs()
            file.writeText(json.encodeToString(JsonObject.serializer(), merged) + "\n")
            stopIfIdle()
            redactProviderApiKeys(merged)
        }

    suspend fun configProviders(): List<ConfiguredProvider> =
        listProviders().all.map { provider ->
            ConfiguredProvider(id = provider.id, name = provider.name)
        }

    suspend fun mcpServers(): List<McpServer> =
        withContext(Dispatchers.IO) {
            val rootfs = installedRuntimeProvider()?.rootfs ?: return@withContext emptyList()
            val configServers = readMcpServersFromConfig(rootfs)
            val cliStatus =
                runCatching { commandRunner("/usr/local/bin/opencode mcp list", 20L, null) }
                    .getOrNull()
                    ?.takeIf { it.exitCode == 0 }
                    ?.let { parseMcpListStatus(it.output) }
                    .orEmpty()
            configServers.map { server ->
                val liveStatus = cliStatus[server.name]
                if (liveStatus != null) server.copy(status = liveStatus) else server
            }
        }

    suspend fun setMcpServerEnabled(
        name: String,
        enabled: Boolean,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val rootfs = installedRuntimeProvider()?.rootfs ?: return@withContext false
            val file = File(rootfs, OPENCODE_CONFIG_PATH)
            if (!file.isFile) return@withContext false
            val root = runCatching { json.parseToJsonElement(file.readText()).jsonObject }.getOrNull() ?: return@withContext false
            val mcp = (root[KEY_MCP] as? JsonObject)?.toMutableMap() ?: return@withContext false
            val entry = (mcp[name] as? JsonObject) ?: return@withContext false
            mcp[name] = JsonObject(entry + ("enabled" to JsonPrimitive(enabled)))
            val updated = JsonObject(root + (KEY_MCP to JsonObject(mcp)))
            file.writeText(json.encodeToString(JsonObject.serializer(), updated) + "\n")
            stopIfIdle()
            true
        }

    suspend fun mcpAuth(name: String): McpAuthStart =
        withContext(Dispatchers.IO) {
            ephemeralHttp.beginAuthSession { it.mcpAuth(name) }
        }

    suspend fun mcpAuthCallback(
        name: String,
        code: String,
    ): McpAuthStatus =
        withContext(Dispatchers.IO) {
            val status = ephemeralHttp.finishAuthSession { it.mcpAuthCallback(name, code) }
            stopIfIdle()
            status
        }

    suspend fun removeMcpAuth(name: String): McpAuthRemoval =
        withContext(Dispatchers.IO) {
            val removed = ephemeralHttp.withClient { it.removeMcpAuth(name) }
            stopIfIdle()
            removed
        }

    /**
     * Records what an update says about the session rather than the turn. Returns true when that
     * is all it carries, so nothing reaches the transcript.
     */
    private fun recordSessionMetadata(update: AcpSessionUpdate): Boolean {
        when (update) {
            is AcpSessionUpdate.ConfigOptionUpdate -> {
                if (update.configOptions.isNotEmpty()) {
                    latestConfigOptions = update.configOptions
                    rememberSessionModel(update.sessionId, update.configOptions)
                    modelReferenceFrom(update.configOptions)?.let { model ->
                        liveAssistantMessages[update.sessionId]?.setModel(model)
                    }
                }
            }
            is AcpSessionUpdate.AvailableCommandsUpdate -> latestCommands = update.commands
            is AcpSessionUpdate.UsageUpdate -> {
                // A replayed history ends on the latest figure too, so replay updates count as well.
                if (update.size > 0L) contextUsageBySession[update.sessionId] = ContextWindowUsage(update.used, update.size)
            }
            is AcpSessionUpdate.Plan -> {
                todosBySession[update.sessionId] =
                    update.entries.map { entry ->
                        OpenCodeTodo(content = entry.content, status = entry.status, priority = entry.priority)
                    }
            }
            is AcpSessionUpdate.ToolCall -> {
                recordTodosFromToolUpdate(update.sessionId, update.title, update.rawInput)
                return false
            }
            is AcpSessionUpdate.ToolCallUpdate -> {
                recordTodosFromToolUpdate(update.sessionId, update.title, update.rawInput)
                return false
            }
            else -> return false
        }
        return true
    }

    private fun handleSessionUpdate(update: AcpSessionUpdate) {
        if (recordSessionMetadata(update)) return

        // If `session/load` is currently replaying history for this session, route updates to the
        // replay collector instead of emitting live turn events.
        replayCollectors[update.sessionId]?.let { collector ->
            collector.accept(update)
            return
        }

        val translated = translator.translateUpdate(update)
        translated.forEach { event ->
            var outbound = event
            when (event) {
                is OpenCodeEvent.MessagePartUpdated -> {
                    liveAssistantMessages[update.sessionId]?.let { live ->
                        live.upsertPart(event.part)
                        checkpointLiveReply(live)
                    }
                }
                is OpenCodeEvent.SessionUpdated -> {
                    val customTitle = sessionTitleStore.get(event.session.id)?.takeIf(String::isNotBlank)
                    if (customTitle != null) {
                        outbound = event.copy(session = event.session.copy(title = customTitle))
                    } else if (event.session.title.isNotBlank()) {
                        sessionTitles[event.session.id] = event.session.title
                    }
                }
                else -> Unit
            }
            events.tryEmit(outbound)
        }
    }

    private fun recordTodosFromToolUpdate(
        sessionId: String,
        title: String?,
        rawInput: JsonElement?,
    ) {
        val isTodoTool = title?.equals(TOOL_TODOWRITE, ignoreCase = true) == true
        val parsed = extractTodosFromInput(rawInput, requireTodoKey = !isTodoTool)
        if (parsed != null) {
            todosBySession[sessionId] = parsed
        }
    }

    private fun extractTodosFromMessages(messages: List<OpenCodeMessage>): List<OpenCodeTodo> =
        messages
            .asSequence()
            .flatMap { it.parts.asSequence() }
            .filter { it.type == "tool" && it.tool.equals(TOOL_TODOWRITE, ignoreCase = true) }
            .mapNotNull { extractTodosFromInput(it.state?.get("input"), requireTodoKey = false) }
            .lastOrNull()
            .orEmpty()

    private fun extractTodosFromInput(
        input: JsonElement?,
        requireTodoKey: Boolean,
    ): List<OpenCodeTodo>? {
        val obj = input as? JsonObject ?: return null
        val todosArray = obj["todos"] as? JsonArray ?: return null
        if (requireTodoKey && todosArray.isEmpty()) return null
        return todosArray.mapNotNull { entry ->
            val item = entry as? JsonObject ?: return@mapNotNull null
            val content =
                (item["content"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
                    ?: return@mapNotNull null
            OpenCodeTodo(
                content = content,
                status = (item["status"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) ?: "pending",
                priority = (item["priority"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) ?: "medium",
            )
        }
    }

    private fun handlePermissionRequest(
        requestId: JsonPrimitive,
        params: JsonObject?,
    ) {
        // JSON-RPC ids are only unique within one process. Notifications outlive runtime switches.
        translator.translatePermissionRequest(requestId, params, UUID.randomUUID().toString())?.let { events.tryEmit(it) }
    }

    private fun handleElicitationRequest(
        requestId: JsonPrimitive,
        params: JsonObject?,
    ) {
        translator.translateElicitationRequest(requestId, params)?.let { events.tryEmit(it) }
    }

    private fun refreshForegroundNeed() {
        mutableNeedsForeground.value = activeTurns.isNotEmpty()
    }

    private fun toOpenCodeSession(
        info: AcpSessionInfo,
        archivedAt: Long?,
        customTitle: String? = null,
        unknownTimeFallback: Long = nowMillis(),
    ): OpenCodeSession {
        // Without a time from the agent, the chat keeps the place the agent listed it in (#1003).
        // Saved messages are no stand-in: replayed history is stored with the time it was read.
        val updatedMillis = parseSessionTimeMillis(info.updatedAt) ?: unknownTimeFallback
        val childMeta = info.meta?.get("opencode/child-session") as? JsonObject
        val parentId = (childMeta?.get("parentID") as? JsonPrimitive)?.contentOrNull
        return OpenCodeSession(
            id = info.sessionId,
            parentId = parentId,
            directory = info.cwd ?: WORKSPACE_ROOT,
            title = openCodeDisplayTitle(info.title, customTitle) { messageStore.list(info.sessionId) },
            time = OpenCodeTime(created = updatedMillis, updated = updatedMillis, archived = archivedAt),
        )
    }

    private fun readConnectedProviderIds(rootfs: File?): Set<String> {
        if (rootfs == null) return emptySet()
        val authFile = File(rootfs, OPENCODE_AUTH_PATH)
        if (!authFile.isFile) return emptySet()
        val obj = runCatching { json.parseToJsonElement(authFile.readText()).jsonObject }.getOrNull() ?: return emptySet()
        return obj.keys
    }

    private fun writeAuthEntry(
        rootfs: File,
        providerId: String,
        apiKey: String,
    ) {
        val authFile = File(rootfs, OPENCODE_AUTH_PATH)
        val existing =
            if (authFile.isFile) {
                runCatching { json.parseToJsonElement(authFile.readText()).jsonObject }.getOrDefault(JsonObject(emptyMap()))
            } else {
                JsonObject(emptyMap())
            }
        val updated =
            JsonObject(
                existing + (
                    providerId to
                        buildJsonObject {
                            put(KEY_TYPE, "api")
                            put("key", apiKey)
                        }
                ),
            )
        authFile.parentFile?.mkdirs()
        authFile.writeText(json.encodeToString(JsonObject.serializer(), updated))
    }

    private fun removeAuthEntry(
        rootfs: File,
        providerId: String,
    ) {
        val authFile = File(rootfs, OPENCODE_AUTH_PATH)
        if (!authFile.isFile) return
        val existing = runCatching { json.parseToJsonElement(authFile.readText()).jsonObject }.getOrNull() ?: return
        if (providerId !in existing) return
        val updated = JsonObject(existing - providerId)
        authFile.writeText(json.encodeToString(JsonObject.serializer(), updated))
    }

    private fun readMcpServersFromConfig(rootfs: File): List<McpServer> {
        val file = File(rootfs, OPENCODE_CONFIG_PATH)
        if (!file.isFile) return emptyList()
        val root = runCatching { json.parseToJsonElement(file.readText()).jsonObject }.getOrNull() ?: return emptyList()
        val mcp = root[KEY_MCP] as? JsonObject ?: return emptyList()
        return mcp.entries.sortedBy { it.key }.mapNotNull { (name, raw) ->
            val obj = raw as? JsonObject ?: return@mapNotNull null
            val enabled = (obj["enabled"] as? JsonPrimitive)?.contentOrNull != "false"
            val url = (obj["url"] as? JsonPrimitive)?.contentOrNull
            val command =
                (obj["command"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    ?.joinToString(" ")
                    ?.takeIf(String::isNotBlank)
            val type = (obj[KEY_TYPE] as? JsonPrimitive)?.contentOrNull ?: if (url != null) "remote" else "local"
            McpServer(
                name = name,
                status = if (enabled) "connected" else "disabled",
                type = type,
                command = command,
                url = url,
            )
        }
    }

    private class LiveAssistantMessage(
        val messageId: String,
        val sessionId: String,
        val createdAt: Long,
        val agent: String? = null,
        initialModel: OpenCodeModelReference? = null,
    ) {
        private val partsById = linkedMapOf<String, OpenCodePart>()

        @Volatile private var model: OpenCodeModelReference? = initialModel

        private var lastCheckpointAt = 0L
        private var checkpointPending = false

        /**
         * How long to wait before saving the reply, or null when a save is already on its way and
         * will pick up this change too. Saves come at most once per [LIVE_REPLY_CHECKPOINT_MS].
         */
        @Synchronized
        fun claimCheckpoint(now: Long): Long? {
            if (checkpointPending) return null
            checkpointPending = true
            return (lastCheckpointAt + LIVE_REPLY_CHECKPOINT_MS - now).coerceAtLeast(0L)
        }

        /** Called just before the save reads the reply, so changes from here on get a save of their own. */
        @Synchronized
        fun checkpointTaken(now: Long) {
            checkpointPending = false
            lastCheckpointAt = now
        }

        @Synchronized
        fun upsertPart(part: OpenCodePart) {
            val key = part.id ?: "${part.type}:${partsById.size}"
            partsById[key] = part
        }

        @Synchronized
        fun setModel(model: OpenCodeModelReference) {
            this.model = model
        }

        @Synchronized
        fun toOpenCodeMessage(
            completedAt: Long?,
            tokens: OpenCodeSessionTokens? = null,
            error: OpenCodeMessageError? = null,
        ): OpenCodeMessage =
            OpenCodeMessage(
                info =
                    OpenCodeMessageInfo(
                        id = messageId,
                        sessionId = sessionId,
                        role = ROLE_ASSISTANT,
                        time = OpenCodeTime(created = createdAt, completed = completedAt),
                        agent = agent,
                        model = this.model,
                        tokens = tokens,
                        error = error,
                        inFlight = completedAt == null && error == null,
                    ),
                parts = partsById.values.toList(),
            )
    }

    /** Accumulates `session/update` notifications emitted during `session/load` into ordered messages. */
    private class ReplayCollector(
        private val sessionId: String,
        private val nowMillis: () -> Long,
    ) {
        private val lock = Any()
        private val messages = mutableListOf<MutableReplayMessage>()

        fun reset() {
            synchronized(lock) { messages.clear() }
        }

        fun accept(update: AcpSessionUpdate) {
            synchronized(lock) {
                when (update) {
                    is AcpSessionUpdate.UserMessageChunk -> {
                        val msg = currentMessage(role = ROLE_USER)
                        msg.appendText(KEY_TEXT, update.text)
                    }
                    is AcpSessionUpdate.AgentMessageChunk -> {
                        val msg = currentMessage(role = ROLE_ASSISTANT)
                        msg.appendText(KEY_TEXT, update.text)
                    }
                    is AcpSessionUpdate.AgentThoughtChunk -> {
                        val msg = currentMessage(role = ROLE_ASSISTANT)
                        msg.appendText("reasoning", update.text)
                    }
                    is AcpSessionUpdate.ToolCall -> {
                        val msg = currentMessage(role = ROLE_ASSISTANT)
                        msg.upsertTool(update.toolCallId, update.title, update.status, update.rawInput, update.rawOutput, update.kind)
                    }
                    is AcpSessionUpdate.ToolCallUpdate -> {
                        val msg = currentMessage(role = ROLE_ASSISTANT)
                        msg.upsertTool(update.toolCallId, update.title, update.status, update.rawInput, update.rawOutput, update.kind)
                    }
                    else -> Unit
                }
            }
        }

        fun buildMessages(): List<OpenCodeMessage> =
            synchronized(lock) {
                val baseTime = nowMillis()
                messages.mapIndexed { idx, msg ->
                    val ts = baseTime - ((messages.size - idx) * 1000L)
                    OpenCodeMessage(
                        info =
                            OpenCodeMessageInfo(
                                id = msg.id,
                                sessionId = sessionId,
                                role = msg.role,
                                time = OpenCodeTime(created = ts, completed = ts),
                            ),
                        parts = msg.buildParts(),
                    )
                }
            }

        private fun currentMessage(role: String): MutableReplayMessage {
            val last = messages.lastOrNull()
            if (last != null && last.role == role) return last
            val created = MutableReplayMessage(id = "replay-$sessionId-${messages.size}", sessionId = sessionId, role = role)
            messages += created
            return created
        }

        private class MutableReplayMessage(
            val id: String,
            val sessionId: String,
            val role: String,
        ) {
            private val parts = mutableListOf<MutablePart>()
            private val toolsById = mutableMapOf<String, MutablePart.Tool>()

            fun appendText(
                type: String,
                chunk: String,
            ) {
                val last = parts.lastOrNull() as? MutablePart.Text
                if (last != null && last.type == type) {
                    last.builder.append(chunk)
                } else {
                    parts += MutablePart.Text(type = type, builder = StringBuilder(chunk))
                }
            }

            fun upsertTool(
                toolCallId: String,
                title: String?,
                status: String?,
                rawInput: JsonElement?,
                rawOutput: JsonElement?,
                kind: String? = null,
            ) {
                val existing = toolsById[toolCallId]
                if (existing != null) {
                    if (!title.isNullOrBlank()) existing.title = title
                    if (kind != null) existing.kind = kind
                    if (!status.isNullOrBlank()) existing.status = status
                    if (rawInput != null) existing.rawInput = rawInput
                    if (rawOutput != null) existing.rawOutput = rawOutput
                } else {
                    val created =
                        MutablePart.Tool(
                            toolCallId = toolCallId,
                            title = title.orEmpty(),
                            status = status ?: STATUS_COMPLETED,
                            rawInput = rawInput,
                            rawOutput = rawOutput,
                            kind = kind,
                        )
                    toolsById[toolCallId] = created
                    parts += created
                }
            }

            fun buildParts(): List<OpenCodePart> =
                parts.mapIndexed { index, part ->
                    when (part) {
                        is MutablePart.Text ->
                            OpenCodePart(
                                id = "$id:${part.type}:$index",
                                sessionId = sessionId,
                                messageId = id,
                                type = part.type,
                                text = part.builder.toString(),
                            )
                        is MutablePart.Tool -> {
                            // Replay builds completed messages only. A tool left pending by a dead
                            // process cannot resume here. Active turns use messagesWithLiveAssistant.
                            val normalizedStatus =
                                when (part.status.lowercase()) {
                                    STATUS_COMPLETED, "done" -> STATUS_COMPLETED
                                    else -> "error"
                                }
                            val kindName = acpToolNameForKind(part.kind)
                            val state =
                                buildMap<String, JsonElement> {
                                    put("status", JsonPrimitive(normalizedStatus))
                                    part.rawInput?.let { put("input", it) }
                                    part.rawOutput?.let { put("output", it) }
                                    if (kindName != null && part.title.isNotBlank()) put("title", JsonPrimitive(part.title))
                                }
                            OpenCodePart(
                                id = "$id:tool:${part.toolCallId}",
                                sessionId = sessionId,
                                messageId = id,
                                type = "tool",
                                tool = kindName ?: part.title.ifBlank { part.toolCallId },
                                callID = part.toolCallId,
                                state = state,
                            )
                        }
                    }
                }

            sealed interface MutablePart {
                class Text(val type: String, val builder: StringBuilder) : MutablePart

                class Tool(
                    val toolCallId: String,
                    var title: String,
                    var status: String,
                    var rawInput: JsonElement?,
                    var rawOutput: JsonElement?,
                    var kind: String? = null,
                ) : MutablePart
            }
        }
    }

    private class ArchivedSessionIdsStore(private val file: File) {
        private val lock = Any()

        fun all(): Map<String, Long> =
            synchronized(lock) {
                if (!file.isFile) return emptyMap()
                runCatching {
                    val obj = Json.parseToJsonElement(file.readText()).jsonObject
                    obj.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.longOrNull?.let { k to it } }.toMap()
                }.getOrDefault(emptyMap())
            }

        fun archive(
            sessionId: String,
            timestamp: Long,
        ) = synchronized(lock) {
            val next = all().toMutableMap().apply { put(sessionId, timestamp) }
            write(next)
        }

        fun unarchive(sessionId: String): Boolean =
            synchronized(lock) {
                val current = all()
                if (sessionId !in current) return false
                write(current - sessionId)
                true
            }

        private fun write(entries: Map<String, Long>) {
            file.parentFile?.mkdirs()
            val obj = JsonObject(entries.mapValues { JsonPrimitive(it.value) })
            file.writeText(obj.toString())
        }
    }

    private class SessionTitlesStore(private val file: File) {
        private val lock = Any()

        fun all(): Map<String, String> =
            synchronized(lock) {
                if (!file.isFile) return emptyMap()
                runCatching {
                    val obj = Json.parseToJsonElement(file.readText()).jsonObject
                    obj.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }.toMap()
                }.getOrDefault(emptyMap())
            }

        fun get(sessionId: String): String? = all()[sessionId]

        fun set(
            sessionId: String,
            title: String,
        ) = synchronized(lock) {
            val next = all().toMutableMap().apply { put(sessionId, title) }
            write(next)
        }

        fun remove(sessionId: String): Boolean =
            synchronized(lock) {
                val current = all()
                if (sessionId !in current) return false
                write(current - sessionId)
                true
            }

        private fun write(entries: Map<String, String>) {
            file.parentFile?.mkdirs()
            val obj = JsonObject(entries.mapValues { JsonPrimitive(it.value) })
            file.writeText(obj.toString())
        }
    }

    companion object {
        private const val HTTP_NOT_FOUND = 404
        const val WORKSPACE_ROOT = "/workspace"
        private const val MAX_SESSION_PAGES = 20
        private const val ABORT_SETTLE_TIMEOUT_MS = 1_500L
        private const val PROMPT_SETTLE_TIMEOUT_MS = 10_000L
        private const val PROMPT_LOCK_POLL_MS = 50L
        private const val PROMPT_WAITING = 0
        private const val PROMPT_SENT = 1
        private const val PROMPT_STOPPED = 2

        /** How long a chat with saved messages waits for the replay before it shows them (#862). */
        internal const val CACHED_HISTORY_WAIT_MS = 10_000L
        private const val OPENCODE_CONFIG_PATH = "root/.config/opencode/opencode.json"
        private const val OPENCODE_AUTH_PATH = "root/.local/share/opencode/auth.json"
        private const val KEY_TYPE = "type"
        private const val KEY_TEXT = "text"
        private const val KEY_MODEL = "model"
        private const val MODELS_CLI_TIMEOUT_SECONDS = 45L

        // Each poll refetches every provider and model, so keep the interval well above the
        // sub-second window OpenCode needs after its health check.
        private const val PROVIDER_CATALOG_POLL_INTERVAL_MS = 500L
        private const val PROVIDER_CATALOG_READY_TIMEOUT_MS = 5_000L

        /** How long a failed 1.x provider directory fetch waits before the next try. */
        private const val V1_PROVIDER_DIRECTORY_RETRY_MILLIS = 5L * 60L * 1_000L

        /**
         * Output cap for the OpenCode CLI calls this runtime makes. `opencode models --verbose`
         * prints a JSON block per model, so a few connected providers easily run to hundreds of KB;
         * the command runner's default 4,000-character tail kept only the last model or two (and a
         * cut-off JSON block), which left a new chat's model picker empty.
         */
        const val CLI_OUTPUT_LIMIT_CHARS = 4_000_000
        private const val KEY_MCP = "mcp"
        private const val KEY_MIME_TYPE = "mimeType"
        private const val ROLE_ASSISTANT = "assistant"
        private const val ROLE_USER = "user"
        private const val STATUS_IDLE = "idle"
        private const val STATUS_BUSY = "busy"
        private const val STATUS_COMPLETED = "completed"
        private const val STOP_REASON_CANCELLED = "cancelled"
        private const val AGENT_MODE_PRIMARY = "primary"
        private const val PART_TYPE_FILE = "file"
        private const val TOOL_TODOWRITE = "todowrite"

        fun normalizeGuestCwd(directory: String?): String {
            val trimmed = directory?.trim().orEmpty()
            return if (trimmed.startsWith("/")) trimmed else WORKSPACE_ROOT
        }

        /**
         * Keeps each cached assistant turn's model across an ACP `session/load` replay, which
         * carries no model. Turns pair through the user prompt before them rather than by position,
         * so a turn the server never received (for example a failed send) cannot shift every later
         * model. Error replies are skipped, and an unmatched turn falls back to [fallbackModel].
         */
        internal fun mergePreservedModels(
            replayed: List<OpenCodeMessage>,
            existing: List<OpenCodeMessage>,
            fallbackModel: OpenCodeModelReference?,
        ): List<OpenCodeMessage> {
            val cachedTurns = mutableListOf<Pair<String, OpenCodeModelReference?>>()
            val cachedUsers = existing.withIndex().filter { it.value.info.role == ROLE_USER }
            cachedUsers.forEachIndexed { userIdx, (messageIdx, user) ->
                val nextUserIdx = cachedUsers.getOrNull(userIdx + 1)?.index ?: existing.size
                val replies =
                    existing.subList(messageIdx + 1, nextUserIdx)
                        .filter { it.info.role == ROLE_ASSISTANT && it.info.error == null }
                if (replies.isNotEmpty()) {
                    val model =
                        replies.firstNotNullOfOrNull { reply ->
                            reply.info.effectiveModel?.takeIf { it.providerId.isNotBlank() && it.modelId.isNotBlank() }
                        }
                    cachedTurns += user.text to model
                }
            }

            val result = ArrayList<OpenCodeMessage>(replayed.size)
            var currentUserText: String? = null
            replayed.forEach { message ->
                when (message.info.role) {
                    ROLE_USER -> {
                        currentUserText = message.text
                        result += message
                    }
                    ROLE_ASSISTANT -> {
                        val cachedIndex =
                            currentUserText?.let { text -> cachedTurns.indexOfFirst { it.first == text } } ?: -1
                        val cachedModel =
                            if (cachedIndex >= 0) {
                                cachedTurns.removeAt(cachedIndex).second
                            } else {
                                null
                            }
                        val replayedModel =
                            message.info.effectiveModel?.takeIf { it.providerId.isNotBlank() && it.modelId.isNotBlank() }
                        val model = cachedModel ?: replayedModel ?: fallbackModel
                        result +=
                            if (model == null || model == message.info.model) {
                                message
                            } else {
                                message.copy(info = message.info.copy(model = model))
                            }
                    }
                    else -> result += message
                }
            }
            return result
        }

        /**
         * Preserves saved user file-attachment parts when ACP `session/load` replays a session
         * containing only text/reasoning/tool chunks.
         */
        internal fun mergePreservedAttachments(
            replayed: List<OpenCodeMessage>,
            existing: List<OpenCodeMessage>,
        ): List<OpenCodeMessage> {
            val existingUserMessages = existing.filter { it.info.role == ROLE_USER }
            val withFiles =
                existingUserMessages.mapIndexedNotNull { userIdx, msg ->
                    val fileParts = msg.parts.filter { it.type == PART_TYPE_FILE }
                    if (fileParts.isEmpty()) null else Triple(userIdx, userMessageText(msg), fileParts)
                }
            if (withFiles.isEmpty()) return replayed

            val result = replayed.toMutableList()
            val replayedUserPositions =
                result.indices.filter { result[it].info.role == ROLE_USER }
            val matchedReplayedPositions = mutableSetOf<Int>()

            withFiles.forEach { (existingUserIdx, existingText, fileParts) ->
                val matchPos =
                    replayedUserPositions.firstOrNull { pos ->
                        pos !in matchedReplayedPositions &&
                            existingText.isNotEmpty() &&
                            userMessageText(result[pos]) == existingText
                    } ?: replayedUserPositions.getOrNull(existingUserIdx)
                        ?.takeIf { it !in matchedReplayedPositions }

                if (matchPos != null) {
                    matchedReplayedPositions += matchPos
                    val target = result[matchPos]
                    val existingKeys =
                        target.parts
                            .filter { it.type == PART_TYPE_FILE }
                            .map { Triple(it.filename, it.mime, it.url) }
                            .toSet()
                    val toAdd =
                        fileParts.mapIndexedNotNull { idx, part ->
                            if (Triple(part.filename, part.mime, part.url) in existingKeys) {
                                null
                            } else {
                                part.copy(
                                    id = "${target.info.id}:file:$idx",
                                    sessionId = target.info.sessionId,
                                    messageId = target.info.id,
                                )
                            }
                        }
                    if (toAdd.isNotEmpty()) {
                        result[matchPos] = target.copy(parts = target.parts + toAdd)
                    }
                }
            }
            return result
        }

        /**
         * Where OpenCode's copy of a session starts at the local message [localMessageId], as an
         * index into [remote]. `remote.size` means the message is past OpenCode's end (nothing of it
         * is stored there); null means [localMessageId] is in neither list.
         *
         * Local and remote transcripts line up by user turn, not by message: ACP replays and live
         * turns give local messages their own ids and fold a turn's reply into one assistant
         * message, while OpenCode may store the reply as several. So a user message maps to the
         * matching remote user message (same text, nearest by turn, else the same turn number), and
         * an assistant message maps to the first non-user message after its turn's user message.
         */
        internal fun resolveRemoteBoundaryIndex(
            remote: List<OpenCodeMessage>,
            local: List<OpenCodeMessage>,
            localMessageId: String,
        ): Int? {
            val direct = remote.indexOfFirst { it.info.id == localMessageId }
            val targetIndex = local.indexOfFirst { it.info.id == localMessageId }
            if (direct >= 0 || targetIndex < 0) return direct.takeIf { it >= 0 }

            val remoteUsers = remote.indices.filter { remote[it].info.role == ROLE_USER }
            val localUsers = local.indices.filter { local[it].info.role == ROLE_USER }
            val turn = localUsers.count { it <= targetIndex } - 1
            // The remote index of the target's user turn: -1 before the first turn, null when OpenCode
            // has no such turn. Same text wins, nearest by turn number; otherwise the same turn number.
            val anchor =
                if (turn < 0) {
                    -1
                } else {
                    val text = messageText(local[localUsers[turn]])
                    remoteUsers
                        .withIndex()
                        .filter { (_, idx) -> text.isNotEmpty() && messageText(remote[idx]) == text }
                        .minByOrNull { (ordinal, _) -> abs(ordinal - turn) }
                        ?.value
                        ?: remoteUsers.getOrNull(turn)
                } ?: return remote.size
            if (local[targetIndex].info.role == ROLE_USER) return anchor

            val turnEnd = remoteUsers.firstOrNull { it > anchor } ?: remote.size
            return ((anchor + 1) until turnEnd).firstOrNull { remote[it].info.role != ROLE_USER } ?: turnEnd
        }

        private fun userMessageText(message: OpenCodeMessage): String = messageText(message)

        private fun messageText(message: OpenCodeMessage): String =
            message.parts
                .filter { it.type == KEY_TEXT }
                .mapNotNull { it.text }
                .joinToString("")
                .trim()

        internal const val REDACTED_API_KEY = "********"

        /** Replaces every `provider.<id>.options.apiKey` with [REDACTED_API_KEY]. */
        internal fun redactProviderApiKeys(config: JsonObject): JsonObject =
            config.mapProviderOptions { options ->
                if (options["apiKey"] is JsonPrimitive) JsonObject(options + ("apiKey" to JsonPrimitive(REDACTED_API_KEY))) else options
            }

        /** Drops every `provider.<id>.options.apiKey` that is still [REDACTED_API_KEY], so a merge keeps the stored key. */
        internal fun dropRedactedProviderApiKeys(patch: JsonObject): JsonObject =
            patch.mapProviderOptions { options ->
                if ((options["apiKey"] as? JsonPrimitive)?.contentOrNull == REDACTED_API_KEY) JsonObject(options - "apiKey") else options
            }

        private fun JsonObject.mapProviderOptions(transform: (JsonObject) -> JsonObject): JsonObject {
            val providers = this["provider"] as? JsonObject ?: return this
            val updated =
                providers.mapValues { (_, value) ->
                    val provider = value as? JsonObject ?: return@mapValues value
                    val options = provider["options"] as? JsonObject ?: return@mapValues value
                    JsonObject(provider + ("options" to transform(options)))
                }
            return JsonObject(this + ("provider" to JsonObject(updated)))
        }

        /**
         * [deepMergeJsonObjects], except that an MCP server [patch] defines in full (it names a
         * `type`) replaces the saved one. Merged, the old server's headers or environment would
         * go along to the new URL or command. An entry without a `type`, such as
         * `{"enabled": false}`, only changes what it lists.
         */
        internal fun mergeConfigPatch(
            base: JsonObject,
            patch: JsonObject,
        ): JsonObject {
            val saved = base[KEY_MCP] as? JsonObject
            val incoming = patch[KEY_MCP] as? JsonObject
            if (saved == null || incoming == null) return deepMergeJsonObjects(base, patch)
            val redefined = incoming.filterValues { it is JsonObject && KEY_TYPE in it }.keys
            return deepMergeJsonObjects(JsonObject(base + (KEY_MCP to JsonObject(saved - redefined))), patch)
        }

        internal fun deepMergeJsonObjects(
            base: JsonObject,
            patch: JsonObject,
        ): JsonObject {
            val result = base.toMutableMap()
            for ((key, patchValue) in patch) {
                val baseValue = result[key]
                when {
                    // OpenCode's config has no null values: a null in the patch takes the key out.
                    patchValue is JsonNull -> result.remove(key)
                    // Into an empty object when nothing is saved there, so the patch's own nulls are taken out too.
                    patchValue is JsonObject ->
                        result[key] = deepMergeJsonObjects(baseValue as? JsonObject ?: JsonObject(emptyMap()), patchValue)
                    else -> result[key] = patchValue
                }
            }
            return JsonObject(result)
        }

        internal fun buildPromptBlocks(request: PromptRequest): List<JsonObject> =
            buildList {
                if (request.text.isNotEmpty() || request.attachments.isEmpty()) {
                    add(
                        buildJsonObject {
                            put(KEY_TYPE, KEY_TEXT)
                            put(KEY_TEXT, request.text)
                        },
                    )
                }
                request.attachments.forEach { attachment ->
                    add(attachmentToBlock(attachment))
                }
            }

        private fun attachmentToBlock(attachment: PromptAttachment): JsonObject {
            val dataUrl = parseBase64DataUrl(attachment.url)
            if (dataUrl != null) {
                val (mime, base64) = dataUrl
                if (mime.startsWith("image/", ignoreCase = true)) {
                    return buildJsonObject {
                        put(KEY_TYPE, "image")
                        put("data", base64)
                        put(KEY_MIME_TYPE, mime)
                    }
                }
                return buildJsonObject {
                    put(KEY_TYPE, "resource")
                    put(
                        "resource",
                        buildJsonObject {
                            put("uri", "file:///workspace/${attachment.filename}")
                            put(KEY_MIME_TYPE, mime)
                            put("blob", base64)
                        },
                    )
                }
            }
            val workspacePath = attachment.workspacePath?.takeIf(String::isNotBlank)
            val uri =
                workspacePath?.let { path ->
                    if (path.startsWith("file://")) path else "file://$path"
                } ?: attachment.url.ifBlank { "file:///workspace/${attachment.filename}" }
            return buildJsonObject {
                put(KEY_TYPE, "resource_link")
                put("uri", uri)
                put("name", attachment.filename)
                if (attachment.mime.isNotBlank()) put(KEY_MIME_TYPE, attachment.mime)
            }
        }

        private fun parseBase64DataUrl(url: String): Pair<String, String>? {
            if (!url.startsWith("data:")) return null
            val comma = url.indexOf(',')
            if (comma <= 5) return null
            val header = url.substring(5, comma)
            if (!header.endsWith(";base64", ignoreCase = true)) return null
            val mime = header.substringBefore(';').ifBlank { "application/octet-stream" }
            val data = url.substring(comma + 1)
            return mime to data
        }

        internal fun parseModelReference(value: String?): OpenCodeModelReference? {
            val slash = value?.indexOf('/') ?: return null
            if (slash <= 0 || slash >= value.lastIndex) return null
            return OpenCodeModelReference(
                providerId = value.substring(0, slash),
                modelId = value.substring(slash + 1),
            )
        }

        internal fun modelReferenceFrom(options: List<AcpConfigOption>): OpenCodeModelReference? =
            options.firstOrNull { it.id == KEY_MODEL }?.currentValue?.let(::parseModelReference)

        internal fun parseModelsFromConfigOptions(options: List<AcpConfigOption>): Map<String, Pair<String, Map<String, OpenCodeModel>>> {
            val modelOption = options.firstOrNull { it.id == KEY_MODEL } ?: return emptyMap()
            val grouped = linkedMapOf<String, Pair<String, MutableMap<String, OpenCodeModel>>>()
            modelOption.options.forEach { choice ->
                val slash = choice.value.indexOf('/')
                if (slash <= 0 || slash >= choice.value.lastIndex) return@forEach
                val providerId = choice.value.substring(0, slash)
                val modelId = choice.value.substring(slash + 1)
                val nameParts = choice.name.split(" / ", "/", limit = 2)
                val providerName = nameParts.getOrNull(0)?.trim().orEmpty()
                val modelName = nameParts.getOrNull(1)?.trim()?.ifBlank { modelId } ?: modelId
                val entry = grouped.getOrPut(providerId) { providerName to linkedMapOf() }
                entry.second[modelId] = OpenCodeModel(id = modelId, providerId = providerId, name = modelName)
            }
            return grouped
        }

        internal fun parseModelsVerboseOutput(output: String): Map<String, Map<String, OpenCodeModel>> {
            val parser =
                Json {
                    ignoreUnknownKeys = true
                    isLenient = true
                }
            val result = linkedMapOf<String, MutableMap<String, OpenCodeModel>>()
            val lines = output.lines()
            var index = 0
            while (index < lines.size) {
                val line = lines[index].trim()
                if (isModelHeaderLine(line)) {
                    val providerId = line.substringBefore('/')
                    val modelId = line.substringAfter('/')
                    if (index + 1 < lines.size && lines[index + 1].trim().startsWith("{")) {
                        val (rawJson, endIndex) = readJsonBlock(lines, index + 1)
                        index = endIndex
                        val model = parseVerboseModelEntry(parser, rawJson, providerId, modelId)
                        result.getOrPut(model.providerId ?: providerId) { linkedMapOf() }[model.id] = model
                    } else if (providerId.isNotBlank() && modelId.isNotBlank()) {
                        result.getOrPut(providerId) { linkedMapOf() }[modelId] =
                            OpenCodeModel(id = modelId, providerId = providerId, name = modelId)
                    }
                }
                index++
            }
            return result
        }

        private fun isModelHeaderLine(line: String): Boolean = line.contains('/') && !line.startsWith("{") && !line.startsWith("}")

        private fun readJsonBlock(
            lines: List<String>,
            startIndex: Int,
        ): Pair<String, Int> {
            val jsonLines = StringBuilder()
            var depth = 0
            var index = startIndex
            while (index < lines.size) {
                val current = lines[index]
                jsonLines.appendLine(current)
                depth += current.count { it == '{' } - current.count { it == '}' }
                if (depth <= 0) break
                index++
            }
            return jsonLines.toString() to index
        }

        private fun parseVerboseModelEntry(
            parser: Json,
            rawJson: String,
            providerId: String,
            modelId: String,
        ): OpenCodeModel {
            val obj =
                runCatching { parser.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                    ?: return OpenCodeModel(id = modelId, providerId = providerId, name = modelId)
            val resolvedProvider = (obj["providerID"] as? JsonPrimitive)?.contentOrNull ?: providerId
            val resolvedId = (obj["id"] as? JsonPrimitive)?.contentOrNull ?: modelId
            val name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: resolvedId
            val status = (obj["status"] as? JsonPrimitive)?.contentOrNull
            val limit =
                (obj["limit"] as? JsonObject)?.let {
                    OpenCodeModelLimit(
                        context = (it["context"] as? JsonPrimitive)?.longOrNull ?: 0L,
                        output = (it["output"] as? JsonPrimitive)?.longOrNull ?: 0L,
                    )
                }
            val variants = (obj["variants"] as? JsonObject)?.toMap().orEmpty()
            return OpenCodeModel(
                id = resolvedId,
                providerId = resolvedProvider,
                name = name,
                status = status,
                limit = limit,
                variants = variants,
            )
        }

        internal fun parseAgentListOutput(output: String): List<OpenCodeAgent> {
            val pattern = Regex("""^([A-Za-z0-9_.-]+)\s+\((primary|subagent|all)\)\s*$""")
            return output.lineSequence()
                .map(String::trim)
                .mapNotNull { line ->
                    val match = pattern.matchEntire(line) ?: return@mapNotNull null
                    OpenCodeAgent(name = match.groupValues[1], mode = match.groupValues[2])
                }
                .toList()
        }

        internal fun parseMcpListStatus(output: String): Map<String, String> {
            val ansi = Regex("""\u001B\[[0-9;]*[A-Za-z]""")
            val rowPattern =
                Regex("""^[●○*•]\s*(?:[✓✗×!]\s+)?([A-Za-z0-9_.-]+)\s+(connected|disconnected|disabled|failed|error|needs_auth).*$""")
            return output.lineSequence()
                .map { ansi.replace(it, "").trim() }
                .mapNotNull { line ->
                    val match = rowPattern.matchEntire(line) ?: return@mapNotNull null
                    match.groupValues[1] to match.groupValues[2]
                }
                .toMap()
        }

        private fun extractDirectoryFromRpcError(error: AcpRpcException): String? =
            ((error.data as? JsonObject)?.get("directory") as? JsonPrimitive)?.contentOrNull

        private fun extractErrorName(error: Throwable): String? {
            if (error !is AcpRpcException) return null
            return ((error.data as? JsonObject)?.get("errorName") as? JsonPrimitive)?.contentOrNull
        }

        private fun defaultProviderDisplayName(providerId: String): String =
            providerId.split('-', '_').joinToString(" ") { part ->
                part.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            }
    }
}

/** Wraps a real JVM [Process] launched for `opencode acp` into [LocalOpenCodeAcpRuntime.AcpProcessHandle]. */
class JvmAcpProcessHandle(
    private val process: Process,
    private val terminator: ((Process) -> Unit)? = null,
    private val onDestroy: () -> Unit = {},
) : LocalOpenCodeAcpRuntime.AcpProcessHandle {
    override val stdin: OutputStream get() = process.outputStream
    override val stdout: InputStream get() = process.inputStream
    override val pid: Long? get() = processId(process)
    override val isAlive: Boolean get() = process.isAlive
    override val exitCode: Int? get() = if (process.isAlive) null else runCatching { process.exitValue() }.getOrNull()

    override fun destroy() {
        if (terminator != null) {
            terminator(process)
        } else {
            runCatching { process.outputStream.close() }
            if (process.isAlive) {
                process.waitFor(500, TimeUnit.MILLISECONDS)
            }
            if (process.isAlive) {
                process.destroy()
                process.waitFor(750, TimeUnit.MILLISECONDS)
            }
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(1, TimeUnit.SECONDS)
            }
        }
        onDestroy()
    }
}

// The manager reports its exit after stop returns. An idle here would complete the turn first.
private fun runtimeRestarted(sessionId: String) = OpenCodeEvent.SessionError(sessionId, message = null, name = "RuntimeRestarted")
