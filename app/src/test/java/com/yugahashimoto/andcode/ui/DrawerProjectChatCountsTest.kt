package com.yugahashimoto.andcode.ui

import com.yugahashimoto.andcode.runtime.WorkspaceRef
import org.junit.Assert.assertEquals
import org.junit.Test

class DrawerProjectChatCountsTest {
    private val workspaces =
        listOf(
            workspace("/workspace"),
            workspace("/workspace/app", projectId = "p-app"),
            workspace("/workspace/api"),
        )

    @Test
    fun `chat counts are per project chip and leave out chats with no folder`() {
        val sessions =
            listOf(
                chat("a", "/workspace/app"),
                chat("b", "/workspace/app/.worktree/fix"),
                chat("c", "/workspace/api/"),
                chat("d", null),
            )

        assertEquals(mapOf("/workspace/app" to 2, "/workspace/api" to 1), chatCountsByWorkspace(sessions, workspaces))
    }

    @Test
    fun `a chat started in a subfolder counts under its project and a root counts only its own chats`() {
        val sessions =
            listOf(
                chat("a", "/workspace/api/server"),
                chat("b", "/workspace"),
                chat("c", "/workspace/other"),
            )

        assertEquals(mapOf("/workspace/api" to 1, "/workspace" to 1), chatCountsByWorkspace(sessions, workspaces))
    }

    @Test
    fun `a chat counts under the chip of its project even from another folder`() {
        val sessions =
            listOf(
                chat("a", "/tmp/elsewhere").copy(projectId = "p-app"),
                chat("b", "/workspace/app").copy(projectId = "p-gone"),
            )

        assertEquals(mapOf("/workspace/app" to 2), chatCountsByWorkspace(sessions, workspaces))
    }

    @Test
    fun `app state folders are never counted`() {
        assertEquals(emptyMap<String, Int>(), chatCountsByWorkspace(listOf(chat("a", "/workspace/.andcode/terminal")), workspaces))
    }

    private fun workspace(
        path: String,
        projectId: String? = null,
    ) = WorkspaceRef(id = path, name = path.substringAfterLast('/'), path = path, projectId = projectId)

    private fun chat(
        id: String,
        directory: String?,
    ) = DrawerRecentSession(id = id, title = id, relativeTime = "", directory = directory)
}
