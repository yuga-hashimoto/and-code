package com.yugahashimoto.andcode.runtime.local

import android.util.Log
import com.yugahashimoto.andcode.core.api.McpServer
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.SubscriptionRateLimit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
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
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private const val THREAD_READ_METHOD = "thread/read"
private const val THREAD_ID_KEY = "threadId"
private const val THREAD_KEY = "thread"

/**
 * Runs Codex inside the shared Alpine/PRoot sandbox, over its `app-server` JSON-RPC protocol.
 *
 * Unlike [ClaudeCodeRuntime] (one process per chat, restarted with `--resume`), Codex's app-server
 * is a single long-lived process that multiplexes every open thread over one stdio connection - the
 * shape this app's `OpenCodeBackend` interface already assumes for a *remote* OpenCode server, just
 * reached over a local pipe instead of HTTP. A thread's own id doubles as this app's session id: it
 * is already a stable, server-issued identifier, so - unlike Claude Code - no separate resume-id
 * mapping is needed.
 *
 * Verified against the real protocol schema and a live, unauthenticated `codex app-server` process
 * for every shape used here that does not require a signed-in account; see docs/CODEX.md.
 */
@Suppress("LargeClass")
class CodexRuntime(
    internal val runtimeDirectory: File,
    private val installedRuntimeProvider: () -> LocalRuntimeInstaller.InstalledRuntime?,
    private val accessCoordinator: LocalRuntimeAccessCoordinator = LocalRuntimeAccessCoordinator(),
    private val messages: CodexMessages = CodexMessages.Default,
    private val githubToken: () -> String? = { null },
) {
    private val json = defaultCodexJson
    private val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 256)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val messageStore =
        ClaudeMessageStore(File(runtimeDirectory, "codex-messages.json"), json).also { scope.launch { it.preload() } }
    internal val usage = CodexUsageStore(File(runtimeDirectory, "codex-usage"))
    private val itemParser = CodexItemParser(messageStore::list)
    private val serverLock = Mutex()
    private var checkpoint: Job? = null

    /**
     * Sessions with a turn in flight, each mapped to that turn's own id, so [onServerEnded] knows
     * which ones to settle - in both [messageStore] and [itemParser] - if the shared app-server
     * process dies mid-turn. `turn/start` itself returns as soon as the turn is accepted, with the
     * actual work streamed afterward via item and `turn/completed` notifications, so a dead process
     * between those two points would otherwise leave a `commandExecution`/`fileChange` tool part
     * rendered as "running" forever, the same failure mode [ClaudeCodeRuntime] guards against with
     * `messageStore.settleRunningTools` - and, without also evicting the turn id from [itemParser],
     * leak that turn's in-progress assistant message there for the rest of the app's life.
     */
    private val sessionsWithTurnInFlight = ConcurrentHashMap<String, String>()

    private val historyBackfill =
        CodexHistoryBackfill(
            messageStore = messageStore,
            isTurnInFlight = sessionsWithTurnInFlight::containsKey,
            fetchPage = { params -> call(THREAD_ITEMS_LIST_METHOD, params) },
            readThread = { params -> call(THREAD_READ_METHOD, params) },
        )

    private class ServerProcess(
        val process: Process,
        val client: CodexJsonRpcClient,
        val readerJob: Job,
    ) {
        val loadedThreads = CodexLoadedThreads()
    }

    @Volatile private var server: ServerProcess? = null

    /** An approval request Codex is waiting on, keyed by the id this app hands out for it. */
    private data class PendingApproval(
        val rpcId: JsonElement,
        val sessionId: String,
        val kind: ApprovalKind,
        val requestedPermissions: JsonObject? = null,
    )

    private enum class ApprovalKind { COMMAND, FILE_CHANGE, PERMISSIONS }

    /** A `requestUserInput` prompt Codex is waiting on, keyed by the id this app hands out for it. */
    private data class PendingQuestion(
        val rpcId: JsonElement,
        val sessionId: String,
        val questionIds: List<String>,
        val request: QuestionRequest,
    )

    private val pendingApprovals = ConcurrentHashMap<String, PendingApproval>()
    private val pendingQuestions = ConcurrentHashMap<String, PendingQuestion>()

    internal val elicitations = CodexElicitations { event -> events.tryEmit(event) }

    private val logins = CodexLoginTracker()

    private val mutableRateLimits = MutableStateFlow<SubscriptionRateLimit?>(null)
    val rateLimits: StateFlow<SubscriptionRateLimit?> = mutableRateLimits.asStateFlow()

    private val mutableNeedsForeground = MutableStateFlow(false)

    /**
     * True while a ChatGPT sign-in is waiting on the browser or a turn is in flight: the two times
     * Codex must keep talking to the network with the app out of the foreground. The application
     * runs [CodexKeepAliveService] for exactly as long as this is true.
     */
    val needsForeground: StateFlow<Boolean> = mutableNeedsForeground.asStateFlow()

    private fun refreshForegroundNeed() {
        mutableNeedsForeground.value = sessionsWithTurnInFlight.isNotEmpty() || logins.pending
    }

    fun events(): Flow<OpenCodeEvent> = events

    /** Tells listeners Codex became usable, the event a chat that could not reach it waits for. */
    fun announceConnected() {
        events.tryEmit(OpenCodeEvent.ServerConnected)
    }

    fun isInstalled(): Boolean {
        val rootfs = installedRuntimeProvider()?.rootfs ?: return false
        return CodexInstaller.isInstalledIn(rootfs)
    }

    suspend fun install(abi: String): String {
        val runtime = installedRuntimeProvider() ?: error(messages.runtimeMissing)
        cachedVersion = null
        // Install and update from the Codex card run here rather than through LocalRuntimeInstaller,
        // so this path starts and ends the shared details panel itself.
        InstallDetailsTracker.clear()
        val installedVersion =
            try {
                runCatching {
                    CodexInstaller.install(
                        rootfs = runtime.rootfs,
                        abi = abi,
                        runtimeDirectory = runtimeDirectory,
                        accessCoordinator = accessCoordinator,
                        onBytes = { done, total -> InstallDetailsTracker.downloadProgress(done, total) },
                    )
                }.getOrElse { throw IllegalStateException(messages.installFailed, it) }
            } finally {
                InstallDetailsTracker.clear()
            }
        // A re-install replaces the binaries under a running app-server, which keeps the old release
        // in memory until stopped; without this a retried install would report the new version while
        // every chat kept talking to the previous one. On a first install there is no server and
        // this is a no-op.
        stopServer()
        return installedVersion
    }

    /**
     * Replaces the installed binaries with the newest release, then reads the version back.
     *
     * [install] already stops the app-server so the next call starts the release now on disk; reading
     * the version from the new binary here makes a broken download fail the update instead of being
     * reported as success.
     */
    suspend fun update(abi: String): String {
        install(abi)
        return version() ?: error(messages.installFailed)
    }

    /** A `codex` invocation in the shared sandbox, common to every process this runtime starts. */
    private fun buildCodexProcess(
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        arguments: List<String>,
    ): ProcessBuilder =
        ProcessBuilder(
            CodexSandboxLauncher.command(
                runtime = runtime,
                workspaceHostDir = File(runtimeDirectory, "workspace").apply { mkdirs() }.absolutePath,
                arguments = arguments,
            ),
        ).directory(runtimeDirectory)
            .apply {
                environment().clear()
                environment().putAll(
                    CodexSandboxLauncher.environment(runtime, File(runtimeDirectory, "proot-tmp").apply { mkdirs() }, githubToken()),
                )
            }

    /** Cached the same way [ClaudeCodeRuntime.version] is: cheap to call, expensive to compute. */
    @Volatile private var cachedVersion: String? = null

    fun version(): String? {
        cachedVersion?.let { return it }
        if (!isInstalled()) return null
        val result = runCommand("${CodexSandboxLauncher.CODEX_BINARY} --version", timeoutSeconds = 30)
        if (result.exitCode != 0) return null
        return result.output.lineSequence().map(
            String::trim,
        ).firstOrNull(String::isNotEmpty)?.let(::parseVersionLine)?.also { cachedVersion = it }
    }

    /**
     * Runs [script] in the sandbox with the workspace mounted, and returns its output.
     *
     * The app-server protocol has no route for the workspace's git state, but the shared Alpine
     * sandbox already contains `git`. Unlike [runCommand] this mounts `/workspace`, keeps the whole
     * output (a diff needs it) and can name the directory to run in. A non-zero exit yields null
     * rather than an error: every caller has a sensible empty answer, and a workspace that is not a
     * git repository is normal, not a failure.
     */
    fun runInWorkspace(
        directory: String,
        script: String,
        timeoutSeconds: Long = WORKSPACE_COMMAND_TIMEOUT_SECONDS,
    ): String? {
        val runtime = installedRuntimeProvider() ?: return null
        val outputFile =
            runCatching {
                File.createTempFile("codex-cmd-", ".log", File(runtimeDirectory, "logs").apply { mkdirs() })
            }.getOrNull() ?: return null
        return try {
            val process =
                runCatching {
                    ProcessBuilder(
                        CodexSandboxLauncher.shellCommand(
                            runtime = runtime,
                            workspaceHostDir = File(runtimeDirectory, "workspace").apply { mkdirs() },
                            workingDirectory = directory.ifBlank { "/workspace" },
                            script = script,
                        ),
                    ).directory(runtimeDirectory)
                        .redirectErrorStream(false)
                        .redirectOutput(ProcessBuilder.Redirect.to(outputFile))
                        .apply {
                            environment().clear()
                            environment().putAll(
                                CodexSandboxLauncher.environment(
                                    runtime,
                                    File(runtimeDirectory, "proot-tmp").apply { mkdirs() },
                                    githubToken(),
                                ),
                            )
                        }
                        .start()
                }.getOrNull() ?: return null
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return null
            }
            if (process.exitValue() != 0) null else outputFile.readText()
        } catch (error: java.io.IOException) {
            null
        } finally {
            outputFile.delete()
        }
    }

    /**
     * Signs in with an API key: `codex login --with-api-key` reading the key from stdin, run as a
     * one-shot process (verified against `codex login --help`: `--with-api-key` "Read the API key
     * from stdin"). The running app-server, if any, is stopped afterwards so the next call starts a
     * fresh process that picks up the new credentials - Codex does not expose a "reload auth" RPC.
     */
    suspend fun loginWithApiKey(apiKey: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val runtime = installedRuntimeProvider() ?: error(messages.runtimeMissing)
                require(CodexInstaller.isInstalledIn(runtime.rootfs)) { messages.notInstalled }
                // Output goes to a file, not a piped InputStream read with a coroutine timeout
                // wrapped around it: a plain blocking readText() has no suspension point, so
                // withTimeoutOrNull cannot actually interrupt it if the process hangs (a stalled
                // network call, on a flaky mobile connection) - it would wait for the read to finish
                // on its own regardless of the "timeout". Process.waitFor(timeout, unit) below is a
                // real, interruptible native timeout, the same pattern
                // ClaudeCodeRuntime.runInWorkspace uses.
                val outputFile = File.createTempFile("codex-login-", ".log", File(runtimeDirectory, "logs").apply { mkdirs() })
                try {
                    val process =
                        buildCodexProcess(runtime, listOf("login", "--with-api-key"))
                            .redirectErrorStream(true)
                            .redirectOutput(ProcessBuilder.Redirect.to(outputFile))
                            .start()
                    process.outputStream.use { it.write((apiKey.trim() + "\n").toByteArray()) }
                    if (!process.waitFor(30, TimeUnit.SECONDS)) {
                        process.destroyForcibly()
                        error(messages.loginFailed)
                    }
                    if (process.exitValue() != 0) error("${messages.loginFailed}: ${outputFile.readText().trim()}")
                } finally {
                    outputFile.delete()
                }
                stopServer()
            }
        }

    suspend fun logout() {
        val runtime = installedRuntimeProvider() ?: return
        runCatching {
            withContext(Dispatchers.IO) {
                buildCodexProcess(runtime, listOf("logout")).redirectErrorStream(true).start().waitFor(15, TimeUnit.SECONDS)
            }
        }
        stopServer()
        mutableRateLimits.value = null
    }

    /**
     * Stops the app-server before another sign-in is put in place on disk (#877). It reads
     * `auth.json` when it starts, keeps the account in memory and writes renewed tokens back, so it
     * is stopped first and the next call starts it again with the new sign-in.
     */
    suspend fun reloadSignIn() {
        stopServer()
        mutableRateLimits.value = null
    }

    /** A ChatGPT browser sign-in that has been started: [authUrl] is what to open, [loginId] what to poll. */
    data class ChatgptLogin(val loginId: String, val authUrl: String)

    /**
     * Starts Codex's ChatGPT browser sign-in (`account/login/start`, `type: chatgpt`).
     *
     * Codex serves its own OAuth callback on a local port, which the browser reaches through the
     * device's loopback because PRoot shares the host network - so, unlike the paste-a-code flows,
     * nothing has to be copied back by the user. Completion is read with [chatgptLoginOutcome].
     */
    suspend fun startChatgptLogin(): ChatgptLogin {
        val result = call("account/login/start", buildJsonObject { put("type", JsonPrimitive("chatgpt")) })
        // Shown in the sign-in dialog, so the translated message rather than a protocol detail.
        val loginId = result.string("loginId") ?: error(messages.loginFailed)
        val authUrl = result.string("authUrl") ?: error(messages.loginFailed)
        logins.begin(loginId)
        refreshForegroundNeed()
        return ChatgptLogin(loginId, authUrl)
    }

    /** How [loginId] ended, or null while the browser round trip is still in progress. */
    fun chatgptLoginOutcome(loginId: String): CodexLoginTracker.Outcome? = logins.outcome(loginId)

    /** Drops the recorded outcome once the UI has consumed it. */
    fun forgetChatgptLogin(loginId: String) {
        logins.forget(loginId)
        refreshForegroundNeed()
    }

    suspend fun cancelChatgptLogin(loginId: String) {
        logins.forget(loginId)
        refreshForegroundNeed()
        runCatching { call("account/login/cancel", buildJsonObject { put("loginId", JsonPrimitive(loginId)) }) }
    }

    suspend fun isSignedIn(): Boolean = runCatching { hasSignedInAccount(call("account/read")) }.getOrDefault(false)

    suspend fun refreshRateLimits() {
        if (!isInstalled()) return
        runCatching {
            val result = call(RATE_LIMITS_READ_METHOD)
            CodexRateLimits.parse(result)?.let { mutableRateLimits.value = it }
        }
    }

    suspend fun modelList(): JsonObject = call("model/list")

    internal suspend fun listHooks(directory: String): CodexHooksListing? =
        withContext(Dispatchers.IO) {
            val client = ensureServer()
            listCodexHooks(directory) { method, params ->
                withTimeoutOrNull(HOOKS_LIST_TIMEOUT_MS) { client.call(method, params) }
                    ?: error("Timed out listing Codex hooks")
            }
        }

    /** The configured MCP servers, from `codex mcp list --json`. */
    suspend fun mcpServers(): List<McpServer> =
        withContext(Dispatchers.IO) {
            if (!isInstalled()) return@withContext emptyList()
            CodexMcp.parseList(runCommand(CodexMcp.LIST_SCRIPT, timeoutSeconds = MCP_TIMEOUT_SECONDS).output)
        }

    /** Adds a server with `codex mcp add`: a streamable-HTTP [url], or a local [command] line. */
    suspend fun addMcpServer(
        name: String,
        url: String?,
        command: String?,
    ) {
        val script = CodexMcp.addScript(name, url, command) ?: error("An MCP server needs a command or a URL")
        withContext(Dispatchers.IO) {
            val result = runCommand(script, timeoutSeconds = MCP_TIMEOUT_SECONDS)
            check(result.exitCode == 0) { result.output.trim().ifBlank { "codex mcp add failed" } }
        }
        reloadMcpServers()
    }

    /** Deletes a server with `codex mcp remove`. */
    suspend fun removeMcpServer(name: String): Boolean {
        // A failure throws with Codex's own output, like addMcpServer, so the screen shows why rather
        // than just refreshing a list that still has the server in it.
        withContext(Dispatchers.IO) {
            val result = runCommand(CodexMcp.removeScript(name), timeoutSeconds = MCP_TIMEOUT_SECONDS)
            check(result.exitCode == 0) { result.output.trim().ifBlank { "codex mcp remove failed" } }
        }
        reloadMcpServers()
        return true
    }

    /**
     * Asks a running app-server to re-read its MCP configuration after `codex mcp` changed it, so the
     * next turn sees the change without restarting the process (and cutting short any turn in
     * flight). `config/mcpServer/reload` takes a `null` params value per the protocol schema. With no
     * server running there is nothing to reload: the next one reads the file when it starts.
     */
    private suspend fun reloadMcpServers() {
        val running = server?.takeIf { it.process.isAlive } ?: return
        runCatching { running.client.call("config/mcpServer/reload", JsonNull) }
    }

    suspend fun listSessions(): List<OpenCodeSession> {
        val result = call("thread/list")
        val threads = result["data"] as? JsonArray ?: return emptyList()
        return threads.mapNotNull { it as? JsonObject }.map(::threadToSession)
    }

    /** A single thread by id, without paging through [listSessions] - `thread/list` may not return every thread. */
    suspend fun session(sessionId: String): OpenCodeSession = threadToSession(readThread(sessionId))

    private suspend fun readThread(sessionId: String): JsonObject {
        val result = call(THREAD_READ_METHOD, buildJsonObject { put(THREAD_ID_KEY, JsonPrimitive(sessionId)) })
        return requireNotNull(result[THREAD_KEY]?.jsonObject) { "Codex thread not found: $sessionId" }
    }

    suspend fun createSession(
        title: String?,
        directory: String,
    ): OpenCodeSession {
        val params =
            buildJsonObject {
                put("cwd", JsonPrimitive(directory))
            }
        val current = ensureServerProcess()
        val result = current.client.call("thread/start", params)
        val thread = result[THREAD_KEY]?.jsonObject ?: error("Codex did not return a thread")
        val session = threadToSession(thread)
        current.loadedThreads.markLoaded(session.id, result)
        // Its history lives only in the turns this process is about to stream: the first send must
        // not make a thread/items/list round trip looking for history that cannot exist yet.
        historyBackfill.markEmpty(session.id)
        val requestedTitle = title?.takeIf(String::isNotBlank)
        if (requestedTitle == null) return session
        // Applied to the returned object directly rather than re-fetching the thread: the rename
        // above already tells us what the title now is when it succeeds, and callers (matching
        // ClaudeCodeTarget/AntigravityTarget's createSession) expect the session they get back to
        // already carry the title they asked for.
        return runCatching { renameSession(session.id, requestedTitle) }
            .fold(onSuccess = { session.copy(title = requestedTitle) }, onFailure = { session })
    }

    suspend fun renameSession(
        sessionId: String,
        title: String,
    ) {
        call(
            "thread/name/set",
            buildJsonObject {
                put(THREAD_ID_KEY, JsonPrimitive(sessionId))
                put("name", JsonPrimitive(title))
            },
        )
    }

    suspend fun listMessages(sessionId: String): List<OpenCodeMessage> {
        val history = historyBackfill.listMessages(sessionId)
        if (activeTurnId(sessionId) == null && history.hasUnsettledCodexTools()) {
            reconcileIdle(sessionId, expected = null)
            return messageStore.list(sessionId)
        }
        return history
    }

    internal suspend fun reconcileIdle(
        sessionId: String,
        expected: String?,
        graceMillis: Long = 0,
    ): Boolean {
        val idle =
            confirmCodexIdle(
                expected = expected,
                current = { activeTurnId(sessionId) },
                readThread = { readThread(sessionId) },
                graceMillis = graceMillis,
            )
        return idle && settleIdle(sessionId, expected)
    }

    // Serialize the final ownership check and event with turn/started. Never take this
    // lock across thread/read, which needs the same notification reader to make progress.
    @Synchronized
    private fun settleIdle(
        sessionId: String,
        expected: String?,
    ): Boolean {
        if (activeTurnId(sessionId) != expected) return false
        if (expected != null) {
            sessionsWithTurnInFlight.remove(sessionId, expected)
            itemParser.forgetTurn(expected)
            refreshForegroundNeed()
        }
        messageStore.settleRunningTools(sessionId, "Codex stopped before reporting a tool result")
        if (expected != null) {
            messageStore.flush()
            events.tryEmit(OpenCodeEvent.SessionIdle(sessionId))
        }
        return true
    }

    /** What the app already holds for [sessionId], without asking the app-server for older history. */
    fun storedMessages(sessionId: String): List<OpenCodeMessage> = messageStore.list(sessionId)

    suspend fun deleteSession(sessionId: String): Boolean =
        runCatching {
            call("thread/delete", buildJsonObject { put(THREAD_ID_KEY, JsonPrimitive(sessionId)) })
            messageStore.remove(sessionId)
            usage.remove(sessionId)
            historyBackfill.forget(sessionId)
            true
        }.getOrDefault(false)

    suspend fun archiveSession(sessionId: String): OpenCodeSession {
        call("thread/archive", buildJsonObject { put(THREAD_ID_KEY, JsonPrimitive(sessionId)) })
        return session(sessionId)
    }

    /** Archived threads, read page by page; see [codexArchivedThreads]. */
    suspend fun listArchivedSessions(): List<OpenCodeSession> {
        val active = listSessions().mapTo(HashSet()) { it.id }
        return codexArchivedThreads(active) { params -> call("thread/list", params) }.map(::threadToSession)
    }

    suspend fun unarchiveSession(sessionId: String): OpenCodeSession {
        val result = call("thread/unarchive", buildJsonObject { put(THREAD_ID_KEY, JsonPrimitive(sessionId)) })
        return result[THREAD_KEY]?.jsonObject?.let(::threadToSession) ?: session(sessionId)
    }

    /**
     * Starts a turn. Image [attachments] are carried as Codex `image` inputs, an inline base64
     * `data:` URL per the app-server's `UserInput` schema (see [codexTurnInput]): the app-server
     * rejects remote HTTP(S) image URLs, and `UserInput` has no document/file variant, so any
     * non-image attachment is left out rather than sent in a shape Codex would reject.
     *
     * The prompt is not recorded locally the way [ClaudeCodeRuntime.recordUserMessage] does: unlike
     * Claude Code's stream, Codex's own `item/started`/`item/completed` echo the prompt straight
     * back as a `userMessage` item (see [CodexItemParser.handleUserMessage] and the fixture in
     * `CodexItemParserTest`), so recording it here too showed the user's own message twice.
     *
     * Any history backfill for this thread is awaited first: the live turn's own notifications start
     * arriving as soon as `turn/start` is accepted, so the older transcript must already be in the
     * store or it would never be shown. A failed backfill is logged and does not block the send, and
     * one that takes too long is left behind: that turn starts without the older transcript.
     */
    suspend fun send(
        sessionId: String,
        prompt: String,
        model: String?,
        effort: String? = null,
        serviceTier: String? = null,
        attachments: List<PromptAttachment> = emptyList(),
    ) {
        val params = codexTurnStartParams(sessionId, prompt, model, effort, serviceTier, attachments)
        awaitHistoryBackfill(sessionId)
        startTurn(sessionId) {
            val current = ensureServerProcess()
            current.loadedThreads.withTurnLock(sessionId) {
                current.ensureThreadLoaded(sessionId)
                val result = current.client.call("turn/start", params)
                val turn = (result["turn"] as? JsonObject)?.string("id")
                val effective = current.loadedThreads.acceptedModel(sessionId, model)
                if (turn != null && effective != null) usage.model(sessionId, turn, effective)
                result
            }
        }
    }

    // Completion can already have arrived when the RPC caller resumes. Only the
    // notification stream owns the turn id, even when the response also contains one.
    internal suspend fun startTurn(
        sessionId: String,
        request: suspend () -> JsonObject,
    ) {
        runCatching { request() }.onFailure { error ->
            events.tryEmit(OpenCodeEvent.SessionError(sessionId, error.message))
            events.tryEmit(OpenCodeEvent.SessionIdle(sessionId))
        }
    }

    /**
     * Fetches this thread's older history before [send] starts a turn, if it was not fetched when the
     * chat opened. Failures are swallowed (and logged), and the wait is bounded, so a broken or
     * unanswered history read does not stop the prompt itself; cancellation is not a failure and is
     * rethrown.
     */
    private suspend fun awaitHistoryBackfill(sessionId: String) {
        try {
            historyBackfill.awaitBeforeSend(sessionId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Log.w(TAG, "Could not backfill Codex history before sending for $sessionId", error)
        }
    }

    fun activeTurnId(sessionId: String): String? = sessionsWithTurnInFlight[sessionId]

    /** Whether any Codex turn is running, scheduled ones included, before its sign-in is swapped (#877). */
    fun hasTurnInFlight(): Boolean = sessionsWithTurnInFlight.isNotEmpty()

    suspend fun steer(
        sessionId: String,
        turnId: String,
        prompt: String,
        attachments: List<PromptAttachment>,
    ) {
        // Do not emit SessionIdle on failure. The original turn can still be working.
        call("turn/steer", codexSteerParams(sessionId, turnId, prompt, attachments))
    }

    /**
     * Interrupts the turn running in [sessionId]. Codex's `turn/interrupt` needs the turn id as well
     * as the thread id (a request with the thread id alone is rejected), so the id from `turn/started`
     * for this thread is sent with it. With no turn in flight there is nothing to stop, and
     * a rejected request is logged and reported as false rather than read as a stop.
     */
    suspend fun abort(sessionId: String): Boolean {
        val turnId = sessionsWithTurnInFlight[sessionId]
        if (turnId == null) {
            Log.w(TAG, "No Codex turn in flight to interrupt for $sessionId")
            return false
        }
        return runCatching {
            call("turn/interrupt", codexTurnInterruptParams(sessionId, turnId))
            true
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            Log.w(TAG, "Codex rejected turn/interrupt for $sessionId (turn $turnId)", error)
            false
        }
    }

    /** Answers an approval request raised by [handleServerRequest], by this app's own request id. */
    suspend fun respondToPermission(
        permissionId: String,
        response: PermissionResponse,
        remember: Boolean,
    ): Boolean {
        val pending = pendingApprovals[permissionId] ?: return false
        val server = server ?: return false
        val payload =
            if (pending.kind == ApprovalKind.PERMISSIONS) {
                CodexItemParser.permissionsApprovalResponse(
                    requestedPermissions = pending.requestedPermissions ?: JsonObject(emptyMap()),
                    response = response,
                    remember = remember,
                )
            } else {
                val decision =
                    when {
                        response == PermissionResponse.REJECT -> "decline"
                        response == PermissionResponse.ALWAYS || remember -> "acceptForSession"
                        else -> "accept"
                    }
                buildJsonObject { put("decision", JsonPrimitive(decision)) }
            }
        val result = runCatching { server.client.respond(pending.rpcId, payload) }
        result.exceptionOrNull()?.let { error ->
            if (error is CancellationException) throw error
            return false
        }
        if (pendingApprovals.remove(permissionId, pending)) {
            events.tryEmit(OpenCodeEvent.PermissionReplied(pending.sessionId, permissionId))
        }
        return true
    }

    /** Answers an `item/tool/requestUserInput` request raised by [handleServerRequest]. */
    suspend fun answerQuestion(
        requestId: String,
        answers: List<List<String>>,
    ): Boolean {
        val pending = pendingQuestions[requestId] ?: return false
        val server = server ?: return false
        val payload = CodexItemParser.toolUserInputResponse(pending.questionIds, answers)
        val result = runCatching { server.client.respond(pending.rpcId, payload) }
        result.exceptionOrNull()?.let { error ->
            if (error is CancellationException) throw error
            return false
        }
        if (pendingQuestions.remove(requestId, pending)) {
            events.tryEmit(OpenCodeEvent.QuestionReplied(pending.sessionId, requestId))
        }
        return true
    }

    /** Declines an `item/tool/requestUserInput` request by replying with an empty answers map. */
    suspend fun rejectQuestion(requestId: String): Boolean {
        val pending = pendingQuestions[requestId] ?: return false
        val server = server ?: return false
        val payload = buildJsonObject { put("answers", JsonObject(emptyMap())) }
        val result = runCatching { server.client.respond(pending.rpcId, payload) }
        result.exceptionOrNull()?.let { error ->
            if (error is CancellationException) throw error
            return false
        }
        if (pendingQuestions.remove(requestId, pending)) {
            events.tryEmit(OpenCodeEvent.QuestionReplied(pending.sessionId, requestId))
        }
        return true
    }

    /** Questions still waiting on the live app-server process, so a reopened chat can recover them. */
    fun pendingQuestions(): List<QuestionRequest> {
        if (server?.process?.isAlive != true) return emptyList()
        return pendingQuestions.values.map { it.request } + elicitations.pending()
    }

    fun stopAll() {
        scope.launch { stopServer() }
    }

    /**
     * Stops the app-server, then runs [removal], which deletes the binaries it runs from (#602). The
     * cached version is dropped either way, so the next read asks the sandbox again.
     */
    suspend fun uninstall(removal: () -> Unit) {
        stopServer()
        try {
            removal()
        } finally {
            cachedVersion = null
        }
    }

    private suspend fun stopServer() = serverLock.withLock { stopServerLocked() }

    /** Assumes [serverLock] is already held - [ensureServer] calls this directly to avoid deadlocking on its own lock. */
    private fun stopServerLocked() {
        server?.let { current ->
            current.readerJob.cancel()
            if (current.process.isAlive) current.process.destroyForcibly()
            // Unlike onServerEnded's crash path, a deliberate stop skips launchCodexReaderLoop's
            // onEnded entirely (see its own doc comment), so nothing else fails a call left
            // suspended in CodexJsonRpcClient.pending - without this, a coroutine awaiting a reply
            // mid-stop (e.g. abort()'s turn/interrupt racing logout()) would hang forever instead of
            // failing.
            current.client.failPending(IllegalStateException("Codex was stopped"))
            // A deliberate stop (sign-out, API-key sign-in, disconnect) ends whatever the process
            // was doing just as a crash does, so it has to settle the same state - otherwise a turn
            // or sign-in it cut short kept needsForeground true, and CodexKeepAliveService and its
            // notification stayed up until the process died.
            settleServerGone(messages.stopped)
        }
        server = null
    }

    /**
     * A new app-server process (after the app restarts, or after the previous one died) only knows
     * a thread from its rollout on disk and answers `turn/start` on it with "thread not found"
     * until the thread is loaded with `thread/resume`.
     */
    private suspend fun ServerProcess.ensureThreadLoaded(threadId: String) {
        if (!loadedThreads.needsResume(threadId)) return
        val result = client.call("thread/resume", codexThreadResumeParams(threadId))
        loadedThreads.markLoaded(threadId, result)
    }

    private suspend fun call(
        method: String,
        params: JsonElement? = null,
    ): JsonObject = ensureServer().call(method, params)

    private suspend fun ensureServer(): CodexJsonRpcClient = ensureServerProcess().client

    private suspend fun ensureServerProcess(): ServerProcess =
        serverLock.withLock {
            val existing = server
            if (existing != null && existing.process.isAlive) return existing

            val runtime = installedRuntimeProvider() ?: error(messages.runtimeMissing)
            require(CodexInstaller.isInstalledIn(runtime.rootfs)) { messages.notInstalled }

            val stderrLog = agentStderrLog(runtimeDirectory, "codex-stderr.log")
            val process =
                buildCodexProcess(runtime, CodexSandboxLauncher.appServerArguments)
                    .redirectError(ProcessBuilder.Redirect.appendTo(stderrLog))
                    .start()

            lateinit var client: CodexJsonRpcClient
            client =
                CodexJsonRpcClient(
                    output = process.outputStream,
                    onNotification = ::handleNotification,
                    onServerRequest = { id, method, params -> handleServerRequest(client, id, method, params) },
                )
            val readerJob =
                launchCodexReaderLoop(
                    scope = scope,
                    lines = process.inputStream.bufferedReader().lineSequence(),
                    client = client,
                    onEnded = { failure -> onServerEnded(process, client, failure) },
                )
            val created = ServerProcess(process, client, readerJob)
            server = created
            runCatching {
                client.call(
                    "initialize",
                    buildJsonObject {
                        put(
                            "clientInfo",
                            buildJsonObject {
                                put("name", JsonPrimitive("and-code"))
                                put("title", JsonPrimitive("AndCode"))
                                put("version", JsonPrimitive(version() ?: "0"))
                            },
                        )
                    },
                )
            }.onFailure {
                stopServerLocked()
                throw it
            }
            created
        }

    private fun onServerEnded(
        process: Process,
        client: CodexJsonRpcClient,
        failure: Throwable?,
    ) {
        val error = messages.processExited(runCatching { process.exitValue() }.getOrNull(), failure?.message)
        client.failPending(failure ?: IllegalStateException(error))
        // This only runs for a process that ended on its own (launchCodexReaderLoop skips onEnded
        // for a deliberate stop), so any session still marked in-flight here had a turn genuinely
        // cut short - the same "settle what a dead process left running" step ClaudeCodeRuntime
        // takes, needed because turn/start itself already returned before the actual work streamed
        // in via later notifications.
        settleServerGone(error)
        scope.launch {
            serverLock.withLock {
                if (server?.process === process) server = null
            }
        }
    }

    /** Settles everything that was waiting on an app-server that is no longer running. */
    @Synchronized
    private fun settleServerGone(error: String) {
        elicitations.clear()
        sessionsWithTurnInFlight.toMap().forEach { (sessionId, turnId) ->
            sessionsWithTurnInFlight -= sessionId
            itemParser.forgetTurn(turnId)
            messageStore.settleRunningTools(sessionId, error)
                .flatMap { it.parts }
                .filter { it.type == "tool" }
                .forEach { part -> events.tryEmit(OpenCodeEvent.MessagePartUpdated(part)) }
            events.tryEmit(OpenCodeEvent.SessionError(sessionId, error))
            events.tryEmit(OpenCodeEvent.SessionIdle(sessionId))
        }
        // Every pending approval/question was waiting on a reply from this process: its rpcId means
        // nothing to a server that isn't running any more. Clear both maps and tell listeners to
        // drop any open cards or notifications.
        pendingApprovals.toMap().forEach { (requestId, pending) ->
            if (pendingApprovals.remove(requestId) != null) {
                events.tryEmit(OpenCodeEvent.PermissionReplied(pending.sessionId, requestId))
            }
        }
        pendingQuestions.toMap().forEach { (requestId, pending) ->
            if (pendingQuestions.remove(requestId) != null) {
                events.tryEmit(OpenCodeEvent.QuestionReplied(pending.sessionId, requestId))
            }
        }
        // A sign-in that was waiting on this process can no longer complete.
        logins.abandon()
        refreshForegroundNeed()
    }

    internal fun handleNotification(
        method: String,
        params: JsonElement?,
    ) {
        val body = params as? JsonObject ?: return
        when (method) {
            LOGIN_COMPLETED_METHOD -> {
                logins.onCompleted(body)
                refreshForegroundNeed()
            }
            RATE_LIMITS_UPDATED_METHOD -> {
                CodexRateLimits.parse(body)?.let { mutableRateLimits.value = it }
            }
            "thread/tokenUsage/updated" -> {
                val session = body.string(THREAD_ID_KEY) ?: return
                val turn = body.string(CODEX_TURN_ID_KEY) ?: return
                val counts = body["tokenUsage"] as? JsonObject ?: return
                usage.record(session, turn, counts)
            }
            SERVER_REQUEST_RESOLVED_METHOD -> handleServerRequestResolved(body)
            else -> handleThreadNotification(method, body)
        }
    }

    @Synchronized
    private fun handleThreadNotification(
        method: String,
        body: JsonObject,
    ) {
        val sessionId = body.string(THREAD_ID_KEY) ?: return
        // Only the ordered notification reader starts a turn. The suspended turn/start
        // caller can resume after turn/completed and would otherwise resurrect that turn.
        if (method == "turn/started") {
            (body["turn"] as? JsonObject)?.string("id")?.let {
                sessionsWithTurnInFlight[sessionId] = it
                usage.started(sessionId, it)
            }
            refreshForegroundNeed()
        }
        if (method == "thread/status/changed" && codexThreadIsIdle(body["status"] as? JsonObject)) {
            val expected = activeTurnId(sessionId) ?: return
            scope.launch { reconcileIdle(sessionId, expected, graceMillis = 750) }
            return
        }
        val parsed = itemParser.handleNotification(sessionId, method, body)
        if (parsed.events.any { it is OpenCodeEvent.SessionIdle }) {
            // itemParser already forgets its own in-progress message when the notification body
            // carries a turnId, but a terminal error can arrive without one (TurnErrorNotification's
            // schema does not require it) - fall back to the turnId this runtime captured from
            // turn/started so the parser can release that turn too.
            val completedId = (body["turn"] as? JsonObject)?.string("id") ?: body.string(CODEX_TURN_ID_KEY)
            if (completedId == null) {
                sessionsWithTurnInFlight.remove(sessionId)?.let(itemParser::forgetTurn)
            } else if (!sessionsWithTurnInFlight.remove(sessionId, completedId) &&
                (activeTurnId(sessionId) != null || method == "turn/completed")
            ) {
                // A late completion must not settle a replacement or re-announce a repaired turn.
                return
            }
            refreshForegroundNeed()
        }
        parsed.messages.forEach { message -> messageStore.upsert(sessionId, message) }
        parsed.events.forEach(events::tryEmit)
        if (parsed.events.any { it is OpenCodeEvent.SessionIdle }) {
            messageStore.flush()
        } else if (parsed.messages.isNotEmpty() && checkpoint?.isActive != true) {
            // Coalesce bursts of deltas. The final flush is still immediate on idle.
            checkpoint =
                scope.launch {
                    delay(8_000)
                    messageStore.flush()
                }
        }
    }

    private fun handleServerRequest(
        client: CodexJsonRpcClient,
        id: JsonElement,
        method: String,
        params: JsonElement?,
    ) {
        val body = params as? JsonObject
        val sessionId = body?.string(THREAD_ID_KEY)
        if (method == CodexElicitations.METHOD) {
            if (!elicitations.receive(id, body) { response -> client.respond(id, response) }) {
                scope.launch { runCatching { client.respond(id, CodexElicitations.cancelled) } }
            }
            return
        }
        val approvalKind =
            when (method) {
                "item/commandExecution/requestApproval" -> ApprovalKind.COMMAND
                "item/fileChange/requestApproval" -> ApprovalKind.FILE_CHANGE
                "item/permissions/requestApproval" -> ApprovalKind.PERMISSIONS
                else -> null
            }
        // sessionId is derived from body?.string(...), so sessionId != null already implies body is
        // non-null; an explicit `body != null` check here was flagged as always true.
        if (approvalKind != null && sessionId != null) {
            emitApproval(id, sessionId, approvalKind, body)
            return
        }
        if (method == REQUEST_USER_INPUT_METHOD && sessionId != null && emitQuestion(id, sessionId, body)) {
            return
        }
        // Every unhandled server-initiated request reaches here: either a method with no UI wired up
        // yet (tool calls, ChatGPT token refresh), or a supported request missing a
        // field this app relies on (threadId, params, valid questions). Refusing loudly is safer than
        // silently hanging the server for a reply that will never come and leaving the turn stuck.
        val supported = approvalKind != null || method == REQUEST_USER_INPUT_METHOD
        val reason = if (supported) "Malformed $method request" else "Method not supported: $method"
        scope.launch { runCatching { client.respondError(id, -32601, reason) } }
    }

    private fun emitApproval(
        rpcId: JsonElement,
        sessionId: String,
        kind: ApprovalKind,
        body: JsonObject,
    ) {
        val requestId = "codex-approval-${rpcId.jsonPrimitive.contentOrNull ?: rpcId}"
        val requestedPermissions = if (kind == ApprovalKind.PERMISSIONS) body["permissions"] as? JsonObject else null
        pendingApprovals[requestId] = PendingApproval(rpcId, sessionId, kind, requestedPermissions)
        val request: PermissionRequest =
            when (kind) {
                ApprovalKind.COMMAND -> CodexItemParser.commandApprovalToPermissionRequest(sessionId, requestId, body)
                ApprovalKind.FILE_CHANGE -> CodexItemParser.fileChangeApprovalToPermissionRequest(sessionId, requestId, body)
                ApprovalKind.PERMISSIONS -> CodexItemParser.permissionsApprovalToPermissionRequest(sessionId, requestId, body)
            }
        events.tryEmit(OpenCodeEvent.PermissionAsked(request))
    }

    private fun emitQuestion(
        rpcId: JsonElement,
        sessionId: String,
        body: JsonObject,
    ): Boolean {
        val requestId = "codex-question-${rpcId.jsonPrimitive.contentOrNull ?: rpcId}"
        val parsed = CodexItemParser.toolUserInputToQuestionRequest(sessionId, requestId, body) ?: return false
        pendingQuestions[requestId] = PendingQuestion(rpcId, sessionId, parsed.questionIds, parsed.request)
        events.tryEmit(OpenCodeEvent.QuestionAsked(parsed.request))
        return true
    }

    private fun handleServerRequestResolved(body: JsonObject) {
        val threadId = body.string(THREAD_ID_KEY) ?: return
        val rpcId = body["requestId"] ?: return
        elicitations.resolve(threadId, rpcId)
        val approvalKey = "codex-approval-${(rpcId as? JsonPrimitive)?.contentOrNull ?: rpcId}"
        if (pendingApprovals.remove(approvalKey) != null) {
            events.tryEmit(OpenCodeEvent.PermissionReplied(threadId, approvalKey))
        }
        val questionKey = "codex-question-${(rpcId as? JsonPrimitive)?.contentOrNull ?: rpcId}"
        if (pendingQuestions.remove(questionKey) != null) {
            events.tryEmit(OpenCodeEvent.QuestionReplied(threadId, questionKey))
        }
    }

    private fun threadToSession(thread: JsonObject): OpenCodeSession {
        val id = thread.string("id") ?: error("Codex thread is missing an id")
        // Confirmed live (docs/CODEX.md): a real `thread/start` returned "createdAt": 1789837435 -
        // ten digits, i.e. Unix seconds - unlike every millisecond field this protocol names with an
        // explicit `Ms` suffix (`startedAtMs`, `completedAtMs`, `emittedAtMs`). Multiplying by 1000
        // here converts to the epoch-ms this app's OpenCodeTime expects everywhere else.
        val createdAt = (thread["createdAt"] as? JsonPrimitive)?.longOrNullCompat()?.times(1000) ?: System.currentTimeMillis()
        val updatedAt = (thread["updatedAt"] as? JsonPrimitive)?.longOrNullCompat()?.times(1000) ?: createdAt
        return OpenCodeSession(
            id = id,
            parentId = thread.string("parentThreadId")?.takeIf(String::isNotBlank),
            directory = thread.string("cwd"),
            title = codexThreadTitle(thread),
            time = OpenCodeTime(createdAt, updatedAt),
        )
    }

    private fun runCommand(
        command: String,
        timeoutSeconds: Long,
    ): LocalRuntimeCommandResult =
        LocalRuntimeCommandRunner(
            runtimeDirectory = runtimeDirectory,
            installedRuntimeProvider = installedRuntimeProvider,
            accessCoordinator = accessCoordinator,
            timeoutSeconds = timeoutSeconds,
        ).runShell(command, timeoutSeconds)

    private companion object {
        const val TAG = "CodexRuntime"
        const val LOGIN_COMPLETED_METHOD = "account/login/completed"
        const val RATE_LIMITS_READ_METHOD = "account/rateLimits/read"
        const val RATE_LIMITS_UPDATED_METHOD = "account/rateLimits/updated"
        const val HOOKS_LIST_TIMEOUT_MS = 15_000L
        const val REQUEST_USER_INPUT_METHOD = "item/tool/requestUserInput"
        const val SERVER_REQUEST_RESOLVED_METHOD = "serverRequest/resolved"
        const val MCP_TIMEOUT_SECONDS = 30L
        const val WORKSPACE_COMMAND_TIMEOUT_SECONDS = 60L

        fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        fun JsonPrimitive.longOrNullCompat(): Long? = runCatching { long }.getOrNull()
    }
}

