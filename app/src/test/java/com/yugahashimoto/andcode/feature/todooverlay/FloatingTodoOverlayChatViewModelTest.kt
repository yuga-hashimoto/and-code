package com.yugahashimoto.andcode.feature.todooverlay

import com.yugahashimoto.andcode.feature.chat.ChatViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FloatingTodoOverlayChatViewModelTest {
    private companion object {
        const val ENTRY_ID = "todo:t1"
    }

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
    fun `overlay dismissal lands in the shared dismissed todo bar state`() =
        runTest(dispatcher) {
            val dismissals = MutableStateFlow<Pair<String, Int>?>(null)
            val snapshots = mutableListOf<FloatingTodoChatSnapshot>()
            val viewModel =
                ChatViewModel(
                    backend = null,
                    publishFloatingTodoOverlay = true,
                    onFloatingTodoSnapshot = { snapshots += it },
                    floatingTodoOverlayEnabledFlow = MutableStateFlow(true),
                    floatingTodoDismissals = dismissals,
                )
            advanceUntilIdle()

            dismissals.value = ENTRY_ID to 1
            runCurrent()

            assertEquals(ENTRY_ID, viewModel.uiState.value.dismissedTodoBarId)
            assertTrue(snapshots.any { it.dismissedTodoBarId == ENTRY_ID })
        }

    @Test
    fun `nothing is published while the overlay opt-in is off`() =
        runTest(dispatcher) {
            val snapshots = mutableListOf<FloatingTodoChatSnapshot>()
            ChatViewModel(
                backend = null,
                publishFloatingTodoOverlay = true,
                onFloatingTodoSnapshot = { snapshots += it },
                floatingTodoOverlayEnabledFlow = MutableStateFlow(false),
            )
            advanceUntilIdle()

            assertTrue(snapshots.isEmpty())
        }

    @Test
    fun `no snapshot is published while publishing is off`() =
        runTest(dispatcher) {
            val snapshots = mutableListOf<FloatingTodoChatSnapshot>()
            ChatViewModel(
                backend = null,
                onFloatingTodoSnapshot = { snapshots += it },
            )
            advanceUntilIdle()

            assertTrue(snapshots.isEmpty())
        }
}
