package com.yugahashimoto.andcode.feature.search

import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.data.repository.MessageSearchRepository
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MessageSearchViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    // No runtimes: chats are found by title only, which is all these tests need.
    private val repository =
        MessageSearchRepository(targets = { emptyList() }, ioDispatcher = dispatcher, matchDispatcher = dispatcher)

    private fun chat(
        id: String,
        title: String,
        parentId: String? = null,
    ) = RuntimeSessionRef("local", null, OpenCodeSession(id = id, title = title, parentId = parentId))

    @Test
    fun `typing waits for a pause and clears the previous results at once`() =
        runTest(dispatcher) {
            val viewModel =
                MessageSearchViewModel(repository, activeChats = { listOf(chat("a", "Gradle build")) })

            viewModel.setQuery("gradle")
            advanceUntilIdle()
            assertEquals(listOf("a"), viewModel.state.value.hits.map { it.ref.session.id })

            viewModel.setQuery("build")
            assertTrue(viewModel.state.value.hits.isEmpty())
            assertTrue(viewModel.state.value.searching)
            advanceTimeBy(MessageSearchViewModel.DEBOUNCE_MILLIS / 2)
            // Still waiting for the pause: nothing has been searched yet.
            assertTrue(viewModel.state.value.hits.isEmpty())
            assertTrue(viewModel.state.value.searching)

            advanceUntilIdle()
            assertEquals(listOf("a"), viewModel.state.value.hits.map { it.ref.session.id })
            assertTrue(!viewModel.state.value.searching)
        }

    @Test
    fun `subagent chats are never searched on their own`() =
        runTest(dispatcher) {
            val viewModel =
                MessageSearchViewModel(
                    repository,
                    activeChats = { listOf(chat("a", "Fix login"), chat("sub", "Fix login helper", parentId = "a")) },
                    initialQuery = "login",
                )
            advanceUntilIdle()
            assertEquals(listOf("a"), viewModel.state.value.hits.map { it.ref.session.id })
        }

    @Test
    fun `archived chats are searched only while the toggle is on`() =
        runTest(dispatcher) {
            val viewModel =
                MessageSearchViewModel(
                    repository,
                    activeChats = { listOf(chat("a", "Gradle build")) },
                    archivedChats = { listOf(chat("old", "Gradle cache")) },
                    initialQuery = "gradle",
                )
            advanceUntilIdle()
            assertEquals(setOf("a"), hitIds(viewModel))

            viewModel.setIncludeArchived(true)
            advanceUntilIdle()
            assertTrue(viewModel.state.value.includeArchived)
            assertEquals(setOf("a", "old"), hitIds(viewModel))

            viewModel.setIncludeArchived(false)
            advanceUntilIdle()
            assertEquals(setOf("a"), hitIds(viewModel))
        }

    @Test
    fun `the archived list is read once per toggle, even while typing during the read`() =
        runTest(dispatcher) {
            var reads = 0
            val viewModel =
                MessageSearchViewModel(
                    repository,
                    activeChats = { emptyList() },
                    archivedChats = {
                        reads++
                        delay(1_000)
                        listOf(chat("old", "Gradle build"))
                    },
                    initialQuery = "gradle",
                )
            viewModel.setIncludeArchived(true)
            advanceTimeBy(500)
            // A new query while the archived list is still being read waits for that read.
            viewModel.setQuery("build")
            advanceUntilIdle()
            viewModel.setQuery("gradle build")
            advanceUntilIdle()
            assertEquals(1, reads)
            assertEquals(setOf("old"), hitIds(viewModel))

            // Turning it off and on again reads the archive afresh.
            viewModel.setIncludeArchived(false)
            viewModel.setIncludeArchived(true)
            advanceUntilIdle()
            assertEquals(2, reads)
        }

    @Test
    fun `a chat in both lists is searched once, and archived subagent chats not at all`() =
        runTest(dispatcher) {
            val viewModel =
                MessageSearchViewModel(
                    repository,
                    activeChats = { listOf(chat("a", "Fix login")) },
                    archivedChats = { listOf(chat("a", "Fix login"), chat("sub", "Fix login helper", parentId = "x")) },
                    initialQuery = "login",
                )
            viewModel.setIncludeArchived(true)
            advanceUntilIdle()
            assertEquals(listOf("a"), viewModel.state.value.hits.map { it.ref.session.id })
        }

    @Test
    fun `turning the toggle on with no query reads nothing until there is one`() =
        runTest(dispatcher) {
            var reads = 0
            val viewModel =
                MessageSearchViewModel(
                    repository,
                    activeChats = { emptyList() },
                    archivedChats = {
                        reads++
                        listOf(chat("old", "Gradle build"))
                    },
                )
            viewModel.setIncludeArchived(true)
            advanceUntilIdle()
            assertEquals(0, reads)

            viewModel.setQuery("gradle")
            advanceUntilIdle()
            assertEquals(1, reads)
            assertEquals(setOf("old"), hitIds(viewModel))
        }

    @Test
    fun `turning the toggle off during the read stops it and searches the active chats alone`() =
        runTest(dispatcher) {
            var finished = false
            val viewModel =
                MessageSearchViewModel(
                    repository,
                    activeChats = { listOf(chat("a", "Gradle build")) },
                    archivedChats = {
                        delay(1_000)
                        finished = true
                        listOf(chat("old", "Gradle cache"))
                    },
                    initialQuery = "gradle",
                )
            viewModel.setIncludeArchived(true)
            advanceTimeBy(500)
            viewModel.setIncludeArchived(false)
            advanceUntilIdle()

            assertFalse(finished)
            assertEquals(setOf("a"), hitIds(viewModel))
            assertFalse(viewModel.state.value.searching)
        }

    @Test
    fun `an archive that cannot be read still searches the active chats`() =
        runTest(dispatcher) {
            // A plain failure, and a cancellation from inside the read (a timeout) that is not the
            // toggle being turned off.
            listOf(IllegalStateException("offline"), CancellationException("timed out")).forEach { failure ->
                val viewModel =
                    MessageSearchViewModel(
                        repository,
                        activeChats = { listOf(chat("a", "Gradle build")) },
                        archivedChats = { throw failure },
                        initialQuery = "gradle",
                    )
                viewModel.setIncludeArchived(true)
                advanceUntilIdle()
                assertEquals(setOf("a"), hitIds(viewModel))
                assertFalse(viewModel.state.value.searching)
            }
        }

    private fun hitIds(viewModel: MessageSearchViewModel) = viewModel.state.value.hits.map { it.ref.session.id }.toSet()
}
