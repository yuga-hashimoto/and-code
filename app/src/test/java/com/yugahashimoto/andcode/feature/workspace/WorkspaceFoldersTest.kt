package com.yugahashimoto.andcode.feature.workspace

import com.yugahashimoto.andcode.core.storage.DeviceStorage
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class WorkspaceFoldersTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun ref(path: String) = WorkspaceRef(id = path, name = WorkspaceFolders.displayName(path), path = path)

    @Test
    fun `removed folder stays out of the list even when the runtime keeps reporting it`() {
        val visible =
            WorkspaceFolders.visibleWorkspaces(
                runtimeWorkspaces = listOf(ref("/workspace/app"), ref("/workspace/notes")),
                registered = emptyList(),
                hidden = setOf("/workspace/app"),
            )

        assertEquals(listOf("/workspace/notes"), visible.map { it.path })
    }

    @Test
    fun `registered folders come first and are not duplicated by the runtime listing`() {
        val visible =
            WorkspaceFolders.visibleWorkspaces(
                runtimeWorkspaces = listOf(ref("/workspace/app"), ref("/root/scratch")),
                registered = listOf(ref("/workspace/app")),
                hidden = emptySet(),
            )

        assertEquals(listOf("/workspace/app", "/root/scratch"), visible.map { it.path })
    }

    @Test
    fun `registered folder inherits the project id the runtime reports for the same path`() {
        val visible =
            WorkspaceFolders.visibleWorkspaces(
                runtimeWorkspaces =
                    listOf(
                        WorkspaceRef(
                            id = APP,
                            name = "runtime name",
                            path = APP,
                            projectId = "app-project",
                        ),
                    ),
                registered =
                    listOf(
                        WorkspaceRef(id = APP, name = "my app", path = APP),
                    ),
                hidden = emptySet(),
            )

        assertEquals(1, visible.size)
        assertEquals("my app", visible.single().name)
        assertEquals("app-project", visible.single().projectId)
    }

    @Test
    fun `nested workspace resolves to its own folder rather than a same-named one at the top`() {
        val root = temporaryFolder.newFolder("workspace")
        val nested = File(root, "team/app").apply { mkdirs() }
        File(root, "app").mkdirs()

        val resolved = WorkspaceFolders.deletableHostDirectory(root, "/workspace/team/app")

        assertEquals(nested.canonicalFile, resolved?.canonicalFile)
    }

    @Test
    fun `nothing outside the workspace mount is deletable`() {
        val root = temporaryFolder.newFolder("workspace")

        assertNull(WorkspaceFolders.deletableHostDirectory(root, "/workspace"))
        assertNull(WorkspaceFolders.deletableHostDirectory(root, "/"))
        assertNull(WorkspaceFolders.deletableHostDirectory(root, "/root/project"))
        assertNull(WorkspaceFolders.deletableHostDirectory(root, "/workspace/../../secrets"))
        assertNull(WorkspaceFolders.deletableHostDirectory(root, "/home/user/and-code"))
    }

    @Test
    fun `deleting a project keeps everything it only links to`() {
        val workspace = temporaryFolder.newFolder("workspace")
        val project = File(workspace, "app").apply { mkdirs() }
        File(project, "src").mkdirs()
        File(project, "src/main.kt").writeText("code")
        val sibling = File(workspace, "other").apply { mkdirs() }
        File(sibling, "keep.txt").writeText("sibling")
        val outside = temporaryFolder.newFolder("outside")
        File(outside, "keep.txt").writeText("outside")
        val single = temporaryFolder.newFile("single.txt").apply { writeText("single") }
        link(File(project, "sibling"), File("../other"))
        link(File(project, "outside"), outside)
        link(File(project, "single.txt"), single)
        link(File(project, "dead"), File(workspace, "missing"))

        assertTrue(WorkspaceFolders.deleteFolder(workspace, project))

        assertFalse(project.exists())
        assertEquals("sibling", File(sibling, "keep.txt").readText())
        assertEquals("outside", File(outside, "keep.txt").readText())
        assertEquals("single", single.readText())
    }

    @Test
    fun `deleting a project that is a link removes only the link`() {
        val workspace = temporaryFolder.newFolder("workspace")
        val target = temporaryFolder.newFolder("target")
        File(target, "keep.txt").writeText("mine")
        val project = File(workspace, "app")
        link(project, target)

        assertTrue(WorkspaceFolders.deleteFolder(workspace, project))

        assertFalse(Files.isSymbolicLink(project.toPath()))
        assertEquals("mine", File(target, "keep.txt").readText())
    }

    @Test
    fun `deleting a project that is a dead link removes the link`() {
        val workspace = temporaryFolder.newFolder("workspace")
        val project = File(workspace, "app")
        link(project, File(workspace, "missing"))

        assertTrue(WorkspaceFolders.deleteFolder(workspace, project))

        assertFalse(Files.isSymbolicLink(project.toPath()))
    }

    @Test
    fun `deleting a project behind a link is refused and changes nothing`() {
        val workspace = temporaryFolder.newFolder("workspace")
        val outside = temporaryFolder.newFolder("outside")
        File(outside, "sub").mkdirs()
        File(outside, "sub/keep.txt").writeText("mine")
        val alias = File(workspace, "link")
        link(alias, outside)

        assertFalse(WorkspaceFolders.deleteFolder(workspace, File(alias, "sub")))

        assertTrue(Files.isSymbolicLink(alias.toPath()))
        assertEquals("mine", File(outside, "sub/keep.txt").readText())
    }

    private fun link(
        link: File,
        target: File,
    ) {
        Files.createSymbolicLink(link.toPath(), target.toPath())
    }

    @Test
    fun `browsing maps the workspace mount and the rootfs to their own directories`() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val workspace = temporaryFolder.newFolder("workspace")

        assertEquals(
            File(workspace, "app").canonicalFile,
            WorkspaceFolders.hostDirectory(rootfs, workspace, "/workspace/app")?.canonicalFile,
        )
        assertEquals(workspace.canonicalFile, WorkspaceFolders.hostDirectory(rootfs, workspace, "/workspace")?.canonicalFile)
        assertEquals(
            File(rootfs, "root/project").canonicalFile,
            WorkspaceFolders.hostDirectory(rootfs, workspace, "/root/project")?.canonicalFile,
        )
        assertEquals(rootfs.canonicalFile, WorkspaceFolders.hostDirectory(rootfs, workspace, "/")?.canonicalFile)
        assertNull(WorkspaceFolders.hostDirectory(rootfs, workspace, "/../outside"))
    }

    @Test
    fun `browsing maps device storage to the phone's own directories`() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val workspace = temporaryFolder.newFolder("workspace")
        val shared = temporaryFolder.newFolder("emulated")
        val mounts = DeviceStorage.Mounts(sharedStorage = shared, volumes = temporaryFolder.newFolder("volumes"))

        assertEquals(
            File(shared, "Download/repo").canonicalFile,
            WorkspaceFolders.hostDirectory(rootfs, workspace, "/sdcard/Download/repo", mounts)?.canonicalFile,
        )
        // A same-named directory inside the rootfs must not stand in for the real mount.
        File(rootfs, "sdcard/decoy").mkdirs()
        assertEquals(
            shared.canonicalFile,
            WorkspaceFolders.hostDirectory(rootfs, workspace, "/sdcard", mounts)?.canonicalFile,
        )
    }

    @Test
    fun `device storage stays unreachable until access is granted`() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val workspace = temporaryFolder.newFolder("workspace")

        assertNull(WorkspaceFolders.hostDirectory(rootfs, workspace, "/sdcard/Download"))
    }

    @Test
    fun `paths are normalised so the same folder is never two entries`() {
        assertEquals("/workspace/app", WorkspaceFolders.normalize("/workspace/app/"))
        assertEquals("/workspace/app", WorkspaceFolders.normalize("//workspace//app"))
        assertEquals("/", WorkspaceFolders.normalize(""))
        assertEquals("/workspace", WorkspaceFolders.parentOf("/workspace/app"))
        assertEquals("/", WorkspaceFolders.parentOf("/workspace"))
        assertEquals("/", WorkspaceFolders.parentOf("/"))
        assertEquals("/workspace/app", WorkspaceFolders.childOf("/workspace", "app"))
    }

    @Test
    fun `synthetic root names surface workspace and whatever device storage is mounted`() {
        assertEquals(listOf("workspace"), WorkspaceFolders.syntheticRootNames(DeviceStorage.Mounts.None))
        assertEquals(
            listOf("workspace", "sdcard", "storage"),
            WorkspaceFolders.syntheticRootNames(
                DeviceStorage.Mounts(sharedStorage = temporaryFolder.newFolder("shared"), volumes = temporaryFolder.newFolder("vol")),
            ),
        )
    }

    @Test
    fun `only folders under the mount count as inside it`() {
        assertTrue(WorkspaceFolders.isInsideWorkspaceRoot("/workspace/app"))
        assertFalse(WorkspaceFolders.isInsideWorkspaceRoot("/workspace"))
        assertFalse(WorkspaceFolders.isInsideWorkspaceRoot("/workspaces/app"))
        assertFalse(WorkspaceFolders.isInsideWorkspaceRoot("/root/app"))
    }

    @Test
    fun `visibleWorkspaces keeps a runtime's dot-config project, since only local runtimes drop sandbox state`() {
        val visible =
            WorkspaceFolders.visibleWorkspaces(
                runtimeWorkspaces = listOf(ref("/root/.config/dotfiles"), ref("/workspace/app")),
                registered = emptyList(),
                hidden = emptySet(),
            )

        assertEquals(listOf("/root/.config/dotfiles", "/workspace/app"), visible.map { it.path })
    }

    @Test
    fun `a new project's folder name keeps letters and digits and dashes the rest`() {
        assertEquals("My-App", WorkspaceFolders.projectFolderName("  My App  "))
        assertEquals("api_server.v2", WorkspaceFolders.projectFolderName("api_server.v2"))
        assertEquals("a-b", WorkspaceFolders.projectFolderName("a / \\ b"))
        assertEquals("プロジェクト", WorkspaceFolders.projectFolderName("プロジェクト"))
    }

    @Test
    fun `a new project's folder name is never a dot folder or empty`() {
        assertEquals("env", WorkspaceFolders.projectFolderName(".env"))
        assertNull(WorkspaceFolders.projectFolderName(".."))
        assertNull(WorkspaceFolders.projectFolderName(" / "))
        assertNull(WorkspaceFolders.projectFolderName(""))
        assertEquals(200, WorkspaceFolders.projectFolderName("x".repeat(300))?.length)
    }

    @Test
    fun `a long new project's folder name fits the file name limit in bytes`() {
        val folder = requireNotNull(WorkspaceFolders.projectFolderName("あ".repeat(100)))

        assertEquals("あ".repeat(66), folder)
        assertTrue(folder.toByteArray(Charsets.UTF_8).size <= 200)
    }

    @Test
    fun `a new project gets its own folder in the workspace`() {
        val workspace = temporaryFolder.newFolder("workspace")

        val created = WorkspaceFolders.createProjectFolder(workspace, "My App")

        assertEquals(NewProjectResult.CREATED, created.result)
        assertEquals("/workspace/My-App", created.path)
        assertTrue(File(workspace, "My-App").isDirectory)
    }

    @Test
    fun `a new project never adopts a folder that is already there`() {
        val workspace = temporaryFolder.newFolder("workspace")
        File(workspace, "app").mkdirs()
        File(workspace, "app/keep.txt").writeText("mine")

        val created = WorkspaceFolders.createProjectFolder(workspace, "app")

        assertEquals(NewProjectResult.EXISTS, created.result)
        assertNull(created.path)
        assertEquals("mine", File(workspace, "app/keep.txt").readText())
    }

    @Test
    fun `a new project reports a folder it could not make`() {
        val notADirectory = temporaryFolder.newFile("workspace")

        val created = WorkspaceFolders.createProjectFolder(notADirectory, "app")

        assertEquals(NewProjectResult.FAILED, created.result)
        assertNull(created.path)
    }

    @Test
    fun `a name with nothing usable makes no folder`() {
        val workspace = temporaryFolder.newFolder("workspace")

        assertEquals(NewProjectResult.INVALID, WorkspaceFolders.createProjectFolder(workspace, " / ").result)
        assertTrue(workspace.listFiles().orEmpty().isEmpty())
    }

    private companion object {
        const val APP = "/workspace/app"
    }
}
