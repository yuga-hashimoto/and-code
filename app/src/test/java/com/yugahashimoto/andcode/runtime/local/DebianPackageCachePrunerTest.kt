package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class DebianPackageCachePrunerTest {
    @get:Rule
    val runtime = TemporaryFolder()

    private val now = System.currentTimeMillis()

    private fun file(
        path: String,
        text: String = "x",
    ): File =
        File(runtime.root, path).apply {
            parentFile?.mkdirs()
            writeText(text)
        }

    private fun archive(name: String): File = file("cache/apt/archives/$name")

    private fun debianWith(vararg packages: Pair<String, String>) =
        file(
            "$ROOTFS/var/lib/dpkg/status",
            packages.joinToString("\n") { (name, status) -> "Package: $name\nStatus: $status\nVersion: 1.0\n" },
        )

    private fun prune(daysSinceLastDownload: Long = 8): Int {
        File(runtime.root, "cache/apt/archives").setLastModified(now - TimeUnit.DAYS.toMillis(daysSinceLastDownload))
        return DebianPackageCachePruner.prune(runtime.root, now)
    }

    @Test
    fun `packages the environment does not have go and the others stay`() {
        debianWith(
            "git" to "install ok installed",
            "libssl3" to "install ok half-configured",
            "nodejs" to "hold ok installed",
            "vim" to "deinstall ok config-files",
        )
        val kept = listOf("git_1%3a2.39.5-0_arm64.deb", "libssl3_3.0.15_arm64.deb", "nodejs_18.19.0_arm64.deb", "lock").map(::archive)
        val gone = listOf("openjdk-17-jdk-headless_17.0.13_arm64.deb", "vim_9.0_arm64.deb", "git-lfs_3.3.0_arm64.deb").map(::archive)

        assertEquals(3, prune())

        assertTrue(kept.all { it.exists() })
        assertFalse(gone.any { it.exists() })
    }

    @Test
    fun `recent downloads stay for an install that was interrupted`() {
        debianWith("git" to "install ok installed")
        val downloaded = archive("golang-1.19-go_1.19.8_arm64.deb")

        assertEquals(0, prune(daysSinceLastDownload = 6))

        assertTrue(downloaded.exists())
    }

    @Test
    fun `nothing goes while an install is running`() =
        runTest {
            debianWith("git" to "install ok installed")
            val downloaded = archive("golang-1.19-go_1.19.8_arm64.deb")
            val listCache = file("$ROOTFS/var/cache/apt/pkgcache.bin")

            RuntimeCacheGuard.whileInstalling { assertEquals(0, prune()) }

            assertTrue(downloaded.exists())
            assertTrue(listCache.exists())
        }

    @Test
    fun `nothing goes without a Debian environment to compare with`() {
        val downloaded = archive("git_2.39.5_arm64.deb")

        assertEquals(0, prune())

        assertTrue(downloaded.exists())
    }

    @Test
    fun `list caches go only once their lists are gone`() {
        val caches = listOf("pkgcache.bin", "srcpkgcache.bin").map { file("$ROOTFS/var/cache/apt/$it") }
        val list = file("$ROOTFS/var/lib/apt/lists/deb.debian.org_debian_dists_bookworm_main_binary-arm64_Packages.lz4")

        assertEquals(0, prune())
        assertTrue(caches.all { it.exists() })

        list.delete()
        assertEquals(2, prune())
        assertFalse(caches.any { it.exists() })
    }

    private companion object {
        const val ROOTFS = "environment/antigravity-rootfs"
    }
}
