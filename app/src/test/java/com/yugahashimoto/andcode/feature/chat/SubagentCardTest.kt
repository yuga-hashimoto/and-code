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
import com.yugahashimoto.andcode.runtime.local.ClaudeStreamJsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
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
class SubagentCardTest {
    private val dispatcher = StandardTestDispatcher()
    private val json = Json { ignoreUnknownKeys = true }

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

        val meta = part.subagent as? SubagentMeta.CodexActivity
        assertNotNull(meta)
        assertEquals("helper_alpha", meta!!.agentName)
        assertEquals("/root/helper_alpha", meta.agentPath)
        assertEquals("started", meta.kind)
        assertEquals(SubagentState.STARTED, meta.state)
        assertEquals("gpt-5.4", meta.model)
        assertEquals("low", meta.reasoningEffort)
        assertEquals("thread-child-1", meta.targetThreadId)
        assertTrue(meta.canOpen)
    }

    @Test
    fun `parseSubagentMeta falls back to legacy raw input JSON for older Codex transcripts`() {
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
            parseSubagentMeta(
                partId = "call-legacy-1",
                toolName = CODEX_SUBAGENT_ACTIVITY_TOOL,
                state = mapOf("status" to JsonPrimitive("completed"), "input" to rawActivity),
            ) as SubagentMeta.CodexActivity

        assertEquals("helper_beta", activity.agentName)
        assertEquals(SubagentState.FINISHED, activity.state)
        assertEquals("thread-child-2", activity.targetThreadId)
        assertEquals("gpt-5.4 · high", formatSubagentModelLine(activity.model, activity.reasoningEffort))

        val rawCollab =
            buildJsonObject {
                put("type", JsonPrimitive("collabAgentToolCall"))
                put("tool", JsonPrimitive("wait"))
                put("status", JsonPrimitive("completed"))
                put("receiverThreadIds", JsonArray(listOf(JsonPrimitive("thread-child-2"))))
            }
        val collab =
            parseSubagentMeta(
                partId = "call-legacy-2",
                toolName = CODEX_COLLAB_AGENT_TOOL,
                state = mapOf("status" to JsonPrimitive("completed"), "input" to rawCollab),
            ) as SubagentMeta.CodexCollabCall

        assertEquals(SubagentCollabAction.WAIT, collab.action)
        assertEquals(SubagentState.FINISHED, collab.state)
        assertEquals("thread-child-2", collab.targetThreadId)
    }

    @Test
    fun `subagentActivityState maps all Codex 0_172 SubAgentActivityKind values`() {
        assertEquals(SubagentState.STARTED, subagentActivityState("started"))
        assertEquals(SubagentState.STARTED, subagentActivityState("interacted"))
        assertEquals(SubagentState.FINISHED, subagentActivityState("completed"))
        assertEquals(SubagentState.FAILED, subagentActivityState("interrupted"))
    }

    @Test
    fun `parseCollabAction maps all Codex 0_172 CollabAgentTool values`() {
        assertEquals(SubagentCollabAction.SPAWN, parseCollabAction("spawnAgent"))
        assertEquals(SubagentCollabAction.SEND_INPUT, parseCollabAction("sendInput"))
        assertEquals(SubagentCollabAction.SEND_MESSAGE, parseCollabAction("sendMessage"))
        assertEquals(SubagentCollabAction.FOLLOWUP_TASK, parseCollabAction("followupTask"))
        assertEquals(SubagentCollabAction.RESUME, parseCollabAction("resumeAgent"))
        assertEquals(SubagentCollabAction.WAIT, parseCollabAction("wait"))
        assertEquals(SubagentCollabAction.CLOSE, parseCollabAction("closeAgent"))
        assertEquals(SubagentCollabAction.INTERRUPT, parseCollabAction("interruptAgent"))
        assertEquals(SubagentCollabAction.LIST, parseCollabAction("listAgents"))
        assertEquals(SubagentCollabAction.UNKNOWN, parseCollabAction("futureAction"))
    }

    @Test
    fun `collabCallState maps all Codex 0_172 CollabAgentToolCallStatus values`() {
        assertEquals(SubagentState.STARTED, collabCallState("inProgress"))
        assertEquals(SubagentState.FINISHED, collabCallState("completed"))
        assertEquals(SubagentState.FAILED, collabCallState("failed"))
        assertEquals(SubagentState.FAILED, collabCallState("interrupted"))
        assertEquals(SubagentState.FAILED, collabCallState("error"))
    }

    @Test
    fun `parseSubagentMeta treats settled error status as failed even when rawStatus is inProgress`() {
        val settled =
            parseSubagentMeta(
                partId = "call-settled-1",
                toolName = CODEX_COLLAB_AGENT_TOOL,
                state =
                    mapOf(
                        "status" to JsonPrimitive("error"),
                        "collabTool" to JsonPrimitive("spawnAgent"),
                        "rawStatus" to JsonPrimitive("inProgress"),
                        "receiverThreadIds" to JsonArray(listOf(JsonPrimitive("thread-child-3"))),
                    ),
            ) as SubagentMeta.CodexCollabCall

        assertEquals(SubagentCollabAction.SPAWN, settled.action)
        assertEquals(SubagentState.FAILED, settled.state)
        assertEquals("thread-child-3", settled.targetThreadId)

        val legacySettled =
            parseSubagentMeta(
                partId = "call-settled-2",
                toolName = CODEX_COLLAB_AGENT_TOOL,
                state =
                    mapOf(
                        "status" to JsonPrimitive("error"),
                        "input" to
                            buildJsonObject {
                                put("type", JsonPrimitive("collabAgentToolCall"))
                                put("tool", JsonPrimitive("wait"))
                                put("status", JsonPrimitive("inProgress"))
                            },
                    ),
            ) as SubagentMeta.CodexCollabCall

        assertEquals(SubagentCollabAction.WAIT, legacySettled.action)
        assertEquals(SubagentState.FAILED, legacySettled.state)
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
    fun `a hung history load times out into the error state instead of spinning forever`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.listMessagesDelayMillis = 120_000L
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("slow-1", title = "Slow")
            assertTrue(viewModel.uiState.value.isLoadingHistory)

            advanceUntilIdle()

            val state = viewModel.uiState.value
            assertFalse(state.isLoadingHistory)
            assertTrue(state.historyLoadFailed)
            assertEquals(
                "Loading the chat history took too long. Check the connection and try again.",
                state.error,
            )
        }

    @Test
    fun `a history load that fails after switching chats does not clobber the new chat`() =
        runTest(dispatcher) {
            val messageB =
                OpenCodeMessage(
                    info = OpenCodeMessageInfo("m-b", "b", "assistant", OpenCodeTime(10, 10)),
                    parts = listOf(OpenCodePart("p-b", "b", "m-b", "text", text = "Hi B")),
                )
            val backend = FakeBackend(messagesBySession = mapOf("b" to listOf(messageB)))
            backend.listMessagesDelayMillis = 5_000L
            backend.failingSessions += "a"
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("a", title = "A")
            viewModel.openSession("b", title = "B")
            advanceUntilIdle()

            val state = viewModel.uiState.value
            assertEquals("b", state.sessionId)
            assertFalse(state.isLoadingHistory)
            assertFalse(state.historyLoadFailed)
            assertNull(state.error)
            assertEquals(listOf("Hi B"), state.messages.map { it.text })
        }

    @Test
    fun `retryHistoryLoad re-runs the failed history load`() =
        runTest(dispatcher) {
            val message =
                OpenCodeMessage(
                    info = OpenCodeMessageInfo("m-1", "s1", "assistant", OpenCodeTime(10, 10)),
                    parts = listOf(OpenCodePart("p-1", "s1", "m-1", "text", text = "Recovered")),
                )
            val backend = FakeBackend(messagesBySession = mapOf("s1" to listOf(message)))
            backend.failingSessions += "s1"
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("s1", title = "Retry me")
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.historyLoadFailed)

            backend.failingSessions.clear()
            viewModel.retryHistoryLoad()
            advanceUntilIdle()

            val state = viewModel.uiState.value
            assertEquals("s1", state.sessionId)
            assertEquals("Retry me", state.sessionTitle)
            assertFalse(state.isLoadingHistory)
            assertFalse(state.historyLoadFailed)
            assertNull(state.error)
            assertEquals(listOf("Recovered"), state.messages.map { it.text })
        }

    @Test
    fun `starting a new chat forgets the failed load so retryHistoryLoad is a no-op`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.failingSessions += "s1"
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("s1", title = "Retry me")
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.historyLoadFailed)

            viewModel.newSession()
            backend.failingSessions.clear()
            viewModel.retryHistoryLoad()
            advanceUntilIdle()

            val state = viewModel.uiState.value
            assertNull(state.sessionId)
            assertFalse(state.isLoadingHistory)
            assertFalse(state.historyLoadFailed)
            assertTrue(state.messages.isEmpty())
        }

    @Test
    fun `Codex and Claude subagent tools classify under ToolCategory SUBAGENT`() {
        assertEquals(ToolCategory.SUBAGENT, CODEX_SUBAGENT_ACTIVITY_TOOL.toToolCategory())
        assertEquals(ToolCategory.SUBAGENT, CODEX_COLLAB_AGENT_TOOL.toToolCategory())
        assertEquals(ToolCategory.SUBAGENT, "Task".toToolCategory())
        assertEquals(ToolCategory.SUBAGENT, "Agent".toToolCategory())
    }

    @Test
    fun `opening a Codex subagent thread enters read-only mode and returning restores the parent`() =
        runTest(dispatcher) {
            val childMessage =
                OpenCodeMessage(
                    info = OpenCodeMessageInfo("m-child", "child-1", "assistant", OpenCodeTime(10, 10)),
                    parts = listOf(OpenCodePart("p-child", "child-1", "m-child", "text", text = "Hi!")),
                )
            val parentMessage =
                OpenCodeMessage(
                    info = OpenCodeMessageInfo("m-parent", "parent-1", "assistant", OpenCodeTime(5, 5)),
                    parts = listOf(OpenCodePart("p-parent", "parent-1", "m-parent", "text", text = "Parent")),
                )
            val backend =
                FakeBackend(
                    messagesBySession =
                        mapOf(
                            "parent-1" to listOf(parentMessage),
                            "child-1" to listOf(childMessage),
                        ),
                )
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

    @Test
    fun `toChatPart parses Claude Task and Agent subagent runs with child parts`() {
        val childTool =
            OpenCodePart(
                id = "toolu-child-1",
                sessionId = "s1",
                messageId = "sub-msg-1",
                type = "tool",
                tool = "Read",
                callID = "toolu-child-1",
                state =
                    mapOf(
                        "status" to JsonPrimitive("running"),
                        "input" to buildJsonObject { put("file_path", JsonPrimitive("calc.py")) },
                    ),
            )
        val encodedChildren = JsonArray(listOf(json.encodeToJsonElement(OpenCodePart.serializer(), childTool)))
        val part =
            OpenCodePart(
                id = "toolu-task-1",
                sessionId = "s1",
                messageId = "m-1",
                type = "tool",
                tool = "Task",
                callID = "toolu-task-1",
                state =
                    mapOf(
                        "status" to JsonPrimitive("running"),
                        "input" to
                            buildJsonObject {
                                put("subagent_type", JsonPrimitive("Explore"))
                                put("description", JsonPrimitive("Count lines in calc.py"))
                                put("prompt", JsonPrimitive("Read calc.py and count its lines."))
                                put("model", JsonPrimitive("claude-sonnet-5"))
                            },
                        ClaudeStreamJsonParser.SUBAGENT_PARTS_STATE_KEY to encodedChildren,
                        ClaudeStreamJsonParser.SUBAGENT_AGENT_ID_STATE_KEY to JsonPrimitive("agent-xyz"),
                    ),
            ).toChatPart("m-1") as ChatPart.Tool

        val meta = part.subagent as? SubagentMeta.ClaudeRun
        assertNotNull(meta)
        assertEquals("toolu-task-1", meta!!.callId)
        assertEquals("Explore", meta.subagentType)
        assertEquals("Count lines in calc.py", meta.description)
        assertEquals("Read calc.py and count its lines.", meta.prompt)
        assertEquals("claude-sonnet-5", meta.model)
        assertEquals("agent-xyz", meta.agentId)
        assertEquals(SubagentState.STARTED, meta.state)
        assertEquals(1, meta.tools.size)
        assertEquals("Read", meta.runningTool?.name)
        assertTrue(meta.canOpen)
    }

    @Test
    fun `OpenCode's lowercase task tool is not taken for a Claude subagent`() {
        val part =
            OpenCodePart(
                id = "oc-task-1",
                sessionId = "s1",
                messageId = "m-1",
                type = "tool",
                tool = "task",
                callID = "oc-task-1",
                state =
                    mapOf(
                        "status" to JsonPrimitive("completed"),
                        "input" to buildJsonObject { put("description", JsonPrimitive("Explore the repo")) },
                        "output" to JsonPrimitive("<task_result>done</task_result>"),
                    ),
            ).toChatPart("m-1") as ChatPart.Tool

        assertNull(part.subagent)
    }

    @Test
    fun `groupConversationTimeline surfaces Claude subagents inline and keeps Codex subagents in Activity`() {
        val claudeRun =
            SubagentMeta.ClaudeRun(
                callId = "toolu-1",
                subagentType = "Explore",
                description = "List tests",
                prompt = "List test names",
                state = SubagentState.FINISHED,
                resultPreview = "test_add, test_sub",
            )
        val codexActivity =
            SubagentMeta.CodexActivity(
                agentName = "helper_alpha",
                agentPath = "/root/helper_alpha",
                kind = "completed",
                state = SubagentState.FINISHED,
                model = "gpt-5.4",
                reasoningEffort = "low",
                targetThreadId = "thread-1",
            )
        val messages =
            listOf(
                ChatMessage(
                    id = "m1",
                    isUser = false,
                    parts =
                        listOf(
                            ChatPart.Tool("t-read", "Read", ToolStatus.COMPLETED, title = "calc.py"),
                            ChatPart.Tool("toolu-1", "Task", ToolStatus.COMPLETED, subagent = claudeRun),
                            ChatPart.Tool("codex-1", CODEX_SUBAGENT_ACTIVITY_TOOL, ToolStatus.COMPLETED, subagent = codexActivity),
                            ChatPart.Text("m1-text", "Done."),
                        ),
                ),
            )

        val entries = groupConversationTimeline(messages)
        assertEquals(4, entries.size)
        assertTrue(entries[0] is TimelineEntry.Activity)
        assertTrue(entries[1] is TimelineEntry.Subagent)
        assertEquals("toolu-1", (entries[1] as TimelineEntry.Subagent).meta.callId)
        assertTrue(entries[2] is TimelineEntry.Activity)
        assertTrue(entries[3] is TimelineEntry.Body)
    }

    @Test
    fun `openSubagent for ClaudeRun enters read-only mode, updates live, and returns to parent`() =
        runTest(dispatcher) {
            val parentMessage =
                OpenCodeMessage(
                    info = OpenCodeMessageInfo("m-parent", "s1", "assistant", OpenCodeTime(1, 1)),
                    parts = listOf(OpenCodePart("p-parent", "s1", "m-parent", "text", text = "Starting subagent")),
                )
            val backend = FakeBackend(messagesBySession = mapOf("s1" to listOf(parentMessage)))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("s1", title = "Main Claude chat")
            advanceUntilIdle()

            val initialRun =
                SubagentMeta.ClaudeRun(
                    callId = "toolu-task-1",
                    subagentType = "Explore",
                    description = "Count lines in calc.py",
                    prompt = "Count lines in calc.py",
                    state = SubagentState.STARTED,
                )
            viewModel.openSubagent(initialRun)

            val opened = viewModel.uiState.value
            assertTrue(opened.isReadOnly)
            assertTrue(opened.isRunning)
            assertEquals("s1", opened.parentSession?.id)
            assertEquals("Main Claude chat", opened.parentSession?.title)
            assertEquals("Count lines in calc.py", opened.sessionTitle)
            assertEquals(1, opened.messages.size)
            assertTrue(opened.messages.first().isUser)

            // Unrelated parent delta must not overwrite the subagent conversation.
            backend.events.emit(OpenCodeEvent.MessagePartDelta("s1", "m-parent", "m-parent-text", "text", " noise"))
            advanceUntilIdle()
            assertEquals(1, viewModel.uiState.value.messages.size)

            // Live update to the matching Task tool part updates the subagent conversation in place.
            val completedPart =
                OpenCodePart(
                    id = "toolu-task-1",
                    sessionId = "s1",
                    messageId = "m-parent",
                    type = "tool",
                    tool = "Task",
                    callID = "toolu-task-1",
                    state =
                        mapOf(
                            "status" to JsonPrimitive("completed"),
                            "input" to
                                buildJsonObject {
                                    put("subagent_type", JsonPrimitive("Explore"))
                                    put("description", JsonPrimitive("Count lines in calc.py"))
                                    put("prompt", JsonPrimitive("Count lines in calc.py"))
                                },
                            "output" to JsonPrimitive("calc.py has 42 lines."),
                        ),
                )
            backend.events.emit(OpenCodeEvent.MessagePartUpdated(completedPart))
            advanceUntilIdle()

            val updated = viewModel.uiState.value
            assertFalse(updated.isRunning)
            assertEquals(2, updated.messages.size)
            assertEquals("calc.py has 42 lines.", updated.messages.last().text)

            // Sending is blocked while viewing a Claude subagent.
            viewModel.sendMessage("Nope")
            viewModel.sendSlashCommand("clear", "")
            advanceUntilIdle()
            assertTrue(backend.sentPrompts.isEmpty())
            assertTrue(backend.executedCommands.isEmpty())

            // Returning restores the parent chat cleanly.
            viewModel.openParentSession()
            advanceUntilIdle()
            val restored = viewModel.uiState.value
            assertFalse(restored.isReadOnly)
            assertNull(restored.parentSession)
            assertEquals("s1", restored.sessionId)
            assertEquals(listOf("Starting subagent"), restored.messages.map { it.text })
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
    fun `returning from a subagent keeps the parent running when its turn has not ended`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.openSession("s1", title = "Main Claude chat")
            advanceUntilIdle()
            viewModel.sendMessage("Run two subagents")
            advanceUntilIdle()
            assertTrue(viewModel.uiState.value.isRunning)

            viewModel.openSubagent(finishedRun())
            assertFalse(viewModel.uiState.value.isRunning)

            viewModel.openParentSession()
            advanceUntilIdle()
            assertTrue("the parent's turn is still going", viewModel.uiState.value.isRunning)
        }

    @Test
    fun `a parent turn that ends while a subagent is open sends the queued prompt on return`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = ChatViewModel(backend, initialSendBehavior = "queue")
            advanceUntilIdle()
            viewModel.openSession("s1", title = "Main Claude chat")
            advanceUntilIdle()
            viewModel.sendMessage("Run two subagents")
            advanceUntilIdle()
            viewModel.sendMessage("Then summarize")
            advanceUntilIdle()
            assertEquals(1, backend.sentPrompts.size)

            viewModel.openSubagent(finishedRun())
            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            advanceUntilIdle()
            // Held back: the read-only view must not send, nor drop, the queued prompt.
            assertEquals(1, backend.sentPrompts.size)

            viewModel.openParentSession()
            advanceUntilIdle()
            assertEquals(2, backend.sentPrompts.size)
            assertTrue(backend.sentPrompts.last().second.toString().contains("Then summarize"))
        }

    private fun finishedRun() =
        SubagentMeta.ClaudeRun(
            callId = "toolu-task-1",
            subagentType = "Explore",
            description = "Count lines in calc.py",
            prompt = "Count lines in calc.py",
            state = SubagentState.FINISHED,
        )

    private class FakeBackend(
        private val messagesBySession: Map<String, List<OpenCodeMessage>> = emptyMap(),
    ) : OpenCodeBackend {
        override val id: String = "fake-subagent"
        override val displayName: String = "Agent"
        override val kind: BackendKind = BackendKind.LOCAL
        val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 20)
        val sentPrompts = mutableListOf<Pair<String, PromptRequest>>()
        val executedCommands = mutableListOf<Triple<String, String, String>>()

        /** Simulated `listMessages` latency/failures for history-load tests; unset by default. */
        var listMessagesDelayMillis: Long = 0L
        val failingSessions = mutableSetOf<String>()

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

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> {
            if (listMessagesDelayMillis > 0) delay(listMessagesDelayMillis)
            if (sessionId in failingSessions) throw IllegalStateException("boom-$sessionId")
            return messagesBySession[sessionId].orEmpty()
        }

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
