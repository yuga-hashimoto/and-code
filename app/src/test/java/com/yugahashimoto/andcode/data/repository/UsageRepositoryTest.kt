package com.yugahashimoto.andcode.data.repository

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeSessionTokens
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class UsageRepositoryTest {
    private fun turn(
        session: String,
        input: Long,
    ) = OpenCodeMessage(
        OpenCodeMessageInfo(
            id = "$session-$input",
            sessionId = session,
            role = "assistant",
            time = OpenCodeTime(created = 1_000),
            tokens = OpenCodeSessionTokens(input = input),
        ),
    )

    private fun ref(
        id: String,
        updated: Long = 1,
        runtimeId: String = "claude",
    ) = RuntimeSessionRef(runtimeId, null, OpenCodeSession(id = id, time = OpenCodeTime(created = 0, updated = updated)))

    private val messages =
        mapOf(
            "a" to listOf(turn("a", 10)),
            "b" to listOf(turn("b", 20), turn("b", 30)),
            "c" to listOf(turn("c", 40)),
        )
    private val chats = listOf(ref("a"), ref("b"), ref("c"))

    @Test
    fun `the last progress holds every chat`() =
        runTest {
            val target = FakeTarget("claude", messages)
            val result = UsageRepository(targets = { listOf(target) }).collect(chats).last()

            assertTrue(result.done)
            assertEquals(setOf("a", "b", "c"), result.chats.map { it.ref.session.id }.toSet())
            assertEquals(100L, result.chats.sumOf { chat -> chat.turns.sumOf { it.input } })
        }

    @Test
    fun `a chat the runtime does not hold yet has no turns and is not fetched, and a failed read is unreadable`() =
        runTest {
            val target = FakeTarget("claude", messages).apply { held = setOf("a", "b") }
            target.failFor = "b"

            val result = UsageRepository(targets = { listOf(target) }).collect(chats).last()

            val byId = result.chats.associateBy { it.ref.session.id }
            assertEquals(1, byId.getValue("a").turns.size)
            assertTrue(byId.getValue("b").unreadable)
            assertTrue(byId.getValue("c").turns.isEmpty())
            assertFalse(byId.getValue("c").unreadable)
            assertEquals(0, target.fullReads)
        }

    @Test
    fun `only a remote chat is cached, until it changes`() =
        runTest {
            val local = FakeTarget("claude", messages)
            val localRepository = UsageRepository(targets = { listOf(local) })
            localRepository.collect(chats).last()
            localRepository.collect(chats).last()
            assertEquals(6, local.reads)

            val remote = FakeTarget("claude", messages, RuntimeType.REMOTE)
            val remoteRepository = UsageRepository(targets = { listOf(remote) })
            remoteRepository.collect(chats).last()
            remoteRepository.collect(chats).last()
            assertEquals(3, remote.reads)
            remoteRepository.collect(listOf(ref("a", updated = 2))).last()
            assertEquals(4, remote.reads)
        }

    @Test
    fun `agents that report no usage are not read, and a chat whose runtime is gone is unreadable`() =
        runTest {
            val target = FakeTarget("claude", messages)
            val untracked = RuntimeSessionRef("claude", LocalAgent.ANTIGRAVITY, OpenCodeSession(id = "a"))
            val orphan = RuntimeSessionRef("gone", null, OpenCodeSession(id = "b"))

            val result = UsageRepository(targets = { listOf(target) }).collect(listOf(untracked, orphan)).last()

            val byId = result.chats.associateBy { it.ref.session.id }
            assertTrue(byId.getValue("a").untracked)
            assertTrue(byId.getValue("b").unreadable)
            assertEquals(0, target.reads)
        }

    @Test
    fun `a silent remote runtime does not stall a local chat behind it`() =
        runTest {
            // More remote chats than permits, all listed before the local one: a shared pool would
            // leave the local chat waiting on servers that never answer.
            val remote = FakeTarget("remote", messages, RuntimeType.REMOTE).apply { silent = true }
            val local = FakeTarget("local", messages)
            val repository =
                UsageRepository(
                    targets = { listOf(remote, local) },
                    parallelism = 2,
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                )
            val chats =
                listOf(
                    ref("a", runtimeId = "remote"),
                    ref("b", runtimeId = "remote"),
                    ref("c", runtimeId = "remote"),
                    ref("a", runtimeId = "local"),
                )

            val progresses = mutableListOf<UsageProgress>()
            val job = launch { repository.collect(chats).collect { progresses += it } }
            advanceUntilIdle()

            val localUsage =
                progresses
                    .flatMap { it.chats }
                    .firstOrNull { it.ref.runtimeId == "local" }
            assertTrue("the local chat should be read without waiting for the remotes", localUsage != null)
            assertEquals(10L, localUsage?.turns?.sumOf { it.input })
            job.cancel()
        }

    @Test
    fun `two non-remote runtimes together never read more than the parallelism at once`() =
        runTest {
            val probe = ConcurrencyProbe()
            val first =
                FakeTarget("first", messages).apply {
                    onScan = {
                        probe.enter()
                        delay(10)
                        probe.exit()
                    }
                }
            val second =
                FakeTarget("second", messages).apply {
                    onScan = {
                        probe.enter()
                        delay(10)
                        probe.exit()
                    }
                }
            val repository =
                UsageRepository(
                    targets = { listOf(first, second) },
                    parallelism = 2,
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                )
            val chats =
                listOf(
                    ref("a", runtimeId = "first"),
                    ref("b", runtimeId = "first"),
                    ref("c", runtimeId = "first"),
                    ref("a", runtimeId = "second"),
                    ref("b", runtimeId = "second"),
                    ref("c", runtimeId = "second"),
                )

            repository.collect(chats).last()

            assertEquals(2, probe.max)
        }

    private class ConcurrencyProbe {
        private val current = AtomicInteger()
        private val peak = AtomicInteger()

        fun enter() {
            val now = current.incrementAndGet()
            peak.accumulateAndGet(now) { left, right -> maxOf(left, right) }
        }

        fun exit() = current.decrementAndGet()

        val max: Int get() = peak.get()
    }

    private class FakeTarget(
        override val id: String,
        messages: Map<String, List<OpenCodeMessage>>,
        override val type: RuntimeType = RuntimeType.LOCAL,
    ) : RuntimeTarget {
        val messages = messages.toMutableMap()
        override val displayName: String = id
        override val kind: BackendKind = BackendKind.LOCAL
        override val state = MutableStateFlow<RuntimeState>(RuntimeState.Disconnected)

        // Reads run on several IO threads at once, so a plain counter could lose increments.
        private val readCount = AtomicInteger()
        val reads: Int get() = readCount.get()
        var failFor: String? = null

        /** Chats this target holds without fetching, like Codex; null holds every chat. */
        var held: Set<String>? = null
        private val fullReadCount = AtomicInteger()
        val fullReads: Int get() = fullReadCount.get()

        /** A remote server that never answers the scan. */
        var silent = false

        /** Runs inside a scan, so a test can watch how many reads overlap. */
        var onScan: (suspend () -> Unit)? = null

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> {
            fullReadCount.incrementAndGet()
            return messages[sessionId].orEmpty()
        }

        override suspend fun listMessagesForScan(sessionId: String): List<OpenCodeMessage>? {
            if (silent) awaitCancellation()
            if (held?.contains(sessionId) == false) return null
            readCount.incrementAndGet()
            if (sessionId == failFor) error("unreadable")
            onScan?.invoke()
            return messages[sessionId].orEmpty()
        }

        override suspend fun connect(): Result<OpenCodeHealth> = Result.success(OpenCodeHealth(true, "1.0"))

        override fun disconnect() = Unit

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, "1.0")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = error("unused")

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
