package com.yugahashimoto.andcode.feature.todooverlay

import com.yugahashimoto.andcode.feature.chat.TodoItem
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FloatingTodoSnapshotRegistryTest {
    private companion object {
        const val ENTRY_ID = "todo:t1"
        const val OTHER_ENTRY_ID = "todo:t2"
        const val SESSION_ID = "session-1"
    }

    private fun snapshot(
        entryId: String = ENTRY_ID,
        isRunning: Boolean = true,
    ) = FloatingTodoChatSnapshot(
        sessionId = SESSION_ID,
        entryId = entryId,
        todos = listOf(TodoItem(content = "Step", status = "in_progress", priority = "medium")),
        isRunning = isRunning,
    )

    private fun visible(snapshot: FloatingTodoChatSnapshot?): FloatingTodoViewState? =
        floatingTodoViewState(
            enabled = true,
            overlayPermissionGranted = true,
            isRunning = snapshot?.isRunning ?: false,
            isAppForeground = false,
            snapshot = snapshot,
        )

    @Test
    fun `a stopped publisher published after a running one does not hide the card`() =
        runTest {
            val registry = FloatingTodoSnapshotRegistry()

            registry.publish("running", snapshot(isRunning = true))
            registry.publish("stopped", snapshot(entryId = OTHER_ENTRY_ID, isRunning = false))

            val current = registry.current.first()
            assertEquals(ENTRY_ID, current?.entryId)
            assertNotNull(visible(current))
        }

    @Test
    fun `clearing a stopped publisher keeps the running card`() =
        runTest {
            val registry = FloatingTodoSnapshotRegistry()
            registry.publish("running", snapshot(isRunning = true))
            registry.publish("stopped", snapshot(entryId = OTHER_ENTRY_ID, isRunning = false))

            registry.clear("stopped")

            val current = registry.current.first()
            assertEquals(ENTRY_ID, current?.entryId)
            assertNotNull(visible(current))
        }

    @Test
    fun `the most recently published running entry wins until it is cleared`() =
        runTest {
            val registry = FloatingTodoSnapshotRegistry()
            registry.publish("first", snapshot(entryId = ENTRY_ID))
            registry.publish("second", snapshot(entryId = OTHER_ENTRY_ID))

            assertEquals(OTHER_ENTRY_ID, registry.current.first()?.entryId)

            registry.clear("second")

            val current = registry.current.first()
            assertEquals(ENTRY_ID, current?.entryId)
            assertEquals(ENTRY_ID, visible(current)?.entryId)
        }

    @Test
    fun `nothing running means no current snapshot and no card`() =
        runTest {
            val registry = FloatingTodoSnapshotRegistry()

            assertNull(registry.current.first())
            assertNull(visible(registry.current.first()))

            registry.publish("stopped", snapshot(isRunning = false))

            assertNull(registry.current.first())
            assertNull(visible(registry.current.first()))
        }

    @Test
    fun `clearing an unknown key is a no-op`() =
        runTest {
            val registry = FloatingTodoSnapshotRegistry()
            registry.publish("running", snapshot())

            registry.clear("missing")

            val current = registry.current.first()
            assertEquals(ENTRY_ID, current?.entryId)
            assertNotNull(visible(current))
        }

    @Test
    fun `dismiss hides the card for the dismissed entry`() =
        runTest {
            val registry = FloatingTodoSnapshotRegistry()
            registry.publish("chat", snapshot())
            assertNotNull(visible(registry.current.first()))

            registry.dismiss(ENTRY_ID)

            val current = registry.current.first()
            assertEquals(ENTRY_ID, current?.dismissedTodoBarId)
            assertNull(visible(current))
        }

    @Test
    fun `dismiss marks every publisher holding the entry id`() =
        runTest {
            val registry = FloatingTodoSnapshotRegistry()
            registry.publish("first", snapshot())
            registry.publish("second", snapshot())

            registry.dismiss(ENTRY_ID)

            assertNull(visible(registry.current.first()))

            registry.clear("second")

            val remaining = registry.current.first()
            assertEquals(ENTRY_ID, remaining?.entryId)
            assertEquals(ENTRY_ID, remaining?.dismissedTodoBarId)
            assertNull(visible(remaining))
        }

    @Test
    fun `dismiss leaves a different entry id unaffected`() =
        runTest {
            val registry = FloatingTodoSnapshotRegistry()
            registry.publish("dismissed", snapshot(entryId = ENTRY_ID))
            registry.publish("other", snapshot(entryId = OTHER_ENTRY_ID))

            registry.dismiss(ENTRY_ID)

            val current = registry.current.first()
            assertEquals(OTHER_ENTRY_ID, current?.entryId)
            assertNull(current?.dismissedTodoBarId)
            assertNotNull(visible(current))
        }
}
