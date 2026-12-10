package com.yugahashimoto.andcode.data.repository

import com.yugahashimoto.andcode.core.api.GitHubApiClient
import com.yugahashimoto.andcode.core.api.PullRequestRef
import com.yugahashimoto.andcode.core.api.PullRequestState
import com.yugahashimoto.andcode.core.api.PullRequestStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

private const val AWAIT_TIMEOUT_MS = 5_000L
private const val NO_REQUEST_WAIT_MS = 500L

class PullRequestStatusRepositoryTest {
    private lateinit var server: MockWebServer
    private val ref = PullRequestRef("yuga-hashimoto", "and-code", 170)
    private var now = 1_000L
    private var metered = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.shutdown()
    }

    @Test
    fun `fetches a linked pull request and reports its state and diff size`() {
        server.enqueue(pullResponse(state = "closed", merged = true, additions = 604, deletions = 92))
        val repository = repository()

        val status =
            runBlocking {
                repository.track(listOf(ref))
                awaitStatus(repository)
            }

        assertEquals(PullRequestState.MERGED, status.state)
        assertEquals(604, status.additions)
        assertEquals(92, status.deletions)
        assertEquals(ref, status.ref)
    }

    @Test
    fun `sends the stored token so private pull requests resolve`() {
        server.enqueue(pullResponse())
        val repository = repository(token = "gho_secret")

        runBlocking {
            repository.track(listOf(ref))
            awaitStatus(repository)
        }

        val request = server.takeRequest(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        assertEquals("/repos/yuga-hashimoto/and-code/pulls/170", request?.path)
        assertEquals("Bearer gho_secret", request?.getHeader("Authorization"))
    }

    @Test
    fun `does not refetch a pull request whose state is still fresh`() {
        server.enqueue(pullResponse())
        val repository = repository()

        runBlocking {
            repository.track(listOf(ref))
            awaitStatus(repository)
            now += 30_000L
            repository.track(listOf(ref))
        }

        assertEquals(1, server.requestCount)
    }

    @Test
    fun `refetches once the state has gone stale`() {
        server.enqueue(pullResponse(draft = true))
        server.enqueue(pullResponse(state = "closed", merged = true))
        val repository = repository()

        val merged =
            runBlocking {
                repository.track(listOf(ref))
                assertEquals(PullRequestState.DRAFT, awaitStatus(repository).state)
                now += 61_000L
                repository.track(listOf(ref))
                withTimeout(AWAIT_TIMEOUT_MS) {
                    repository.statuses.first { it[ref.key]?.state == PullRequestState.MERGED }
                }
            }

        assertEquals(PullRequestState.MERGED, merged[ref.key]?.state)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `an open pull request is refetched only every five minutes on a metered network`() {
        server.enqueue(pullResponse())
        server.enqueue(pullResponse(state = "closed", merged = true))
        metered = true
        val repository = repository()

        runBlocking {
            repository.track(listOf(ref))
            awaitStatus(repository)
            takeRequest()

            // Stale on Wi-Fi (one minute) and just short of the metered five minutes: no request.
            now += 299_000L
            repository.track(listOf(ref))
            assertNoRequest()

            now += 2_000L
            repository.track(listOf(ref))
            awaitState(repository, PullRequestState.MERGED)
        }

        assertEquals(2, server.requestCount)
    }

    @Test
    fun `a settled pull request is refetched only every thirty minutes on a metered network`() {
        server.enqueue(pullResponse(state = "closed", merged = true))
        server.enqueue(pullResponse())
        metered = true
        val repository = repository()

        runBlocking {
            repository.track(listOf(ref))
            awaitState(repository, PullRequestState.MERGED)
            takeRequest()

            // Past the Wi-Fi ten minutes for a settled pull request, short of the metered thirty.
            now += 29 * 60_000L
            repository.track(listOf(ref))
            assertNoRequest()

            now += 2 * 60_000L
            repository.track(listOf(ref))
            awaitState(repository, PullRequestState.OPEN)
        }

        assertEquals(2, server.requestCount)
    }

    @Test
    fun `leaving the metered network restores the normal refresh interval`() {
        server.enqueue(pullResponse())
        server.enqueue(pullResponse(state = "closed", merged = true))
        metered = true
        val repository = repository()

        runBlocking {
            repository.track(listOf(ref))
            awaitStatus(repository)
            metered = false
            now += 61_000L
            repository.track(listOf(ref))
            awaitState(repository, PullRequestState.MERGED)
        }

        assertEquals(2, server.requestCount)
    }

    @Test
    fun `keeps the last known state when GitHub cannot be reached`() {
        server.enqueue(pullResponse(additions = 10))
        server.enqueue(MockResponse().setResponseCode(500))
        val repository = repository()

        runBlocking {
            repository.track(listOf(ref))
            awaitStatus(repository)
            now += 61_000L
            repository.track(listOf(ref))
            server.takeRequest(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            server.takeRequest(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }

        assertEquals(10, repository.statuses.value[ref.key]?.additions)
    }

    @Test
    fun `an untracked pull request has no state`() {
        assertNull(repository().statuses.value[ref.key])
    }

    @Test
    fun `a chat's pull request is remembered and reported with its state`() =
        runBlocking {
            server.enqueue(pullResponse(state = "closed", merged = true))
            val repository = repository()

            repository.trackSession("chat-1", listOf(ref))

            val statuses =
                withTimeout(AWAIT_TIMEOUT_MS) {
                    repository.sessionStatuses.first { it["chat-1"]?.isNotEmpty() == true }
                }
            assertEquals(PullRequestState.MERGED, statuses.getValue("chat-1").single().state)
        }

    @Test
    fun `remembered chats are tracked when the repository starts`() =
        runBlocking {
            server.enqueue(pullResponse())
            val store = FakeStore(mapOf("chat-1" to listOf(ref)))
            val repository = repository(store = store)

            val statuses =
                withTimeout(AWAIT_TIMEOUT_MS) {
                    repository.sessionStatuses.first { it["chat-1"]?.isNotEmpty() == true }
                }
            assertEquals(PullRequestState.OPEN, statuses.getValue("chat-1").single().state)
        }

    @Test
    fun `an empty transcript does not erase what a chat already linked`() {
        server.enqueue(MockResponse().setResponseCode(500))
        val store = FakeStore()
        val repository = repository(store = store)

        repository.trackSession("chat-1", listOf(ref))
        repository.trackSession("chat-1", emptyList())

        assertEquals(mapOf("chat-1" to listOf(ref)), store.sessionPullRequests)
    }

    @Test
    fun `session storage round-trips`() {
        val sessions = mapOf("chat-1" to listOf(ref, PullRequestRef("o", "r", 8)), "chat-2" to listOf(ref))

        assertEquals(sessions, decodeSessionPullRequests(encodeSessionPullRequests(sessions)))
        assertEquals(emptyMap<String, List<PullRequestRef>>(), decodeSessionPullRequests("garbage"))
    }

    private suspend fun awaitStatus(repository: PullRequestStatusRepository): PullRequestStatus =
        withTimeout(AWAIT_TIMEOUT_MS) {
            repository.statuses.first { it.containsKey(ref.key) }.getValue(ref.key)
        }

    private suspend fun awaitState(
        repository: PullRequestStatusRepository,
        state: PullRequestState,
    ) = withTimeout(AWAIT_TIMEOUT_MS) {
        repository.statuses.first { it[ref.key]?.state == state }
    }

    private fun takeRequest() = assertNotNull(server.takeRequest(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS))

    /** A fetch runs on another thread, so give a wrongly started one time to reach the server. */
    private fun assertNoRequest() = assertNull(server.takeRequest(NO_REQUEST_WAIT_MS, TimeUnit.MILLISECONDS))

    private fun repository(
        token: String? = null,
        store: PullRequestSessionStore? = null,
    ) = PullRequestStatusRepository(
        api =
            GitHubApiClient(
                token = { token },
                client = OkHttpClient(),
                baseUrl = server.url("/").toString().trimEnd('/'),
            ),
        scope = scope,
        clock = { now },
        sessionStore = store,
        isMeteredNetwork = { metered },
    )

    private class FakeStore(
        initial: Map<String, List<PullRequestRef>> = emptyMap(),
    ) : PullRequestSessionStore {
        override var sessionPullRequests: Map<String, List<PullRequestRef>> = initial
    }

    private fun pullResponse(
        state: String = "open",
        draft: Boolean = false,
        merged: Boolean = false,
        mergeableState: String = "clean",
        additions: Int = 1,
        deletions: Int = 1,
    ): MockResponse =
        MockResponse().setBody(
            """
            {
              "number": 170,
              "title": "fix: stop the crash",
              "state": "$state",
              "draft": $draft,
              "merged": $merged,
              "mergeable_state": "$mergeableState",
              "additions": $additions,
              "deletions": $deletions,
              "changed_files": 12
            }
            """.trimIndent(),
        )
}