internal val defaultCodexJson =
    Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

/**
 * The bare version from a `codex --version` line, which prints `codex-cli 0.155.1`.
 *
 * The product name is dropped because every place that shows the version already names the agent
 * (`Codex %1$s`), which otherwise read "Codex codex-cli 0.155.1".
 */
internal fun parseVersionLine(line: String): String = line.trim().removePrefix("codex-cli").trim()

/**
 * Whether an `account/read` result names an account. Signed out it is `{"account": null, ...}`, which
 * kotlinx.serialization decodes to [JsonNull] - a real element, not a missing key - so a plain `!= null`
 * check reported every signed-out install as signed in.
 */
internal fun hasSignedInAccount(accountRead: JsonObject): Boolean = accountRead["account"] is JsonObject

/** The explicit `effort` and `serviceTier` one turn is sent with. `effort` is null only when unknown. */
internal data class CodexTurnSettings(
    val effort: String?,
    val serviceTier: String,
)

/**
 * Resolves what one turn is sent with. The app-server applies `effort` and `serviceTier` to later
 * turns too, so an omitted value would inherit the previous turn's (the last model's effort, or a
 * fast tier left on after switching to a model without one). Every turn therefore states both:
 *
 * - [variant] (the chat's effort choice) wins; otherwise the model's own default effort. Omitted
 *   only when neither is known.
 * - [requestedTier] wins when set, including an explicit `"default"`; otherwise the model's default
 *   tier, and `"default"` (standard speed) when the model names none.
 *
 * A null [model] means the catalogue has no entry for the model, so there is no default to fall back
 * on: the tier is `"default"` and the effort is left to the request alone.
 */
