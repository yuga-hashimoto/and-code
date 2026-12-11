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
