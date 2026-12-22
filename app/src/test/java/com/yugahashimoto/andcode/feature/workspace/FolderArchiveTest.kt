package com.yugahashimoto.andcode.feature.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

class FolderArchiveTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun zipOf(vararg entries: Pair<String, String>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun import(
        bytes: ByteArray,
        parent: File,
        name: String = "project.zip",
    ) = FolderArchive.import(ByteArrayInputStream(bytes), parent, name, minFreeBytes = 0)

    @Test
    fun `an exported folder imports with the same files and links left out`() {
        val project = temporaryFolder.newFolder("project")
        File(project, "src").mkdirs()
        File(project, "src/Main.kt").writeText("fun main() = Unit")
        File(project, "empty").mkdirs()
        val outside = temporaryFolder.newFile("secret.txt")
        Files.createSymbolicLink(File(project, "link").toPath(), outside.toPath())

        val bytes = ByteArrayOutputStream()
        assertEquals(1, FolderArchive.export(project, bytes))
        val restored = import(bytes.toByteArray(), temporaryFolder.newFolder("target"))

        assertEquals("project", restored.name)
        assertEquals("fun main() = Unit", File(restored, "src/Main.kt").readText())
        assertTrue(File(restored, "empty").isDirectory)
        assertFalse(File(restored, "link").exists())
    }

    @Test
    fun `exporting into the folder itself finishes`() {
        val project = temporaryFolder.newFolder("self")
        // Data that does not compress, several times over, so the ZIP has reached the disk by the
        // time the walk meets it, whatever order the files are listed in.
        repeat(8) { File(project, "$it.bin").writeBytes(Random(it).nextBytes(256 * 1024)) }

        File(project, "self.zip").outputStream().use { FolderArchive.export(project, it) }

        assertTrue(File(project, "self.zip").length() < 8L * 1024 * 1024)
    }

    @Test
    fun `an import never writes over an existing folder`() {
        val parent = temporaryFolder.newFolder("target")
        File(parent, "project").mkdirs()
        File(parent, "project/a.txt").writeText("mine")

        val restored = import(zipOf("a.txt" to "theirs"), parent)

        assertEquals("project-2", restored.name)
        assertEquals("mine", File(parent, "project/a.txt").readText())
    }

    @Test
    fun `an entry that climbs out is refused and nothing is left behind`() {
        val parent = temporaryFolder.newFolder("target")

        val result = runCatching { import(zipOf("ok.txt" to "1", "../escape.txt" to "2"), parent) }

        assertTrue(result.isFailure)
        assertEquals(emptyList<String>(), parent.list()!!.toList())
        assertFalse(File(temporaryFolder.root, "escape.txt").exists())
    }

    @Test
    fun `a file that is not a ZIP is refused`() {
        val parent = temporaryFolder.newFolder("target")

        assertTrue(runCatching { import("plain text".toByteArray(), parent) }.isFailure)
        assertEquals(emptyList<String>(), parent.list()!!.toList())
    }

    @Test
    fun `an empty folder exports and imports again`() {
        val project = temporaryFolder.newFolder("blank")

        val bytes = ByteArrayOutputStream()
        FolderArchive.export(project, bytes)
        val restored = import(bytes.toByteArray(), temporaryFolder.newFolder("target"), "blank.zip")

        assertTrue(restored.isDirectory)
        assertEquals(emptyList<String>(), restored.list()!!.toList())
    }

    @Test
    fun `an entry for the archive's own root is ignored`() {
        val restored = import(zipOf("./" to "", "a.txt" to "1"), temporaryFolder.newFolder("target"))

        assertEquals("1", File(restored, "a.txt").readText())
    }

    @Test
    fun `folders alone cannot fill the reserve`() {
        val parent = temporaryFolder.newFolder("target")

        val result =
            runCatching {
                FolderArchive.import(ByteArrayInputStream(zipOf("a/" to "", "b/" to "")), parent, "dirs.zip", minFreeBytes = Long.MAX_VALUE)
            }

        assertTrue(result.isFailure)
        assertEquals(emptyList<String>(), parent.list()!!.toList())
    }

    @Test
    fun `windows backslash entries unpack as nested folders and files`() {
        val restored =
            import(
                zipOf("src\\main\\App.kt" to "fun main() = Unit", "empty\\" to ""),
                temporaryFolder.newFolder("target"),
                "C:\\Users\\alice\\MyProject.ZIP",
            )

        assertEquals("MyProject", restored.name)
        assertEquals("fun main() = Unit", File(restored, "src/main/App.kt").readText())
        assertTrue(File(restored, "empty").isDirectory)
    }

    @Test
    fun `backslash traversal, drive-prefixed, and nul-byte entries are refused`() {
        val unsafeNames =
            listOf(
                "..\\escape.txt",
                "sub\\..\\..\\escape.txt",
                "\\escape.txt",
                "C:\\escape.txt",
                "C:/escape.txt",
                "bad\u0000name.txt",
            )
        for (unsafe in unsafeNames) {
            val parent = temporaryFolder.newFolder()
            val result = runCatching { import(zipOf("ok.txt" to "1", unsafe to "2"), parent) }
            assertTrue("Expected failure for $unsafe", result.isFailure)
            assertEquals(emptyList<String>(), parent.list()!!.toList())
        }
        assertFalse(File(temporaryFolder.root, "escape.txt").exists())
    }

    @Test
    fun `a file colliding with a later child directory fails cleanly`() {
        val parent = temporaryFolder.newFolder("target")

        val result = runCatching { import(zipOf("a" to "file", "a/b.txt" to "child"), parent) }

        assertTrue(result.isFailure)
        assertEquals(emptyList<String>(), parent.list()!!.toList())
    }

    @Test
    fun `two entries for the same file are refused instead of one overwriting the other`() {
        val parent = temporaryFolder.newFolder("target")

        val result = runCatching { import(zipOf("a/b.txt" to "first", "a\\b.txt" to "second"), parent) }

        assertTrue(result.isFailure)
        assertEquals(emptyList<String>(), parent.list()!!.toList())
    }
}
