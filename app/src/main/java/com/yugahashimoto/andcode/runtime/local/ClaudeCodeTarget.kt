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
import com.yugahashimoto.andcode.core.api.OpenCodeSearchMatch
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeSkill
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.OpenCodeTodo
import com.yugahashimoto.andcode.core.api.OpenCodeVcsInfo
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.core.storage.DeviceStorage
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.ModStatusLine
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeCapabilities
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.SubscriptionRateLimit
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.runtime.isSystemWorkspacePath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File

/** Persisted alongside the session so a reopened chat keeps the permissions the user chose. */
@Serializable
private data class ClaudeSessionRecord(
    @SerialName("session") val session: OpenCodeSession,
    @SerialName("permissionMode") val permissionMode: String = ClaudePermissionMode.DEFAULT.cliValue,
    @SerialName("model") val model: String = ClaudeModels.DEFAULT_MODEL,
    @SerialName("effort") val effort: String? = null,
    /** Hidden from the drawer without deleting the transcript, like the OpenCode server's archive. */
    @SerialName("archived") val archived: Boolean = false,
    /** Which [SystemPromptPreset] this session's turns are sent with, or null for none. */
    @SerialName("promptId") val promptId: String? = null,
)

/** Exposes the Android-local Claude Code agent as a selectable runtime. */
class ClaudeCodeTarget(
    private val runtime: ClaudeCodeRuntime,
    private val messages: ClaudeMessages = ClaudeMessages,
    /**
     * Shared with every other agent that can carry a preset, so the user writes each one once.
     * Defaults to the runtime directory so tests and older call sites need not build one.
     */
    private val systemPrompts: SystemPromptStore =
        SystemPromptStore(File(runtime.runtimeDirectory, "claude-system-prompts.json")),
    /**
     * Opt-in gate for importing Claude Code sessions started in the terminal.
     *
     * Off by default: when false, [importTerminalSessions] returns immediately without scanning
     * Claude Code's transcript folders on disk.
     */
    private val terminalImportEnabled: () -> Boolean = { false },
) : RuntimeTarget, DeviceWorkspaceFileActions {
    override val id = LocalAgent.CLAUDE_CODE.targetId
    override val displayName = "Claude Code"
    override val agent = LocalAgent.CLAUDE_CODE
    override val kind = BackendKind.LOCAL
    override val type = RuntimeType.LOCAL

    override val capabilities: RuntimeCapabilities
        get() {
            val bridge = runtime.permissionBridgeReady()
            return RuntimeCapabilities(
                permissions = bridge,
                questions = bridge,
                toolEvents = true,
                resume = true,
                diffCapable = true,
                fileEditing = true,
            )
        }

    private val mutableState = MutableStateFlow<RuntimeState>(RuntimeState.Disconnected)
    override val state: StateFlow<RuntimeState> = mutableState.asStateFlow()

    override val rateLimits: StateFlow<SubscriptionRateLimit?>
        get() = runtime.rateLimits

    override val supportsRateLimits: Boolean = true

    override val modStatusLines: StateFlow<Map<String, ModStatusLine>>
        get() = runtime.modStatusLines

    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

    private companion object {
        const val ANTHROPIC_PROVIDER_ID = "anthropic"
        const val DEFAULT_TITLE = "Claude Code"
        const val TITLE_LENGTH = 40
        const val TITLE_WAIT_MILLIS = 10_000L
        const val TITLE_WAIT_STEP_MILLIS = 100L
        const val MCP_TIMEOUT_SECONDS = 120L
        const val WORKSPACE_ROOT = "/workspace"

        /** A chat that has had no message yet. */
        fun newRecord(
            id: String,
            title: String?,
            directory: String,
            permissionMode: ClaudePermissionMode,
            promptId: String?,
        ): ClaudeSessionRecord {
            val now = System.currentTimeMillis()
            return ClaudeSessionRecord(
                session =
                    OpenCodeSession(
                        id = id,
                        directory = directory,
                        title = title?.takeIf(String::isNotBlank) ?: DEFAULT_TITLE,
                        time = OpenCodeTime(now, now),
                    ),
                permissionMode = permissionMode.cliValue,
                promptId = promptId,
            )
        }

        /** The model and effort that [request] asks for, or else those that the chat used last. */
        fun modelFor(
            request: PromptRequest,
            record: ClaudeSessionRecord,
        ): ForwardedModel =
            request.forwardedModel(
                ClaudeModels.PROVIDER_ID,
                record.model,
                record.effort,
                // Schedules written by an agent name the provider freely; "anthropic" means these models.
                providerAliases = setOf(ANTHROPIC_PROVIDER_ID),
            )
    }

    private val recordsLock = Any()
    private val sessionsFile = File(runtime.runtimeDirectory, "claude-sessions.json")
    private val forgottenFile = File(runtime.runtimeDirectory, "claude-forgotten-sessions.json")
    private val modeFile = File(runtime.runtimeDirectory, "claude-permission-mode")
    private val records =
        linkedMapOf<String, ClaudeSessionRecord>().apply {
            runCatching {
                json.decodeFromString<List<ClaudeSessionRecord>>(sessionsFile.readText())
                    .forEach { put(it.session.id, it) }
            }
        }

    /**
     * Session ids the user deleted from the chat screen.
     *
     * Deleting a chat leaves Claude Code's own transcript untouched so the user can still resume
     * it in the terminal; remembering the id here stops a later terminal import from bringing it
     * back.
     */
    private val forgottenIds: MutableSet<String> =
        runCatching { json.decodeFromString<List<String>>(forgottenFile.readText()).toMutableSet() }
            .getOrDefault(mutableSetOf())

    /**
     * Which preset each session carries, as observable state.
     *
     * [records] is a plain map, so switching a preset for one chat changed nothing any screen was
     * watching and the composer chip went on naming the previous preset until some unrelated state
     * change happened to recompose it - even though the next turn already carried the new one.
     * Published from [persistLocked], which every mutation of [records] goes through, so this cannot drift
     * out of step with what is on disk.
     */
    private val mutableSessionPromptIds = MutableStateFlow(records.mapValues { it.value.promptId })
    val sessionSystemPromptIds: StateFlow<Map<String, String?>> = mutableSessionPromptIds.asStateFlow()

    /**
     * Mode applied to sessions created from now on.
     *
     * Existing sessions keep the mode they were created with, because changing it mid-conversation
     * would silently widen what Claude may do to work the user already approved.
     */
    private val mutableDefaultPermissionMode =
        MutableStateFlow(
            ClaudePermissionMode.fromCliValue(runCatching { modeFile.readText().trim() }.getOrNull()),
        )
    val defaultPermissionMode: StateFlow<ClaudePermissionMode> = mutableDefaultPermissionMode.asStateFlow()

    /**
     * Applies [mode] to new sessions, and to [sessionId] when one is given.
     *
     * Picking a mode from an open chat is an explicit choice about that conversation, so it takes
     * effect there on the next message rather than only on the next session.
     */
    fun setPermissionMode(
        mode: ClaudePermissionMode,
        sessionId: String? = null,
    ) {
        mutableDefaultPermissionMode.value = mode
        runCatching {
            modeFile.parentFile?.mkdirs()
            modeFile.writeText(mode.cliValue)
        }
        val targetId = sessionId ?: return
        synchronized(recordsLock) {
            val record = records[targetId] ?: return
            records[targetId] = record.copy(permissionMode = mode.cliValue)
            persistLocked()
        }
    }

    val systemPromptPresets: StateFlow<List<SystemPromptPreset>> get() = systemPrompts.presets

    /** Preset id applied to sessions created from now on, or null for no preset. */
    val defaultSystemPromptId: StateFlow<String?> get() = systemPrompts.selectedId

    /**
     * Applies [presetId] to the chat [sessionId] identifies, or to the default new chats inherit
     * when no session is given.
     *
     * Unlike [setPermissionMode], picking a preset for one open chat deliberately leaves the default
     * alone. Two reasons: the composer chip is the per-chat control and the settings screen is the
     * default's, so moving both from the chip would silently retune every future chat; and this
     * store is shared with OpenCode, where the selection is written to an instructions file every
     * session on the runtime reads - a per-chat Claude switch has no business changing what OpenCode
     * is told.
     *
     * A chat with no session yet (nothing sent in it) has nothing here to write to; its choice is
     * held by the composer as `ChatUiState.draftSystemPrompt` and arrives here, with a session id,
     * the moment its first message creates one.
     */
    fun selectSystemPrompt(
        presetId: String?,
        sessionId: String? = null,
    ) {
        if (sessionId == null) {
            systemPrompts.select(presetId)
            return
        }
        // A session id with no record names a chat this target does not have - one deleted while
        // still open, or another agent's. Dropping the call is the only safe answer: falling
        // through to the default would retune every later chat, and the shared OpenCode
        // instructions with it, in the name of a chat that no longer exists.
        synchronized(recordsLock) {
            val record = records[sessionId] ?: return
            records[sessionId] = record.copy(promptId = livePresetId(presetId))
            persistLocked()
        }
    }

    /**
     * [presetId] if that preset still exists, and null - no preset - if it does not.
     *
     * A caller can be holding an id the user has since deleted from settings: the composer keeps a
     * blank chat's choice while they navigate away, so picking a preset, deleting it, and then
     * sending arrives here with an id that names nothing. Recording it would persist a dangling
     * reference and send with no prompt anyway; null says the same thing without the lie, and the
     * chip then reads "None" rather than a preset that is gone.
     */
    private fun livePresetId(presetId: String?): String? = presetId?.takeIf { systemPrompts.byId(it) != null }

    /** Creates a new custom preset, or updates one already saved when [id] names an existing one. */
    fun saveSystemPromptPreset(
        name: String,
        prompt: String,
        id: String? = null,
    ): SystemPromptPreset = systemPrompts.save(name, prompt, id)

    /**
     * Removes a custom preset, and with it any session still pointing at that preset.
     *
     * Left dangling, a session's promptId would keep naming a preset that no longer exists; the
     * store clears the default selection for the same reason.
     */
    fun deleteSystemPromptPreset(id: String) {
        if (!systemPrompts.delete(id)) return
        synchronized(recordsLock) {
            val affectedSessionIds = records.filterValues { it.promptId == id }.keys.toList()
            if (affectedSessionIds.isNotEmpty()) {
                affectedSessionIds.forEach { sessionId -> records[sessionId] = records.getValue(sessionId).copy(promptId = null) }
                persistLocked()
            }
        }
    }

    private val titleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val files =
        ClaudeWorkspaceFiles(
            workspaceHostDir = File(runtime.runtimeDirectory, "workspace"),
            rootfsHostDir = File(runtime.runtimeDirectory, "environment/rootfs"),
            deviceStorage = DeviceStorage::mounts,
        )

    override val deviceFiles: ClaudeWorkspaceFiles get() = files

    val auth: ClaudeAuthCoordinator get() = runtime.auth

    fun isInstalled(): Boolean = runtime.isInstalled()

    fun version(): String? = runtime.version()

    /** Installs the package and moves the target into whichever state the result implies. */
    fun install(onStep: (ClaudeCodeInstaller.Step) -> Unit = {}): Result<String> {
        mutableState.value = RuntimeState.Connecting
        return runCatching {
            runtime.install(onStep)
            runtime.version() ?: error("Claude Code did not report a version after installation")
        }.onSuccess { version ->
            mutableState.value = RuntimeState.Connected(version)
        }.onFailure { error ->
            mutableState.value = RuntimeState.Failed(error.message ?: messages.installFailed)
        }
    }

    /**
     * Upgrades the installed package, reporting the version on both sides of the attempt.
     *
     * The version is read before the upgrade rather than taken from the UI so the comparison
     * reflects what is on disk, not what a screen last happened to render.
     */
    fun update(): Result<ClaudeUpdateResult> =
        runCatching {
            val before = runtime.version()
            runtime.update()
            val after = runtime.version() ?: error("Claude Code did not report a version after the update")
            claudeUpdateResult(before, after)
        }.onSuccess { result -> mutableState.value = RuntimeState.Connected(result.version) }

    override suspend fun connect(): Result<OpenCodeHealth> =
        // Same reasoning as AntigravityTarget.connect(): runtime.version() blocks on the shared
        // LocalRuntimeAccessCoordinator's write lock and does file I/O, and this is polled from
        // ConnectionQualityMonitor's health check on the caller's own dispatcher - left unswitched
        // it can freeze the UI thread into an ANR for as long as an install/update holds the lock.
        withContext(Dispatchers.IO) {
            runCatching {
                val version = runtime.version() ?: error("Claude Code is not installed")
                mutableState.value = RuntimeState.Connected(version)
                OpenCodeHealth(true, version)
            }.onFailure { error ->
                mutableState.value = RuntimeState.Unavailable(error.message ?: "Claude Code is unavailable")
            }
        }

    override fun disconnect() {
        runtime.stopAll()
        mutableState.value = RuntimeState.Disconnected
    }

    override suspend fun health(): OpenCodeHealth =
        withContext(Dispatchers.IO) {
            val version = runtime.version()
            mutableState.value =
                if (version.isNullOrBlank()) {
                    RuntimeState.Unavailable("Claude Code is not installed")
                } else {
                    RuntimeState.Connected(version)
                }
            OpenCodeHealth(!version.isNullOrBlank(), version.orEmpty())
        }

    override suspend fun listSessions(directory: String?): List<OpenCodeSession> {
        val normalized = directory?.let(ClaudeTranscriptStore::normalizeDirectory)
        return synchronized(recordsLock) {
            records.values
                .filterNot(ClaudeSessionRecord::archived)
                .map(ClaudeSessionRecord::session)
                .filter { normalized == null || ClaudeTranscriptStore.normalizeDirectory(it.directory.orEmpty()) == normalized }
        }
    }

    /**
     * Explicitly scans Claude Code's transcript folder for [directory] (or all project folders when
     * [directory] is null) and adopts any finished, non-forgotten terminal sessions not yet tracked
     * by this target.
     *
     * Returns an empty list without touching disk when [terminalImportEnabled] is false. Imported
     * chats inherit the current default model, permission mode and system prompt.
     */
    suspend fun importTerminalSessions(directory: String? = null): List<OpenCodeSession> {
        if (!terminalImportEnabled()) return emptyList()
        val (recordIds, forgotten) =
            synchronized(recordsLock) {
                records.keys.toSet() to forgottenIds.toSet()
            }
        val knownIds = recordIds + runtime.knownResumeIds()
        val discovered =
            withContext(Dispatchers.IO) {
                runtime.transcriptStore.discover(directory, knownIds, forgotten)
            }
        if (discovered.isEmpty()) return emptyList()
        val adopted = mutableListOf<OpenCodeSession>()
        synchronized(recordsLock) {
            var changed = false
            for (item in discovered) {
                if (item.sessionId in records || item.sessionId in forgottenIds) continue
                val session =
                    OpenCodeSession(
                        id = item.sessionId,
                        directory = item.directory,
                        title = item.title,
                        time = OpenCodeTime(item.createdMillis, item.updatedMillis),
                    )
                records[item.sessionId] =
                    ClaudeSessionRecord(
                        session = session,
                        permissionMode = mutableDefaultPermissionMode.value.cliValue,
                        model = ClaudeModels.DEFAULT_MODEL,
                        effort = null,
                        promptId = systemPrompts.selectedId.value,
                    )
                adopted += session
                changed = true
            }
            if (changed) persistLocked()
        }
        if (adopted.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                adopted.forEach { runtime.registerResumeId(it.id) }
            }
        }
        return adopted
    }

    override suspend fun createSession(
        title: String?,
        directory: String?,
    ): OpenCodeSession {
        val folder = directory ?: WORKSPACE_ROOT
        // Claude Code uses the app's session id as well, which keeps the two session stores aligned.
        val id = withContext(Dispatchers.IO) { runtime.takeNewChatId(folder) }
        val record = newRecord(id, title, folder, mutableDefaultPermissionMode.value, systemPrompts.selectedId.value)
        synchronized(recordsLock) {
            records[id] = record
            persistLocked()
        }
        return record.session
    }

    override suspend fun prepareMessage(
        sessionId: String?,
        directory: String?,
        request: PromptRequest,
    ) {
        val record =
            if (sessionId == null) {
                newRecord("", null, directory ?: WORKSPACE_ROOT, mutableDefaultPermissionMode.value, systemPrompts.selectedId.value)
            } else {
                synchronized(recordsLock) { records[sessionId] } ?: return
            }
        val choice = modelFor(request, record)
        withContext(Dispatchers.IO) {
            // A chat from the terminal takes its history from Claude's files, but not while a process has the chat open.
            if (sessionId != null) runtime.listMessages(sessionId, record.session.directory)
            runtime.prepare(
                sessionId = sessionId,
                directory = record.session.directory ?: WORKSPACE_ROOT,
                permissionMode = ClaudePermissionMode.fromCliValue(record.permissionMode),
                model = choice.modelId,
                effort = choice.variant,
                systemPrompt = systemPrompts.byId(record.promptId)?.prompt,
            )
        }
    }

    /**
     * The transcript, with every assistant turn marked with a model.
     *
     * Reopening a chat restores its model from the newest message that names one, and Claude Code's
     * stream names the resolved build ("claude-sonnet-4-5-...") rather than the id the picker offers
     * ("sonnet"), which the picker cannot match. So the runtime marks each message with the picker
     * id its turn ran on, and a chat that switched models keeps each turn's own. Messages written
     * before the runtime did that name no model; the session's remembered model fills them in, the
     * best guess left for them.
     */
    override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> {
        val record = synchronized(recordsLock) { records[sessionId] }
        val messages = withContext(Dispatchers.IO) { runtime.listMessages(sessionId, record?.session?.directory) }
        return withSessionModel(record, messages)
    }

    /** Marks each assistant message that names no model with [record]'s remembered model. */
    private fun withSessionModel(
        record: ClaudeSessionRecord?,
        messages: List<OpenCodeMessage>,
    ): List<OpenCodeMessage> {
        val model = record?.model ?: return messages
        val reference = ClaudeModels.reference(model)
        return messages.map { message ->
            if (message.info.role == "assistant" && message.info.model == null) {
                message.copy(info = message.info.copy(model = reference))
            } else {
                message
            }
        }
    }

    // listMessages backfills an imported chat's whole transcript into the in-memory message store;
    // a background drawer scan must read only what is already stored.
    // Usage, search and PR discovery read this; it must name the same models listMessages does, or
    // turns from before the runtime marked each message would be counted under no model.
    override suspend fun listMessagesForScan(sessionId: String): List<OpenCodeMessage>? {
        val record = synchronized(recordsLock) { records[sessionId] }
        val messages = withContext(Dispatchers.IO) { runtime.storedMessages(sessionId) }.ifEmpty { return null }
        return withSessionModel(record, messages)
    }

    override suspend fun listProviders(): ProviderCatalog {
        runtime.refreshModelCatalogIfStale()
        val remembered =
            synchronized(recordsLock) {
                records.values
                    .filterNot(ClaudeSessionRecord::archived)
                    .map(ClaudeSessionRecord::model)
            }
        return ClaudeModels.catalog(
            resolved = runtime.resolvedModels().value,
            fetched = runtime.availableModels().value,
            rememberedIds = remembered,
        )
    }

    override suspend fun listAgents() = listOf(OpenCodeAgent("claude", "Claude Code", "primary", true))

    override suspend fun sendMessage(
        sessionId: String,
        request: PromptRequest,
    ) {
        val initialRecord =
            synchronized(recordsLock) { records[sessionId] } ?: error("Claude Code session not found")
        // Claude Code does not name sessions, so every chat would sit in the drawer as
        // "Claude Code". The first prompt stands in, the way OpenCode summarises its own.
        val needsTitle = initialRecord.session.title == DEFAULT_TITLE || initialRecord.session.title.isBlank()
        val standInTitle = if (needsTitle) titleFromPrompt(request.text) else null
        if (needsTitle) {
            // The prompt stands in immediately so the drawer is never left saying "Claude Code";
            // the summarised name replaces it once Claude answers.
            standInTitle?.let { renameSession(sessionId, it) }
            titleScope.launch { nameFromFirstMessage(sessionId, request.text, standInTitle) }
        }
        val forwarded = modelFor(request, initialRecord)
        val model = forwarded.modelId ?: initialRecord.model
        val effort = forwarded.variant
        // Remembered for the next turn, and so reopening a chat whose messages name no model keeps
        // what the user last picked (newer messages name their own). A request that names another
        // agent's provider forwards the remembered values, so it never overwrites them.
        // Re-read the live record under [recordsLock] rather than copying [initialRecord]:
        // [renameSession] above just updated the session's title, and writing back the pre-rename
        // snapshot would revert the title to "Claude Code" whenever the request changes model or
        // effort (which happens on most first turns, e.g. "default"/"opus" or any effort level).
        val record =
            synchronized(recordsLock) {
                val latest = records[sessionId] ?: error("Claude Code session not found")
                if (model != latest.model || effort != latest.effort) {
                    val updated = latest.copy(model = model, effort = effort)
                    records[sessionId] = updated
                    persistLocked()
                    updated
                } else {
                    latest
                }
            }
        withContext(Dispatchers.IO) {
            runtime.send(
                sessionId = sessionId,
                directory = record.session.directory ?: "/workspace",
                prompt = request.text,
                permissionMode = ClaudePermissionMode.fromCliValue(record.permissionMode),
                model = model,
                effort = effort,
                attachments = request.attachments,
                systemPrompt = systemPrompts.byId(record.promptId)?.prompt,
            ).getOrThrow()
        }
    }

    override suspend fun abortSession(sessionId: String): Boolean {
        withContext(Dispatchers.IO) { runtime.stop(sessionId) }
        return true
    }

    override suspend fun renameSession(
        sessionId: String,
        title: String,
    ): OpenCodeSession {
        val renamed =
            synchronized(recordsLock) {
                val record = records[sessionId] ?: error("Claude Code session not found")
                val updated =
                    record.session.copy(
                        title = title,
                        time = record.session.time.copy(updated = System.currentTimeMillis()),
                    )
                records[sessionId] = record.copy(session = updated)
                persistLocked()
                updated
            }
        runtime.notifySessionUpdated(renamed)
        return renamed
    }

    override suspend fun deleteSession(sessionId: String): Boolean {
        val removed =
            synchronized(recordsLock) {
                val wasPresent = records.remove(sessionId) != null
                if (wasPresent) {
                    persistLocked()
                    if (forgottenIds.add(sessionId)) persistForgotten()
                }
                wasPresent
            }
        withContext(Dispatchers.IO) { runtime.deleteSessionData(sessionId) }
        return removed
    }

    /**
     * Hides the chat from the drawer while keeping its transcript on disk - the same semantics the
     * OpenCode server's archive endpoint gives. Claude Code has no archive concept of its own, so
     * the flag lives on the session record; without this override the auto-archive settings (and
     * the drawer's archive action) hit the backend's "unsupported" for every Claude chat and
     * silently did nothing, so stale and over-cap chats piled up forever.
     */
    override suspend fun archiveSession(sessionId: String): OpenCodeSession =
        synchronized(recordsLock) {
            val record = records[sessionId] ?: error("Claude Code session not found")
            if (!record.archived) {
                // The time goes on the session too, so a list of archived chats can say when.
                val time = record.session.time.copy(archived = System.currentTimeMillis())
                records[sessionId] = record.copy(archived = true, session = record.session.copy(time = time))
                persistLocked()
            }
            records.getValue(sessionId).session
        }

    /** Archived chats included, so an archived chat opened to read still has its title. */
    override suspend fun session(sessionId: String): OpenCodeSession =
        synchronized(recordsLock) { records[sessionId]?.session } ?: error("Session not found: $sessionId")

    override suspend fun listArchivedSessions(directory: String?): List<OpenCodeSession> =
        synchronized(recordsLock) {
            records.values
                .filter(ClaudeSessionRecord::archived)
                .map(ClaudeSessionRecord::session)
                .filter { directory == null || it.directory == directory }
        }

    override suspend fun unarchiveSession(sessionId: String): OpenCodeSession =
        synchronized(recordsLock) {
            val record = records[sessionId] ?: error("Claude Code session not found")
            if (record.archived) {
                val time = record.session.time.copy(archived = null)
                records[sessionId] = record.copy(archived = false, session = record.session.copy(time = time))
                persistLocked()
            }
            records.getValue(sessionId).session
        }

    /**
     * Answers a PermissionRequest that the guest hook parked on the file bridge.
     *
     * Returns false when the bridge has no matching request (already timed out or unknown id).
     */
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

    /**
     * Declines a question parked on the file bridge. Without this the card's decline button threw
     * "unsupported", leaving no way to unblock a turn whose question the user did not want.
     */
    override suspend fun rejectQuestion(
        requestId: String,
        directory: String?,
    ): Boolean = withContext(Dispatchers.IO) { runtime.respondToPermission(requestId, PermissionResponse.REJECT, remember = false) }

    /**
     * Questions still waiting on the bridge. The event that announces a question is emitted once
     * and can be missed — another chat on screen, an app restart — and the file bridge is the only
     * place left to find it. [directory] is ignored: a Claude Code question belongs to a session,
     * not a workspace.
     */
    override suspend fun pendingQuestions(directory: String?): List<QuestionRequest> =
        withContext(Dispatchers.IO) { runtime.pendingQuestions() }

    override fun events(): Flow<OpenCodeEvent> = runtime.events()

    /**
     * Working-tree diff for the session's workspace.
     *
     * Claude Code has no server-side sessionDiff; the workspace git diff is the equivalent surface
     * OpenCode exposes for local review.
     */
    override suspend fun sessionDiff(
        sessionId: String,
        directory: String?,
        messageId: String?,
    ): List<OpenCodeFileChange> {
        val dir = directory ?: synchronized(recordsLock) { records[sessionId]?.session?.directory } ?: WORKSPACE_ROOT
        return vcsDiff(dir, mode = "unified", context = 3)
    }

    // OpenCode answers these over HTTP. Claude Code has no server, but /workspace is a real
    // directory on the device, so they are read from disk instead of throwing "unsupported".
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

    // Claude Code has no VCS protocol, but the sandbox has git and the workspace is mounted into it.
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

    /**
     * The plan Claude is working to, from its own TodoWrite calls.
     *
     * [directory] is ignored: a Claude Code todo list belongs to the session, not the workspace.
     */
    override suspend fun sessionTodo(
        sessionId: String,
        directory: String?,
    ): List<OpenCodeTodo> = runtime.todos(sessionId)

    /**
     * Slash commands from the workspace and the sandbox home.
     *
     * The CLI also announces its own list when a session starts; anything it named that has no file
     * behind it — built-ins, or a plugin's — is added so the list is not narrower than reality.
     */
    override suspend fun commands(): List<OpenCodeCommand> =
        withContext(Dispatchers.IO) {
            val fromDisk = ClaudeCommandCatalog.commands(runtime.catalogRoots(defaultDirectory()))
            val known = fromDisk.map(OpenCodeCommand::name).toSet()
            fromDisk + runtime.announcedCommands().filterNot { it.trimStart('/') in known }.map { OpenCodeCommand(it.trimStart('/')) }
        }

    override suspend fun skills(): List<OpenCodeSkill> =
        withContext(Dispatchers.IO) {
            val fromDisk = ClaudeCommandCatalog.skills(runtime.catalogRoots(defaultDirectory()))
            val known = fromDisk.map(OpenCodeSkill::name).toSet()
            fromDisk + runtime.announcedSkills().filterNot { it in known }.map { OpenCodeSkill(it) }
        }

    override suspend fun mcpServers(): List<McpServer> =
        withContext(Dispatchers.IO) {
            ClaudeMcpParser.parseList(
                runtime.runInWorkspace(defaultDirectory(), ClaudeMcpParser.LIST_SCRIPT, MCP_TIMEOUT_SECONDS).orEmpty(),
            )
        }

    /**
     * Adds a server through `claude mcp add`.
     *
     * The dialog collects the same fields for either runtime, so the OpenCode-shaped body is
     * translated here rather than giving Claude Code its own dialog.
     */
    override suspend fun addMcpServer(body: JsonObject): McpServer {
        val name = body.text("name")?.takeIf(String::isNotBlank) ?: error("An MCP server needs a name")
        val script =
            ClaudeMcpParser.addScript(name, body.text("url"), body.text("command"))
                ?: error("An MCP server needs a command or a URL")
        withContext(Dispatchers.IO) {
            runtime.runInWorkspace(defaultDirectory(), script, MCP_TIMEOUT_SECONDS)
                ?: error("Claude Code could not add the MCP server")
            runtime.stopPrepared()
        }
        return mcpServers().firstOrNull { it.name == name } ?: McpServer(name = name)
    }

    /**
     * Deletes the server's configuration.
     *
     * Claude Code has no notion of connecting and disconnecting a configured server — it connects to
     * every one it knows about — so removal is the only meaningful operation, and the UI must say
     * so rather than offering a "disconnect" that silently deletes.
     */
    suspend fun removeMcpServer(name: String): Boolean =
        withContext(Dispatchers.IO) {
            (runtime.runInWorkspace(defaultDirectory(), ClaudeMcpParser.removeScript(name), MCP_TIMEOUT_SECONDS) != null)
                .also { runtime.stopPrepared() }
        }

    override suspend fun removeMcpAuth(name: String): com.yugahashimoto.andcode.core.api.McpAuthRemoval =
        withContext(Dispatchers.IO) {
            com.yugahashimoto.andcode.core.api.McpAuthRemoval(
                runtime.runInWorkspace(defaultDirectory(), ClaudeMcpParser.logoutScript(name), MCP_TIMEOUT_SECONDS) != null,
            ).also { runtime.stopPrepared() }
        }

    /** Where workspace-scoped questions are asked when the caller names no session. */
    private fun defaultDirectory(): String = synchronized(recordsLock) { records.values.lastOrNull()?.session?.directory } ?: WORKSPACE_ROOT

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    /**
     * Folders the agent can be pointed at.
     *
     * Past sessions are not the whole answer: a project cloned into the workspace but never opened
     * in a Claude chat would be missing from the picker, which is exactly when the user wants to
     * select it. The directories actually on disk are listed too.
     */
    override suspend fun listWorkspaces(): List<WorkspaceRef> {
        val fromSessions = synchronized(recordsLock) { records.values.mapNotNull { it.session.directory } }
        val onDisk =
            withContext(Dispatchers.IO) {
                val root = File(runtime.runtimeDirectory, "workspace")
                listOf(WORKSPACE_ROOT) +
                    root.listFiles().orEmpty()
                        .filter { it.isDirectory && !it.isHidden }
                        .sortedBy { it.name.lowercase() }
                        .map { "$WORKSPACE_ROOT/${it.name}" }
            }
        return (fromSessions + onDisk)
            .distinct()
            .filterNot(::isSystemWorkspacePath)
            .map { path ->
                WorkspaceRef(
                    id = path,
                    name = path.trimEnd('/').substringAfterLast('/').ifBlank { path },
                    path = path,
                )
            }
    }

    /**
     * Gives a new chat a title that Claude writes for its first [message], in place of the start of that message.
     *
     * That takes a second start of Claude, which would slow down the chat's own one. So it waits until the first
     * part of the answer is complete, at most [TITLE_WAIT_MILLIS].
     */
    private suspend fun nameFromFirstMessage(
        sessionId: String,
        message: String,
        standInTitle: String?,
    ) {
        if (message.isBlank()) return

        fun isUnnamed(): Boolean =
            synchronized(recordsLock) {
                records[sessionId]?.session?.title?.let { it == DEFAULT_TITLE || it == standInTitle || it.isBlank() } == true
            }

        withTimeoutOrNull(TITLE_WAIT_MILLIS) {
            while (runtime.storedMessages(sessionId).none { it.info.role == "assistant" }) delay(TITLE_WAIT_STEP_MILLIS)
        }
        if (!isUnnamed()) return
        val title = runtime.summarizeTitle(message) ?: return
        // The user may have named or deleted the chat in the meantime.
        if (isUnnamed()) renameSession(sessionId, title)
    }

    private fun titleFromPrompt(prompt: String): String? {
        val firstLine = prompt.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty) ?: return null
        return if (firstLine.length <= TITLE_LENGTH) firstLine else firstLine.take(TITLE_LENGTH).trimEnd() + "…"
    }

    private fun persistLocked() {
        val snapshot = records.values.toList()
        mutableSessionPromptIds.value = snapshot.associate { it.session.id to it.promptId }
        runCatching {
            sessionsFile.parentFile?.mkdirs()
            sessionsFile.writeText(json.encodeToString(snapshot))
        }
    }

    private fun persistForgotten() {
        val snapshot = synchronized(recordsLock) { forgottenIds.toList() }
        runCatching {
            forgottenFile.parentFile?.mkdirs()
            forgottenFile.writeText(json.encodeToString(snapshot))
        }
    }
}

