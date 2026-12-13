package com.yugahashimoto.andcode.runtime

import com.yugahashimoto.andcode.core.api.OpenCodeProject
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceDiscoveryTest {
    @Test
    fun `merges current sessions and project worktrees without global root or duplicates`() {
        val result =
            mergeWorkspaceRefs(
                currentDirectory = "/root",
                sessions =
                    listOf(
                        OpenCodeSession(
                            id = "s1",
                            title = "Root",
                            directory = "/root",
                            time = OpenCodeTime(created = 1),
                        ),
                        OpenCodeSession(
                            id = "s2",
                            title = APP_NAME,
                            directory = APP,
                            time = OpenCodeTime(created = 2),
                        ),
                    ),
                projects =
                    listOf(
                        OpenCodeProject(id = GLOBAL, worktree = "/"),
                        OpenCodeProject(id = "demo", worktree = "/root/demo", name = "Demo project"),
                        OpenCodeProject(id = "duplicate", worktree = APP),
                    ),
            )

        assertEquals(
            listOf(
                WorkspaceRef("/root", "root", "/root"),
                WorkspaceRef(APP, "app", APP, projectId = "duplicate"),
                WorkspaceRef("/root/demo", "Demo project", "/root/demo", projectId = "demo"),
            ),
            result,
        )
    }

    @Test
    fun `sessions in a project worktree leaf or sibling fold into the project workspace`() {
        val result =
            mergeWorkspaceRefs(
                currentDirectory = "/workspace/app/.worktree/feat/thing",
                sessions =
                    listOf(
                        OpenCodeSession(
                            id = "leaf",
                            title = "Leaf",
                            directory = "/workspace/app/.worktree/feat/thing",
                            projectId = APP_PROJECT,
                            time = OpenCodeTime(created = 1),
                        ),
                        OpenCodeSession(
                            id = "sibling",
                            title = "Sibling",
                            directory = "/workspace/app-feat-thing",
                            projectId = APP_PROJECT,
                            time = OpenCodeTime(created = 2),
                        ),
                        OpenCodeSession(
                            id = "unregistered-leaf",
                            title = "Unregistered leaf",
                            directory = "/workspace/other/.worktree/feat/x",
                            time = OpenCodeTime(created = 3),
                        ),
                    ),
                projects =
                    listOf(
                        OpenCodeProject(id = APP_PROJECT, worktree = APP, name = APP_NAME),
                    ),
            )

        assertEquals(
            listOf(
                WorkspaceRef(APP, APP_NAME, APP, projectId = APP_PROJECT),
                WorkspaceRef("/workspace/other", "other", "/workspace/other"),
            ),
            result,
        )
    }

    @Test
    fun `global project sessions keep their own folders`() {
        val result =
            mergeWorkspaceRefs(
                currentDirectory = null,
                sessions =
                    listOf(
                        OpenCodeSession(
                            id = "alpha-chat",
                            title = "Alpha",
                            directory = ALPHA,
                            projectId = GLOBAL,
                            time = OpenCodeTime(created = 1),
                        ),
                        OpenCodeSession(
                            id = "beta-chat",
                            title = "Beta",
                            directory = BETA,
                            projectId = GLOBAL,
                            time = OpenCodeTime(created = 2),
                        ),
                    ),
                projects =
                    listOf(
                        OpenCodeProject(id = GLOBAL, worktree = "/"),
                    ),
            )

        assertEquals(
            listOf(
                WorkspaceRef(ALPHA, "alpha", ALPHA),
                WorkspaceRef(BETA, "beta", BETA),
            ),
            result,
        )
    }

    @Test
    fun `the workspace mount point does not swallow projects beneath it`() {
        val result =
            mergeWorkspaceRefs(
                currentDirectory = null,
                sessions =
                    listOf(
                        OpenCodeSession(
                            id = "app-chat",
                            title = APP_NAME,
                            directory = APP,
                            time = OpenCodeTime(created = 1),
                        ),
                    ),
                projects =
                    listOf(
                        OpenCodeProject(id = "root-project", worktree = WORKSPACE),
                        OpenCodeProject(id = APP_PROJECT, worktree = APP),
                    ),
            )

        assertEquals(
            listOf(
                WorkspaceRef(APP, "app", APP, projectId = APP_PROJECT),
                WorkspaceRef(WORKSPACE, "workspace", WORKSPACE, projectId = "root-project"),
            ),
            result,
        )
    }

    @Test
    fun `internal system directories are excluded while user projects with similar names stay`() {
        val result =
            mergeWorkspaceRefs(
                currentDirectory = "/workspace/.andcode/terminal",
                sessions =
                    listOf(
                        OpenCodeSession(
                            id = "sys-andcode",
                            title = "Andcode",
                            directory = "/workspace/.andcode",
                            time = OpenCodeTime(created = 1),
                        ),
                        OpenCodeSession(
                            id = "sys-bridge",
                            title = "Bridge",
                            directory = "/workspace/.and-code/android-bridge",
                            time = OpenCodeTime(created = 2),
                        ),
                        OpenCodeSession(
                            id = "sys-opencode",
                            title = "Opencode config",
                            directory = "/root/.config/opencode",
                            time = OpenCodeTime(created = 3),
                        ),
                        OpenCodeSession(
                            id = "sys-claude",
                            title = "Claude bridge",
                            directory = "/root/.andcode/claude-bridge",
                            time = OpenCodeTime(created = 4),
                        ),
                        OpenCodeSession(
                            id = "user-opencode",
                            title = "User OpenCode repo",
                            directory = "/workspace/opencode",
                            time = OpenCodeTime(created = 5),
                        ),
                        OpenCodeSession(
                            id = "user-terminal",
                            title = "User terminal app",
                            directory = "/workspace/terminal",
                            time = OpenCodeTime(created = 6),
                        ),
                    ),
                projects =
                    listOf(
                        OpenCodeProject(id = "p-attachments", worktree = "/workspace/.andcode-attachments"),
                        OpenCodeProject(id = "p-prompts", worktree = "/workspace/.andcode-prompts"),
                        OpenCodeProject(id = "p-codex", worktree = "/root/.codex"),
                        OpenCodeProject(id = "p-app", worktree = APP, name = APP_NAME),
                    ),
                excludeSystemPaths = true,
            )

        assertEquals(
            listOf(
                WorkspaceRef("/workspace/opencode", "opencode", "/workspace/opencode"),
                WorkspaceRef("/workspace/terminal", "terminal", "/workspace/terminal"),
                WorkspaceRef(APP, APP_NAME, APP, projectId = "p-app"),
            ),
            result,
        )
    }

    @Test
    fun `a remote runtime keeps projects under dot-config paths`() {
        val result =
            mergeWorkspaceRefs(
                currentDirectory = null,
                sessions =
                    listOf(
                        OpenCodeSession(
                            id = "dotfiles",
                            title = "Dotfiles",
                            directory = "/root/.config/dotfiles",
                            time = OpenCodeTime(created = 1),
                        ),
                    ),
                projects = emptyList(),
            )

        assertEquals(
            listOf(WorkspaceRef("/root/.config/dotfiles", "dotfiles", "/root/.config/dotfiles")),
            result,
        )
    }

    @Test
    fun `isSystemWorkspacePath normalizes slashes traversal and ignores prefix collisions`() {
        assertTrue(isSystemWorkspacePath("/workspace/.andcode/"))
        assertTrue(isSystemWorkspacePath("//workspace//.andcode//terminal"))
        assertTrue(isSystemWorkspacePath("/workspace/./.andcode/terminal"))
        assertTrue(isSystemWorkspacePath("/workspace/app/../.andcode/terminal"))
        assertFalse(isSystemWorkspacePath("/workspace/.andcode/../app"))
        assertTrue(isSystemWorkspacePath("\\workspace\\.andcode\\terminal"))
        assertFalse(isSystemWorkspacePath("/workspace/.andcode2"))
        assertFalse(isSystemWorkspacePath("/root/.config-backup"))
    }

    private companion object {
        const val ALPHA = "/workspace/alpha"
        const val APP = "/workspace/app"
        const val APP_NAME = "App"
        const val APP_PROJECT = "app-project"
        const val BETA = "/workspace/beta"
        const val GLOBAL = "global"
        const val WORKSPACE = "/workspace"
    }
}
