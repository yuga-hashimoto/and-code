package com.yugahashimoto.andcode.feature.workspace

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeFileChange
import com.yugahashimoto.andcode.core.api.OpenCodeFileContent
import com.yugahashimoto.andcode.core.api.OpenCodeFileNode
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeSearchMatch
import com.yugahashimoto.andcode.core.api.OpenCodeSearchSubmatch
import com.yugahashimoto.andcode.core.api.OpenCodeSearchText
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTodo
import com.yugahashimoto.andcode.core.api.OpenCodeVcsInfo
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.runtime.local.ProjectActionOutcome
import com.yugahashimoto.andcode.runtime.local.ProjectActionResult
import com.yugahashimoto.andcode.runtime.local.WorkspaceGitCommands
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceExplorerViewModelTest {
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
    fun `initial load shows root files and git changes`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = WorkspaceExplorerViewModel(backend, workspace())

            advanceUntilIdle()

            assertEquals(listOf("src", "README.md"), viewModel.state.value.files.map { it.name })
            assertEquals("main", viewModel.state.value.vcsInfo?.branch)
            assertEquals("src/Main.kt", viewModel.state.value.changes.single().displayPath)
            assertFalse(viewModel.state.value.isLoadingFiles)
            assertFalse(viewModel.state.value.isLoadingChanges)
        }

    @Test
    fun `opening a directory changes the listed path`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = WorkspaceExplorerViewModel(backend, workspace())
            advanceUntilIdle()

            viewModel.open(backend.rootFiles.first { it.type == "directory" })
            advanceUntilIdle()
            assertEquals("/repo/src", viewModel.state.value.currentPath)
            assertEquals(listOf("Main.kt"), viewModel.state.value.files.map { it.name })
        }

    @Test
    fun `navigating up leaves the workspace root and reaches its parent`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = WorkspaceExplorerViewModel(backend, workspace())
            advanceUntilIdle()

            viewModel.navigateUp()
            advanceUntilIdle()

            assertEquals("/", viewModel.state.value.currentPath)
        }

    @Test
    fun `search combines content and file path results`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = WorkspaceExplorerViewModel(backend, workspace())
            advanceUntilIdle()

            viewModel.search("main")
            advanceUntilIdle()

            assertEquals("src/Main.kt", viewModel.state.value.textMatches.single().path.text)
            assertEquals(listOf("src/Main.kt"), viewModel.state.value.fileMatches)
            assertFalse(viewModel.state.value.isSearching)
        }

    @Test
    fun `deleting a file removes it in the folder being browsed and lists the folder again`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = WorkspaceExplorerViewModel(backend, workspace(), fileActions = true)
            advanceUntilIdle()

            viewModel.delete(backend.rootFiles.first { it.name == "README.md" })
            advanceUntilIdle()

            assertEquals(listOf("/repo" to "README.md"), backend.deleted)
            assertEquals(listOf("src"), viewModel.state.value.files.map { it.name })
            assertNull(viewModel.state.value.error)
            assertTrue(viewModel.state.value.fileActions)
        }

    @Test
    fun `a refused delete keeps the file and shows why`() =
        runTest(dispatcher) {
            val backend = FakeBackend().apply { deleteError = IllegalStateException("Cannot delete README.md") }
            val viewModel = WorkspaceExplorerViewModel(backend, workspace())
            advanceUntilIdle()

            viewModel.delete(backend.rootFiles.first { it.name == "README.md" })
            advanceUntilIdle()

            assertEquals("Cannot delete README.md", viewModel.state.value.error)
            assertEquals(listOf("src", "README.md"), viewModel.state.value.files.map { it.name })
        }

    @Test
    fun `stale directory load does not overwrite newly opened directory`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = WorkspaceExplorerViewModel(backend, workspace())
            advanceUntilIdle()

            val srcGate = CompletableDeferred<Unit>()
            backend.listFilesGateByDir["/repo/src"] = srcGate
            viewModel.open(backend.rootFiles.first { it.type == "directory" })
            runCurrent()

            viewModel.navigateUp()
            advanceUntilIdle()

            srcGate.complete(Unit)
            advanceUntilIdle()

            assertEquals("/repo", viewModel.state.value.currentPath)
            assertEquals(listOf("src", "README.md"), viewModel.state.value.files.map { it.name })
            assertFalse(viewModel.state.value.isLoadingFiles)
            assertNull(viewModel.state.value.error)
        }

    @Test
    fun `clearing search cancels in-flight query without surfacing stale matches or error`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = WorkspaceExplorerViewModel(backend, workspace())
            advanceUntilIdle()

            val slowGate = CompletableDeferred<Unit>()
            backend.searchGateByQuery["slow"] = slowGate
            viewModel.search("slow")
            runCurrent()

            viewModel.search("")
            slowGate.complete(Unit)
            advanceUntilIdle()

            assertEquals("", viewModel.state.value.searchQuery)
            assertTrue(viewModel.state.value.textMatches.isEmpty())
            assertTrue(viewModel.state.value.fileMatches.isEmpty())
            assertFalse(viewModel.state.value.isSearching)
            assertNull(viewModel.state.value.error)
        }

    @Test
    fun `newer search cancels stale search and keeps only latest results`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = WorkspaceExplorerViewModel(backend, workspace())
            advanceUntilIdle()

            val firstGate = CompletableDeferred<Unit>()
            backend.searchGateByQuery["first"] = firstGate
            viewModel.search("first")
            runCurrent()

            viewModel.search("second")
            advanceUntilIdle()

            firstGate.complete(Unit)
            advanceUntilIdle()

            assertEquals("second", viewModel.state.value.searchQuery)
            assertEquals(listOf("second.kt"), viewModel.state.value.fileMatches)
            assertEquals("second.kt", viewModel.state.value.textMatches.single().path.text)
            assertFalse(viewModel.state.value.isSearching)
            assertNull(viewModel.state.value.error)
        }

    @Test
    fun `newer refreshChanges cancels stale git load and keeps latest changes`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val viewModel = WorkspaceExplorerViewModel(backend, workspace())
            advanceUntilIdle()

            val firstGate = CompletableDeferred<Unit>()
            backend.vcsGate = firstGate
            backend.vcsStatusResult =
                listOf(OpenCodeFileChange(file = "stale.kt", additions = 1.0, deletions = 0.0, status = "modified"))
            viewModel.refreshChanges()
            runCurrent()

            backend.vcsGate = null
            backend.vcsStatusResult =
                listOf(OpenCodeFileChange(file = "fresh.kt", additions = 3.0, deletions = 1.0, status = "modified"))
            viewModel.refreshChanges()
            advanceUntilIdle()

            firstGate.complete(Unit)
            advanceUntilIdle()

            assertEquals(listOf("fresh.kt"), viewModel.state.value.changes.map { it.displayPath })
            assertFalse(viewModel.state.value.isLoadingChanges)
            assertNull(viewModel.state.value.error)
        }

    private fun workspace() = WorkspaceRef("/repo", "repo", "/repo")

    @Test
    fun `a runtime with Git here lists its branches and pulls in the workspace`() =
        runTest(dispatcher) {
            val scripts = mutableListOf<Pair<String, String>>()
            val viewModel =
                WorkspaceExplorerViewModel(
                    FakeBackend(),
                    workspace(),
                    gitRunner = { script, directory ->
                        scripts += script to directory
                        when (script) {
                            WorkspaceGitCommands.BRANCHES_SCRIPT -> exited(0, "main\nfeature/login\n")
                            else -> exited(0, "Already up to date.\n")
                        }
                    },
                )
            advanceUntilIdle()

            assertTrue(viewModel.state.value.gitActions)
            assertEquals(listOf("main", "feature/login"), viewModel.state.value.branches)

            viewModel.pull()
            advanceUntilIdle()

            assertEquals(WorkspaceGitCommands.PULL_SCRIPT to "/repo", scripts.first { it.first == WorkspaceGitCommands.PULL_SCRIPT })
            assertEquals(GitResult(GitAction.PULL, succeeded = true, output = "Already up to date."), viewModel.state.value.gitResult)
            assertNull(viewModel.state.value.gitRunning)
        }

    @Test
    fun `a failed push keeps Git's message so the reason shows`() =
        runTest(dispatcher) {
            val viewModel =
                WorkspaceExplorerViewModel(
                    FakeBackend(),
                    workspace(),
                    gitRunner = { script, _ ->
                        if (script == WorkspaceGitCommands.PUSH_SCRIPT) {
                            exited(128, "fatal: could not read Username for 'https://github.com'\n")
                        } else {
                            exited(0, "main\n")
                        }
                    },
                )
            advanceUntilIdle()

            viewModel.push()
            advanceUntilIdle()

            val result = viewModel.state.value.gitResult!!
            assertFalse(result.succeeded)
            assertEquals("fatal: could not read Username for 'https://github.com'", result.output)

            viewModel.dismissGitResult()
            assertNull(viewModel.state.value.gitResult)
        }

    @Test
    fun `switching to the current branch or to a name that reads as an option runs nothing`() =
        runTest(dispatcher) {
            val scripts = mutableListOf<String>()
            val viewModel =
                WorkspaceExplorerViewModel(
                    FakeBackend(),
                    workspace(),
                    gitRunner = { script, _ ->
                        scripts += script
                        exited(0, "main\n")
                    },
                )
            advanceUntilIdle()
            scripts.clear()

            viewModel.switchBranch("main")
            viewModel.switchBranch("--orphan")
            viewModel.createBranch("-x")
            advanceUntilIdle()

            assertTrue(scripts.none { it.startsWith("git switch") })
            assertEquals(GitResult(GitAction.CREATE, succeeded = false, output = ""), viewModel.state.value.gitResult)

            viewModel.createBranch(" feature/new ")
            advanceUntilIdle()

            assertTrue(scripts.contains("git switch -c 'feature/new'"))
        }

    @Test
    fun `a remote runtime offers no Git steps`() =
        runTest(dispatcher) {
            val viewModel = WorkspaceExplorerViewModel(FakeBackend(), workspace())
            advanceUntilIdle()

            viewModel.pull()
            advanceUntilIdle()

            assertFalse(viewModel.state.value.gitActions)
            assertNull(viewModel.state.value.gitResult)
        }

    @Test
    fun `runner-level failures keep their failure reason and start-failed detail`() =
        runTest(dispatcher) {
            var nextResult = ProjectActionResult(ProjectActionOutcome.StartFailed("proot missing"), "", truncated = false)
            val viewModel =
                WorkspaceExplorerViewModel(
                    FakeBackend(),
                    workspace(),
                    gitRunner = { script, _ ->
                        if (script == WorkspaceGitCommands.BRANCHES_SCRIPT) {
                            exited(0, "main\n")
                        } else {
                            nextResult
                        }
                    },
                )
            advanceUntilIdle()

            viewModel.pull()
            advanceUntilIdle()
            assertEquals(
                GitResult(
                    action = GitAction.PULL,
                    succeeded = false,
                    output = "proot missing",
                    failureReason = GitFailureReason.START_FAILED,
                ),
                viewModel.state.value.gitResult,
            )

            nextResult = ProjectActionResult(ProjectActionOutcome.TimedOut, "Receiving objects: 42%", truncated = false)
            viewModel.pull()
            advanceUntilIdle()
            assertEquals(
                GitResult(
                    action = GitAction.PULL,
                    succeeded = false,
                    output = "Receiving objects: 42%",
                    failureReason = GitFailureReason.TIMED_OUT,
                ),
                viewModel.state.value.gitResult,
            )

            nextResult = ProjectActionResult(ProjectActionOutcome.NotInstalled, "", truncated = false)
            viewModel.push()
            advanceUntilIdle()
            assertEquals(
                GitResult(
                    action = GitAction.PUSH,
                    succeeded = false,
                    output = "",
                    failureReason = GitFailureReason.NOT_INSTALLED,
                ),
                viewModel.state.value.gitResult,
            )

            nextResult = ProjectActionResult(ProjectActionOutcome.StartFailed(null), "", truncated = false)
            viewModel.pull()
            advanceUntilIdle()
            assertEquals(
                GitResult(
                    action = GitAction.PULL,
                    succeeded = false,
                    output = "",
                    failureReason = GitFailureReason.START_FAILED,
                ),
                viewModel.state.value.gitResult,
            )

            nextResult = ProjectActionResult(ProjectActionOutcome.StartFailed("fallback detail"), "stderr output", truncated = false)
            viewModel.pull()
            advanceUntilIdle()
            assertEquals(
                GitResult(
                    action = GitAction.PULL,
                    succeeded = false,
                    output = "stderr output",
                    failureReason = GitFailureReason.START_FAILED,
                ),
                viewModel.state.value.gitResult,
            )
        }

    private fun exited(
        code: Int,
        output: String,
    ) = ProjectActionResult(ProjectActionOutcome.Exited(code), output, truncated = false)

    private class FakeBackend : OpenCodeBackend {
        override val id: String = "fake"
        override val displayName: String = "Fake"
        override val kind: BackendKind = BackendKind.REMOTE

        val rootFiles =
            listOf(
                OpenCodeFileNode("README.md", "README.md", "/repo/README.md", "file"),
                OpenCodeFileNode("src", "src/", "/repo/src", "directory"),
            )

        val deleted = mutableListOf<Pair<String, String>>()
        var deleteError: Throwable? = null
        val listFilesGateByDir = mutableMapOf<String, CompletableDeferred<Unit>>()
        val searchGateByQuery = mutableMapOf<String, CompletableDeferred<Unit>>()
        var vcsGate: CompletableDeferred<Unit>? = null
        var vcsStatusResult: List<OpenCodeFileChange> =
            listOf(
                OpenCodeFileChange(file = "src/Main.kt", additions = 2.0, deletions = 1.0, status = "modified"),
            )

        override suspend fun deleteFile(
            directory: String,
            path: String,
        ) {
            deleteError?.let { throw it }
            deleted += directory to path
        }

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, "1.18.3")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = error("unused")

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = emptyList()

        override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun listFiles(
            directory: String,
            path: String,
        ): List<OpenCodeFileNode> {
            listFilesGateByDir.remove(directory)?.await()
            return when (directory) {
                "/repo" -> rootFiles.filterNot { node -> deleted.any { it.second == node.path } }
                "/repo/src" -> listOf(OpenCodeFileNode("Main.kt", "Main.kt", "/repo/src/Main.kt", "file"))
                else -> emptyList()
            }
        }

        override suspend fun readFile(
            directory: String,
            path: String,
        ): OpenCodeFileContent = OpenCodeFileContent("text", "fun main() = Unit", mimeType = "text/x-kotlin")

        override suspend fun searchText(
            directory: String,
            pattern: String,
        ): List<OpenCodeSearchMatch> {
            searchGateByQuery[pattern]?.await()
            val filePath = if (pattern == "main") "src/Main.kt" else "$pattern.kt"
            return listOf(
                OpenCodeSearchMatch(
                    path = OpenCodeSearchText(filePath),
                    lines = OpenCodeSearchText("fun main() = Unit"),
                    lineNumber = 1,
                    absoluteOffset = 0,
                    submatches = listOf(OpenCodeSearchSubmatch(OpenCodeSearchText(pattern), 4, 8)),
                ),
            )
        }

        override suspend fun findFiles(
            directory: String,
            query: String,
            includeDirectories: Boolean?,
            type: String?,
            limit: Int?,
        ): List<String> {
            searchGateByQuery[query]?.await()
            return listOf(if (query == "main") "src/Main.kt" else "$query.kt")
        }

        override suspend fun vcsInfo(directory: String): OpenCodeVcsInfo = OpenCodeVcsInfo("main", "main")

        override suspend fun vcsStatus(directory: String): List<OpenCodeFileChange> {
            val snapshot = vcsStatusResult
            vcsGate?.await()
            return snapshot
        }

        override suspend fun vcsDiff(
            directory: String,
            mode: String,
            context: Int?,
        ): List<OpenCodeFileChange> =
            listOf(
                OpenCodeFileChange(
                    file = "src/Main.kt",
                    patch = "@@ -1 +1 @@\n-old\n+new",
                    additions = 2.0,
                    deletions = 1.0,
                    status = "modified",
                ),
            )

        override suspend fun sessionTodo(
            sessionId: String,
            directory: String?,
        ): List<OpenCodeTodo> = emptyList()

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) = Unit

        override suspend fun abortSession(sessionId: String): Boolean = true

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ): Boolean = true

        override fun events(): Flow<OpenCodeEvent> = emptyFlow()
    }
}
