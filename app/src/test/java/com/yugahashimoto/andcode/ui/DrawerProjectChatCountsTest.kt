package com.yugahashimoto.andcode.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class DrawerProjectChatCountsTest {
    @Test
    fun `chat counts are per project and leave out chats with no project`() {
        val sessions =
            listOf(
                chat("a", "/workspace/app"),
                chat("b", "/workspace/app/.worktree/fix"),
                chat("c", "/workspace/api"),
                chat("d", null),
            )

        assertEquals(mapOf("/workspace/app" to 2, "/workspace/api" to 1), chatCountsByProject(sessions))
    }

    @Test
    fun `a chat whose project id has no path here still counts under its folder`() {
        val sessions =
            listOf(
                chat("a", "/workspace/app"),
                DrawerRecentSession(
                    id = "b",
                    title = "b",
                    relativeTime = "",
                    directory = "/workspace/app",
                    runtimeId = "opencode",
                    projectId = "p-app",
                ),
            )

        assertEquals(mapOf("/workspace/app" to 2), chatCountsByProject(sessions))
    }

    private fun chat(
        id: String,
        directory: String?,
    ) = DrawerRecentSession(id = id, title = id, relativeTime = "", directory = directory)
}
