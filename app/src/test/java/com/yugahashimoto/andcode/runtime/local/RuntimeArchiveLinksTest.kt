package com.yugahashimoto.andcode.runtime.local

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * The links of a rootfs archive stay links. Copies of what they point to made up 228 MB of an Alpine environment, where some
 * 300 commands are links to BusyBox, and 118 MB of a Debian one, where `/bin`, `/sbin` and `/lib` are links into `/usr`.
 */
class RuntimeArchiveLinksTest {
    @get:Rule val folder = TemporaryFolder()

    private val root by lazy { folder.newFolder("rootfs") }

    private class Archive(private val tar: TarArchiveOutputStream) {
        fun link(
            name: String,
            target: String,
        ) {
            tar.putArchiveEntry(TarArchiveEntry(name, TarArchiveEntry.LF_SYMLINK).apply { linkName = target })
            tar.closeArchiveEntry()
        }

        fun folder(name: String) {
            tar.putArchiveEntry(TarArchiveEntry("$name/"))
            tar.closeArchiveEntry()
        }

        fun hardLink(
            name: String,
            target: String,
        ) {
            tar.putArchiveEntry(TarArchiveEntry(name, TarArchiveEntry.LF_LINK).apply { linkName = target })
            tar.closeArchiveEntry()
        }

        fun program(
            name: String,
            body: String,
        ) {
            val payload = body.toByteArray()
            tar.putArchiveEntry(
                TarArchiveEntry(name).apply {
                    size = payload.size.toLong()
                    mode = 0b111_101_101
                },
            )
            tar.write(payload)
            tar.closeArchiveEntry()
        }
    }

    private fun extract(entries: Archive.() -> Unit) {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(GzipCompressorOutputStream(bytes)).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            Archive(tar).entries()
        }
        bytes.toByteArray().inputStream().use { RuntimeArchive.extractTarGz(it, root) }
    }

    private fun textOf(link: String) = Files.readSymbolicLink(File(root, link).toPath()).toString()

    /** Debian 12's layout. The link to the folder comes before what is in it, as in the real image. */
    private fun extractDebianLayout() =
        extract {
            link("bin", "usr/bin")
            program("usr/bin/dash", "dash")
            link("usr/bin/sh", "dash")
        }

    @Test
    fun `the shell is found through a linked folder, and can be started`() {
        extractDebianLayout()

        assertEquals("dash", File(root, "bin/sh").readText())
        assertTrue(File(root, "bin/sh").canExecute())
        assertEquals("usr/bin", textOf("bin"))
        assertEquals("dash", textOf("usr/bin/sh"))
    }

    @Test
    fun `a link for the guest keeps its text`() {
        extract {
            link("bin/sh", "/bin/busybox")
            program("bin/busybox", "busybox")
            link("etc/mtab", "../proc/mounts")
        }

        assertEquals("/bin/busybox", textOf("bin/sh"))
        assertEquals("../proc/mounts", textOf("etc/mtab"))
    }

    @Test
    fun `a second archive with the same links leaves what they point to alone`() {
        extractDebianLayout()
        extractDebianLayout()

        assertFalse(Files.isSymbolicLink(File(root, "usr/bin/dash").toPath()))
        assertEquals("dash", File(root, "bin/sh").readText())
    }

    @Test
    fun `a file from a second archive takes the place of a link`() {
        extract {
            program("usr/bin/more", "more")
            link("usr/bin/pager", "more")
        }
        extract { program("usr/bin/pager", "less") }

        assertEquals("less", File(root, "usr/bin/pager").readText())
        assertEquals("more", File(root, "usr/bin/more").readText())
    }

    @Test
    fun `a second archive writes into a linked folder, but not out of the environment`() {
        val outside = folder.newFolder("outside")
        extractDebianLayout()
        extract { program("bin/script", "script") }
        assertEquals("script", File(root, "usr/bin/script").readText())

        extract { link("shared", outside.path) }
        assertThrows(IllegalArgumentException::class.java) { extract { program("shared/file", "") } }
        assertThrows(IllegalArgumentException::class.java) { extract { program("../outside/file", "") } }
        assertThrows(IllegalArgumentException::class.java) { extract { link("..", "outside") } }
        assertThrows(IllegalArgumentException::class.java) { extract { hardLink("copy", "../outside/file") } }
        assertThrows(IllegalArgumentException::class.java) { extract { hardLink("copy", "shared/file") } }
        assertEquals(emptyList<String>(), outside.list().orEmpty().toList())
    }

    @Test
    fun `a link is not made behind another link of the same archive`() {
        val outside = folder.newFolder("outside")

        assertThrows(IllegalArgumentException::class.java) {
            extract {
                link("a", outside.path)
                link("a/b", "c")
                link("a", outside.path)
            }
        }

        assertEquals(emptyList<String>(), outside.list().orEmpty().toList())
    }

    @Test
    fun `only a folder can stand for the environment itself`() {
        val outside = folder.newFolder("outside")

        listOf(".", "a/..").forEach { name ->
            assertThrows(IllegalArgumentException::class.java) { extract { link(name, outside.path) } }
            assertThrows(IllegalArgumentException::class.java) { extract { program(name, "") } }
        }
        assertTrue(Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS))

        extract {
            folder(".")
            program("./bin/dash", "dash")
        }
        assertEquals("dash", File(root, "bin/dash").readText())
    }

    @Test(timeout = 20_000)
    fun `a program is looked for only in the archive, and not in circles`() {
        val outside = folder.newFolder("outside").apply { resolve("agy").writeText("outside") }
        extract {
            // Two of them: walking through both would never end.
            link("circle", ".")
            link("circle too", ".")
            link("elsewhere", outside.path)
            link("agy", outside.resolve("agy").path)
        }
        assertNull(RuntimeArchive.find(root, "agy"))

        extract {
            program("release/agy-1.2", "inside")
            link("release/agy", "agy-1.2")
        }
        assertEquals("inside", RuntimeArchive.find(root, "agy", "antigravity")?.readText())
    }

    @Test
    fun `the last of two entries with one name counts`() {
        extract {
            link("a", "b")
            program("a", "file")
            program("c", "file")
            link("c", "d")
            link("c", "e")
        }

        assertEquals("file", File(root, "a").readText())
        assertEquals("e", textOf("c"))
    }
}
