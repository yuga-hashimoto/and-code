package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * When host access is wired, [LocalRuntimeTarget] reads, lists, searches, edits, and deletes
 * workspace files directly through [ClaudeWorkspaceFiles] behind `/workspace`. These tests pin
 * that wiring, including edit availability and live host filesystem visibility.
 */
class LocalRuntimeTargetFileEditingTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var workspace: File
    private val targets = mutableListOf<LocalRuntimeTarget>()

    @Before
    fun setUp() {
        workspace = temporaryFolder.newFolder("workspace")
        File(workspace, "app").mkdirs()
        File(workspace, "app/.env").writeText("API_URL=http://localhost:3000\n")
    }

    @After
    fun tearDown() = targets.forEach(LocalRuntimeTarget::destroy)

    @Test
    fun `offers editing and saves through the host workspace folder`() =
        runBlocking {
            val target = target(files = ClaudeWorkspaceFiles(workspace))

            val text = target.readFileForEditing("/workspace/app", ".env")
            target.writeFile("/workspace/app", ".env", text + "DEBUG=1\n", expectedContent = text)

            assertTrue(target.capabilities.fileEditing)
            assertEquals("API_URL=http://localhost:3000\n", text)
            assertEquals("API_URL=http://localhost:3000\nDEBUG=1\n", File(workspace, "app/.env").readText())
        }

    @Test
    fun `without host access the viewer stays read-only`() {
        val target = target(files = null)

        assertFalse(target.capabilities.fileEditing)
        assertThrows(UnsupportedOperationException::class.java) {
            runBlocking { target.readFileForEditing("/workspace/app", ".env") }
        }
        assertThrows(UnsupportedOperationException::class.java) {
            runBlocking { target.writeFile("/workspace/app", ".env", "changed", expectedContent = null) }
        }
        assertEquals("API_URL=http://localhost:3000\n", File(workspace, "app/.env").readText())
    }

    @Test
    fun `listFiles and search reflect live host deletions and re-imports without stale entries`() =
        runBlocking {
            val project = File(workspace, "Telegram2").apply { mkdirs() }
            File(project, "old_log.txt").writeText("old content\n")
            File(project, "keep.txt").writeText("hello world\n")

            val target = target(files = ClaudeWorkspaceFiles(workspace))

            assertEquals(
                listOf("keep.txt", "old_log.txt"),
                target.listFiles("/workspace/Telegram2", ".").map { it.name },
            )
            assertEquals("old content\n", target.readFile("/workspace/Telegram2", "old_log.txt").content)

            // Deleting a file removes it immediately from subsequent listings and search results.
            target.deleteFile("/workspace/Telegram2", "old_log.txt")
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { target.readFile("/workspace/Telegram2", "old_log.txt") }
            }
            assertEquals(
                listOf("keep.txt"),
                target.listFiles("/workspace/Telegram2", ".").map { it.name },
            )
            assertEquals(
                emptyList<String>(),
                target.findFiles("/workspace/Telegram2", "old_log", includeDirectories = false, type = "file", limit = 20),
            )
            assertEquals(
                listOf("keep.txt"),
                target.searchText("/workspace/Telegram2", "hello").map { it.path.text },
            )

            // Deleting and re-creating the workspace folder surfaces only the newly imported files.
            project.deleteRecursively()
            assertEquals(emptyList<String>(), target.listFiles("/workspace/Telegram2", ".").map { it.name })

            project.mkdirs()
            File(project, "fresh.txt").writeText("brand new\n")
            assertEquals(
                listOf("fresh.txt"),
                target.listFiles("/workspace/Telegram2", ".").map { it.name },
            )
            assertEquals("brand new\n", target.readFile("/workspace/Telegram2", "fresh.txt").content)
            assertEquals(
                listOf("fresh.txt"),
                target.findFiles("/workspace/Telegram2", "fresh", includeDirectories = false, type = "file", limit = 20),
            )
        }

    private fun target(files: ClaudeWorkspaceFiles?): LocalRuntimeTarget {
        val runtimeDir = temporaryFolder.newFolder()
        val acpRuntime =
            LocalOpenCodeAcpRuntime(
                runtimeDirectory = runtimeDir,
                installedRuntimeProvider = { null },
                processStarter = { error("not launched in file editing tests") },
            )
        return LocalRuntimeTarget(
            LocalRuntimeManager(runtimeDirectory = runtimeDir, abi = "arm64-v8a"),
            backend = LocalOpenCodeBackend(acpRuntime = acpRuntime, files = files),
            files = files,
        ).also(targets::add)
    }
}
