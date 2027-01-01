package com.yugahashimoto.andcode.data.repository

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageError
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.api.QuestionPrompt
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.core.api.RunRetry
import com.yugahashimoto.andcode.core.diagnostics.StallReason
import com.yugahashimoto.andcode.data.connection.ConnectionProfile
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeConnectionStore
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeActivityRepositoryTest {
    private companion object {
        const val RESUME_SESSION_ID = "ses-resume"
        const val PROVIDER_TRANSPORT = "provider.transport"
        const val DROP_MESSAGE_1 = "m-drop-1"
        const val DROP_MESSAGE_2 = "m-drop-2"
        const val DROP_MESSAGE_3 = "m-drop-3"
        const val DROP_MESSAGE_4 = "m-drop-4"
        const val DROPPED_PROVIDER_STREAM =
            "Connection lost while reading the response: ECONNRESET: The socket connection was closed unexpectedly."
        const val OVERLOADED_PROVIDER = "Service temporarily overloaded"
        const val RATE_LIMITED_PROVIDER = "HTTP 429 Too Many Requests"
        const val CONTENT_SAFETY_REFUSAL = "content safety policy violation"
    }

    @Test
    fun `opens events for the selected runtime without waiting for a connected state`() =
        runTest {
            // REST calls work regardless of the runtime's connection flag, so gating the stream on
            // it left runtimes that never reported Connected permanently event-less.
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val repository = RuntimeActivityRepository(registry, TestScope(dispatcher))

            advanceUntilIdle()

            assertEquals(1, target.eventCalls)

            target.eventFlow.emit(OpenCodeEvent.ServerConnected)
            advanceUntilIdle()

            assertEquals("Event connection", repository.state.value.logs.single().title)
        }

    @Test
    fun `retries events after stream failure`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target =
                FakeTarget(requireConnected = false).apply {
                    eventFlows += flow { throw IllegalStateException("stream dropped") }
                    eventFlows += eventFlow
                }
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = TestScope(dispatcher),
                    retryDelayMillis = 1L,
                )

            advanceUntilIdle()

            assertEquals(2, target.eventCalls)
            assertEquals("stream dropped", repository.state.value.streamError)

            target.eventFlow.emit(OpenCodeEvent.ServerConnected)
            advanceUntilIdle()

            assertEquals(null, repository.state.value.streamError)
            assertEquals("Event connection", repository.state.value.logs.single().title)
        }

    @Test
    fun `runtime state churn never restarts the event stream`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            RuntimeActivityRepository(registry, TestScope(dispatcher))

            advanceUntilIdle()
            assertEquals(1, target.eventCalls)

            // Health rechecks and short drops must not tear the live stream down; the stream's own
            // retry handles a connection that genuinely died.
            target.state.value = RuntimeState.Connecting
            advanceUntilIdle()
            target.state.value = RuntimeState.Connected("1.18.3")
            advanceUntilIdle()
            target.state.value = RuntimeState.Disconnected
            advanceUntilIdle()

            assertEquals(1, target.eventCalls)
        }

    @Test
    fun `losing the runtime clears activity but keeps unread markers`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val repository = RuntimeActivityRepository(registry, TestScope(dispatcher))
            advanceUntilIdle()

            target.state.value = RuntimeState.Connected("1.18.3")
            advanceUntilIdle()

            repository.markSessionRunning("ses_running")
            repository.markSessionFinished("ses_done", unread = true)

            target.state.value = RuntimeState.Disconnected
            advanceUntilIdle()

            assertTrue(repository.state.value.activeSessionIds.isEmpty())
            assertEquals(setOf("ses_done"), repository.state.value.completedSessionIds)
        }

    @Test
    fun `a chat reports its own run so the drawer works without events`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val repository = RuntimeActivityRepository(registry, TestScope(dispatcher))
            advanceUntilIdle()

            repository.markSessionRunning("ses_1")
            assertEquals(setOf("ses_1"), repository.state.value.activeSessionIds)

            repository.markSessionFinished("ses_1", unread = true)
            assertTrue(repository.state.value.activeSessionIds.isEmpty())
            assertEquals(setOf("ses_1"), repository.state.value.completedSessionIds)

            repository.markSessionRead("ses_1")
            assertTrue(repository.state.value.completedSessionIds.isEmpty())
        }

    @Test
    fun `late message events do not resurrect a chat finished locally`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val repository = RuntimeActivityRepository(registry, TestScope(dispatcher))
            advanceUntilIdle()

            repository.markSessionRunning("ses_1")
            repository.markSessionFinished("ses_1", unread = false)
            target.eventFlow.emit(
                OpenCodeEvent.MessageUpdated(
                    OpenCodeMessageInfo(
                        id = "msg_final",
                        sessionId = "ses_1",
                        role = "assistant",
                    ),
                ),
            )
            advanceUntilIdle()

            assertTrue(repository.state.value.activeSessionIds.isEmpty())
        }

    @Test
    fun `a new busy status can reactivate a previously settled chat`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val repository = RuntimeActivityRepository(registry, TestScope(dispatcher))
            advanceUntilIdle()

            repository.markSessionRunning("ses_1")
            repository.markSessionFinished("ses_1", unread = true)
            target.eventFlow.emit(OpenCodeEvent.SessionStatusChanged("ses_1", "busy"))
            advanceUntilIdle()

            assertEquals(setOf("ses_1"), repository.state.value.activeSessionIds)
            assertTrue(repository.state.value.completedSessionIds.isEmpty())
        }

    @Test
    fun `local OpenCode completes only the finished background chat across runtime switches`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val current = FakeTarget(id = "opencode", agent = LocalAgent.OPEN_CODE)
            val finishing = "finishing-chat"
            val ongoing = "ongoing-chat"
            val foreign = "other-runtime-chat"
            current.sessions = listOf(finishing, ongoing).map { OpenCodeSession(id = it, title = it) }
            val next = FakeTarget(id = "codex")
            current.state.value = RuntimeState.Connected("1.0")
            next.state.value = RuntimeState.Connected("1.0")
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = current.id),
                    localTarget = current,
                    additionalTargets = listOf(next),
                    remoteFactory = { error("unused") },
                )
            val completions = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry,
                    TestScope(dispatcher),
                    onSessionIdle = { id, _, _ -> completions.add(id) },
                )
            advanceUntilIdle()

            current.eventFlow.emit(OpenCodeEvent.SessionStatusChanged(finishing, "busy"))
            current.eventFlow.emit(OpenCodeEvent.SessionStatusChanged(ongoing, "busy"))
            runCurrent()
            registry.select(next.id)
            runCurrent()
            next.eventFlow.emit(OpenCodeEvent.SessionStatusChanged(foreign, "busy"))
            runCurrent()
            current.eventFlow.emit(OpenCodeEvent.SessionStatusChanged("unrelated", "busy"))
            current.eventFlow.emit(OpenCodeEvent.SessionIdle(foreign))
            current.eventFlow.emit(OpenCodeEvent.SessionIdle(finishing))
            current.eventFlow.emit(OpenCodeEvent.SessionStatusChanged(finishing, "idle"))
            runCurrent()

            assertEquals(setOf(ongoing, foreign), repository.state.value.activeSessionIds)
            assertEquals(setOf(finishing), repository.state.value.completedSessionIds)
            assertEquals(listOf(finishing), completions)

            current.eventFlow.emit(OpenCodeEvent.SessionStatusChanged(finishing, "busy"))
            runCurrent()
            assertEquals(setOf(finishing, ongoing, foreign), repository.state.value.activeSessionIds)
            repository.markSessionRunning(finishing, current.id)
            current.eventFlow.emit(OpenCodeEvent.SessionIdle(finishing))
            runCurrent()
            assertEquals(setOf(ongoing, foreign), repository.state.value.activeSessionIds)
            assertEquals(listOf(finishing, finishing), completions)

            registry.select(current.id)
            runCurrent()
            assertEquals(1, current.eventCalls)
            current.eventFlow.emit(OpenCodeEvent.SessionIdle(ongoing))
            runCurrent()
            assertEquals(setOf(foreign), repository.state.value.activeSessionIds)
            assertEquals(listOf(finishing, finishing, ongoing), completions)
        }

    @Test
    fun `background OpenCode session is not diagnosed against another selected runtime`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val local = FakeTarget(id = "opencode", agent = LocalAgent.OPEN_CODE)
            val other = FakeTarget(id = "codex")
            local.state.value = RuntimeState.Connected("1.0")
            other.state.value = RuntimeState.Connected("1.0")
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = local.id),
                    localTarget = local,
                    additionalTargets = listOf(other),
                    remoteFactory = { error("unused") },
                )
            val scope = TestScope(dispatcher)
            val stalled = mutableListOf<Pair<String, String>>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = scope,
                    onSessionStalled = { sessionId, _, _, runtimeId -> stalled += sessionId to runtimeId },
                    stallThresholdMillis = 1_000L,
                    stallCheckIntervalMillis = 100L,
                    now = { testScheduler.currentTime },
                )
            try {
                advanceTimeBy(200L)
                runCurrent()
                repository.markSessionRunning("background-chat", local.id)
                registry.select(other.id)
                runCurrent()

                advanceTimeBy(2_000L)
                runCurrent()

                assertTrue("background-chat" in repository.state.value.activeSessionIds)
                assertTrue(stalled.isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `background OpenCode progress keeps the session from stalling when selected again`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val local = FakeTarget(id = "opencode", agent = LocalAgent.OPEN_CODE)
            val other = FakeTarget(id = "codex")
            local.state.value = RuntimeState.Connected("1.0")
            other.state.value = RuntimeState.Connected("1.0")
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = local.id),
                    localTarget = local,
                    additionalTargets = listOf(other),
                    remoteFactory = { error("unused") },
                )
            val scope = TestScope(dispatcher)
            val stalled = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = scope,
                onSessionStalled = { sessionId, _, _, _ -> stalled += sessionId },
                stallThresholdMillis = 1_000L,
                stallCheckIntervalMillis = 100L,
                now = { testScheduler.currentTime },
            ).markSessionRunning("background-chat", local.id)
            try {
                advanceTimeBy(200L)
                runCurrent()
                registry.select(other.id)
                runCurrent()

                advanceTimeBy(500L)
                local.eventFlow.emit(
                    OpenCodeEvent.MessagePartDelta(
                        sessionId = "background-chat",
                        messageId = "m1",
                        partId = "p1",
                        field = "text",
                        delta = "still working",
                    ),
                )
                runCurrent()
                advanceTimeBy(200L)
                local.eventFlow.emit(
                    OpenCodeEvent.MessagePartDelta(
                        sessionId = "background-chat",
                        messageId = "m1",
                        partId = "p1",
                        field = "text",
                        delta = " more",
                    ),
                )
                runCurrent()

                registry.select(local.id)
                runCurrent()
                advanceTimeBy(600L)
                runCurrent()

                assertTrue(stalled.isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `queued OpenCode approvals follow their runtime across switches and expire even after abort`() =
        runTest {
            val local = FakeTarget(agent = LocalAgent.OPEN_CODE)
            val other = FakeTarget(id = "other")
            local.state.value = RuntimeState.Connected("1.0")
            other.state.value = RuntimeState.Connected("1.0")
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = local.id),
                    localTarget = local,
                    additionalTargets = listOf(other),
                    remoteFactory = { error("unused") },
                )
            val notified = mutableListOf<String>()
            val cancelled = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry,
                    backgroundScope,
                    onPermissionAsked = { _, _, owner -> notified.add(owner) },
                    onPermissionResolved = { cancelled.add(it) },
                )
            val localEvents = mutableListOf<OpenCodeEvent>()
            val otherEvents = mutableListOf<OpenCodeEvent>()
            backgroundScope.launch { repository.events.forRuntime(local.id).collect { localEvents.add(it) } }
            backgroundScope.launch { repository.events.forRuntime(other.id).collect { otherEvents.add(it) } }
            runCurrent()
            val request = PermissionRequest("p1", "queued", "bash")
            repository.markSessionRunning("queued")
            registry.select(other.id)
            runCurrent()
            local.eventFlow.emit(OpenCodeEvent.SessionIdle("queued"))
            local.eventFlow.emit(OpenCodeEvent.SessionStatusChanged("queued", "busy"))
            local.eventFlow.emit(OpenCodeEvent.PermissionAsked(request.copy(sessionId = "unknown")))
            local.eventFlow.emit(OpenCodeEvent.PermissionAsked(request))
            runCurrent()
            assertEquals(listOf(local.id), notified)
            assertEquals(request, localEvents.filterIsInstance<OpenCodeEvent.PermissionAsked>().single().request)
            assertTrue(otherEvents.isEmpty())
            registry.select(local.id)
            runCurrent()
            assertEquals(listOf(request), repository.state.value.permissionsFor(local.id, "queued"))
            registry.select(other.id)
            runCurrent()
            local.eventFlow.emit(OpenCodeEvent.PermissionReplied("queued", "p1"))
            local.eventFlow.emit(OpenCodeEvent.PermissionAsked(request.copy(id = "p2")))
            runCurrent()
            assertEquals(listOf("p1"), cancelled)
            repository.markSessionAborted("queued")
            local.processExitFlow.emit(Unit)
            runCurrent()
            assertEquals(listOf("p1", "p2"), cancelled)
            assertTrue(repository.state.value.permissions.isEmpty())
            assertTrue(repository.state.value.permissionOwners.isEmpty())
        }

    @Test
    fun `approval resolved while looking up its title is not reposted`() =
        runTest {
            val target = FakeTarget(agent = LocalAgent.OPEN_CODE)
            target.state.value = RuntimeState.Connected("1.0")
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val notifications = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry,
                    backgroundScope,
                    onPermissionAsked = { request, _, _ -> notifications.add(request.id) },
                )
            val observed = mutableListOf<OpenCodeEvent>()
            backgroundScope.launch { repository.events.forRuntime(target.id).collect { observed.add(it) } }
            runCurrent()
            val gate = CompletableDeferred<Unit>()
            target.lookupGate = gate
            target.eventFlow.emit(OpenCodeEvent.PermissionAsked(PermissionRequest("p", "s", "bash")))
            runCurrent()
            assertTrue(observed.single() is OpenCodeEvent.PermissionAsked)
            repository.resolvePermission("p")
            gate.complete(Unit)
            runCurrent()
            assertTrue(notifications.isEmpty())
            assertTrue(repository.state.value.permissions.isEmpty())
        }

    @Test
    fun `each interrupted chat reloads only when its own snapshot is ready`() =
        runTest {
            val target = FakeTarget(agent = LocalAgent.OPEN_CODE)
            target.state.value = RuntimeState.Connected("1.0")
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val repository = RuntimeActivityRepository(registry, backgroundScope)
            val events = mutableListOf<OpenCodeEvent>()
            backgroundScope.launch { repository.events.forRuntime(target.id).collect { events.add(it) } }
            runCurrent()
            repository.markSessionRunning("a")
            repository.markSessionRunning("b")
            target.eventFlow.emit(OpenCodeEvent.SessionError("b", null, "RuntimeRestarted"))
            runCurrent()
            assertEquals(setOf("a"), repository.state.value.activeSessionIds)
            assertEquals("b", (events.single() as OpenCodeEvent.SessionError).sessionId)
            target.eventFlow.emit(OpenCodeEvent.SessionError("a", null, "RuntimeRestarted"))
            runCurrent()
            target.processExitFlow.emit(Unit)
            runCurrent()
            assertEquals(listOf("b", "a"), events.filterIsInstance<OpenCodeEvent.SessionError>().map { it.sessionId })
        }

    @Test
    fun `background OpenCode exit interrupts once and leaves the selected runtime alone`() =
        runTest {
            val local = FakeTarget(agent = LocalAgent.OPEN_CODE)
            val selected = FakeTarget(id = "foreground")
            local.state.value = RuntimeState.Connected("1.0")
            selected.state.value = RuntimeState.Connected("1.0")
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = local.id),
                    localTarget = local,
                    additionalTargets = listOf(selected),
                    remoteFactory = { error("unused") },
                )
            val errors = mutableListOf<String?>()
            val completed = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry,
                    backgroundScope,
                    onSessionError = { _, _, name, _ -> errors.add(name) },
                    onSessionIdle = { id, _, _ -> completed.add(id) },
                )
            val events = mutableListOf<OpenCodeEvent>()
            backgroundScope.launch { repository.events.forRuntime(local.id).collect { events.add(it) } }
            runCurrent()
            val interrupted = "interrupted-chat"
            repository.markSessionRunning(interrupted)
            registry.select(selected.id)
            runCurrent()
            val request = PermissionRequest(id = "keep", sessionId = "foreground-chat", permission = "bash")
            selected.eventFlow.emit(OpenCodeEvent.PermissionAsked(request))
            runCurrent()
            local.eventFlow.emit(OpenCodeEvent.SessionError(interrupted, null, "RuntimeRestarted"))
            runCurrent()
            assertEquals(listOf<String?>("RuntimeRestarted"), errors)
            // The retained chat reports running=false while the user is on another runtime.
            repository.markSessionFinished(interrupted, unread = true)
            assertTrue(repository.state.value.completedSessionIds.isEmpty())
            local.processExitFlow.emit(Unit)
            runCurrent()
            local.eventFlow.emit(OpenCodeEvent.SessionIdle(interrupted))
            local.eventFlow.emit(OpenCodeEvent.SessionStatusChanged(interrupted, "idle"))
            runCurrent()

            assertEquals(setOf(request.sessionId), repository.state.value.activeSessionIds)
            assertEquals(listOf(request), repository.state.value.permissions)
            assertTrue(repository.state.value.completedSessionIds.isEmpty())
            assertTrue(completed.isEmpty())
            assertEquals(listOf<String?>(RuntimeActivityRepository.RUNTIME_RESTARTED_ERROR_NAME), errors)
            assertTrue(events.none { it is OpenCodeEvent.SessionIdle })
            assertEquals(interrupted, events.filterIsInstance<OpenCodeEvent.SessionError>().single().sessionId)
            registry.select(local.id)
            runCurrent()
            assertEquals(1, local.processExitFlow.subscriptionCount.value)
        }

    @Test
    fun `switching runtimes keeps an in-flight session active`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val current = FakeTarget(id = "opencode", requireConnected = false)
            val next = FakeTarget(id = "claude", requireConnected = false)
            current.state.value = RuntimeState.Connected("1.0")
            next.state.value = RuntimeState.Connected("1.0")
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = current.id),
                    localTarget = current,
                    additionalTargets = listOf(next),
                    remoteFactory = { error("unused") },
                )
            val repository = RuntimeActivityRepository(registry, TestScope(dispatcher))
            advanceUntilIdle()

            repository.markSessionRunning("session-in-flight")
            registry.select(next.id)
            runCurrent()

            assertEquals(setOf("session-in-flight"), repository.state.value.activeSessionIds)
            assertTrue(repository.state.value.completedSessionIds.isEmpty())
        }

    @Test
    fun `unread markers are restored from the store on startup`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val unread = FakeUnreadStore(setOf("ses_old"))

            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = TestScope(dispatcher),
                    unreadStore = unread,
                )
            advanceUntilIdle()

            assertEquals(setOf("ses_old"), repository.state.value.completedSessionIds)

            repository.markSessionRead("ses_old")
            assertTrue(unread.unreadSessionIds.isEmpty())
        }

    @Test
    fun `resolving a permission cancels its notification and tells other surfaces`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val cancelled = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = TestScope(dispatcher),
                    onPermissionResolved = { cancelled += it },
                )
            val observed = mutableListOf<String>()
            val collector =
                launch(dispatcher) {
                    repository.resolvedPermissions.collect { observed += it }
                }
            // runCurrent, not advanceUntilIdle: the event stream retries with a backoff delay
            // forever, so advancing virtual time here would never go idle.
            runCurrent()

            repository.resolvePermission("perm-1")
            runCurrent()

            assertEquals("notification cancel callback", listOf("perm-1"), cancelled)
            assertEquals("resolvedPermissions subscribers", listOf("perm-1"), observed)
            collector.cancel()
        }

    @Test
    fun `a question event raises the notification callback`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val asked = mutableListOf<Pair<QuestionRequest, String>>()
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                onQuestionAsked = { request, _, runtimeId -> asked += request to runtimeId },
            )
            advanceUntilIdle()

            target.eventFlow.emit(
                OpenCodeEvent.QuestionAsked(
                    QuestionRequest(
                        id = "q-1",
                        sessionId = "ses_1",
                        questions = listOf(QuestionPrompt(question = "Which framework?")),
                    ),
                ),
            )
            advanceUntilIdle()

            assertEquals(listOf("q-1"), asked.map { it.first.id })
            // The notification needs the runtime to open the right chat, so it travels with the ask.
            assertEquals(listOf(target.id), asked.map { it.second })
        }

    @Test
    fun `session idle raises the completion callback for top-level sessions`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.sessions = listOf(OpenCodeSession(id = "ses_1", title = "Main"))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val completed = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                onSessionIdle = { sessionId, _, _ -> completed += sessionId },
            )
            advanceUntilIdle()

            target.eventFlow.emit(OpenCodeEvent.SessionIdle("ses_1"))
            advanceUntilIdle()

            assertEquals(listOf("ses_1"), completed)
        }

    @Test
    fun `session idle suppresses the completion callback for subagent sessions`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.sessions =
                listOf(OpenCodeSession(id = "child_1", parentId = "ses_1", title = "Explore"))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val completed = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                onSessionIdle = { sessionId, _, _ -> completed += sessionId },
            )
            advanceUntilIdle()

            target.eventFlow.emit(OpenCodeEvent.SessionIdle("child_1"))
            advanceUntilIdle()

            assertTrue(completed.isEmpty())
        }

    @Test
    fun `session idle without a resolvable session does not notify`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val completed = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                onSessionIdle = { sessionId, _, _ -> completed += sessionId },
            )
            advanceUntilIdle()

            target.eventFlow.emit(OpenCodeEvent.SessionIdle("unknown"))
            advanceUntilIdle()

            assertTrue(completed.isEmpty())
        }

    @Test
    fun `a session error mutes the completion callback for the trailing idle`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.sessions = listOf(OpenCodeSession(id = "ses_1", title = "Main"))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val completed = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = TestScope(dispatcher),
                    onSessionIdle = { sessionId, _, _ -> completed += sessionId },
                )
            advanceUntilIdle()

            target.eventFlow.emit(OpenCodeEvent.SessionError("ses_1", "boom"))
            advanceUntilIdle()
            target.eventFlow.emit(OpenCodeEvent.SessionIdle("ses_1"))
            advanceUntilIdle()

            assertTrue(completed.isEmpty())
            assertTrue(repository.state.value.mutedSessionIds.isEmpty())
        }

    @Test
    fun `a muted session notifies again once a new run starts`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.sessions = listOf(OpenCodeSession(id = "ses_1", title = "Main"))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val completed = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                onSessionIdle = { sessionId, _, _ -> completed += sessionId },
            )
            advanceUntilIdle()

            target.eventFlow.emit(OpenCodeEvent.SessionError("ses_1", "boom"))
            target.eventFlow.emit(OpenCodeEvent.SessionIdle("ses_1"))
            advanceUntilIdle()
            target.eventFlow.emit(OpenCodeEvent.SessionStatusChanged("ses_1", "busy"))
            target.eventFlow.emit(OpenCodeEvent.SessionIdle("ses_1"))
            advanceUntilIdle()

            assertEquals(listOf("ses_1"), completed)
        }

    @Test
    fun `markSessionAborted mutes the completion callback for the trailing idle`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.sessions = listOf(OpenCodeSession(id = "ses_1", title = "Main"))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val completed = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = TestScope(dispatcher),
                    onSessionIdle = { sessionId, _, _ -> completed += sessionId },
                )
            advanceUntilIdle()

            repository.markSessionRunning("ses_1")
            repository.markSessionAborted("ses_1")
            target.eventFlow.emit(OpenCodeEvent.SessionIdle("ses_1"))
            advanceUntilIdle()

            assertTrue(completed.isEmpty())
            assertTrue(repository.state.value.activeSessionIds.isEmpty())
        }

    @Test
    fun `late tool events after a session error do not resurrect activity`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val repository = RuntimeActivityRepository(registry, TestScope(dispatcher))
            advanceUntilIdle()

            target.eventFlow.emit(OpenCodeEvent.SessionError("ses_1", "API disconnected"))
            advanceUntilIdle()
            target.eventFlow.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "tool-1",
                        sessionId = "ses_1",
                        type = "tool",
                        tool = "Bash",
                    ),
                ),
            )
            advanceUntilIdle()

            assertTrue(repository.state.value.activeSessionIds.isEmpty())
        }

    /**
     * A provider stream that resets mid-answer (ECONNRESET) ends the turn with the error
     * persisted on the message. The runtime does not retry it, so the repository resumes the
     * turn itself - on the failed message's own model - instead of notifying a failure the
     * resume already covers.
     */
    @Test
    fun `a turn dropped by a reset provider connection is resumed without a failure notification`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.messages = listOf(assistantTransportsError(id = "m-drop", sessionId = RESUME_SESSION_ID))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val failed = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                onSessionError = { sessionId, _, _, _ -> failed += sessionId.orEmpty() },
                transportResumeDelaysMillis = listOf(1_000L),
            )
            advanceUntilIdle()

            target.eventFlow.emit(
                OpenCodeEvent.SessionError(
                    RESUME_SESSION_ID,
                    DROPPED_PROVIDER_STREAM,
                    name = PROVIDER_TRANSPORT,
                ),
            )
            advanceUntilIdle()

            val sent = target.sentPrompts.single()
            assertEquals(RESUME_SESSION_ID, sent.first)
            assertEquals(TRANSPORT_RESUME_PROMPT, sent.second.text)
            assertEquals("opencode-go", sent.second.providerId)
            assertEquals("deepseek-v4.1-flash", sent.second.modelId)
            assertTrue(failed.isEmpty())
        }

    /**
     * A provider that was briefly overloaded or unavailable leaves the turn just as dead as a
     * dropped socket, and a later prompt resumes it fine. The repository's existing resume loop
     * covers it too, instead of notifying a failure the retry already clears.
     */
    @Test
    fun `a turn ended by a briefly overloaded provider is resumed without a failure notification`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.messages =
                listOf(assistantTransportsError(id = "m-overload", sessionId = RESUME_SESSION_ID, message = OVERLOADED_PROVIDER))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val failed = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                onSessionError = { sessionId, _, _, _ -> failed += sessionId.orEmpty() },
                transportResumeDelaysMillis = listOf(1_000L),
            )
            advanceUntilIdle()

            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, OVERLOADED_PROVIDER, name = PROVIDER_TRANSPORT),
            )
            advanceUntilIdle()

            val sent = target.sentPrompts.single()
            assertEquals(RESUME_SESSION_ID, sent.first)
            assertEquals(TRANSPORT_RESUME_PROMPT, sent.second.text)
            assertTrue(failed.isEmpty())
        }

    /** A rate limit is not a dead turn a retry can clear, so it keeps its notification and no resume. */
    @Test
    fun `a rate-limited session error notifies and is not resumed`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.messages =
                listOf(assistantTransportsError(id = "m-rate", sessionId = RESUME_SESSION_ID, message = RATE_LIMITED_PROVIDER))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val failed = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                onSessionError = { sessionId, _, _, _ -> failed += sessionId.orEmpty() },
                transportResumeDelaysMillis = listOf(1_000L),
            )
            advanceUntilIdle()

            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, RATE_LIMITED_PROVIDER, name = PROVIDER_TRANSPORT),
            )
            advanceUntilIdle()

            assertTrue(target.sentPrompts.isEmpty())
            assertEquals(listOf(RESUME_SESSION_ID), failed)
        }

    /**
     * A screening service that could not be reached did not refuse anything, so the turn is resumed
     * with the same bounded backoff as any other provider outage (#682).
     */
    @Test
    fun `a temporarily unavailable content-safety screening is resumed without a failure notification`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            val screeningUnavailable = "The session failed: content safety screening is temporarily unavailable"
            target.messages =
                listOf(assistantTransportsError(id = "m-screening", sessionId = RESUME_SESSION_ID, message = screeningUnavailable))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val failed = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                onSessionError = { sessionId, _, _, _ -> failed += sessionId.orEmpty() },
                transportResumeDelaysMillis = listOf(1_000L),
            )
            advanceUntilIdle()

            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, screeningUnavailable, name = PROVIDER_TRANSPORT),
            )
            advanceUntilIdle()

            val sent = target.sentPrompts.single()
            assertEquals(RESUME_SESSION_ID, sent.first)
            assertEquals(TRANSPORT_RESUME_PROMPT, sent.second.text)
            assertTrue(failed.isEmpty())
        }

    /** Replaying a content-safety refusal cannot help, so it keeps its notification and no resume. */
    @Test
    fun `a content-safety session error notifies and is not resumed`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.messages =
                listOf(assistantTransportsError(id = "m-safety", sessionId = RESUME_SESSION_ID, message = CONTENT_SAFETY_REFUSAL))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val failed = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                onSessionError = { sessionId, _, _, _ -> failed += sessionId.orEmpty() },
                transportResumeDelaysMillis = listOf(1_000L),
            )
            advanceUntilIdle()

            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, CONTENT_SAFETY_REFUSAL, name = PROVIDER_TRANSPORT),
            )
            advanceUntilIdle()

            assertTrue(target.sentPrompts.isEmpty())
            assertEquals(listOf(RESUME_SESSION_ID), failed)
        }

    /** The overload resume shares the dropped-connection streak: three resumes, then the failure surfaces. */
    @Test
    fun `three overload resumes then the failure is reported`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.messages =
                listOf(assistantTransportsError(id = DROP_MESSAGE_1, sessionId = RESUME_SESSION_ID, message = OVERLOADED_PROVIDER))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val failed = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                onSessionError = { sessionId, _, _, _ -> failed += sessionId.orEmpty() },
                transportResumeDelaysMillis = listOf(0L, 0L, 0L),
            )
            advanceUntilIdle()

            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, OVERLOADED_PROVIDER, name = PROVIDER_TRANSPORT),
            )
            advanceUntilIdle()
            assertEquals(1, target.sentPrompts.size)
            assertTrue(failed.isEmpty())

            target.messages =
                listOf(assistantTransportsError(id = DROP_MESSAGE_2, sessionId = RESUME_SESSION_ID, message = OVERLOADED_PROVIDER))
            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, OVERLOADED_PROVIDER, name = PROVIDER_TRANSPORT),
            )
            advanceUntilIdle()
            assertEquals(2, target.sentPrompts.size)
            assertTrue(failed.isEmpty())

            target.messages =
                listOf(assistantTransportsError(id = DROP_MESSAGE_3, sessionId = RESUME_SESSION_ID, message = OVERLOADED_PROVIDER))
            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, OVERLOADED_PROVIDER, name = PROVIDER_TRANSPORT),
            )
            advanceUntilIdle()
            assertEquals(3, target.sentPrompts.size)
            assertTrue(failed.isEmpty())

            target.messages =
                listOf(assistantTransportsError(id = DROP_MESSAGE_4, sessionId = RESUME_SESSION_ID, message = OVERLOADED_PROVIDER))
            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, OVERLOADED_PROVIDER, name = PROVIDER_TRANSPORT),
            )
            advanceUntilIdle()

            assertEquals(3, target.sentPrompts.size)
            assertEquals(listOf(RESUME_SESSION_ID), failed)
        }

    /** The same drop reported only as an idle (no session.error) is resumed from the transcript. */
    @Test
    fun `a transport-dropped turn reported only as idle is still resumed`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.messages = listOf(assistantTransportsError(id = "m-drop", sessionId = RESUME_SESSION_ID))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                transportResumeDelaysMillis = listOf(1_000L),
            )
            advanceUntilIdle()

            target.eventFlow.emit(OpenCodeEvent.SessionIdle(RESUME_SESSION_ID))
            advanceUntilIdle()

            assertEquals(listOf(RESUME_SESSION_ID), target.sentPrompts.map { it.first })
        }

    /**
     * The resume budget is per failure streak, not per failed message: a provider that resets
     * every attempt produces a fresh message id each time, and counting by message would hand
     * it a fresh budget forever, silently. Once the streak is exhausted the failure surfaces
     * through the ordinary notification again.
     */
    @Test
    fun `an exhausted resume streak surfaces the failure instead of resuming forever`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.messages = listOf(assistantTransportsError(id = DROP_MESSAGE_1, sessionId = RESUME_SESSION_ID))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val failed = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                onSessionError = { sessionId, _, _, _ -> failed += sessionId.orEmpty() },
                transportResumeDelaysMillis = listOf(0L),
            )
            advanceUntilIdle()

            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, DROPPED_PROVIDER_STREAM, name = PROVIDER_TRANSPORT),
            )
            advanceUntilIdle()
            assertEquals(1, target.sentPrompts.size)
            assertTrue(failed.isEmpty())

            // The resume itself drops the same way: a new message, the same streak.
            target.messages = listOf(assistantTransportsError(id = DROP_MESSAGE_2, sessionId = RESUME_SESSION_ID))
            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, DROPPED_PROVIDER_STREAM, name = PROVIDER_TRANSPORT),
            )
            advanceUntilIdle()

            assertEquals(1, target.sentPrompts.size)
            assertEquals(listOf(RESUME_SESSION_ID), failed)
        }

    /**
     * A clean completion ends the failure streak: the same session dropped again after a
     * successful turn is resumed at the first backoff instead of staying exhausted for the
     * rest of the process. The idle that reports the clean completion is what resets it.
     */
    @Test
    fun `a clean completion resets the resume streak so the next drop resumes again`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.messages = listOf(assistantTransportsError(id = DROP_MESSAGE_1, sessionId = RESUME_SESSION_ID))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val failed = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                onSessionError = { sessionId, _, _, _ -> failed += sessionId.orEmpty() },
                transportResumeDelaysMillis = listOf(0L),
            )
            advanceUntilIdle()

            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, DROPPED_PROVIDER_STREAM, name = PROVIDER_TRANSPORT),
            )
            advanceUntilIdle()
            assertEquals(1, target.sentPrompts.size)

            // The resumed turn finishes cleanly; its idle ends the streak.
            target.messages =
                listOf(
                    OpenCodeMessage(
                        info = OpenCodeMessageInfo(id = "m-clean", sessionId = RESUME_SESSION_ID, role = "assistant"),
                        parts = emptyList(),
                    ),
                )
            target.eventFlow.emit(OpenCodeEvent.SessionIdle(RESUME_SESSION_ID))
            advanceUntilIdle()

            // Dropped again later: resumed at the first backoff, still without a notification.
            target.messages = listOf(assistantTransportsError(id = DROP_MESSAGE_2, sessionId = RESUME_SESSION_ID))
            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, DROPPED_PROVIDER_STREAM, name = PROVIDER_TRANSPORT),
            )
            advanceUntilIdle()

            assertEquals(2, target.sentPrompts.size)
            assertTrue(failed.isEmpty())
        }

    /**
     * The idle-only twin of the exhausted-streak test: a runtime that reports the drop solely
     * as an idle must surface the exhausted failure through the error channel rather than
     * swallowing it as a completion.
     */
    @Test
    fun `an exhausted streak reported only as idle surfaces as a failure`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.messages = listOf(assistantTransportsError(id = DROP_MESSAGE_1, sessionId = RESUME_SESSION_ID))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val failed = mutableListOf<String>()
            val completed = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                onSessionIdle = { sessionId, _, _ -> completed += sessionId },
                onSessionError = { sessionId, _, _, _ -> failed += sessionId.orEmpty() },
                transportResumeDelaysMillis = listOf(0L),
            )
            advanceUntilIdle()

            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, DROPPED_PROVIDER_STREAM, name = PROVIDER_TRANSPORT),
            )
            advanceUntilIdle()
            assertEquals(1, target.sentPrompts.size)
            assertTrue(failed.isEmpty())

            // The error's paired idle: the resume is already sent, so this idle stays silent
            // (the error muted it) - and settling it clears that mute for what follows.
            target.eventFlow.emit(OpenCodeEvent.SessionIdle(RESUME_SESSION_ID))
            advanceUntilIdle()
            assertTrue(failed.isEmpty())
            assertTrue(completed.isEmpty())

            // The resume drops again, reported this time only as an idle, streak exhausted.
            target.messages = listOf(assistantTransportsError(id = DROP_MESSAGE_2, sessionId = RESUME_SESSION_ID))
            target.eventFlow.emit(OpenCodeEvent.SessionIdle(RESUME_SESSION_ID))
            advanceUntilIdle()

            assertEquals(1, target.sentPrompts.size)
            assertEquals(listOf(RESUME_SESSION_ID), failed)
            assertTrue(completed.isEmpty())
        }

    /**
     * Both signals for one death (error, then idle) must report an exhausted streak only
     * once: the error's own report mutes the idle that follows it.
     */
    @Test
    fun `an exhausted streak arriving as error then idle is reported once`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.messages = listOf(assistantTransportsError(id = DROP_MESSAGE_1, sessionId = RESUME_SESSION_ID))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val failed = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = TestScope(dispatcher),
                    onSessionError = { sessionId, _, _, _ -> failed += sessionId.orEmpty() },
                    transportResumeDelaysMillis = listOf(0L),
                )
            advanceUntilIdle()

            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, DROPPED_PROVIDER_STREAM, name = PROVIDER_TRANSPORT),
            )
            advanceUntilIdle()
            assertEquals(1, target.sentPrompts.size)
            assertTrue(failed.isEmpty())

            // The resume drops again; error reports the exhausted streak, idle must not repeat it.
            target.messages = listOf(assistantTransportsError(id = DROP_MESSAGE_2, sessionId = RESUME_SESSION_ID))
            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, DROPPED_PROVIDER_STREAM, name = PROVIDER_TRANSPORT),
            )
            target.eventFlow.emit(OpenCodeEvent.SessionIdle(RESUME_SESSION_ID))
            advanceUntilIdle()

            assertEquals(1, target.sentPrompts.size)
            assertEquals(listOf(RESUME_SESSION_ID), failed)
            // And the activity log holds exactly one report per drop, not one per signal.
            assertEquals(
                2,
                repository.state.value.logs.count { it.title == RuntimeActivityMessages.eventError },
            )
        }

    /** Failures the resume does not cover (auth, ...) keep their notification and send nothing. */
    @Test
    fun `a non-transient session error still notifies and is not resumed`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target =
                FakeTarget(requireConnected = false).apply {
                    messages = listOf(assistantTransportsError(id = "m-auth", sessionId = RESUME_SESSION_ID, message = "missing api key"))
                }
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val failed = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                onSessionError = { sessionId, _, _, _ -> failed += sessionId.orEmpty() },
                transportResumeDelaysMillis = listOf(1_000L),
            )
            advanceUntilIdle()

            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, "ProviderAuthError: missing api key", name = "ProviderAuthError"),
            )
            advanceUntilIdle()

            assertEquals(listOf(RESUME_SESSION_ID), failed)
            assertTrue(target.sentPrompts.isEmpty())
        }

    /**
     * The drop's own failure notification is skipped on the promise of the resume, so a resume
     * that cannot be delivered (every send failing until the streak runs out) must report the
     * failure itself, once, instead of leaving the turn dead with no notification at all.
     */
    @Test
    fun `resumes whose sends all fail report the failure once`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            // A turn the user prompted by hand: a failed send leaves this same transcript on top,
            // which must not count as a fresh manual turn and restart the budget forever.
            target.messages =
                listOf(
                    userPrompt(id = "u-manual", sessionId = RESUME_SESSION_ID, text = "fix the bug"),
                    assistantTransportsError(id = DROP_MESSAGE_1, sessionId = RESUME_SESSION_ID),
                )
            target.failSends = true
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val failed = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = TestScope(dispatcher),
                    onSessionError = { sessionId, _, _, _ -> failed += sessionId.orEmpty() },
                    transportResumeDelaysMillis = listOf(0L, 0L),
                )
            advanceUntilIdle()

            target.eventFlow.emit(
                OpenCodeEvent.SessionError(RESUME_SESSION_ID, DROPPED_PROVIDER_STREAM, name = PROVIDER_TRANSPORT),
            )
            advanceUntilIdle()

            assertEquals(2, target.sentPrompts.size)
            assertEquals(listOf(RESUME_SESSION_ID), failed)
            // The session error already logged this failure; giving up must not log it again.
            assertEquals(1, repository.state.value.logs.count { it.sessionId == RESUME_SESSION_ID })
        }

    /**
     * A prompt the user sends by hand starts a fresh resume budget: a session whose earlier
     * streak ran out still gets its next dropped turn resumed once the user has re-prompted.
     */
    @Test
    fun `a manual re-prompt after an exhausted streak resumes the next drop again`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.messages = listOf(assistantTransportsError(id = DROP_MESSAGE_1, sessionId = RESUME_SESSION_ID))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                transportResumeDelaysMillis = listOf(0L),
            )
            advanceUntilIdle()

            target.eventFlow.emit(OpenCodeEvent.SessionIdle(RESUME_SESSION_ID))
            advanceUntilIdle()
            assertEquals(1, target.sentPrompts.size)

            // The resume drops too: the streak is now exhausted.
            target.messages =
                listOf(
                    userPrompt(id = "u-resume", sessionId = RESUME_SESSION_ID, text = TRANSPORT_RESUME_PROMPT),
                    assistantTransportsError(id = DROP_MESSAGE_2, sessionId = RESUME_SESSION_ID),
                )
            target.eventFlow.emit(OpenCodeEvent.SessionIdle(RESUME_SESSION_ID))
            advanceUntilIdle()
            assertEquals(1, target.sentPrompts.size)

            // The user re-prompts by hand and that turn drops as well.
            target.messages =
                target.messages +
                listOf(
                    userPrompt(id = "u-manual", sessionId = RESUME_SESSION_ID, text = "please continue"),
                    assistantTransportsError(id = "m-drop-3", sessionId = RESUME_SESSION_ID),
                )
            target.eventFlow.emit(OpenCodeEvent.SessionIdle(RESUME_SESSION_ID))
            advanceUntilIdle()

            assertEquals(2, target.sentPrompts.size)
        }

    private fun userPrompt(
        id: String,
        sessionId: String,
        text: String,
    ): OpenCodeMessage =
        OpenCodeMessage(
            info = OpenCodeMessageInfo(id = id, sessionId = sessionId, role = "user"),
            parts = listOf(OpenCodePart(id = "$id-text", type = "text", text = text)),
        )

    private fun assistantTransportsError(
        id: String,
        sessionId: String,
        message: String =
            DROPPED_PROVIDER_STREAM,
    ): OpenCodeMessage =
        // The shape OpenCode actually serves: the model named in top-level modelID/providerID
        // fields, no nested `model` object (see UsageReportTest).
        Json { ignoreUnknownKeys = true }.decodeFromString(
            """{"info":{"id":"$id","sessionID":"$sessionId","role":"assistant","agent":"build",""" +
                """"modelID":"deepseek-v4.1-flash","providerID":"opencode-go",""" +
                """"error":{"name":"provider.transport","data":{"message":"$message"}}},"parts":[]}""",
        )

    @Test
    fun `subagent activity resurrects a parent settled by local navigation`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val repository = RuntimeActivityRepository(registry, TestScope(dispatcher))
            advanceUntilIdle()

            repository.markSessionRunning("ses_parent")
            // The user opened another chat mid-turn; the parent is still blocked on the task tool.
            repository.markSessionFinished("ses_parent", unread = true)
            assertTrue(repository.state.value.activeSessionIds.isEmpty())

            target.eventFlow.emit(
                OpenCodeEvent.SessionCreated(OpenCodeSession(id = "child_1", parentId = "ses_parent")),
            )
            target.eventFlow.emit(
                OpenCodeEvent.MessagePartDelta(
                    sessionId = "child_1",
                    messageId = "msg_1",
                    partId = "part_1",
                    field = "text",
                    delta = "searching",
                ),
            )
            advanceUntilIdle()

            // The parent emits nothing while the subagent works, so the child's events must
            // keep it marked running instead of leaving it on the idle/completed dot.
            assertEquals(setOf("ses_parent", "child_1"), repository.state.value.activeSessionIds)
            assertTrue("ses_parent" !in repository.state.value.completedSessionIds)
            assertTrue("ses_parent" !in repository.state.value.settledSessionIds)
        }

    @Test
    fun `subagent events do not resurrect a parent the runtime reported idle`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val repository = RuntimeActivityRepository(registry, TestScope(dispatcher))
            advanceUntilIdle()

            target.eventFlow.emit(
                OpenCodeEvent.SessionCreated(OpenCodeSession(id = "child_1", parentId = "ses_parent")),
            )
            // A background subagent outlives its parent's turn; once the runtime declares the
            // parent idle, the child's events must not wind the parent back up.
            target.eventFlow.emit(OpenCodeEvent.SessionIdle("ses_parent"))
            advanceUntilIdle()
            target.eventFlow.emit(
                OpenCodeEvent.MessagePartDelta(
                    sessionId = "child_1",
                    messageId = "msg_1",
                    partId = "part_1",
                    field = "text",
                    delta = "still working",
                ),
            )
            advanceUntilIdle()

            assertTrue("ses_parent" !in repository.state.value.activeSessionIds)
            assertEquals(setOf("child_1"), repository.state.value.activeSessionIds)
        }

    @Test
    fun `subagent going idle keeps the parent running until its own idle`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.state.value = RuntimeState.Connected("1.0")
            target.sessions = listOf(OpenCodeSession(id = "ses_parent", title = "Main"))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val completed = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = TestScope(dispatcher),
                    onSessionIdle = { sessionId, _, _ -> completed += sessionId },
                )
            advanceUntilIdle()

            repository.markSessionRunning("ses_parent")
            target.eventFlow.emit(
                OpenCodeEvent.SessionCreated(OpenCodeSession(id = "child_1", parentId = "ses_parent")),
            )
            target.eventFlow.emit(OpenCodeEvent.SessionStatusChanged("child_1", "busy"))
            advanceUntilIdle()

            target.eventFlow.emit(OpenCodeEvent.SessionIdle("child_1"))
            advanceUntilIdle()

            // The parent resumes its own loop after the task tool returns; only its own idle
            // ends the turn. The subagent's idle also raises no completion notification.
            assertEquals(setOf("ses_parent"), repository.state.value.activeSessionIds)
            assertTrue(completed.isEmpty())

            target.eventFlow.emit(OpenCodeEvent.SessionIdle("ses_parent"))
            advanceUntilIdle()

            assertTrue(repository.state.value.activeSessionIds.isEmpty())
            assertEquals(listOf("ses_parent"), completed)
        }

    @Test
    fun `parent link falls back to the runtime when the creation event was missed`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            target.sessions =
                listOf(OpenCodeSession(id = "child_1", parentId = "ses_parent", title = "Explore"))
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val repository = RuntimeActivityRepository(registry, TestScope(dispatcher))
            advanceUntilIdle()

            repository.markSessionRunning("ses_parent")
            repository.markSessionFinished("ses_parent", unread = false)
            target.eventFlow.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "part_1",
                        sessionId = "child_1",
                        messageId = "msg_1",
                        type = "text",
                        text = "searching",
                    ),
                ),
            )
            advanceUntilIdle()

            assertEquals(setOf("ses_parent", "child_1"), repository.state.value.activeSessionIds)
        }

    @Test
    fun `unresolved subagent parent does not raise a completion callback`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val completed = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = TestScope(dispatcher),
                onSessionIdle = { sessionId, _, _ -> completed += sessionId },
            )
            advanceUntilIdle()

            target.eventFlow.emit(OpenCodeEvent.SessionIdle("child_1"))
            advanceUntilIdle()

            assertTrue(completed.isEmpty())
        }

    @Test
    fun `a running session that goes quiet is reported once, with a reason`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            // The watchdog polls for as long as a session runs, so the scope it lives in is
            // cancelled by hand at the end rather than drained by runTest's own cleanup.
            val scope = TestScope(dispatcher)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val stalled = mutableListOf<Pair<String, StallReason>>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = scope,
                    onSessionStalled = { sessionId, _, diagnosis, _ -> stalled += sessionId to diagnosis.reason },
                    stallThresholdMillis = 1_000L,
                    stallCheckIntervalMillis = 100L,
                    now = { testScheduler.currentTime },
                )
            try {
                // Only advance in bounded steps: the watchdog polls for as long as a session runs.
                advanceTimeBy(200L)
                runCurrent()

                repository.markSessionRunning("ses_quiet")
                advanceTimeBy(2_000L)
                runCurrent()

                assertEquals(listOf("ses_quiet" to StallReason.NO_OUTPUT), stalled)

                // One dead run is announced once, not on every tick.
                advanceTimeBy(2_000L)
                runCurrent()

                assertEquals(1, stalled.size)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a retrying background session is diagnosed as provider retrying and not prematurely settled`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = TestScope(dispatcher)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val stalled = mutableListOf<Triple<String, StallReason, String?>>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = scope,
                    onSessionStalled = { sessionId, _, diagnosis, _ ->
                        stalled += Triple(sessionId, diagnosis.reason, diagnosis.detail)
                    },
                    stallThresholdMillis = 1_000L,
                    stallCheckIntervalMillis = 100L,
                    stallSettleAfterMillis = 2_000L,
                    now = { testScheduler.currentTime },
                )
            try {
                advanceTimeBy(200L)
                runCurrent()

                target.eventFlow.emit(
                    OpenCodeEvent.SessionStatusChanged(
                        sessionId = "ses_retry",
                        status = "retry",
                        retry = RunRetry(attempt = 2, message = "Too many requests right now."),
                    ),
                )
                advanceTimeBy(1_500L)
                runCurrent()

                assertEquals(
                    listOf(Triple("ses_retry", StallReason.PROVIDER_RETRYING, "Too many requests right now.")),
                    stalled,
                )
                // Even past the settle grace, a session waiting out a provider retry stays active.
                advanceTimeBy(3_000L)
                runCurrent()

                assertTrue("ses_retry" in repository.state.value.activeSessionIds)
                assertFalse("ses_retry" in repository.state.value.settledSessionIds)

                // A busy status (such as ACP retryCleared) clears the stored retry even without output.
                target.eventFlow.emit(
                    OpenCodeEvent.SessionStatusChanged(
                        sessionId = "ses_retry",
                        status = "busy",
                    ),
                )
                advanceTimeBy(3_000L)
                runCurrent()

                assertFalse("ses_retry" in repository.state.value.activeSessionIds)
                assertTrue("ses_retry" in repository.state.value.settledSessionIds)
            } finally {
                scope.cancel()
            }
        }

    /** Opening a chat whose run is already going is not progress of that run (#1084). */
    @Test
    fun `opening a retrying chat again keeps the retry it is waiting out`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = TestScope(dispatcher)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val repository = RuntimeActivityRepository(registry = registry, scope = scope)
            val retry = RunRetry(attempt = 2, message = "Free usage limit reached")
            try {
                advanceTimeBy(200L)
                runCurrent()
                repository.markSessionRunning("ses_retry")
                target.eventFlow.emit(OpenCodeEvent.SessionStatusChanged("ses_retry", "retry", retry))
                runCurrent()

                repository.markSessionRunning("ses_retry")

                assertEquals(retry, repository.retryOf("ses_retry"))
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a retry from a background runtime is kept for the watchdog once that runtime is selected again`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val local = FakeTarget(id = "opencode", agent = LocalAgent.OPEN_CODE)
            val other = FakeTarget(id = "codex")
            local.state.value = RuntimeState.Connected("1.0")
            other.state.value = RuntimeState.Connected("1.0")
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = local.id),
                    localTarget = local,
                    additionalTargets = listOf(other),
                    remoteFactory = { error("unused") },
                )
            val scope = TestScope(dispatcher)
            val stalled = mutableListOf<Triple<String, StallReason, String?>>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = scope,
                    onSessionStalled = { sessionId, _, diagnosis, _ ->
                        stalled += Triple(sessionId, diagnosis.reason, diagnosis.detail)
                    },
                    stallThresholdMillis = 1_000L,
                    stallCheckIntervalMillis = 100L,
                    stallSettleAfterMillis = 2_000L,
                    now = { testScheduler.currentTime },
                )
            try {
                advanceTimeBy(200L)
                runCurrent()
                repository.markSessionRunning("background-chat", local.id)
                registry.select(other.id)
                runCurrent()

                // The retry arrives while another runtime is selected.
                local.eventFlow.emit(
                    OpenCodeEvent.SessionStatusChanged(
                        sessionId = "background-chat",
                        status = "retry",
                        retry = RunRetry(attempt = 3, message = "Rate limit reached."),
                    ),
                )
                runCurrent()

                registry.select(local.id)
                runCurrent()
                advanceTimeBy(1_500L)
                runCurrent()

                assertEquals(
                    listOf(Triple("background-chat", StallReason.PROVIDER_RETRYING, "Rate limit reached.")),
                    stalled,
                )
                advanceTimeBy(3_000L)
                runCurrent()
                assertTrue("background-chat" in repository.state.value.activeSessionIds)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `the stall watchdog does not start ticking until a session is running`() =
        runTest {
            // Before this, watchForStalls ticked every stallCheckIntervalMillis unconditionally
            // from the moment the runtime was selected, which alone kept the device from ever
            // suspending. The schedule must instead be counted from when a session actually starts,
            // not from watchdog start - proven here by marking the session out of phase with what
            // the old fixed 0, 100, 200, ... grid would have been.
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = TestScope(dispatcher)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val stalled = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = scope,
                    onSessionStalled = { sessionId, _, _, _ -> stalled += sessionId },
                    stallThresholdMillis = 1_000L,
                    stallCheckIntervalMillis = 100L,
                    now = { testScheduler.currentTime },
                )
            try {
                // Idle for well over one check interval with nothing to watch.
                advanceTimeBy(340L)
                runCurrent()

                repository.markSessionRunning("ses_quiet")

                // A tick landing on the old 0, 100, 200, ... grid (e.g. at 400ms, 50ms after the
                // session started) must not exist: nothing should be reported before a full
                // interval measured from the session's own start has elapsed.
                advanceTimeBy(999L)
                runCurrent()
                assertTrue(stalled.isEmpty())

                // The threshold is crossed exactly one interval after the session started (340 +
                // 1_000 = 1_340), not on some tick inherited from before the session existed.
                advanceTimeBy(2L)
                runCurrent()
                assertEquals(listOf("ses_quiet"), stalled)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `the stall watchdog parks again once no session is left, and resumes fresh for the next one`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = TestScope(dispatcher)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val stalled = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = scope,
                    onSessionStalled = { sessionId, _, _, _ -> stalled += sessionId },
                    stallThresholdMillis = 1_000L,
                    stallCheckIntervalMillis = 100L,
                    now = { testScheduler.currentTime },
                )
            try {
                advanceTimeBy(200L)
                runCurrent()

                repository.markSessionRunning("ses_a")
                repository.markSessionAborted("ses_a")
                // Nothing is active for a long stretch. If the watchdog kept ticking on a schedule
                // that survived the empty gap instead of parking entirely, the next session below
                // could inherit a stale countdown and get flagged too early.
                advanceTimeBy(5_000L)
                runCurrent()
                assertTrue(stalled.isEmpty())

                repository.markSessionRunning("ses_b")
                advanceTimeBy(999L)
                runCurrent()
                assertTrue(stalled.isEmpty())

                advanceTimeBy(2L)
                runCurrent()
                assertEquals(listOf("ses_b"), stalled)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a quiet session whose turn had in fact finished is completed rather than flagged`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = TestScope(dispatcher)
            val target =
                FakeTarget(requireConnected = false).apply {
                    sessions = listOf(OpenCodeSession(id = "ses_done", title = "Ship it"))
                    messages =
                        listOf(
                            OpenCodeMessage(
                                info =
                                    OpenCodeMessageInfo(
                                        id = "m1",
                                        sessionId = "ses_done",
                                        role = "assistant",
                                        time = OpenCodeTime(created = 1L, completed = 2L),
                                    ),
                            ),
                        )
                }
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val stalled = mutableListOf<String>()
            val completed = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = scope,
                    onSessionIdle = { sessionId, _, _ -> completed += sessionId },
                    onSessionStalled = { sessionId, _, _, _ -> stalled += sessionId },
                    stallThresholdMillis = 1_000L,
                    stallCheckIntervalMillis = 100L,
                    now = { testScheduler.currentTime },
                )
            try {
                advanceTimeBy(200L)
                runCurrent()

                repository.markSessionRunning("ses_done")
                advanceTimeBy(2_000L)
                runCurrent()

                assertTrue(stalled.isEmpty())
                assertEquals(listOf("ses_done"), completed)
                assertTrue("ses_done" !in repository.state.value.activeSessionIds)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `events keep a working session off the watchdog`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = TestScope(dispatcher)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val stalled = mutableListOf<String>()
            RuntimeActivityRepository(
                registry = registry,
                scope = scope,
                onSessionStalled = { sessionId, _, _, _ -> stalled += sessionId },
                stallThresholdMillis = 1_000L,
                stallCheckIntervalMillis = 100L,
                now = { testScheduler.currentTime },
            )
            try {
                advanceTimeBy(200L)
                runCurrent()

                repeat(6) {
                    target.eventFlow.emit(
                        OpenCodeEvent.MessagePartDelta(
                            sessionId = "ses_busy",
                            messageId = "m1",
                            partId = "p1",
                            field = "text",
                            delta = "still going",
                        ),
                    )
                    advanceTimeBy(400L)
                    runCurrent()
                }

                assertTrue(stalled.isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a quiet subagent is not announced on its own`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = TestScope(dispatcher)
            val target =
                FakeTarget(requireConnected = false).apply {
                    sessions = listOf(OpenCodeSession(id = "child_1", parentId = "ses_parent", title = "Child"))
                }
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val stalled = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = scope,
                    onSessionStalled = { sessionId, _, _, _ -> stalled += sessionId },
                    stallThresholdMillis = 1_000L,
                    stallCheckIntervalMillis = 100L,
                    now = { testScheduler.currentTime },
                )
            try {
                advanceTimeBy(200L)
                runCurrent()

                repository.markSessionRunning("child_1")
                advanceTimeBy(2_000L)
                runCurrent()

                // Its parent is wedged on it and is reported instead; two notices for one stall
                // would only be the same news twice.
                assertTrue(stalled.isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a diagnosis that throws does not take the event stream down with it`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = TestScope(dispatcher)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = scope,
                    // Posting the notification is the step most likely to throw in the real app.
                    onSessionStalled = { _, _, _, _ -> throw IllegalStateException("notification failed") },
                    stallThresholdMillis = 1_000L,
                    stallCheckIntervalMillis = 100L,
                    now = { testScheduler.currentTime },
                )
            try {
                advanceTimeBy(200L)
                runCurrent()

                repository.markSessionRunning("ses_quiet")
                advanceTimeBy(2_000L)
                runCurrent()

                // The watchdog shares its scope with the event stream, so a thrown diagnosis must
                // not be allowed to cancel the collector alongside it.
                target.eventFlow.emit(OpenCodeEvent.ServerConnected)
                advanceTimeBy(100L)
                runCurrent()

                assertTrue(repository.state.value.logs.any { it.title == "Event connection" })
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a parent waiting on a subagent is kept alive by the child's events`() =
        runTest {
            // A parent blocked on the task tool emits nothing of its own for the subagent's whole
            // run, which is exactly what a stalled session looks like from the outside.
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = TestScope(dispatcher)
            val target =
                FakeTarget(requireConnected = false).apply {
                    sessions =
                        listOf(
                            OpenCodeSession(id = "ses_parent", title = "Parent"),
                            OpenCodeSession(id = "child_1", parentId = "ses_parent", title = "Child"),
                        )
                }
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val stalled = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = scope,
                    onSessionStalled = { sessionId, _, _, _ -> stalled += sessionId },
                    stallThresholdMillis = 1_000L,
                    stallCheckIntervalMillis = 100L,
                    now = { testScheduler.currentTime },
                )
            try {
                advanceTimeBy(200L)
                runCurrent()
                repository.markSessionRunning("ses_parent")

                repeat(6) {
                    target.eventFlow.emit(
                        OpenCodeEvent.MessagePartDelta(
                            sessionId = "child_1",
                            messageId = "m1",
                            partId = "p1",
                            field = "text",
                            delta = "subagent working",
                        ),
                    )
                    advanceTimeBy(400L)
                    runCurrent()
                }

                assertTrue(stalled.isEmpty())
                assertTrue("ses_parent" in repository.state.value.activeSessionIds)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a wedged run proven stopped is settled once the grace elapses`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = TestScope(dispatcher)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val stalled = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = scope,
                    onSessionStalled = { sessionId, _, _, _ -> stalled += sessionId },
                    stallThresholdMillis = 1_000L,
                    stallCheckIntervalMillis = 100L,
                    stallSettleAfterMillis = 2_000L,
                    now = { testScheduler.currentTime },
                )
            try {
                advanceTimeBy(200L)
                runCurrent()

                repository.markSessionRunning("ses_wedge")
                advanceTimeBy(2_000L)
                runCurrent()

                // Announced as stalled at the threshold, still active while the settle grace runs.
                assertEquals(listOf("ses_wedge"), stalled)
                assertTrue("ses_wedge" in repository.state.value.activeSessionIds)

                advanceTimeBy(1_100L)
                runCurrent()

                // The re-probe at the grace found the same NO_OUTPUT verdict and ended the run for
                // good - this is what frees the "sessions" wake-lock lease of a run the runtime
                // never reported finished.
                assertTrue("ses_wedge" !in repository.state.value.activeSessionIds)
                assertEquals(setOf("ses_wedge"), repository.state.value.settledSessionIds)
                assertEquals(setOf("ses_wedge"), repository.state.value.mutedSessionIds)
                assertEquals(1, stalled.size)
                assertTrue(repository.state.value.logs.any { it.title == "Stalled run settled" })
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a run the runtime cannot reach is settled once the grace elapses`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = TestScope(dispatcher)
            val target =
                FakeTarget(requireConnected = false).apply {
                    health = OpenCodeHealth(healthy = false, version = "test")
                }
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val stalled = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = scope,
                    onSessionStalled = { sessionId, _, _, _ -> stalled += sessionId },
                    stallThresholdMillis = 1_000L,
                    stallCheckIntervalMillis = 100L,
                    stallSettleAfterMillis = 2_000L,
                    now = { testScheduler.currentTime },
                )
            try {
                advanceTimeBy(200L)
                runCurrent()

                repository.markSessionRunning("ses_hung")
                advanceTimeBy(3_100L)
                runCurrent()

                // A server whose state flag still reads Connected but which answers nothing is not
                // running anything either; the wake lock must not outlive it by forever.
                assertTrue("ses_hung" !in repository.state.value.activeSessionIds)
                assertEquals(setOf("ses_hung"), repository.state.value.settledSessionIds)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a run waiting on a question is never settled`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = TestScope(dispatcher)
            val target =
                FakeTarget(requireConnected = false).apply {
                    pending =
                        listOf(
                            QuestionRequest(
                                id = "q-1",
                                sessionId = "ses_ask",
                                questions = listOf(QuestionPrompt(question = "Which one?")),
                            ),
                        )
                }
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val stalled = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = scope,
                    onSessionStalled = { sessionId, _, _, _ -> stalled += sessionId },
                    stallThresholdMillis = 1_000L,
                    stallCheckIntervalMillis = 100L,
                    stallSettleAfterMillis = 2_000L,
                    now = { testScheduler.currentTime },
                )
            try {
                advanceTimeBy(200L)
                runCurrent()

                repository.markSessionRunning("ses_ask")
                advanceTimeBy(6_000L)
                runCurrent()

                // A run blocked on the user is not a dead one: it is announced once, but answering
                // it must stay possible, so no grace ever settles it.
                assertEquals(listOf("ses_ask"), stalled)
                assertTrue("ses_ask" in repository.state.value.activeSessionIds)
                assertTrue(repository.state.value.settledSessionIds.isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `fresh activity re-arms the settle grace`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = TestScope(dispatcher)
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val stalled = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = scope,
                    onSessionStalled = { sessionId, _, _, _ -> stalled += sessionId },
                    stallThresholdMillis = 1_000L,
                    stallCheckIntervalMillis = 100L,
                    stallSettleAfterMillis = 2_000L,
                    now = { testScheduler.currentTime },
                )
            try {
                advanceTimeBy(200L)
                runCurrent()

                repository.markSessionRunning("ses_rearm")
                advanceTimeBy(2_000L)
                runCurrent()

                assertEquals(listOf("ses_rearm"), stalled)

                // A late delta proves life: the stall claim, the grace, and the announcement all
                // start over from the new activity.
                target.eventFlow.emit(
                    OpenCodeEvent.MessagePartDelta(
                        sessionId = "ses_rearm",
                        messageId = "m1",
                        partId = "p1",
                        field = "text",
                        delta = "still alive",
                    ),
                )
                advanceTimeBy(1L)
                runCurrent()

                // The original deadline (announced at 1_200, grace to 3_200) passes: the session is
                // merely quiet again, which is a fresh stall, not the old one.
                advanceTimeBy(1_000L)
                runCurrent()
                assertTrue("ses_rearm" in repository.state.value.activeSessionIds)
                assertTrue(repository.state.value.settledSessionIds.isEmpty())
                assertEquals(2, stalled.size)

                advanceTimeBy(2_100L)
                runCurrent()
                assertTrue("ses_rearm" !in repository.state.value.activeSessionIds)
                assertEquals(2, stalled.size)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a failed run settles by replay without waiting out the grace`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = TestScope(dispatcher)
            val target =
                FakeTarget(requireConnected = false).apply {
                    messages =
                        listOf(
                            OpenCodeMessage(
                                info =
                                    OpenCodeMessageInfo(
                                        id = "m1",
                                        sessionId = "ses_err",
                                        role = "assistant",
                                        error =
                                            OpenCodeMessageError(
                                                name = "ApiError",
                                                data = mapOf("message" to JsonPrimitive("rate limited")),
                                            ),
                                    ),
                            ),
                        )
                }
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val stalled = mutableListOf<String>()
            val failed = mutableListOf<String>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = scope,
                    onSessionStalled = { sessionId, _, _, _ -> stalled += sessionId },
                    onSessionError = { sessionId, _, _, _ -> failed += sessionId.orEmpty() },
                    stallThresholdMillis = 1_000L,
                    stallCheckIntervalMillis = 100L,
                    stallSettleAfterMillis = 60_000L,
                    now = { testScheduler.currentTime },
                )
            try {
                advanceTimeBy(200L)
                runCurrent()

                repository.markSessionRunning("ses_err")
                advanceTimeBy(1_100L)
                runCurrent()

                // The transcript carries the provider's failure, so the missed SessionError is
                // replayed the moment the silence is noticed - no settle grace is needed, and no
                // "gone quiet" warning fires for a run whose end is already known.
                assertTrue("ses_err" !in repository.state.value.activeSessionIds)
                assertEquals(listOf("ses_err"), failed)
                assertTrue(stalled.isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `process exit settles running sessions, emits SessionError, and notifies top-level once`() =
        runTest {
            val parentSessionId = "ses_parent"
            val childSessionId = "ses_child"
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val errors = mutableListOf<Triple<String?, String?, String?>>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = TestScope(StandardTestDispatcher(testScheduler)),
                    onSessionError = { sessionId, message, errorType, _ ->
                        errors += Triple(sessionId, message, errorType)
                    },
                )
            val collectedEvents = mutableListOf<OpenCodeEvent>()
            val collector =
                launch(StandardTestDispatcher(testScheduler)) {
                    repository.events.forRuntime(target.id).collect { collectedEvents += it }
                }
            advanceUntilIdle()

            target.state.value = RuntimeState.Connected("1.18.3")
            advanceUntilIdle()

            target.eventFlow.emit(
                OpenCodeEvent.SessionCreated(
                    OpenCodeSession(
                        id = childSessionId,
                        parentId = parentSessionId,
                        title = "Subagent",
                    ),
                ),
            )
            repository.markSessionRunning(parentSessionId)
            repository.markSessionRunning(childSessionId)
            target.eventFlow.emit(
                OpenCodeEvent.PermissionAsked(
                    PermissionRequest(id = "perm_1", sessionId = parentSessionId, permission = "bash"),
                ),
            )
            advanceUntilIdle()

            // Simulate a local server crash + auto-restart where state never leaves Connected/Connecting.
            target.processExitFlow.emit(Unit)
            advanceUntilIdle()

            assertEquals(emptySet<String>(), repository.state.value.activeSessionIds)
            assertTrue(repository.state.value.permissions.isEmpty())
            assertTrue(parentSessionId in repository.state.value.settledSessionIds)
            assertTrue(childSessionId in repository.state.value.settledSessionIds)

            val emittedErrors = collectedEvents.filterIsInstance<OpenCodeEvent.SessionError>()
            assertEquals(setOf(parentSessionId, childSessionId), emittedErrors.map { it.sessionId }.toSet())
            assertTrue(emittedErrors.all { it.name == RuntimeActivityRepository.RUNTIME_RESTARTED_ERROR_NAME })
            assertTrue(emittedErrors.all { it.message == RuntimeActivityMessages.runtimeRestartedError })
            // Only the top-level session notifies; the child whose parent was also interrupted is not double-notified.
            assertEquals(
                listOf(
                    Triple(
                        parentSessionId,
                        RuntimeActivityMessages.runtimeRestartedError,
                        RuntimeActivityRepository.RUNTIME_RESTARTED_ERROR_NAME,
                    ),
                ),
                errors,
            )

            // Reconnecting must not fire a speculative abort that could race with a fresh turn.
            target.eventFlow.emit(OpenCodeEvent.ServerConnected)
            advanceUntilIdle()
            assertTrue(target.abortedSessions.isEmpty())
            collector.cancel()
        }

    @Test
    fun `process exit settles only sessions owned by the restarting target`() =
        runTest {
            val remoteSessionId = "ses_remote_active"
            val localSessionId = "ses_local_active"
            val localTarget = FakeTarget(id = "local-android", requireConnected = false)
            val remoteTarget = FakeTarget(id = "remote-1", requireConnected = false)
            val remoteProfile =
                ConnectionProfile(
                    id = remoteTarget.id,
                    name = "Remote",
                    baseUrl = "https://remote.example",
                )
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = remoteTarget.id, profiles = listOf(remoteProfile)),
                    localTarget = localTarget,
                    remoteFactory = { remoteTarget },
                )
            val notifiedSessions = mutableListOf<String?>()
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = TestScope(StandardTestDispatcher(testScheduler)),
                    onSessionError = { sessionId, _, _, _ -> notifiedSessions += sessionId },
                )
            advanceUntilIdle()

            remoteTarget.state.value = RuntimeState.Connected("1.18.3")
            repository.markSessionRunning(remoteSessionId)
            advanceUntilIdle()

            // Switch to local while the remote session is still running, then restart local.
            registry.select(localTarget.id)
            localTarget.state.value = RuntimeState.Connected("1.18.3")
            repository.markSessionRunning(localSessionId)
            advanceUntilIdle()

            localTarget.processExitFlow.emit(Unit)
            advanceUntilIdle()

            assertEquals(setOf(remoteSessionId), repository.state.value.activeSessionIds)
            assertTrue(localSessionId in repository.state.value.settledSessionIds)
            assertTrue(remoteSessionId !in repository.state.value.settledSessionIds)
            assertEquals(listOf(localSessionId), notifiedSessions)
        }

    @Test
    fun `disconnecting local target after Connected settles interrupted sessions without losing SessionError`() =
        runTest {
            val sessionId = "ses_lost_connection"
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            val repository = RuntimeActivityRepository(registry = registry, scope = TestScope(StandardTestDispatcher(testScheduler)))
            val collectedEvents = mutableListOf<OpenCodeEvent>()
            val collector =
                launch(StandardTestDispatcher(testScheduler)) {
                    repository.events.forRuntime(target.id).collect { collectedEvents += it }
                }
            advanceUntilIdle()

            target.state.value = RuntimeState.Connected("1.18.3")
            advanceUntilIdle()
            repository.markSessionRunning(sessionId)

            // Even if Disconnected arrives before processExits, settlement still emits SessionError once.
            target.state.value = RuntimeState.Disconnected
            target.processExitFlow.emit(Unit)
            advanceUntilIdle()

            assertEquals(emptySet<String>(), repository.state.value.activeSessionIds)
            val emittedErrors = collectedEvents.filterIsInstance<OpenCodeEvent.SessionError>()
            assertEquals(listOf(sessionId), emittedErrors.map { it.sessionId })
            collector.cancel()
        }

    @Test
    fun `process exit with no active sessions does not emit errors or notify`() =
        runTest {
            val target = FakeTarget(requireConnected = false)
            val registry =
                RuntimeRegistry(
                    store = FakeStore(selectedRuntimeId = target.id),
                    localTarget = target,
                    remoteFactory = { error("unused") },
                )
            var errorCalls = 0
            val repository =
                RuntimeActivityRepository(
                    registry = registry,
                    scope = TestScope(StandardTestDispatcher(testScheduler)),
                    onSessionError = { _, _, _, _ -> errorCalls++ },
                )
            val collectedEvents = mutableListOf<OpenCodeEvent>()
            val collector =
                launch(StandardTestDispatcher(testScheduler)) {
                    repository.events.forRuntime(target.id).collect { collectedEvents += it }
                }
            advanceUntilIdle()

            target.state.value = RuntimeState.Connected("1.18.3")
            advanceUntilIdle()

            target.processExitFlow.emit(Unit)
            advanceUntilIdle()

            assertEquals(0, errorCalls)
            assertTrue(collectedEvents.filterIsInstance<OpenCodeEvent.SessionError>().isEmpty())
            collector.cancel()
        }

    private class FakeUnreadStore(
        override var unreadSessionIds: Set<String>,
    ) : UnreadSessionStore

    private class FakeStore(
        override var selectedRuntimeId: String?,
        private val profiles: List<ConnectionProfile> = emptyList(),
    ) : RuntimeConnectionStore {
        override fun connections(): List<ConnectionProfile> = profiles

        override fun upsertConnection(profile: ConnectionProfile) = Unit

        override fun deleteConnection(id: String) = Unit
    }

    private class FakeTarget(
        override val id: String = "local-android",
        private val requireConnected: Boolean = true,
        override val agent: LocalAgent? = null,
    ) : RuntimeTarget {
        override val displayName: String = "このAndroid端末"
        override val kind: BackendKind = BackendKind.LOCAL
        override val type: RuntimeType = RuntimeType.LOCAL
        override val state = MutableStateFlow<RuntimeState>(RuntimeState.Disconnected)
        val processExitFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        override val processExits: Flow<Unit> = processExitFlow
        val eventFlow = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 8)
        val eventFlows = ArrayDeque<Flow<OpenCodeEvent>>()
        var eventCalls = 0

        override suspend fun connect(): Result<OpenCodeHealth> = Result.failure(IllegalStateException("not connected"))

        override fun disconnect() = Unit

        override suspend fun listWorkspaces(): List<WorkspaceRef> = emptyList()

        var health: OpenCodeHealth = OpenCodeHealth(healthy = true, version = "test")

        override suspend fun health(): OpenCodeHealth = health

        var sessions: List<OpenCodeSession> = emptyList()

        var lookupGate: CompletableDeferred<Unit>? = null

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> {
            lookupGate?.await()
            return sessions
        }

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = error("unused")

        var messages: List<OpenCodeMessage> = emptyList()

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = messages

        var pending: List<QuestionRequest> = emptyList()

        override suspend fun pendingQuestions(directory: String?): List<QuestionRequest> = pending

        override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        val sentPrompts = mutableListOf<Pair<String, PromptRequest>>()

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) {
            sentPrompts += sessionId to request
            if (failSends) error("send failed")
        }

        var failSends = false

        val abortedSessions = mutableListOf<String>()

        override suspend fun abortSession(sessionId: String): Boolean {
            abortedSessions += sessionId
            return true
        }

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ): Boolean = true

        override fun events(): Flow<OpenCodeEvent> {
            if (requireConnected) check(state.value is RuntimeState.Connected) { "runtime is not connected" }
            eventCalls++
            return eventFlows.removeFirstOrNull() ?: eventFlow
        }
    }
}