/** Per-project count of newly imported terminal sessions, ordered for display. */
internal data class ImportedProjectCount(
    val directory: String,
    val displayName: String,
    val count: Int,
)

/** Groups imported sessions by normalized project directory, largest count first. */
internal fun summarizeImportedProjects(sessions: List<OpenCodeSession>): List<ImportedProjectCount> =
    sessions
        .groupingBy { session ->
            ClaudeTranscriptStore.normalizeDirectory(session.directory?.takeIf(String::isNotBlank) ?: "/workspace")
        }
        .eachCount()
        .entries
        .map { (directory, count) ->
            ImportedProjectCount(
                directory = directory,
                displayName = directory.trimEnd('/').substringAfterLast('/').ifBlank { directory },
                count = count,
            )
        }
        .sortedWith(compareByDescending<ImportedProjectCount> { it.count }.thenBy { it.displayName.lowercase() })

/**
 * Returns the single imported project directory when every imported session landed in one project
 * different from [activeDirectory], or null when switching would be ambiguous or redundant.
 */
internal fun singleOtherImportedProject(
    projectCounts: List<ImportedProjectCount>,
    activeDirectory: String?,
): String? {
    val only = projectCounts.singleOrNull() ?: return null
    val normalizedActive = activeDirectory?.takeIf(String::isNotBlank)?.let(ClaudeTranscriptStore::normalizeDirectory)
    return only.directory.takeIf { it != normalizedActive }
}
