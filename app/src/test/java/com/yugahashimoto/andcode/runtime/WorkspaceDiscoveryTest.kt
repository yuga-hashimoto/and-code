package com.yugahashimoto.andcode.runtime

import com.yugahashimoto.andcode.core.api.OpenCodeProject
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import org.junit.Assert.assertEquals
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
                            title = "App",
                            directory = "/workspace/app",
                            time = OpenCodeTime(created = 2),
                        ),
                    ),
                projects =
                    listOf(
                        OpenCodeProject(id = "global", worktree = "/"),
                        OpenCodeProject(id = "demo", worktree = "/root/demo", name = "Demo project"),
                        OpenCodeProject(id = "duplicate", worktree = "/workspace/app"),
                    ),
            )

        assertEquals(
            listOf(
                WorkspaceRef("/root", "root", "/root"),
                WorkspaceRef("/workspace/app", "app", "/workspace/app", projectId = "duplicate"),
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
                            projectId = "app-project",
                            time = OpenCodeTime(created = 1),
                        ),
                        OpenCodeSession(
                            id = "sibling",
                            title = "Sibling",
                            directory = "/workspace/app-feat-thing",
                            projectId = "app-project",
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
                        OpenCodeProject(id = "app-project", worktree = "/workspace/app", name = "App"),
                    ),
            )

        assertEquals(
            listOf(
                WorkspaceRef("/workspace/app", "App", "/workspace/app", projectId = "app-project"),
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
                            directory = "/workspace/alpha",
                            projectId = "global",
                            time = OpenCodeTime(created = 1),
                        ),
                        OpenCodeSession(
                            id = "beta-chat",
                            title = "Beta",
                            directory = "/workspace/beta",
                            projectId = "global",
                            time = OpenCodeTime(created = 2),
                        ),
                    ),
                projects =
                    listOf(
                        OpenCodeProject(id = "global", worktree = "/"),
                    ),
            )

        assertEquals(
            listOf(
                WorkspaceRef("/workspace/alpha", "alpha", "/workspace/alpha"),
                WorkspaceRef("/workspace/beta", "beta", "/workspace/beta"),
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
                            title = "App",
                            directory = "/workspace/app",
                            time = OpenCodeTime(created = 1),
                        ),
                    ),
                projects =
                    listOf(
                        OpenCodeProject(id = "root-project", worktree = "/workspace"),
                        OpenCodeProject(id = "app-project", worktree = "/workspace/app"),
                    ),
            )

        assertEquals(
            listOf(
                WorkspaceRef("/workspace/app", "app", "/workspace/app", projectId = "app-project"),
                WorkspaceRef("/workspace", "workspace", "/workspace", projectId = "root-project"),
            ),
            result,
        )
    }
}
