package com.yugahashimoto.andcode.feature.todooverlay

import androidx.lifecycle.ViewModel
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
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
                    onFloatingTodoSnapshot = { _, snapshot -> snapshots += snapshot },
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
                onFloatingTodoSnapshot = { _, snapshot -> snapshots += snapshot },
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
                onFloatingTodoSnapshot = { _, snapshot -> snapshots += snapshot },
            )
            advanceUntilIdle()

            assertTrue(snapshots.isEmpty())
        }

    @Test
    fun `each view model publishes under one key and the keys differ across view models`() =
        runTest(dispatcher) {
            val firstKeys = mutableListOf<String>()
            val firstDismissals = MutableStateFlow<Pair<String, Int>?>(null)
            ChatViewModel(
                backend = null,
                publishFloatingTodoOverlay = true,
                onFloatingTodoSnapshot = { key, _ -> firstKeys += key },
                floatingTodoOverlayEnabledFlow = MutableStateFlow(true),
                floatingTodoDismissals = firstDismissals,
            )
            advanceUntilIdle()

            firstDismissals.value = ENTRY_ID to 1
            advanceUntilIdle()

            assertTrue(firstKeys.size >= 2)
            assertEquals(1, firstKeys.toSet().size)

            val secondKeys = mutableListOf<String>()
            ChatViewModel(
                backend = null,
                publishFloatingTodoOverlay = true,
                onFloatingTodoSnapshot = { key, _ -> secondKeys += key },
                floatingTodoOverlayEnabledFlow = MutableStateFlow(true),
            )
            advanceUntilIdle()

            assertTrue(secondKeys.isNotEmpty())
            assertEquals(1, secondKeys.toSet().size)
            assertNotEquals(firstKeys.first(), secondKeys.first())
        }

    @Test
    fun `onCleared clears the key this view model published under`() =
        runTest(dispatcher) {
            val keys = mutableListOf<String>()
            val cleared = mutableListOf<String>()
            val viewModel =
                ChatViewModel(
                    backend = null,
                    publishFloatingTodoOverlay = true,
                    onFloatingTodoSnapshot = { key, _ -> keys += key },
                    onFloatingTodoClear = { key -> cleared += key },
                    floatingTodoOverlayEnabledFlow = MutableStateFlow(true),
                )
            advanceUntilIdle()
            val publishedKey = keys.first()

            val onCleared = ViewModel::class.java.getDeclaredMethod("onCleared")
            onCleared.isAccessible = true
            onCleared.invoke(viewModel)

            assertEquals(publishedKey, cleared.single())
        }

    @Test
    fun `no runtime id is published when built without a backend`() =
        runTest(dispatcher) {
            val snapshots = mutableListOf<FloatingTodoChatSnapshot>()
            ChatViewModel(
                backend = null,
                publishFloatingTodoOverlay = true,
                onFloatingTodoSnapshot = { _, snapshot -> snapshots += snapshot },
                floatingTodoOverlayEnabledFlow = MutableStateFlow(true),
            )
            advanceUntilIdle()

            assertTrue(snapshots.isNotEmpty())
            assertNull(snapshots.first().runtimeId)
        }
}
