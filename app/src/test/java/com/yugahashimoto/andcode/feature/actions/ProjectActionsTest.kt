package com.yugahashimoto.andcode.feature.actions

import com.yugahashimoto.andcode.core.storage.DeviceStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class ProjectActionsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun parsed(
        text: String,
        source: ProjectActionSource = ProjectActionSource.PROJECT,
    ): List<ProjectAction> {
        val result = ProjectActionsParser.parse(text, source)
        assertTrue("expected a parsed list, got $result", result is ProjectActionsParse.Parsed)
        return (result as ProjectActionsParse.Parsed).actions
    }

    @Test
    fun `parses the format agreed in the issue`() {
        val actions =
            parsed(
                """
                {"actions":[
                  {"label":"Test","command":"npm test"},
                  {"label":"Send","command":"handoff send ${'$'}{project}","confirm":true},
                  {"label":"Resume","command":"handoff resume ${'$'}{project} --wait","interactive":true}
                ]}
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                ProjectAction("Test", "npm test"),
                ProjectAction("Send", "handoff send \${project}", confirm = true),
                ProjectAction("Resume", "handoff resume \${project} --wait", interactive = true),
            ),
            actions,
        )
    }

    @Test
    fun `marks where the actions came from`() {
        val actions = parsed("""{"actions":[{"label":"Pull","command":"git pull"}]}""", ProjectActionSource.GLOBAL)

        assertEquals(ProjectActionSource.GLOBAL, actions.single().source)
    }

    @Test
    fun `ignores fields it does not know`() {
        val actions =
            parsed("""{"version":2,"actions":[{"label":"Build","command":"make","icon":"hammer","env":{"A":"1"}}]}""")

        assertEquals(listOf(ProjectAction("Build", "make")), actions)
    }

    @Test
    fun `blank text and an empty list are no actions, not an error`() {
        assertEquals(emptyList<ProjectAction>(), parsed(""))
        assertEquals(emptyList<ProjectAction>(), parsed("  \n"))
        assertEquals(emptyList<ProjectAction>(), parsed("{}"))
        assertEquals(emptyList<ProjectAction>(), parsed("""{"actions":[]}"""))
    }

    @Test
    fun `skips an entry without a label or a command but keeps the rest`() {
        val actions =
            parsed(
                """{"actions":[{"label":"","command":"ls"},{"label":"No command"},{"label":"Ok","command":"  true  "}]}""",
            )

        assertEquals(listOf(ProjectAction("Ok", "true")), actions)
    }

    @Test
    fun `text that is not the expected json is malformed`() {
        listOf(
            "not json",
            """{"actions":[{"label":"Test","command":"npm test"}""",
            """{"actions":"npm test"}""",
            """{"actions":[{"label":"Test","command":"npm test","confirm":"yes"}]}""",
            "[]",
        ).forEach { text ->
            assertTrue(text, ProjectActionsParser.parse(text, ProjectActionSource.PROJECT) is ProjectActionsParse.Malformed)
        }
    }

    @Test
    fun `keeps at most the first fifty actions`() {
        val entries = (1..80).joinToString(",") { """{"label":"A$it","command":"echo $it"}""" }

        val actions = parsed("""{"actions":[$entries]}""")

        assertEquals(ProjectActionsParser.MAX_ACTIONS, actions.size)
        assertEquals("A1", actions.first().label)
    }

    @Test
    fun `fills in the project name and path shell-quoted`() {
        val command =
            ProjectActionCommand.resolve(
                "handoff send \${project} && cd \${path} && echo \${HOME}",
                "/workspace/Projects/tinydb",
            )

        assertEquals("handoff send 'tinydb' && cd '/workspace/Projects/tinydb' && echo \${HOME}", command)
    }

    @Test
    fun `a hostile folder name stays one argument`() {
        val path = "/workspace/Projects/it's; rm -rf ~ \$(reboot) \${path}"

        val command = ProjectActionCommand.resolve("printf '%s\\n' \${project} \${path}", path)

        // Run through a real shell: the two values come back exactly, and nothing else runs.
        val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        val output = process.inputStream.bufferedReader().readText()
        assertEquals("it's; rm -rf ~ \$(reboot) \${path}\n$path\n", output)
    }

    @Test
    fun `the project name is the last folder of the path`() {
        assertEquals("tinydb", ProjectActionCommand.projectName("/workspace/Projects/tinydb/"))
        assertEquals("/", ProjectActionCommand.projectName("/"))
    }

    @Test
    fun `a project's actions ask first until that exact file is trusted`() {
        val action = ProjectAction("Test", "npm test")
        val hash = ProjectActionTrust.hash("one".toByteArray())

        assertTrue("first run", ProjectActionTrust.needsPrompt(action, hash, trustedHash = null))
        assertFalse("unchanged file", ProjectActionTrust.needsPrompt(action, hash, trustedHash = hash))
        val changed = ProjectActionTrust.hash("two".toByteArray())
        assertTrue("changed file", ProjectActionTrust.needsPrompt(action, changed, trustedHash = hash))
    }

    @Test
    fun `global actions never ask`() {
        val action = ProjectAction("Pull", "git pull", source = ProjectActionSource.GLOBAL)

        assertFalse(ProjectActionTrust.needsPrompt(action, fileHash = null, trustedHash = null))
    }

    @Test
    fun `the hash is the sha-256 of the bytes`() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            ProjectActionTrust.hash(ByteArray(0)),
        )
    }

    @Test
    fun `reads a workspace project's file from the shared workspace directory`() {
        val workspace = temporaryFolder.newFolder("workspace")
        File(workspace, "Projects/tinydb/.and-code").mkdirs()
        File(workspace, "Projects/tinydb/.and-code/actions.json").writeText("""{"actions":[]}""")
        val reader = ProjectActionsFileReader(workspace, rootfsHostDir = { null }, deviceStorage = { DeviceStorage.Mounts.None })

        val file = reader.read("/workspace/Projects/tinydb")

        assertEquals("""{"actions":[]}""", file?.text)
        assertEquals(ProjectActionTrust.hash("""{"actions":[]}""".toByteArray()), file?.hash)
    }

    @Test
    fun `reads a project elsewhere in the sandbox from the rootfs`() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        File(rootfs, "root/app/.and-code").mkdirs()
        File(rootfs, "root/app/.and-code/actions.json").writeText("x")
        val reader = ProjectActionsFileReader(temporaryFolder.newFolder("workspace"), { rootfs }, { DeviceStorage.Mounts.None })

        assertEquals("x", reader.read("/root/app")?.text)
    }

    @Test
    fun `reads a project on device storage from the storage it is bound to`() {
        val shared = temporaryFolder.newFolder("shared")
        File(shared, "code/app/.and-code").mkdirs()
        File(shared, "code/app/.and-code/actions.json").writeText("y")
        val reader =
            ProjectActionsFileReader(
                temporaryFolder.newFolder("workspace"),
                { null },
                { DeviceStorage.Mounts(sharedStorage = shared) },
            )

        assertEquals("y", reader.read("/sdcard/code/app")?.text)
    }

    @Test
    fun `a missing file, a relative path or a climbing path reads nothing`() {
        val workspace = temporaryFolder.newFolder("workspace")
        File(workspace, ".and-code").mkdirs()
        File(workspace, ".and-code/actions.json").writeText("z")
        val reader = ProjectActionsFileReader(workspace, { null }, { DeviceStorage.Mounts.None })

        assertNull(reader.read("/workspace/none"))
        assertNull(reader.read("workspace"))
        assertNull(reader.read("/workspace/a/.."))
        assertEquals("z", reader.read("/workspace")?.text)
    }
}
