package com.yugahashimoto.andcode.feature.archive

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ArchiveViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `lists every runtime's archive newest first, by archive time else last activity`() =
        runTest(dispatcher) {
            val mac = FakeTarget("mac", archived(session("old", archived = 100), session("codex", updated = 300)))
            val phone = FakeTarget("phone", archived(session("new", archived = 200)))

            val listing = listArchivedChats(listOf(mac, phone))

            assertEquals(listOf("codex", "new", "old"), listing.map { it.session.id })
            assertEquals(listOf("mac", "phone", "mac"), listing.map { it.runtimeId })
        }

    @Test
    fun `a runtime that cannot be read adds no chats and does not empty the list`() =
        runTest(dispatcher) {
            val down = FakeTarget("down", archived(session("lost"))).apply { listFails = true }
            val up = FakeTarget("up", archived(session("kept")))

            val chats = listArchivedChats(listOf(down, up))

            assertEquals(listOf("kept"), chats.map { it.session.id })
        }

    @Test
    fun `the same id on two runtimes is two chats`() =
        runTest(dispatcher) {
            val listing = listArchivedChats(listOf(FakeTarget("a", archived(session("x"))), FakeTarget("b", archived(session("x")))))

            assertEquals(setOf("a/x", "b/x"), listing.map { it.key }.toSet())
        }

    @Test
    fun `each chat goes to its own runtime and reports why it failed`() =
        runTest(dispatcher) {
            val v1 = FakeTarget("v1", archived(session("legacy"))).apply { unarchiveUnsupported = true }
            val claude = FakeTarget("claude", archived(session("ok"), session("broken"))).apply { failingIds += "broken" }
            val chats =
                listOf(
                    ArchivedChat("v1", null, session("legacy")),
                    ArchivedChat("claude", null, session("ok")),
                    ArchivedChat("claude", null, session("broken")),
                    ArchivedChat("gone", null, session("orphan")),
                )

            val results =
                runOnOwners(listOf(v1, claude), chats) { target, chat ->
                    target.unarchiveSession(chat.session.id)
                    true
                }.associateBy { it.chat.session.id }

            assertNull(results.getValue("ok").failure)
            assertEquals(ArchiveFailure.UNSUPPORTED, results.getValue("legacy").failure)
            assertEquals(ArchiveFailure.ERROR, results.getValue("broken").failure)
            assertEquals("restore failed", results.getValue("broken").errorMessage)
            assertEquals(ArchiveFailure.ERROR, results.getValue("orphan").failure)
            assertNull(results.getValue("orphan").errorMessage)
            assertEquals(listOf("ok"), claude.restoredIds)
            assertEquals(emptyList<String>(), v1.restoredIds)
        }

    @Test
    fun `a delete the runtime did not do is reported as an error`() =
        runTest(dispatcher) {
            val target = FakeTarget("mac", archived(session("a")))

            val results =
                runOnOwners(listOf(target), listOf(ArchivedChat("mac", null, session("missing")))) { t, chat ->
                    t.deleteSession(chat.session.id)
                }

            assertEquals(ArchiveFailure.ERROR, results.single().failure)
            assertNull(results.single().errorMessage)
        }

    @Test
    fun `restoring drops only the restored chats and hands them on`() =
        runTest(dispatcher) {
            val target = FakeTarget("mac", archived(session("a", archived = 2), session("b", archived = 1))).apply { failingIds += "b" }
            val restored = mutableListOf<String>()
            val viewModel = ArchiveViewModel({ listOf(target) }, onRestored = { restored += it.map { c -> c.session.id } }, onDeleted = {})
            advanceUntilIdle()
            assertFalse(viewModel.state.value.loading)

            viewModel.restore(viewModel.state.value.chats)
            advanceUntilIdle()

            val state = viewModel.state.value
            assertEquals(listOf("b"), state.chats.map { it.session.id })
            assertEquals(listOf("a"), restored)
            assertFalse(state.busy)
            assertEquals(ArchiveOutcome(ArchiveAction.RESTORE, 1, 1, ArchiveFailure.ERROR, "restore failed"), state.outcome)

            viewModel.consumeOutcome()
            assertNull(viewModel.state.value.outcome)
        }

    @Test
    fun `deleting forever removes the chats and reports them`() =
        runTest(dispatcher) {
            val target = FakeTarget("mac", archived(session("a"), session("b")))
            val deleted = mutableListOf<String>()
            val viewModel = ArchiveViewModel({ listOf(target) }, onRestored = {}, onDeleted = { deleted += it.map { c -> c.session.id } })
            advanceUntilIdle()

            viewModel.deleteForever(viewModel.state.value.chats)
            advanceUntilIdle()

            assertEquals(emptyList<ArchivedChat>(), viewModel.state.value.chats)
            assertEquals(listOf("a", "b"), deleted.sorted())
            assertEquals(listOf("a", "b"), target.deletedIds.sorted())
            assertEquals(ArchiveOutcome(ArchiveAction.DELETE, 2, 0), viewModel.state.value.outcome)
        }

    @Test
    fun `a second action while one runs is ignored`() =
        runTest(dispatcher) {
            val target = FakeTarget("mac", archived(session("a")))
            val viewModel = ArchiveViewModel({ listOf(target) }, onRestored = {}, onDeleted = {})
            advanceUntilIdle()
            val chats = viewModel.state.value.chats

            viewModel.deleteForever(chats)
            viewModel.restore(chats)
            advanceUntilIdle()

            assertEquals(listOf("a"), target.deletedIds)
            assertEquals(emptyList<String>(), target.restoredIds)
        }

    @Test
    fun `search matches every word in the title or the project folder`() {
        val chats =
            listOf(
                ArchivedChat("mac", null, session("1", title = "Fix login bug", directory = "/workspace/web-app")),
                ArchivedChat("mac", null, session("2", title = "Write docs", directory = "/workspace/api")),
            )

        assertEquals(listOf("1"), filterArchivedChats(chats, "  LOGIN  web ").map { it.session.id })
        assertEquals(listOf("2"), filterArchivedChats(chats, "api").map { it.session.id })
        assertEquals(chats, filterArchivedChats(chats, " "))
    }

    @Test
    fun `the project name is the drawer's folder, none for the bare workspace`() {
        assertEquals("web-app", archivedProjectName(ArchivedChat("mac", null, session("1", directory = "/workspace/web-app/"))))
        assertNull(archivedProjectName(ArchivedChat("mac", null, session("2", directory = "/workspace"))))
        assertNull(archivedProjectName(ArchivedChat("mac", null, session("3"))))
    }

    private fun archived(vararg sessions: OpenCodeSession) = sessions.toList()

    private fun session(
        id: String,
        archived: Long? = null,
        updated: Long? = null,
        title: String = id,
        directory: String? = null,
    ) = OpenCodeSession(
        id = id,
        title = title,
        directory = directory,
        time = OpenCodeTime(created = 0L, updated = updated, archived = archived),
    )

    private class FakeTarget(
        override val id: String,
        private val archived: List<OpenCodeSession>,
    ) : RuntimeTarget {
        override val type: RuntimeType = RuntimeType.LOCAL
        override val displayName: String = id
        override val kind: BackendKind = BackendKind.LOCAL
        override val state = MutableStateFlow<RuntimeState>(RuntimeState.Disconnected)

        var listFails = false
        var unarchiveUnsupported = false
        val failingIds = mutableSetOf<String>()
        val restoredIds = mutableListOf<String>()
        val deletedIds = mutableListOf<String>()

        override suspend fun listArchivedSessions(directory: String?): List<OpenCodeSession> {
            if (listFails) error("unreachable")
            return archived
        }

        override suspend fun unarchiveSession(sessionId: String): OpenCodeSession {
            if (unarchiveUnsupported) throw UnsupportedOperationException("legacy API")
            if (sessionId in failingIds) error("restore failed")
            restoredIds += sessionId
            return archived.first { it.id == sessionId }
        }

        override suspend fun deleteSession(sessionId: String): Boolean {
            if (archived.none { it.id == sessionId }) return false
            deletedIds += sessionId
            return true
        }

        override suspend fun connect(): Result<OpenCodeHealth> = Result.success(OpenCodeHealth(true, "1.0"))

        override fun disconnect() = Unit

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, "1.0")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = error("unused")

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = emptyList()

        override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun listWorkspaces(): List<WorkspaceRef> = emptyList()

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) = Unit

        override suspend fun abortSession(sessionId: String): Boolean = true

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ): Boolean = true

        override fun events(): Flow<OpenCodeEvent> = emptyFlow()
    }
}
