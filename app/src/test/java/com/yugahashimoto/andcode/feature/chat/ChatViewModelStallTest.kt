package com.yugahashimoto.andcode.feature.chat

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
import com.yugahashimoto.andcode.core.api.RunRetry
import com.yugahashimoto.andcode.core.diagnostics.StallReason
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * Covers the answer to "is it still working, or did it die?" for a turn that produces nothing.
 *
 * Every test sends a prompt and then lets the clock run past the post-send poll, which is what
 * leaves a real run with nothing watching it: no events, no polling, and a composer stuck on the
 * stop button.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelStallTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `a run that produces nothing is reported as stalled`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            runSilentlyPastThePoll()
            viewModel.checkForStall()
            advanceUntilIdle()

            val stall = viewModel.uiState.value.stall
            assertEquals(StallReason.NO_OUTPUT, stall?.reason)
            assertTrue((stall?.silentForMillis ?: 0L) >= STALL_THRESHOLD_MS)
            assertTrue(viewModel.uiState.value.isRunning)
        }

    @Test
    fun `reading quiet time neither probes the runtime nor postpones stall detection`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)
            viewModel.sendMessage("Hello")
            runCurrent()
            assertNull(viewModel.quietDurationMs(null))
            assertNull(viewModel.quietDurationMs("other"))

            advanceTimeBy(30_000L)
            backend.events.emit(OpenCodeEvent.SessionUpdated(OpenCodeSession(id = "s1", title = "Renamed")))
            runCurrent()
            assertEquals(30_000L, viewModel.quietDurationMs("s1"))
            advanceTimeBy(STALL_THRESHOLD_MS - 30_000L)
            runCurrent()
            val reads = backend.listMessagesCalls
            repeat(3) { assertEquals(STALL_THRESHOLD_MS, viewModel.quietDurationMs("s1")) }
            runCurrent()
            assertEquals(reads, backend.listMessagesCalls)
            assertNull(viewModel.uiState.value.stall)

            viewModel.checkForStall()
            advanceUntilIdle()
            assertEquals(StallReason.NO_OUTPUT, viewModel.uiState.value.stall?.reason)
        }

    @Test
    fun `an inline child has no independent clock even when its prompt is rebuilt`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)
            viewModel.sendMessage("Hello")
            runCurrent()
            assertTrue(viewModel.uiState.value.hasIndependentRunClock())
            viewModel.openInlineSubagent(
                SubagentMeta.ClaudeRun("child", "Explore", null, "First", state = SubagentState.STARTED),
            )
            assertFalse(viewModel.uiState.value.hasIndependentRunClock())

            advanceTimeBy(31_000L)
            val part =
                OpenCodePart(
                    id = "child",
                    sessionId = "s1",
                    messageId = "m1",
                    type = "tool",
                    tool = "Task",
                    state =
                        mapOf(
                            "status" to JsonPrimitive("running"),
                            "input" to JsonObject(mapOf("prompt" to JsonPrimitive("Updated"))),
                        ),
                )
            backend.events.emit(OpenCodeEvent.MessagePartUpdated(part))
            runCurrent()
            val updated = viewModel.uiState.value
            assertTrue(updated.isRunning)
            assertEquals("Updated", updated.messages.first().text)
            assertFalse(updated.hasIndependentRunClock())
        }

    @Test
    fun `reconnect output resets progress but identical reloads and polls do not postpone a diagnosis`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val vm = viewModel(backend)
            vm.sendMessage("Hello")
            runCurrent()
            backend.historyMessages = listOf(assistantMessage(text = "A", runningTool = "build"))
            advanceTimeBy(34_000L)
            runCurrent()
            assertTrue(requireNotNull(vm.quietDurationMs("s1")) >= 30_000L)
            backend.historyMessages = listOf(assistantMessage(text = "AB", runningTool = "build"))
            backend.events.emit(OpenCodeEvent.ServerConnected)
            runCurrent()
            assertEquals(0L, vm.quietDurationMs("s1"))

            advanceTimeBy(31_000L)
            backend.events.emit(OpenCodeEvent.ServerConnected)
            runCurrent()
            assertEquals(31_000L, vm.quietDurationMs("s1"))
            advanceTimeBy(STALL_THRESHOLD_MS - 31_000L - 1L)
            runCurrent()
            vm.checkForStall()
            runCurrent()
            assertNull(vm.uiState.value.stall)
            advanceTimeBy(1L)
            vm.checkForStall()
            runCurrent()
            assertEquals(StallReason.TOOL_RUNNING, vm.uiState.value.stall?.reason)

            backend.historyMessages = listOf(assistantMessage(text = "ABC", runningTool = "build"))
            backend.events.emit(OpenCodeEvent.ServerConnected)
            runCurrent()
            assertNull(vm.uiState.value.stall)
            assertEquals(0L, vm.quietDurationMs("s1"))
        }

    @Test
    fun `switching directly between running chats drops the previous retry`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val vm = ChatViewModel(backend, isSessionRunning = { true }, now = { testScheduler.currentTime })
            vm.openSession("s1")
            runCurrent()
            backend.events.emit(retryStatus(attempt = 1, message = "Overloaded"))
            runCurrent()
            assertTrue(vm.uiState.value.retry != null)
            advanceTimeBy(35_000L)
            vm.openSession("other")
            runCurrent()
            assertTrue(vm.uiState.value.isRunning)
            assertNull(vm.uiState.value.retry)
            assertEquals(0L, vm.quietDurationMs("other"))
        }

    @Test
    fun `accepting an approval without a reply event starts a fresh quiet interval`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val vm = viewModel(backend)
            vm.sendMessage("Hello")
            runCurrent()
            backend.events.emit(OpenCodeEvent.PermissionAsked(PermissionRequest(id = "p", sessionId = "s1", permission = "bash")))
            advanceTimeBy(45_000L)
            assertNull(vm.quietDurationMs("s1"))
            vm.respondToPermission("p", PermissionResponse.ONCE, false)
            runCurrent()
            assertEquals(0L, vm.quietDurationMs("s1"))
        }

    @Test
    fun `only changed assistant content from a poll resets both quiet and stall timing`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)
            viewModel.sendMessage("Hello")
            runCurrent()
            backend.historyMessages = listOf(assistantMessage(text = "A", runningTool = "build"))
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS)
            runCurrent()
            assertEquals(0L, viewModel.quietDurationMs("s1"))
            advanceTimeBy(30_000L)
            runCurrent()
            assertEquals(30_000L, viewModel.quietDurationMs("s1"))

            backend.historyMessages = listOf(assistantMessage(text = "AB", runningTool = "build"))
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS)
            runCurrent()
            assertEquals(0L, viewModel.quietDurationMs("s1"))

            // Polls keep returning AB until the timeout. The live tool keeps the turn open.
            advanceTimeBy(STALL_THRESHOLD_MS - 1L)
            runCurrent()
            viewModel.checkForStall()
            runCurrent()
            assertNull(viewModel.uiState.value.stall)
            advanceTimeBy(1L)
            viewModel.checkForStall()
            runCurrent()
            assertEquals(STALL_THRESHOLD_MS, viewModel.uiState.value.stall?.silentForMillis)
        }

    @Test
    fun `a quiet run is left alone until the threshold passes`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            advanceTimeBy(STALL_THRESHOLD_MS - 1000L)
            runCurrent()
            viewModel.checkForStall()
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.stall)
        }

    @Test
    fun `an unreachable runtime is named as the reason`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            runSilentlyPastThePoll()
            backend.healthError = IOException("connection refused")
            viewModel.checkForStall()
            advanceUntilIdle()

            val stall = viewModel.uiState.value.stall
            assertEquals(StallReason.RUNTIME_UNREACHABLE, stall?.reason)
            assertEquals("connection refused", stall?.detail)
        }

    @Test
    fun `a tool left running is named as what the turn is waiting on`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            runSilentlyPastThePoll()
            backend.historyMessages = listOf(assistantMessage(runningTool = "./gradlew test"))
            viewModel.checkForStall()
            advanceUntilIdle()

            assertEquals(StallReason.TOOL_RUNNING, viewModel.uiState.value.stall?.reason)
            assertEquals("./gradlew test", viewModel.uiState.value.stall?.detail)
        }

    @Test
    fun `an unanswered approval is named, and not painted as a failure`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            backend.events.emit(
                OpenCodeEvent.PermissionAsked(
                    PermissionRequest(id = "perm-1", sessionId = "s1", permission = "bash"),
                ),
            )
            runSilentlyPastThePoll()
            viewModel.checkForStall()
            advanceUntilIdle()

            assertNull(viewModel.quietDurationMs("s1"))
            val stall = viewModel.uiState.value.stall
            assertEquals(StallReason.AWAITING_PERMISSION, stall?.reason)
            // The turn is blocked, not dead, so the card stays out of the failure colour.
            assertFalse(stall?.isStopped ?: true)
        }

    @Test
    fun `a turn that finished unheard is settled instead of flagged`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            runSilentlyPastThePoll()
            // The idle never arrived, so only the transcript knows the turn is over.
            backend.historyMessages = listOf(assistantMessage(completed = 5L, text = "done"))
            viewModel.checkForStall()
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.stall)
            assertFalse(viewModel.uiState.value.isRunning)
            assertEquals("done", viewModel.uiState.value.messages.last().text)
        }

    @Test
    fun `a provider failure ends the run and surfaces the provider's message`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            runSilentlyPastThePoll()
            backend.historyMessages =
                listOf(
                    assistantMessage(
                        text = "partial",
                        error =
                            OpenCodeMessageError(
                                name = "ApiError",
                                data = mapOf("message" to JsonPrimitive("rate limited")),
                            ),
                    ),
                )
            viewModel.checkForStall()
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.stall)
            assertFalse(viewModel.uiState.value.isRunning)
            assertEquals("rate limited", viewModel.uiState.value.error)
        }

    @Test
    fun `progress on the session takes the warning back down`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            runSilentlyPastThePoll()
            viewModel.checkForStall()
            advanceUntilIdle()
            assertEquals(StallReason.NO_OUTPUT, viewModel.uiState.value.stall?.reason)

            backend.events.emit(
                OpenCodeEvent.MessagePartDelta(
                    sessionId = "s1",
                    messageId = "m1",
                    partId = "p1",
                    field = "text",
                    delta = "working on it",
                ),
            )
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.stall)
            assertNull(processingQuietSeconds(viewModel.quietDurationMs("s1")))
        }

    @Test
    fun `subagent progress resets the parent stall clock and clears an active warning`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            backend.events.emit(
                OpenCodeEvent.SessionCreated(
                    OpenCodeSession(id = "sub-1", title = "Explore", parentId = "s1"),
                ),
            )
            advanceUntilIdle()
            runSilentlyPastThePoll()
            viewModel.checkForStall()
            advanceUntilIdle()
            assertEquals(StallReason.NO_OUTPUT, viewModel.uiState.value.stall?.reason)

            backend.events.emit(
                OpenCodeEvent.MessagePartDelta(
                    sessionId = "sub-1",
                    messageId = "m-sub-1",
                    partId = "p-sub-1",
                    field = "text",
                    delta = "inspecting files",
                ),
            )
            advanceUntilIdle()
            assertNull(viewModel.uiState.value.stall)
            assertNull(processingQuietSeconds(viewModel.quietDurationMs("s1")))

            // Advancing less than the threshold after child progress must not re-trigger the warning.
            advanceTimeBy(STALL_THRESHOLD_MS - 1_000L)
            viewModel.checkForStall()
            advanceUntilIdle()
            assertNull(viewModel.uiState.value.stall)
        }

    @Test
    fun `nested grandchild subagent progress keeps the parent alive while unrelated sessions do not`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            backend.events.emit(
                OpenCodeEvent.SessionCreated(
                    OpenCodeSession(id = "sub-1", title = "Task", parentId = "s1"),
                ),
            )
            backend.events.emit(
                OpenCodeEvent.SessionUpdated(
                    OpenCodeSession(id = "sub-2", title = "Nested task", parentId = "sub-1"),
                ),
            )
            advanceUntilIdle()

            runSilentlyPastThePoll()
            // An unrelated session emitting progress must not reset the open parent's stall clock.
            backend.events.emit(
                OpenCodeEvent.MessagePartDelta(
                    sessionId = "other-session",
                    messageId = "m-other",
                    partId = "p-other",
                    field = "text",
                    delta = "unrelated",
                ),
            )
            advanceUntilIdle()
            assertTrue((viewModel.quietDurationMs("s1") ?: 0L) >= STALL_THRESHOLD_MS)
            viewModel.checkForStall()
            advanceUntilIdle()
            assertEquals(StallReason.NO_OUTPUT, viewModel.uiState.value.stall?.reason)

            // Progress on the grandchild subagent clears the warning and resets the parent's clock.
            backend.events.emit(
                OpenCodeEvent.MessagePartDelta(
                    sessionId = "sub-2",
                    messageId = "m-sub-2",
                    partId = "p-sub-2",
                    field = "text",
                    delta = "still working",
                ),
            )
            advanceUntilIdle()
            assertNull(viewModel.uiState.value.stall)
            assertNull(processingQuietSeconds(viewModel.quietDurationMs("s1")))
        }

    @Test
    fun `a provider retry is kept so the chat can say why nothing is coming`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            backend.events.emit(retryStatus(attempt = 3, message = "Rate limit exceeded"))
            advanceUntilIdle()

            assertEquals(RunRetry(attempt = 3, message = "Rate limit exceeded"), viewModel.uiState.value.retry)
            assertTrue(viewModel.uiState.value.isRunning)
        }

    @Test
    fun `the retry is dropped once the reply starts streaming`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            backend.events.emit(retryStatus(attempt = 1, message = "Overloaded"))
            advanceUntilIdle()
            assertEquals(1, viewModel.uiState.value.retry?.attempt)

            backend.events.emit(
                OpenCodeEvent.MessagePartDelta(
                    sessionId = "s1",
                    messageId = "m1",
                    partId = "p1",
                    field = "text",
                    delta = "Here you go",
                ),
            )
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.retry)
        }

    @Test
    fun `the retry is dropped when the run ends`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            backend.events.emit(retryStatus(attempt = 2, message = "Overloaded"))
            advanceUntilIdle()

            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertFalse(viewModel.uiState.value.isRunning)
            assertNull(viewModel.uiState.value.retry)
        }

    @Test
    fun `a replacement prompt does not inherit the previous run's retry`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            backend.events.emit(retryStatus(attempt = 2, message = "Overloaded"))
            advanceUntilIdle()

            viewModel.sendMessage("Try again")

            assertNull(viewModel.uiState.value.retry)
        }

    @Test
    fun `stopping a retrying run takes the retry down with it`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            backend.events.emit(retryStatus(attempt = 2, message = "Overloaded"))
            advanceUntilIdle()
            assertEquals(2, viewModel.uiState.value.retry?.attempt)

            viewModel.abort()
            advanceUntilIdle()

            assertFalse(viewModel.uiState.value.isRunning)
            assertNull(viewModel.uiState.value.retry)
        }

    @Test
    fun `a run the provider keeps failing is explained as a retry, not as producing nothing`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            backend.events.emit(retryStatus(attempt = 5, message = "Rate limit exceeded"))
            runSilentlyPastThePoll()
            viewModel.checkForStall()
            advanceUntilIdle()

            val stall = viewModel.uiState.value.stall
            assertEquals(StallReason.PROVIDER_RETRYING, stall?.reason)
            assertEquals("Rate limit exceeded", stall?.detail)
            assertFalse(stall?.isStopped ?: true)
        }

    @Test
    fun `the watchdog reports a quiet run on its own, without being asked`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel =
                ChatViewModel(
                    backend = backend,
                    eventFlow = backend.events,
                    monitorStalls = true,
                    now = { testScheduler.currentTime },
                ).also { advanceUntilIdle() }

            viewModel.sendMessage("Hello")
            // Only bounded steps: the watchdog polls for as long as the turn is marked running.
            advanceTimeBy(STALL_THRESHOLD_MS + STALL_CHECK_INTERVAL_MS)
            runCurrent()

            assertEquals(StallReason.NO_OUTPUT, viewModel.uiState.value.stall?.reason)

            // Having said its piece, it must stop asking every 30 seconds: a wedged run left open
            // would otherwise spend the battery on health checks nobody is waiting for.
            val probesWhenReported = backend.listMessagesCalls
            advanceTimeBy(STALL_CHECK_INTERVAL_MS * 4)
            runCurrent()

            assertEquals(probesWhenReported, backend.listMessagesCalls)

            // The idle ends the turn, which also ends the polling this test must not leave running.
            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.stall)
            assertFalse(viewModel.uiState.value.isRunning)
        }

    @Test
    fun `a session title being rewritten is not mistaken for progress`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            runSilentlyPastThePoll()
            // Metadata, not work: a runtime that kept sending these would otherwise hold the
            // watchdog off a genuinely dead turn for good.
            backend.events.emit(
                OpenCodeEvent.SessionUpdated(OpenCodeSession(id = "s1", title = "Renamed")),
            )
            advanceUntilIdle()
            viewModel.checkForStall()
            advanceUntilIdle()

            assertEquals(StallReason.NO_OUTPUT, viewModel.uiState.value.stall?.reason)
        }

    @Test
    fun `a run that comes back to life mid-probe is not flagged by the verdict`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            runSilentlyPastThePoll()
            // Hold the transcript read open, so the answer arrives after the run has resumed.
            backend.listMessagesDelayMs = 5_000L
            viewModel.checkForStall()
            runCurrent()

            backend.events.emit(
                OpenCodeEvent.MessagePartDelta(
                    sessionId = "s1",
                    messageId = "m1",
                    partId = "p1",
                    field = "text",
                    delta = "back to work",
                ),
            )
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.stall)
        }

    @Test
    fun `stopping the run clears the warning`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = viewModel(backend)

            viewModel.sendMessage("Hello")
            runSilentlyPastThePoll()
            viewModel.checkForStall()
            advanceUntilIdle()
            assertEquals(StallReason.NO_OUTPUT, viewModel.uiState.value.stall?.reason)

            viewModel.abort()
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.stall)
            assertFalse(viewModel.uiState.value.isRunning)
            assertNull(viewModel.quietDurationMs("s1"))
        }

    /**
     * The chat under test, reading the virtual clock so the watchdog measures the same time the
     * test advances.
     */
    private fun TestScope.viewModel(backend: FakeBackend): ChatViewModel =
        ChatViewModel(
            backend = backend,
            eventFlow = backend.events,
            now = { testScheduler.currentTime },
        ).also {
            // Let the opening health check land: a chat that has not connected queues prompts
            // offline instead of running them.
            advanceUntilIdle()
        }

    /**
     * Runs the clock past both the stall threshold and the bounded post-send poll, leaving the turn
     * exactly where a real one is abandoned: still marked running, with nothing watching it.
     */
    private fun TestScope.runSilentlyPastThePoll() {
        advanceTimeBy(STALL_THRESHOLD_MS + 1000L)
        runCurrent()
    }

    /** What OpenCode announces while it waits to try a failing provider call again. */
    private fun retryStatus(
        attempt: Int,
        message: String?,
    ): OpenCodeEvent = OpenCodeEvent.SessionStatusChanged("s1", "retry", RunRetry(attempt = attempt, message = message))

    private class FakeBackend : OpenCodeBackend {
        override val id: String = "fake"
        override val displayName: String = "Fake"
        override val kind: BackendKind = BackendKind.REMOTE
        val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 20)
        var historyMessages: List<OpenCodeMessage> = emptyList()
        var healthError: Throwable? = null

        /** Holds a transcript read open, so a test can act while a probe is in flight. */
        var listMessagesDelayMs: Long = 0L
        val abortedSessions = mutableListOf<String>()

        override suspend fun health(): OpenCodeHealth {
            healthError?.let { throw it }
            return OpenCodeHealth(true, "test")
        }

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = OpenCodeSession(id = "s1", title = title ?: "", directory = directory, time = OpenCodeTime(created = 1))

        var listMessagesCalls = 0

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> {
            listMessagesCalls++
            if (listMessagesDelayMs > 0L) delay(listMessagesDelayMs)
            return historyMessages
        }

        override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) = Unit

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

        override fun events(): Flow<OpenCodeEvent> = events
    }

    private fun assistantMessage(
        text: String? = null,
        completed: Long? = null,
        runningTool: String? = null,
        error: OpenCodeMessageError? = null,
    ): OpenCodeMessage =
        OpenCodeMessage(
            info =
                OpenCodeMessageInfo(
                    id = "assistant-1",
                    sessionId = "s1",
                    role = "assistant",
                    time = OpenCodeTime(created = 2L, completed = completed),
                    error = error,
                ),
            parts =
                listOfNotNull(
                    text?.let { OpenCodePart(id = "text-1", type = "text", text = it) },
                    runningTool?.let {
                        OpenCodePart(
                            id = "tool-1",
                            type = "tool",
                            tool = "bash",
                            state = mapOf("status" to JsonPrimitive("running"), "title" to JsonPrimitive(it)),
                        )
                    },
                ),
        )
}
