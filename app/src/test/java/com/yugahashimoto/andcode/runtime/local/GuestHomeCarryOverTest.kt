package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths

class GuestHomeCarryOverTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `carries the Antigravity token with its exact bytes`() {
        val oldRootfs = newRootfs("old-token")
        val newRootfs = newRootfs("new-token")
        val token = byteArrayOf(0, 1, 2, 127, -1)
        writeGuestBytes(oldRootfs, AntigravityAuthCoordinator.GUEST_TOKEN_PATH, token)

        assertTrue(carryOverGuestHome(oldRootfs, newRootfs).isEmpty())

        assertArrayEquals(token, newRootfs.resolve(AntigravityAuthCoordinator.GUEST_TOKEN_PATH).readBytes())
    }

    @Test
    fun `carries nested dotfiles and user configuration`() {
        val oldRootfs = newRootfs("old-config")
        val newRootfs = newRootfs("new-config")
        val mcpConfig = """{"mcpServers":{"user-server":{"command":"user-command"}}}"""
        writeGuestText(oldRootfs, "root/.gemini/config/mcp_config.json", mcpConfig)
        writeGuestText(oldRootfs, "root/.gemini/GEMINI.md", "user gemini instructions")
        writeGuestText(oldRootfs, "root/.config/and-code/agent-context-written.tsv", "sidecar")

        assertTrue(carryOverGuestHome(oldRootfs, newRootfs).isEmpty())

        assertEquals(mcpConfig, newRootfs.resolve("root/.gemini/config/mcp_config.json").readText())
        assertEquals("user gemini instructions", newRootfs.resolve("root/.gemini/GEMINI.md").readText())
        assertEquals(
            "sidecar",
            newRootfs.resolve("root/.config/and-code/agent-context-written.tsv").readText(),
        )
    }

    @Test
    fun `an old file replaces a fresh file at the same path`() {
        val oldRootfs = newRootfs("old-replace")
        val newRootfs = newRootfs("new-replace")
        writeGuestText(oldRootfs, "root/.config/tool/config.json", "old")
        writeGuestText(newRootfs, "root/.config/tool/config.json", "fresh")

        assertTrue(carryOverGuestHome(oldRootfs, newRootfs).isEmpty())

        assertEquals("old", newRootfs.resolve("root/.config/tool/config.json").readText())
    }

    @Test
    fun `keeps the fresh guest settings and does not carry the old one`() {
        val oldRootfs = newRootfs("old-settings")
        val newRootfs = newRootfs("new-settings")
        writeGuestText(oldRootfs, AntigravityGuestSettings.RELATIVE_PATH, "{ malformed")
        val token = "token bytes".toByteArray()
        writeGuestBytes(oldRootfs, AntigravityAuthCoordinator.GUEST_TOKEN_PATH, token)
        AntigravityGuestSettings.write(newRootfs)

        assertTrue(
            carryOverGuestHome(
                oldRootfs,
                newRootfs,
                keepFresh = setOf(AntigravityGuestSettings.RELATIVE_PATH),
            ).isEmpty(),
        )

        assertEquals(AntigravityGuestSettings.content, newRootfs.resolve(AntigravityGuestSettings.RELATIVE_PATH).readText())
        assertArrayEquals(token, newRootfs.resolve(AntigravityAuthCoordinator.GUEST_TOKEN_PATH).readBytes())
    }

    @Test
    fun `a keepFresh directory skips its whole subtree`() {
        val oldRootfs = newRootfs("old-fresh-dir")
        val newRootfs = newRootfs("new-fresh-dir")
        writeGuestText(oldRootfs, "root/.gemini/antigravity-cli/settings.json", "old settings")
        writeGuestText(oldRootfs, "root/.gemini/antigravity-cli/old-state.json", "old state")
        writeGuestText(oldRootfs, "root/.gemini/GEMINI.md", "old gemini")
        writeGuestText(newRootfs, "root/.gemini/antigravity-cli/settings.json", "fresh settings")
        writeGuestText(newRootfs, "root/.gemini/antigravity-cli/state.json", "fresh state")

        assertTrue(
            carryOverGuestHome(
                oldRootfs,
                newRootfs,
                keepFresh = setOf("root/.gemini/antigravity-cli"),
            ).isEmpty(),
        )

        assertEquals("fresh settings", newRootfs.resolve("root/.gemini/antigravity-cli/settings.json").readText())
        assertEquals("fresh state", newRootfs.resolve("root/.gemini/antigravity-cli/state.json").readText())
        assertFalse(newRootfs.resolve("root/.gemini/antigravity-cli/old-state.json").exists())
        assertEquals("old gemini", newRootfs.resolve("root/.gemini/GEMINI.md").readText())
    }

    @Test
    fun `leaves files that only exist in the new rootfs untouched`() {
        val oldRootfs = newRootfs("old-untouched")
        val newRootfs = newRootfs("new-untouched")
        writeGuestText(oldRootfs, "root/.gemini/GEMINI.md", "old gemini")
        writeGuestText(newRootfs, "root/.gemini/new-only.txt", "new only")
        writeGuestText(newRootfs, "root/.config/new-only.txt", "also new only")

        assertTrue(carryOverGuestHome(oldRootfs, newRootfs).isEmpty())

        assertEquals("old gemini", newRootfs.resolve("root/.gemini/GEMINI.md").readText())
        assertEquals("new only", newRootfs.resolve("root/.gemini/new-only.txt").readText())
        assertEquals("also new only", newRootfs.resolve("root/.config/new-only.txt").readText())
    }

    @Test
    fun `recreates relative and absolute symlinks without copying their targets`() {
        val oldRootfs = newRootfs("old-links")
        val newRootfs = newRootfs("new-links")
        writeGuestText(oldRootfs, "root/.gemini/GEMINI.md", "gemini")
        val outside = temporaryFolder.newFile("outside-target.txt").apply { writeText("outside only") }
        val relativeLink = oldRootfs.resolve("root/.config/relative-link")
        val absoluteLink = oldRootfs.resolve("root/.config/absolute-link")
        createSymlink(relativeLink, Paths.get("../.gemini/GEMINI.md"))
        createSymlink(absoluteLink, outside.toPath())

        assertTrue(carryOverGuestHome(oldRootfs, newRootfs).isEmpty())

        assertEquals(
            Paths.get("../.gemini/GEMINI.md"),
            Files.readSymbolicLink(newRootfs.resolve("root/.config/relative-link").toPath()),
        )
        assertEquals(
            outside.toPath(),
            Files.readSymbolicLink(newRootfs.resolve("root/.config/absolute-link").toPath()),
        )
        assertFalse(
            Files.isRegularFile(
                newRootfs.resolve("root/.config/absolute-link").toPath(),
                LinkOption.NOFOLLOW_LINKS,
            ),
        )
        assertEquals("outside only", outside.readText())
    }

    @Test
    fun `a dangling symlink does not stop the rest of the home from being carried`() {
        val oldRootfs = newRootfs("old-dangling")
        val newRootfs = newRootfs("new-dangling")
        val token = "token after dangling link".toByteArray()
        writeGuestBytes(oldRootfs, AntigravityAuthCoordinator.GUEST_TOKEN_PATH, token)
        val danglingTarget = Paths.get("/definitely/not/a/real/guest/path")
        createSymlink(oldRootfs.resolve("root/dangling-link"), danglingTarget)

        assertTrue(carryOverGuestHome(oldRootfs, newRootfs).isEmpty())

        assertArrayEquals(token, newRootfs.resolve(AntigravityAuthCoordinator.GUEST_TOKEN_PATH).readBytes())
        assertEquals(
            danglingTarget,
            Files.readSymbolicLink(newRootfs.resolve("root/dangling-link").toPath()),
        )
    }

    @Test
    fun `does not write through a symlink in the new rootfs`() {
        val oldRootfs = newRootfs("old-linked-destination")
        val newRootfs = newRootfs("new-linked-destination")
        val outside = temporaryFolder.newFolder("outside-home")
        createSymlink(newRootfs.resolve("root/.gemini"), outside.toPath())
        writeGuestBytes(oldRootfs, AntigravityAuthCoordinator.GUEST_TOKEN_PATH, "token".toByteArray())
        writeGuestText(oldRootfs, "root/.config/keep.txt", "keep")

        val failures = carryOverGuestHome(oldRootfs, newRootfs)

        assertTrue(failures.contains("root/.gemini"))
        assertTrue(outside.listFiles().orEmpty().isEmpty())
        assertFalse(newRootfs.resolve(AntigravityAuthCoordinator.GUEST_TOKEN_PATH).exists())
        assertEquals("keep", newRootfs.resolve("root/.config/keep.txt").readText())
    }

    @Test
    fun `does not replace a symlinked file in the new rootfs`() {
        val oldRootfs = newRootfs("old-linked-file")
        val newRootfs = newRootfs("new-linked-file")
        val outside = temporaryFolder.newFile("outside-bashrc").apply { writeText("outside bashrc") }
        createSymlink(newRootfs.resolve("root/.bashrc"), outside.toPath())
        writeGuestText(oldRootfs, "root/.bashrc", "old bashrc")
        writeGuestText(oldRootfs, "root/other.txt", "other")

        val failures = carryOverGuestHome(oldRootfs, newRootfs)

        assertTrue(failures.contains("root/.bashrc"))
        assertEquals("outside bashrc", outside.readText())
        assertTrue(Files.isSymbolicLink(newRootfs.resolve("root/.bashrc").toPath()))
        assertEquals("other", newRootfs.resolve("root/other.txt").readText())
    }

    @Test
    fun `an unreadable directory is reported and the rest of the home is still carried`() {
        val oldRootfs = newRootfs("old-locked")
        val newRootfs = newRootfs("new-locked")
        val token = "token next to a locked directory".toByteArray()
        writeGuestBytes(oldRootfs, AntigravityAuthCoordinator.GUEST_TOKEN_PATH, token)
        val locked = oldRootfs.resolve("root/locked").apply { mkdirs() }
        writeGuestText(oldRootfs, "root/locked/inside.txt", "inside")
        locked.setReadable(false, false)
        locked.setExecutable(false, false)
        try {
            assumeTrue("the platform still lets this user open the directory", !locked.canRead())

            val failures = carryOverGuestHome(oldRootfs, newRootfs)

            assertTrue(failures.contains("root/locked"))
            assertArrayEquals(token, newRootfs.resolve(AntigravityAuthCoordinator.GUEST_TOKEN_PATH).readBytes())
        } finally {
            // TemporaryFolder cannot delete a directory it is not allowed to open.
            locked.setReadable(true, false)
            locked.setExecutable(true, false)
        }
    }

    @Test
    fun `does not follow a symlinked root directory in the old rootfs`() {
        val oldRootfs = temporaryFolder.newFolder("old-linked-home")
        val newRootfs = newRootfs("new-linked-home")
        val outsideHome = temporaryFolder.newFolder("outside-old-home")
        outsideHome.resolve("secret.txt").writeText("not part of the guest")
        createSymlink(oldRootfs.resolve("root"), outsideHome.toPath())

        assertEquals(emptyList<String>(), carryOverGuestHome(oldRootfs, newRootfs))

        assertFalse(newRootfs.resolve("root/secret.txt").exists())
    }

    @Test
    fun `reads a keepFresh path written with a leading slash`() {
        val oldRootfs = newRootfs("old-slash")
        val newRootfs = newRootfs("new-slash")
        writeGuestText(oldRootfs, AntigravityGuestSettings.RELATIVE_PATH, "old settings")
        AntigravityGuestSettings.write(newRootfs)

        assertTrue(
            carryOverGuestHome(
                oldRootfs,
                newRootfs,
                keepFresh = setOf("/${AntigravityGuestSettings.RELATIVE_PATH}"),
            ).isEmpty(),
        )

        assertEquals(AntigravityGuestSettings.content, newRootfs.resolve(AntigravityGuestSettings.RELATIVE_PATH).readText())
    }

    @Test
    fun `reports a file directory type mismatch and still carries the other files`() {
        val oldRootfs = newRootfs("old-mismatch")
        val newRootfs = newRootfs("new-mismatch")
        writeGuestText(oldRootfs, "root/file-becomes-dir", "old file")
        newRootfs.resolve("root/file-becomes-dir").mkdirs()
        writeGuestText(newRootfs, "root/file-becomes-dir/fresh.txt", "fresh child")
        oldRootfs.resolve("root/dir-becomes-file").mkdirs()
        writeGuestText(oldRootfs, "root/dir-becomes-file/old.txt", "old child")
        writeGuestText(newRootfs, "root/dir-becomes-file", "fresh file")
        writeGuestText(oldRootfs, "root/other.txt", "other")

        val failures = carryOverGuestHome(oldRootfs, newRootfs)

        assertTrue(failures.contains("root/file-becomes-dir"))
        assertTrue(failures.contains("root/dir-becomes-file"))
        assertTrue(newRootfs.resolve("root/file-becomes-dir").isDirectory)
        assertEquals("fresh child", newRootfs.resolve("root/file-becomes-dir/fresh.txt").readText())
        assertTrue(newRootfs.resolve("root/dir-becomes-file").isFile)
        assertEquals("fresh file", newRootfs.resolve("root/dir-becomes-file").readText())
        assertEquals("other", newRootfs.resolve("root/other.txt").readText())
    }

    @Test
    fun `does nothing when the old rootfs has no root directory`() {
        val oldRootfs = temporaryFolder.newFolder("old-no-home")
        val newRootfs = temporaryFolder.newFolder("new-no-home")

        assertEquals(emptyList<String>(), carryOverGuestHome(oldRootfs, newRootfs))

        assertFalse(newRootfs.resolve("root").exists())
    }

    @Test
    fun `keeps the executable bit of regular files`() {
        val oldRootfs = newRootfs("old-executable")
        val newRootfs = newRootfs("new-executable")
        val source = writeGuestText(oldRootfs, "root/bin/run", "#!/bin/sh\n")
        assumeTrue("platform cannot mark files executable", source.setExecutable(true, false))
        assumeTrue("platform does not report the executable bit", source.canExecute())

        assertTrue(carryOverGuestHome(oldRootfs, newRootfs).isEmpty())

        assertTrue(newRootfs.resolve("root/bin/run").canExecute())
    }

    @Test
    fun `a carried hash sidecar lets AndCode refresh its earlier GEMINI blurb`() {
        val oldRootfs = newRootfs("old-context")
        val newRootfs = newRootfs("new-context")
        installAndCodeAgentContext(oldRootfs, "old blurb".toByteArray())

        assertTrue(carryOverGuestHome(oldRootfs, newRootfs).isEmpty())
        assertEquals("old blurb", newRootfs.resolve("root/.gemini/GEMINI.md").readText())
        installAndCodeAgentContext(newRootfs, "new blurb".toByteArray())

        assertEquals("new blurb", newRootfs.resolve("root/.gemini/GEMINI.md").readText())
    }

    @Test
    fun `a carried hash sidecar still protects a GEMINI file the user edited`() {
        val oldRootfs = newRootfs("old-edited-context")
        val newRootfs = newRootfs("new-edited-context")
        installAndCodeAgentContext(oldRootfs, "old blurb".toByteArray())
        oldRootfs.resolve("root/.gemini/GEMINI.md").writeText("user edited")

        assertTrue(carryOverGuestHome(oldRootfs, newRootfs).isEmpty())
        installAndCodeAgentContext(newRootfs, "new blurb".toByteArray())

        assertEquals("user edited", newRootfs.resolve("root/.gemini/GEMINI.md").readText())
    }

    @Test
    fun `a link replaces a fresh directory when allowed`() {
        val oldRootfs = newRootfs("old-link-over-directory")
        val newRootfs = newRootfs("new-link-over-directory")
        writeGuestText(oldRootfs, "root/dotfiles/config/opencode/opencode.json", "old opencode")
        createSymlink(oldRootfs.resolve("root/.config"), Paths.get("dotfiles/config"))
        writeGuestText(newRootfs, "root/.config/opencode/opencode.json", "fresh opencode")

        val failures = carryOverGuestHome(oldRootfs, newRootfs, linksReplaceDirectories = true)

        assertTrue(failures.isEmpty())
        assertEquals(
            Paths.get("dotfiles/config"),
            Files.readSymbolicLink(newRootfs.resolve("root/.config").toPath()),
        )
        assertEquals(
            "old opencode",
            newRootfs.resolve("root/.config/opencode/opencode.json").readText(),
        )
    }

    @Test
    fun `a guest absolute link replaces a fresh directory without failing`() {
        val oldRootfs = newRootfs("old-absolute-link-over-directory")
        val newRootfs = newRootfs("new-absolute-link-over-directory")
        createSymlink(oldRootfs.resolve("root/.config"), Paths.get("/root/dotfiles/config"))
        writeGuestText(newRootfs, "root/.config/opencode/opencode.json", "fresh opencode")

        val failures = carryOverGuestHome(oldRootfs, newRootfs, linksReplaceDirectories = true)

        assertTrue(failures.isEmpty())
        assertEquals(
            Paths.get("/root/dotfiles/config"),
            Files.readSymbolicLink(newRootfs.resolve("root/.config").toPath()),
        )
        assertFalse(Files.exists(newRootfs.resolve("root/.config/opencode/opencode.json").toPath()))
    }

    @Test
    fun `replacing a fresh directory does not follow links inside it`() {
        val oldRootfs = newRootfs("old-replace-linked-tree")
        val newRootfs = newRootfs("new-replace-linked-tree")
        val outside = temporaryFolder.newFolder("outside-fresh-tree")
        outside.resolve("keep.txt").writeText("keep")
        val fresh = newRootfs.resolve("root/.config").apply { mkdirs() }
        createSymlink(fresh.resolve("escape"), outside.toPath())
        createSymlink(oldRootfs.resolve("root/.config"), Paths.get("dotfiles/config"))
        writeGuestText(oldRootfs, "root/dotfiles/config/opencode/opencode.json", "old opencode")

        val failures = carryOverGuestHome(oldRootfs, newRootfs, linksReplaceDirectories = true)

        assertTrue(failures.isEmpty())
        assertTrue(Files.isSymbolicLink(newRootfs.resolve("root/.config").toPath()))
        assertEquals("keep", outside.resolve("keep.txt").readText())
    }

    @Test
    fun `a fresh directory holding a keepFresh path is not replaced`() {
        val oldRootfs = newRootfs("old-keep-fresh-directory")
        val newRootfs = newRootfs("new-keep-fresh-directory")
        createSymlink(oldRootfs.resolve("root/.config"), Paths.get("dotfiles/config"))
        writeGuestText(oldRootfs, "root/dotfiles/config/opencode/opencode.json", "old opencode")
        writeGuestText(newRootfs, "root/.config/opencode/opencode.json", "fresh opencode")

        val failures =
            carryOverGuestHome(
                oldRootfs,
                newRootfs,
                keepFresh = setOf("root/.config/opencode/opencode.json"),
                linksReplaceDirectories = true,
            )

        assertTrue(failures.contains("root/.config"))
        assertFalse(Files.isSymbolicLink(newRootfs.resolve("root/.config").toPath()))
        assertEquals("fresh opencode", newRootfs.resolve("root/.config/opencode/opencode.json").readText())
    }

    @Test
    fun `a link over a fresh directory is refused by default`() {
        val oldRootfs = newRootfs("old-default-link-over-directory")
        val newRootfs = newRootfs("new-default-link-over-directory")
        createSymlink(oldRootfs.resolve("root/.config"), Paths.get("dotfiles/config"))
        writeGuestText(oldRootfs, "root/dotfiles/config/opencode/opencode.json", "old opencode")
        writeGuestText(newRootfs, "root/.config/opencode/opencode.json", "fresh opencode")

        val failures = carryOverGuestHome(oldRootfs, newRootfs)

        assertTrue(failures.contains("root/.config"))
        assertFalse(Files.isSymbolicLink(newRootfs.resolve("root/.config").toPath()))
        assertEquals("fresh opencode", newRootfs.resolve("root/.config/opencode/opencode.json").readText())
    }

    @Test
    fun `a link over a destination symlink is still refused when allowed`() {
        val oldRootfs = newRootfs("old-link-over-symlink")
        val newRootfs = newRootfs("new-link-over-symlink")
        val outside = temporaryFolder.newFolder("outside-link-over-symlink")
        createSymlink(oldRootfs.resolve("root/.config"), Paths.get("dotfiles/config"))
        createSymlink(newRootfs.resolve("root/.config"), outside.toPath())

        val failures = carryOverGuestHome(oldRootfs, newRootfs, linksReplaceDirectories = true)

        assertTrue(failures.contains("root/.config"))
        assertTrue(Files.isSymbolicLink(newRootfs.resolve("root/.config").toPath()))
        assertTrue(outside.listFiles().orEmpty().isEmpty())
    }

    private fun newRootfs(name: String): File =
        temporaryFolder.newFolder(name).apply {
            resolve("root").mkdirs()
        }

    private fun writeGuestText(
        rootfs: File,
        relativePath: String,
        content: String,
    ): File =
        rootfs.resolve(relativePath).apply {
            parentFile?.mkdirs()
            writeText(content)
        }

    private fun writeGuestBytes(
        rootfs: File,
        relativePath: String,
        content: ByteArray,
    ): File =
        rootfs.resolve(relativePath).apply {
            parentFile?.mkdirs()
            writeBytes(content)
        }

    private fun createSymlink(
        link: File,
        target: Path,
    ) {
        link.parentFile?.mkdirs()
        try {
            Files.createSymbolicLink(link.toPath(), target)
        } catch (error: IOException) {
            assumeTrue("symbolic links are unavailable: $error", false)
        } catch (error: UnsupportedOperationException) {
            assumeTrue("symbolic links are unavailable: $error", false)
        } catch (error: SecurityException) {
            assumeTrue("symbolic links are unavailable: $error", false)
        }
    }
}