internal fun resolveCodexTurnSettings(
    variant: String?,
    requestedTier: String?,
    model: OpenCodeModel?,
): CodexTurnSettings =
    CodexTurnSettings(
        effort = variant?.takeIf(String::isNotBlank) ?: model?.codexDefaultEffort?.takeIf(String::isNotBlank),
        serviceTier =
            requestedTier?.takeIf(String::isNotBlank)
                ?: model?.codexDefaultServiceTier?.takeIf(String::isNotBlank)
                ?: DEFAULT_SERVICE_TIER,
    )

/** The app-server's explicit "standard speed" tier, which turns off a fast tier left on earlier. */
internal const val DEFAULT_SERVICE_TIER = "default"

/**
 * The threads one app-server process has loaded, by `thread/start` or `thread/resume`. Each process
 * gets its own instance, so a restarted app-server starts with none.
 */
internal class CodexLoadedThreads {
    private val models = ConcurrentHashMap<String, String>()

    private val turnLocks = ConcurrentHashMap<String, Mutex>()

    // Completion can arrive before the turn/start caller resumes. Keep the next start on
    // this thread behind the previous model update, without blocking unrelated threads.
    suspend fun <T> withTurnLock(
        threadId: String,
        block: suspend () -> T,
    ): T = turnLocks.computeIfAbsent(threadId) { Mutex() }.withLock { block() }

