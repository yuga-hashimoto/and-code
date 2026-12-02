package com.yugahashimoto.andcode.feature.search

import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.data.repository.MessageSearchRepository
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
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
}
