package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.McpDecision
import com.yugahashimoto.andcode.core.api.McpElicitation
import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeApiException
import com.yugahashimoto.andcode.core.api.OpenCodeCommand
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageError
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeSkill
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.api.QuestionPrompt
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.core.api.RunRetry
import com.yugahashimoto.andcode.data.security.InMemorySharedPreferences
import com.yugahashimoto.andcode.data.settings.Draft
import com.yugahashimoto.andcode.data.settings.DraftStore
import com.yugahashimoto.andcode.data.settings.SessionEffort
import com.yugahashimoto.andcode.data.settings.SessionEffortRepository
import com.yugahashimoto.andcode.data.settings.backupModelKey
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeCapabilities
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.local.AntigravityStreamJsonParser
import com.yugahashimoto.andcode.runtime.local.AntigravitySubagentTranscript
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {
    private companion object {
        const val TEXT_FIELD = "text"
    }

    private val secondPromptCall = "prompt:second"
    private val abortCall = "abort:s1"
    private val steerMode = "steer"
    private val heldPrompt = "hold"
    private val heldPromptCall = "prompt:$heldPrompt"
    private val queuedPromptText = "later"
    private val otherSessionId = "other"
    private val firstPromptCall = "prompt:first"
    private val dispatcher = StandardTestDispatcher()

    // Shared by the workspace-attachment tests below, which send and then assert on the same
    // file names and prompt words.
    private val archiveZipFilename = "archive.zip"
    private val specPdfFilename = "spec.pdf"
    private val pleaseReadThisPrompt = "please read this"
    private val summarisePrompt = "summarise"

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /**
     * A chat's session is not created until its first message, so a preset picked in a blank chat
     * is held here and written to that session before its turn goes out. It lives on this view
     * model rather than on the agent because it belongs to this chat: an agent-wide slot would be
     * consumed by whichever session was created first, including one a schedule, a voice turn, or
     * the quick-input widget made in the meantime.
     */
    @Test
    fun `MCP questions wait for an explicit accept decline or cancel even when no fields are required`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(questions = true))
            val vm = ChatViewModel(backend)
            advanceUntilIdle()
            vm.openSession("s1")
            advanceUntilIdle()
            val params =
                Json.parseToJsonElement(
                    """{"mode":"form","serverName":"codex_apps","message":"Proceed?",
                    "requestedSchema":{"type":"object","properties":{}}}""",
                )
            val form = requireNotNull(McpElicitation.parse(params.jsonObject))
            val actions = listOf(vm::submitQuestion, vm::cancelQuestion, vm::dismissQuestion)
            actions.forEachIndexed { index, action ->
                val request = QuestionRequest("mcp-$index", "s1", form.questions, elicitation = form)
                backend.events.tryEmit(OpenCodeEvent.QuestionAsked(request))
                runCurrent()
                assertTrue(vm.uiState.value.pendingQuestions.single().canSubmit)
                assertEquals(index, backend.decisions.size)
                action(request.id)
                runCurrent()
                assertTrue(vm.uiState.value.pendingQuestions.isEmpty())
            }
            assertEquals(listOf(McpDecision.ACCEPT, McpDecision.DECLINE, McpDecision.CANCEL), backend.decisions)
        }

    @Test
    fun `a preset picked before the first message is applied to the session it creates`() =
        runTest(dispatcher) {
            val applied = mutableListOf<Pair<String, String?>>()
            val backend = FakeBackend()
            val viewModel =
                ChatViewModel(backend, onApplySystemPrompt = { sessionId, presetId -> applied += sessionId to presetId })
            advanceUntilIdle()

            viewModel.selectSystemPrompt("debug")
            assertEquals("debug", viewModel.uiState.value.draftSystemPrompt?.id)

            viewModel.sendMessage("Hello")
            advanceUntilIdle()

            assertEquals(listOf("s1" to "debug"), applied)
            // Consumed by the session it was picked for, so the next blank chat starts clean.
            assertNull(viewModel.uiState.value.draftSystemPrompt)
        }

    /** With a session already open there is nothing to hold: the choice goes straight to it. */
    @Test
    fun `a preset picked in an open chat is applied to that chat at once`() =
        runTest(dispatcher) {
            val applied = mutableListOf<Pair<String, String?>>()
            val backend = FakeBackend()
            val viewModel =
                ChatViewModel(backend, onApplySystemPrompt = { sessionId, presetId -> applied += sessionId to presetId })
            advanceUntilIdle()
            viewModel.sendMessage("Hello")
            advanceUntilIdle()

            viewModel.selectSystemPrompt("research")

            assertEquals(listOf("s1" to "research"), applied)
            assertNull(viewModel.uiState.value.draftSystemPrompt)
        }

    /**
     * Dictation is ended by showing another chat, not by sending: a send keeps the same chat and
     * the same transcript, while [ChatUiState.chatGeneration] is what distinguishes chats.
     */
    @Test
    fun `sending keeps the chat generation while showing another chat changes it`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.sessionsById = mapOf("s2" to OpenCodeSession(id = "s2", title = "Other chat"))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            val generation = viewModel.uiState.value.chatGeneration

            viewModel.sendMessage("Hello")
            advanceUntilIdle()
            assertEquals(generation, viewModel.uiState.value.chatGeneration)

            viewModel.openSession("s2")
            advanceUntilIdle()
            assertEquals(generation + 1, viewModel.uiState.value.chatGeneration)

            viewModel.newSession()
            assertEquals(generation + 2, viewModel.uiState.value.chatGeneration)
        }

    /** Unsent composer text is kept per session, so reopening a chat brings its draft back (#355). */
    @Test
    fun `a saved draft is loaded back for its own session only`() =
        runTest(dispatcher) {
            val store = InMemoryDraftStore()
            val viewModel = ChatViewModel(FakeBackend(), draftRepo = store)
            advanceUntilIdle()

            viewModel.saveDraft("s1", "half-written prompt")

            assertEquals("half-written prompt", viewModel.loadDraft("s1")?.text)
            assertNull(viewModel.loadDraft("s2"))
        }

    /** Emptying the field must not leave a blank draft behind to be restored over a fresh chat. */
    @Test
    fun `saving blank text clears the stored draft`() =
        runTest(dispatcher) {
            val store = InMemoryDraftStore()
            val viewModel = ChatViewModel(FakeBackend(), draftRepo = store)
            advanceUntilIdle()
            viewModel.saveDraft("s1", "something")

            viewModel.saveDraft("s1", "   ")

            assertNull(viewModel.loadDraft("s1"))
        }

    /** Once the text is sent it is no longer a draft, or it would reappear in the composer. */
    @Test
    fun `sending a message clears the session's stored draft`() =
        runTest(dispatcher) {
            val store = InMemoryDraftStore()
            val viewModel = ChatViewModel(FakeBackend(), draftRepo = store)
            advanceUntilIdle()
            viewModel.sendMessage("Hello")
            advanceUntilIdle()
            viewModel.saveDraft("s1", "next thing")

            viewModel.sendMessage("next thing")
            advanceUntilIdle()

            assertNull(viewModel.loadDraft("s1"))
        }

    /** The choice belongs to the chat it was made in, so leaving that chat drops it. */
    @Test
    fun `starting another blank chat drops the previous draft preset`() =
        runTest(dispatcher) {
            val applied = mutableListOf<Pair<String, String?>>()
            val backend = FakeBackend()
            val viewModel =
                ChatViewModel(backend, onApplySystemPrompt = { sessionId, presetId -> applied += sessionId to presetId })
            advanceUntilIdle()
            viewModel.selectSystemPrompt("debug")

            viewModel.newSession()
            viewModel.sendMessage("Hello")
            advanceUntilIdle()

            assertTrue(applied.isEmpty())
            assertNull(viewModel.uiState.value.draftSystemPrompt)
        }

    /**
     * A preset belongs to a session, not to a turn: `ClaudeCodeTarget` reads one `promptId` off the
     * session record for every turn it sends. So while the session is still being created there is
     * one choice to make about it, and a second tap before it exists replaces the first rather than
     * queueing behind it - which is also what a tap does once the chat has a session.
     */
    @Test
    fun `the last preset picked before the session exists is the one applied`() =
        runTest(dispatcher) {
            val applied = mutableListOf<Pair<String, String?>>()
            val backend = FakeBackend()
            val viewModel =
                ChatViewModel(backend, onApplySystemPrompt = { sessionId, presetId -> applied += sessionId to presetId })
            advanceUntilIdle()
            viewModel.selectSystemPrompt("debug")

            viewModel.sendMessage("Hello")
            viewModel.selectSystemPrompt("research")
            advanceUntilIdle()

            assertEquals(listOf("s1" to "research"), applied)
            // Nothing orphaned: the chip and the session now say the same thing.
            assertNull(viewModel.uiState.value.draftSystemPrompt)
        }

    /**
     * Starting another blank chat before the send's createSession returns means the session it
     * creates belongs to the *new* chat, so the abandoned chat's preset must not follow it there -
     * dropping the choice is right, applying it is not.
     */
    @Test
    fun `a preset is not applied to a chat it was not chosen in`() =
        runTest(dispatcher) {
            val applied = mutableListOf<Pair<String, String?>>()
            val backend = FakeBackend()
            val viewModel =
                ChatViewModel(backend, onApplySystemPrompt = { sessionId, presetId -> applied += sessionId to presetId })
            advanceUntilIdle()
            viewModel.selectSystemPrompt("debug")

            viewModel.sendMessage("Hello")
            viewModel.newSession()
            advanceUntilIdle()

            assertTrue(applied.isEmpty())
        }

    /**
     * An offline prompt is held until the server returns, and the session is created when it drains.
     * The chat's choice at that moment is what the session gets - there is nothing per-prompt to
     * carry, since every turn of that session reads the same record.
     */
    @Test
    fun `an offline prompt takes the chat's preset when the queue drains`() =
        runTest(dispatcher) {
            val applied = mutableListOf<Pair<String, String?>>()
            val backend = FakeBackend(healthy = false)
            val viewModel =
                ChatViewModel(
                    backend,
                    eventFlow = backend.events,
                    onApplySystemPrompt = { sessionId, presetId -> applied += sessionId to presetId },
                )
            advanceUntilIdle()

            viewModel.selectSystemPrompt("debug")
            viewModel.sendMessage("Hello")
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.isOfflineQueued)
            assertTrue(applied.isEmpty())

            backend.events.tryEmit(OpenCodeEvent.ServerConnected)
            advanceUntilIdle()

            assertEquals(listOf("s1" to "debug"), applied)
        }

    /** Clearing the preset for this chat is a choice too, not the absence of one. */
    @Test
    fun `picking None before the first message is applied as None`() =
        runTest(dispatcher) {
            val applied = mutableListOf<Pair<String, String?>>()
            val backend = FakeBackend()
            val viewModel =
                ChatViewModel(backend, onApplySystemPrompt = { sessionId, presetId -> applied += sessionId to presetId })
            advanceUntilIdle()

            viewModel.selectSystemPrompt(null)
            viewModel.sendMessage("Hello")
            advanceUntilIdle()

            assertEquals(listOf<Pair<String, String?>>("s1" to null), applied)
        }

    @Test
    fun `sending blank input does nothing`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("   ")
            advanceUntilIdle()

            assertEquals(0, backend.createSessionCalls)
            assertEquals(0, backend.sentPrompts.size)
            assertTrue(viewModel.uiState.value.messages.isEmpty())
        }

    @Test
    fun `sending text creates a session and shows user message immediately`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("Hello")
            advanceUntilIdle()

            assertEquals(1, backend.createSessionCalls)
            assertEquals("s1", viewModel.uiState.value.sessionId)
            assertEquals("Hello", viewModel.uiState.value.messages.single().text)
            assertTrue(viewModel.uiState.value.messages.single().isUser)
            assertEquals("Hello", backend.sentPrompts.single().second.text)
        }

    @Test
    fun `recovers connection after a transient send failure once the runtime is reachable again`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            backend.failCreateSession = true

            viewModel.sendMessage("Hello")
            runCurrent()

            assertEquals(
                ChatErrorKind.TRANSIENT_CONNECTION,
                classifyChatError(viewModel.uiState.value.error),
            )

            backend.failCreateSession = false
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.error)
            assertTrue(viewModel.uiState.value.isConnected)
        }

    @Test
    fun `keeps retrying recovery while the runtime stays unreachable`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            backend.failCreateSession = true
            backend.healthFailuresRemaining = 2

            viewModel.sendMessage("Hello")

            // Initial probe fails; the reconnecting card stays up and another probe is scheduled.
            advanceTimeBy(TRANSIENT_RECOVERY_DELAY_MS)
            assertEquals(
                ChatErrorKind.TRANSIENT_CONNECTION,
                classifyChatError(viewModel.uiState.value.error),
            )

            // Second probe fails too, still no recovery and no error masking.
            advanceTimeBy(TRANSIENT_RECOVERY_RETRY_DELAY_MS)
            assertEquals(
                ChatErrorKind.TRANSIENT_CONNECTION,
                classifyChatError(viewModel.uiState.value.error),
            )

            // Runtime comes back; the next probe succeeds and clears the error.
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.error)
            assertTrue(viewModel.uiState.value.isConnected)
        }

    @Test
    fun `reconnect that runs out of attempts says so and can be retried by hand`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            backend.failCreateSession = true
            backend.healthFailuresRemaining = Int.MAX_VALUE

            viewModel.sendMessage("Hello")
            advanceTimeBy(TRANSIENT_RECOVERY_DELAY_MS)
            runCurrent()
            // Still inside the automatic attempts: the card keeps showing that it is reconnecting.
            assertFalse(viewModel.uiState.value.reconnectStalled)

            // #578: once every automatic attempt has failed, the card must stop claiming it is
            // reconnecting, instead of spinning forever with nothing left running.
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.reconnectStalled)
            assertEquals(
                ChatErrorKind.TRANSIENT_CONNECTION,
                classifyChatError(viewModel.uiState.value.error),
            )

            backend.healthFailuresRemaining = 0
            backend.failCreateSession = false
            viewModel.retryReconnect()
            assertFalse(viewModel.uiState.value.reconnectStalled)
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.error)
            assertFalse(viewModel.uiState.value.reconnectStalled)
            assertTrue(viewModel.uiState.value.isConnected)
        }

    @Test
    fun `sending attachments without text creates a prompt`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.addAttachment(PromptAttachment("photo.jpg", "image/jpeg", "data:image/jpeg;base64,/9j/4AAQ"))

            viewModel.sendMessage("")
            advanceUntilIdle()

            assertEquals(1, backend.sentPrompts.size)
            assertEquals("photo.jpg", backend.sentPrompts.single().second.attachments.single().filename)
        }

    @Test
    fun `video attachment is blocked instead of failing the session`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.addAttachment(PromptAttachment("clip.mp4", "video/mp4", "data:video/mp4;base64,AAAA"))

            viewModel.sendMessage("fix this")
            advanceUntilIdle()

            assertEquals(0, backend.sentPrompts.size)
            assertEquals(0, backend.createSessionCalls)
            assertNotNull(viewModel.uiState.value.error)
            assertTrue(viewModel.uiState.value.error!!.contains("Video", ignoreCase = true))
        }

    @Test
    fun `video block uses the injected message`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend, videoNotSupportedMessage = "custom-video-message")
            advanceUntilIdle()
            viewModel.addAttachment(PromptAttachment("clip.mp4", "video/mp4", "data:video/mp4;base64,AAAA"))

            viewModel.sendMessage("fix this")
            advanceUntilIdle()

            assertEquals(0, backend.sentPrompts.size)
            assertEquals("custom-video-message", viewModel.uiState.value.error)
        }

    @Test
    fun `creating a session refreshes the shell catalog`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            var refreshes = 0
            val viewModel = ChatViewModel(backend, onSessionCreated = { refreshes++ })
            advanceUntilIdle()

            viewModel.sendMessage("Hello")
            advanceUntilIdle()

            assertEquals(1, refreshes)
        }

    @Test
    fun `a new sub-chat refreshes the catalog once so the drawer can list it`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            var refreshes = 0
            val viewModel = ChatViewModel(backend, onSessionCreated = { refreshes++ })
            viewModel.openSession("s1")
            advanceUntilIdle()
            val before = refreshes

            val child = OpenCodeSession(id = "sub-1", title = "Explore", parentId = "s1")
            backend.events.emit(OpenCodeEvent.SessionCreated(child))
            backend.events.emit(OpenCodeEvent.SessionCreated(child))
            backend.events.emit(OpenCodeEvent.SessionCreated(OpenCodeSession(id = "top", title = "Other")))
            advanceUntilIdle()

            assertEquals(before + 1, refreshes)
        }

    @Test
    fun `selected workspace is used when creating a new session`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.selectWorkspace("/root/demo")
            viewModel.sendMessage("Work here")
            advanceUntilIdle()

            assertEquals("/root/demo", backend.lastCreateDirectory)
            assertEquals("/root/demo", viewModel.uiState.value.selectedWorkspacePath)
        }

    @Test
    fun `slash command for a known backend command is executed as a command`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("/changelog v1.0")
            advanceUntilIdle()

            assertEquals(0, backend.sentPrompts.size)
            assertEquals(1, backend.executedCommands.size)
            assertEquals("changelog", backend.executedCommands.single().command)
            assertEquals("v1.0", backend.executedCommands.single().arguments)
            assertEquals(1, backend.createSessionCalls)
            assertEquals("/changelog v1.0", viewModel.uiState.value.messages.single().text)
        }

    @Test
    fun `slash command for a known skill is executed as a command`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("/git-release")
            advanceUntilIdle()

            assertEquals(0, backend.sentPrompts.size)
            assertEquals(1, backend.executedCommands.size)
            assertEquals("git-release", backend.executedCommands.single().command)
            assertEquals("", backend.executedCommands.single().arguments)
        }

    @Test
    fun `slash command that is not known is sent as a plain prompt`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("/nonexistent")
            advanceUntilIdle()

            assertEquals(1, backend.sentPrompts.size)
            assertEquals("/nonexistent", backend.sentPrompts.single().second.text)
            assertEquals(0, backend.executedCommands.size)
        }

    @Test
    fun `refresh slash catalog loads commands and skills`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.refreshSlashCatalog()
            advanceUntilIdle()

            assertEquals(listOf("changelog"), viewModel.uiState.value.slashCommands.map { it.name })
            assertEquals(listOf("git-release"), viewModel.uiState.value.slashSkills.map { it.name })
        }

    @Test
    fun `slash suggestions merge app commands with backend commands and skills`() {
        val suggestions =
            SlashCommandRegistry.suggestions(
                query = "/",
                backendCommands = listOf(OpenCodeCommand("commit", "Write commit")),
                backendSkills = listOf(OpenCodeSkill("git-release", "Create a release", "release")),
            )
        val names = suggestions.map { it.name }
        assertTrue("/new" in names)
        assertTrue("/commit" in names)
        assertTrue("/git-release" in names)
        val skill = suggestions.filterIsInstance<SlashSuggestion.Backend>().first { it.name == "/git-release" }
        assertTrue(skill.isSkill)
    }

    @Test
    fun `retained chat checks the latest auto accept preference and drops dead requests on restart`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val cancelled = mutableListOf<String>()
            var enabled = true
            val viewModel = ChatViewModel(backend, shouldAutoAccept = { enabled }, onQuestionResolved = { cancelled.add(it) })
            viewModel.openSession("s1")
            advanceUntilIdle()
            enabled = false
            backend.events.emit(OpenCodeEvent.PermissionAsked(PermissionRequest("p", "s1", "bash")))
            backend.events.emit(OpenCodeEvent.QuestionAsked(QuestionRequest("q", "s1", listOf(QuestionPrompt("Continue?")))))
            advanceUntilIdle()
            assertTrue(backend.permissionResponses.isEmpty())
            assertEquals("p", viewModel.uiState.value.permissions.single().id)
            assertEquals("q", viewModel.uiState.value.pendingQuestions.single().request.id)
            backend.events.emit(OpenCodeEvent.SessionError("s1", "Interrupted", "RuntimeRestarted"))
            advanceUntilIdle()
            assertEquals(listOf("q"), cancelled)
            assertTrue(viewModel.uiState.value.permissions.isEmpty())
            assertTrue(viewModel.uiState.value.pendingQuestions.isEmpty())
        }

    @Test
    fun `auto accept approves permissions without showing card`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend, shouldAutoAccept = { true })
            advanceUntilIdle()
            viewModel.sendMessage("Check git")
            advanceUntilIdle()

            backend.events.emit(
                OpenCodeEvent.PermissionAsked(
                    PermissionRequest(
                        id = "perm1",
                        sessionId = "s1",
                        permission = "bash",
                        patterns = listOf("git status"),
                    ),
                ),
            )
            advanceUntilIdle()

            assertTrue(viewModel.uiState.value.permissions.isEmpty())
            assertEquals(PermissionResponse.ONCE, backend.permissionResponses.single().third)
        }

    @Test
    fun `auto accept approves subagent permissions from a different session`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend, shouldAutoAccept = { true })
            advanceUntilIdle()
            viewModel.sendMessage("Delegate work")
            advanceUntilIdle()

            backend.events.emit(
                OpenCodeEvent.PermissionAsked(
                    PermissionRequest(
                        id = "perm-sub",
                        sessionId = "subagent-session-42",
                        permission = "bash",
                        patterns = listOf("ls"),
                    ),
                ),
            )
            advanceUntilIdle()

            assertTrue(viewModel.uiState.value.permissions.isEmpty())
            val record = backend.permissionResponses.single()
            assertEquals("subagent-session-42", record.sessionId)
            assertEquals("perm-sub", record.permissionId)
            assertEquals(PermissionResponse.ONCE, record.third)
        }

    @Test
    fun `text resuming in the same part after a tool shows as writing`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Hello")
            advanceUntilIdle()

            fun activity() = viewModel.uiState.value.let { runActivity(it.messages, it.latestPartId) }
            backend.events.emit(OpenCodeEvent.MessagePartDelta("s1", "m-assistant", "m-text", "text", "Looking"))
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "t1",
                        sessionId = "s1",
                        messageId = "m-assistant",
                        type = "tool",
                        tool = "bash",
                        callID = "t1",
                        state = mapOf("status" to JsonPrimitive("running")),
                    ),
                ),
            )
            advanceUntilIdle()
            assertEquals(RunActivity.UsingTool("bash"), activity())

            backend.events.emit(OpenCodeEvent.MessagePartDelta("s1", "m-assistant", "m-text", "text", " done"))
            advanceUntilIdle()
            assertEquals(RunActivity.Writing, activity())

            viewModel.openSession("s2")
            advanceUntilIdle()
            assertNull(viewModel.uiState.value.latestPartId)
        }

    @Test
    fun `a tool call after a retry clears the retry notice`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Hello")
            advanceUntilIdle()

            backend.events.emit(OpenCodeEvent.SessionStatusChanged("s1", "retry", RunRetry(attempt = 2, message = null)))
            advanceUntilIdle()
            assertEquals(2, viewModel.uiState.value.retry?.attempt)

            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(id = "t1", sessionId = "s1", messageId = "m-assistant", type = "tool", tool = "bash", callID = "t1"),
                ),
            )
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.retry)
        }

    @Test
    fun `streamed text is finalized when session becomes idle`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Hello")
            advanceUntilIdle()

            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "p1",
                        sessionId = "s1",
                        messageId = "m-assistant",
                        type = "text",
                        text = "Hi from OpenCode",
                    ),
                ),
            )
            advanceUntilIdle()

            val streaming = viewModel.uiState.value.messages.last()
            assertFalse(streaming.isUser)
            assertTrue(streaming.isStreaming)
            assertEquals("Hi from OpenCode", streaming.text)

            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertFalse(viewModel.uiState.value.messages.last().isStreaming)
            assertFalse(viewModel.uiState.value.isRunning)
        }

    @Test
    fun `the answer of a finished turn is handed over once to be read aloud`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val answers = mutableListOf<Pair<String, String>>()
            val viewModel = ChatViewModel(backend, onTurnAnswered = { sessionId, answer -> answers += sessionId to answer })
            advanceUntilIdle()
            viewModel.sendMessage("Hello")
            advanceUntilIdle()
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(id = "p1", sessionId = "s1", messageId = "m-assistant", type = "text", text = "Hi from OpenCode"),
                ),
            )
            advanceUntilIdle()

            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            // OpenCode reports one finished turn as two idles; the second must not read it again.
            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertEquals(listOf("s1" to "Hi from OpenCode"), answers)
        }

    @Test
    fun `a turn that starts while the last one reloads is not read before it finishes`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val answers = mutableListOf<String>()
            val viewModel = ChatViewModel(backend, onTurnAnswered = { _, answer -> answers += answer })
            advanceUntilIdle()
            viewModel.sendMessage("Hello")
            advanceUntilIdle()
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(id = "p1", sessionId = "s1", messageId = "m-first", type = "text", text = "First answer"),
                ),
            )
            advanceUntilIdle()
            val reload = CompletableDeferred<Unit>()
            backend.beforeHistory = { reload.await() }

            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            viewModel.sendMessage("Next")
            advanceUntilIdle()
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(id = "p2", sessionId = "s1", messageId = "m-second", type = "text", text = "Half of it"),
                ),
            )
            advanceUntilIdle()
            reload.complete(Unit)
            advanceUntilIdle()
            assertTrue("a reply still being written is not read", answers.isEmpty())

            backend.beforeHistory = {}
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(id = "p2", sessionId = "s1", messageId = "m-second", type = "text", text = "Half of it, and the rest"),
                ),
            )
            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertEquals(listOf("Half of it, and the rest"), answers)
        }

    @Test
    fun `an idle for a chat that was not running hands over no answer`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.historyMessages =
                listOf(
                    OpenCodeMessage(
                        info = OpenCodeMessageInfo(id = "m-user", sessionId = "s1", role = "user", time = OpenCodeTime(1, 1, 1)),
                        parts = listOf(OpenCodePart(id = "p-u", sessionId = "s1", messageId = "m-user", type = "text", text = "Hello")),
                    ),
                    OpenCodeMessage(
                        info = OpenCodeMessageInfo(id = "m-old", sessionId = "s1", role = "assistant", time = OpenCodeTime(2, 2, 2)),
                        parts =
                            listOf(
                                OpenCodePart(id = "p-a", sessionId = "s1", messageId = "m-old", type = "text", text = "Earlier answer"),
                            ),
                    ),
                )
            val answers = mutableListOf<String>()
            val viewModel = ChatViewModel(backend, onTurnAnswered = { _, answer -> answers += answer })
            advanceUntilIdle()
            viewModel.openSession("s1", "Chat")
            advanceUntilIdle()

            // A reconnect can report an idle chat idle again; its old answer is not news.
            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertEquals("Earlier answer", viewModel.uiState.value.messages.last().text)
            assertTrue(answers.isEmpty())
        }

    @Test
    fun `the answer is the last reply with text after the latest prompt`() {
        fun text(
            id: String,
            user: Boolean,
            body: String,
        ) = ChatMessage(id = id, isUser = user, parts = if (body.isEmpty()) emptyList() else listOf(ChatPart.Text("$id-text", body)))

        val answer =
            lastAnswer(
                listOf(
                    text("u1", true, "first"),
                    text("a1", false, "old answer"),
                    text("u2", true, "second"),
                    text("a2", false, "Let me look."),
                    text("a3", false, "Here is the fix."),
                    text("a4", false, ""),
                ),
            )
        assertEquals("a3", answer?.id)
        assertNull(lastAnswer(listOf(text("a1", false, "old"), text("u2", true, "new"))))
    }

    @Test
    fun `a subagent card that updates after the turn ended keeps the reply and the idle state`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Hello")
            advanceUntilIdle()

            // A real Antigravity card, still running when its parent's turn ends.
            val parser = AntigravityStreamJsonParser("s1", Json { ignoreUnknownKeys = true })
            val card =
                javaClass.classLoader!!
                    .getResourceAsStream("antigravity/subagent-stream.jsonl")!!
                    .bufferedReader()
                    .readLines()
                    .filter(String::isNotBlank)
                    .dropLast(1)
                    .map(parser::parse)
                    .last { it.subagentParts.isNotEmpty() }
                    .subagentParts
                    .single()
            val messageId = card.messageId!!
            val reply = OpenCodePart(id = "$messageId-text", sessionId = "s1", messageId = messageId, type = "text", text = "Done")
            backend.events.emit(OpenCodeEvent.MessagePartUpdated(reply))
            backend.events.emit(OpenCodeEvent.MessagePartUpdated(card))
            advanceUntilIdle()
            backend.historyMessages =
                listOf(
                    OpenCodeMessage(
                        info = OpenCodeMessageInfo(id = messageId, sessionId = "s1", role = "assistant", time = OpenCodeTime(1, 1, 1)),
                        parts = listOf(reply, card),
                    ),
                )
            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            backend.events.emit(OpenCodeEvent.MessagePartUpdated(AntigravitySubagentTranscript.settled(card, "completed")))
            advanceUntilIdle()

            val state = viewModel.uiState.value
            assertFalse("a late card update must not restart the turn", state.isRunning)
            val message = state.messages.single { it.id == messageId }
            assertFalse(message.isStreaming)
            assertEquals("Done", message.text)
            val subagent = message.parts.filterIsInstance<ChatPart.Tool>().single().subagent as SubagentMeta.ClaudeRun
            assertEquals(SubagentState.FINISHED, subagent.state)
        }

    @Test
    fun `polling refreshes changed messages while events are unavailable`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Hello")
            advanceUntilIdle()

            backend.historyMessages =
                listOf(
                    OpenCodeMessage(
                        info =
                            OpenCodeMessageInfo(
                                id = "m-assistant",
                                sessionId = "s1",
                                role = "assistant",
                                time = OpenCodeTime(created = 2),
                            ),
                        parts =
                            listOf(
                                OpenCodePart(
                                    id = "p1",
                                    sessionId = "s1",
                                    messageId = "m-assistant",
                                    type = "tool",
                                    tool = "bash",
                                    state = mapOf("status" to JsonPrimitive("running")),
                                ),
                            ),
                    ),
                )
            viewModel.sendMessage("Next")
            advanceUntilIdle()

            assertTrue(viewModel.uiState.value.messages.any { it.parts.any { part -> part is ChatPart.Tool } })
        }

    /**
     * OpenCode persists a provider stream that dropped mid-answer as `info.error` on the assistant
     * message, often without `time.completed`. The fallback poll is the only thing that sees that
     * turn, so unless it treats the error as the end of the run, the transcript shows the red
     * "session failed" card while the composer stays on the stop button for the full two-minute
     * poll timeout.
     */
    @Test
    fun `a provider error persisted on the reply ends the turn before the poll timeout`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Hello")
            runCurrent()

            backend.historyMessages =
                listOf(
                    OpenCodeMessage(
                        info =
                            OpenCodeMessageInfo(
                                id = "m-assistant",
                                sessionId = "s1",
                                role = "assistant",
                                time = OpenCodeTime(created = 2L),
                                error =
                                    OpenCodeMessageError(
                                        name = "UnknownError",
                                        data =
                                            mapOf(
                                                "message" to
                                                    JsonPrimitive(
                                                        "Connection lost while reading the response: " +
                                                            "ECONNRESET: The socket connection was closed unexpectedly.",
                                                    ),
                                            ),
                                    ),
                            ),
                        parts =
                            listOf(
                                OpenCodePart(
                                    id = "p1",
                                    sessionId = "s1",
                                    messageId = "m-assistant",
                                    type = "text",
                                    text = "half an answer",
                                ),
                            ),
                    ),
                )

            // A single fallback poll is enough; the two-minute timeout must not be what frees it.
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS + 1L)
            runCurrent()

            assertFalse(viewModel.uiState.value.isRunning)
            assertFalse(viewModel.uiState.value.isThinking)
            assertTrue(
                viewModel.uiState.value.messages.any { message ->
                    message.parts.any { part -> part is ChatPart.Error }
                },
            )
        }

    /**
     * A runtime can stamp `time.completed` on a reply whose tool call is still in flight. The
     * fallback poll used to take the timestamp alone as the end of the run and free the composer
     * while the tool kept working.
     */
    @Test
    fun `a fallback poll keeps a completed reply whose tool is still running`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Hello")
            runCurrent()

            backend.historyMessages =
                listOf(
                    OpenCodeMessage(
                        info =
                            OpenCodeMessageInfo(
                                id = "m-assistant",
                                sessionId = "s1",
                                role = "assistant",
                                time = OpenCodeTime(created = 2L, completed = 3L),
                            ),
                        parts =
                            listOf(
                                OpenCodePart(
                                    id = "p1",
                                    sessionId = "s1",
                                    messageId = "m-assistant",
                                    type = "tool",
                                    tool = " ",
                                    state = mapOf("status" to JsonPrimitive("running")),
                                ),
                            ),
                    ),
                )

            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS + 1L)
            runCurrent()

            assertTrue(viewModel.uiState.value.isRunning)
        }

    /**
     * The reply a runtime persists before its first tool call is an assistant message too. The
     * bounded post-send poll used to take its mere existence as proof the turn was over, so a
     * turn two minutes into a long tool call was dropped on screen: the composer came back, the
     * transcript stopped following the run and the tool card spun on while the agent worked.
     */
    @Test
    fun `a fallback poll that times out keeps a turn whose tool is still running`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Hello")
            runCurrent()

            backend.historyMessages =
                listOf(
                    OpenCodeMessage(
                        info =
                            OpenCodeMessageInfo(
                                id = "m-assistant",
                                sessionId = "s1",
                                role = "assistant",
                                // No completion stamp: the runtime only writes one when the turn ends.
                                time = OpenCodeTime(created = 2),
                            ),
                        parts =
                            listOf(
                                OpenCodePart(
                                    id = "p1",
                                    sessionId = "s1",
                                    messageId = "m-assistant",
                                    type = "text",
                                    text = "Running your command, will reply when it finishes.",
                                ),
                                OpenCodePart(
                                    id = "p2",
                                    sessionId = "s1",
                                    messageId = "m-assistant",
                                    type = "tool",
                                    tool = "bash",
                                    state = mapOf("status" to JsonPrimitive("running")),
                                ),
                            ),
                    ),
                )

            advanceTimeBy(RESPONSE_POLL_TIMEOUT_MS + 1L)
            runCurrent()

            assertTrue(
                "a turn still running a tool call must not be settled by the poll timeout",
                viewModel.uiState.value.isRunning,
            )
        }

    /**
     * The local ACP runtime shows the reply it is still writing while the turn runs. A long text or
     * reasoning reply has no tool in flight and no completion stamp, which on its own reads like a
     * finished Claude Code or Codex reply, so the timed-out poll would settle it and drain the queue
     * into a live turn. The runtime marks such a reply in flight, and the poll must leave it alone.
     */
    @Test
    fun `a fallback poll that times out keeps a reply the runtime marks in flight`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Hello")
            runCurrent()

            backend.historyMessages =
                listOf(
                    OpenCodeMessage(
                        info =
                            OpenCodeMessageInfo(
                                id = "m-assistant",
                                sessionId = "s1",
                                role = "assistant",
                                time = OpenCodeTime(created = 2),
                                inFlight = true,
                            ),
                        parts =
                            listOf(
                                OpenCodePart(
                                    id = "p1",
                                    sessionId = "s1",
                                    messageId = "m-assistant",
                                    type = "text",
                                    text = "Thinking this through step by step",
                                ),
                            ),
                    ),
                )

            advanceTimeBy(RESPONSE_POLL_TIMEOUT_MS + 1L)
            runCurrent()

            assertTrue("a reply still being written must not be settled by the poll timeout", viewModel.uiState.value.isRunning)
        }

    /**
     * The other half of the same rule: a runtime that finished the turn but dropped `session.idle`
     * still has to free the composer, or its chat stays on the stop button with no way out.
     *
     * Deliberately shaped like a Claude Code or Codex transcript: the reply carries no completion
     * stamp at all, because those runtimes only ever write one once the turn has truly ended. If
     * the fallback asked for a stamp instead of for absence of in-flight work, it would never fire
     * for half the runtimes this fallback exists for.
     *
     * The transcript is swapped in after the last in-loop poll rather than before it: an earlier
     * answer would end the turn through the polling loop's own `turnFinished` check, and the
     * fallback under test would never run.
     */
    @Test
    fun `a fallback poll that times out settles a turn the runtime already finished`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Hello")
            runCurrent()

            advanceTimeBy(RESPONSE_POLL_TIMEOUT_MS - 1_000L)
            runCurrent()

            backend.historyMessages =
                listOf(
                    OpenCodeMessage(
                        info =
                            OpenCodeMessageInfo(
                                id = "m-assistant",
                                sessionId = "s1",
                                role = "assistant",
                                time = OpenCodeTime(created = 2),
                            ),
                        parts =
                            listOf(
                                OpenCodePart(
                                    id = "p1",
                                    sessionId = "s1",
                                    messageId = "m-assistant",
                                    type = "tool",
                                    tool = "bash",
                                    state = mapOf("status" to JsonPrimitive("completed")),
                                ),
                                OpenCodePart(
                                    id = "p2",
                                    sessionId = "s1",
                                    messageId = "m-assistant",
                                    type = "text",
                                    text = "DONE",
                                ),
                            ),
                    ),
                )

            advanceTimeBy(2_000L)
            runCurrent()

            assertFalse("a turn with nothing in flight must not pin the composer", viewModel.uiState.value.isRunning)
            assertFalse(viewModel.uiState.value.isThinking)
        }

    @Test
    fun `multiple streamed text parts are combined into one assistant message`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Hello")
            advanceUntilIdle()

            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "part-1",
                        sessionId = "s1",
                        messageId = "m-assistant",
                        type = "text",
                        text = "First paragraph.",
                    ),
                ),
            )
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "part-2",
                        sessionId = "s1",
                        messageId = "m-assistant",
                        type = "text",
                        text = "\nSecond paragraph.",
                    ),
                ),
            )
            advanceUntilIdle()

            val assistantMessages = viewModel.uiState.value.messages.filterNot { it.isUser }
            assertEquals(1, assistantMessages.size)
            assertEquals("First paragraph.\nSecond paragraph.", assistantMessages.single().text)
        }

    @Test
    fun `runtime restart reloads the interrupted tool and stops streaming`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Run a command")
            runCurrent()
            val tool =
                OpenCodePart(
                    id = "tool-1",
                    sessionId = "s1",
                    messageId = "m-assistant",
                    type = "tool",
                    tool = "bash",
                    state = mapOf("status" to JsonPrimitive("running")),
                )
            backend.events.emit(OpenCodeEvent.MessagePartUpdated(tool))
            runCurrent()
            val running = viewModel.uiState.value.messages.single { it.id == tool.messageId }
            assertTrue(running.isStreaming)
            assertEquals(ToolStatus.RUNNING, (running.parts.single() as ChatPart.Tool).status)

            backend.scanTranscript =
                listOf(
                    OpenCodeMessage(
                        info = OpenCodeMessageInfo("m-assistant", "s1", "assistant"),
                        parts = listOf(tool.copy(state = mapOf("status" to JsonPrimitive("error")))),
                    ),
                )
            backend.events.emit(OpenCodeEvent.SessionError("s1", "Interrupted", name = "RuntimeRestarted"))
            runCurrent()
            val state = viewModel.uiState.value
            val settled = state.messages.single { it.id == tool.messageId }
            assertFalse(state.isRunning)
            assertFalse(settled.isStreaming)
            assertEquals(ToolStatus.ERROR, (settled.parts.single() as ChatPart.Tool).status)
            assertEquals("Interrupted", state.error)
        }

    @Test
    fun `runtime restart clears top-level banner when reloaded turn already has runtime-stopped card`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities())
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("check status")
            advanceUntilIdle()

            backend.scanTranscript =
                listOf(
                    OpenCodeMessage(
                        info =
                            OpenCodeMessageInfo(
                                id = "m-assistant",
                                sessionId = "s1",
                                role = "assistant",
                                error =
                                    OpenCodeMessageError(
                                        name = "Interrupted",
                                        data =
                                            mapOf(
                                                "message" to
                                                    JsonPrimitive(
                                                        "The local runtime stopped while this reply was running.",
                                                    ),
                                            ),
                                    ),
                            ),
                        parts =
                            listOf(
                                OpenCodePart(id = "p1", messageId = "m-assistant", sessionId = "s1", type = "text", text = "Partial"),
                            ),
                    ),
                )
            backend.events.emit(
                OpenCodeEvent.SessionError(
                    sessionId = "s1",
                    message = "The local OpenCode server restarted while this run was in progress",
                    name = "RuntimeRestarted",
                ),
            )
            advanceUntilIdle()

            val state = viewModel.uiState.value
            assertFalse(state.isRunning)
            assertNull(state.error)
            val errorPart = state.messages.last().parts.filterIsInstance<ChatPart.Error>().single()
            assertEquals(
                ChatErrorKind.RUNTIME_STOPPED,
                classifyChatError(errorPart.message),
            )
        }

    @Test
    fun `runtime restart leaves queued prompts unsent`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("first")
            advanceUntilIdle()
            viewModel.sendMessage(queuedPromptText)
            advanceUntilIdle()
            backend.events.emit(OpenCodeEvent.SessionError("s1", "Interrupted", name = "RuntimeRestarted"))
            advanceUntilIdle()
            assertFalse(viewModel.uiState.value.isRunning)
            assertEquals(listOf(queuedPromptText), viewModel.uiState.value.queuedMessages.map { it.text })
            assertEquals(1, backend.sentPrompts.size)
        }

    @Test
    fun `tool part transitions from pending to running to completed`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Run a command")
            advanceUntilIdle()

            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "tool-1",
                        sessionId = "s1",
                        messageId = "m-assistant",
                        type = "tool",
                        tool = "bash",
                        state =
                            mapOf(
                                "status" to JsonPrimitive("pending"),
                                "input" to buildJsonObject { put("command", JsonPrimitive("ls -la")) },
                            ),
                    ),
                ),
            )
            advanceUntilIdle()
            var toolPart = viewModel.uiState.value.messages.last().parts.single() as ChatPart.Tool
            assertEquals(ToolStatus.PENDING, toolPart.status)
            assertEquals("ls -la", toolPart.input)

            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "tool-1",
                        sessionId = "s1",
                        messageId = "m-assistant",
                        type = "tool",
                        tool = "bash",
                        state =
                            mapOf(
                                "status" to JsonPrimitive("running"),
                                "input" to buildJsonObject { put("command", JsonPrimitive("ls -la")) },
                            ),
                    ),
                ),
            )
            advanceUntilIdle()
            toolPart = viewModel.uiState.value.messages.last().parts.single() as ChatPart.Tool
            assertEquals(ToolStatus.RUNNING, toolPart.status)

            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "tool-1",
                        sessionId = "s1",
                        messageId = "m-assistant",
                        type = "tool",
                        tool = "bash",
                        state =
                            mapOf(
                                "status" to JsonPrimitive("completed"),
                                "input" to buildJsonObject { put("command", JsonPrimitive("ls -la")) },
                                "output" to JsonPrimitive("file1\nfile2"),
                            ),
                    ),
                ),
            )
            advanceUntilIdle()
            toolPart = viewModel.uiState.value.messages.last().parts.single() as ChatPart.Tool
            assertEquals(ToolStatus.COMPLETED, toolPart.status)
            assertEquals("file1\nfile2", toolPart.output)
        }

    @Test
    fun `reasoning delta appends to existing reasoning part`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Think about it")
            advanceUntilIdle()

            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "reason-1",
                        sessionId = "s1",
                        messageId = "m-assistant",
                        type = "reasoning",
                        text = "Thinking",
                    ),
                ),
            )
            backend.events.emit(
                OpenCodeEvent.MessagePartDelta(
                    sessionId = "s1",
                    messageId = "m-assistant",
                    partId = "reason-1",
                    field = "text",
                    delta = " more.",
                ),
            )
            advanceUntilIdle()

            val reasoning = viewModel.uiState.value.messages.last().parts.single() as ChatPart.Reasoning
            assertEquals("Thinking more.", reasoning.text)
        }

    @Test
    fun `reasoning text falls back to state reasoningDetails`() {
        val part =
            OpenCodePart(
                id = "reason-1",
                sessionId = "s1",
                messageId = "m-assistant",
                type = "reasoning",
                text = "",
                state =
                    mapOf(
                        "reasoningDetails" to
                            buildJsonArray {
                                add(buildJsonObject { put("text", JsonPrimitive("Deep ")) })
                                add(buildJsonObject { put("text", JsonPrimitive("thought")) })
                            },
                    ),
            )

        val reasoning = (part.toChatPart("m1") ?: error("null assertion message")) as ChatPart.Reasoning
        assertEquals("Deep thought", reasoning.text)
    }

    @Test
    fun `reasoning text prefers top-level text over state`() {
        val part =
            OpenCodePart(
                id = "reason-1",
                sessionId = "s1",
                messageId = "m-assistant",
                type = "reasoning",
                text = "Top level",
                state = mapOf("text" to JsonPrimitive("State fallback")),
            )

        val reasoning = (part.toChatPart("m1") ?: error("null assertion message")) as ChatPart.Reasoning
        assertEquals("Top level", reasoning.text)
    }

    @Test
    fun `reasoning delta with reasoning field accumulates into a reasoning part`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Think about it")
            advanceUntilIdle()

            backend.events.emit(
                OpenCodeEvent.MessagePartDelta(
                    sessionId = "s1",
                    messageId = "m-assistant",
                    partId = "reason-1",
                    field = "reasoning",
                    delta = "Thinking",
                ),
            )
            backend.events.emit(
                OpenCodeEvent.MessagePartDelta(
                    sessionId = "s1",
                    messageId = "m-assistant",
                    partId = "reason-1",
                    field = "reasoning",
                    delta = " more.",
                ),
            )
            advanceUntilIdle()

            val reasoning = viewModel.uiState.value.messages.last().parts.single() as ChatPart.Reasoning
            assertEquals("Thinking more.", reasoning.text)
        }

    @Test
    fun `late empty reasoning snapshot preserves streamed deltas`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Think about it")
            advanceUntilIdle()

            // A delta can outrun the part event that introduces it; the late snapshot
            // carries the empty initial text and must not wipe the accumulated delta.
            backend.events.emit(
                OpenCodeEvent.MessagePartDelta(
                    sessionId = "s1",
                    messageId = "m-assistant",
                    partId = "reason-1",
                    field = "text",
                    delta = "Early thought",
                ),
            )
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "reason-1",
                        sessionId = "s1",
                        messageId = "m-assistant",
                        type = "reasoning",
                        text = "",
                    ),
                ),
            )
            advanceUntilIdle()

            val reasoning = viewModel.uiState.value.messages.last().parts.single() as ChatPart.Reasoning
            assertEquals("Early thought", reasoning.text)
        }

    @Test
    fun `mixed order parts are preserved in arrival order`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Do work")
            advanceUntilIdle()

            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "reason-1",
                        sessionId = "s1",
                        messageId = "m-assistant",
                        type = "reasoning",
                        text = "Planning",
                    ),
                ),
            )
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "tool-1",
                        sessionId = "s1",
                        messageId = "m-assistant",
                        type = "tool",
                        tool = "bash",
                        state = mapOf("status" to JsonPrimitive("running")),
                    ),
                ),
            )
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "text-1",
                        sessionId = "s1",
                        messageId = "m-assistant",
                        type = "text",
                        text = "Done.",
                    ),
                ),
            )
            advanceUntilIdle()

            val parts = viewModel.uiState.value.messages.last().parts
            assertEquals(3, parts.size)
            assertTrue(parts[0] is ChatPart.Reasoning)
            assertTrue(parts[1] is ChatPart.Tool)
            assertTrue(parts[2] is ChatPart.Text)
        }

    @Test
    fun `reopening a chat restores only its still pending approvals`() =
        runTest(dispatcher) {
            val request = PermissionRequest("p1", "s1", "bash")
            val pending = mutableListOf(request)
            val viewModel = ChatViewModel(FakeBackend(), pendingPermissions = { id -> pending.filter { it.sessionId == id } })
            advanceUntilIdle()
            viewModel.openSession("s1")
            advanceUntilIdle()
            assertEquals(listOf(request), viewModel.uiState.value.permissions)
            viewModel.openSession("s2")
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.permissions.isEmpty())
            pending.clear()
            viewModel.openSession("s1")
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.permissions.isEmpty())
        }

    @Test
    fun `permission event becomes approval card and successful response removes it`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Check git")
            advanceUntilIdle()

            backend.events.emit(
                OpenCodeEvent.PermissionAsked(
                    PermissionRequest(
                        id = "perm1",
                        sessionId = "s1",
                        permission = "bash",
                        patterns = listOf("git status"),
                    ),
                ),
            )
            advanceUntilIdle()
            assertEquals("perm1", viewModel.uiState.value.permissions.single().id)

            viewModel.respondToPermission("perm1", PermissionResponse.ONCE, remember = false)
            advanceUntilIdle()

            assertTrue(viewModel.uiState.value.permissions.isEmpty())
            assertEquals(PermissionResponse.ONCE, backend.permissionResponses.single().third)
        }

    @Test
    fun `permission answered from the notification removes the chat card`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val resolved = MutableSharedFlow<String>(extraBufferCapacity = 8)
            val viewModel = ChatViewModel(backend, resolvedPermissionFlow = resolved)
            advanceUntilIdle()
            viewModel.sendMessage("Check git")
            advanceUntilIdle()

            backend.events.emit(
                OpenCodeEvent.PermissionAsked(
                    PermissionRequest(
                        id = "perm1",
                        sessionId = "s1",
                        permission = "bash",
                        patterns = listOf("git status"),
                    ),
                ),
            )
            advanceUntilIdle()
            assertEquals("perm1", viewModel.uiState.value.permissions.single().id)

            // OpenCode emits no "permission.replied" event, so the notification receiver
            // announces the resolution through this flow instead.
            resolved.emit("perm1")
            advanceUntilIdle()

            assertTrue(viewModel.uiState.value.permissions.isEmpty())
            assertTrue(backend.permissionResponses.isEmpty())
        }

    @Test
    fun `abort reports the session as aborted so its trailing idle does not notify`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val aborted = mutableListOf<String>()
            val viewModel = ChatViewModel(backend, onSessionAborted = { aborted += it })
            advanceUntilIdle()
            viewModel.sendMessage("Do things")
            advanceUntilIdle()

            viewModel.abort()
            advanceUntilIdle()

            assertEquals(listOf("s1"), aborted)
        }

    @Test
    fun `history load maps tool parts alongside text parts`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.historyMessages =
                listOf(
                    OpenCodeMessage(
                        info =
                            OpenCodeMessageInfo(
                                id = "hist-1",
                                sessionId = "s1",
                                role = "assistant",
                                time = OpenCodeTime(created = 1),
                            ),
                        parts =
                            listOf(
                                OpenCodePart(
                                    id = "p-tool",
                                    sessionId = "s1",
                                    messageId = "hist-1",
                                    type = "tool",
                                    tool = "bash",
                                    state = mapOf("status" to JsonPrimitive("completed"), "output" to JsonPrimitive("ok")),
                                ),
                                OpenCodePart(
                                    id = "p-text",
                                    sessionId = "s1",
                                    messageId = "hist-1",
                                    type = "text",
                                    text = "Here is the result.",
                                ),
                            ),
                    ),
                )
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("s1")
            advanceUntilIdle()

            val message = viewModel.uiState.value.messages.single()
            assertEquals(2, message.parts.size)
            assertTrue(message.parts[0] is ChatPart.Tool)
            assertTrue(message.parts[1] is ChatPart.Text)
            assertEquals("Here is the result.", message.text)
        }

    @Test
    fun `opening a session restores the model used by its messages`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.historyMessages =
                listOf(
                    OpenCodeMessage(
                        info =
                            OpenCodeMessageInfo(
                                id = "hist-model",
                                sessionId = "s1",
                                role = "assistant",
                                model =
                                    com.yugahashimoto.andcode.core.api.OpenCodeModelReference(
                                        providerId = "provider-from-history",
                                        modelId = "model-from-history",
                                    ),
                                time = OpenCodeTime(created = 1),
                            ),
                        parts =
                            listOf(
                                OpenCodePart(
                                    id = "p1",
                                    sessionId = "s1",
                                    messageId = "hist-model",
                                    type = "text",
                                    text = "Done",
                                ),
                            ),
                    ),
                )
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("s1")
            advanceUntilIdle()

            assertEquals("provider-from-history", viewModel.uiState.value.selectedProviderId)
            assertEquals("model-from-history", viewModel.uiState.value.selectedModelId)
        }

    /** #661: a new chat starts on the user's own pick, not on the model of the chat just left. */
    @Test
    fun `a new chat goes back to the saved model after a restored chat`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.historyMessages =
                listOf(
                    OpenCodeMessage(
                        info =
                            OpenCodeMessageInfo(
                                id = "hist-model",
                                sessionId = "s1",
                                role = "assistant",
                                model =
                                    com.yugahashimoto.andcode.core.api.OpenCodeModelReference(
                                        providerId = "provider-from-history",
                                        modelId = "model-from-history",
                                    ),
                                time = OpenCodeTime(created = 1),
                            ),
                        parts = emptyList(),
                    ),
                )
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.selectConfiguration("saved-provider", "saved-model", null)

            viewModel.openSession("s1")
            advanceUntilIdle()
            assertEquals("model-from-history", viewModel.uiState.value.selectedModelId)

            viewModel.newSession()

            assertEquals("saved-provider", viewModel.uiState.value.selectedProviderId)
            assertEquals("saved-model", viewModel.uiState.value.selectedModelId)
        }

    /**
     * A chat can outlive a model: the runtime catalogue drops it, but the transcript still names
     * it. Restoring it verbatim made the next prompt fail with `ProviderModelNotFoundError`, so the
     * catalogue replaces it with the saved preference only when that preference is also listed.
     */
    @Test
    fun `opening a session replaces a model missing from the current catalogue`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.historyMessages = historyWithModel("provider-from-history", "model-from-history")
            val catalogue =
                RuntimeModelCatalogue(
                    runtimeId = backend.id,
                    providers =
                        ProviderCatalog(
                            all =
                                listOf(
                                    OpenCodeProvider(
                                        "provider-from-history",
                                        models = mapOf("current-model" to OpenCodeModel("current-model")),
                                    ),
                                ),
                            connected = listOf("provider-from-history"),
                        ),
                    isRefreshing = false,
                    preferredProviderId = "provider-from-history",
                    preferredModelId = "current-model",
                )
            val viewModel = ChatViewModel(backend, runtimeCatalogue = { catalogue })
            advanceUntilIdle()

            viewModel.openSession("s1")
            advanceUntilIdle()

            assertEquals("provider-from-history", viewModel.uiState.value.selectedProviderId)
            assertEquals("current-model", viewModel.uiState.value.selectedModelId)
        }

    @Test
    fun `opening a session clears a missing model when the saved preference is gone too`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.historyMessages = historyWithModel("provider-from-history", "model-from-history")
            val catalogue =
                RuntimeModelCatalogue(
                    runtimeId = backend.id,
                    providers =
                        ProviderCatalog(
                            all =
                                listOf(
                                    OpenCodeProvider(
                                        "provider-from-history",
                                        models = mapOf("current-model" to OpenCodeModel("current-model")),
                                    ),
                                ),
                            connected = listOf("provider-from-history"),
                        ),
                    isRefreshing = false,
                    preferredProviderId = "provider-from-history",
                    preferredModelId = "removed-preference",
                )
            val viewModel = ChatViewModel(backend, runtimeCatalogue = { catalogue })
            advanceUntilIdle()

            viewModel.openSession("s1")
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.selectedProviderId)
            assertNull(viewModel.uiState.value.selectedModelId)
        }

    @Test
    fun `opening a session keeps a model when the catalogue belongs to another runtime`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.historyMessages = historyWithModel("provider-from-history", "model-from-history")
            val catalogue =
                RuntimeModelCatalogue(
                    runtimeId = "some-other-runtime",
                    providers =
                        ProviderCatalog(
                            all =
                                listOf(
                                    OpenCodeProvider(
                                        "provider-from-history",
                                        models = mapOf("current-model" to OpenCodeModel("current-model")),
                                    ),
                                ),
                            connected = listOf("provider-from-history"),
                        ),
                    isRefreshing = false,
                )
            val viewModel = ChatViewModel(backend, runtimeCatalogue = { catalogue })
            advanceUntilIdle()

            viewModel.openSession("s1")
            advanceUntilIdle()

            assertEquals("provider-from-history", viewModel.uiState.value.selectedProviderId)
            assertEquals("model-from-history", viewModel.uiState.value.selectedModelId)
        }

    /**
     * A history load can beat the catalogue refresh. The restored model must stay until the
     * catalogue can prove it is gone, then the same validation runs again from the UI.
     */
    @Test
    fun `revalidating after a late catalogue replaces a restored model`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.historyMessages = historyWithModel("provider-from-history", "model-from-history")
            var catalogue: RuntimeModelCatalogue? = null
            val viewModel = ChatViewModel(backend, runtimeCatalogue = { catalogue })
            advanceUntilIdle()

            viewModel.openSession("s1")
            advanceUntilIdle()
            assertEquals("model-from-history", viewModel.uiState.value.selectedModelId)

            catalogue =
                RuntimeModelCatalogue(
                    runtimeId = backend.id,
                    providers =
                        ProviderCatalog(
                            all =
                                listOf(
                                    OpenCodeProvider(
                                        "provider-from-history",
                                        models = mapOf("current-model" to OpenCodeModel("current-model")),
                                    ),
                                ),
                            connected = listOf("provider-from-history"),
                        ),
                    isRefreshing = false,
                    preferredProviderId = "provider-from-history",
                    preferredModelId = "current-model",
                )
            viewModel.revalidateModelSelection()

            assertEquals("current-model", viewModel.uiState.value.selectedModelId)
        }

    /** A reasoning variant belongs to the model that offered it. */
    @Test
    fun `replacing a missing model drops its reasoning variant`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            var catalogue: RuntimeModelCatalogue? = null
            val viewModel = ChatViewModel(backend, runtimeCatalogue = { catalogue })
            advanceUntilIdle()
            viewModel.selectConfiguration("provider-from-history", "model-from-history", null)
            viewModel.selectVariant("high")

            catalogue =
                RuntimeModelCatalogue(
                    runtimeId = backend.id,
                    providers =
                        ProviderCatalog(
                            all =
                                listOf(
                                    OpenCodeProvider(
                                        "provider-from-history",
                                        models = mapOf("current-model" to OpenCodeModel("current-model")),
                                    ),
                                ),
                            connected = listOf("provider-from-history"),
                        ),
                    isRefreshing = false,
                    preferredProviderId = "provider-from-history",
                    preferredModelId = "current-model",
                )
            viewModel.revalidateModelSelection()

            assertEquals("current-model", viewModel.uiState.value.selectedModelId)
            assertNull(viewModel.uiState.value.selectedVariant)
        }

    private fun historyWithModel(
        providerId: String,
        modelId: String,
    ): List<OpenCodeMessage> =
        listOf(
            OpenCodeMessage(
                info =
                    OpenCodeMessageInfo(
                        id = "hist-model",
                        sessionId = "s1",
                        role = "assistant",
                        model =
                            com.yugahashimoto.andcode.core.api.OpenCodeModelReference(
                                providerId = providerId,
                                modelId = modelId,
                            ),
                        time = OpenCodeTime(created = 1),
                    ),
                parts =
                    listOf(
                        OpenCodePart(
                            id = "p1",
                            sessionId = "s1",
                            messageId = "hist-model",
                            type = "text",
                            text = "Done",
                        ),
                    ),
            ),
        )

    @Test
    fun `abort stops current session and clears running state`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Long task")
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.isRunning)

            viewModel.abort()
            advanceUntilIdle()

            assertEquals(listOf("s1"), backend.abortedSessions)
            assertFalse(viewModel.uiState.value.isRunning)
        }

    @Test
    fun `stopping Claude Code leaves no command on screen as running`() =
        runTest(dispatcher) {
            fun tool(
                id: String,
                status: String,
            ) = OpenCodePart(id = id, type = "tool", tool = "Bash", state = mapOf("status" to JsonPrimitive(status)))
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(), agent = LocalAgent.CLAUDE_CODE)
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            fun statuses() = viewModel.uiState.value.messages.flatMap { it.parts }.filterIsInstance<ChatPart.Tool>().map { it.status }
            viewModel.sendMessage("Long task")
            runCurrent()
            // The poll during the turn replaces the streamed bubble, so nothing on screen counts as streaming any more.
            backend.transcript =
                listOf(
                    OpenCodeMessage(
                        info = OpenCodeMessageInfo(id = "m1", sessionId = "s1", role = "assistant", time = OpenCodeTime(created = 1)),
                        parts = listOf(tool("t1", "completed"), tool("t2", "running")),
                    ),
                )
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS + 1)
            assertEquals(listOf(ToolStatus.COMPLETED, ToolStatus.RUNNING), statuses())

            viewModel.abort()
            runCurrent()

            assertEquals(listOf(ToolStatus.COMPLETED, ToolStatus.ERROR), statuses())
            assertFalse(viewModel.uiState.value.isRunning)
        }

    @Test
    fun `a subagent that ends with its agent takes its running tools along`() {
        val running = ChatPart.Tool(id = "c1", name = "Bash", status = ToolStatus.RUNNING)
        val done = running.copy(id = "c2", status = ToolStatus.COMPLETED)
        val run = SubagentMeta.ClaudeRun("t1", "Explore", null, null, state = SubagentState.STARTED, parts = listOf(done, running))

        val card = ChatPart.Tool(id = "t1", name = "Task", status = ToolStatus.RUNNING, subagent = run).stopped() as ChatPart.Tool

        val ended = card.subagent as SubagentMeta.ClaudeRun
        assertEquals(ToolStatus.ERROR, card.status)
        assertEquals(SubagentState.FAILED, ended.state)
        assertEquals(listOf(ToolStatus.COMPLETED, ToolStatus.ERROR), ended.parts.map { (it as ChatPart.Tool).status })
    }

    /**
     * Antigravity runs each turn as a one-shot process (see AntigravityRuntime.send); the default
     * "interrupt" send behavior would kill that process mid-turn, which surfaced to the user as
     * "agy exited with 137" instead of a clean cancellation. RuntimeCapabilities.forcesQueue makes
     * such a runtime behave like the "queue" setting regardless of what sendBehavior is set to, so a
     * message sent while one is running waits instead of interrupting it.
     */
    @Test
    fun `a runtime that forces queue never interrupts a running turn`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.isRunning)

            viewModel.sendMessage("second")
            advanceUntilIdle()

            // Still running, and the second message was queued rather than sent - it must not have
            // interrupted (killed) the first turn's process.
            assertTrue(viewModel.uiState.value.isRunning)
            assertEquals(listOf("first"), backend.sentPrompts.map { it.second.text })

            // The turn finishing drains the queue and sends the second message for real.
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertEquals(listOf("first", "second"), backend.sentPrompts.map { it.second.text })
        }

    /**
     * A queued prompt used to vanish from the screen entirely, which read as if the send had been
     * swallowed. It has to be visible while it waits, and the drain must not draw it a second time.
     * It waits in the list above the composer rather than in the transcript: drawn under a reply
     * that was still streaming, it read as if that reply had ended (#623).
     */
    @Test
    fun `a forced-queue prompt is shown while it waits and is not duplicated when it drains`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            viewModel.sendMessage("second")
            advanceUntilIdle()

            assertEquals(listOf("second"), viewModel.uiState.value.queuedMessages.map { it.text })
            assertEquals(listOf("first"), viewModel.uiState.value.messages.filter { it.isUser }.map { it.text })
            assertEquals(listOf("first"), backend.sentPrompts.map { it.second.text })

            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertEquals(listOf("first", "second"), backend.sentPrompts.map { it.second.text })
            assertEquals(listOf("first", "second"), viewModel.uiState.value.messages.filter { it.isUser }.map { it.text })
        }

    @Test
    fun `queuedMessages exposes waiting prompts in order and updates as each drains`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.queuedMessages.isEmpty())

            viewModel.sendMessage("second")
            viewModel.sendMessage("third")
            advanceUntilIdle()

            assertEquals(listOf("second", "third"), viewModel.uiState.value.queuedMessages.map { it.text })

            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertEquals(listOf("third"), viewModel.uiState.value.queuedMessages.map { it.text })
            assertEquals(listOf("first", "second"), backend.sentPrompts.map { it.second.text })

            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertTrue(viewModel.uiState.value.queuedMessages.isEmpty())
            assertEquals(listOf("first", "second", "third"), backend.sentPrompts.map { it.second.text })
        }

    @Test
    fun `cancelQueuedMessage drops the prompt and its optimistic bubble without affecting others`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            viewModel.sendMessage("second")
            viewModel.sendMessage("third")
            advanceUntilIdle()

            val secondId = viewModel.uiState.value.queuedMessages.first { it.text == "second" }.id
            viewModel.cancelQueuedMessage(secondId)
            advanceUntilIdle()

            assertEquals(listOf("third"), viewModel.uiState.value.queuedMessages.map { it.text })
            assertEquals(listOf("first"), viewModel.uiState.value.messages.filter { it.isUser }.map { it.text })

            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertEquals(listOf("first", "third"), backend.sentPrompts.map { it.second.text })
            assertTrue(viewModel.uiState.value.queuedMessages.isEmpty())
        }

    @Test
    fun `newSession hides previous session queuedMessages without dropping them`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            viewModel.sendMessage("second")
            advanceUntilIdle()
            assertEquals(listOf("second"), viewModel.uiState.value.queuedMessages.map { it.text })

            viewModel.newSession()
            advanceUntilIdle()

            assertTrue(viewModel.uiState.value.queuedMessages.isEmpty())
        }

    @Test
    fun `openSession scopes queuedMessages to the active session`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            viewModel.sendMessage("second")
            advanceUntilIdle()
            assertEquals(listOf("second"), viewModel.uiState.value.queuedMessages.map { it.text })

            viewModel.openSession("s2", "Another chat")
            advanceUntilIdle()

            assertTrue(viewModel.uiState.value.queuedMessages.isEmpty())
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s2"))
            advanceUntilIdle()
            assertEquals(listOf("first"), backend.sentPrompts.map { it.second.text })
        }

    @Test
    fun `readOnly subagent detour hides parent queuedMessages while away and restores them with cancel support on return`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true))
            val viewModel = ChatViewModel(backend, isSessionRunning = { it == "s1" })
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            backend.transcript =
                listOf(
                    OpenCodeMessage(
                        info = OpenCodeMessageInfo(id = "u1", sessionId = "s1", role = "user"),
                        parts = listOf(OpenCodePart(id = "p1", sessionId = "s1", messageId = "u1", type = "text", text = "first")),
                    ),
                )
            viewModel.sendMessage("second")
            advanceUntilIdle()

            viewModel.openSubagentSession("child-1", "Worker", readOnly = true)
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.queuedMessages.isEmpty())

            viewModel.openParentSession()
            advanceUntilIdle()

            assertEquals(listOf("second"), viewModel.uiState.value.queuedMessages.map { it.text })
            assertEquals(listOf("first"), viewModel.uiState.value.messages.filter { it.isUser }.map { it.text })

            val queuedId = viewModel.uiState.value.queuedMessages.single().id
            viewModel.cancelQueuedMessage(queuedId)
            advanceUntilIdle()

            assertTrue(viewModel.uiState.value.queuedMessages.isEmpty())
            assertEquals(listOf("first"), viewModel.uiState.value.messages.filter { it.isUser }.map { it.text })
        }

    @Test
    fun `readOnly subagent detour drains parent queue when parent went idle before return`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            viewModel.sendMessage("second")
            advanceUntilIdle()

            viewModel.openSubagentSession("child-1", "Worker", readOnly = true)
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.queuedMessages.isEmpty())

            viewModel.openParentSession()
            advanceUntilIdle()

            assertEquals(listOf("first", "second"), backend.sentPrompts.map { it.second.text })
            assertTrue(viewModel.uiState.value.queuedMessages.isEmpty())
            assertEquals(listOf("second"), viewModel.uiState.value.messages.filter { it.isUser }.map { it.text })
        }

    @Test
    fun `drainOfflineQueue preserves FIFO order when reconnecting while a turn is already running`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true), healthy = false)
            val viewModel = ChatViewModel(backend, backend.events, isSessionRunning = { it == "s1" })
            viewModel.openSession("s1")
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.isRunning)

            viewModel.sendMessage("second")
            viewModel.sendMessage("third")
            advanceUntilIdle()
            assertTrue(backend.sentPrompts.isEmpty())

            backend.events.tryEmit(OpenCodeEvent.ServerConnected)
            advanceUntilIdle()

            assertTrue(backend.sentPrompts.isEmpty())
            assertEquals(listOf("second", "third"), viewModel.uiState.value.queuedMessages.map { it.text })

            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            assertEquals(listOf("second"), backend.sentPrompts.map { it.second.text })
            assertEquals(listOf("third"), viewModel.uiState.value.queuedMessages.map { it.text })

            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            assertEquals(listOf("second", "third"), backend.sentPrompts.map { it.second.text })
            assertTrue(viewModel.uiState.value.queuedMessages.isEmpty())
        }

    /**
     * The send queue is shared by every chat open in one ViewModel, so a prompt held behind chat
     * A's running turn was drained by whichever chat went idle next - sending it into chat B.
     * Antigravity always queues, so it hit this whenever the user queued a prompt and switched
     * chats before the first turn finished.
     */
    @Test
    fun `a prompt queued in one chat is never sent into another chat`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            viewModel.sendMessage("second")
            advanceUntilIdle()
            assertEquals(listOf("first"), backend.sentPrompts.map { it.second.text })

            viewModel.openSession("s2", "Another chat")
            advanceUntilIdle()
            // s2's turn ending must not pick up the prompt that belongs to s1.
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s2"))
            advanceUntilIdle()

            assertEquals(listOf("s1" to "first"), backend.sentPrompts.map { it.first to it.second.text })
            assertTrue(viewModel.uiState.value.messages.none { it.isUser && it.text == "second" })
        }

    /**
     * The flip side of scoping the queue: a prompt held for a chat whose turn ended while another
     * chat was on screen must still be sent, and only once, when that chat is reopened.
     */
    @Test
    fun `a prompt held for a chat drains when that chat is reopened after finishing away`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.selectConfiguration("provider", "model", null)

            viewModel.selectVariant("high")
            viewModel.sendMessage("first")
            advanceUntilIdle()
            viewModel.sendMessage("second")
            advanceUntilIdle()

            viewModel.openSession("s2", "Another chat")
            advanceUntilIdle()
            viewModel.selectVariant("low")
            // s1's turn ends while s2 is on screen; its idle is ignored for the active chat.
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            assertEquals(listOf("first"), backend.sentPrompts.map { it.second.text })

            viewModel.openSession("s1", "First chat")
            advanceUntilIdle()
            assertEquals("high", backend.sentPrompts.last().second.variant)

            assertEquals(listOf("s1" to "first", "s1" to "second"), backend.sentPrompts.map { it.first to it.second.text })
            assertEquals(1, viewModel.uiState.value.messages.count { it.isUser && it.text == "second" })
        }

    /**
     * A prompt composed while the connection was down belongs to its chat too: reconnecting must
     * not drop it into whichever other chat happened to be open.
     */
    @Test
    fun `an offline prompt is not sent into another chat on reconnect`() =
        runTest(dispatcher) {
            val backend = FakeBackend(healthy = false)
            val viewModel = ChatViewModel(backend, eventFlow = backend.events)
            advanceUntilIdle()
            viewModel.selectConfiguration("provider", "model", null)

            viewModel.openSession("s1", "First chat")
            advanceUntilIdle()
            viewModel.selectVariant("high")
            viewModel.sendMessage("offline")
            advanceUntilIdle()

            viewModel.openSession("s2", "Another chat")
            advanceUntilIdle()
            viewModel.selectVariant("low")
            backend.events.tryEmit(OpenCodeEvent.ServerConnected)
            advanceUntilIdle()

            assertTrue(backend.sentPrompts.isEmpty())

            viewModel.openSession("s1", "First chat")
            advanceUntilIdle()
            assertEquals("high", backend.sentPrompts.last().second.variant)

            assertEquals(listOf("s1" to "offline"), backend.sentPrompts.map { it.first to it.second.text })
        }

    /**
     * A chat opened while its run is still in flight (started before this client opened it) looked
     * idle, so a send there went straight through as an interrupt. On Antigravity that kills the
     * one-shot process of the turn the user was watching, and both prompts are lost.
     */
    @Test
    fun `a send in a chat whose run is already in flight is queued, not interrupted`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true))
            val viewModel = ChatViewModel(backend, isSessionRunning = { it == "s1" })
            advanceUntilIdle()

            viewModel.openSession("s1")
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.isRunning)

            viewModel.sendMessage("follow-up")
            advanceUntilIdle()

            assertTrue(backend.sentPrompts.isEmpty())
            assertEquals(listOf("follow-up"), viewModel.uiState.value.queuedMessages.map { it.text })
        }

    /**
     * Navigating away is not as strong as a run ending: the drawer keeps the spinner because the
     * runtime still reports the session as active (and its own idle settles it later). Clearing it
     * on navigation made an Antigravity run look idle until the next streamed token.
     */
    @Test
    fun `navigating away from a running chat does not report it finished`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true))
            val runs = mutableListOf<Pair<String, Boolean>>()
            val viewModel =
                ChatViewModel(
                    backend,
                    onRunStateChanged = { id, running -> runs += id to running },
                )
            advanceUntilIdle()

            viewModel.sendMessage("long task")
            advanceUntilIdle()
            assertEquals(listOf("s1" to true), runs)

            viewModel.openSession("s2", "Another chat")
            advanceUntilIdle()

            assertEquals(listOf("s1" to true), runs)
        }

    /**
     * OpenCode drops a prompt that arrives while a turn is still in flight: it stores the message
     * and hands it to a session runner that is already running, which attaches to the run instead of
     * starting one for the new message. A wedged turn - a tool that never returns - therefore
     * swallowed the send, and the chat waited for a reply that was never coming. Interrupting has to
     * abort the wedged run first, which is what stopping by hand and re-sending used to do.
     */
    @Test
    fun `interrupting a running turn aborts it before the replacement prompt is sent`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(abortsBeforeInterrupt = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.isRunning)

            viewModel.sendMessage("second")
            advanceUntilIdle()

            assertEquals(listOf(firstPromptCall, abortCall, secondPromptCall), backend.calls)
            assertTrue(viewModel.uiState.value.isRunning)
        }

    @Test
    fun `Codex ordinary send survives stale polls and adopts the stored id once`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(), agent = LocalAgent.CODEX)
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            val old = recordedUserMessage("old", "earlier")
            val promptText = "next"
            val sent = recordedUserMessage("new", promptText)
            backend.transcript = listOf(old)
            viewModel.openSession("s1")
            advanceUntilIdle()
            viewModel.sendMessage(promptText)
            runCurrent()
            val localId = viewModel.uiState.value.messages.last().id
            backend.events.emit(OpenCodeEvent.MessageUpdated(sent.info))
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS * 2)
            runCurrent()
            val pending = viewModel.uiState.value.messages.single { it.text == promptText }
            assertTrue(pending.isUser)
            assertEquals(localId, pending.id)
            backend.transcript = listOf(old, sent)
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS * 2)
            runCurrent()
            assertEquals(sent.info.id, viewModel.uiState.value.messages.single { it.text == promptText && it.isUser }.id)
        }

    /**
     * OpenCode 2.x holds a prompt that arrives mid-turn in its inbox and writes it into the
     * transcript only once the turn in flight ends, which can be minutes later. Every reload before
     * that erased the bubble, so the send looked lost (#623). It has to stay until the transcript
     * carries it, and then be shown once, under the runtime's own id.
     */
    @Test
    fun `a prompt the runtime has not recorded yet stays on screen until the transcript carries it`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(abortsBeforeInterrupt = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            runCurrent()
            backend.transcript = listOf(recordedUserMessage("u1", "first"))
            viewModel.sendMessage("second")
            runCurrent()

            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS * 3)
            runCurrent()
            assertEquals(listOf("first", "second"), viewModel.uiState.value.messages.filter { it.isUser }.map { it.text })

            backend.transcript = listOf(recordedUserMessage("u1", "first"), recordedUserMessage("u2", "second"))
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS * 2)
            runCurrent()
            val users = viewModel.uiState.value.messages.filter { it.isUser }
            assertEquals(listOf("first", "second"), users.map { it.text })
            assertEquals(listOf("u1", "u2"), users.map { it.id })
        }

    /** A runtime that records the waiting prompt under other wording must not leave the bubble behind. */
    @Test
    fun `a waiting prompt recorded under other wording is not shown twice`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(abortsBeforeInterrupt = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            runCurrent()
            backend.transcript = listOf(recordedUserMessage("u1", "first"))
            viewModel.sendMessage("second")
            runCurrent()
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS * 2)
            runCurrent()

            backend.transcript = listOf(recordedUserMessage("u1", "first"), recordedUserMessage("u2", "second, expanded"))
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS * 3)
            runCurrent()

            assertEquals(listOf("first", "second, expanded"), viewModel.uiState.value.messages.filter { it.isUser }.map { it.text })
        }

    /** A mid-turn prompt that repeats an earlier one must not be erased because the earlier copy is recorded. */
    @Test
    fun `a waiting prompt that repeats an earlier prompt stays on screen`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(abortsBeforeInterrupt = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("continue")
            runCurrent()
            backend.transcript = listOf(recordedUserMessage("u1", "continue"))
            viewModel.sendMessage("continue")
            runCurrent()

            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS * 3)
            runCurrent()
            assertEquals(listOf("continue", "continue"), viewModel.uiState.value.messages.filter { it.isUser }.map { it.text })

            backend.transcript = listOf(recordedUserMessage("u1", "continue"), recordedUserMessage("u2", "continue"))
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS * 2)
            runCurrent()
            assertEquals(listOf("u1", "u2"), viewModel.uiState.value.messages.filter { it.isUser }.map { it.id })
        }

    /** An image sent mid-turn without text is held by the runtime the same way and must stay too. */
    @Test
    fun `a waiting image sent without text stays on screen`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(abortsBeforeInterrupt = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            runCurrent()
            backend.transcript = listOf(recordedUserMessage("u1", "first"))
            viewModel.addAttachment(PromptAttachment("photo.png", "image/png", "data:image/png;base64,AAAA"))
            viewModel.sendMessage("")
            runCurrent()

            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS * 3)
            runCurrent()
            val users = viewModel.uiState.value.messages.filter { it.isUser }
            assertEquals(2, users.size)
            assertEquals(listOf("photo.png"), users.last().attachments.map { it.filename })
        }

    /**
     * A chat reopened after the runtime recorded the waiting prompt under other wording must show
     * the runtime's copy alone, not the restored bubble beside it.
     */
    @Test
    fun `reopening a chat whose waiting prompt was recorded meanwhile does not show it twice`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(abortsBeforeInterrupt = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            runCurrent()
            backend.transcript = listOf(recordedUserMessage("u1", "first"))
            viewModel.sendMessage("second")
            runCurrent()
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS * 2)
            runCurrent()

            viewModel.openSession("s2")
            runCurrent()
            backend.transcript = listOf(recordedUserMessage("u1", "first"), recordedUserMessage("u2", "second, expanded"))
            viewModel.openSession("s1")
            runCurrent()

            assertEquals(listOf("first", "second, expanded"), viewModel.uiState.value.messages.filter { it.isUser }.map { it.text })
        }

    /**
     * Reopened while a prompt that repeats an earlier one is still waiting, the restored bubble
     * must not be taken for the earlier, recorded copy and dropped.
     */
    @Test
    fun `reopening a chat keeps a waiting prompt that repeats an earlier prompt`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(abortsBeforeInterrupt = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("continue")
            runCurrent()
            backend.transcript = listOf(recordedUserMessage("u1", "continue"))
            viewModel.sendMessage("continue")
            runCurrent()
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS * 2)
            runCurrent()

            viewModel.openSession("s2")
            runCurrent()
            viewModel.openSession("s1")
            runCurrent()

            val users = viewModel.uiState.value.messages.filter { it.isUser }
            assertEquals(listOf("continue", "continue"), users.map { it.text })
            assertEquals("u1", users.first().id)
        }

    /** The same for an image sent without text: it must not be folded into an earlier image-only message. */
    @Test
    fun `reopening a chat keeps a waiting image sent without text`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(abortsBeforeInterrupt = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            runCurrent()
            backend.transcript =
                listOf(
                    recordedUserMessage("u1", "first"),
                    OpenCodeMessage(
                        info = OpenCodeMessageInfo(id = "u2", sessionId = "s1", role = "user"),
                        parts =
                            listOf(
                                OpenCodePart(
                                    id = "u2-p",
                                    sessionId = "s1",
                                    messageId = "u2",
                                    type = "file",
                                    mime = "image/png",
                                    filename = "old.png",
                                    url = "data:image/png;base64,BBBB",
                                ),
                            ),
                    ),
                )
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS)
            runCurrent()
            viewModel.addAttachment(PromptAttachment("photo.png", "image/png", "data:image/png;base64,AAAA"))
            viewModel.sendMessage("")
            runCurrent()
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS * 2)
            runCurrent()

            viewModel.openSession("s2")
            runCurrent()
            viewModel.openSession("s1")
            runCurrent()

            val users = viewModel.uiState.value.messages.filter { it.isUser }
            assertEquals(3, users.size)
            assertEquals(listOf("old.png"), users[1].attachments.map { it.filename })
            assertEquals(listOf("photo.png"), users[2].attachments.map { it.filename })
        }

    private fun recordedUserMessage(
        id: String,
        text: String,
    ) = OpenCodeMessage(
        info = OpenCodeMessageInfo(id = id, sessionId = "s1", role = "user"),
        parts = listOf(OpenCodePart(id = "$id-p", sessionId = "s1", messageId = id, type = "text", text = text)),
    )

    /**
     * The abort above makes the server report the cancelled run as idle - as both `session.status`
     * and the deprecated `session.idle`, for one and the same run. Those arrive after the
     * replacement prompt has gone out, so treating either as the end of a turn would park the
     * composer on the send button while the new run is only starting.
     */
    @Test
    fun `idles answering an interrupt do not end the turn that replaced it`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(abortsBeforeInterrupt = true))
            val viewModel = ChatViewModel(backend, backend.events)
            advanceUntilIdle()

            // Time is only ever run to the next suspension point: letting it run free would expire
            // the send's fallback poll, which closes the window on its way out.
            viewModel.sendMessage("first")
            runCurrent()
            viewModel.sendMessage("second")
            runCurrent()

            backend.events.tryEmit(OpenCodeEvent.SessionStatusChanged("s1", "idle"))
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            runCurrent()
            assertTrue(viewModel.uiState.value.isRunning)

            // The replacement run reporting itself closes the window, so its own end-of-turn idle
            // lands as usual.
            backend.events.tryEmit(OpenCodeEvent.SessionStatusChanged("s1", "busy"))
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            runCurrent()
            assertFalse(viewModel.uiState.value.isRunning)
        }

    /**
     * Stopping a run - by hand or by sending a replacement prompt mid-turn - makes the runtime
     * report the cancelled turn as a session error named MessageAbortedError. That is the user's own
     * decision arriving back at them: painting it red left an error card up forever, outliving every
     * later turn, and nothing that happened next ever cleared it.
     */
    @Test
    fun `an abort reported as a session error does not surface as a failure`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(abortsBeforeInterrupt = true))
            val viewModel = ChatViewModel(backend, backend.events)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            runCurrent()
            viewModel.sendMessage("second")
            runCurrent()

            backend.events.tryEmit(
                OpenCodeEvent.SessionError("s1", "MessageAbortedError: Aborted", name = "MessageAbortedError"),
            )
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.error)
            assertTrue(viewModel.uiState.value.isRunning)
        }

    /** A session error that is not a deliberate stop keeps its existing failure reporting. */
    @Test
    fun `a real session error still surfaces and ends the run`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(abortsBeforeInterrupt = true))
            val viewModel = ChatViewModel(backend, backend.events)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            runCurrent()

            backend.events.tryEmit(
                OpenCodeEvent.SessionError("s1", "ProviderAuthError: missing api key", name = "ProviderAuthError"),
            )
            advanceUntilIdle()

            assertEquals("ProviderAuthError: missing api key", viewModel.uiState.value.error)
            assertFalse(viewModel.uiState.value.isRunning)
        }

    /** Issue #306: a provider connectivity failure arriving as session.error must self-heal. */
    @Test
    fun `a transient session error recovers once the runtime is reachable again`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("Hello")
            advanceUntilIdle()

            backend.events.tryEmit(
                OpenCodeEvent.SessionError(
                    "s1",
                    "APIError: Cannot connect to API: Unable to connect. Is the computer able to access the url?",
                    name = "APIError",
                ),
            )
            runCurrent()

            assertEquals(
                ChatErrorKind.TRANSIENT_CONNECTION,
                classifyChatError(viewModel.uiState.value.error),
            )
            assertFalse(viewModel.uiState.value.isRunning)

            advanceUntilIdle()

            assertNull(viewModel.uiState.value.error)
            assertTrue(viewModel.uiState.value.isConnected)
        }

    @Test
    fun `overloaded and gateway session errors clear the red card through the reconnect loop`() =
        runTest(dispatcher) {
            listOf(
                "Service temporarily overloaded",
                "HTTP 503",
                "The session failed: content safety screening is temporarily unavailable",
            ).forEach { message ->
                val backend = FakeBackend()
                val viewModel = ChatViewModel(backend)
                advanceUntilIdle()
                viewModel.sendMessage("Hello")
                advanceUntilIdle()

                backend.events.tryEmit(OpenCodeEvent.SessionError("s1", message, name = "APIError"))
                runCurrent()
                assertEquals(message, viewModel.uiState.value.error)

                advanceUntilIdle()

                assertNull(message, viewModel.uiState.value.error)
                assertTrue(message, viewModel.uiState.value.isConnected)
            }
        }

    @Test
    fun `rate-limited and content-safety session errors keep their red card`() =
        runTest(dispatcher) {
            listOf("HTTP 429 Too Many Requests", "content safety policy violation").forEach { message ->
                val backend = FakeBackend()
                val viewModel = ChatViewModel(backend)
                advanceUntilIdle()
                viewModel.sendMessage("Hello")
                advanceUntilIdle()

                backend.events.tryEmit(OpenCodeEvent.SessionError("s1", message, name = "APIError"))
                advanceUntilIdle()

                assertEquals(message, viewModel.uiState.value.error)
            }
        }

    @Test
    fun `a failed send with a server error keeps its red card`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            backend.sendFailure = OpenCodeApiException(503, "Service temporarily overloaded")

            viewModel.sendMessage("Hello")
            advanceUntilIdle()

            assertEquals("Service temporarily overloaded", viewModel.uiState.value.error)
        }

    /**
     * The bubble of a turn interrupted mid-stream must survive the transcript reloads that start
     * with the replacement prompt. The interrupted turn is finalized asynchronously and some
     * runtimes never persist its partial output at all, so reloading wholesale dropped what the
     * user had been reading — the "sent a message and my answer vanished" report.
     */
    @Test
    fun `the partial answer of an interrupted turn survives transcript reloads`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(abortsBeforeInterrupt = true))
            val viewModel = ChatViewModel(backend, backend.events)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            runCurrent()
            // The interrupted turn has streamed some output when the replacement prompt lands.
            backend.events.tryEmit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(id = "p1", sessionId = "s1", messageId = "m-aborted", type = "text", text = "partial answer"),
                ),
            )
            runCurrent()
            assertTrue(viewModel.uiState.value.messages.any { it.id == "m-aborted" })

            viewModel.sendMessage("second")
            runCurrent()
            assertEquals(listOf(firstPromptCall, abortCall, secondPromptCall), backend.calls)

            // The transcript now carries the two prompts (the interrupted turn is not persisted
            // yet), so the polls reconcile against a real, non-empty transcript.
            backend.transcript =
                listOf(
                    sessionUserMessage("s1", "u1", "first", created = 100),
                    sessionUserMessage("s1", "u2", "second", created = 101),
                )

            // The poll loop refetches the transcript while the replacement runs. Then the
            // replacement ends and its idle reloads again.
            backend.events.tryEmit(OpenCodeEvent.SessionStatusChanged("s1", "busy"))
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS + 1L)
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            val abortedBubble =
                viewModel.uiState.value.messages.firstOrNull { it.id == "m-aborted" }
            assertEquals("partial answer", abortedBubble?.text)
            assertTrue(viewModel.uiState.value.messages.map { it.id }.containsAll(listOf("u1", "u2")))
        }

    /**
     * Messages held while the runtime was unreachable used to all go out the moment it came back.
     * Now that a send interrupts, each one would abort the turn the one before it just started, so
     * they have to be spread over the turns instead.
     */
    @Test
    fun `messages queued offline are sent one turn at a time`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(abortsBeforeInterrupt = true))
            var clock = 1_000L
            val viewModel = ChatViewModel(backend, backend.events, now = { clock })

            // Sent before the first health check lands, so the chat is still offline and holds them.
            viewModel.sendMessage("first")
            viewModel.sendMessage("second")
            viewModel.sendMessage("third")
            advanceUntilIdle()
            assertEquals(emptyList<String>(), backend.calls)

            assertNull(processingStartTime(viewModel.uiState.value.messages))
            clock += 600_000L
            backend.events.tryEmit(OpenCodeEvent.ServerConnected)
            advanceUntilIdle()
            assertEquals(listOf(firstPromptCall), backend.calls)

            assertEquals(clock, viewModel.uiState.value.processingStartTime())
            clock += 45_000L
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            assertEquals(listOf(firstPromptCall, secondPromptCall), backend.calls)

            assertEquals(clock, viewModel.uiState.value.processingStartTime())
            clock += 45_000L
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            assertEquals(listOf(firstPromptCall, secondPromptCall, "prompt:third"), backend.calls)
            assertEquals(clock, viewModel.uiState.value.processingStartTime())
        }

    /**
     * Runtimes that accept a prompt mid-turn (Claude Code queues it on the process it already has
     * open) must not have that process killed and resumed on every interrupting send. They still
     * report the interrupt: the superseded turn ends with an idle of its own - Claude Code emits one
     * per `result` - and announcing that as a completed run would announce the turn the user just
     * replaced.
     */
    @Test
    fun `a runtime that accepts prompts mid-turn is reported interrupted but not aborted`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities())
            val aborted = mutableListOf<String>()
            val viewModel = ChatViewModel(backend, onSessionAborted = { aborted += it })
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            viewModel.sendMessage("second")
            advanceUntilIdle()

            assertEquals(listOf(firstPromptCall, secondPromptCall), backend.calls)
            assertEquals(listOf("s1"), aborted)
        }

    /**
     * The "edit & resend" affordance (issue #269) only exists for backends that can actually delete
     * a message server-side. Without [RuntimeCapabilities.editMessages] it must be a complete no-op:
     * nothing removed locally, nothing sent to the backend, and no draft handed to the composer.
     */
    @Test
    fun `editing the last message does nothing when the runtime cannot delete messages`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities())
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            viewModel.editLastUserMessage()
            advanceUntilIdle()

            assertEquals(1, viewModel.uiState.value.messages.size)
            assertNull(viewModel.uiState.value.editDraft)
            assertTrue(backend.deletedMessageIds.isEmpty())
        }

    /** A turn still in flight has nothing settled to edit, and OpenCode itself refuses to delete out of a busy session. */
    @Test
    fun `editing the last message does nothing while a turn is running`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(editMessages = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.isRunning)

            viewModel.editLastUserMessage()
            advanceUntilIdle()

            assertEquals(1, viewModel.uiState.value.messages.size)
            assertNull(viewModel.uiState.value.editDraft)
            assertTrue(backend.deletedMessageIds.isEmpty())
        }

    /**
     * The common case: a finished turn's user message and its assistant reply are both deleted
     * server-side and dropped from the transcript, and the original text comes back through
     * [ChatUiState.editDraft] for the composer to pick up - see
     * [com.yugahashimoto.andcode.feature.chat.ChatViewModel.consumeEditDraft].
     */
    @Test
    fun `editing the last message removes it and its reply, then hands back the text to edit`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(editMessages = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("please fix the bug")
            advanceUntilIdle()
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "p1",
                        sessionId = "s1",
                        messageId = "m-assistant",
                        type = "text",
                        text = "Fixed it",
                    ),
                ),
            )
            advanceUntilIdle()
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            val beforeEdit = viewModel.uiState.value.messages
            assertEquals(2, beforeEdit.size)
            val userMessageId = beforeEdit.first { it.isUser }.id

            viewModel.editLastUserMessage()
            advanceUntilIdle()

            assertTrue(viewModel.uiState.value.messages.isEmpty())
            assertEquals("please fix the bug", viewModel.uiState.value.editDraft)
            // Newest first, so the assistant reply is deleted before the user message it replied to.
            assertEquals(listOf("m-assistant", userMessageId), backend.deletedMessageIds)

            viewModel.consumeEditDraft()
            assertNull(viewModel.uiState.value.editDraft)
        }

    /**
     * "Delete from here" (#683): deleting the second user message removes it and its reply —
     * server-side and from the screen — while the first turn survives both. The deleted prompt's
     * text is not handed back as an edit draft: deleting is not editing.
     */
    @Test
    fun `deleting from the second user message removes it and its reply but keeps the first turn`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(editMessages = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(id = "p1", sessionId = "s1", messageId = "m-assistant-1", type = "text", text = "reply one"),
                ),
            )
            advanceUntilIdle()
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            viewModel.sendMessage("second")
            advanceUntilIdle()
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(id = "p2", sessionId = "s1", messageId = "m-assistant-2", type = "text", text = "reply two"),
                ),
            )
            advanceUntilIdle()
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            val beforeDelete = viewModel.uiState.value.messages
            assertEquals(4, beforeDelete.size)
            val secondUser = beforeDelete.filter { it.isUser }[1]
            val tailNewestFirst = beforeDelete.subList(2, beforeDelete.size).map { it.id }.asReversed()

            viewModel.deleteMessagesFrom(secondUser.id)
            advanceUntilIdle()

            assertEquals(beforeDelete.take(2).map { it.id }, viewModel.uiState.value.messages.map { it.id })
            assertNull(viewModel.uiState.value.editDraft)
            assertEquals(tailNewestFirst, backend.deletedMessageIds)
        }

    /** A turn still in flight has nothing settled to delete from, as with editing. */
    @Test
    fun `deleting from a user message does nothing while a turn is running`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(editMessages = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.isRunning)

            val user = viewModel.uiState.value.messages.first { it.isUser }
            viewModel.deleteMessagesFrom(user.id)
            advanceUntilIdle()

            assertEquals(1, viewModel.uiState.value.messages.size)
            assertTrue(backend.deletedMessageIds.isEmpty())
        }

    /** Only user messages can be deleted from here; an assistant reply is not a deletion point. */
    @Test
    fun `deleting from an assistant message does nothing`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(editMessages = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(id = "p1", sessionId = "s1", messageId = "m-assistant", type = "text", text = "reply"),
                ),
            )
            advanceUntilIdle()
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            val assistant = viewModel.uiState.value.messages.first { !it.isUser }
            viewModel.deleteMessagesFrom(assistant.id)
            advanceUntilIdle()

            assertEquals(2, viewModel.uiState.value.messages.size)
            assertTrue(backend.deletedMessageIds.isEmpty())
        }

    /** Without server-side delete support, "Delete from here" must be a complete no-op. */
    @Test
    fun `deleting from a user message does nothing when the runtime cannot delete messages`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities())
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            val user = viewModel.uiState.value.messages.first { it.isUser }
            viewModel.deleteMessagesFrom(user.id)
            advanceUntilIdle()

            assertEquals(1, viewModel.uiState.value.messages.size)
            assertTrue(backend.deletedMessageIds.isEmpty())
        }

    /**
     * A refused delete (e.g. OpenCode's `SessionBusyError`) leaves the backend still holding
     * whatever it declined to remove. The messages were already dropped from the screen
     * optimistically, so a failure must reload the transcript from the backend instead of leaving
     * the screen showing an empty chat the server never actually agreed to.
     */
    @Test
    fun `editing the last message restores the transcript when the delete fails`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(editMessages = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("please fix the bug")
            advanceUntilIdle()
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "p1",
                        sessionId = "s1",
                        messageId = "m-assistant",
                        type = "text",
                        text = "Fixed it",
                    ),
                ),
            )
            advanceUntilIdle()
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            val beforeEdit = viewModel.uiState.value.messages
            assertEquals(2, beforeEdit.size)
            val userMessageId = beforeEdit.first { it.isUser }.id

            // The server still has both messages - the delete below never actually applies to them.
            backend.transcript =
                listOf(
                    sessionUserMessage("s1", userMessageId, "please fix the bug", created = 1),
                    sessionAssistantMessage("s1", "m-assistant", "Fixed it"),
                )
            backend.deleteFailure = OpenCodeApiException(409, "session is busy")

            viewModel.editLastUserMessage()
            advanceUntilIdle()

            assertEquals(
                listOf("please fix the bug", "Fixed it"),
                viewModel.uiState.value.messages.map { it.text },
            )
            assertEquals("please fix the bug", viewModel.uiState.value.editDraft)
            assertNotNull(viewModel.uiState.value.error)
        }

    /**
     * OpenCode signals a refused delete as a thrown HTTP error, so a `false` return from
     * [com.yugahashimoto.andcode.runtime.RuntimeTarget.deleteMessage] is unlikely in practice - but
     * that return value is treated as meaningful elsewhere (e.g. provider auth), so
     * [ChatViewModel.editLastUserMessage] must not treat it as success either. It should still
     * trigger the same reconciliation reload a thrown failure does.
     */
    @Test
    fun `editing the last message restores the transcript when a delete reports false`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(editMessages = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("please fix the bug")
            advanceUntilIdle()
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "p1",
                        sessionId = "s1",
                        messageId = "m-assistant",
                        type = "text",
                        text = "Fixed it",
                    ),
                ),
            )
            advanceUntilIdle()
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            val beforeEdit = viewModel.uiState.value.messages
            assertEquals(2, beforeEdit.size)
            val userMessageId = beforeEdit.first { it.isUser }.id

            // The server still has both messages - the delete below reports `false` without ever
            // actually applying to them.
            backend.transcript =
                listOf(
                    sessionUserMessage("s1", userMessageId, "please fix the bug", created = 1),
                    sessionAssistantMessage("s1", "m-assistant", "Fixed it"),
                )
            backend.deleteResult = false

            viewModel.editLastUserMessage()
            advanceUntilIdle()

            assertEquals(
                listOf("please fix the bug", "Fixed it"),
                viewModel.uiState.value.messages.map { it.text },
            )
            assertEquals("please fix the bug", viewModel.uiState.value.editDraft)
        }

    /**
     * When a delete fails, [ChatViewModel.editLastUserMessage] reloads the transcript to reconcile
     * the optimistic deletion with what the backend actually kept. If that reload itself fails there
     * is nothing left to reconcile against, so the failure must still reach [ChatUiState.error]
     * instead of being swallowed and leaving the screen showing an empty chat with no signal that
     * anything went wrong.
     */
    @Test
    fun `editing the last message surfaces an error when the reload after a failed delete also fails`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(editMessages = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("please fix the bug")
            advanceUntilIdle()
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            backend.deleteFailure = OpenCodeApiException(409, "session is busy")
            backend.listMessagesFailure = OpenCodeApiException(500, "server unavailable")

            viewModel.editLastUserMessage()
            advanceUntilIdle()

            // The optimistic deletion stayed in place - there was nothing to reconcile it against -
            // but the reload failure must still be visible rather than silently swallowed.
            assertTrue(viewModel.uiState.value.messages.isEmpty())
            assertNotNull(viewModel.uiState.value.error)
        }

    /**
     * `runCatching` around each [com.yugahashimoto.andcode.runtime.RuntimeTarget.deleteMessage] call
     * must not swallow [CancellationException] - doing so would report a leaving-the-screen
     * cancellation as an ordinary error and let the loop plow on to the next message instead of
     * stopping. Deleting two messages ("newest first"), so a second attempt after the first throws
     * would be observable.
     */
    @Test
    fun `editing the last message lets a cancelled delete stop the loop instead of reporting it as an error`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(editMessages = true))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("please fix the bug")
            advanceUntilIdle()
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "p1",
                        sessionId = "s1",
                        messageId = "m-assistant",
                        type = "text",
                        text = "Fixed it",
                    ),
                ),
            )
            advanceUntilIdle()
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            assertEquals(2, viewModel.uiState.value.messages.size)

            backend.deleteFailure = CancellationException("leaving the screen")

            viewModel.editLastUserMessage()
            advanceUntilIdle()

            // Only the first (newest) delete was attempted; the cancellation stopped the loop
            // before it reached the second message.
            assertEquals(1, backend.deleteAttempts)
            assertNull(viewModel.uiState.value.error)
        }

    @Test
    fun `switching sessions mid-poll does not corrupt the newly opened session`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("Hello")
            // Advance only up to the poll loop's first delay() — session s1's background poll is
            // now parked mid-flight, about to fetch s1's messages once time moves forward.
            runCurrent()

            backend.historyMessagesBySession =
                mapOf(
                    "s1" to listOf(sessionAssistantMessage("s1", "m-s1", "Stale reply for the old chat")),
                    "s2" to listOf(sessionAssistantMessage("s2", "m-s2", "Reply for the other chat")),
                )
            viewModel.openSession("s2", "Other chat")
            runCurrent()

            // Let s1's stale poll loop run its course; its updates must all be no-ops now that the
            // screen has moved on to s2.
            advanceUntilIdle()

            assertEquals("s2", viewModel.uiState.value.sessionId)
            assertEquals(
                listOf("Reply for the other chat"),
                viewModel.uiState.value.messages.map { it.text },
            )
        }

    @Test
    fun `opening a different session while the previous one is running clears the stop button`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.sendMessage("Long task")
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.isRunning)

            viewModel.openSession("s2", "Another chat")

            assertFalse(viewModel.uiState.value.isRunning)
        }

    @Test
    fun `opening a subagent session remembers the session to return to`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Delegate this")
            advanceUntilIdle()

            viewModel.openSubagentSession("child-1", "Investigate the bug")
            advanceUntilIdle()

            assertEquals("child-1", viewModel.uiState.value.sessionId)
            assertEquals(ParentSessionRef("s1", ""), viewModel.uiState.value.parentSession)

            viewModel.openParentSession()
            advanceUntilIdle()

            assertEquals("s1", viewModel.uiState.value.sessionId)
            assertEquals("", viewModel.uiState.value.sessionTitle)
            assertNull(viewModel.uiState.value.parentSession)
        }

    @Test
    fun `session opened without a known parent resolves it from the backend`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.sessionsById =
                mapOf(
                    "main" to OpenCodeSession(id = "main", title = "Main chat"),
                    "child-1" to
                        OpenCodeSession(
                            id = "child-1",
                            title = "Investigate the bug",
                            parentId = "main",
                        ),
                )
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("child-1", "Investigate the bug")
            advanceUntilIdle()

            assertEquals(ParentSessionRef("main", "Main chat"), viewModel.uiState.value.parentSession)
        }

    @Test
    fun `main session opened from history has no return target`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.sessionsById = mapOf("main" to OpenCodeSession(id = "main", title = "Main chat"))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("main", "Main chat")
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.parentSession)
        }

    @Test
    fun `starting a new chat clears the subagent return target`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.sendMessage("Delegate this")
            advanceUntilIdle()
            viewModel.openSubagentSession("child-1", "Investigate the bug")
            advanceUntilIdle()

            viewModel.newSession()

            assertNull(viewModel.uiState.value.sessionId)
            assertNull(viewModel.uiState.value.parentSession)
        }

    @Test
    fun `each session displays and sends its own effort on the same model`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.selectConfiguration("provider", "model", null)
            viewModel.openSession("s1")
            advanceUntilIdle()
            viewModel.selectVariant("high")
            viewModel.openSession("s2")
            // A chat with no level of its own starts from the one last picked for its model (#1007).
            assertEquals("high", viewModel.uiState.value.selectedVariant)
            advanceUntilIdle()
            viewModel.selectVariant("low")
            viewModel.sendMessage("second")
            advanceUntilIdle()

            viewModel.openSession("s1")
            advanceUntilIdle()
            assertEquals("high", viewModel.uiState.value.selectedVariant)
            viewModel.sendMessage("first")
            advanceUntilIdle()
            assertEquals(listOf("s2" to "low", "s1" to "high"), backend.sentPrompts.map { it.first to it.second.variant })

            viewModel.newSession()
            assertEquals("low", viewModel.uiState.value.selectedVariant)
            viewModel.openSession("s2")
            advanceUntilIdle()
            assertEquals("low", viewModel.uiState.value.selectedVariant)
        }

    @Test
    fun `a suspended first send keeps its effort while the session saves the newest choice`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val store = SessionEffortRepository(InMemorySharedPreferences())
            val first = ChatViewModel(backend, effortStore = store)
            advanceUntilIdle()
            first.selectConfiguration("p", "m", null)
            first.selectVariant("high")
            first.sendMessage("initial")
            first.selectVariant("low")
            advanceUntilIdle()
            assertEquals("high", backend.sentPrompts.single().second.variant)

            val reopened = ChatViewModel(backend, effortStore = store)
            reopened.openSession("s1")
            advanceUntilIdle()
            reopened.selectConfiguration("elsewhere", "m", null, fromPreferences = true)
            assertEquals("low", reopened.uiState.value.selectedVariant)
            assertEquals("p", reopened.uiState.value.selectedProviderId)
        }

    @Test
    fun `a late first send never stores the new chat effort on the old chat`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.selectConfiguration("p", "m", null)
            viewModel.selectVariant("high")
            viewModel.sendMessage("first")
            viewModel.newSession()
            viewModel.selectVariant("low")
            advanceUntilIdle()

            assertEquals("high", backend.sentPrompts.single().second.variant)
            assertEquals("low", viewModel.uiState.value.selectedVariant)
            viewModel.openSession("s1")
            advanceUntilIdle()
            assertEquals("high", viewModel.uiState.value.selectedVariant)
        }

    @Test
    fun `leaving during creation saves the last edit but sends the original effort`() =
        runTest(dispatcher) {
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val backend = FakeBackend()
            backend.beforeCreate = { gate.await() }
            backend.historyMessages = historyWithModel("p", "m")
            val store = SessionEffortRepository(InMemorySharedPreferences())
            val vm = ChatViewModel(backend, effortStore = store)
            advanceUntilIdle()
            vm.selectVariant("high", "p", "m")
            vm.sendMessage("first")
            runCurrent()
            assertEquals(1, backend.createSessionCalls)
            vm.selectVariant("medium")
            vm.selectVariant("low")
            vm.openSession("other")
            vm.selectVariant("high", "other", "another")
            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals("high", backend.sentPrompts.single().second.variant)
            assertEquals(SessionEffort("p", "m", "low"), store.load(backend.id, "s1"))
            assertEquals(SessionEffort("other", "another", "high"), store.load(backend.id, "other"))
            val reopened = ChatViewModel(backend, effortStore = store)
            reopened.openSession("s1")
            advanceUntilIdle()
            assertEquals("low", reopened.uiState.value.selectedVariant)
            reopened.sendMessage("second")
            advanceUntilIdle()
            assertEquals("low", backend.sentPrompts.last().second.variant)
        }

    @Test
    fun `default chosen before leaving a pending draft stays explicit after reopening`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val store = SessionEffortRepository(InMemorySharedPreferences())
            val vm = ChatViewModel(backend, effortStore = store)
            advanceUntilIdle()
            vm.selectVariant("high", "p", "m")
            vm.sendMessage("first")
            vm.selectVariant(null)
            vm.newSession()
            vm.selectVariant("low", "p", "m")
            advanceUntilIdle()
            assertEquals("high", backend.sentPrompts.single().second.variant)
            assertEquals(SessionEffort("p", "m", null), store.load(backend.id, "s1"))
            vm.openSession("s1")
            advanceUntilIdle()
            assertNull(vm.uiState.value.selectedVariant)
        }

    @Test
    fun `changing models before leaving a pending draft drops its old effort`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val store = SessionEffortRepository(InMemorySharedPreferences())
            val vm = ChatViewModel(backend, effortStore = store)
            advanceUntilIdle()
            vm.selectVariant("high", "p", "m")
            vm.sendMessage("first")
            vm.selectConfiguration("p", "another", null)
            vm.newSession()
            advanceUntilIdle()
            assertEquals("m", backend.sentPrompts.single().second.modelId)
            assertNull(store.load(backend.id, "s1"))
        }

    @Test
    fun `an effort chosen for another model survives the old transcript without sending`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.historyMessages = historyWithModel("old", "previous")
            val vm = ChatViewModel(backend)
            vm.openSession("s1")
            advanceUntilIdle()
            vm.selectVariant("low", "new", "current")
            vm.newSession()
            vm.openSession("s1")
            advanceUntilIdle()
            assertEquals(SessionEffort("new", "current", "low"), vm.uiState.value.effort)
        }

    @Test
    fun `a null preference correction clears a removed provider and its saved effort`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val store = SessionEffortRepository(InMemorySharedPreferences())
            val vm = ChatViewModel(backend, effortStore = store)
            vm.openSession("s1")
            advanceUntilIdle()
            vm.selectVariant("high", "removed", "m")
            vm.selectConfiguration(null, null, null, fromPreferences = true)
            assertNull(store.load(backend.id, "s1"))
            vm.sendMessage("next")
            advanceUntilIdle()
            val request = backend.sentPrompts.single().second
            assertNull(request.providerId)
            assertNull(request.modelId)
            assertNull(request.variant)
        }

    @Test
    fun `a newly connected provider keeps its effort when the previous preference replays`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val model = OpenCodeModel("m", variants = mapOf("high" to JsonPrimitive("high")))
            val providers = listOf("old", "new").map { OpenCodeProvider(it, models = mapOf("m" to model)) }
            val catalogue =
                RuntimeModelCatalogue(
                    backend.id,
                    ProviderCatalog(all = providers, connected = listOf("old", "new")),
                    isRefreshing = false,
                    preferredProviderId = "old",
                    preferredModelId = "m",
                )
            val store = SessionEffortRepository(InMemorySharedPreferences())
            val vm = ChatViewModel(backend, runtimeCatalogue = { catalogue }, effortStore = store)
            vm.openSession("s1")
            advanceUntilIdle()
            vm.selectVariant("high", "new", "m")
            vm.selectConfiguration("old", "m", null, fromPreferences = true)
            assertEquals(SessionEffort("new", "m", "high"), store.load(backend.id, "s1"))
            assertEquals("new", vm.uiState.value.selectedProviderId)
            assertEquals("high", vm.uiState.value.selectedVariant)
        }

    @Test
    fun `a disconnected provider in the server cache stays cleared through history and reopen`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.historyMessages = historyWithModel("removed", "m")
            val model = OpenCodeModel("m", variants = mapOf("high" to JsonPrimitive("high")))
            val provider = OpenCodeProvider("removed", models = mapOf("m" to model))
            var catalogue =
                RuntimeModelCatalogue(
                    backend.id,
                    ProviderCatalog(all = listOf(provider), connected = listOf("removed")),
                    isRefreshing = false,
                    preferredProviderId = "removed",
                    preferredModelId = "m",
                )
            val store = SessionEffortRepository(InMemorySharedPreferences())
            store.save(backend.id, "s1", SessionEffort("removed", "m", "high"))
            val vm = ChatViewModel(backend, runtimeCatalogue = { catalogue }, effortStore = store)
            vm.openSession("s1")
            assertEquals("high", vm.uiState.value.selectedVariant)
            catalogue = catalogue.copy(disconnectedProviderIds = setOf("removed"), isRefreshing = true)
            vm.selectConfiguration(null, null, null, fromPreferences = true)
            assertNull(vm.uiState.value.selectedProviderId)
            advanceUntilIdle()
            assertNull(store.load(backend.id, "s1"))
            catalogue = catalogue.copy(isRefreshing = false)
            vm.newSession()
            vm.openSession("s1")
            advanceUntilIdle()
            assertNull(vm.uiState.value.selectedProviderId)
            assertNull(vm.uiState.value.selectedVariant)
        }

    @Test
    fun `an immediate send observes a disconnect before the preference effect`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            var catalogue = RuntimeModelCatalogue(backend.id, ProviderCatalog(), isRefreshing = true)
            val vm = ChatViewModel(backend, runtimeCatalogue = { catalogue })
            advanceUntilIdle()
            vm.selectVariant("high", "p", "m")
            catalogue = catalogue.copy(disconnectedProviderIds = setOf("p"))
            vm.sendMessage("now")
            advanceUntilIdle()
            val request = backend.sentPrompts.single().second
            assertNull(request.providerId)
            assertNull(request.modelId)
            assertNull(request.variant)
        }

    @Test
    fun `a settled Codex catalogue clears a retired model even when history names it`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(), agent = LocalAgent.CODEX)
            backend.transcript = historyWithModel("openai", "retired")
            val store = SessionEffortRepository(InMemorySharedPreferences())
            val saved = SessionEffort("openai", "retired", "high")
            store.save(backend.id, "s1", saved)
            val provider = OpenCodeProvider("openai", models = mapOf("current" to OpenCodeModel("current")))
            var catalogue: RuntimeModelCatalogue? = null
            val vm = ChatViewModel(backend, runtimeCatalogue = { catalogue }, effortStore = store)
            advanceUntilIdle()
            vm.openSession("s1")
            vm.selectConfiguration(null, null, null, fromPreferences = true)
            assertEquals(saved, vm.uiState.value.effort)
            catalogue =
                RuntimeModelCatalogue(
                    backend.id,
                    ProviderCatalog(all = listOf(provider), connected = listOf("openai")),
                    isRefreshing = true,
                )
            vm.selectConfiguration(null, null, null, fromPreferences = true)
            assertEquals(saved, store.load(backend.id, "s1"))
            catalogue = catalogue.copy(isRefreshing = false)
            vm.selectConfiguration(null, null, null, fromPreferences = true)
            assertNull(vm.uiState.value.selectedModelId)
            assertNull(store.load(backend.id, "s1"))
            advanceUntilIdle()
            vm.newSession()
            vm.openSession("s1")
            advanceUntilIdle()
            vm.sendMessage("use default")
            runCurrent()
            val request = backend.sentPrompts.single().second
            assertNull(request.providerId)
            assertNull(request.modelId)
            assertNull(request.variant)
        }

    @Test
    fun `a Codex dispatch before the refresh effect uses the valid preference and its fast tier`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(), agent = LocalAgent.CODEX)
            var catalogue: RuntimeModelCatalogue? = null
            val vm = ChatViewModel(backend, runtimeCatalogue = { catalogue }, initialCodexFastMode = true)
            advanceUntilIdle()
            vm.selectVariant("high", "openai", "retired")
            val model = OpenCodeModel("current", codexFastServiceTier = "priority", codexFastDescription = "Current fast")
            val provider = OpenCodeProvider("openai", models = mapOf("current" to model))
            catalogue =
                RuntimeModelCatalogue(
                    backend.id,
                    ProviderCatalog(all = listOf(provider), connected = listOf("openai")),
                    isRefreshing = false,
                    preferredProviderId = "openai",
                    preferredModelId = "current",
                )
            vm.sendMessage("send immediately")
            runCurrent()
            val request = backend.sentPrompts.single().second
            assertEquals("current", request.modelId)
            assertEquals("priority", request.serviceTier)
            assertEquals("Current fast", vm.uiState.value.fastModeDescription)
            assertNull(request.variant)
        }

    @Test
    fun `a Codex card reply starting a new turn also checks for a retired model`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(supportsSteering = true), agent = LocalAgent.CODEX)
            var catalogue: RuntimeModelCatalogue? = null
            val vm = ChatViewModel(backend, runtimeCatalogue = { catalogue })
            vm.openSession("s1")
            advanceUntilIdle()
            vm.selectVariant("high", "openai", "retired")
            val provider = OpenCodeProvider("openai", models = mapOf("current" to OpenCodeModel("current")))
            catalogue =
                RuntimeModelCatalogue(
                    backend.id,
                    ProviderCatalog(all = listOf(provider), connected = listOf("openai")),
                    isRefreshing = false,
                )
            assertTrue(vm.sendAsyncReply("s1", "Table"))
            runCurrent()
            val request = backend.sentPrompts.single().second
            assertNull(request.modelId)
            assertNull(request.variant)
        }

    @Test
    fun `a cold start with a placeholder model preserves effort until its metadata arrives`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val store = SessionEffortRepository(InMemorySharedPreferences())
            val high = SessionEffort("p", "m", "high")
            store.save(backend.id, "s1", high)

            fun snapshot(vararg levels: String): RuntimeModelCatalogue {
                val model = OpenCodeModel("m", variants = levels.associateWith { JsonPrimitive(it) })
                val provider = OpenCodeProvider("p", models = mapOf("m" to model))
                return RuntimeModelCatalogue(backend.id, ProviderCatalog(all = listOf(provider)), isRefreshing = false)
            }

            var catalogue = snapshot()
            val vm = ChatViewModel(backend, runtimeCatalogue = { catalogue }, effortStore = store)
            vm.openSession("s1")
            advanceUntilIdle()
            vm.sendMessage("before metadata")
            advanceUntilIdle()
            assertNull(backend.sentPrompts.single().second.variant)
            assertEquals(high, store.load(backend.id, "s1"))
            catalogue = snapshot("high", "low")
            vm.revalidateModelSelection()
            assertEquals("high", vm.uiState.value.selectedVariant)
            vm.sendMessage("with metadata")
            advanceUntilIdle()
            assertEquals("high", backend.sentPrompts.last().second.variant)
            catalogue = snapshot("low")
            vm.revalidateModelSelection()
            assertEquals(high.copy(variant = null), store.load(backend.id, "s1"))
            catalogue = snapshot("high", "low")
            vm.revalidateModelSelection()
            assertNull(vm.uiState.value.selectedVariant)
        }

    @Test
    fun `late history cannot resurrect an effort invalidated during loading`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.historyMessages = historyWithModel("p", "m")
            val model = OpenCodeModel("m", variants = mapOf("low" to JsonPrimitive("low")))
            val provider = OpenCodeProvider("p", models = mapOf("m" to model))
            var catalogue = RuntimeModelCatalogue(backend.id, ProviderCatalog(all = listOf(provider)), isRefreshing = true)
            val store = SessionEffortRepository(InMemorySharedPreferences())
            store.save(backend.id, "s1", SessionEffort("p", "m", "high"))
            val vm = ChatViewModel(backend, runtimeCatalogue = { catalogue }, effortStore = store)
            vm.openSession("s1")
            assertEquals("high", vm.uiState.value.selectedVariant)
            catalogue = catalogue.copy(isRefreshing = false)
            vm.revalidateModelSelection()
            catalogue = catalogue.copy(isRefreshing = true)
            advanceUntilIdle()
            assertEquals(SessionEffort("p", "m", null), vm.uiState.value.effort)
        }

    @Test
    fun `only a settled catalogue from this runtime can replace a removed provider`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val provider = OpenCodeProvider("next", models = mapOf("m" to OpenCodeModel("m")))
            var catalogue =
                RuntimeModelCatalogue(
                    "another-runtime",
                    ProviderCatalog(all = listOf(provider), connected = listOf("next")),
                    isRefreshing = false,
                    preferredProviderId = "next",
                    preferredModelId = "m",
                )
            val vm = ChatViewModel(backend, runtimeCatalogue = { catalogue })
            advanceUntilIdle()
            vm.selectVariant("high", "removed", "m")
            vm.selectConfiguration(null, null, null, fromPreferences = true)
            assertEquals("high", vm.uiState.value.selectedVariant)
            catalogue = catalogue.copy(runtimeId = backend.id, isRefreshing = true)
            vm.selectConfiguration(null, null, null, fromPreferences = true)
            assertEquals("high", vm.uiState.value.selectedVariant)
            catalogue = catalogue.copy(isRefreshing = false)
            vm.selectConfiguration("next", "m", null, fromPreferences = true)
            vm.sendMessage("next")
            advanceUntilIdle()
            assertEquals("next", backend.sentPrompts.single().second.providerId)
            assertNull(backend.sentPrompts.single().second.variant)
        }

    @Test
    fun `a command creating a session also saves the latest draft effort`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val store = SessionEffortRepository(InMemorySharedPreferences())
            val vm = ChatViewModel(backend, effortStore = store)
            advanceUntilIdle()
            vm.selectVariant("high", "p", "m")
            vm.sendSlashCommand("changelog", "")
            vm.selectVariant("low")
            vm.newSession()
            advanceUntilIdle()
            assertEquals(SessionEffort("p", "m", "low"), store.load(backend.id, "s1"))
        }

    @Test
    fun `a chat with no level of its own starts from the level last picked for that model`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val store = SessionEffortRepository(InMemorySharedPreferences())
            val vm = ChatViewModel(backend, effortStore = store)
            vm.openSession("s1")
            advanceUntilIdle()
            vm.selectConfiguration("p", "model-a", null)
            vm.selectVariant("high")

            vm.openSession("s2")
            advanceUntilIdle()
            assertEquals("high", vm.uiState.value.selectedVariant)
            vm.newSession()
            assertEquals("high", vm.uiState.value.selectedVariant)
            // The level outlives the app process.
            val restarted = ChatViewModel(backend, effortStore = store)
            restarted.selectConfiguration("p", "model-a", null)
            assertEquals("high", restarted.uiState.value.selectedVariant)

            // Another model has no level picked yet, so it starts from its default.
            vm.selectConfiguration("p", "model-b", null)
            assertNull(vm.uiState.value.selectedVariant)
        }

    @Test
    fun `a level a model no longer offers is not carried into other chats`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            var catalogue: RuntimeModelCatalogue? = null
            val vm = ChatViewModel(backend, runtimeCatalogue = { catalogue })
            advanceUntilIdle()
            vm.selectConfiguration("p", "m", null)
            vm.selectVariant("max")
            vm.newSession()
            assertEquals("max", vm.uiState.value.selectedVariant)

            val model = OpenCodeModel("m", variants = mapOf("low" to JsonPrimitive("low"), "high" to JsonPrimitive("high")))
            catalogue =
                RuntimeModelCatalogue(
                    runtimeId = backend.id,
                    providers = ProviderCatalog(all = listOf(OpenCodeProvider("p", models = mapOf("m" to model))), connected = listOf("p")),
                    isRefreshing = false,
                )
            vm.revalidateModelSelection()

            assertEquals("m", vm.uiState.value.selectedModelId)
            assertNull(vm.uiState.value.selectedVariant)
        }

    @Test
    fun `switching models and switching back restores each model's effort level`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val store = SessionEffortRepository(InMemorySharedPreferences())
            val vm = ChatViewModel(backend, effortStore = store)
            vm.openSession("s1")
            advanceUntilIdle()

            vm.selectConfiguration("p", "model-a", null)
            vm.selectVariant("high")
            assertEquals("high", vm.uiState.value.selectedVariant)

            // Switching to model-b clears active effort without forgetting model-a's effort.
            vm.selectConfiguration("p", "model-b", null)
            assertNull(vm.uiState.value.selectedVariant)
            assertNull(store.load(backend.id, "s1"))

            // Switching back to model-a restores high and persists it across reopen.
            vm.selectConfiguration("p", "model-a", null)
            assertEquals("high", vm.uiState.value.selectedVariant)
            assertEquals(SessionEffort("p", "model-a", "high"), store.load(backend.id, "s1"))

            val reopened = ChatViewModel(backend, effortStore = store)
            reopened.openSession("s1")
            advanceUntilIdle()
            assertEquals("model-a", reopened.uiState.value.selectedModelId)
            assertEquals("high", reopened.uiState.value.selectedVariant)
        }

    @Test
    fun `an offline prompt uses the selection at reconnect`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(abortsBeforeInterrupt = true))
            val vm = ChatViewModel(backend, backend.events)
            vm.selectVariant("high", "p", "m")
            vm.sendMessage("held")
            advanceUntilIdle()
            assertTrue(backend.sentPrompts.isEmpty())
            vm.selectVariant("low")
            backend.events.tryEmit(OpenCodeEvent.ServerConnected)
            advanceUntilIdle()
            assertEquals("low", backend.sentPrompts.single().second.variant)
        }

    @Test
    fun `queued turns take the latest effort when dispatched`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true))
            val vm = ChatViewModel(backend)
            advanceUntilIdle()
            vm.selectVariant("high", "p", "m")
            vm.sendMessage("first")
            advanceUntilIdle()
            vm.sendMessage("queued")
            vm.selectVariant("low")
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            assertEquals(listOf("high", "low"), backend.sentPrompts.map { it.second.variant })
        }

    @Test
    fun `switching models discards only this session effort and does not pin an unrelated model`() =
        runTest(dispatcher) {
            val viewModel = ChatViewModel(FakeBackend())
            advanceUntilIdle()
            viewModel.selectConfiguration("p", "m", null)
            viewModel.openSession("s1")
            advanceUntilIdle()
            viewModel.selectVariant("high")
            viewModel.selectConfiguration("p", "another", null)
            viewModel.selectConfiguration("p", "m", null, fromPreferences = true)
            assertEquals("m", viewModel.uiState.value.selectedModelId)
            viewModel.openSession("s1")
            advanceUntilIdle()
            // The chat's own level is gone; the one last picked for the model carries over (#1007).
            assertEquals("high", viewModel.uiState.value.selectedVariant)
        }

    @Test
    fun `late history cannot overwrite a selection made while it loaded`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.historyMessages = historyWithModel("old", "previous")
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.openSession("s1")
            viewModel.selectVariant("high", "current", "model")
            advanceUntilIdle()
            assertEquals("current", viewModel.uiState.value.selectedProviderId)
            assertEquals("high", viewModel.uiState.value.selectedVariant)
        }

    @Test
    fun `switching model clears a reasoning-effort variant the new model may not offer`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.selectConfiguration("claude-code", "sonnet", agentId = null)
            viewModel.selectVariant("high")
            assertEquals("high", viewModel.uiState.value.selectedVariant)

            viewModel.selectConfiguration("antigravity", "gemini-3.6-flash", agentId = null)

            assertNull(viewModel.uiState.value.selectedVariant)
        }

    @Test
    fun `reselecting the same model keeps its chosen reasoning-effort variant`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.selectConfiguration("claude-code", "sonnet", agentId = null)
            viewModel.selectVariant("high")

            viewModel.selectConfiguration("claude-code", "sonnet", agentId = "build")

            assertEquals("high", viewModel.uiState.value.selectedVariant)
        }

    @Test
    fun `restoring a saved model drops the previous fast tier and follows a late catalogue`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            var catalogue: RuntimeModelCatalogue? = null
            val viewModel = ChatViewModel(backend, runtimeCatalogue = { catalogue }, initialCodexFastMode = true)
            advanceUntilIdle()
            viewModel.selectConfiguration("p", "saved", null)
            viewModel.openSession("s1")
            advanceUntilIdle()
            viewModel.selectVariant("high")
            viewModel.newSession()
            viewModel.selectConfiguration("p", "fast", null, fastServiceTier = "priority", fastDescription = "Fast")
            assertTrue(viewModel.uiState.value.fastModeEnabled)

            viewModel.openSession("s1")
            // The composer can submit before the first history read even starts.
            assertTrue(viewModel.uiState.value.isLoadingHistory)
            assertEquals("saved", viewModel.uiState.value.selectedModelId)
            assertFalse(viewModel.uiState.value.fastModeAvailable)
            assertNull(viewModel.uiState.value.fastModeDescription)
            viewModel.sendMessage("standard")
            advanceUntilIdle()
            val sent = backend.sentPrompts.single().second
            assertEquals("saved", sent.modelId)
            assertEquals("high", sent.variant)
            assertNull(sent.serviceTier)

            val model = OpenCodeModel("saved", codexFastServiceTier = "fast", codexFastDescription = "Restored")
            catalogue =
                RuntimeModelCatalogue(
                    runtimeId = backend.id,
                    providers = ProviderCatalog(all = listOf(OpenCodeProvider("p", models = mapOf("saved" to model)))),
                    isRefreshing = false,
                )
            viewModel.revalidateModelSelection()
            assertTrue(viewModel.uiState.value.fastModeEnabled)
            assertEquals("Restored", viewModel.uiState.value.fastModeDescription)
            viewModel.sendMessage("restored")
            advanceUntilIdle()
            assertEquals("fast", backend.sentPrompts.last().second.serviceTier)

            viewModel.newSession()
            assertEquals("fast", viewModel.uiState.value.selectedModelId)
            assertEquals("Fast", viewModel.uiState.value.fastModeDescription)
        }

    @Test
    fun `a model with a fast tier shows fast mode off when the user has no choice`() =
        runTest(dispatcher) {
            val viewModel = ChatViewModel(FakeBackend())
            advanceUntilIdle()

            viewModel.selectConfiguration("openai", "gpt-6-astra", agentId = null, fastServiceTier = "priority")

            assertTrue(viewModel.uiState.value.fastModeAvailable)
            assertFalse(viewModel.uiState.value.fastModeEnabled)
        }

    @Test
    fun `a model that defaults to fast reads as enabled until the user turns it off`() =
        runTest(dispatcher) {
            val viewModel = ChatViewModel(FakeBackend())
            advanceUntilIdle()

            viewModel.selectConfiguration(
                "openai",
                "gpt-6-astra",
                agentId = null,
                fastServiceTier = "priority",
                fastByDefault = true,
            )
            assertTrue(viewModel.uiState.value.fastModeEnabled)

            viewModel.setFastMode(false)
            assertFalse(viewModel.uiState.value.fastModeEnabled)
        }

    @Test
    fun `a model without a fast tier reports fast mode unavailable whatever the choice`() =
        runTest(dispatcher) {
            val viewModel = ChatViewModel(FakeBackend())
            advanceUntilIdle()

            viewModel.setFastMode(true)
            viewModel.selectConfiguration("openai", "plain", agentId = null)

            assertFalse(viewModel.uiState.value.fastModeAvailable)
            assertFalse(viewModel.uiState.value.fastModeEnabled)
        }

    @Test
    fun `setting fast mode invokes the persistence callback`() =
        runTest(dispatcher) {
            val saved = mutableListOf<Boolean?>()
            val viewModel = ChatViewModel(FakeBackend(), onCodexFastModeChanged = { saved += it })
            advanceUntilIdle()

            viewModel.setFastMode(true)
            viewModel.setFastMode(null)

            assertEquals(listOf<Boolean?>(true, null), saved)
        }

    @Test
    fun `a saved fast-mode choice is applied when the view model starts`() =
        runTest(dispatcher) {
            val viewModel = ChatViewModel(FakeBackend(), initialCodexFastMode = false)
            advanceUntilIdle()

            viewModel.selectConfiguration("openai", "gpt-6-astra", agentId = null, fastServiceTier = "priority", fastByDefault = true)

            assertFalse(viewModel.uiState.value.fastModeEnabled)
        }

    @Test
    fun `a prompt carries the service tier the fast choice maps to`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.selectConfiguration("openai", "gpt-6-astra", agentId = null, fastServiceTier = "priority")

            viewModel.setFastMode(true)
            viewModel.sendMessage("on")
            advanceUntilIdle()
            viewModel.setFastMode(false)
            viewModel.sendMessage("off")
            advanceUntilIdle()
            viewModel.setFastMode(null)
            viewModel.sendMessage("follow")
            advanceUntilIdle()

            assertEquals(listOf("priority", "default", null), backend.sentPrompts.map { it.second.serviceTier })
        }

    @Test
    fun `a model without a fast tier never sends a service tier`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.selectConfiguration("claude-code", "sonnet", agentId = null)

            viewModel.setFastMode(true)
            viewModel.sendMessage("hello")
            advanceUntilIdle()

            assertNull(backend.sentPrompts.single().second.serviceTier)
        }

    @Test
    fun `dismissing the todo bar records the entry so it stays closed`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.dismissTodoBar("todo:t1")

            assertEquals("todo:t1", viewModel.uiState.value.dismissedTodoBarId)
        }

    @Test
    fun `starting a new chat clears a dismissed todo bar`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.dismissTodoBar("todo:t1")

            viewModel.newSession()

            assertNull(viewModel.uiState.value.dismissedTodoBarId)
        }

    @Test
    fun `reopening Codex keeps progress text when another tool and more deltas arrive`() =
        runTest(dispatcher) {
            val session = "reopened"
            val backend = FakeBackend()
            val vm = ChatViewModel(backend, isSessionRunning = { true })
            advanceUntilIdle()
            val id = "codex-turn-42"
            val original = sessionAssistantMessage(session, id, "progress")
            val partId = requireNotNull(original.parts.single().id)
            backend.historyMessagesBySession = mapOf(session to listOf(original))
            vm.openSession(session)
            advanceUntilIdle()
            vm.openSession("s2")
            advanceUntilIdle()
            vm.openSession(session)
            advanceUntilIdle()
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(id = "cmd", sessionId = session, messageId = id, type = "tool", tool = "bash"),
                ),
            )
            advanceUntilIdle()
            assertEquals(listOf(partId, "cmd"), vm.uiState.value.messages.single().parts.map { it.id })
            backend.events.emit(OpenCodeEvent.MessagePartDelta(session, id, partId, TEXT_FIELD, "!"))
            backend.events.emit(OpenCodeEvent.MessagePartDelta(session, id, "next", TEXT_FIELD, "done"))
            advanceUntilIdle()
            val parts = vm.uiState.value.messages.single().parts
            assertEquals(listOf("progress!", "done"), parts.filterIsInstance<ChatPart.Text>().map { it.text })
            assertEquals(listOf(partId, "cmd", "next"), parts.map { it.id })
        }

    @Test
    fun `reopening a local ACP chat keeps the live reply when the next tool arrives`() =
        runTest(dispatcher) {
            val session = "live-acp"
            val backend = FakeBackend()
            val vm = ChatViewModel(backend, isSessionRunning = { true })
            advanceUntilIdle()
            val id = "msg_live"
            val snapshot = sessionAssistantMessage(session, id, "Running checks")
            val live = snapshot.copy(info = snapshot.info.copy(inFlight = true))
            val partId = requireNotNull(live.parts.single().id)
            backend.historyMessagesBySession = mapOf(session to listOf(live))
            vm.openSession(session)
            advanceUntilIdle()
            backend.events.emit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(id = "cmd", sessionId = session, messageId = id, type = "tool", tool = "bash"),
                ),
            )
            advanceUntilIdle()
            assertEquals(listOf(partId, "cmd"), vm.uiState.value.messages.single().parts.map { it.id })
        }

    @Test
    fun `delta arriving before Codex history is appended once and survives the next event`() =
        runTest(dispatcher) {
            val session = "loading"
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val backend = FakeBackend()
            val id = "codex-turn-early"
            backend.beforeHistory = { gate.await() }
            val original = sessionAssistantMessage(session, id, "before")
            val partId = requireNotNull(original.parts.single().id)
            backend.historyMessages = listOf(original)
            val vm = ChatViewModel(backend, isSessionRunning = { true })
            advanceUntilIdle()
            vm.openSession(session)
            runCurrent()
            backend.events.emit(OpenCodeEvent.MessagePartDelta(session, id, partId, TEXT_FIELD, "!"))
            runCurrent()
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals("before!", vm.uiState.value.messages.single().text)
            backend.events.emit(OpenCodeEvent.MessagePartDelta(session, id, partId, TEXT_FIELD, "?"))
            advanceUntilIdle()
            assertEquals("before!?", vm.uiState.value.messages.single().text)
        }

    private fun sessionAssistantMessage(
        sessionId: String,
        messageId: String,
        text: String,
    ) = OpenCodeMessage(
        info =
            OpenCodeMessageInfo(
                id = messageId,
                sessionId = sessionId,
                role = "assistant",
                time = OpenCodeTime(created = 1),
            ),
        parts =
            listOf(
                OpenCodePart(
                    id = "$messageId-p",
                    sessionId = sessionId,
                    messageId = messageId,
                    type = "text",
                    text = text,
                ),
            ),
    )

    private fun sessionUserMessage(
        sessionId: String,
        messageId: String,
        text: String,
        created: Long,
    ) = OpenCodeMessage(
        info =
            OpenCodeMessageInfo(
                id = messageId,
                sessionId = sessionId,
                role = "user",
                time = OpenCodeTime(created = created),
            ),
        parts =
            listOf(
                OpenCodePart(
                    id = "$messageId-p",
                    sessionId = sessionId,
                    messageId = messageId,
                    type = "text",
                    text = text,
                ),
            ),
    )

    /**
     * A file the provider rejects as a file part is carried as a workspace copy: it stays a visible
     * chip but must not reach the runtime as an attachment, and the prompt points at its path.
     */
    @Test
    fun `a workspace-backed attachment is referenced by path instead of sent as a file part`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel =
                ChatViewModel(backend, workspaceAttachmentNoteTemplate = "[file: %s]")
            advanceUntilIdle()
            viewModel.addAttachment(
                PromptAttachment(
                    filename = archiveZipFilename,
                    mime = "application/zip",
                    url = "",
                    workspacePath = "/workspace/proj/.andcode-attachments/archive.zip",
                ),
            )

            viewModel.sendMessage(pleaseReadThisPrompt)
            advanceUntilIdle()

            val request = backend.sentPrompts.single().second
            assertTrue(request.attachments.isEmpty())
            assertEquals(
                "please read this\n\n[file: /workspace/proj/.andcode-attachments/archive.zip]",
                request.text,
            )
            // The path note is for the agent: the bubble shows only what was typed.
            assertEquals(pleaseReadThisPrompt, viewModel.uiState.value.messages.single { it.isUser }.text)
        }

    @Test
    fun `a sendable attachment is still sent as a file part without a workspace note`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel =
                ChatViewModel(backend, workspaceAttachmentNoteTemplate = "[file: %s]")
            advanceUntilIdle()
            viewModel.addAttachment(
                PromptAttachment(filename = "photo.png", mime = "image/png", url = "data:image/png;base64,AAAA"),
            )

            viewModel.sendMessage("look")
            advanceUntilIdle()

            val request = backend.sentPrompts.single().second
            assertEquals(listOf("photo.png"), request.attachments.map { it.filename })
            assertEquals("look", request.text)
        }

    @Test
    fun `an image copied to the workspace is sent inline and referenced by path`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel =
                ChatViewModel(backend, workspaceAttachmentNoteTemplate = "[file: %s]")
            advanceUntilIdle()
            viewModel.addAttachment(
                PromptAttachment(
                    filename = "photo.png",
                    mime = "image/png",
                    url = "data:image/png;base64,AAAA",
                    workspacePath = "/workspace/proj/.andcode-attachments/photo.png",
                ),
            )

            viewModel.sendMessage("clean this up")
            advanceUntilIdle()

            val request = backend.sentPrompts.single().second
            assertEquals(listOf("photo.png"), request.attachments.map { it.filename })
            assertNull(request.attachments.single().workspacePath)
            assertEquals(
                "clean this up\n\n[file: /workspace/proj/.andcode-attachments/photo.png]",
                request.text,
            )
            assertEquals("clean this up", viewModel.uiState.value.messages.single { it.isUser }.text)
        }

    /**
     * The path notes go out in the prompt text, so the transcript records them; reading the
     * transcript back must not put them in front of the user again. A workspace-only copy has
     * no file part in the transcript, so its note comes back as a chip under its file name.
     */
    @Test
    fun `a recorded workspace note is stripped when the transcript is read back`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.historyMessages =
                listOf(
                    sessionUserMessage(
                        "s1",
                        "u1",
                        "please read this\n\n[file: /workspace/proj/.andcode-attachments/archive.zip]",
                        created = 1,
                    ),
                    sessionUserMessage(
                        "s1",
                        "u2",
                        "[file: /workspace/proj/.andcode-attachments/spec.pdf]",
                        created = 2,
                    ),
                    // An inline image next to a workspace-only zip: the image is already a file
                    // part, so only the zip comes back as a chip.
                    OpenCodeMessage(
                        info =
                            OpenCodeMessageInfo(
                                id = "u3",
                                sessionId = "s1",
                                role = "user",
                                time = OpenCodeTime(created = 3),
                            ),
                        parts =
                            listOf(
                                OpenCodePart(
                                    id = "u3-p",
                                    sessionId = "s1",
                                    messageId = "u3",
                                    type = "text",
                                    text =
                                        "look\n\n[file: /workspace/proj/.andcode-attachments/photo.png]\n" +
                                            "[file: /workspace/proj/.andcode-attachments/archive.zip]",
                                ),
                                OpenCodePart(
                                    id = "u3-file",
                                    sessionId = "s1",
                                    messageId = "u3",
                                    type = "file",
                                    filename = "photo.png",
                                    mime = "image/png",
                                    url = "data:image/png;base64,AAAA",
                                ),
                            ),
                    ),
                )
            val viewModel =
                ChatViewModel(backend, workspaceAttachmentNoteTemplate = "[file: %s]")
            advanceUntilIdle()

            viewModel.openSession("s1")
            advanceUntilIdle()

            val messages = viewModel.uiState.value.messages
            assertEquals(listOf(pleaseReadThisPrompt, "", "look"), messages.map { it.text })
            assertEquals(listOf(archiveZipFilename), messages[0].attachments.map { it.filename })
            assertEquals(listOf(specPdfFilename), messages[1].attachments.map { it.filename })
            assertEquals(2, messages[2].attachments.size)
            assertEquals(archiveZipFilename, messages[2].attachments[1].filename)
        }

    @Test
    fun `a pdf the selected model cannot read goes only by its workspace path`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val textAndImage =
                buildJsonObject {
                    put(
                        "input",
                        buildJsonObject {
                            put("text", JsonPrimitive(true))
                            put("image", JsonPrimitive(true))
                            put("pdf", JsonPrimitive(false))
                        },
                    )
                }
            val catalogue =
                RuntimeModelCatalogue(
                    runtimeId = backend.id,
                    providers =
                        ProviderCatalog(
                            all =
                                listOf(
                                    OpenCodeProvider(
                                        "p",
                                        models = mapOf("m" to OpenCodeModel("m", capabilities = textAndImage)),
                                    ),
                                ),
                        ),
                    isRefreshing = false,
                )
            val viewModel =
                ChatViewModel(backend, runtimeCatalogue = { catalogue }, workspaceAttachmentNoteTemplate = "[file: %s]")
            advanceUntilIdle()
            viewModel.selectConfiguration("p", "m", null)
            viewModel.addAttachment(
                PromptAttachment(
                    filename = specPdfFilename,
                    mime = "application/pdf",
                    url = "data:application/pdf;base64,AAAA",
                    workspacePath = "/workspace/proj/.andcode-attachments/spec.pdf",
                ),
            )
            viewModel.addAttachment(
                PromptAttachment(
                    filename = "photo.png",
                    mime = "image/png",
                    url = "data:image/png;base64,AAAA",
                    workspacePath = "/workspace/proj/.andcode-attachments/photo.png",
                ),
            )

            viewModel.sendMessage(summarisePrompt)
            advanceUntilIdle()

            val request = backend.sentPrompts.single().second
            assertEquals(listOf("photo.png"), request.attachments.map { it.filename })
            assertEquals(
                "summarise\n\n[file: /workspace/proj/.andcode-attachments/spec.pdf]\n" +
                    "[file: /workspace/proj/.andcode-attachments/photo.png]",
                request.text,
            )
        }

    @Test
    fun `a queued pdf falls back to its workspace path when the model changes before it is sent`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(forcesQueue = true))

            fun pdfInput(accepted: Boolean) = buildJsonObject { put("input", buildJsonObject { put("pdf", JsonPrimitive(accepted)) }) }
            val catalogue =
                RuntimeModelCatalogue(
                    runtimeId = backend.id,
                    providers =
                        ProviderCatalog(
                            all =
                                listOf(
                                    OpenCodeProvider(
                                        "p",
                                        models =
                                            mapOf(
                                                "reads-pdf" to OpenCodeModel("reads-pdf", capabilities = pdfInput(true)),
                                                "no-pdf" to OpenCodeModel("no-pdf", capabilities = pdfInput(false)),
                                            ),
                                    ),
                                ),
                        ),
                    isRefreshing = false,
                )
            val viewModel =
                ChatViewModel(backend, runtimeCatalogue = { catalogue }, workspaceAttachmentNoteTemplate = "[file: %s]")
            advanceUntilIdle()
            viewModel.selectConfiguration("p", "reads-pdf", null)
            viewModel.sendMessage("first")
            advanceUntilIdle()
            viewModel.addAttachment(
                PromptAttachment(
                    filename = specPdfFilename,
                    mime = "application/pdf",
                    url = "data:application/pdf;base64,AAAA",
                    workspacePath = "/workspace/proj/.andcode-attachments/spec.pdf",
                ),
            )
            viewModel.sendMessage(summarisePrompt)
            advanceUntilIdle()
            viewModel.selectConfiguration("p", "no-pdf", null)

            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            val request = backend.sentPrompts.last().second
            assertEquals("no-pdf", request.modelId)
            assertTrue(request.attachments.isEmpty())
            assertEquals("summarise\n\n[file: /workspace/proj/.andcode-attachments/spec.pdf]", request.text)
            // Drained from the queue, the bubble still shows only the sender's words.
            val userTexts = viewModel.uiState.value.messages.filter { it.isUser }.map { it.text }
            assertTrue(summarisePrompt in userTexts)
            assertTrue(userTexts.none { "[file:" in it })
        }

    @Test
    fun `creating a session records its directory on uiState`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.selectWorkspace("/workspace/and-code")
            viewModel.sendMessage("hello")
            advanceUntilIdle()

            assertEquals("/workspace/and-code", viewModel.uiState.value.sessionDirectory)
        }

    @Test
    fun `opening a session preserves caller directory until backend confirms it`() =
        runTest(dispatcher) {
            val backend =
                FakeBackend().apply {
                    sessionsById =
                        mapOf(
                            "s-parent" to
                                OpenCodeSession(
                                    id = "s-parent",
                                    title = "Parent",
                                    directory = "/workspace/alpha",
                                ),
                        )
                }
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.selectWorkspace("/workspace/beta")

            viewModel.openSession("s-parent", "Parent", directory = "/workspace/alpha")
            assertEquals("/workspace/alpha", viewModel.uiState.value.sessionDirectory)

            advanceUntilIdle()
            assertEquals("/workspace/alpha", viewModel.uiState.value.sessionDirectory)
        }

    private class InMemoryDraftStore : DraftStore {
        private val drafts = mutableMapOf<String, Draft>()

        override fun save(
            sessionId: String,
            draft: Draft,
        ) {
            drafts[sessionId] = draft
        }

        override fun load(sessionId: String): Draft? = drafts[sessionId]

        override fun clear(sessionId: String) {
            drafts.remove(sessionId)
        }
    }

    @Test
    fun `ServerConnected preserves non-transient SessionError from runtime restart`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend, eventFlow = backend.events)
            advanceUntilIdle()

            viewModel.openSession("s1", "Project overview")
            advanceUntilIdle()
            backend.events.tryEmit(OpenCodeEvent.SessionStatusChanged("s1", "busy"))
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.isRunning)

            val restartMessage = "The local OpenCode server restarted while this run was in progress"
            backend.events.tryEmit(
                OpenCodeEvent.SessionError(
                    sessionId = "s1",
                    message = restartMessage,
                    name = "RuntimeRestarted",
                ),
            )
            advanceUntilIdle()
            assertFalse(viewModel.uiState.value.isRunning)
            assertEquals(restartMessage, viewModel.uiState.value.error)

            // When the restarted server's SSE stream reconnects, the session error must stay visible.
            backend.events.tryEmit(OpenCodeEvent.ServerConnected)
            advanceUntilIdle()
            assertFalse(viewModel.uiState.value.isRunning)
            assertEquals(restartMessage, viewModel.uiState.value.error)
        }

    private class FakeBackend(
        /** False reports the server as down, which is what routes a send to the offline queue. */
        private val healthy: Boolean = true,
    ) : OpenCodeBackend {
        override val id: String = "fake"
        override val displayName: String = "Fake"
        override val kind: BackendKind = BackendKind.REMOTE
        val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 20)
        var createSessionCalls = 0
        var lastCreateDirectory: String? = null
        var historyMessages: List<OpenCodeMessage> = emptyList()
        var beforeCreate: suspend () -> Unit = {}
        var beforeHistory: suspend () -> Unit = {}
        var historyMessagesBySession: Map<String, List<OpenCodeMessage>> = emptyMap()
        var sessionsById: Map<String, OpenCodeSession> = emptyMap()
        val sentPrompts = mutableListOf<Pair<String, PromptRequest>>()
        val permissionResponses = mutableListOf<PermissionRecord>()
        val abortedSessions = mutableListOf<String>()
        var healthFailuresRemaining = 0
        var failCreateSession = false
        var sendFailure: Throwable? = null
        val commands = mutableListOf(OpenCodeCommand("changelog", "Draft changelog", "Write the changelog for the release"))
        val skills = mutableListOf(OpenCodeSkill("git-release", "Create a release", "release"))
        val executedCommands = mutableListOf<CommandCall>()

        override suspend fun health(): OpenCodeHealth {
            if (healthFailuresRemaining > 0) {
                healthFailuresRemaining--
                throw IOException("connection refused")
            }
            return OpenCodeHealth(healthy, "test")
        }

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = sessionsById.values.toList()

        override suspend fun session(sessionId: String): OpenCodeSession =
            sessionsById[sessionId] ?: throw IllegalArgumentException("no session $sessionId")

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession {
            if (failCreateSession) throw IOException("connection refused")
            createSessionCalls++
            beforeCreate()
            lastCreateDirectory = directory
            return OpenCodeSession(
                id = "s1",
                title = title.orEmpty(),
                directory = directory,
                time = OpenCodeTime(created = 1),
            )
        }

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> {
            beforeHistory()
            return historyMessagesBySession[sessionId] ?: historyMessages
        }

        override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun commands(): List<OpenCodeCommand> = commands

        override suspend fun skills(): List<OpenCodeSkill> = skills

        override suspend fun executeCommand(
            sessionId: String,
            command: String,
            arguments: String,
        ) {
            executedCommands += CommandCall(sessionId, command, arguments)
        }

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) {
            sendFailure?.let { throw it }
            sentPrompts += sessionId to request
        }

        override suspend fun abortSession(sessionId: String): Boolean {
            abortedSessions += sessionId
            return true
        }

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ): Boolean {
            permissionResponses += PermissionRecord(sessionId, permissionId, response, remember)
            return true
        }

        override fun events(): Flow<OpenCodeEvent> = events
    }

    /**
     * A [RuntimeTarget] declaring whichever [RuntimeCapabilities] a test needs, so send behaviour
     * that keys off a capability - queueing for
     * [com.yugahashimoto.andcode.runtime.local.AntigravityTarget], aborting before an interrupt for
     * the OpenCode targets - can be exercised without standing up a real runtime.
     */
    @Test
    fun `automatic steering preserves the active run and binds consecutive prompts to the original session`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(supportsSteering = true, abortsBeforeInterrupt = true))
            val vm = ChatViewModel(backend, initialSendBehavior = "auto")
            advanceUntilIdle()
            vm.sendMessage("first")
            runCurrent()
            vm.sendMessage("add tests")
            vm.sendMessage("include images")
            assertTrue(vm.uiState.value.isRunning)
            assertEquals(2, vm.uiState.value.messages.count { it.steered })
            vm.openSession("s2")
            runCurrent()
            assertEquals(listOf(firstPromptCall, "prompt:add tests", "prompt:include images"), backend.calls)
            assertTrue(backend.sentPrompts.all { it.first == "s1" })
            assertFalse(vm.uiState.value.messages.any { it.steered })
        }

    @Test
    fun `remote runs start when observed instead of timing an old prompt`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities())
            var clock = 3_600_000L
            val vm = ChatViewModel(backend, now = { clock })
            backend.transcript = listOf(sessionUserMessage("s1", "old", "old prompt", 1_000L))
            vm.openSession("s1")
            runCurrent()
            assertFalse(vm.uiState.value.isRunning)
            backend.events.emit(OpenCodeEvent.SessionStatusChanged("s1", "busy"))
            runCurrent()
            assertEquals(clock, vm.uiState.value.processingStartTime())
            clock += 12_000L
            backend.events.emit(OpenCodeEvent.SessionStatusChanged("s1", "busy"))
            backend.events.emit(OpenCodeEvent.MessagePartDelta("s1", "a1", "p1", TEXT_FIELD, "answer"))
            runCurrent()
            assertEquals(3_600_000L, vm.uiState.value.processingStartTime())

            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            runCurrent()
            clock += 60_000L
            backend.events.emit(OpenCodeEvent.MessagePartDelta("s1", "a2", "p2", TEXT_FIELD, "another"))
            runCurrent()
            assertTrue(vm.uiState.value.isRunning)
            assertEquals(clock, vm.uiState.value.processingStartTime())
        }

    @Test
    fun `opening a remote compaction without a new prompt does not time the previous finished turn`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities())
            val vm = ChatViewModel(backend, isSessionRunning = { it == "s1" }, now = { 3_600_000L })
            vm.openSession(otherSessionId)
            runCurrent()
            backend.events.emit(OpenCodeEvent.SessionStatusChanged("s1", "busy"))
            runCurrent()
            val reply = sessionAssistantMessage("s1", "a1", "Done")
            backend.transcript =
                listOf(
                    sessionUserMessage("s1", "u1", "Old prompt", 1_000L),
                    reply.copy(info = reply.info.copy(time = OpenCodeTime(created = 2_000L, completed = 3_000L))),
                )
            vm.openSession("s1")
            runCurrent()
            backend.events.emit(OpenCodeEvent.SessionStatusChanged("s1", "busy"))
            runCurrent()
            assertTrue(vm.uiState.value.isRunning)
            assertEquals(2, vm.uiState.value.messages.size)
            assertNull(vm.uiState.value.processingStartTime())
        }

    @Test
    fun `a background abort without idle expires the saved prompt time`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities())
            val vm = ChatViewModel(backend, isSessionRunning = { it == "s1" }, now = { 1_000L })
            advanceUntilIdle()
            vm.sendMessage("first")
            runCurrent()
            vm.openSession(otherSessionId)
            runCurrent()
            backend.events.emit(OpenCodeEvent.SessionError("s1", "Aborted", name = "MessageAbortedError"))
            backend.events.emit(OpenCodeEvent.SessionStatusChanged("s1", "busy"))
            runCurrent()
            backend.transcript = listOf(sessionUserMessage("s1", "u2", "second", 90_000L))
            vm.openSession("s1")
            runCurrent()
            assertEquals(90_000L, vm.uiState.value.processingStartTime())
        }

    @Test
    fun `reopening a running chat keeps its original prompt time after a reconciled steer`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(supportsSteering = true))
            val vm = ChatViewModel(backend, initialSendBehavior = steerMode, isSessionRunning = { it == "s1" }, now = { 1_000L })
            advanceUntilIdle()
            vm.sendMessage("first")
            runCurrent()
            vm.sendMessage("adjust")
            runCurrent()
            val history =
                listOf(
                    sessionUserMessage("s1", "u1", "first", 1_000L),
                    sessionUserMessage("s1", "u2", "adjust", 45_000L),
                )
            backend.transcript = history
            backend.events.emit(OpenCodeEvent.ServerConnected)
            runCurrent()
            assertTrue(vm.uiState.value.messages.single { it.id == "u2" }.steered)
            assertEquals(1_000L, vm.uiState.value.processingStartTime())

            backend.transcript = listOf(sessionUserMessage(otherSessionId, "u2", "adjust", 50_000L))
            vm.openSession(otherSessionId)
            runCurrent()
            assertEquals(50_000L, vm.uiState.value.processingStartTime())
            backend.transcript = history
            vm.openSession("s1")
            runCurrent()
            assertTrue(vm.uiState.value.isRunning)
            assertTrue(vm.uiState.value.messages.single { it.id == "u2" }.steered)
            assertEquals(1_000L, vm.uiState.value.processingStartTime())

            // The old turn finishes off screen. By the time we return another client has started
            // a fresh turn, so the session is still reported as running.
            vm.openSession(otherSessionId)
            runCurrent()
            backend.events.emit(OpenCodeEvent.SessionStatusChanged("s1", "idle"))
            runCurrent()
            backend.transcript = history + sessionUserMessage("s1", "u3", "adjust", 90_000L)
            vm.openSession("s1")
            runCurrent()
            assertEquals(90_000L, vm.uiState.value.processingStartTime())
        }

    @Test
    fun `steering during session and turn startup appends once in order without draining queued prompts`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(supportsSteering = true))
            val vm = ChatViewModel(backend, initialSendBehavior = steerMode)
            advanceUntilIdle()
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            backend.beforeCreate = { gate.await() }
            backend.turnReady = false
            vm.sendMessage("first")
            runCurrent()
            vm.sendMessage("early")
            gate.complete(Unit)
            runCurrent()
            vm.sendMessage("second")
            assertTrue(vm.uiState.value.queuedMessages.isEmpty())
            assertEquals(listOf(firstPromptCall), backend.calls)
            vm.sendWithBehavior(queuedPromptText, SendBehavior.QUEUE)
            backend.turnReady = true
            repeat(2) { backend.events.emit(OpenCodeEvent.SessionStatusChanged("s1", "busy")) }
            runCurrent()
            assertEquals(listOf(firstPromptCall, "prompt:early", secondPromptCall), backend.calls)
            assertEquals(1, vm.uiState.value.queuedMessages.size)
            assertEquals(2, vm.uiState.value.messages.count { it.steered })
        }

    @Test
    fun `stop or timeout before session creation keeps the steer recoverable without sending it`() =
        runTest(dispatcher) {
            for (stop in listOf(true, false)) {
                val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(supportsSteering = true))
                val vm = ChatViewModel(backend, initialSendBehavior = steerMode)
                advanceUntilIdle()
                val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
                backend.beforeCreate = { gate.await() }
                vm.sendMessage("first")
                runCurrent()
                vm.sendMessage(heldPrompt)
                if (stop) vm.abort() else advanceTimeBy(30_001L)
                val draft = checkNotNull(vm.uiState.value.unconfirmedSteer)
                assertEquals(heldPrompt, draft.text)
                gate.complete(Unit)
                runCurrent()
                assertFalse(heldPromptCall in backend.calls)
                vm.resolveUnconfirmedSteer(draft.id, restore = true)
                assertEquals(heldPrompt, vm.uiState.value.editDraft)
            }
        }

    @Test
    fun `expired steer follows its original session without replacing the chat opened during startup`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(supportsSteering = true))
            val vm = ChatViewModel(backend, initialSendBehavior = steerMode)
            advanceUntilIdle()
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            backend.beforeCreate = { gate.await() }
            vm.sendMessage("first")
            runCurrent()
            vm.sendMessage(heldPrompt)
            vm.sendWithBehavior(queuedPromptText, SendBehavior.QUEUE)
            vm.openSession(otherSessionId)
            advanceTimeBy(30_001L)
            gate.complete(Unit)
            runCurrent()
            assertEquals(otherSessionId, vm.uiState.value.sessionId)
            assertNull(vm.uiState.value.unconfirmedSteer)
            assertTrue(vm.uiState.value.queuedMessages.isEmpty())
            vm.newSession()
            assertTrue(vm.uiState.value.queuedMessages.isEmpty())
            vm.openSession("s1")
            assertEquals(queuedPromptText, vm.uiState.value.queuedMessages.single().text)
            runCurrent()
            assertEquals(heldPrompt, vm.uiState.value.unconfirmedSteer?.text)
            assertFalse(heldPromptCall in backend.calls)
        }

    @Test
    fun `stop prevents a late turn id from receiving a pending steer`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(supportsSteering = true))
            val vm = ChatViewModel(backend, initialSendBehavior = steerMode)
            advanceUntilIdle()
            vm.sendMessage("first")
            runCurrent()
            backend.turnReady = false
            vm.sendMessage(heldPrompt)
            vm.abort()
            runCurrent()
            backend.turnReady = true
            backend.events.emit(OpenCodeEvent.SessionStatusChanged("s1", "busy"))
            runCurrent()
            assertFalse(heldPromptCall in backend.calls)
            assertEquals(heldPrompt, vm.uiState.value.unconfirmedSteer?.text)
        }

    @Test
    fun `one shot steering preserves queue preference and manual stop works`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(supportsSteering = true, abortsBeforeInterrupt = true))
            val vm = ChatViewModel(backend, initialSendBehavior = "queue")
            advanceUntilIdle()
            vm.sendMessage("first")
            runCurrent()
            vm.sendWithBehavior("now", SendBehavior.STEER)
            runCurrent()
            vm.sendMessage(queuedPromptText)
            assertEquals(1, vm.uiState.value.queuedMessages.size)
            assertEquals(listOf(firstPromptCall, "prompt:now"), backend.calls)
            vm.cancelQueuedMessage(vm.uiState.value.queuedMessages.single().id)
            vm.abort()
            runCurrent()
            assertTrue(abortCall in backend.calls)
            assertFalse(vm.uiState.value.isRunning)
        }

    @Test
    fun `unknown delivery keeps the run alive and restores input only on request`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(supportsSteering = true))
            val vm = ChatViewModel(backend, initialSendBehavior = steerMode)
            advanceUntilIdle()
            vm.sendMessage("first")
            runCurrent()
            backend.failSend = true
            vm.sendMessage("keep this")
            runCurrent()
            assertTrue(vm.uiState.value.isRunning)
            val pending = requireNotNull(vm.uiState.value.unconfirmedSteer)
            vm.resolveUnconfirmedSteer(pending.id, restore = true)
            assertEquals("keep this", vm.uiState.value.editDraft)
            assertNull(vm.uiState.value.unconfirmedSteer)
            assertEquals(listOf(firstPromptCall), backend.calls)
            vm.abort()
            runCurrent()
        }

    @Test
    fun `unsupported steering falls back to queue while auto preserves the original behavior`() {
        val legacy = RuntimeCapabilities(abortsBeforeInterrupt = true)
        assertEquals(SendBehavior.INTERRUPT, resolveSendBehavior("auto", legacy))
        assertEquals(SendBehavior.QUEUE, resolveSendBehavior(steerMode, legacy))
        assertEquals(SendBehavior.QUEUE, resolveSendBehavior("auto", RuntimeCapabilities(forcesQueue = true), SendBehavior.INTERRUPT))
        assertEquals(SendBehavior.INTERRUPT, resolveSendBehavior("interrupt", RuntimeCapabilities(supportsSteering = true)))
    }

    @Test
    fun `failed session creation cannot restore a previous chat attachment into the active chat`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities())
            val vm = ChatViewModel(backend)
            advanceUntilIdle()
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            backend.beforeCreate = { gate.await() }
            vm.addAttachment(PromptAttachment("previous.png", "image/png", "data:image/png;base64,Yg=="))
            vm.sendMessage("")
            runCurrent()
            vm.openSession(otherSessionId)
            runCurrent()
            gate.completeExceptionally(IllegalStateException("session creation failed"))
            runCurrent()
            assertEquals(otherSessionId, vm.uiState.value.sessionId)
            assertTrue(vm.uiState.value.attachments.isEmpty())
            assertNull(vm.uiState.value.error)
        }

    @Test
    fun `card replies start a turn then steer without sending or clearing composer attachments`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(supportsSteering = true, abortsBeforeInterrupt = true))
            val vm = ChatViewModel(backend, initialSendBehavior = "interrupt")
            advanceUntilIdle()
            vm.openSession("s1")
            advanceUntilIdle()
            val photo = PromptAttachment("draft.png", "image/png", "data:image/png;base64,YQ==")
            vm.addAttachment(photo)
            assertFalse(vm.sendAsyncReply("other", "stale"))
            assertTrue(vm.sendAsyncReply("s1", "Table"))
            runCurrent()
            assertEquals(listOf(photo), vm.uiState.value.attachments)
            assertTrue(vm.sendAsyncReply("s1", "List"))
            runCurrent()
            assertEquals(listOf("prompt:Table", "prompt:List"), backend.calls)
            assertTrue(backend.sentPrompts.all { it.first == "s1" && it.second.attachments.isEmpty() })
            assertEquals(listOf(photo), vm.uiState.value.attachments)
            assertEquals(1, vm.uiState.value.messages.count { it.steered })
            vm.abort()
            runCurrent()
        }

    @Test
    fun `a slow send consumes only its own attachments`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(supportsSteering = true))
            val vm = ChatViewModel(backend)
            advanceUntilIdle()
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            backend.waitBeforeSend = { gate.await() }
            val photo = PromptAttachment("first.png", "image/png", "data:image/png;base64,YQ==")
            vm.addAttachment(photo)
            vm.sendMessage("")
            runCurrent()
            assertTrue(vm.uiState.value.attachments.isEmpty())
            val next = photo.copy(filename = "next.png")
            vm.addAttachment(next)
            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf(next), vm.uiState.value.attachments)
            vm.abort()
            runCurrent()
        }

    @Test
    fun `stop cancels in-flight and waiting steers before they can wake the agent`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities(supportsSteering = true))
            val vm = ChatViewModel(backend, initialSendBehavior = "auto")
            advanceUntilIdle()
            vm.sendMessage("first")
            runCurrent()
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            backend.waitBeforeSend = { gate.await() }
            vm.sendMessage("slow")
            vm.sendMessage("waiting")
            runCurrent()
            vm.abort()
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf(firstPromptCall, abortCall), backend.calls)
            assertFalse(vm.uiState.value.isRunning)
        }

    private val rateLimitMessage = "HTTP 429 Too Many Requests"
    private val fakeTargetId = "fake-runtime-target"
    private val zenProvider = "zen"
    private val backupA = "backup-a"
    private val backupB = "backup-b"
    private val apiErrorName = "APIError"

    private fun backupKey(modelId: String) = backupModelKey(fakeTargetId, zenProvider, modelId)

    /** A chat on a runtime target whose first message "Hello" has been sent, with [keys] as its backup models (#1081). */
    private fun TestScope.chatWithBackups(
        keys: List<String>,
        catalogue: RuntimeModelCatalogue? = null,
    ): Pair<FakeRuntimeTargetBackend, ChatViewModel> {
        val backend = FakeRuntimeTargetBackend(RuntimeCapabilities())
        val viewModel = ChatViewModel(backend, backend.events, runtimeCatalogue = { catalogue })
        advanceUntilIdle()
        viewModel.setBackupModels(keys)
        viewModel.sendMessage("Hello")
        advanceUntilIdle()
        return backend to viewModel
    }

    @Test
    fun `a rate limit sends the request again to the next backup model once the failed turn ends`() =
        runTest(dispatcher) {
            val (backend, viewModel) = chatWithBackups(listOf(backupKey(backupA)))

            backend.events.emit(OpenCodeEvent.SessionError("s1", rateLimitMessage, name = apiErrorName))
            runCurrent()
            // The failed turn's own idle has not come yet: a send now would be ended by it.
            assertEquals(1, backend.sentPrompts.size)

            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertEquals(2, backend.sentPrompts.size)
            val retry = backend.sentPrompts.last().second
            assertEquals("Hello", retry.text)
            assertEquals(zenProvider, retry.providerId)
            assertEquals(backupA, retry.modelId)
            assertNull(viewModel.uiState.value.error)
            assertEquals("$zenProvider/$backupA", viewModel.uiState.value.backupModelSwitch?.to)
            assertEquals(1, viewModel.uiState.value.messages.count { it.isUser })
            assertFalse(viewModel.uiState.value.showBackupModelHint)
        }

    @Test
    fun `each backup model is tried once for a request and the error shows when they run out`() =
        runTest(dispatcher) {
            val (backend, viewModel) = chatWithBackups(listOf(backupKey(backupA), backupKey(backupB)))

            repeat(2) {
                backend.events.emit(OpenCodeEvent.SessionError("s1", rateLimitMessage, name = apiErrorName))
                backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
                advanceUntilIdle()
            }
            backend.events.emit(OpenCodeEvent.SessionError("s1", rateLimitMessage, name = apiErrorName))
            advanceUntilIdle()

            assertEquals(listOf(null, backupA, backupB), backend.sentPrompts.map { it.second.modelId })
            assertEquals(rateLimitMessage, viewModel.uiState.value.error)
        }

    @Test
    fun `without backup models a rate limit shows its error and nothing is sent again`() =
        runTest(dispatcher) {
            val (backend, viewModel) = chatWithBackups(emptyList())

            backend.events.emit(OpenCodeEvent.SessionError("s1", rateLimitMessage, name = apiErrorName))
            advanceUntilIdle()

            assertEquals(1, backend.sentPrompts.size)
            assertEquals(rateLimitMessage, viewModel.uiState.value.error)
            // The rate-limit card then says how a backup model is added.
            assertTrue(viewModel.uiState.value.showBackupModelHint)
        }

    @Test
    fun `a backup model listed for another runtime is not used`() =
        runTest(dispatcher) {
            val (backend, viewModel) = chatWithBackups(listOf(backupModelKey("other-runtime", zenProvider, backupA)))

            backend.events.emit(OpenCodeEvent.SessionError("s1", rateLimitMessage, name = apiErrorName))
            advanceUntilIdle()

            assertEquals(1, backend.sentPrompts.size)
            assertEquals(rateLimitMessage, viewModel.uiState.value.error)
        }

    /**
     * Once the reply showed text or ran a tool, sending the same request again could do that work a
     * second time, so the rate limit is shown instead (#1081).
     */
    @Test
    fun `a reply that already showed text or ran a tool is not sent again`() =
        runTest(dispatcher) {
            val progress =
                listOf(
                    OpenCodeEvent.MessagePartDelta("s1", "m-assistant", "m-text", "text", "Looking"),
                    OpenCodeEvent.MessagePartUpdated(
                        OpenCodePart(id = "t1", sessionId = "s1", messageId = "m-assistant", type = "tool", tool = "bash", callID = "t1"),
                    ),
                )
            progress.forEach { event ->
                val (backend, viewModel) = chatWithBackups(listOf(backupKey(backupA)))

                backend.events.emit(event)
                backend.events.emit(OpenCodeEvent.SessionError("s1", rateLimitMessage, name = apiErrorName))
                backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
                advanceUntilIdle()

                assertEquals(event.toString(), 1, backend.sentPrompts.size)
                assertEquals(event.toString(), rateLimitMessage, viewModel.uiState.value.error)
            }
        }

    @Test
    fun `a backup send still waiting for the failed turn to end is dropped when the user stops`() =
        runTest(dispatcher) {
            val (backend, viewModel) = chatWithBackups(listOf(backupKey(backupA)))

            backend.events.emit(OpenCodeEvent.SessionError("s1", rateLimitMessage, name = apiErrorName))
            runCurrent()
            viewModel.abort()
            advanceUntilIdle()

            assertEquals(1, backend.sentPrompts.size)
        }

    /** Some runtimes send two idle signals for one ended turn; the second must not end the backup reply. */
    @Test
    fun `a second idle from the failed turn does not end the backup reply`() =
        runTest(dispatcher) {
            val (backend, viewModel) = chatWithBackups(listOf(backupKey(backupA)))

            backend.events.emit(OpenCodeEvent.SessionError("s1", rateLimitMessage, name = apiErrorName))
            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            runCurrent()
            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertEquals(listOf(null, backupA), backend.sentPrompts.map { it.second.modelId })
            assertTrue(viewModel.uiState.value.isRunning)
        }

    @Test
    fun `leaving the chat drops a waiting backup send and its notice`() =
        runTest(dispatcher) {
            val (backend, viewModel) = chatWithBackups(listOf(backupKey(backupA)))

            backend.events.emit(OpenCodeEvent.SessionError("s1", rateLimitMessage, name = apiErrorName))
            runCurrent()
            viewModel.newSession()
            advanceUntilIdle()

            assertEquals(1, backend.sentPrompts.size)
            assertNull(viewModel.uiState.value.backupModelSwitch)
        }

    private val freeQuotaRetry = RunRetry(attempt = 1, message = "AI.Error: Free usage limit reached")

    /** OpenCode retries an exhausted free allowance itself, so no turn error ever comes (#1084). */
    @Test
    fun `a provider retry on the free allowance moves the request to the backup model`() =
        runTest(dispatcher) {
            val (backend, viewModel) = chatWithBackups(listOf(backupKey(backupA)))

            backend.events.emit(OpenCodeEvent.SessionStatusChanged("s1", "retry", freeQuotaRetry))
            runCurrent()
            assertTrue(backend.calls.contains(abortCall))
            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertEquals(listOf(null, backupA), backend.sentPrompts.map { it.second.modelId })
            assertEquals("$zenProvider/$backupA", viewModel.uiState.value.backupModelSwitch?.to)
        }

    @Test
    fun `further provider retries while the backup send waits do not skip a backup`() =
        runTest(dispatcher) {
            val (backend, _) = chatWithBackups(listOf(backupKey(backupA), backupKey(backupB)))

            repeat(3) { attempt ->
                backend.events.emit(OpenCodeEvent.SessionStatusChanged("s1", "retry", freeQuotaRetry.copy(attempt = attempt + 1)))
            }
            runCurrent()
            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertEquals(1, backend.calls.count { it == abortCall })
            assertEquals(listOf(null, backupA), backend.sentPrompts.map { it.second.modelId })
        }

    @Test
    fun `without backup models a provider retry keeps the run and shows why it waits`() =
        runTest(dispatcher) {
            val (backend, viewModel) = chatWithBackups(emptyList())

            backend.events.emit(OpenCodeEvent.SessionStatusChanged("s1", "retry", freeQuotaRetry))
            advanceUntilIdle()

            assertFalse(backend.calls.contains(abortCall))
            assertEquals(1, backend.sentPrompts.size)
            assertEquals(freeQuotaRetry, viewModel.uiState.value.retry)
            assertTrue(viewModel.uiState.value.isRunning)
        }

    @Test
    fun `text that the stopped run still shows before its stop lands cancels the backup send`() =
        runTest(dispatcher) {
            val (backend, viewModel) = chatWithBackups(listOf(backupKey(backupA)))

            backend.events.emit(OpenCodeEvent.SessionStatusChanged("s1", "retry", freeQuotaRetry))
            runCurrent()
            backend.events.emit(OpenCodeEvent.MessagePartDelta("s1", "m-assistant", "m-text", "text", "Looking"))
            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertEquals(1, backend.sentPrompts.size)
            assertNull(viewModel.uiState.value.backupModelSwitch)
        }

    /** Returning to a chat mid-retry showed plain thinking until the next attempt, which can be minutes away. */
    @Test
    fun `opening a chat whose run is waiting out a provider retry shows that retry at once`() =
        runTest(dispatcher) {
            val backend = FakeRuntimeTargetBackend(RuntimeCapabilities())
            val viewModel =
                ChatViewModel(
                    backend,
                    backend.events,
                    isSessionRunning = { it == "s1" },
                    sessionRetry = { id -> freeQuotaRetry.takeIf { id == "s1" } },
                )
            advanceUntilIdle()

            viewModel.openSession("s1")
            advanceUntilIdle()

            assertEquals(freeQuotaRetry, viewModel.uiState.value.retry)
        }

    @Test
    fun `a runtime that sends no idle after the error still gets the backup send`() =
        runTest(dispatcher) {
            val (backend, _) = chatWithBackups(listOf(backupKey(backupA)))

            backend.events.emit(OpenCodeEvent.SessionError("s1", rateLimitMessage, name = apiErrorName))
            advanceUntilIdle()

            assertEquals(listOf(null, backupA), backend.sentPrompts.map { it.second.modelId })
        }

    @Test
    fun `a backup model the runtime no longer offers is skipped`() =
        runTest(dispatcher) {
            val catalogue =
                RuntimeModelCatalogue(
                    runtimeId = fakeTargetId,
                    providers =
                        ProviderCatalog(
                            all = listOf(OpenCodeProvider(zenProvider, models = mapOf(backupB to OpenCodeModel(backupB)))),
                            connected = listOf(zenProvider),
                        ),
                    isRefreshing = false,
                )
            val (backend, _) = chatWithBackups(listOf(backupKey(backupA), backupKey(backupB)), catalogue)

            backend.events.emit(OpenCodeEvent.SessionError("s1", rateLimitMessage, name = apiErrorName))
            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()

            assertEquals(listOf(null, backupB), backend.sentPrompts.map { it.second.modelId })
        }

    @Test
    fun `stopping while a backup send is waiting clears the switch notice and does not retry`() =
        runTest(dispatcher) {
            val (backend, viewModel) = chatWithBackups(listOf(backupKey(backupA)))

            backend.events.emit(OpenCodeEvent.SessionError("s1", rateLimitMessage, name = apiErrorName))
            runCurrent()
            assertEquals("$zenProvider/$backupA", viewModel.uiState.value.backupModelSwitch?.to)

            viewModel.abort()
            backend.events.emit(OpenCodeEvent.SessionError("s1", rateLimitMessage, name = apiErrorName))
            advanceUntilIdle()

            assertEquals(1, backend.sentPrompts.size)
            assertNull(viewModel.uiState.value.backupModelSwitch)
            assertFalse(viewModel.uiState.value.isRunning)
        }

    @Test
    fun `a rate limit arriving after a new chat has already gone idle does not resend the finished prompt`() =
        runTest(dispatcher) {
            val (backend, viewModel) = chatWithBackups(listOf(backupKey(backupA)))

            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            backend.events.emit(OpenCodeEvent.SessionError("s1", rateLimitMessage, name = apiErrorName))
            advanceUntilIdle()

            assertEquals(1, backend.sentPrompts.size)
            assertEquals(rateLimitMessage, viewModel.uiState.value.error)
            assertNull(viewModel.uiState.value.backupModelSwitch)
        }

    @Test
    fun `a duplicate rate limit while waiting for settle does not reset the settle timer`() =
        runTest(dispatcher) {
            val (backend, _) = chatWithBackups(listOf(backupKey(backupA)))

            backend.events.emit(OpenCodeEvent.SessionError("s1", rateLimitMessage, name = apiErrorName))
            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            runCurrent()
            // A duplicate error for the same failed turn arrives before the 500ms settle finishes.
            backend.events.emit(OpenCodeEvent.SessionError("s1", rateLimitMessage, name = apiErrorName))
            advanceTimeBy(BACKUP_RETRY_SETTLE_MS + 1)
            runCurrent()

            assertEquals(listOf(null, backupA), backend.sentPrompts.map { it.second.modelId })
        }

    private class FakeRuntimeTargetBackend(
        override val capabilities: RuntimeCapabilities,
        private val healthy: Boolean = true,
        override val agent: LocalAgent? = null,
    ) : RuntimeTarget {
        override val id: String = "fake-runtime-target"
        override val displayName: String = "Fake runtime target"
        override val kind: BackendKind = BackendKind.LOCAL
        override val type: RuntimeType = RuntimeType.LOCAL
        override val state: StateFlow<RuntimeState> = MutableStateFlow<RuntimeState>(RuntimeState.Connected("test")).asStateFlow()
        val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 20)
        val sentPrompts = mutableListOf<Pair<String, PromptRequest>>()

        var turnReady = true

        override fun prepareSteer(
            sessionId: String,
            request: PromptRequest,
        ): (suspend () -> Unit)? = if (turnReady) super<RuntimeTarget>.prepareSteer(sessionId, request) else null

        var waitBeforeSend: suspend () -> Unit = {}
        var failSend = false

        /** Aborts and prompt sends in the order the ViewModel issued them. */
        val calls = mutableListOf<String>()

        /** What the transcript endpoint reports; defaults to nothing being persisted. */
        var transcript: List<OpenCodeMessage> = emptyList()

        val decisions = mutableListOf<McpDecision>()

        override suspend fun respondToElicitation(
            requestId: String,
            decision: McpDecision,
            answers: List<List<String>>,
        ): Boolean = decisions.add(decision)

        override suspend fun connect(): Result<OpenCodeHealth> = Result.success(OpenCodeHealth(true, "test"))

        override fun disconnect() = Unit

        override suspend fun listWorkspaces(): List<com.yugahashimoto.andcode.runtime.WorkspaceRef> = emptyList()

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(healthy, "test")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession {
            beforeCreate()
            return OpenCodeSession(id = "s1", title = title.orEmpty(), directory = directory, time = OpenCodeTime(created = 1))
        }

        var beforeCreate: suspend () -> Unit = {}

        /** When set, [listMessages] throws this instead of returning [transcript] - simulates the reload itself failing. */
        var listMessagesFailure: Throwable? = null

        var scanTranscript: List<OpenCodeMessage>? = null

        override suspend fun listMessagesForScan(sessionId: String): List<OpenCodeMessage>? = scanTranscript ?: listMessages(sessionId)

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> {
            listMessagesFailure?.let { throw it }
            return transcript
        }

        /** Message ids passed to [deleteMessage], in call order. */
        val deletedMessageIds = mutableListOf<String>()

        /** When set, [deleteMessage] throws this instead of succeeding - simulates the server refusing the delete. */
        var deleteFailure: Throwable? = null

        /** Incremented on every [deleteMessage] invocation, whether it succeeds or throws. */
        var deleteAttempts = 0

        /** What [deleteMessage] returns when it doesn't throw - simulates the server reporting `false`. */
        var deleteResult = true

        override suspend fun deleteMessage(
            sessionId: String,
            messageId: String,
        ): Boolean {
            deleteAttempts++
            deleteFailure?.let { throw it }
            deletedMessageIds += messageId
            calls += "delete:$messageId"
            return deleteResult
        }

        override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) {
            waitBeforeSend()
            check(!failSend)
            sentPrompts += sessionId to request
            calls += "prompt:${request.text}"
        }

        override suspend fun abortSession(sessionId: String): Boolean {
            calls += "abort:$sessionId"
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

    private data class PermissionRecord(
        val sessionId: String,
        val permissionId: String,
        val third: PermissionResponse,
        val remember: Boolean,
    )

    private data class CommandCall(
        val sessionId: String,
        val command: String,
        val arguments: String,
    )
}
