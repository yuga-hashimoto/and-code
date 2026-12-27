package com.yugahashimoto.andcode.ui

import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import org.junit.Assert.assertEquals
import org.junit.Test

class DrawerSubchatTest {
    private fun row(
        id: String,
        running: Boolean = false,
    ) = DrawerRecentSession(id = id, title = id, relativeTime = "", isActive = running)

    private fun ref(
        id: String,
        parentId: String? = null,
        runtimeId: String = "local",
    ) = RuntimeSessionRef(
        runtimeId = runtimeId,
        agent = null,
        session = OpenCodeSession(id = id, title = id, parentId = parentId, time = OpenCodeTime(created = 1)),
    )

    @Test
    fun `sub-chats show under their chat while it is open or while they run`() {
        val parent = row("parent").copy(subchats = listOf(row("done"), row("running", running = true)))

        assertEquals(listOf("running"), visibleSubchats(parent, "other").map { it.id })
        assertEquals(listOf("done", "running"), visibleSubchats(parent, "parent").map { it.id })
        assertEquals(listOf("done", "running"), visibleSubchats(parent, "done").map { it.id })
    }

    @Test
    fun `the folded row counts every sub-chat, not only the running ones drawn`() {
        val subchats = List(83) { index -> row("sub-$index", running = index < 3) }
        val parent = row("parent").copy(subchats = subchats)

        assertEquals(3, visibleSubchats(parent, "other").size)
        assertEquals(83 to 3, subchatGroupCounts(parent))
    }

    @Test
    fun `a chat carries the sub-chats of its own runtime that are not being removed`() {
        val rows =
            drawerRecentSessions(
                allSessions =
                    listOf(
                        ref("parent"),
                        ref("child", parentId = "parent"),
                        ref("removed", parentId = "parent"),
                        ref("elsewhere", parentId = "parent", runtimeId = "remote"),
                    ),
                activeSessionIds = setOf("child"),
                completedSessionIds = emptySet(),
                pinnedSessionIds = emptySet(),
                pendingRemoval = setOf("removed"),
                timeLabel = { "" },
            )

        assertEquals(listOf("parent"), rows.map { it.id })
        assertEquals(listOf("child"), rows.single().subchats.map { it.id })
        assertEquals(true, rows.single().subchats.single().isActive)
    }
}
