package com.yugahashimoto.andcode.ui

import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PullRequestRef
import com.yugahashimoto.andcode.core.api.PullRequestState
import com.yugahashimoto.andcode.core.api.PullRequestStatus
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.ui.components.SessionStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DrawerModelTest {
    @Test
    fun `builder drops subagent sessions and pending removals`() {
        val sessions =
            listOf(
                ref("keep", updated = 10),
                ref("subagent", parentId = "keep", updated = 20),
                ref("removing", updated = 30),
            )

        val built =
            drawerRecentSessions(
                allSessions = sessions,
                activeSessionIds = emptySet(),
                completedSessionIds = emptySet(),
                pinnedSessionIds = emptySet(),
                pendingRemoval = setOf("removing"),
                timeLabel = { it.toString() },
            )

        assertEquals(listOf("keep"), built.map { it.id })
    }

    @Test
    fun `builder keeps the catalog order`() {
        val sessions = listOf(ref("first"), ref("second"), ref("third"))

        val built =
            drawerRecentSessions(
                allSessions = sessions,
                activeSessionIds = emptySet(),
                completedSessionIds = emptySet(),
                pinnedSessionIds = setOf("third"),
                pendingRemoval = emptySet(),
                timeLabel = { it.toString() },
            )

        assertEquals(listOf("first", "second", "third"), built.map { it.id })
    }

    @Test
    fun `builder caps unpinned sessions at 25 but keeps every pinned one`() {
        val sessions = (1..30).map { ref("chat-$it") }

        val built =
            drawerRecentSessions(
                allSessions = sessions,
                activeSessionIds = emptySet(),
                completedSessionIds = emptySet(),
                pinnedSessionIds = setOf("chat-28", "chat-30"),
                pendingRemoval = emptySet(),
                timeLabel = { it.toString() },
            )

        assertEquals(27, built.size)
        assertEquals((1..25).map { "chat-$it" } + listOf("chat-28", "chat-30"), built.map { it.id })
    }

    @Test
    fun `builder marks which sessions are pinned`() {
        val built =
            drawerRecentSessions(
                allSessions = listOf(ref("pinned"), ref("plain")),
                activeSessionIds = emptySet(),
                completedSessionIds = emptySet(),
                pinnedSessionIds = setOf("pinned"),
                pendingRemoval = emptySet(),
                timeLabel = { it.toString() },
            )

        assertTrue(built.first { it.id == "pinned" }.isPinned)
        assertFalse(built.first { it.id == "plain" }.isPinned)
    }

    @Test
    fun `builder maps running completed unread and idle statuses`() {
        val built =
            drawerRecentSessions(
                allSessions = listOf(ref("running"), ref("done"), ref("idle")),
                activeSessionIds = setOf("running"),
                completedSessionIds = setOf("done"),
                pinnedSessionIds = emptySet(),
                pendingRemoval = emptySet(),
                timeLabel = { "label-$it" },
            )

        assertEquals(SessionStatus.RUNNING, built.first { it.id == "running" }.status)
        assertEquals(SessionStatus.COMPLETED_UNREAD, built.first { it.id == "done" }.status)
        assertEquals(SessionStatus.IDLE, built.first { it.id == "idle" }.status)
        assertTrue(built.first { it.id == "running" }.isActive)
        assertTrue(built.first { it.id == "done" }.hasUnread)
        assertEquals("label-1000", built.first().relativeTime)
    }

    @Test
    fun `builder attaches the newest pull request state to its chat`() {
        val pullRef = PullRequestRef("o", "r", 443)
        val merged = PullRequestStatus(pullRef, PullRequestState.MERGED)
        val built =
            drawerRecentSessions(
                allSessions = listOf(ref("with-pr"), ref("plain")),
                activeSessionIds = emptySet(),
                completedSessionIds = emptySet(),
                pinnedSessionIds = emptySet(),
                pendingRemoval = emptySet(),
                pullRequestStatuses = mapOf("with-pr" to listOf(merged)),
                timeLabel = { it.toString() },
            )

        assertEquals(merged, built.first { it.id == "with-pr" }.pullRequest)
        assertNull(built.first { it.id == "plain" }.pullRequest)
    }

    @Test
    fun `blank search returns the same list unchanged`() {
        val sessions = listOf(session("one", "Alpha", "/workspace/a"), session("two", "Beta", "/workspace/b"))

        assertEquals(sessions, filterDrawerSessions(sessions, ""))
        assertEquals(sessions, filterDrawerSessions(sessions, "   "))
    }

    @Test
    fun `search requires every whitespace-separated term and ignores case`() {
        val sessions =
            listOf(
                session("one", "Fix auth bug", "/workspace/android"),
                session("two", "Fix tests", "/workspace/api"),
                session("three", "Update docs", "/workspace/android"),
            )

        assertEquals(listOf("one"), filterDrawerSessions(sessions, "FIX ANDROID").map { it.id })
        assertEquals(listOf("one", "two"), filterDrawerSessions(sessions, "fix").map { it.id })
    }

    @Test
    fun `search matches the directory as well as the title`() {
        val sessions = listOf(session("one", "Plain title", "/workspace/api-server"))

        assertEquals(listOf("one"), filterDrawerSessions(sessions, "api-server").map { it.id })
    }

    @Test
    fun `search matches the resolved project name of a misplaced chat`() {
        val sessions =
            listOf(
                session(
                    MISPLACED_ID,
                    "Mundane title",
                    MISPLACED_PATH,
                    projectId = PROJECT_ONE,
                    projectPath = AND_CODE,
                    projectName = AND_CODE_NAME,
                ),
            )

        assertEquals(listOf(MISPLACED_ID), filterDrawerSessions(sessions, AND_CODE_NAME).map { it.id })
    }

    @Test
    fun `search with no match returns an empty list`() {
        val sessions = listOf(session("one", "Plain title", "/workspace/api"))

        assertTrue(filterDrawerSessions(sessions, "missing").isEmpty())
    }

    @Test
    fun `search preserves the original order`() {
        val sessions =
            listOf(
                session("three", "Fix three", null),
                session("one", "Fix one", null),
                session("two", "Fix two", null),
            )

        assertEquals(
            listOf("three", "one", "two"),
            filterDrawerSessions(sessions, "fix").map { it.id },
        )
    }

    @Test
    fun `toggled section collapses and expands`() {
        val collapsed = toggledSection(emptySet(), "pinned")
        assertEquals(setOf("pinned"), collapsed)
        assertEquals(emptySet<String>(), toggledSection(collapsed, "pinned"))
    }

    @Test
    fun `awaitSessionGone returns immediately when the id is absent`() =
        runTest {
            val sessions = MutableStateFlow(listOf(ref("other")))

            assertTrue(awaitSessionGone(sessions, "chat"))

            assertEquals(0L, testScheduler.currentTime)
        }

    @Test
    fun `awaitSessionGone waits for a list without the id`() =
        runTest {
            val sessions = MutableStateFlow(listOf(ref("chat")))
            var gone = false
            val job =
                launch {
                    gone = awaitSessionGone(sessions, "chat")
                }
            runCurrent()
            assertFalse(job.isCompleted)

            sessions.value = listOf(ref("other"))
            runCurrent()

            assertTrue(job.isCompleted)
            assertTrue(gone)
            assertEquals(0L, testScheduler.currentTime)
        }

    @Test
    fun `awaitSessionGone returns after the timeout when the id never disappears`() =
        runTest {
            val sessions = MutableStateFlow(listOf(ref("chat")))
            val started = testScheduler.currentTime

            assertFalse(awaitSessionGone(sessions, "chat", timeoutMillis = 1_000L))

            assertEquals(1_000L, testScheduler.currentTime - started)
        }

    @Test
    fun `search results show everything under the cap`() {
        val sessions =
            listOf(
                session("one", "Fix one", null),
                session("two", "Fix two", null),
                session("three", "Update docs", null),
            )

        val results = searchResults(sessions, "fix")

        assertEquals(listOf("one", "two"), results.shown.map { it.id })
        assertEquals(2, results.totalCount)
    }

    @Test
    fun `search results cap the shown rows while keeping the full count`() {
        val sessions = (1..60).map { session("chat-$it", "Chat $it", null) }

        val results = searchResults(sessions, "chat", max = 50)

        assertEquals((1..50).map { "chat-$it" }, results.shown.map { it.id })
        assertEquals(60, results.totalCount)
    }

    @Test
    fun `blank search results cap the rows and count every session`() {
        val sessions = (1..60).map { session("chat-$it", "Chat $it", null) }

        val results = searchResults(sessions, "   ", max = 50)

        assertEquals((1..50).map { "chat-$it" }, results.shown.map { it.id })
        assertEquals(60, results.totalCount)
    }

    @Test
    fun `browsable sessions cap unpinned chats but keep pinned ones beyond the cap`() {
        val sessions =
            (1..30).map { index ->
                session(
                    id = "chat-$index",
                    title = "chat-$index",
                    directory = null,
                    isPinned = index == 28 || index == 30,
                )
            }

        val browsable = browsableSessions(sessions)

        assertEquals(
            (1..25).map { "chat-$it" } + listOf("chat-28", "chat-30"),
            browsable.map { it.id },
        )
    }

    /** #666: chats past the first 25 are counted and listed once the cap is raised. */
    @Test
    fun `older chats beyond the browse cap are counted and shown when the cap grows`() {
        val sessions = (1..30).map { session(id = "chat-$it", title = "chat-$it", directory = null) }

        assertEquals(5, olderChatCount(sessions))
        assertEquals(0, olderChatCount(sessions, maxUnpinned = 50))
        assertEquals((1..30).map { "chat-$it" }, browsableSessions(sessions, maxUnpinned = 50).map { it.id })
    }

    @Test
    fun `builder can keep every chat when the browse cap is disabled`() {
        val sessions = (1..30).map { ref("chat-$it") }

        val built =
            drawerRecentSessions(
                allSessions = sessions,
                activeSessionIds = emptySet(),
                completedSessionIds = emptySet(),
                pinnedSessionIds = emptySet(),
                pendingRemoval = emptySet(),
                maxUnpinned = Int.MAX_VALUE,
                timeLabel = { it.toString() },
            )

        assertEquals(30, built.size)
    }

    @Test
    fun `selection keeps only chats visible under the query`() {
        val sessions =
            listOf(
                session("one", "Fix auth", null),
                session("two", "Update docs", null),
            )

        assertEquals(
            setOf("one"),
            retainVisibleSelection(setOf("one", "two"), sessions, "fix"),
        )
        assertEquals(
            emptySet<String>(),
            retainVisibleSelection(setOf("one"), sessions, "missing"),
        )
    }

    @Test
    fun `blank query keeps the whole selection`() {
        val sessions = listOf(session("one", "Alpha", null))
        val selected = setOf("one", "older")

        assertEquals(selected, retainVisibleSelection(selected, sessions, ""))
        assertEquals(selected, retainVisibleSelection(selected, sessions, "   "))
    }

    @Test
    fun `project filter returns every project for a blank query`() {
        val workspaces = listOf(workspace("android-code"), workspace("api-server"))

        assertEquals(workspaces, filterDrawerProjects(workspaces, ""))
        assertEquals(workspaces, filterDrawerProjects(workspaces, "   "))
    }

    @Test
    fun `project filter matches the name ignoring case`() {
        val workspaces = listOf(workspace("android-code"), workspace("api-server"), workspace("Android-tools"))

        assertEquals(
            listOf("android-code", "Android-tools"),
            filterDrawerProjects(workspaces, "ANDROID").map { it.name },
        )
    }

    @Test
    fun `project filter trims the query`() {
        val workspaces = listOf(workspace("android-code"), workspace("api-server"))

        assertEquals(listOf("api-server"), filterDrawerProjects(workspaces, "  api  ").map { it.name })
    }

    @Test
    fun `projects are listed by name whatever order they came in`() {
        val workspaces = listOf(workspace("workspace"), workspace("Telegram"), workspace("and-code"), workspace("oc-test"))

        assertEquals(
            listOf("and-code", "oc-test", "Telegram", "workspace"),
            filterDrawerProjects(workspaces, "").map { it.name },
        )
    }

    @Test
    fun `projects whose names match ignoring case are ordered by path`() {
        val workspaces =
            listOf(
                WorkspaceRef(id = "b", name = "App", path = "/workspace/b/App"),
                WorkspaceRef(id = "a", name = "app", path = "/workspace/a/app"),
            )

        assertEquals(listOf("/workspace/a/app", "/workspace/b/App"), filterDrawerProjects(workspaces, "").map { it.path })
    }

    @Test
    fun `project filter returns an empty list when nothing matches`() {
        val workspaces = listOf(workspace("android-code"))

        assertTrue(filterDrawerProjects(workspaces, "missing").isEmpty())
    }

    @Test
    fun `grouped chats order projects by their newest chat`() {
        val chats =
            listOf(
                session("a", "A", "/workspace/P2"),
                session("b", "B", "/workspace/P1"),
                session("c", "C", "/workspace/P2"),
            )

        val groups = groupedByProject(chats)

        // The project whose newest chat appears first in the newest-first list leads.
        assertEquals(listOf("/workspace/P2", "/workspace/P1"), groups.map { it.first })
        assertEquals(listOf("a", "c"), groups.first().second.map { it.id })
    }

    @Test
    fun `grouped chats put attention chats first and keep the rest in order`() {
        val chats =
            listOf(
                session("one", "One", "/workspace/P"),
                session("two", "Two", "/workspace/P", hasAttention = true),
                session("three", "Three", "/workspace/P"),
                session("four", "Four", "/workspace/P", hasAttention = true),
            )

        assertEquals(
            listOf("two", "four", "one", "three"),
            groupedByProject(chats).single().second.map { it.id },
        )
    }

    @Test
    fun `chats without a usable directory share the empty project group`() {
        val chats =
            listOf(
                session("one", "One", null),
                session("two", "Two", "/root"),
                session("three", "Three", "/workspace"),
                session("four", "Four", "/workspace/real-project"),
            )

        val groups = groupedByProject(chats)

        assertEquals("", groups.first().first)
        assertEquals(listOf("one", "two", "three"), groups.first().second.map { it.id })
        assertEquals("/workspace/real-project", groups.last().first)
    }

    @Test
    fun `worktree chats group with the main tree chats of the same project`() {
        val chats =
            listOf(
                session(
                    "leaf",
                    "Leaf",
                    AND_CODE_LEAF,
                    projectId = PROJECT_ONE,
                    projectPath = AND_CODE,
                    projectName = AND_CODE_NAME,
                ),
                session(
                    "sibling",
                    "Sibling",
                    "/workspace/and-code-fix-x",
                    projectId = PROJECT_ONE,
                    projectPath = AND_CODE,
                    projectName = AND_CODE_NAME,
                ),
                // A runtime without a project ID, started in the same folder, joins the group.
                session("main", "Main", AND_CODE),
            )

        val groups = groupedByProject(chats)

        assertEquals(listOf(AND_CODE), groups.map { it.first })
        assertEquals(listOf("leaf", "sibling", "main"), groups.single().second.map { it.id })
        assertEquals(AND_CODE_NAME, groups.single().second.first().projectLabel(DEFAULT_LABEL))
    }

    @Test
    fun `chats of one project group together even without a known project folder`() {
        val chats =
            listOf(
                session("leaf", "Leaf", AND_CODE_LEAF, projectId = PROJECT_ONE),
                session(MISPLACED_ID, "Misplaced", MISPLACED_PATH, projectId = PROJECT_ONE),
                session("second-project", "Second project", OTHER, projectId = "p2"),
            )

        val groups = groupedByProject(chats)

        assertEquals(2, groups.size)
        assertEquals(listOf("leaf", MISPLACED_ID), groups.first().second.map { it.id })
        assertEquals(AND_CODE_NAME, groups.first().second.first().projectLabel(DEFAULT_LABEL))
    }

    @Test
    fun `a worktree leaf without a project groups with its repository root`() {
        val chats =
            listOf(
                session("leaf", "Leaf", AND_CODE_LEAF),
                session("main", "Main", AND_CODE),
            )

        val groups = groupedByProject(chats)

        assertEquals(listOf(AND_CODE), groups.map { it.first })
        assertEquals(AND_CODE_NAME, groups.single().second.first().projectLabel(DEFAULT_LABEL))
    }

    @Test
    fun `builder resolves a chat to its project folder and name`() {
        val built =
            drawerRecentSessions(
                allSessions =
                    listOf(
                        ref("leaf", projectId = PROJECT_ONE, directory = AND_CODE_LEAF),
                        ref("main", projectId = PROJECT_ONE, directory = AND_CODE),
                    ),
                activeSessionIds = emptySet(),
                completedSessionIds = emptySet(),
                pinnedSessionIds = emptySet(),
                pendingRemoval = emptySet(),
                projectWorkspaces =
                    listOf(
                        WorkspaceRef(
                            id = AND_CODE,
                            name = AND_CODE_NAME,
                            path = AND_CODE,
                            projectId = PROJECT_ONE,
                        ),
                    ),
                timeLabel = { it.toString() },
            )

        val leaf = built.first { it.id == "leaf" }
        assertEquals(PROJECT_ONE, leaf.projectId)
        assertEquals(AND_CODE, leaf.projectPath)
        assertEquals(AND_CODE_NAME, leaf.projectName)
        assertEquals(listOf("leaf", "main"), groupedByProject(built).single().second.map { it.id })
    }

    @Test
    fun `global project chats group by folder like chats without a project`() {
        val chats =
            listOf(
                session("leaf", "Leaf", AND_CODE_LEAF, projectId = GLOBAL),
                session("main", "Main", AND_CODE, projectId = GLOBAL),
                session("other-folder", "Other folder", OTHER, projectId = GLOBAL),
                session("blank", "Blank", "/workspace/blank", projectId = ""),
            )

        val groups = groupedByProject(chats)

        assertEquals(
            listOf(AND_CODE, OTHER, "/workspace/blank"),
            groups.map { it.first },
        )
        assertEquals(listOf("leaf", "main"), groups.first().second.map { it.id })
    }

    @Test
    fun `builder treats the global project sentinel as no project`() {
        val built =
            drawerRecentSessions(
                allSessions = listOf(ref("plain", projectId = GLOBAL)),
                activeSessionIds = emptySet(),
                completedSessionIds = emptySet(),
                pinnedSessionIds = emptySet(),
                pendingRemoval = emptySet(),
                projectWorkspaces =
                    listOf(
                        WorkspaceRef(
                            id = "/workspace/elsewhere",
                            name = "Elsewhere",
                            path = "/workspace/elsewhere",
                            projectId = GLOBAL,
                        ),
                    ),
                timeLabel = { it.toString() },
            )

        assertNull(built.single().projectId)
        assertNull(built.single().projectPath)
        assertNull(built.single().projectName)
    }

    @Test
    fun `group label prefers a resolved project name anywhere in the group`() {
        val chats =
            listOf(
                session("plain", "Plain", AND_CODE),
                session(
                    "resolved",
                    "Resolved",
                    "/workspace/and-code-fix-x",
                    projectId = PROJECT_ONE,
                    projectPath = AND_CODE,
                    projectName = "AndCode",
                ),
                session("leaf", "Leaf", AND_CODE_LEAF),
            )

        assertEquals("AndCode", projectGroupLabel(chats, DEFAULT_LABEL))
    }

    @Test
    fun `system directories do not create drawer project groups`() {
        assertEquals("", projectKeyOf("/workspace/.andcode"))
        assertEquals("", projectKeyOf("/workspace/.andcode/terminal"))
        assertEquals("", projectKeyOf("/root/.config/opencode"))
        assertEquals("/workspace/opencode", projectKeyOf("/workspace/opencode"))
        assertEquals(
            DEFAULT_LABEL,
            session(id = "s1", title = "T", directory = "/workspace/.andcode/terminal").projectLabel(DEFAULT_LABEL),
        )
    }

    @Test
    fun `system directory sessions with a project id stay ungrouped without leaking project names`() {
        val sysDirOnly =
            session(
                id = "sys-dir",
                title = "Terminal",
                directory = "/workspace/.andcode/terminal",
                projectId = "p-terminal",
            )
        val sysWithProjectPath =
            session(
                id = "sys-project",
                title = "OpenCode config",
                directory = "/root/.config/opencode",
                projectId = "p-opencode",
                projectPath = "/root/.config/opencode",
                projectName = "opencode",
            )
        val ungrouped = session(id = "plain", title = "Plain", directory = null)

        assertEquals("", sysDirOnly.projectKey())
        assertEquals(DEFAULT_LABEL, sysDirOnly.projectLabel(DEFAULT_LABEL))
        assertEquals("", sysWithProjectPath.projectKey())
        assertEquals(DEFAULT_LABEL, sysWithProjectPath.projectLabel(DEFAULT_LABEL))

        val groups = groupedByProject(listOf(sysWithProjectPath, sysDirOnly, ungrouped))
        assertEquals(1, groups.size)
        assertEquals("", groups.single().first)
        assertEquals(listOf("sys-project", "sys-dir", "plain"), groups.single().second.map { it.id })
        assertEquals(DEFAULT_LABEL, projectGroupLabel(groups.single().second, DEFAULT_LABEL))
    }

    @Test
    fun `a system directory chat whose project is a broad root stays ungrouped`() {
        val chat =
            session(
                id = "sys-root",
                title = "Terminal",
                directory = "/workspace/.andcode/terminal",
                projectId = "p-workspace",
                projectPath = "/workspace",
            )

        assertEquals("", chat.projectKey())
        assertEquals(DEFAULT_LABEL, chat.projectLabel(DEFAULT_LABEL))
    }

    /** The app's sandbox folders exist only on the device; a remote machine's project there is a real one. */
    @Test
    fun `a remote chat in a folder that is sandbox state on the device keeps its project group`() {
        val remote =
            session(
                id = "remote-dotfiles",
                title = "Dotfiles",
                directory = "/tmp/dotfiles-fix",
                projectId = "p-dotfiles",
                projectPath = "/root/.config/dotfiles",
                projectName = "dotfiles",
                agent = null,
            )
        val remoteNoProject = session(id = "remote-dir", title = "Local", directory = "/root/.local/tool", agent = null)

        assertEquals("/root/.config/dotfiles", remote.projectKey())
        assertEquals("dotfiles", remote.projectLabel(DEFAULT_LABEL))
        assertEquals("/root/.local/tool", remoteNoProject.projectKey())
        assertEquals("tool", remoteNoProject.projectLabel(DEFAULT_LABEL))
    }

    private fun workspace(name: String) =
        WorkspaceRef(
            id = name,
            name = name,
            path = "/workspace/$name",
        )

    private fun session(
        id: String,
        title: String,
        directory: String?,
        isPinned: Boolean = false,
        hasAttention: Boolean = false,
        projectId: String? = null,
        projectPath: String? = null,
        projectName: String? = null,
        agent: LocalAgent? = LocalAgent.OPEN_CODE,
    ) = DrawerRecentSession(
        id = id,
        title = title,
        relativeTime = "now",
        directory = directory,
        agent = agent,
        isPinned = isPinned,
        hasAttention = hasAttention,
        projectId = projectId,
        projectPath = projectPath,
        projectName = projectName,
    )

    private fun ref(
        id: String,
        parentId: String? = null,
        updated: Long = 1_000L,
        projectId: String? = null,
        directory: String = "/workspace/$id",
    ) = RuntimeSessionRef(
        runtimeId = "local",
        agent = null,
        session =
            OpenCodeSession(
                id = id,
                parentId = parentId,
                projectId = projectId,
                title = id,
                directory = directory,
                time = OpenCodeTime(created = updated, updated = updated),
            ),
    )

    private companion object {
        const val AND_CODE = "/workspace/and-code"
        const val AND_CODE_LEAF = "/workspace/and-code/.worktree/fix/x"
        const val AND_CODE_NAME = "and-code"
        const val DEFAULT_LABEL = "project"
        const val GLOBAL = "global"
        const val MISPLACED_ID = "misplaced"
        const val MISPLACED_PATH = "/tmp/opencode/worktree/2741ca/x"
        const val OTHER = "/workspace/other"
        const val PROJECT_ONE = "p1"
    }
}
