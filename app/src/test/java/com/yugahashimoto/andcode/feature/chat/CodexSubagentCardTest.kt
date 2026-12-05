package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.local.CODEX_COLLAB_AGENT_TOOL
import com.yugahashimoto.andcode.runtime.local.CODEX_SUBAGENT_ACTIVITY_TOOL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CodexSubagentCardTest {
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
    fun `toChatPart parses structured subAgentActivity metadata`() {
        val part =
            OpenCodePart(
                id = "call-1",
                sessionId = "parent-1",
                messageId = "m-1",
                type = "tool",
                tool = CODEX_SUBAGENT_ACTIVITY_TOOL,
                callID = "call-1",
                state =
                    mapOf(
                        "status" to JsonPrimitive("completed"),
                        "kind" to JsonPrimitive("started"),
                        "agentPath" to JsonPrimitive("/root/helper_alpha"),
                        "agentName" to JsonPrimitive("helper_alpha"),
                        "agentThreadId" to JsonPrimitive("thread-child-1"),
                        "model" to JsonPrimitive("gpt-5.4"),
                        "reasoningEffort" to JsonPrimitive("low"),
                    ),
            ).toChatPart("m-1") as ChatPart.Tool

        val meta = part.codexSubagent as? CodexSubagentMeta.Activity
        assertNotNull(meta)
        assertEquals("helper_alpha", meta!!.agentName)
        assertEquals("/root/helper_alpha", meta.agentPath)
        assertEquals("started", meta.kind)
        assertEquals(CodexSubagentState.STARTED, meta.state)
        assertEquals("gpt-5.4", meta.model)
        assertEquals("low", meta.reasoningEffort)
        assertEquals("thread-child-1", meta.targetThreadId)
    }

    @Test
    fun `parseCodexSubagentMeta falls back to legacy raw input JSON for older transcripts`() {
        val rawActivity =
            buildJsonObject {
                put("type", JsonPrimitive("subAgentActivity"))
                put("kind", JsonPrimitive("completed"))
                put("agentPath", JsonPrimitive("/root/helper_beta"))
                put("agentThreadId", JsonPrimitive("thread-child-2"))
                put("model", JsonPrimitive("gpt-5.4"))
                put("reasoningEffort", JsonPrimitive("high"))
            }
        val activity =
            parseCodexSubagentMeta(
                CODEX_SUBAGENT_ACTIVITY_TOOL,
                mapOf("status" to JsonPrimitive("completed"), "input" to rawActivity),
            ) as CodexSubagentMeta.Activity

        assertEquals("helper_beta", activity.agentName)
        assertEquals(CodexSubagentState.FINISHED, activity.state)
        assertEquals("thread-child-2", activity.targetThreadId)
        assertEquals("gpt-5.4 · high", formatCodexSubagentModelLine(activity.model, activity.reasoningEffort))

        val rawCollab =
            buildJsonObject {
                put("type", JsonPrimitive("collabAgentToolCall"))
                put("tool", JsonPrimitive("wait"))
                put("status", JsonPrimitive("completed"))
                put("receiverThreadIds", JsonArray(listOf(JsonPrimitive("thread-child-2"))))
            }
        val collab =
            parseCodexSubagentMeta(
                CODEX_COLLAB_AGENT_TOOL,
                mapOf("status" to JsonPrimitive("completed"), "input" to rawCollab),
            ) as CodexSubagentMeta.CollabCall

        assertEquals(CodexCollabAction.WAIT, collab.action)
        assertEquals(CodexSubagentState.FINISHED, collab.state)
        assertEquals("thread-child-2", collab.targetThreadId)
    }

    @Test
    fun `subagentActivityState maps all Codex 0_172 SubAgentActivityKind values`() {
        assertEquals(CodexSubagentState.STARTED, subagentActivityState("started"))
        assertEquals(CodexSubagentState.STARTED, subagentActivityState("interacted"))
        assertEquals(CodexSubagentState.FINISHED, subagentActivityState("completed"))
        assertEquals(CodexSubagentState.FAILED, subagentActivityState("interrupted"))
    }

    @Test
    fun `parseCollabAction maps all Codex 0_172 CollabAgentTool values`() {
        assertEquals(CodexCollabAction.SPAWN, parseCollabAction("spawnAgent"))
        assertEquals(CodexCollabAction.SEND_INPUT, parseCollabAction("sendInput"))
        assertEquals(CodexCollabAction.SEND_MESSAGE, parseCollabAction("sendMessage"))
        assertEquals(CodexCollabAction.FOLLOWUP_TASK, parseCollabAction("followupTask"))
        assertEquals(CodexCollabAction.RESUME, parseCollabAction("resumeAgent"))
        assertEquals(CodexCollabAction.WAIT, parseCollabAction("wait"))
        assertEquals(CodexCollabAction.CLOSE, parseCollabAction("closeAgent"))
        assertEquals(CodexCollabAction.INTERRUPT, parseCollabAction("interruptAgent"))
        assertEquals(CodexCollabAction.LIST, parseCollabAction("listAgents"))
        assertEquals(CodexCollabAction.UNKNOWN, parseCollabAction("futureAction"))
    }

    @Test
    fun `collabCallState maps all Codex 0_172 CollabAgentToolCallStatus values`() {
        assertEquals(CodexSubagentState.STARTED, collabCallState("inProgress"))
        assertEquals(CodexSubagentState.FINISHED, collabCallState("completed"))
        assertEquals(CodexSubagentState.FAILED, collabCallState("failed"))
        assertEquals(CodexSubagentState.FAILED, collabCallState("interrupted"))
        assertEquals(CodexSubagentState.FAILED, collabCallState("error"))
    }

    @Test
    fun `parseCodexSubagentMeta treats settled error status as failed even when rawStatus is inProgress`() {
        val settled =
            parseCodexSubagentMeta(
                CODEX_COLLAB_AGENT_TOOL,
                mapOf(
                    "status" to JsonPrimitive("error"),
                    "collabTool" to JsonPrimitive("spawnAgent"),
                    "rawStatus" to JsonPrimitive("inProgress"),
                    "receiverThreadIds" to JsonArray(listOf(JsonPrimitive("thread-child-3"))),
                ),
            ) as CodexSubagentMeta.CollabCall

        assertEquals(CodexCollabAction.SPAWN, settled.action)
        assertEquals(CodexSubagentState.FAILED, settled.state)
        assertEquals("thread-child-3", settled.targetThreadId)

        val legacySettled =
            parseCodexSubagentMeta(
                CODEX_COLLAB_AGENT_TOOL,
                mapOf(
                    "status" to JsonPrimitive("error"),
                    "input" to
                        buildJsonObject {
                            put("type", JsonPrimitive("collabAgentToolCall"))
                            put("tool", JsonPrimitive("wait"))
                            put("status", JsonPrimitive("inProgress"))
                        },
                ),
            ) as CodexSubagentMeta.CollabCall

        assertEquals(CodexCollabAction.WAIT, legacySettled.action)
        assertEquals(CodexSubagentState.FAILED, legacySettled.state)
    }

    @Test
    fun `showsChatWelcome returns false when read-only even if transcript is empty`() {
        assertTrue(showsChatWelcome(ChatUiState()))
        assertFalse(showsChatWelcome(ChatUiState(isReadOnly = true)))
    }

    @Test
    fun `sendSlashCommand is a no-op while viewing a read-only subagent thread`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("parent-1", title = "Main chat")
            advanceUntilIdle()

            viewModel.openSubagentSession("child-1", title = "helper_alpha", readOnly = true)
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.isReadOnly)

            viewModel.sendSlashCommand("review", "src")
            advanceUntilIdle()

            assertTrue(backend.executedCommands.isEmpty())
            assertTrue(backend.sentPrompts.isEmpty())
            assertTrue(viewModel.uiState.value.messages.isEmpty())
            assertFalse(viewModel.uiState.value.isRunning)
        }

    @Test
    fun `a queued prompt is kept, not dropped, while a read-only subagent thread is open`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend, initialSendBehavior = "queue")
            advanceUntilIdle()
            viewModel.openSession("parent-1", title = "Main chat")
            advanceUntilIdle()
            viewModel.sendMessage("Spawn a helper")
            advanceUntilIdle()
            viewModel.sendMessage("Then summarize")
            advanceUntilIdle()
            assertEquals(1, backend.sentPrompts.size)

            viewModel.openSubagentSession("child-1", title = "helper_alpha", readOnly = true)
            advanceUntilIdle()
            backend.events.emit(OpenCodeEvent.SessionIdle("child-1"))
            advanceUntilIdle()
            assertEquals(1, backend.sentPrompts.size)

            viewModel.openParentSession()
            advanceUntilIdle()
            backend.events.emit(OpenCodeEvent.SessionIdle("parent-1"))
            advanceUntilIdle()
            assertEquals(2, backend.sentPrompts.size)
            assertTrue(backend.sentPrompts.last().second.toString().contains("Then summarize"))
        }

    @Test
    fun `Codex subagent tools classify under ToolCategory SUBAGENT`() {
        assertEquals(ToolCategory.SUBAGENT, CODEX_SUBAGENT_ACTIVITY_TOOL.toToolCategory())
        assertEquals(ToolCategory.SUBAGENT, CODEX_COLLAB_AGENT_TOOL.toToolCategory())
    }

    @Test
    fun `opening a Codex subagent thread is read-only and returning restores the parent chat`() =
        runTest(dispatcher) {
            val childMessage =
                OpenCodeMessage(
                    info = OpenCodeMessageInfo(id = "child-m1", sessionId = "child-1", role = "assistant", time = OpenCodeTime(1, 2)),
                    parts =
                        listOf(
                            OpenCodePart(id = "child-p1", sessionId = "child-1", messageId = "child-m1", type = "text", text = "Hi!"),
                        ),
                )
            val backend = FakeBackend(messagesBySession = mapOf("child-1" to listOf(childMessage)))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("parent-1", title = "Main chat")
            advanceUntilIdle()
            assertFalse(viewModel.uiState.value.isReadOnly)

            viewModel.openSubagentSession("child-1", title = "helper_alpha", readOnly = true)
            advanceUntilIdle()

            val subagentState = viewModel.uiState.value
            assertEquals("child-1", subagentState.sessionId)
            assertEquals("helper_alpha", subagentState.sessionTitle)
            assertEquals("parent-1", subagentState.parentSession?.id)
            assertTrue(subagentState.isReadOnly)
            assertEquals(listOf("Hi!"), subagentState.messages.map { it.text })

            // Sending is blocked while viewing a read-only subagent transcript.
            viewModel.sendMessage("Should not be sent")
            advanceUntilIdle()
            assertTrue(backend.sentPrompts.isEmpty())

            viewModel.openParentSession()
            advanceUntilIdle()

            val parentState = viewModel.uiState.value
            assertEquals("parent-1", parentState.sessionId)
            assertNull(parentState.parentSession)
            assertFalse(parentState.isReadOnly)
        }

    private class FakeBackend(
        private val messagesBySession: Map<String, List<OpenCodeMessage>> = emptyMap(),
    ) : OpenCodeBackend {
        override val id: String = "fake-codex"
        override val displayName: String = "Codex"
        override val kind: BackendKind = BackendKind.LOCAL
        val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 20)
        val sentPrompts = mutableListOf<Pair<String, PromptRequest>>()
        val executedCommands = mutableListOf<Triple<String, String, String>>()

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, "test")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun session(sessionId: String): OpenCodeSession =
            OpenCodeSession(
                id = sessionId,
                directory = null,
                title = sessionId,
                time = OpenCodeTime(created = 1),
            )

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession =
            OpenCodeSession(
                id = "created-1",
                directory = directory,
                title = title.orEmpty(),
                time = OpenCodeTime(created = 1),
            )

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = messagesBySession[sessionId].orEmpty()

        override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) {
            sentPrompts += sessionId to request
        }

        override suspend fun executeCommand(
            sessionId: String,
            command: String,
            arguments: String,
        ) {
            executedCommands += Triple(sessionId, command, arguments)
        }

        override suspend fun abortSession(sessionId: String): Boolean = true

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ): Boolean = true

        override suspend fun answerQuestion(
            requestId: String,
            answers: List<List<String>>,
            directory: String?,
        ): Boolean = true

        override suspend fun rejectQuestion(
            requestId: String,
            directory: String?,
        ): Boolean = true

        override suspend fun pendingQuestions(directory: String?): List<QuestionRequest> = emptyList()

        override fun events(): Flow<OpenCodeEvent> = events
    }
}
