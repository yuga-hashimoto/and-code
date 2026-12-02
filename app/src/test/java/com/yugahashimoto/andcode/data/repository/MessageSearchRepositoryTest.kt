package com.yugahashimoto.andcode.data.repository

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
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class MessageSearchRepositoryTest {
    private val target =
        FakeTarget(
            "claude",
            mapOf(
                "a" to
                    listOf(
                        message("a", "user", "How do I fix the gradle build?"),
                        message("a", "assistant", "Run ./gradlew clean first."),
                    ),
                "b" to
                    listOf(
                        message("b", "user", "Write a README"),
                        message("b", "assistant", "Here is a README for the Gradle plugin."),
                    ),
                "c" to listOf(message("c", "user", "Unrelated question")),
            ),
        )
    private val chats =
        listOf(
            ref("a", "Build problems", updated = 3),
            ref("b", "Docs", updated = 2),
            ref("c", "Gradle notes", updated = 1),
        )

    @Test
    fun `finds chats by message text and title, title matches first`() =
        runTest {
            val repository = MessageSearchRepository(targets = { listOf(target) })

            val result = repository.search("gradle", chats).last()

            assertTrue(result.done)
            assertEquals(listOf("c", "a", "b"), result.hits.map { it.ref.session.id })
            val a = result.hits.first { it.ref.session.id == "a" }
            assertEquals(2, a.messageMatches)
            assertEquals("gradle", a.snippet.substring(a.snippetMatchStart, a.snippetMatchStart + 6).lowercase())
        }

    @Test
    fun `a remote chat's text is read once while it is unchanged`() =
        runTest {
            val remote = FakeTarget("claude", target.messages, RuntimeType.REMOTE)
            val repository = MessageSearchRepository(targets = { listOf(remote) })

            repository.search("gradle", chats).last()
            repository.search("readme", chats).last()
            assertEquals(3, remote.reads)

            repository.search("readme", listOf(ref("a", "Build problems", updated = 4))).last()
            assertEquals(4, remote.reads)
        }

    @Test
    fun `a local chat is read fresh each time, so a turn that leaves its updated time alone is still found`() =
        runTest {
            val repository = MessageSearchRepository(targets = { listOf(target) })
            assertTrue(repository.search("kotlin", chats).last().hits.isEmpty())

            target.messages["c"] = target.messages.getValue("c") + message("c", "assistant", "Use Kotlin for that.")

            assertEquals(listOf("c"), repository.search("kotlin", chats).last().hits.map { it.ref.session.id })
        }

    @Test
    fun `a chat the runtime does not hold yet is found by title only, and its history is never fetched`() =
        runTest {
            target.held = setOf("a")
            val repository = MessageSearchRepository(targets = { listOf(target) })

            val result = repository.search("gradle", chats).last()

            assertEquals(listOf("c", "a"), result.hits.map { it.ref.session.id })
            assertEquals(0, target.fullReads)
        }

    @Test
    fun `the cache keeps the most recently read chats, and forget drops one`() =
        runTest {
            val remote = FakeTarget("claude", target.messages, RuntimeType.REMOTE)
            // One chat at a time on the test's own thread, so the order chats are read in is fixed.
            val single = StandardTestDispatcher(testScheduler)
            val repository =
                MessageSearchRepository(
                    targets = { listOf(remote) },
                    parallelism = 1,
                    maxCachedChats = 2,
                    ioDispatcher = single,
                    matchDispatcher = single,
                )

            repository.search("gradle", chats).last()
            assertEquals(3, remote.reads)
            // b and c were read last, so they are kept and a is not.
            repository.search("gradle", chats.drop(1)).last()
            assertEquals(3, remote.reads)
            repository.search("gradle", chats.take(1)).last()
            assertEquals(4, remote.reads)

            repository.forget("c")
            repository.search("gradle", chats.takeLast(1)).last()
            assertEquals(5, remote.reads)
        }

    @Test
    fun `a chat that cannot be read is skipped, not fatal`() =
        runTest {
            val repository = MessageSearchRepository(targets = { listOf(target) })
            target.failFor = "b"

            val result = repository.search("readme", chats).last()

            assertTrue(result.hits.isEmpty())
            assertEquals(3, result.searched)
        }

    @Test
    fun `a silent remote runtime does not stall an on-device chat's hit`() =
        runTest {
            val remote =
                FakeTarget(
                    "remote",
                    (1..4).associate { n -> "r$n" to listOf(message("r$n", "user", "Remote text $n")) },
                    RuntimeType.REMOTE,
                )
            // The server never answers, so every read of its chats holds on to its permit.
            remote.hang = true
            val remoteChats =
                (1..4).map { n -> ref("r$n", "Remote $n", updated = n.toLong(), runtimeId = "remote") }
            // The cheap on-device chat comes last, behind more remote chats than there are permits.
            val localChat = ref("a", "Build problems", updated = 0)
            // Every read runs on the test's own thread, so the timeout below is virtual and instant.
            val single = StandardTestDispatcher(testScheduler)
            val repository =
                MessageSearchRepository(
                    targets = { listOf(remote, target) },
                    parallelism = 2,
                    ioDispatcher = single,
                    matchDispatcher = single,
                )

            // Virtual time: with the old shared pool no hit ever arrives, so this fails instead of hanging.
            val found =
                withTimeout(5_000) {
                    repository.search("gradle", remoteChats + localChat).first { progress ->
                        progress.hits.any { it.ref.runtimeId == "claude" && it.ref.session.id == "a" }
                    }
                }

            assertEquals(listOf("a"), found.hits.map { it.ref.session.id })
        }

    @Test
    fun `runtimes that are not remote share one pool of reads`() =
        runTest {
            val concurrency = ReadConcurrency()
            val first = FakeTarget("claude", target.messages, concurrency = concurrency)
            val second = FakeTarget("codex", target.messages, concurrency = concurrency)
            val both =
                listOf("claude", "codex").flatMap { runtimeId ->
                    listOf(
                        ref("a", "Build problems", updated = 3, runtimeId = runtimeId),
                        ref("b", "Docs", updated = 2, runtimeId = runtimeId),
                        ref("c", "Gradle notes", updated = 1, runtimeId = runtimeId),
                    )
                }
            // One thread, so reads overlap only as far as the shared permits allow.
            val single = StandardTestDispatcher(testScheduler)
            val repository =
                MessageSearchRepository(
                    targets = { listOf(first, second) },
                    parallelism = 2,
                    ioDispatcher = single,
                    matchDispatcher = single,
                )

            val result = repository.search("gradle", both).last()

            assertEquals(6, result.searched)
            assertEquals(6, first.reads + second.reads)
            assertTrue("more than 2 reads at once: ${concurrency.peak}", concurrency.peak <= 2)
        }

    @Test
    fun `snippet is cut around the match with ellipses`() {
        val text = "x".repeat(100) + " needle " + "y".repeat(100)
        val (snippet, start) = MessageSearchRepository.snippet(text, "NEEDLE", radius = 10)

        assertTrue(snippet.startsWith("…"))
        assertTrue(snippet.endsWith("…"))
        assertEquals("needle", snippet.substring(start, start + 6))
    }

    @Test
    fun `blank query finds nothing`() =
        runTest {
            val result = MessageSearchRepository(targets = { listOf(target) }).search("  ", chats).last()

            assertTrue(result.hits.isEmpty())
            assertEquals(0, target.reads)
        }

    private fun ref(
        id: String,
        title: String,
        updated: Long,
        runtimeId: String = "claude",
    ) = RuntimeSessionRef(
        runtimeId,
        null,
        OpenCodeSession(id = id, title = title, time = OpenCodeTime(created = 0, updated = updated)),
    )

    private fun message(
        session: String,
        role: String,
        text: String,
    ) = OpenCodeMessage(
        info = OpenCodeMessageInfo(id = "$session-$role", sessionId = session, role = role),
        parts = listOf(OpenCodePart(type = "text", text = text)),
    )

    /** Counts how many chats are being read at once, across every target that shares it. */
    private class ReadConcurrency {
        private val live = AtomicInteger()
        private val peakReads = AtomicInteger()

        val peak: Int get() = peakReads.get()

        fun enter() {
            peakReads.accumulateAndGet(live.incrementAndGet()) { seen, now -> maxOf(seen, now) }
        }

        fun exit() {
            live.decrementAndGet()
        }
    }

    private class FakeTarget(
        override val id: String,
        messages: Map<String, List<OpenCodeMessage>>,
        override val type: RuntimeType = RuntimeType.LOCAL,
        private val concurrency: ReadConcurrency? = null,
    ) : RuntimeTarget {
        val messages = messages.toMutableMap()
        override val displayName: String = id
        override val kind: BackendKind = BackendKind.LOCAL
        override val state = MutableStateFlow<RuntimeState>(RuntimeState.Disconnected)

        // Reads run on several IO threads at once, so a plain counter could lose increments.
        private val readCount = AtomicInteger()
        val reads: Int get() = readCount.get()
        var failFor: String? = null

        /** When true, a read never returns, like a server that accepts the connection but never answers. */
        var hang: Boolean = false

        /** Chats this target holds without fetching, like Codex; null holds every chat. */
        var held: Set<String>? = null
        private val fullReadCount = AtomicInteger()
        val fullReads: Int get() = fullReadCount.get()

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> {
            fullReadCount.incrementAndGet()
            return messages[sessionId].orEmpty()
        }

        override suspend fun listMessagesForScan(sessionId: String): List<OpenCodeMessage>? {
            if (held?.contains(sessionId) == false) return null
            readCount.incrementAndGet()
            if (hang) awaitCancellation()
            if (sessionId == failFor) error("unreadable")
            concurrency?.enter()
            try {
                // Let another chat's read start, so reads that are allowed to overlap do.
                yield()
                return messages[sessionId].orEmpty()
            } finally {
                concurrency?.exit()
            }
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
