package com.yugahashimoto.andcode.feature.inbox

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.data.connection.ConnectionProfile
import com.yugahashimoto.andcode.data.repository.RuntimeActivityRepository
import com.yugahashimoto.andcode.data.repository.RuntimeCatalogRepository
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.FOLLOW_UP_LOOKUP_TIMEOUT_MS
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeConnectionStore
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.runtime.followUpPrompt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InboxViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class Fixture(
        val target: FakeTarget,
        val activity: RuntimeActivityRepository,
        val viewModel: InboxViewModel,
        val stopped: MutableList<String>,
    )

    private fun fixture(
        scope: TestScope,
        target: FakeTarget = FakeTarget(),
    ): Fixture {
        val registry = RuntimeRegistry(store = FakeStore(target.id), localTarget = target, remoteFactory = { error("unused") })
        val catalog = RuntimeCatalogRepository(registry, scope)
        val activity = RuntimeActivityRepository(registry, scope)
        val stopped = mutableListOf<String>()
        val viewModel = InboxViewModel(catalog, activity, registry, onStopped = { stopped += it })
        return Fixture(target, activity, viewModel, stopped)
    }

    @Test
    fun `an approval is answered on its original runtime after switching agents`() =
        runTest(dispatcher) {
            val local = FakeTarget(agent = LocalAgent.OPEN_CODE)
            val other = FakeTarget("other")
            val registry =
                RuntimeRegistry(
                    store = FakeStore(local.id),
                    localTarget = local,
                    additionalTargets = listOf(other),
                    remoteFactory = { error("unused") },
                )
            val scope = TestScope(dispatcher)
            val activity = RuntimeActivityRepository(registry, scope)
            val viewModel = InboxViewModel(RuntimeCatalogRepository(registry, scope), activity, registry)
            advanceUntilIdle()
            activity.markSessionRunning("fresh")
            registry.select(other.id)
            advanceUntilIdle()
            local.events.emit(OpenCodeEvent.PermissionAsked(PermissionRequest("p1", "fresh", "bash")))
            advanceUntilIdle()
            val approval = viewModel.state.value.content.approvals.single()
            assertEquals(local.id, approval.chat.runtimeId)
            viewModel.respond(approval.request, PermissionResponse.ONCE, remember = false)
            advanceUntilIdle()
            assertEquals(listOf("fresh/p1/once"), local.answers)
            assertTrue(other.answers.isEmpty())
            assertTrue(activity.state.value.permissions.isEmpty())
        }

    @Test
    fun `answering an approval resolves it, and a refused answer says so`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            advanceUntilIdle()
            f.target.events.emit(OpenCodeEvent.PermissionAsked(PermissionRequest("p1", "s1", "bash")))
            f.target.events.emit(OpenCodeEvent.PermissionAsked(PermissionRequest("p2", "s1", "edit")))
            advanceUntilIdle()
            assertEquals(2, f.viewModel.state.value.content.approvals.size)

            f.viewModel.respond(PermissionRequest("p1", "s1", "bash"), PermissionResponse.ONCE, remember = false)
            advanceUntilIdle()
            assertEquals(listOf("p2"), f.viewModel.state.value.content.approvals.map { it.request.id })
            assertEquals(listOf("s1/p1/once"), f.target.answers)

            f.target.acceptAnswers = false
            f.viewModel.respond(PermissionRequest("p2", "s1", "edit"), PermissionResponse.REJECT, remember = false)
            advanceUntilIdle()
            assertEquals(listOf("p2"), f.viewModel.state.value.content.approvals.map { it.request.id })
            assertEquals(InboxFailure.APPROVAL, f.viewModel.state.value.failure)
            assertTrue(f.viewModel.state.value.answeringIds.isEmpty())
        }

    @Test
    fun `a reply goes to its chat and moves it from finished to running`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            advanceUntilIdle()
            f.target.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            val chat = f.viewModel.state.value.content.finished.single()

            f.viewModel.reply(chat, "  now add a test  ")
            advanceUntilIdle()

            assertEquals(listOf("s1" to "now add a test"), f.target.prompts.map { it.first to it.second.text })
            assertTrue(f.viewModel.state.value.content.finished.isEmpty())
            assertEquals(listOf("s1"), f.viewModel.state.value.content.running.map { it.chat.sessionId })
        }

    @Test
    fun `a chat waiting on the drawer's undo is left out, and comes back if the removal is undone`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            advanceUntilIdle()
            f.activity.markSessionRunning("s1")
            advanceUntilIdle()
            assertEquals(listOf("s1"), f.viewModel.state.value.content.running.map { it.chat.sessionId })

            f.viewModel.setHidden(setOf("s1"))
            advanceUntilIdle()
            assertTrue(f.viewModel.state.value.content.running.isEmpty())

            f.viewModel.setHidden(emptySet())
            advanceUntilIdle()
            assertEquals(listOf("s1"), f.viewModel.state.value.content.running.map { it.chat.sessionId })
        }

    @Test
    fun `the chat on screen is omitted from the inbox until the user leaves it`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            advanceUntilIdle()
            f.activity.markSessionRunning("s1")
            advanceUntilIdle()

            f.viewModel.setVisibleSession("s1")
            advanceUntilIdle()
            assertTrue(f.viewModel.state.value.content.isEmpty)

            f.viewModel.setVisibleSession(null)
            advanceUntilIdle()
            assertEquals(listOf("s1"), f.viewModel.state.value.content.running.map { it.chat.sessionId })
        }

    @Test
    fun `a subagent seen only on the event stream is filed under its parent, not listed as its own chat`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            advanceUntilIdle()
            f.activity.markSessionRunning("s1")
            f.target.events.emit(OpenCodeEvent.SessionCreated(OpenCodeSession(id = "child", parentId = "s1")))
            f.target.events.emit(OpenCodeEvent.PermissionAsked(PermissionRequest("p1", "child", "bash")))
            advanceUntilIdle()

            val content = f.viewModel.state.value.content
            assertEquals(listOf("s1"), content.approvals.map { it.chat.sessionId })
            assertTrue("the parent waits on the approval, so it is not also running", content.running.isEmpty())
            assertEquals(1, content.needsYou)
        }

    @Test
    fun `a reply carries the agent and model of the chat's last prompt`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            advanceUntilIdle()
            f.target.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            val chat = f.viewModel.state.value.content.finished.single()
            f.target.messages =
                listOf(
                    OpenCodeMessage(
                        OpenCodeMessageInfo(
                            id = "m1",
                            sessionId = "s1",
                            role = "user",
                            agent = "plan",
                            model = OpenCodeModelReference("anthropic", "claude-sonnet"),
                        ),
                    ),
                    OpenCodeMessage(OpenCodeMessageInfo(id = "m2", sessionId = "s1", role = "assistant", agent = "build")),
                )

            f.viewModel.reply(chat, "go on")
            advanceUntilIdle()
            val sent = f.target.prompts.single().second
            assertEquals("go on", sent.text)
            assertEquals("plan", sent.agent)
            assertEquals("anthropic", sent.providerId)
            assertEquals("claude-sonnet", sent.modelId)
        }

    @Test
    fun `a transcript that cannot be read sends nothing and leaves the chat finished`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            advanceUntilIdle()
            f.target.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            val chat = f.viewModel.state.value.content.finished.single()
            f.target.messagesFail = true

            f.viewModel.reply(chat, "hello")
            advanceUntilIdle()

            assertTrue(f.target.prompts.isEmpty())
            assertEquals(InboxFailure.REPLY, f.viewModel.state.value.failure)
            assertTrue(f.viewModel.state.value.sendingIds.isEmpty())
            assertTrue(f.viewModel.state.value.content.running.isEmpty())
            assertEquals(listOf("s1"), f.viewModel.state.value.content.finished.map { it.sessionId })
        }

    @Test
    fun `a transcript read that never returns fails the reply at the timeout`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            advanceUntilIdle()
            f.target.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            val chat = f.viewModel.state.value.content.finished.single()
            f.target.messagesGate = CompletableDeferred()

            f.viewModel.reply(chat, "hello")
            advanceTimeBy(FOLLOW_UP_LOOKUP_TIMEOUT_MS - 1)
            assertEquals("still waiting out the timeout", setOf("s1"), f.viewModel.state.value.sendingIds)
            assertTrue(f.target.prompts.isEmpty())

            advanceUntilIdle()
            assertTrue(f.target.prompts.isEmpty())
            assertEquals(InboxFailure.REPLY, f.viewModel.state.value.failure)
            assertTrue(f.viewModel.state.value.sendingIds.isEmpty())
            assertTrue(f.viewModel.state.value.content.running.isEmpty())
            assertEquals(listOf("s1"), f.viewModel.state.value.content.finished.map { it.sessionId })
        }

    @Test
    fun `a readable transcript without an agent or model still sends the reply`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            advanceUntilIdle()
            f.target.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            val chat = f.viewModel.state.value.content.finished.single()
            // No user message at all: OpenCode 2.x keeps agent and model as session state instead.
            f.target.messages =
                listOf(OpenCodeMessage(OpenCodeMessageInfo(id = "m1", sessionId = "s1", role = "assistant", agent = "build")))

            f.viewModel.reply(chat, "no user message")
            advanceUntilIdle()
            val first = f.target.prompts.single().second
            assertEquals("no user message", first.text)
            assertNull(first.agent)
            assertNull(first.providerId)
            assertNull(first.modelId)

            f.target.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            // A user message that names no agent or model, as an OpenCode 2.x transcript has it.
            f.target.messages = listOf(OpenCodeMessage(OpenCodeMessageInfo(id = "m2", sessionId = "s1", role = "user")))

            f.viewModel.reply(f.viewModel.state.value.content.finished.single(), "no agent")
            advanceUntilIdle()
            val second = f.target.prompts.last().second
            assertEquals("no agent", second.text)
            assertNull(second.agent)
            assertNull(second.providerId)
            assertNull(second.modelId)
        }

    @Test
    fun `while the transcript lookup is in flight the chat is finished, marked sending and not running`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            advanceUntilIdle()
            f.target.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            val chat = f.viewModel.state.value.content.finished.single()
            val gate = CompletableDeferred<Unit>()
            f.target.messagesGate = gate

            f.viewModel.reply(chat, "hello")
            runCurrent()

            val state = f.viewModel.state.value
            assertEquals(setOf("s1"), state.sendingIds)
            assertEquals(listOf("s1"), state.content.finished.map { it.sessionId })
            assertTrue(state.content.running.isEmpty())
            assertTrue(f.target.prompts.isEmpty())

            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf("s1" to "hello"), f.target.prompts.map { it.first to it.second.text })
            assertEquals(listOf("s1"), f.viewModel.state.value.content.running.map { it.chat.sessionId })
        }

    @Test
    fun `mark all as read leaves a chat whose reply has not gone out yet`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            advanceUntilIdle()
            f.target.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            val chat = f.viewModel.state.value.content.finished.single()
            f.target.messagesGate = CompletableDeferred()
            f.viewModel.reply(chat, "hello")
            runCurrent()

            f.viewModel.markAllRead()
            runCurrent()

            // Gone from the list now, the row could not give the draft back if the lookup failed.
            assertEquals(listOf("s1"), f.viewModel.state.value.content.finished.map { it.sessionId })
        }

    @Test
    fun `a cancelled transcript lookup is cancellation, not a failed lookup`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            f.target.messagesGate = CompletableDeferred()
            var outcome: Throwable? = null

            val job =
                launch {
                    try {
                        followUpPrompt(f.target, "s1", "hello")
                    } catch (error: Throwable) {
                        outcome = error
                        throw error
                    }
                }
            runCurrent()
            job.cancelAndJoin()

            assertTrue(job.isCancelled)
            assertTrue("cancellation is not read as a transcript failure", outcome is CancellationException)
        }

    @Test
    fun `a reply that fails to go out puts the chat back under finished`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            advanceUntilIdle()
            f.target.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            val chat = f.viewModel.state.value.content.finished.single()
            f.target.sendFails = true

            f.viewModel.reply(chat, "hello")
            advanceUntilIdle()

            assertEquals(InboxFailure.REPLY, f.viewModel.state.value.failure)
            assertTrue(f.viewModel.state.value.content.running.isEmpty())
            assertEquals(listOf("s1"), f.viewModel.state.value.content.finished.map { it.sessionId })
        }

    @Test
    fun `a failed reply stays flagged for its own chat while another reply starts and goes out`() =
        runTest(dispatcher) {
            val target =
                FakeTarget().apply {
                    sessions =
                        listOf(
                            OpenCodeSession(id = "s1", title = "A"),
                            OpenCodeSession(id = "s2", title = "B"),
                        )
                }
            val f = fixture(TestScope(dispatcher), target)
            advanceUntilIdle()
            f.target.events.emit(OpenCodeEvent.SessionIdle("s1"))
            f.target.events.emit(OpenCodeEvent.SessionIdle("s2"))
            advanceUntilIdle()
            val (a, b) = f.viewModel.state.value.content.finished.sortedBy { it.sessionId }
            f.target.failSendFor = setOf("s1")

            f.viewModel.reply(a, "first")
            advanceUntilIdle()
            assertEquals(setOf("s1"), f.viewModel.state.value.failedReplyIds)

            // The next reply clears the screen-wide failure as it starts and goes out without one, so
            // that flag no longer says the first chat failed; its own entry still does.
            f.viewModel.reply(b, "second")
            advanceUntilIdle()
            assertEquals(null, f.viewModel.state.value.failure)
            assertEquals(setOf("s1"), f.viewModel.state.value.failedReplyIds)

            f.viewModel.consumeReplyFailure("s1")
            advanceUntilIdle()
            assertTrue(f.viewModel.state.value.failedReplyIds.isEmpty())
        }

    @Test
    fun `replying again to a chat whose reply failed starts it clean`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            advanceUntilIdle()
            f.target.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            val chat = f.viewModel.state.value.content.finished.single()
            f.target.sendFails = true
            f.viewModel.reply(chat, "hello")
            advanceUntilIdle()
            assertEquals(setOf("s1"), f.viewModel.state.value.failedReplyIds)

            f.target.sendFails = false
            f.viewModel.reply(f.viewModel.state.value.content.finished.single(), "hello again")
            advanceUntilIdle()
            assertTrue(f.viewModel.state.value.failedReplyIds.isEmpty())
        }

    @Test
    fun `a chat can be stopped while its reply is still going out`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            advanceUntilIdle()
            f.target.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            val chat = f.viewModel.state.value.content.finished.single()
            val gate = CompletableDeferred<Unit>()
            f.target.sendGate = gate

            f.viewModel.reply(chat, "hello")
            advanceUntilIdle()
            assertEquals(setOf("s1"), f.viewModel.state.value.sendingIds)
            assertTrue(f.viewModel.state.value.stoppingIds.isEmpty())

            f.viewModel.stop(f.viewModel.state.value.content.running.single().chat)
            advanceUntilIdle()
            assertEquals(listOf("s1"), f.target.aborted)

            gate.complete(Unit)
            advanceUntilIdle()
            assertTrue(f.viewModel.state.value.sendingIds.isEmpty())
        }

    @Test
    fun `stop ends the run at once and asks the runtime to abort`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            advanceUntilIdle()
            f.activity.markSessionRunning("s1")
            advanceUntilIdle()
            val run = f.viewModel.state.value.content.running.single()

            f.viewModel.stop(run.chat)
            advanceUntilIdle()

            assertTrue(f.viewModel.state.value.content.running.isEmpty())
            assertEquals(listOf("s1"), f.target.aborted)
            assertEquals(listOf("s1"), f.stopped)
        }

    @Test
    fun `another agent's chat is not replied to from the inbox, and a vanished runtime is not stood in for`() =
        runTest(dispatcher) {
            val f = fixture(TestScope(dispatcher))
            advanceUntilIdle()
            val elsewhere = InboxChat("s9", "Elsewhere", runtimeId = "gone", agent = null, updatedAt = 0L, canReply = false)

            f.viewModel.reply(elsewhere, "hello")
            advanceUntilIdle()
            assertTrue(f.target.prompts.isEmpty())
            assertTrue(f.viewModel.state.value.content.running.isEmpty())

            f.viewModel.stop(elsewhere)
            advanceUntilIdle()
            assertTrue(f.target.aborted.isEmpty())
            assertEquals(InboxFailure.STOP, f.viewModel.state.value.failure)
        }

    private class FakeStore(
        override var selectedRuntimeId: String?,
    ) : RuntimeConnectionStore {
        override fun connections(): List<ConnectionProfile> = emptyList()

        override fun upsertConnection(profile: ConnectionProfile) = Unit

        override fun deleteConnection(id: String) = Unit
    }

    private class FakeTarget(
        override val id: String = "local",
        override val agent: LocalAgent? = null,
    ) : RuntimeTarget {
        override val type: RuntimeType = RuntimeType.LOCAL
        override val displayName: String = id
        override val kind: BackendKind = BackendKind.LOCAL
        override val state = MutableStateFlow<RuntimeState>(RuntimeState.Connected("1.0"))
        val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 16)
        val answers = mutableListOf<String>()
        val prompts = mutableListOf<Pair<String, PromptRequest>>()
        val aborted = mutableListOf<String>()
        var acceptAnswers = true
        var messages: List<OpenCodeMessage> = emptyList()
        var messagesFail = false
        var messagesGate: CompletableDeferred<Unit>? = null
        var sendFails = false

        /** Chats whose sends fail, when only some should. */
        var failSendFor: Set<String> = emptySet()
        var sendGate: CompletableDeferred<Unit>? = null
        var sessions = listOf(OpenCodeSession(id = "s1", title = "Fix login"))

        override suspend fun connect(): Result<OpenCodeHealth> = Result.success(OpenCodeHealth(true, "1.0"))

        override fun disconnect() = Unit

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, "1.0")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = sessions

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = error("unused")

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> {
            messagesGate?.await()
            check(!messagesFail) { "transcript unreadable" }
            return messages
        }

        override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun listWorkspaces(): List<WorkspaceRef> = emptyList()

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) {
            check(!sendFails && sessionId !in failSendFor) { "send refused" }
            sendGate?.await()
            prompts += sessionId to request
        }

        override suspend fun abortSession(sessionId: String): Boolean {
            aborted += sessionId
            return true
        }

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ): Boolean {
            answers += "$sessionId/$permissionId/${response.apiValue}"
            return acceptAnswers
        }

        override fun events(): Flow<OpenCodeEvent> = events
    }
}
