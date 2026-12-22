package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths

class AlpineHomeCarryOverTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `a dangling symlink does not cost the Alpine sign-ins`() {
        val oldRootfs = temporaryFolder.newFolder("old")
        val newRootfs = temporaryFolder.newFolder("new").apply { resolve("root").mkdirs() }
        val signIns =
            listOf(
                "root/.claude/.credentials.json",
                "root/.codex/auth.json",
                "root/.local/share/opencode/auth.json",
            )
        signIns.forEach { path ->
            val signIn = oldRootfs.resolve(path)
            signIn.parentFile?.mkdirs()
            signIn.writeText(path)
            // One beside every sign-in, so the walk meets one before it has reached the others,
            // whatever order the file system lists the directories in.
            createSymlink(signIn.resolveSibling("dangling"), "/not/a/path/on/the/host")
        }

        carryOverAlpineHome(oldRootfs, newRootfs)

        assertEquals(emptyList<String>(), signIns.filterNot { newRootfs.resolve(it).isFile })
    }

    @Test
    fun `download caches are left behind and the rest of the home is carried`() {
        val oldRootfs = temporaryFolder.newFolder("old-caches")
        val newRootfs = temporaryFolder.newFolder("new-caches")
        val caches =
            listOf(
                "root/.gradle/caches/modules/a.jar",
                "root/.gradle/wrapper/dists/gradle.zip",
                "root/.npm/_cacache/index",
                "root/.cache/pip/wheel",
            )
        val kept = listOf("root/.gradle/gradle.properties", "root/.npm/_logs/last.log", "root/.cache/uv/archive")
        (caches + kept).forEach { path ->
            oldRootfs.resolve(path).apply {
                parentFile?.mkdirs()
                writeText(path)
            }
        }

        carryOverAlpineHome(oldRootfs, newRootfs)

        assertEquals(emptyList<String>(), caches.filter { newRootfs.resolve(it).exists() })
        assertEquals(emptyList<String>(), kept.filterNot { newRootfs.resolve(it).isFile })
    }

    @Test
    fun `a symlink outside the rootfs is carried as a link`() {
        val oldRootfs = temporaryFolder.newFolder("old-outside-link")
        val newRootfs = temporaryFolder.newFolder("new-outside-link").apply { resolve("root").mkdirs() }
        val outside = temporaryFolder.newFile("outside-credentials.json").apply { writeText("outside content") }
        createSymlink(oldRootfs.resolve("root/.claude/.credentials.json"), outside.absolutePath)

        carryOverAlpineHome(oldRootfs, newRootfs)

        val carried = newRootfs.resolve("root/.claude/.credentials.json")
        assertTrue(Files.isSymbolicLink(carried.toPath()))
        assertEquals(outside.toPath(), Files.readSymbolicLink(carried.toPath()))
        assertEquals("outside content", outside.readText())
    }

    @Test
    fun `old agent settings replace the fresh defaults`() {
        val oldRootfs = temporaryFolder.newFolder("old-agent-settings")
        val newRootfs = temporaryFolder.newFolder("new-agent-settings")
        writeText(oldRootfs, "root/.claude.json", "old claude")
        writeText(oldRootfs, "root/.config/opencode/opencode.json", "old opencode")
        writeText(newRootfs, "root/.claude.json", "fresh claude")
        writeText(newRootfs, "root/.config/opencode/opencode.json", "fresh opencode")

        carryOverAlpineHome(oldRootfs, newRootfs)

        assertEquals("old claude", newRootfs.resolve("root/.claude.json").readText())
        assertEquals("old opencode", newRootfs.resolve("root/.config/opencode/opencode.json").readText())
    }

    @Test
    fun `a symlinked dotfiles directory replaces a fresh directory`() {
        val oldRootfs = temporaryFolder.newFolder("old-dotfiles-link")
        val newRootfs = temporaryFolder.newFolder("new-dotfiles-link")
        writeText(oldRootfs, "root/dotfiles/config/opencode/opencode.json", "old opencode")
        createSymlink(oldRootfs.resolve("root/.config"), "dotfiles/config")
        writeText(newRootfs, "root/.config/opencode/opencode.json", "fresh opencode")

        carryOverAlpineHome(oldRootfs, newRootfs)

        val config = newRootfs.resolve("root/.config")
        assertTrue(Files.isSymbolicLink(config.toPath()))
        assertEquals(Paths.get("dotfiles/config"), Files.readSymbolicLink(config.toPath()))
        assertEquals("old opencode", config.resolve("opencode/opencode.json").readText())
    }

    @Test
    fun `a PRoot hard link inside root still reads after activation`() {
        val runtime = temporaryFolder.newFolder("runtime")
        val active = runtime.resolve("environment")
        val staging = runtime.resolve("environment.staging")
        // --link2symlink stands in for a hard link with a symlink to an absolute host path.
        val backing = writeText(active.resolve("rootfs"), "root/repo/.l2s.object0001", "object")
        createSymlink(active.resolve("rootfs/root/repo/object"), backing.absolutePath)
        staging.resolve("rootfs/root").mkdirs()

        carryOverAlpineHome(active.resolve("rootfs"), staging.resolve("rootfs"))
        activateRuntimeEnvironment(active, staging, runtime.resolve("environment.rollback"), finalizeActivation = {})

        assertEquals("object", active.resolve("rootfs/root/repo/object").readText())
    }

    private fun writeText(
        rootfs: File,
        relativePath: String,
        content: String,
    ): File =
        rootfs.resolve(relativePath).apply {
            parentFile?.mkdirs()
            writeText(content)
        }

    private fun createSymlink(
        link: File,
        target: String,
    ) {
        link.parentFile?.mkdirs()
        try {
            Files.createSymbolicLink(link.toPath(), Paths.get(target))
        } catch (error: IOException) {
            assumeTrue("symbolic links are unavailable: $error", false)
        } catch (error: UnsupportedOperationException) {
            assumeTrue("symbolic links are unavailable: $error", false)
        }
    }
}
