package com.yugahashimoto.andcode.data.repository

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.core.api.RunRetry
import com.yugahashimoto.andcode.core.api.sessionIdOrNull
import com.yugahashimoto.andcode.core.diagnostics.RunSignals
import com.yugahashimoto.andcode.core.diagnostics.StallDiagnosis
import com.yugahashimoto.andcode.core.diagnostics.StallEvidence
import com.yugahashimoto.andcode.core.diagnostics.StallReason
import com.yugahashimoto.andcode.core.diagnostics.diagnoseStall
import com.yugahashimoto.andcode.core.diagnostics.inspectRun
import com.yugahashimoto.andcode.core.diagnostics.provesRunProgress
import com.yugahashimoto.andcode.core.util.safeMessage
import com.yugahashimoto.andcode.feature.chat.isSafeToAutoResume
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.local.CodexTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class RuntimeEventLog(
    val timestamp: Long = System.currentTimeMillis(),
    val title: String,
    val detail: String? = null,
    val sessionId: String? = null,
)

/** Persists which chats finished without the user having read them. */
interface UnreadSessionStore {
    var unreadSessionIds: Set<String>
}

data class RuntimeActivityState(
    val activeSessionIds: Set<String> = emptySet(),
    val completedSessionIds: Set<String> = emptySet(),
    /** Sessions whose current run has ended; late stream events must not resurrect them. */
    val settledSessionIds: Set<String> = emptySet(),
    val mutedSessionIds: Set<String> = emptySet(),
    val permissions: List<PermissionRequest> = emptyList(),
    val permissionOwners: Map<String, String> = emptyMap(),
    val logs: List<RuntimeEventLog> = emptyList(),
    val streamError: String? = null,
) {
    fun withPermission(
        runtimeId: String,
        request: PermissionRequest,
    ): RuntimeActivityState =
        copy(
            activeSessionIds = activeSessionIds + request.sessionId,
            permissions = permissions.filterNot { it.id == request.id } + request,
            permissionOwners = permissionOwners + (request.id to runtimeId),
        )

    fun withoutPermissions(ids: Set<String>): RuntimeActivityState =
        if (ids.isEmpty()) {
            this
        } else {
            copy(
                permissions = permissions.filterNot { it.id in ids },
                permissionOwners = permissionOwners - ids,
            )
        }

    fun permissionsFor(
        runtimeId: String?,
        sessionId: String,
    ): List<PermissionRequest> = permissions.filter { it.sessionId == sessionId && permissionOwners[it.id] == runtimeId }
}

class RuntimeEventStream {
    private val mutableEvents = MutableSharedFlow<Pair<String, OpenCodeEvent>>(extraBufferCapacity = 128)

    // Retained chat models can auto-answer even a subagent's request. Only its own backend may do so.
    fun forRuntime(runtimeId: String?): Flow<OpenCodeEvent> =
        mutableEvents.mapNotNull { (source, event) -> event.takeIf { source == runtimeId } }

    internal suspend fun emit(
        runtimeId: String,
        event: OpenCodeEvent,
    ) = mutableEvents.emit(runtimeId to event)
}