    fun needsResume(threadId: String): Boolean = !models.containsKey(threadId)

    // Both thread/start and thread/resume report the configured model. An empty value
    // still denotes a loaded thread when an older server omits this field.
    fun markLoaded(
        threadId: String,
        result: JsonObject,
    ) {
        models[threadId] = (result["model"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    }

    // A successful turn/start override also applies to subsequent turns. Never send a
    // guessed default to the server just to fill in a reporting label.
    fun acceptedModel(
        threadId: String,
        requested: String?,
    ): String? {
        if (!requested.isNullOrBlank()) models.replace(threadId, requested)
        return requested?.takeIf(String::isNotBlank) ?: models[threadId]?.takeIf(String::isNotBlank)
    }
}

/** Most `thread/list` pages one archived list reads: the archive only grows, so the walk is bounded. */
private const val ARCHIVED_THREAD_MAX_PAGES = 20

/**
 * Archived threads across `thread/list` pages. Each page asks for `archived: true` and passes on the
 * previous page's `nextCursor`; the walk ends when there is no next cursor, when the same cursor comes
 * back, or after [maxPages] pages.
 *
 * A Codex too old to know the filter ignores it and answers with active threads, so any id in
 * [activeIds] is left out: listing a live chat as archived would be worse than an empty list. Such a
 * page also ends the walk. [activeIds] holds only the first page of active threads, so the later
 * pages of an unfiltered list would be active threads it does not know; a server that applies the
 * filter never puts an active thread on an archived page.
 */
internal suspend fun codexArchivedThreads(
    activeIds: Set<String>,
    maxPages: Int = ARCHIVED_THREAD_MAX_PAGES,
    listPage: suspend (JsonObject) -> JsonObject,
): List<JsonObject> {
    val threads = mutableListOf<JsonObject>()
    var cursor: String? = null
    var pages = 0
    while (pages < maxPages) {
        pages++
        val params =
            buildJsonObject {
                put("archived", JsonPrimitive(true))
                cursor?.let { put("cursor", JsonPrimitive(it)) }
            }
        val response = listPage(params)
        val page = (response["data"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        threads += page
        val filterIgnored = page.any { it.threadId() in activeIds }
        val next = (response["nextCursor"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        if (filterIgnored || next == null || next == cursor) break
        cursor = next
    }
    return threads
        .filterNot { it.threadId() in activeIds }
        .distinctBy { it.threadId() }
}

private fun JsonObject.threadId(): String? = (this["id"] as? JsonPrimitive)?.contentOrNull

/**
 * The chat title for a Codex thread. `name` is the title the user set with `thread/name/set`
 * ("Optional user-facing thread title" in the app-server schema), so it comes before `preview`,
 * which is usually the first user message.
 */
internal fun codexThreadTitle(thread: JsonObject): String =
    sequenceOf("name", "preview", "agentNickname")
        .mapNotNull { key -> (thread[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
        .firstOrNull()
        ?: DEFAULT_CODEX_THREAD_TITLE

private const val DEFAULT_CODEX_THREAD_TITLE = "Codex"

/**
 * The `thread/resume` params that load [threadId] into the running app-server. Its past turns are
 * left out of the response: the chat already renders them from its own message store.
 */
internal fun codexThreadResumeParams(threadId: String): JsonObject =
    buildJsonObject {
        put(THREAD_ID_KEY, JsonPrimitive(threadId))
        put("excludeTurns", JsonPrimitive(true))
    }

internal fun codexSteerParams(
    sessionId: String,
    turnId: String,
    prompt: String,
    attachments: List<PromptAttachment>,
): JsonObject =
    buildJsonObject {
        put(THREAD_ID_KEY, JsonPrimitive(sessionId))
        put("expectedTurnId", JsonPrimitive(turnId))
        put("input", codexTurnInput(prompt, attachments))
    }

/** The `turn/interrupt` params: Codex requires both the thread id and the id of the turn to stop. */
internal fun codexTurnInterruptParams(
    threadId: String,
    turnId: String,
): JsonObject =
    buildJsonObject {
        put(THREAD_ID_KEY, JsonPrimitive(threadId))
        put("turnId", JsonPrimitive(turnId))
    }

/**
 * The `turn/start` params for one prompt. [effort] and [serviceTier] are sent only when non-blank:
 * callers that want the explicit-every-turn behaviour resolve them with [resolveCodexTurnSettings]
 * first, so this builder just writes what it is given.
 */
internal fun codexTurnStartParams(
    sessionId: String,
    prompt: String,
    model: String?,
    effort: String?,
    serviceTier: String?,
    attachments: List<PromptAttachment>,
): JsonObject =
    buildJsonObject {
        put(THREAD_ID_KEY, JsonPrimitive(sessionId))
        put("input", codexTurnInput(prompt, attachments))
        model?.takeIf(String::isNotBlank)?.let { put("model", JsonPrimitive(it)) }
        effort?.takeIf(String::isNotBlank)?.let { put("effort", JsonPrimitive(it)) }
        serviceTier?.takeIf(String::isNotBlank)?.let { put("serviceTier", JsonPrimitive(it)) }
    }

/**
 * The `turn/start` `input` array for [prompt] plus any image [attachments].
 *
 * Codex's `UserInput` has no document/file variant, and its app-server explicitly rejects remote
 * HTTP(S) image URLs - only an inline `data:` URL or a `localImage` path is accepted - so only
 * image MIME attachments carried as base64 data URLs are forwarded. Anything else is left out rather
 * than sent in a shape Codex would reject; the app's `AttachmentImporter` always emits data URLs.
 * Verified against the v2 `UserInput` schema (`codex app-server generate-json-schema`), where the
 * app-server's `Image` variant serializes its URL as `url` under a `"type":"image"` tag.
 */
internal fun codexTurnInput(
    prompt: String,
    attachments: List<PromptAttachment>,
): JsonArray =
    buildJsonArray {
        add(
            buildJsonObject {
                put("type", JsonPrimitive("text"))
                put("text", JsonPrimitive(prompt))
            },
        )
        attachments.forEach { attachment ->
            if (attachment.mime.startsWith("image/") && attachment.url.startsWith("data:")) {
                add(
                    buildJsonObject {
                        put("type", JsonPrimitive("image"))
                        put("url", JsonPrimitive(attachment.url))
                    },
                )
            }
        }
    }
