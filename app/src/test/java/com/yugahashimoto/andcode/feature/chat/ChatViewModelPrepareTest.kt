package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** When the agent is told that the user writes a message, so that it can start before that is sent. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelPrepareTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `writing a message prepares the agent once, and again after a while`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend = backend, eventFlow = backend.events, now = { testScheduler.currentTime })
            advanceUntilIdle()

            repeat(5) {
                viewModel.onComposerEdited()
                advanceTimeBy(1_000)
            }
            assertEquals(listOf<String?>(null), backend.prepared)

            advanceTimeBy(60_000)
            viewModel.onComposerEdited()
            runCurrent()
            assertEquals(listOf<String?>(null, null), backend.prepared)
        }

    @Test
    fun `the agent is not prepared during a turn, but at once after it`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend = backend, eventFlow = backend.events, now = { testScheduler.currentTime })
            advanceUntilIdle()
            viewModel.sendMessage("Hello")
            runCurrent()

            viewModel.onComposerEdited()
            runCurrent()
            assertEquals(emptyList<String?>(), backend.prepared)

            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            runCurrent()
            viewModel.onComposerEdited()
            runCurrent()
            assertEquals(listOf<String?>("s1"), backend.prepared)

            viewModel.sendMessage("And now?")
            runCurrent()
            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            runCurrent()
            viewModel.onComposerEdited()
            runCurrent()
            assertEquals(listOf<String?>("s1", "s1"), backend.prepared)
        }

    @Test
    fun `the agent is not prepared for a new chat with a system prompt of its own`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend = backend, eventFlow = backend.events, now = { testScheduler.currentTime })
            advanceUntilIdle()

            viewModel.selectSystemPrompt("reviewer")
            viewModel.onComposerEdited()
            runCurrent()

            assertEquals(emptyList<String?>(), backend.prepared)
        }

    private class FakeBackend : OpenCodeBackend {
        override val id = "fake"
        override val displayName = "Fake"
        override val kind = BackendKind.LOCAL
        val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 20)

        /** The chat of each call, null for a new one. */
        val prepared = mutableListOf<String?>()

        override suspend fun prepareMessage(
            sessionId: String?,
            directory: String?,
            request: PromptRequest,
        ) {
            prepared += sessionId
        }

        override suspend fun health() = OpenCodeHealth(true, "test")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ) = OpenCodeSession(id = "s1", title = title.orEmpty(), directory = directory)

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = emptyList()

        override suspend fun listProviders() = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) = Unit

        override suspend fun abortSession(sessionId: String) = true

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ) = true

        override fun events(): Flow<OpenCodeEvent> = events
    }
}