@Suppress("LongParameterList", "LargeClass")
class RuntimeActivityRepository(
    private val registry: RuntimeRegistry,
    scope: CoroutineScope,
    private val retryDelayMillis: Long = 2_000L,
    private val maxRetryDelayMillis: Long = 30_000L,
    private val onPermissionAsked: ((PermissionRequest, String?, String) -> Unit)? = null,
    private val onPermissionResolved: ((String) -> Unit)? = null,
    private val onSessionIdle: ((String, String?, String) -> Unit)? = null,
    /**
     * Reports a session failure: `(sessionId, message, errorType, runtimeId)`. [errorType] is the
     * runtime's own error name where it has one (OpenCode's `ProviderAuthError`, …), and is what
     * crash reporting classifies on - the free-form [message] never leaves the device.
     */
    private val onSessionError: ((String?, String?, String?, String) -> Unit)? = null,
    private val onQuestionAsked: ((QuestionRequest, String?, String) -> Unit)? = null,
    private val onQuestionResolved: ((String) -> Unit)? = null,
    /**
     * Reports a run that has stopped producing events, with the runtime's answer for why. Also
     * what turns the stall watchdog on: without a listener there is nobody to tell, so the poll
     * loop (which a virtual test clock would advance through forever) never starts.
     */
    private val onSessionStalled: ((String, String?, StallDiagnosis, String) -> Unit)? = null,
    /**
     * How long an active session may produce nothing before the watchdog asks the runtime what
     * happened. Well past the chat's own [com.yugahashimoto.andcode.feature.chat.STALL_THRESHOLD_MS]
     * threshold: this one interrupts the user with a notification, so it waits until a slow tool
     * call is no longer a plausible explanation.
     */
    private val stallThresholdMillis: Long = 300_000L,
    private val stallCheckIntervalMillis: Long = 60_000L,
    /**
     * How long a session may stay active after the watchdog first diagnosed it as stalled before a
     * re-diagnosis that still proves the run [StallDiagnosis.isStopped] settles it for good.
     *
     * Without this, a run that died without the runtime ever saying so - the stream missed the
     * error, the server hung with its state flag still reading Connected - stayed in
     * [RuntimeActivityState.activeSessionIds] forever, and the `"sessions"` wake-lock lease keyed
     * off that set held the device awake for nothing. Waiting a full grace before settling keeps a
     * slow-but-alive run safe: any real event resets the clock, and diagnoses that merely describe
     * a wait the user can still resolve (a permission, a question, a long tool call, a stream
     * reconnecting) are never settled at all.
     */
    private val stallSettleAfterMillis: Long = 600_000L,
    private val now: () -> Long = System::currentTimeMillis,
    private val unreadStore: UnreadSessionStore? = null,
    private val messages: RuntimeActivityMessages = RuntimeActivityMessages,
    private val transportResumeDelaysMillis: List<Long> = DEFAULT_TRANSPORT_RESUME_DELAYS_MILLIS,
) {
    init {
        require(retryDelayMillis >= 0L)
        require(maxRetryDelayMillis >= retryDelayMillis)
        require(stallThresholdMillis > 0L)
        require(stallCheckIntervalMillis > 0L)
        require(stallSettleAfterMillis > 0L)
        require(transportResumeDelaysMillis.all { it >= 0L })
    }

    // Unread markers outlive the process: a chat that finished while the app was closed is still
    // unread the next time the drawer is opened.
    private val mutableState =
        MutableStateFlow(
            RuntimeActivityState(completedSessionIds = unreadStore?.unreadSessionIds.orEmpty()),
        )
    val state: StateFlow<RuntimeActivityState> = mutableState.asStateFlow()

    val events = RuntimeEventStream()

    /**
     * Permission ids that have been answered somewhere in the app (notification action, activity
     * screen, chat). OpenCode has no `permission.replied` event, so this is how other surfaces
     * learn that a request they are still showing is already settled.
     */
    private val mutableResolvedPermissions = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val resolvedPermissions: SharedFlow<String> = mutableResolvedPermissions.asSharedFlow()

    /**
     * Child session id to the session that spawned it, learned from `session.created` /
     * `session.updated` events and resolved through the runtime API when the stream missed the
     * creation (app restart mid-run, reconnected stream). A key present with a null value means
     * the session is known to have no parent, so it is resolved only once.
     *
     * Events arrive on the stream collector while [markSessionRunning] arrives from the UI, so
     * both maps are guarded by [parentLock].
     */
    private val parentIds = mutableMapOf<String, String?>()
    private val parentLock = Any()

    /**
     * Sessions the runtime itself reported as no longer running. Subagent events must not
     * resurrect a parent whose own turn already ended (a background subagent outlives it), but
     * must resurrect one that was only settled locally by [markSessionFinished] and is in fact
     * still blocked on the subagent.
     */
    private val runtimeIdleSessionIds = mutableSetOf<String>()

    /**
     * When each running session last produced something. Written from the stream collector and
     * from the chat (via [markSessionRunning]), read by the watchdog, so it is guarded like the
     * parent map above.
     */
    private val lastActivityAt = mutableMapOf<String, Long>()

    /** Sessions already reported as stalled, so one dead run is announced once, not every minute. */
    private val reportedStalls = mutableSetOf<String>()

    /**
     * When each session was first diagnosed as stalled, measured by [now]. Written on the first
     * verdict, re-armed by every verdict that does not settle the session, and cleared by
     * [recordActivity] the moment the run shows life again - the settle grace
     * ([stallSettleAfterMillis]) counts from the stall, not from the session's start. Guarded by
     * [activityLock] like the other activity bookkeeping.
     */
    private val stallDetectedAt = mutableMapOf<String, Long>()

    /**
     * Owning runtime target ID for each active session, guarded by [activityLock], so a local
     * server restart settles only sessions that were actually running on that target.
     */
    private val sessionTargets = mutableMapOf<String, String>()

    /**
     * The retry the runtime last announced for each active session, guarded by [activityLock].
     * Passed into [StallEvidence] so a background run waiting out a provider retry backoff is
     * diagnosed as [StallReason.PROVIDER_RETRYING] instead of [StallReason.NO_OUTPUT] and is not
     * prematurely settled while the runtime is still retrying.
     */
    private val sessionRetries = mutableMapOf<String, RunRetry>()
    private val activityLock = Any()

    /**
     * Resumes turns whose provider stream dropped mid-answer - the drops take every session
     * sharing the device's network path at once, so this lives here rather than in whichever
     * chat happens to be open. See [TransportResumeScheduler].
     */
    private val transportResumeScheduler =
        TransportResumeScheduler(
            scope = scope,
            delaysMillis = transportResumeDelaysMillis,
            isActive = { sessionId -> sessionId in mutableState.value.activeSessionIds },
            onGaveUp = { target, sessionId, failure ->
                if (!failure.alreadyLogged) appendLog(messages.eventError, failure.message, sessionId)
                onSessionError?.invoke(sessionId, failure.message, failure.name, target.id)
            },
        )

    init {
        // Local ACP exposes a hot flow with no replay. Keep one subscription across selections:
        // switching away does not stop a turn, and switching back cannot recover its idle event.
        // Collecting this flow does not start the OpenCode process.
        val localOpenCode = registry.targets.value.firstOrNull { it.agent == LocalAgent.OPEN_CODE }
        if (localOpenCode != null) {
            scope.launch { streamEvents(localOpenCode) }
            scope.launch { localOpenCode.processExits?.collect { settleInterruptedSessions(localOpenCode) } }
        }
        scope.launch {
            registry.selected.collectLatest selected@{ target ->
                // A runtime switch does not cancel work already submitted to the previous target.
                // Keep its active sessions visible until that target reports completion; clearing
                // them here made an in-flight chat look idle/completed in the drawer.
                mutableState.update { current ->
                    val dropped = current.permissionOwners.filterValues { it != localOpenCode?.id && it != target?.id }
                    current.withoutPermissions(dropped.keys).copy(streamError = null)
                }
                if (target == null) return@selected

                // The stream follows the selected runtime, not its connection state.
                //
                // It used to only open once the runtime reported Connected. Every REST call
                // (sending a prompt, loading a transcript) works regardless of that flag, so a
                // runtime whose state never reached Connected still looked completely functional
                // while silently never delivering a single event: no live reply, no drawer
                // activity, no idle notification. Reconnection is handled by the retry below, so
                // opening eagerly and retrying is both simpler and strictly more robust.
                coroutineScope {
                    if (target !== localOpenCode) launch { streamEvents(target) }
                    val exits = target.processExits
                    if (target !== localOpenCode && exits != null) {
                        launch { exits.collect { settleInterruptedSessions(target) } }
                    }
                    if (onSessionStalled != null) launch { watchForStalls(target) }

                    // Losing the runtime clears in-flight state, but never the unread markers:
                    // a dropped connection says nothing about what the user has read.
                    var wasConnected = false
                    target.state.collect { runtimeState ->
                        if (runtimeState is RuntimeState.Connected) {
                            wasConnected = true
                            return@collect
                        }
                        if (runtimeState is RuntimeState.Connecting) return@collect
                        val lostConnection = wasConnected
                        wasConnected = false
                        if (exits != null && lostConnection) {
                            settleInterruptedSessions(target)
                        } else {
                            mutableState.update { current ->
                                val owned =
                                    synchronized(activityLock) {
                                        current.activeSessionIds
                                            .filterTo(mutableSetOf()) { sid ->
                                                val owner = sessionTargets[sid]
                                                owner == null || owner == target.id
                                            }.also { ids -> ids.forEach { sessionTargets -= it } }
                                    }
                                val dropped = current.permissionOwners.filterValues { it == target.id }
                                current.withoutPermissions(dropped.keys).copy(activeSessionIds = current.activeSessionIds - owned)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun streamEvents(target: RuntimeTarget) {
        target.eventsWithRetry(retryDelayMillis, maxRetryDelayMillis) { error ->
            if (registry.selected.value === target) {
                val detail = error.message?.takeIf(String::isNotBlank) ?: messages.streamConnectionFailed
                mutableState.update { it.copy(streamError = detail) }
            }
        }.collect { event ->
            if (registry.selected.value === target) {
                mutableState.update { it.copy(streamError = null) }
            } else {
                val id = event.sessionIdOrNull() ?: return@collect
                val owner = synchronized(activityLock) { sessionTargets[id] }
                if (!event.tracksBackgroundRun(id, owner, target.id, mutableState.value)) {
                    // A background turn still makes progress while its runtime is unselected. Its
                    // events are not forwarded to the foreground chat, but they must keep the
                    // owning session's stall clock fresh for when the user switches back.
                    if (owner == target.id && event.provesRunProgress()) recordActivity(id)
                    return@collect
                }
            }
            if (target.agent == LocalAgent.OPEN_CODE && event.isRuntimeRestart()) {
                // Only this session's snapshot is durable. Process exit remains the all-session fallback.
                settleInterruptedSessions(target, event.sessionIdOrNull())
                return@collect
            }
            if (event.provesRunProgress()) event.sessionIdOrNull()?.let(::recordActivity)
            // Register before publishing: an automatic reply can arrive immediately.
            if (event is OpenCodeEvent.PermissionAsked) {
                synchronized(activityLock) { sessionTargets[event.request.sessionId] = target.id }
                mutableState.update { it.withPermission(target.id, event.request) }
            }
            events.emit(target.id, event)
            handle(target, event)
        }
    }

    /**
     * Watches every running session for one that has gone quiet.
     *
     * A run that dies while the app is in the background produces no event at all, which is exactly
     * what a run that is thinking hard produces: the drawer keeps its spinner, no notification ever
     * arrives, and the user finds out by giving up and looking. This asks the runtime what became
     * of such a session, settles it when it turns out to be over, and otherwise says out loud that
     * it is stuck.
     *
     * The timed probe only runs while [RuntimeActivityState.activeSessionIds] is non-empty - this is
     * how the user learns a background run died, so unlike the app's other poll loops it must NOT be
     * gated on app foreground, only on there being something to watch. Ticking unconditionally every
     * [stallCheckIntervalMillis] forever, as this used to, kept the device from ever suspending.
     *
     * A session whose first verdict was non-terminal is left alone for [stallSettleAfterMillis] and
     * then probed once more: a verdict that still proves the run [StallDiagnosis.isStopped] settles
     * it (freeing the `"sessions"` wake-lock lease this set pins), while one describing a wait the
     * user can still resolve re-arms the grace instead. Terminal verdicts replay the missed event
     * and settle on the spot, without waiting out the grace.
     */
    private suspend fun watchForStalls(target: RuntimeTarget) {
        mutableState
            .map { it.activeSessionIds.isNotEmpty() }
            .distinctUntilChanged()
            .collectLatest { hasActiveSessions ->
                if (!hasActiveSessions) return@collectLatest
                while (true) {
                    delay(stallCheckIntervalMillis)
                    val active = mutableState.value.activeSessionIds
                    val ownActive =
                        synchronized(activityLock) {
                            sessionsOwnedBy(active, sessionTargets, target.id, registry.selected.value === target)
                        }
                    synchronized(activityLock) {
                        reportedStalls.retainAll(active)
                        lastActivityAt.keys.retainAll(active)
                        stallDetectedAt.keys.retainAll(active)
                        sessionRetries.keys.retainAll(active)
                    }
                    for (sessionId in ownActive) {
                        val lastActivity = synchronized(activityLock) { lastActivityAt.getOrPut(sessionId) { now() } }
                        if (now() - lastActivity < stallThresholdMillis) continue
                        // Already diagnosed and not yet worth a re-probe: the settle grace is
                        // still running. Once it elapses the session is probed exactly once per
                        // re-arm, so a wedged run costs one transcript read per grace period.
                        val stalledAt = synchronized(activityLock) { stallDetectedAt[sessionId] }
                        if (stalledAt != null && now() - stalledAt < stallSettleAfterMillis) continue
                        try {
                            diagnoseSilentSession(target, sessionId)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (error: Exception) {
                            // This watchdog shares a scope with the event stream. A diagnosis that
                            // throws — a runtime call, or the notification the verdict posts — would
                            // otherwise take the whole runtime's event handling down with it, which
                            // is a wildly disproportionate price for a session that could not be
                            // diagnosed.
                            //
                            // The claims on the session are given back, so "reported once" does not
                            // come to mean "reported never" and the settle grace starts over for a
                            // stall whose notification happened to fail.
                            synchronized(activityLock) {
                                reportedStalls -= sessionId
                                stallDetectedAt -= sessionId
                            }
                            appendLog(messages.eventStalled, error.safeMessage(), sessionId)
                        }
                    }
                }
            }
    }

    private suspend fun diagnoseSilentSession(
        target: RuntimeTarget,
        sessionId: String,
    ) {
        // A confirmed repair publishes SessionIdle through the normal event stream.
        if (target is CodexTarget && target.reconcileIdle(sessionId)) return
        val health = runCatching { target.health() }
        val transcript = runCatching { target.listMessages(sessionId) }
        val session = runCatching { target.session(sessionId) }.getOrNull()
        // Asked rather than remembered: the repository never learns that a question was answered,
        // so a set of its own would keep blaming a question the user has long since dealt with.
        val openQuestions =
            runCatching { target.pendingQuestions(session?.directory) }.getOrDefault(emptyList())
        // The probe takes a moment, in which the session may well have come back to life. The last
        // word on that and the claim on the session are taken together, so an event landing between
        // them cannot leave a session both freshly active and reported stalled.
        if (sessionId !in mutableState.value.activeSessionIds) return
        val silentFor =
            synchronized(activityLock) {
                val silence = now() - lastActivityAt.getOrPut(sessionId) { now() }
                if (silence < stallThresholdMillis) return
                silence
            }
        val diagnosis =
            diagnoseStall(
                StallEvidence(
                    silentForMillis = silentFor,
                    runtimeReachable = health.getOrNull()?.healthy == true,
                    runtimeError = health.exceptionOrNull()?.safeMessage(),
                    streamConnected = mutableState.value.streamError == null,
                    streamError = mutableState.value.streamError,
                    awaitingPermission = mutableState.value.permissions.any { it.sessionId == sessionId },
                    awaitingQuestion = openQuestions.any { it.sessionId == sessionId },
                    retry = synchronized(activityLock) { sessionRetries[sessionId] },
                    transcript = transcript.map(::inspectRun).getOrDefault(RunSignals()),
                ),
            )
        when (diagnosis.reason) {
            // The run is over and only the news went missing, so replay the event that never came:
            // the chat is settled and the completion is announced exactly as usual. These replays
            // are handled here rather than emitted on [events]; the open chat runs a watchdog of
            // its own on a shorter threshold, so it has already settled the turn by now.
            StallReason.COMPLETION_MISSED -> handle(target, OpenCodeEvent.SessionIdle(sessionId))
            StallReason.PROVIDER_ERROR -> handle(target, OpenCodeEvent.SessionError(sessionId, diagnosis.detail))
            else -> {
                // Announce the first verdict, then leave the session alone until the settle grace
                // has fully elapsed; a re-probe that still proves the run stopped settles it, one
                // describing a wait the user can still resolve re-arms the grace instead. Either
                // way the probe cost is one transcript read per grace period, not one per tick.
                val (announce, stalledSince) =
                    synchronized(activityLock) {
                        reportedStalls.add(sessionId) to stallDetectedAt.getOrPut(sessionId) { now() }
                    }
                if (diagnosis.isStopped && now() - stalledSince >= stallSettleAfterMillis) {
                    settleWedgedSession(sessionId, diagnosis)
                    return
                }
                synchronized(activityLock) { stallDetectedAt[sessionId] = now() }
                appendLog(messages.eventStalled, diagnosis.reason.name, sessionId)
                // Only top-level runs are announced, as completions are: a wedged subagent takes
                // its parent down with it, so the parent is reported anyway, and it is the one
                // whose completion later takes the notice back down. A session that could not be
                // read at all is still announced — being unable to name a run is no reason to go
                // quiet about it, which is the very failure this exists to break.
                if (announce && session?.parentId == null) {
                    onSessionStalled?.invoke(
                        sessionId,
                        session?.title?.trim()?.takeIf(String::isNotEmpty),
                        diagnosis,
                        target.id,
                    )
                }
            }
        }
    }

    /**
     * Ends a run the watchdog has proven dead but the runtime never said so itself, on the grace
     * schedule [watchForStalls] describes.
     *
     * This is the escape hatch that keeps a silently dead run from holding the device awake
     * forever: [RuntimeActivityState.activeSessionIds] is what the `"sessions"` wake-lock lease
     * keys off, and a session that left it only via a replayed event would keep that lease for as
     * long as the runtime stayed silent about its failure. The state change mirrors the
     * [OpenCodeEvent.SessionError] handler - settled, so late stream events do not resurrect it;
     * muted, so a genuinely trailing idle does not announce a completion for a run the user was
     * already told looked stuck - minus the error notification, whose job the earlier stall
     * announcement already did.
     *
     * Nothing here talks to the runtime. A wedged session has no listener worth interrupting, and
     * a run that did somehow revive picks its [OpenCodeEvent.SessionStatusChanged] busy event back
     * up from where this left off.
     */
    private fun settleWedgedSession(
        sessionId: String,
        diagnosis: StallDiagnosis,
    ) {
        synchronized(parentLock) { runtimeIdleSessionIds.add(sessionId) }
        synchronized(activityLock) { sessionRetries -= sessionId }
        mutableState.update { current ->
            current.copy(
                activeSessionIds = current.activeSessionIds - sessionId,
                settledSessionIds = current.settledSessionIds + sessionId,
                mutedSessionIds = current.mutedSessionIds + sessionId,
            )
        }
        appendLog(messages.eventSettled, diagnosis.reason.name, sessionId)
    }

    /**
     * Settles every session that was running on [target] when its server process exited or
     * restarted.
     *
     * A restarted local OpenCode server comes back with no in-memory turn loops for runs that were
     * in flight before the crash, so those sessions never emit `session.idle` or `session.error`
     * on their own. Settling them here clears the drawer spinner, releases the wake-lock lease,
     * notifies background users, and emits a [OpenCodeEvent.SessionError] so any open chat stops
     * spinning immediately instead of waiting for the stall watchdog.
     */
    private suspend fun settleInterruptedSessions(
        target: RuntimeTarget,
        snapshotSessionId: String? = null,
    ) {
        var interrupted = emptySet<String>()
        var expired = emptySet<String>()
        mutableState.update { current ->
            interrupted =
                synchronized(activityLock) {
                    current.activeSessionIds.filterTo(mutableSetOf()) { sid ->
                        val owner = sessionTargets[sid]
                        (snapshotSessionId == null || sid == snapshotSessionId) &&
                            (owner == target.id || (owner == null && registry.selected.value === target))
                    }
                }
            // An aborted chat may no longer be active even though its ACP request is still pending.
            expired =
                current.permissions
                    .filter { snapshotSessionId == null || it.sessionId == snapshotSessionId }
                    .map { it.id }
                    .filterTo(mutableSetOf()) { current.permissionOwners[it] == target.id }
            if (interrupted.isEmpty()) {
                current.withoutPermissions(expired)
            } else {
                current.withoutPermissions(expired).copy(
                    activeSessionIds = current.activeSessionIds - interrupted,
                    settledSessionIds = current.settledSessionIds + interrupted,
                    mutedSessionIds = current.mutedSessionIds + interrupted,
                )
            }
        }
        expired.forEach(::notifyPermissionResolved)
        if (interrupted.isEmpty()) return
        synchronized(parentLock) { runtimeIdleSessionIds.addAll(interrupted) }
        synchronized(activityLock) {
            interrupted.forEach { sessionId ->
                lastActivityAt -= sessionId
                reportedStalls -= sessionId
                stallDetectedAt -= sessionId
                sessionTargets -= sessionId
                sessionRetries -= sessionId
            }
        }
        val detail = messages.runtimeRestartedError
        for (sessionId in interrupted) {
            val error = OpenCodeEvent.SessionError(sessionId, detail, RUNTIME_RESTARTED_ERROR_NAME)
            events.emit(target.id, error)
            appendLog(messages.eventError, detail, sessionId)
        }
        for (sessionId in interrupted) {
            val parentId = parentOf(sessionId)
            if (parentId == null || parentId !in interrupted) {
                onSessionError?.invoke(sessionId, detail, RUNTIME_RESTARTED_ERROR_NAME, target.id)
            }
        }
    }

    private fun recordActivity(sessionId: String) {
        if (sessionId.isBlank()) return
        synchronized(activityLock) {
            lastActivityAt[sessionId] = now()
            reportedStalls -= sessionId
            // Life disproves the stall, so the settle grace starts over with the next one.
            stallDetectedAt -= sessionId
            sessionRetries -= sessionId
        }
    }

    fun resolvePermission(permissionId: String) {
        mutableState.update { it.withoutPermissions(setOf(permissionId)) }
        notifyPermissionResolved(permissionId)
    }

    private fun notifyPermissionResolved(permissionId: String) {
        mutableResolvedPermissions.tryEmit(permissionId)
        onPermissionResolved?.invoke(permissionId)
    }

    /** The chat that started [sessionId], as the event stream has told it; null when it is a chat of its own or not known yet. */
    fun parentOf(sessionId: String): String? = synchronized(parentLock) { parentIds[sessionId] }

    fun markSessionRead(sessionId: String) {
        mutableState.update { current ->
            current.copy(completedSessionIds = current.completedSessionIds - sessionId)
        }
        persistUnread()
    }

    /**
     * Records a run the app started itself.
     *
     * Session state used to be derived purely from stream events, so with no event stream every
     * chat sat on the grey idle dot even while it was plainly working. The chat reports its own
     * runs here so the drawer stays truthful whether or not events are flowing.
     */
    fun markSessionRunning(
        sessionId: String,
        runtimeId: String? = registry.selected.value?.id,
    ) {
        if (sessionId.isBlank()) return
        synchronized(parentLock) { runtimeIdleSessionIds.remove(sessionId) }
        runtimeId?.let { targetId ->
            synchronized(activityLock) { sessionTargets[sessionId] = targetId }
        }
        // Opening a chat whose run is already going reports it running too. That is not progress
        // of the run, so the provider retry it is waiting out stays known for the next visit (#1084).
        val retry = synchronized(activityLock) { sessionRetries[sessionId] }.takeIf { sessionId in state.value.activeSessionIds }
        recordActivity(sessionId)
        retry?.let { synchronized(activityLock) { sessionRetries[sessionId] = it } }
        mutableState.update { current ->
            current.copy(
                activeSessionIds = current.activeSessionIds + sessionId,
                completedSessionIds = current.completedSessionIds - sessionId,
                settledSessionIds = current.settledSessionIds - sessionId,
                mutedSessionIds = current.mutedSessionIds - sessionId,
            )
        }
        persistUnread()
    }

    /** The provider retry [sessionId]'s run is waiting out, or null when it is not retrying. */
    val retryOf: (sessionId: String) -> RunRetry? = { sessionId -> synchronized(activityLock) { sessionRetries[sessionId] } }

    fun markSessionAborted(sessionId: String) {
        if (sessionId.isBlank()) return
        mutableState.update { current ->
            current.copy(
                activeSessionIds = current.activeSessionIds - sessionId,
                mutedSessionIds = current.mutedSessionIds + sessionId,
            )
        }
    }

    /** Records that a run finished, leaving the chat unread until it is opened. */
    fun markSessionFinished(
        sessionId: String,
        unread: Boolean,
    ) {
        if (sessionId.isBlank()) return
        mutableState.update { current ->
            current.copy(
                activeSessionIds = current.activeSessionIds - sessionId,
                // A retained chat also reports running=false after an interruption.
                completedSessionIds =
                    if (unread && sessionId !in current.mutedSessionIds) {
                        current.completedSessionIds + sessionId
                    } else {
                        current.completedSessionIds - sessionId
                    },
                settledSessionIds = current.settledSessionIds + sessionId,
            )
        }
        persistUnread()
    }

    private fun persistUnread() {
        unreadStore?.unreadSessionIds = mutableState.value.completedSessionIds
    }

    private suspend fun handle(
        target: RuntimeTarget,
        event: OpenCodeEvent,
    ) {
        when (event) {
            OpenCodeEvent.ServerConnected -> appendLog(messages.eventConnectedTitle, messages.eventConnectedDetail)
            is OpenCodeEvent.SessionCreated -> rememberParent(event.session.id, event.session.parentId)
            is OpenCodeEvent.SessionUpdated ->
                if (event.carriesParent) rememberParent(event.session.id, event.session.parentId)
            is OpenCodeEvent.MessagePartUpdated -> {
                if (event.settled) return
                val sessionId = event.part.sessionId ?: return
                activateSession(target, sessionId)
                when (event.part.type) {
                    "tool", "tool-invocation" -> appendLog(messages.eventTool, event.part.tool, sessionId)
                    "reasoning" -> appendLog(messages.eventReasoning, null, sessionId)
                }
            }
            is OpenCodeEvent.MessagePartDelta -> activateSession(target, event.sessionId)
            is OpenCodeEvent.PermissionAsked -> {
                val request = event.request
                appendLog(messages.eventPermission, request.permission, request.sessionId)
                activateAncestors(target, request.sessionId)
                val notify = onPermissionAsked ?: return
                val title = target.sessionTitle(request.sessionId)
                if (mutableState.value.permissionOwners[request.id] == target.id) {
                    notify(request, title, target.id)
                }
            }
            is OpenCodeEvent.SessionIdle -> handleSessionIdle(target, event.sessionId)
            is OpenCodeEvent.MessageUpdated -> activateSession(target, event.info.sessionId)
            is OpenCodeEvent.PermissionReplied -> resolvePermission(event.requestId)
            is OpenCodeEvent.SessionStatusChanged -> handleSessionStatusChanged(target, event)
            is OpenCodeEvent.SessionError -> handleSessionError(target, event)
            is OpenCodeEvent.QuestionAsked -> {
                activateSession(target, event.request.sessionId, force = true)
                appendLog(messages.eventQuestion, event.request.questions.firstOrNull()?.question, event.request.sessionId)
                onQuestionAsked?.invoke(
                    event.request,
                    target.sessionTitle(event.request.sessionId),
                    target.id,
                )
            }
            is OpenCodeEvent.QuestionReplied -> {
                onQuestionResolved?.invoke(event.requestId)
            }
            is OpenCodeEvent.Unknown -> appendLog(messages.eventUnknown, event.type)
        }
    }

    /**
     * Applies a runtime-reported status change: settles the session on idle, resurrects it
     * (and its ancestors, which may be blocked on it) on busy/retry.
     */
    private suspend fun handleSessionStatusChanged(
        target: RuntimeTarget,
        event: OpenCodeEvent.SessionStatusChanged,
    ) {
        if (event.status == "idle") {
            synchronized(parentLock) { runtimeIdleSessionIds.add(event.sessionId) }
            synchronized(activityLock) { sessionRetries -= event.sessionId }
        } else {
            synchronized(parentLock) { runtimeIdleSessionIds.remove(event.sessionId) }
            synchronized(activityLock) {
                sessionTargets[event.sessionId] = target.id
                if (event.status == "busy") {
                    sessionRetries -= event.sessionId
                } else {
                    event.retry?.let { sessionRetries[event.sessionId] = it }
                }
            }
        }
        mutableState.update { current ->
            current.copy(
                activeSessionIds =
                    if (event.status == "idle") {
                        current.activeSessionIds - event.sessionId
                    } else {
                        current.activeSessionIds + event.sessionId
                    },
                completedSessionIds =
                    if (event.status == "idle") {
                        current.completedSessionIds + event.sessionId
                    } else if (event.sessionId in current.completedSessionIds) {
                        current.completedSessionIds - event.sessionId
                    } else {
                        current.completedSessionIds
                    },
                settledSessionIds =
                    if (event.status == "idle") {
                        current.settledSessionIds + event.sessionId
                    } else {
                        current.settledSessionIds - event.sessionId
                    },
                mutedSessionIds = current.mutedSessionIds - event.sessionId,
            )
        }
        if (event.status != "idle") {
            activateAncestors(target, event.sessionId)
        }
    }

    /**
     * Settles a session the runtime reported failed, resuming its turn instead when the failure
     * is transient: a dropped provider stream, or the provider being briefly overloaded,
     * unavailable or behind a failed gateway.
     */
    private fun handleSessionError(
        target: RuntimeTarget,
        event: OpenCodeEvent.SessionError,
    ) {
        event.sessionId?.let { sessionId ->
            synchronized(parentLock) { runtimeIdleSessionIds.add(sessionId) }
            synchronized(activityLock) {
                sessionTargets -= sessionId
                sessionRetries -= sessionId
            }
            mutableState.update { current ->
                current.copy(
                    activeSessionIds = current.activeSessionIds - sessionId,
                    settledSessionIds = current.settledSessionIds + sessionId,
                    mutedSessionIds = current.mutedSessionIds + sessionId,
                )
            }
        }
        // Stopping a run on purpose is a decision, not a failure: reporting it as an error
        // left a red card up forever and notified the user of every stop. The abort paths
        // settle their own state; there is nothing to log or notify here.
        if (event.isAbort) return
        appendLog(messages.eventError, event.message, event.sessionId)
        // A dropped provider stream (ECONNRESET while reading the response) and a provider
        // that was briefly overloaded or unavailable (HTTP 502/503/504, "overloaded",
        // "service unavailable", ...) are transient by nature: the runtime, the model and
        // the task are all fine, and a later prompt usually finishes the turn. Resuming is
        // worth more than notifying about it, so the failure notification is skipped for
        // exactly the failures the resume covers; the transcript keeps the error card and
        // the activity log keeps the entry either way. Rate limits (429) and content-safety
        // refusals keep their notification, as does anything else - including a streak whose
        // resumes are exhausted. Skipping the notification also skips the crash/analytics
        // recording behind it, which is intended: a failure that resumed is not a failure,
        // and an exhausted streak reports on the failure that finally surfaces.
        val sessionId = event.sessionId
        if (sessionId != null &&
            isSafeToAutoResume(event.message) &&
            transportResumeScheduler.canResume(sessionId)
        ) {
            transportResumeScheduler.schedule(
                target,
                sessionId,
                ResumeFailure(message = event.message, name = event.name, alreadyLogged = true),
            )
        } else {
            onSessionError?.invoke(event.sessionId, event.message, event.name, target.id)
        }
    }

    /**
     * Settles a session the runtime reported idle, resuming its turn instead when the idle
     * turns out to be a dropped provider stream.
     *
     * A turn that ended that way looks exactly like this idle: the error is persisted on the
     * message rather than announced, so the idle is the only event some runtimes reliably send
     * for it. Resume it instead of announcing a completion that never happened; the scheduler
     * dedupes against the session error's own schedule when both signals arrive. A streak
     * whose resumes are exhausted surfaces as the failure it is instead - silently swallowing
     * it here would leave the turn dead with neither a resume nor a report. Asking for the
     * plan is also what ends the streak when the transcript settled cleanly, so a later drop
     * resumes at the first backoff again.
     */
    private suspend fun handleSessionIdle(
        target: RuntimeTarget,
        sessionId: String,
    ) {
        synchronized(parentLock) { runtimeIdleSessionIds.add(sessionId) }
        synchronized(activityLock) { sessionRetries -= sessionId }
        var muted = false
        mutableState.update { current ->
            muted = sessionId in current.mutedSessionIds
            current.copy(
                activeSessionIds = current.activeSessionIds - sessionId,
                completedSessionIds = current.completedSessionIds + sessionId,
                settledSessionIds = current.settledSessionIds + sessionId,
                mutedSessionIds = current.mutedSessionIds - sessionId,
            )
        }
        val resume = transportResumeScheduler.resumePlan(target, sessionId)
        if (resume != null && transportResumeScheduler.canResume(sessionId)) {
            transportResumeScheduler.schedule(
                target,
                sessionId,
                ResumeFailure(message = resume.errorMessage, name = resume.errorName),
            )
            return
        }
        if (resume != null) {
            // Muted means the session error for this same death already ran: it reported the
            // exhausted streak (or scheduled its last resume), so reporting again here would
            // double the log entry and the crash record.
            if (!muted) {
                appendLog(messages.eventError, resume.errorMessage, sessionId)
                onSessionError?.invoke(sessionId, resume.errorMessage, resume.errorName, target.id)
            }
            return
        }
        appendLog(messages.eventCompleted, null, sessionId)
        if (muted) return
        parentResolutionOf(target, sessionId).onSuccess { parentId ->
            if (parentId == null) {
                onSessionIdle?.invoke(sessionId, target.sessionTitle(sessionId), target.id)
            }
        }
    }

    /**
     * Marks a session active unless it was settled, and reports the same for every ancestor.
     *
     * A session blocked on the task tool emits nothing while its subagent works, so the runtime
     * events of the child are the only signal that the parent's turn is still in flight. Without
     * forwarding them, a parent the user navigated away from (which [markSessionFinished] then
     * settles) sat on the grey idle dot in the drawer for the subagent's entire run.
     */
    private suspend fun activateSession(
        target: RuntimeTarget,
        sessionId: String,
        force: Boolean = false,
    ) {
        if (sessionId.isBlank()) return
        var activated = false
        mutableState.update { current ->
            if (!force && (sessionId in current.settledSessionIds || sessionId in current.completedSessionIds)) {
                current
            } else {
                activated = true
                current.copy(activeSessionIds = current.activeSessionIds + sessionId)
            }
        }
        if (activated) synchronized(activityLock) { sessionTargets[sessionId] = target.id }
        activateAncestors(target, sessionId)
    }

    /**
     * Walks up the parent chain keeping every ancestor marked running. An ancestor the runtime
     * already reported idle ends the walk: its turn no longer waits on this subagent chain (only
     * experimental background subagents outlive their parent's turn).
     */
    private suspend fun activateAncestors(
        target: RuntimeTarget,
        sessionId: String,
    ) {
        var parentId = parentIdOf(target, sessionId)
        while (parentId != null) {
            if (synchronized(parentLock) { parentId in runtimeIdleSessionIds }) break
            val ancestorId = parentId
            // A parent blocked on the task tool emits nothing of its own for the subagent's whole
            // run. Its child's events are the proof it is still working, so they count as the
            // parent's activity too — otherwise the watchdog would call every long subagent run a
            // stalled parent.
            //
            // Every event that reaches here counts, including the `busy` status that
            // provesRunProgress() refuses for the session it names. A child claiming to be busy is
            // no proof about the child, but it is proof that the parent is waiting on something —
            // and a child that has genuinely wedged is still caught on its own clock.
            recordActivity(ancestorId)
            synchronized(activityLock) { sessionTargets[ancestorId] = target.id }
            mutableState.update { current ->
                current.copy(
                    activeSessionIds = current.activeSessionIds + ancestorId,
                    completedSessionIds = current.completedSessionIds - ancestorId,
                    settledSessionIds = current.settledSessionIds - ancestorId,
                )
            }
            parentId = parentIdOf(target, ancestorId)
        }
    }

    private fun rememberParent(
        sessionId: String,
        parentId: String?,
    ) {
        if (sessionId.isBlank()) return
        synchronized(parentLock) { parentIds[sessionId] = parentId }
    }

    /**
     * Parent of a subagent session. A successful lookup is cached (a top-level session caches a
     * null parent and is resolved only once); a failed lookup is not, so a transient error is
     * retried on the next event instead of permanently disabling propagation for that session.
     */
    private suspend fun parentIdOf(
        target: RuntimeTarget,
        sessionId: String,
    ): String? = parentResolutionOf(target, sessionId).getOrNull()

    private suspend fun parentResolutionOf(
        target: RuntimeTarget,
        sessionId: String,
    ): Result<String?> {
        synchronized(parentLock) {
            if (sessionId in parentIds) return Result.success(parentIds[sessionId])
        }
        // Misses the creation event when the stream reconnected mid-run; ask the runtime instead.
        return runCatching { target.session(sessionId).parentId }
            .onSuccess { parentId -> synchronized(parentLock) { parentIds[sessionId] = parentId } }
    }

    private fun appendLog(
        title: String,
        detail: String? = null,
        sessionId: String? = null,
    ) {
        mutableState.update { current ->
            current.copy(
                logs =
                    (listOf(RuntimeEventLog(title = title, detail = detail, sessionId = sessionId)) + current.logs)
                        .take(MAX_LOGS),
            )
        }
    }

    companion object {
        private const val MAX_LOGS = 100
        const val RUNTIME_RESTARTED_ERROR_NAME = "RuntimeRestarted"
    }
}

// Never diagnose a background session against a different runtime.
private fun sessionsOwnedBy(
    active: Set<String>,
    owners: Map<String, String>,
    targetId: String,
    selected: Boolean,
): Set<String> =
    active.filterTo(mutableSetOf()) { id ->
        val owner = owners[id]
        owner == targetId || (owner == null && selected)
    }

// A queued prompt or automatic retry can start another turn while a different runtime is
// selected. An error clears the owner, so allow busy to reclaim a settled session in that case.
private fun OpenCodeEvent.tracksBackgroundRun(
    id: String,
    owner: String?,
    targetId: String,
    state: RuntimeActivityState,
): Boolean {
    val active = owner == targetId && id in state.activeSessionIds
    return when (this) {
        is OpenCodeEvent.SessionStatusChanged ->
            when (status) {
                "busy", "retry" -> owner == targetId || (owner == null && id in state.settledSessionIds)
                "idle" -> active
                else -> false
            }
        is OpenCodeEvent.PermissionReplied -> state.permissionOwners[requestId] == targetId
        is OpenCodeEvent.QuestionReplied -> owner == targetId
        is OpenCodeEvent.PermissionAsked, is OpenCodeEvent.QuestionAsked -> active
        is OpenCodeEvent.SessionIdle, is OpenCodeEvent.SessionError -> active
        else -> false
    }
}

private fun RuntimeTarget.eventsWithRetry(
    retryDelayMillis: Long,
    maxRetryDelayMillis: Long,
    onError: (Throwable) -> Unit,
): Flow<OpenCodeEvent> =
    flow { emitAll(events()) }
        .retryWhen { error, attempt ->
            onError(error)
            if (retryDelayMillis > 0L) {
                val backoff =
                    (retryDelayMillis * (1L shl attempt.toInt().coerceAtMost(4)))
                        .coerceAtMost(maxRetryDelayMillis)
                delay(backoff)
            }
            true
        }

private suspend fun RuntimeTarget.sessionTitle(sessionId: String): String? =
    runCatching { session(sessionId).title.trim().takeIf(String::isNotEmpty) }.getOrNull()

private fun OpenCodeEvent.isRuntimeRestart(): Boolean =
    this is OpenCodeEvent.SessionError && name == RuntimeActivityRepository.RUNTIME_RESTARTED_ERROR_NAME
