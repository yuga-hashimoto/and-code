package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.runtime.SubscriptionRateLimit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Base64
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@Serializable
data class AntigravitySessionRecord(
    val appSessionId: String,
    val conversationId: String? = null,
    val workspace: String,
    val lastStep: Long = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
    /** Null until the user picks one; a null model omits `--model`/`--effort` and lets agy decide. */
    val model: String? = null,
    val variant: String? = null,
    val permissionMode: String = AntigravityPermissionMode.DEFAULT.cliValue,
    /**
     * The chat's name in the drawer, or null while it has never been named.
     *
     * The CLI does not name its conversations, so this is the app's own - null is what tells
     * [AntigravityTarget] a session is still unnamed and its first prompt should name it.
     */
    val title: String? = null,
    /** Hidden from the drawer without deleting the transcript, like the OpenCode server's archive. */
    val archived: Boolean = false,
    /** When [archived] was last set; null for chats archived before it was kept. */
    val archivedAt: Long? = null,
)

class AntigravityRuntime(
    internal val runtimeDirectory: File,
    private val installedRuntimeProvider: () -> LocalRuntimeInstaller.InstalledRuntime?,
    private val githubToken: () -> String? = { null },
) {
    private val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 128)
    private val json =
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }
    private val recordsFile = File(runtimeDirectory, "antigravity-sessions.json")
    private val messagesFile = File(runtimeDirectory, "antigravity-messages.json")

    // Insertion-ordered (the drawer follows creation order) and safe for the concurrent sessions
    // that now run in parallel; every iteration holds the map monitor explicitly.
    private val records = Collections.synchronizedMap(linkedMapOf<String, AntigravitySessionRecord>())
    private val messageStore = AntigravityMessageStore(messagesFile, json)
    private val processes = ConcurrentHashMap<String, Process>()

    /**
     * Transcript tailers of running subagent cards, by part id. A subagent outlives the one-shot
     * `agy` process that launched it, so the card is kept current by watching the child's own
     * transcript rather than by the turn's stream. The session id is kept to cancel on [remove].
     */
    private val subagentTails = ConcurrentHashMap<String, Pair<String, Job>>()

    /**
     * Card updates that arrived before the turn's message was stored (a child can finish before its
     * parent's turn does); [send] applies them when it stores that message.
     */
    private val pendingSubagentParts = ConcurrentHashMap<String, OpenCodePart>()
    private val subagentLock = Any()

    /**
     * One lock per session, so a waiting send for a chat does not serialize other chats.
     *
     * See [withSessionLock] for why a second send for the same session has to wait rather than kill
     * the running turn.
     */
    private val sessionLocks = ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock>()

    /** See [AntigravityAbortTracker] for why an intentional kill must not be reported as a crash. */
    private val abortTracker = AntigravityAbortTracker()

    @Volatile private var cachedVersion: String? = null

    @Volatile private var cachedModels: List<AntigravityModels.Entry>? = null
    private val adapter = AntigravityTranscriptAdapter(json)
    private val authCoordinator = AntigravityAuthCoordinator(runtimeDirectory, installedRuntimeProvider, githubToken)
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableRateLimits = MutableStateFlow<SubscriptionRateLimit?>(null)
    val rateLimits: StateFlow<SubscriptionRateLimit?> = mutableRateLimits.asStateFlow()

    init {
        load()
    }

    fun events(): Flow<OpenCodeEvent> = events

    fun auth() = authCoordinator

    fun isInstalled(): Boolean =
        installedRuntimeProvider()?.let { runtime ->
            (runtime.antigravityRootfs ?: runtime.rootfs).resolve("usr/local/bin/agy").canExecute()
        } == true

    /** The rootfs `mcp_config.json` and other guest-side files live in, or null when not installed. */
    fun currentRootfs(): File? = installedRuntimeProvider()?.let { it.antigravityRootfs ?: it.rootfs }

    /**
     * The installed version, without launching the CLI.
     *
     * `agy --version` is not a cheap probe: it boots the whole bundled language server before it
     * prints anything, and on device it took over a minute and overlapped the `models` call that the
     * model picker actually needs. [AntigravityInstaller] verifies the release's SHA-256 and records
     * what it wrote, so the marker it leaves answers the same question at no cost.
     *
     * A sandbox provisioned before the marker existed falls back to [AntigravityManifest.VERSION] —
     * the previous assumption, and the only one available for an install whose version was never
     * written down. Whether the CLI *works* is answered by [models], which the app runs anyway.
     */
    fun version(): String? =
        currentRootfs()
            ?.takeIf { isInstalled() }
            ?.let { rootfs -> AntigravityInstaller.installedVersion(rootfs) ?: AntigravityManifest.VERSION }

    /** Kept for call sites that invalidate health after an install or update; see [version]. */
    fun invalidateVersion() {
        cachedVersion = null
    }

    /**
     * Runs [script] in the sandbox with the workspace mounted, and returns its output.
     *
     * The CLI has no git protocol, but the Debian rootfs already contains `git`, so the workspace's
     * VCS state is read from the sandbox instead. A non-zero exit yields null rather than an error:
     * every caller has a sensible empty answer, and a workspace that is not a git repository is
     * normal, not a failure.
     */
    fun runInWorkspace(
        directory: String,
        script: String,
        timeoutSeconds: Long = WORKSPACE_COMMAND_TIMEOUT_SECONDS,
    ): String? {
        val runtime = installedRuntimeProvider() ?: return null
        val outputFile =
            runCatching {
                File.createTempFile("antigravity-cmd-", ".log", File(runtimeDirectory, "logs").apply { mkdirs() })
            }.getOrNull() ?: return null
        return try {
            val process =
                runCatching {
                    ProcessBuilder(
                        AntigravitySandboxLauncher.shellCommand(
                            runtime = runtime,
                            workspaceHostDir = File(runtimeDirectory, "workspace").apply { mkdirs() }.absolutePath,
                            workingDirectory = directory.ifBlank { "/workspace" },
                            script = script,
                        ),
                    ).directory(runtimeDirectory)
                        .redirectErrorStream(false)
                        .redirectOutput(ProcessBuilder.Redirect.to(outputFile))
                        .apply {
                            environment().clear()
                            environment().putAll(
                                AntigravitySandboxLauncher.environment(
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
     * The models the signed-in account can use, from `agy models` (cached until [invalidateModels]).
     *
     * Runs a one-shot `agy models` the first time this is called after sign-in; a failure (not
     * signed in yet, network error) returns an empty list rather than throwing, which
     * [AntigravityModels.catalog] turns into the same single placeholder model shown before this
     * existed.
     */
    fun models(): List<AntigravityModels.Entry> =
        cachedModels ?: runCatching {
            val runtime = installedRuntimeProvider() ?: return@runCatching emptyList()
            val workspace = File(runtimeDirectory, "workspace").apply { mkdirs() }
            AntigravityProcessGate.exclusive {
                val stderrLog = File(runtimeDirectory, "logs/agy-stderr.log").also { it.parentFile?.mkdirs() }
                val result =
                    with(AntigravityProcessGate) {
                        ProcessBuilder(AntigravitySandboxLauncher.command(runtime, workspace.absolutePath, listOf("models"), false))
                            // `agy models` prints its progress to stderr. Merging it into stdout put
                            // "Fetching available models..." through the model parser as a model;
                            // the CLI's diagnostics go to the same log a send uses instead.
                            .redirectError(ProcessBuilder.Redirect.appendTo(stderrLog))
                            .withoutStdin()
                            .apply {
                                environment().putAll(
                                    AntigravitySandboxLauncher.environment(
                                        runtime,
                                        File(runtimeDirectory, "proot-tmp").apply { mkdirs() },
                                        githubToken(),
                                    ),
                                )
                            }
                            .start()
                    }
                val output = AntigravityProcessGate.readWithTimeout(result, MODELS_READ_TIMEOUT_MS)
                if (output == null || !result.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    terminate(result)
                    return@exclusive emptyList()
                }
                if (result.exitValue() != 0) emptyList() else AntigravityModels.parse(output)
            }.orEmpty()
        }.getOrDefault(emptyList())
            // Only a real answer is cached. An empty result means the call failed - not signed in
            // yet, contended, timed out - and caching that would be permanent: `cachedModels` is
            // non-null from then on, so the elvis above never retries and the picker is stuck
            // showing the placeholder model forever, which is exactly what happened on device.
            .also { if (it.isNotEmpty()) cachedModels = it }

    /** Clears the cached model list; called after sign-in and sign-out so a switched account is picked up. */
    fun invalidateModels() {
        cachedModels = null
        mutableRateLimits.value = null
    }

    /**
     * Fetches the current quota snapshot via `agy --output-format json --print /usage`.
     *
     * Runs under [AntigravityProcessGate.exclusive] so its own startup never overlaps another
     * launch's vulnerable window. It may run while a chat turn is already streaming; a busy gate
     * makes it skip rather than block the caller.
     */
    suspend fun refreshRateLimits() {
        withContext(Dispatchers.IO) {
            if (!isInstalled()) return@withContext
            val runtime = installedRuntimeProvider() ?: return@withContext
            val workspace = File(runtimeDirectory, "workspace").apply { mkdirs() }
            runCatching {
                AntigravityProcessGate.exclusive {
                    val process =
                        with(AntigravityProcessGate) {
                            ProcessBuilder(
                                AntigravitySandboxLauncher.command(
                                    runtime,
                                    workspace.absolutePath,
                                    listOf("--output-format", "json", "--print", "/usage"),
                                    false,
                                ),
                            )
                                .redirectErrorStream(false)
                                .withoutStdin()
                                .apply {
                                    environment().putAll(
                                        AntigravitySandboxLauncher.environment(
                                            runtime,
                                            File(runtimeDirectory, "proot-tmp").apply { mkdirs() },
                                            githubToken(),
                                        ),
                                    )
                                }
                                .start()
                        }
                    val output = AntigravityProcessGate.readWithTimeout(process, USAGE_READ_TIMEOUT_MS)
                    if (output == null || !process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                        terminate(process)
                        return@exclusive null
                    }
                    if (process.exitValue() != 0) null else AntigravityRateLimits.parse(output)
                }?.let { parsed -> mutableRateLimits.value = parsed }
            }
        }
    }

    suspend fun send(
        sessionId: String,
        workspace: String,
        prompt: String,
        conversationId: String?,
        model: String? = null,
        variant: String? = null,
        permissionMode: AntigravityPermissionMode = AntigravityPermissionMode.DEFAULT,
        attachments: List<PromptAttachment> = emptyList(),
    ): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val runtime = installedRuntimeProvider() ?: error("Linux environment is not installed")
                require(isInstalled()) { "Antigravity is not installed" }
                val workspaceHostDir = File(runtimeDirectory, "workspace").apply { mkdirs() }
                val rootfs = runtime.antigravityRootfs ?: runtime.rootfs
                val workingDirectory = AntigravitySandboxLauncher.resolveWorkingDirectory(rootfs, workspaceHostDir, workspace)
                AntigravityGuestSettings.repair(runtime, workingDirectory)
                // A send for a session whose turn is still running waits here instead of killing it.
                // The app normally queues (RuntimeCapabilities.forcesQueue), but the chat's own
                // isRunning can be stale - a chat opened mid-turn used to look idle and send straight
                // through - and terminating the in-flight one-shot process there discarded the turn
                // the user was watching with no reply at all. Different sessions still run
                // concurrently; only this session's next turn waits.
                withSessionLock(sessionId) {
                    // Read under the lock: the previous turn persists the conversation id it
                    // discovered before releasing the lock, so a waiting send must not use the value
                    // it captured before the wait.
                    val effectiveConversationId = records[sessionId]?.conversationId ?: conversationId
                    // Also under the lock: attachment paths are keyed by lastStep, which only advances
                    // when the previous turn finishes. Preparing them before the wait would write this
                    // turn's files over the still-running turn's.
                    val promptArgument =
                        antigravityPromptArgument(
                            runtimeDirectory,
                            sessionId,
                            records[sessionId]?.lastStep ?: 0,
                            prompt,
                            attachments,
                        )
                    // PRoot/Android needs a short gap between agy launches while its shared guest state
                    // initializes. The old implementation held this gate until the whole response ended,
                    // which serialized unrelated sessions for minutes. Only the vulnerable startup window
                    // is shared; each session's already-started process can stream concurrently.
                    val args =
                        buildList {
                            add("--output-format")
                            add("stream-json")
                            if (effectiveConversationId != null) {
                                add("--conversation")
                                add(effectiveConversationId)
                            }
                            addAll(AntigravityModels.cliArgs(model, variant))
                            addAll(permissionMode.cliArgs)
                            add("--print")
                            add(promptArgument)
                        }
                    val stderrLog = File(runtimeDirectory, "logs/agy-stderr.log").also { it.parentFile?.mkdirs() }
                    val process =
                        AntigravityProcessGate.acquireThenRelease(PROCESS_STARTUP_GRACE_MS) {
                            ProcessBuilder(
                                AntigravitySandboxLauncher.command(
                                    runtime,
                                    workspaceHostDir.absolutePath,
                                    args,
                                    false,
                                    workingDirectory,
                                ),
                            )
                                .directory(runtimeDirectory)
                                // Diagnostics go to a log, not into stdout: a progress line on stderr would
                                // corrupt the NDJSON the parser reads line by line below.
                                .redirectError(ProcessBuilder.Redirect.appendTo(stderrLog)).apply {
                                    environment().putAll(
                                        AntigravitySandboxLauncher.environment(
                                            runtime,
                                            File(runtimeDirectory, "proot-tmp").apply { mkdirs() },
                                            githubToken(),
                                        ),
                                    )
                                }.start()
                                // Registered before the gate's startup grace begins, so abort() and
                                // abortAll() can still see (and stop) a turn during those seconds.
                                .also { processes[sessionId] = it }
                        } ?: error("Antigravity is busy and the turn could not be scheduled")
                    val parser = AntigravityStreamJsonParser(sessionId, json)
                    try {
                        val record0 = records[sessionId] ?: AntigravitySessionRecord(sessionId, null, workspace)
                        val turnNow = System.currentTimeMillis()
                        // The turn's wall clock keeps the id unique per send: lastStep only advances
                        // once the turn finishes (below), so a death in between - the app being killed
                        // mid-turn, a read error on the stream - would replay the same id on the next
                        // send. Two user rows sharing one id then crashed the chat's LazyColumn the
                        // moment that conversation was opened (issue #311).
                        val userId = "$sessionId-user-${record0.lastStep}-$turnNow"
                        // Persist the user turn before the stream starts. The chat redraws from
                        // listMessages the moment it sees SessionIdle, and the composer's optimistic
                        // bubble is replaced by that snapshot - so a user turn that only lands at the
                        // end of the send would vanish from the screen (and never reappear on a failed
                        // result, which persisted nothing for it).
                        messageStore.append(
                            sessionId,
                            OpenCodeMessage(
                                OpenCodeMessageInfo(userId, sessionId, "user", OpenCodeTime(turnNow, turnNow, turnNow)),
                                // A part without an id is dropped when the chat maps the transcript for
                                // display, so an id-less part is invisible however well the run went.
                                buildList {
                                    add(OpenCodePart(id = "$userId-text", type = "text", text = prompt))
                                    attachments.forEachIndexed { index, attachment ->
                                        add(
                                            OpenCodePart(
                                                id = "$userId-file-$index",
                                                sessionId = sessionId,
                                                messageId = userId,
                                                type = "file",
                                                filename = attachment.filename,
                                                mime = attachment.mime,
                                                url = attachment.url,
                                            ),
                                        )
                                    }
                                },
                            ),
                        )
                        persistMessages()
                        var discoveredConversationId: String? = null
                        var turnFinished = false
                        var turnError: String? = null
                        var finalText: String? = null
                        process.inputStream.bufferedReader().forEachLine { line ->
                            if (line.isBlank()) return@forEachLine
                            val parsed = parser.parse(line)
                            parsed.conversationId?.let { discoveredConversationId = it }
                            // Persist the assistant message before emitting its events. The chat's
                            // SessionIdle handler clears the live stream buffer and reloads the
                            // transcript with listMessages; if the turn is not on disk yet, that reload
                            // paints the previous turn and the just-streamed reply disappears - the
                            // one-turn lag seen on device. Claude Code avoids this by upserting before
                            // it emits, so the assistant reply (and its tool parts) land first here too.
                            parsed.messages.forEach { storeAssistant(sessionId, it, model) }
                            // A failed result stores no reply; keep the cards of any subagent it
                            // launched, before its SessionIdle makes the chat reload.
                            if (parsed.turnFinished && parsed.messages.isEmpty()) {
                                parser.interruptedMessage()?.let { storeAssistant(sessionId, it, model) }
                            }
                            parsed.subagentParts.forEach(::startSubagentTail)
                            parsed.events.forEach(events::tryEmit)
                            if (parsed.turnFinished) {
                                turnFinished = true
                                turnError = parsed.errorMessage
                                finalText = parsed.finalText
                            }
                        }
                        process.waitFor()
                        // Consumed unconditionally, even when the turn actually finished cleanly (an
                        // abort can race a completion that was already on its way): leaving the flag set
                        // would make an unrelated later crash on this same session silently swallowed as
                        // "clean idle" instead of surfacing as an error.
                        val wasKilledIntentionally = abortTracker.consumeIntentional(sessionId)
                        records[sessionId] =
                            record0.copy(
                                // Never invent a conversation id: --conversation must only be used with
                                // an id emitted by the official CLI, otherwise a cold resume can attach
                                // to an unrelated conversation. The id now comes straight from the stream's
                                // top-level conversation_id rather than being scraped out of the prose.
                                conversationId = discoveredConversationId ?: record0.conversationId,
                                updatedAt = System.currentTimeMillis(),
                                lastStep = record0.lastStep + 1,
                            )
                        persistRecords()
                        if (turnFinished) {
                            // On a failed result the parser already emitted SessionError then SessionIdle;
                            // the user turn is persisted above, and there is no assistant reply to add.
                            backgroundScope.launch { refreshRateLimits() }
                            return@runCatching finalText.orEmpty()
                        }
                        // Stopped or crashed before any result: same as a failed result above.
                        if (!turnFinished) parser.interruptedMessage()?.let { storeAssistant(sessionId, it, model) }
                        if (wasKilledIntentionally) {
                            // Killed on purpose by the stop button - not a crash. The process's exit
                            // code is 137 (SIGKILL) either way, so this flag is the only thing that
                            // tells the two apart; idle is the honest state.
                            events.tryEmit(OpenCodeEvent.SessionIdle(sessionId))
                            return@runCatching finalText.orEmpty()
                        }
                        // No result event arrived: the CLI died mid-turn. Surface that as an error unless it
                        // somehow exited cleanly, in which case idle is the honest state.
                        require(process.exitValue() == 0) { "agy exited with ${process.exitValue()}" }
                        events.tryEmit(OpenCodeEvent.SessionIdle(sessionId))
                        finalText.orEmpty()
                    } finally {
                        // A read/parse failure used to leave a live process and a stale map entry behind,
                        // which kept summarizeTitle() refusing forever once another session had one.
                        if (processes.remove(sessionId, process) && process.isAlive) {
                            runCatching { terminate(process) }
                        }
                    }
                }
            }.onFailure {
                events.tryEmit(OpenCodeEvent.SessionError(sessionId, it.message))
                events.tryEmit(OpenCodeEvent.SessionIdle(sessionId))
            }
        }

    fun abort(sessionId: String) {
        processes[sessionId]?.let { process ->
            // Marked before either the graceful ESC or the SIGKILL fallback below: whichever one
            // actually ends the process, the exit code should not be read as a crash by the send()
            // call still blocked reading its stdout. See AntigravityAbortTracker.
            abortTracker.markIntentional(sessionId)
            runCatching {
                process.outputStream.write(27)
                process.outputStream.flush()
            }
            Thread.sleep(2000)
            if (process.isAlive) terminate(process)
        }
    }

    /** The drawer's list: every chat that is not archived, optionally narrowed to one workspace. */
    fun listSessions(directory: String?): List<AntigravitySessionRecord> =
        synchronized(records) {
            records.values.filter {
                !it.archived && (directory == null || it.workspace == directory)
            }
        }

    /** A record by id whether archived or not, so reopening an archived chat still resolves. */
    fun findSession(sessionId: String): AntigravitySessionRecord? = records[sessionId]

    /** Every chat's workspace, archived ones included: the picker must keep offering folders whose chats were all archived. */
    fun workspacePaths(): List<String> = synchronized(records) { records.values.map { it.workspace }.distinct() }

    /** Marks a session archived; see [AntigravitySessionRecord.archived]. */
    fun archive(sessionId: String): AntigravitySessionRecord? {
        val archived =
            synchronized(records) {
                val record = records[sessionId] ?: return null
                if (record.archived) return record
                record.copy(archived = true, archivedAt = System.currentTimeMillis()).also { records[sessionId] = it }
            }
        persistRecords()
        return archived
    }

    /** Archived chats, the counterpart of [listSessions]. */
    fun listArchivedSessions(directory: String?): List<AntigravitySessionRecord> =
        synchronized(records) {
            records.values.filter {
                it.archived && (directory == null || it.workspace == directory)
            }
        }

    /** Brings an archived chat back to the drawer. */
    fun unarchive(sessionId: String): AntigravitySessionRecord? {
        val restored =
            synchronized(records) {
                val record = records[sessionId] ?: return null
                if (!record.archived) return record
                record.copy(archived = false, archivedAt = null).also { records[sessionId] = it }
            }
        persistRecords()
        return restored
    }

    fun listMessages(sessionId: String): List<OpenCodeMessage> =
        messageStore.list(sessionId).also { messages ->
            // A card still running when the app was last closed has no tailer in this process; without
            // one it would spin forever. startSubagentTail ignores a card that already has one.
            messages.forEach { message ->
                message.parts.filter(AntigravitySubagentTranscript::isRunning).forEach(::startSubagentTail)
            }
        }

    fun remove(sessionId: String): Boolean {
        abort(sessionId)
        val removed = records.remove(sessionId) != null
        subagentTails.values.filter { it.first == sessionId }.forEach { it.second.cancel() }
        synchronized(subagentLock) { pendingSubagentParts.values.removeIf { it.sessionId == sessionId } }
        messageStore.remove(sessionId)
        val safeSession = antigravitySessionDirectoryName(sessionId)
        File(runtimeDirectory, "workspace/$ATTACHMENT_DIRECTORY/$safeSession").deleteRecursively()
        File(runtimeDirectory, "workspace/$ANTIGRAVITY_PROMPTS_DIRECTORY/$safeSession").deleteRecursively()
        persistRecords()
        persistMessages()
        return removed
    }

    fun create(
        sessionId: String,
        workspace: String,
        title: String? = null,
        permissionMode: AntigravityPermissionMode = AntigravityPermissionMode.DEFAULT,
    ) {
        records[sessionId] =
            AntigravitySessionRecord(sessionId, null, workspace, title = title, permissionMode = permissionMode.cliValue)
        persistRecords()
    }

    /** Remembers the model/variant a session's next message should use. */
    fun setSessionModel(
        sessionId: String,
        model: String?,
        variant: String?,
    ) {
        val record = records[sessionId] ?: return
        records[sessionId] = record.copy(model = model, variant = variant)
        persistRecords()
    }

    /** Renames a session; see [AntigravitySessionRecord.title]. */
    fun setSessionTitle(
        sessionId: String,
        title: String,
    ) {
        val record = records[sessionId] ?: return
        records[sessionId] = record.copy(title = title, updatedAt = System.currentTimeMillis())
        persistRecords()
    }

    /**
     * Asks the model for a short name for a new chat, or null if it could not be produced.
     *
     * Mirrors [ClaudeCodeRuntime.summarizeTitle], with two differences the guest CLI forces. It runs
     * through [AntigravityProcessGate] and refuses while any send is in flight - a background naming
     * probe should never take capacity from a chat the user is watching. It picks the cheapest model
     * the account actually has from [models] rather than naming one, since `--model` only accepts a
     * slug the signed-in account can use. `plan` mode keeps a naming call from touching the workspace.
     */
    fun summarizeTitle(prompt: String): String? {
        if (processes.isNotEmpty()) return null
        val runtime = installedRuntimeProvider() ?: return null
        if (!isInstalled()) return null
        val entries = cachedModels.orEmpty()
        val cheapest = entries.firstOrNull { it.base.contains("flash") && it.variant == "low" } ?: entries.firstOrNull()
        val instruction =
            "Reply with a title of at most 6 words for a chat that starts with the following " +
                "message. Reply with the title only, no quotes, no punctuation at the end, in the " +
                "same language as the message.\n\n" + prompt.take(TITLE_PROMPT_LIMIT)
        val args =
            buildList {
                addAll(AntigravityModels.cliArgs(cheapest?.slug, null))
                addAll(AntigravityPermissionMode.PLAN.cliArgs)
                add("--print")
                add(instruction)
            }
        val output =
            AntigravityProcessGate.exclusive {
                val process =
                    runCatching {
                        with(AntigravityProcessGate) {
                            ProcessBuilder(
                                AntigravitySandboxLauncher.command(
                                    runtime,
                                    File(runtimeDirectory, "workspace").apply { mkdirs() }.absolutePath,
                                    args,
                                    false,
                                ),
                            )
                                .directory(runtimeDirectory)
                                .redirectErrorStream(false)
                                .withoutStdin()
                                .apply {
                                    environment().putAll(
                                        AntigravitySandboxLauncher.environment(
                                            runtime,
                                            File(runtimeDirectory, "proot-tmp").apply { mkdirs() },
                                            githubToken(),
                                        ),
                                    )
                                }
                                .start()
                        }
                    }.getOrNull() ?: return@exclusive null
                val text = AntigravityProcessGate.readWithTimeout(process, TITLE_READ_TIMEOUT_MS)
                if (text == null || !process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    terminate(process)
                    return@exclusive null
                }
                if (process.exitValue() != 0) null else text
            } ?: return null
        return output.lineSequence()
            .map { it.trim().trim('"', '\'', '。', '.') }
            .firstOrNull { it.isNotEmpty() }
            ?.take(TITLE_LENGTH)
    }

    /** Remembers the permission mode a session's next message should use. */
    fun setSessionMode(
        sessionId: String,
        mode: AntigravityPermissionMode,
    ) {
        val record = records[sessionId] ?: return
        records[sessionId] = record.copy(permissionMode = mode.cliValue)
        persistRecords()
    }

    fun abortAll() {
        processes.keys.toList().forEach(::abort)
    }

    fun respond(
        permissionId: String,
        response: com.yugahashimoto.andcode.runtime.PermissionResponse,
        remember: Boolean,
    ): Boolean = false

    fun answer(
        requestId: String,
        answers: List<List<String>>,
    ): Boolean = false

    /**
     * Serializes one session's sends without serializing different sessions.
     *
     * The launch gate only covers agy's startup window (see [AntigravityProcessGate]), so without
     * this a second send for the same chat would start a second guest process for a turn that is
     * still streaming. The wait is bounded; a turn that outlives it is reported as busy rather than
     * hanging the send forever. Declared inline so the caller's `return@runCatching` paths still
     * unwind through the unlock below.
     */
    private inline fun <T> withSessionLock(
        sessionId: String,
        block: () -> T,
    ): T {
        val created = java.util.concurrent.locks.ReentrantLock()
        val lock = sessionLocks.putIfAbsent(sessionId, created) ?: created
        if (!lock.tryLock(SESSION_LOCK_WAIT_MINUTES, java.util.concurrent.TimeUnit.MINUTES)) {
            error("Antigravity is busy with this chat")
        }
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    /** See [killProcessTree] for why a plain `destroy()`/`destroyForcibly()` is not enough. */
    private fun terminate(process: Process) {
        killProcessTree(process)
        if (process.isAlive) process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun startSubagentTail(part: OpenCodePart) {
        val partId = part.id ?: return
        val sessionId = part.sessionId ?: return
        val logUri = AntigravitySubagentTranscript.logUri(part) ?: return
        val job = backgroundScope.launch(start = CoroutineStart.LAZY) { tailSubagent(sessionId, part, logUri) }
        if (subagentTails.putIfAbsent(partId, sessionId to job) != null) {
            job.cancel()
            return
        }
        job.invokeOnCompletion { subagentTails.remove(partId, sessionId to job) }
        job.start()
    }

    /**
     * Follows one child's transcript until the child is done (see [AntigravitySubagentTranscript.parse])
     * and keeps its card current. The file is only re-read when its size or mtime moves, so an idle
     * child costs a stat per second.
     *
     * A child that goes quiet is settled once the parent's process has exited as well: while the
     * parent still runs it may be waiting on the child, so quiet is not proof of anything. By then
     * nothing will report the child's end any other way, so a transcript with content settles as
     * completed (its closing message was either missed or never sent), and one that never appeared
     * as an error.
     */
    private suspend fun tailSubagent(
        sessionId: String,
        launched: OpenCodePart,
        logUri: String,
    ) {
        var current = launched
        var lastSize = -1L
        var lastModified = -1L
        var lastGrowth = System.currentTimeMillis()
        var lastFlush = 0L
        while (currentCoroutineContext().isActive) {
            val now = System.currentTimeMillis()
            val file = currentRootfs()?.let { AntigravitySubagentTranscript.hostFile(it, logUri) }?.takeIf(File::isFile)
            if (file != null && (file.length() != lastSize || file.lastModified() != lastModified)) {
                lastSize = file.length()
                lastModified = file.lastModified()
                lastGrowth = now
                val snapshot =
                    AntigravitySubagentTranscript.parse(
                        AntigravitySubagentTranscript.readRecords(file, json),
                        launched.id.orEmpty(),
                        sessionId,
                    )
                val next = AntigravitySubagentTranscript.apply(current, snapshot, json)
                // The history file is rewritten whole, so a busy child flushes it every few seconds
                // rather than on each step.
                val flush = snapshot.finished || now - lastFlush >= SUBAGENT_FLUSH_INTERVAL_MS
                if (next != current) publishSubagent(sessionId, next, flush)
                current = next
                lastFlush = if (flush) now else lastFlush
                if (snapshot.finished) return
            } else if (now - lastGrowth >= SUBAGENT_QUIET_MS && !processes.containsKey(sessionId)) {
                publishSubagent(sessionId, AntigravitySubagentTranscript.settled(current, if (file != null) "completed" else "error"), true)
                return
            }
            delay(SUBAGENT_POLL_MS)
        }
    }

    /**
     * Stores one assistant message of a turn. Under the lock a tailer's update either sees this
     * message in the store or is applied here, never lost between the two.
     */
    private fun storeAssistant(
        sessionId: String,
        assistant: OpenCodeMessage,
        model: String?,
    ) {
        synchronized(subagentLock) {
            messageStore.append(
                sessionId,
                assistant.copy(
                    info = assistant.info.copy(model = model?.let { OpenCodeModelReference(AntigravityModels.PROVIDER_ID, it) }),
                    parts = assistant.parts.map { part -> part.id?.let(pendingSubagentParts::remove) ?: part },
                ),
            )
        }
        persistMessages()
    }

    private fun publishSubagent(
        sessionId: String,
        part: OpenCodePart,
        flush: Boolean,
    ) {
        val stored =
            synchronized(subagentLock) {
                messageStore.replacePart(sessionId, part).also { found ->
                    if (!found) part.id?.let { pendingSubagentParts[it] = part }
                }
            }
        if (stored && flush) persistMessages()
        events.tryEmit(OpenCodeEvent.MessagePartUpdated(part))
    }

    private companion object {
        const val SUBAGENT_POLL_MS = 1_000L
        const val SUBAGENT_FLUSH_INTERVAL_MS = 5_000L
        const val SUBAGENT_QUIET_MS = 60_000L
        val VERSION_PATTERN = Regex("\\b\\d+\\.\\d+\\.\\d+\\b")
        const val MODELS_READ_TIMEOUT_MS = 45_000L
        const val USAGE_READ_TIMEOUT_MS = 30_000L
        const val TITLE_READ_TIMEOUT_MS = 45_000L
        const val PROCESS_STARTUP_GRACE_MS = 2_500L
        const val SESSION_LOCK_WAIT_MINUTES = 30L
        const val WORKSPACE_COMMAND_TIMEOUT_SECONDS = 60L
        const val TITLE_PROMPT_LIMIT = 2_000
        const val TITLE_LENGTH = 40
    }

    private fun load() {
        runCatching {
            json.decodeFromString<List<AntigravitySessionRecord>>(
                recordsFile.readText(),
            ).forEach { records[it.appSessionId] = it }
        }
    }

    private fun persistRecords() {
        val snapshot = synchronized(records) { records.values.toList() }
        synchronized(recordsFile) {
            runCatching {
                recordsFile.parentFile?.mkdirs()
                writeAtomically(recordsFile, json.encodeToString(snapshot))
            }
        }
    }

    private fun persistMessages() {
        messageStore.flush()
    }
}

private fun writeAtomically(
    destination: File,
    content: String,
) {
    val temporary = File(destination.parentFile, ".${destination.name}.tmp")
    temporary.writeText(content)
    check(temporary.renameTo(destination)) { "Cannot replace ${destination.name}" }
}

/**
 * Materializes inline attachments in the shared workspace.
 *
 * Images and PDFs use agy's native `@path` context syntax, the non-interactive equivalent of
 * attaching a file in its TUI. Every other MIME type is written to the same directory and named by
 * a plain guest path in a sentence asking the agent to read it: `@` mentions are only understood for
 * types agy can ingest as model file parts, while its own file tools can read anything.
 */
internal fun prepareAntigravityPrompt(
    runtimeDirectory: File,
    sessionId: String,
    turn: Long,
    prompt: String,
    attachments: List<PromptAttachment>,
): String {
    if (attachments.isEmpty()) return prompt
    val safeSession = antigravitySessionDirectoryName(sessionId)
    val attachmentDir =
        File(runtimeDirectory, "workspace/$ATTACHMENT_DIRECTORY/$safeSession/$turn").apply {
            check(mkdirs() || isDirectory) { "Cannot create Antigravity attachment directory" }
        }
    val references =
        attachments.mapIndexed { index, attachment ->
            val marker = ";base64,"
            val encoded = attachment.url.substringAfter(marker, missingDelimiterValue = "")
            require(attachment.url.startsWith("data:") && encoded.isNotEmpty()) {
                "Antigravity requires an inline attachment"
            }
            require(encoded.length <= MAX_ANTIGRAVITY_ATTACHMENT_BASE64_CHARS) { "Antigravity attachment is too large" }
            val safeName = attachment.filename.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "attachment-$index" }
            val file = File(attachmentDir, "$index-$safeName")
            file.writeBytes(Base64.getDecoder().decode(encoded))
            val guestPath = "/workspace/$ATTACHMENT_DIRECTORY/$safeSession/$turn/${file.name}"
            if (attachment.mime.startsWith("image/") || attachment.mime == "application/pdf") {
                "@$guestPath"
            } else {
                "Read the attached file at $guestPath and use it as context for the message below."
            }
        }
    return (references + prompt).joinToString("\n")
}

private const val MAX_ANTIGRAVITY_ATTACHMENT_BASE64_CHARS = 34_952_536

/**
 * The value handed to `--print`: the prompt after its attachment references.
 *
 * An over-long prompt moves to a file first, so the `@path` references stay on the command line
 * where agy expands them and only the user's own text is read through the file.
 */
internal fun antigravityPromptArgument(
    runtimeDirectory: File,
    sessionId: String,
    turn: Long,
    prompt: String,
    attachments: List<PromptAttachment>,
): String =
    prepareAntigravityPrompt(
        runtimeDirectory,
        sessionId,
        turn,
        materializeAntigravityPrompt(runtimeDirectory, sessionId, prompt),
        attachments,
    )

/** Linux's per-argument limit is 128 KiB; leave headroom for the rest of the argv. */
internal const val MAX_ANTIGRAVITY_PROMPT_BYTES = 100_000

private const val ANTIGRAVITY_PROMPTS_DIRECTORY = ".andcode-prompts"

/**
 * A single path segment for a session id that cannot escape the directory it is joined onto.
 *
 * Ids can carry `/` or be exactly `..`; both are replaced rather than trusted as a path.
 */
internal fun antigravitySessionDirectoryName(sessionId: String): String {
    val sanitized = sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_")
    return sanitized.takeIf { it.isNotEmpty() && it != "." && it != ".." } ?: "_"
}

/**
 * Writes an over-limit prompt into the workspace and returns a short instruction naming it.
 *
 * The guest path is what agy can open; the host file lives under the mounted workspace so the agent
 * reads the same bytes the app would have passed as an argument. Chat history is unaffected: the
 * runtime persists the user's original prompt, not this pointer.
 */
internal fun materializeAntigravityPrompt(
    runtimeDirectory: File,
    sessionId: String,
    prompt: String,
): String {
    if (prompt.toByteArray(Charsets.UTF_8).size <= MAX_ANTIGRAVITY_PROMPT_BYTES) return prompt
    val safeSession = antigravitySessionDirectoryName(sessionId)
    val directory =
        File(runtimeDirectory, "workspace/$ANTIGRAVITY_PROMPTS_DIRECTORY/$safeSession").apply {
            check(mkdirs() || isDirectory) { "Cannot create Antigravity prompt directory" }
        }
    val file = File(directory, "${UUID.randomUUID()}.md")
    file.writeText(prompt, Charsets.UTF_8)
    val guestPath = "/workspace/$ANTIGRAVITY_PROMPTS_DIRECTORY/$safeSession/${file.name}"
    return "Read the entire file at $guestPath and treat its contents as the user's message."
}
