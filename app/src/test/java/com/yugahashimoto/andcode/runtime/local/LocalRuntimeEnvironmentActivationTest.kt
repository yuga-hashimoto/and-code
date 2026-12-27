package com.yugahashimoto.andcode.runtime.local

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

class LocalRuntimeEnvironmentActivationTest {
    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `failed staging activation restores previous environment`() {
        val root = temporaryFolder.newFolder("runtime")
        val active =
            root.resolve("environment").apply {
                mkdirs()
                resolve("marker.txt").writeText("old")
            }
        val staging =
            root.resolve("environment.staging").apply {
                mkdirs()
                resolve("marker.txt").writeText("new")
            }
        val rollback = root.resolve("environment.rollback")
        var failed = false

        val error =
            runCatching {
                activateRuntimeEnvironment(
                    active = active,
                    staging = staging,
                    rollback = rollback,
                    moveDirectory = { source, destination ->
                        if (!failed && source.name == "environment.staging") {
                            failed = true
                            error("simulated activation failure")
                        }
                        require(source.renameTo(destination)) {
                            "move failed: $source -> $destination"
                        }
                    },
                    finalizeActivation = { error("must not finalize") },
                )
            }.exceptionOrNull()

        assertTrue(error?.message.orEmpty().contains("simulated"))
        assertEquals("old", active.resolve("marker.txt").readText())
        assertFalse(rollback.exists())
        assertTrue(staging.isDirectory)
        assertEquals("new", staging.resolve("marker.txt").readText())
    }

    @Test
    fun `finalization failure restores previous environment and removes failed active`() {
        val root = temporaryFolder.newFolder("runtime-finalizer")
        val active =
            root.resolve("environment").apply {
                mkdirs()
                resolve("marker.txt").writeText("old")
            }
        val staging =
            root.resolve("environment.staging").apply {
                mkdirs()
                resolve("marker.txt").writeText("new")
            }
        val rollback = root.resolve("environment.rollback")

        val error =
            runCatching {
                activateRuntimeEnvironment(
                    active = active,
                    staging = staging,
                    rollback = rollback,
                    finalizeActivation = { error("metadata finalization failed") },
                )
            }.exceptionOrNull()

        assertTrue(error?.message.orEmpty().contains("metadata"))
        assertEquals("old", active.resolve("marker.txt").readText())
        assertFalse(rollback.exists())
        assertFalse(staging.exists())
    }

    @Test
    fun `interrupted activation restores rollback environment and top metadata`() {
        val root = temporaryFolder.newFolder("runtime-interrupted")
        val active =
            root.resolve("environment").apply {
                mkdirs()
                resolve("marker.txt").writeText("new")
                resolve("metadata.json").writeText(json.encodeToString(metadata("1.19.0")))
            }
        val rollback =
            root.resolve("environment.rollback").apply {
                mkdirs()
                resolve("marker.txt").writeText("old")
                resolve("metadata.json").writeText(json.encodeToString(metadata("1.18.3")))
            }
        val topMetadata =
            root.resolve("metadata.json").apply {
                writeText(json.encodeToString(metadata("1.19.0")))
            }

        val recovered =
            recoverInterruptedRuntimeEnvironment(
                active = active,
                rollback = rollback,
                topLevelMetadata = topMetadata,
            )

        assertTrue(recovered)
        assertEquals("old", active.resolve("marker.txt").readText())
        assertEquals(
            "1.18.3",
            json.decodeFromString<LocalRuntimeMetadata>(topMetadata.readText()).version,
        )
        assertFalse(rollback.exists())
        assertFalse(root.resolve("environment.failed").exists())
    }

    @Test
    fun `successful activation removes rollback only after finalization`() {
        val root = temporaryFolder.newFolder("runtime-success")
        val active =
            root.resolve("environment").apply {
                mkdirs()
                resolve("marker.txt").writeText("old")
            }
        val staging =
            root.resolve("environment.staging").apply {
                mkdirs()
                resolve("marker.txt").writeText("new")
            }
        val rollback = root.resolve("environment.rollback")
        var observedRollback = false

        activateRuntimeEnvironment(
            active = active,
            staging = staging,
            rollback = rollback,
            finalizeActivation = {
                observedRollback = rollback.resolve("marker.txt").readText() == "old"
                assertEquals("new", it.resolve("marker.txt").readText())
            },
        )

        assertTrue(observedRollback)
        assertEquals("new", active.resolve("marker.txt").readText())
        assertFalse(rollback.exists())
        assertFalse(staging.exists())
    }

    @Test
    fun `activation converts proot hard link symlinks to relative paths`() {
        val root = temporaryFolder.newFolder("runtime-links")
        val active = root.resolve("environment")
        val staging = root.resolve("environment.staging").apply { mkdirs() }
        val bin = staging.resolve("rootfs/usr/bin").apply { mkdirs() }
        val backing = bin.resolve(".l2s.unzip.0002").apply { writeText("binary") }
        val intermediary = bin.resolve(".l2s.unzip")
        val executable = bin.resolve("unzip")
        Files.createSymbolicLink(intermediary.toPath(), backing.toPath().toAbsolutePath())
        Files.createSymbolicLink(executable.toPath(), intermediary.toPath().toAbsolutePath())

        activateRuntimeEnvironment(
            active = active,
            staging = staging,
            rollback = root.resolve("environment.rollback"),
            finalizeActivation = {},
        )

        val activatedExecutable = active.resolve("rootfs/usr/bin/unzip")
        assertFalse(Files.readSymbolicLink(activatedExecutable.toPath()).isAbsolute)
        assertEquals("binary", activatedExecutable.readText())
    }

    @Test
    fun `normalization repairs links left behind by an older staging activation`() {
        val root = temporaryFolder.newFolder("runtime-stale-links")
        val active = root.resolve("environment").apply { mkdirs() }
        val bin = active.resolve("rootfs/usr/bin").apply { mkdirs() }
        val backing = bin.resolve(".l2s.unzip.0002").apply { writeText("binary") }
        val staleRoot = root.resolve("environment.staging").toPath().toAbsolutePath()
        val executable = bin.resolve("unzip")
        Files.createSymbolicLink(
            executable.toPath(),
            staleRoot.resolve("rootfs/usr/bin/${backing.name}"),
        )

        normalizeRuntimeSymlinks(active)

        assertFalse(Files.readSymbolicLink(executable.toPath()).isAbsolute)
        assertEquals("binary", executable.readText())
        assertTrue(active.resolve(".internal-symlinks-relative").isFile)
    }

    @Test
    fun `hard links of a Debian environment that was renamed twice work again`() {
        val root = temporaryFolder.newFolder("runtime-debian-links").canonicalFile
        // The app can spell its folder in another way than PRoot does.
        val spelling = temporaryFolder.root.resolve("other-spelling")
        Files.createSymbolicLink(spelling.toPath(), root.toPath())
        val temporaryNames =
            listOf(
                "$root/environment.staging/antigravity-rootfs.new-4711",
                // What the normalization made of the same path where both spell it alike.
                "../../../antigravity-rootfs.new-4711",
            )
        temporaryNames.forEach { temporaryName ->
            val active = root.resolve("environment").apply { deleteRecursively() }
            val rootfs = active.resolve("antigravity-rootfs")
            debianWithPerl(rootfs, temporaryName)
            val own = Files.createSymbolicLink(rootfs.resolve("own").toPath(), Paths.get("/sdcard/antigravity-rootfs.new-1/notes"))

            repairDebianHardLinks(spelling.resolve("environment"))

            val bin = rootfs.resolve("usr/bin")
            assertEquals("perl", bin.resolve("perl").readText())
            assertEquals("$bin/.l2s.perl0001", Files.readSymbolicLink(bin.resolve("perl").toPath()).toString())
            assertEquals("$bin/.l2s.perl0001.0002", Files.readSymbolicLink(bin.resolve(".l2s.perl0001").toPath()).toString())
            assertEquals(setOf("perl", ".l2s.perl0001", ".l2s.perl0001.0002"), bin.list().orEmpty().toSet())
            assertEquals("/sdcard/antigravity-rootfs.new-1/notes", Files.readSymbolicLink(own).toString())
        }
    }

    @Test
    fun `a Debian environment that was renamed before the activation keeps its hard links`() {
        val root = temporaryFolder.newFolder("runtime-debian-activation").canonicalFile
        val active = root.resolve("environment")
        val staging = root.resolve("environment.staging")
        debianWithPerl(staging.resolve("antigravity-rootfs"), "$staging/antigravity-rootfs.new-4711")

        activateRuntimeEnvironment(active, staging, root.resolve("environment.rollback"), finalizeActivation = {})

        // PRoot follows the one rename that is left, the one of the staging folder.
        val perl = Files.readSymbolicLink(active.resolve("antigravity-rootfs/usr/bin/perl").toPath()).toString()
        assertEquals("$staging/antigravity-rootfs/usr/bin/.l2s.perl0001", perl)
        // So the first command after an installation does not wait for another search.
        assertTrue(active.resolve(".debian-hard-links-repaired").isFile)
    }

    /** Perl as dpkg installs it under PRoot, in a folder that was called [temporaryName] then. */
    private fun debianWithPerl(
        rootfs: File,
        temporaryName: String,
    ) {
        val bin = rootfs.resolve("usr/bin").apply { mkdirs() }
        bin.resolve(".l2s.perl0001.0002").writeText("perl")
        Files.createSymbolicLink(bin.resolve(".l2s.perl0001").toPath(), Paths.get("$temporaryName/usr/bin/.l2s.perl0001.0002"))
        Files.createSymbolicLink(bin.resolve("perl").toPath(), Paths.get("$temporaryName/usr/bin/.l2s.perl0001"))
    }

    @Test
    fun `the hard links of a Debian environment are looked through once`() {
        val active = temporaryFolder.newFolder("runtime-debian-once").resolve("environment")
        val rootfs = active.resolve("antigravity-rootfs").apply { mkdirs() }
        repairDebianHardLinks(active)
        debianWithPerl(rootfs, "$active.staging/antigravity-rootfs.new-4711")

        repairDebianHardLinks(active)

        assertFalse(rootfs.resolve("usr/bin/perl").exists())
    }

    @Test
    fun `normalization skips directories it cannot open`() {
        val root = temporaryFolder.newFolder("runtime-unreadable")
        val active = root.resolve("environment").apply { mkdirs() }
        val rootfs = active.resolve("rootfs").apply { mkdirs() }
        // PRoot's bind-mount points come out of the guest tarball with no permissions at all, and
        // the app's own uid cannot open them either. Walking must skip them, not give up.
        val mountPoint = rootfs.resolve("system").apply { mkdirs() }
        assumeTrue(mountPoint.setReadable(false, false) && !mountPoint.canRead())
        val bin = rootfs.resolve("usr/bin").apply { mkdirs() }
        val backing = bin.resolve(".l2s.unzip.0002").apply { writeText("binary") }
        val executable = bin.resolve("unzip")
        Files.createSymbolicLink(
            executable.toPath(),
            root.resolve("environment.staging").toPath().toAbsolutePath().resolve("rootfs/usr/bin/${backing.name}"),
        )

        try {
            normalizeRuntimeSymlinks(active)
        } finally {
            mountPoint.setReadable(true, false)
        }

        assertFalse(Files.readSymbolicLink(executable.toPath()).isAbsolute)
        assertEquals("binary", executable.readText())
        assertTrue(active.resolve(".internal-symlinks-relative").isFile)
    }

    @Test
    fun `activation keeps what a link in the old environment points to`() {
        val root = temporaryFolder.newFolder("runtime-old-link")
        val active = root.resolve("environment")
        val staging = root.resolve("environment.staging").apply { mkdirs() }
        val storage = temporaryFolder.newFolder("device-storage-old").apply { resolve("photo.jpg").writeText("photo") }
        linkIntoRootHome(active, storage)

        activateRuntimeEnvironment(active, staging, root.resolve("environment.rollback"), finalizeActivation = {})

        assertEquals("photo", storage.resolve("photo.jpg").readText())
        assertFalse(root.resolve("environment.rollback").exists())
    }

    @Test
    fun `a failed activation keeps what a link in the new environment points to`() {
        val root = temporaryFolder.newFolder("runtime-new-link")
        val active = root.resolve("environment").apply { mkdirs() }
        val staging = root.resolve("environment.staging")
        val storage = temporaryFolder.newFolder("device-storage-new").apply { resolve("photo.jpg").writeText("photo") }
        linkIntoRootHome(staging, storage)

        runCatching {
            activateRuntimeEnvironment(
                active = active,
                staging = staging,
                rollback = root.resolve("environment.rollback"),
                finalizeActivation = { error("metadata finalization failed") },
            )
        }

        assertEquals("photo", storage.resolve("photo.jpg").readText())
    }

    @Test
    fun `deleting a tree removes a link at its root without touching the target`() {
        val storage = temporaryFolder.newFolder("device-storage-root").apply { resolve("photo.jpg").writeText("photo") }
        val link = temporaryFolder.root.resolve("linked-tree")
        Files.createSymbolicLink(link.toPath(), storage.toPath())

        assertTrue(deleteTreeWithoutFollowingLinks(link))

        assertFalse(Files.isSymbolicLink(link.toPath()))
        assertEquals("photo", storage.resolve("photo.jpg").readText())
    }

    @Test
    fun `deleting a tree removes an empty directory that cannot be opened`() {
        val tree = temporaryFolder.newFolder("tree-with-mount-point")
        val mountPoint = tree.resolve("rootfs/proc").apply { mkdirs() }
        mountPoint.setReadable(false, false)
        mountPoint.setExecutable(false, false)
        try {
            assumeTrue("the platform still lets this user open the directory", !mountPoint.canRead())

            assertTrue(deleteTreeWithoutFollowingLinks(tree))

            assertFalse(tree.exists())
        } finally {
            mountPoint.setReadable(true, false)
            mountPoint.setExecutable(true, false)
        }
    }

    @Test
    fun `fresh rootfs setup creates tmp and sets mode 01777 with sticky bit`() {
        val rootfs = temporaryFolder.newFolder("fresh-rootfs")
        val chmodCalls = mutableListOf<Pair<File, Int>>()

        configureBaseRootfsLayout(rootfs) { path, mode ->
            chmodCalls += path to mode
        }

        val tmpDir = File(rootfs, "tmp")
        assertTrue(tmpDir.isDirectory)
        assertEquals(listOf(tmpDir to 0b1_111_111_111), chmodCalls)
        assertEquals(1023, chmodCalls.single().second)
    }

    @Test
    fun `activation creates missing rootfs tmp and sets mode 01777 on guest rootfs directories`() {
        val root = temporaryFolder.newFolder("runtime-tmp-sticky")
        val active = root.resolve("environment")
        val staging = root.resolve("environment.staging").apply { mkdirs() }
        staging.resolve("rootfs").mkdirs()
        staging.resolve("antigravity-rootfs").mkdirs()
        val chmodCalls = mutableListOf<Pair<File, Int>>()

        activateRuntimeEnvironment(
            active = active,
            staging = staging,
            rollback = root.resolve("environment.rollback"),
            chmod = { path, mode -> chmodCalls += path to mode },
            finalizeActivation = {},
        )

        val expectedTmpDirs =
            listOf(
                File(active, "rootfs/tmp"),
                File(active, "antigravity-rootfs/tmp"),
            )
        expectedTmpDirs.forEach { assertTrue(it.isDirectory) }
        assertEquals(expectedTmpDirs.map { it to 0b1_111_111_111 }, chmodCalls)
    }

    @Test
    fun `existing environment repair reapplies mode 01777 to pre-existing tmp directory`() {
        val active = temporaryFolder.newFolder("existing-environment")
        val existingTmp = active.resolve("rootfs/tmp").apply { mkdirs() }
        val chmodCalls = mutableListOf<Pair<File, Int>>()

        ensureEnvironmentGuestTmpDirectories(active) { path, mode ->
            chmodCalls += path to mode
        }

        assertEquals(listOf(existingTmp to 0b1_111_111_111), chmodCalls)
    }

    @Test
    fun `ensureGuestTmpDirectory handles chmod LinkageError gracefully`() {
        val rootfs = temporaryFolder.newFolder("fallback-rootfs")

        ensureGuestTmpDirectory(rootfs) { _, _ ->
            throw LinkageError("android.system.Os unavailable on host JVM")
        }

        val tmpDir = File(rootfs, "tmp")
        assertTrue(tmpDir.isDirectory)
        assertTrue(tmpDir.canRead())
        assertTrue(tmpDir.canWrite())
        assertTrue(tmpDir.canExecute())
    }

    private fun linkIntoRootHome(
        environment: java.io.File,
        target: java.io.File,
    ) {
        val home = environment.resolve("rootfs/root").apply { mkdirs() }
        Files.createSymbolicLink(home.resolve("storage").toPath(), target.toPath())
    }

    private fun metadata(version: String) =
        LocalRuntimeMetadata(
            version = version,
            installedAt = 123,
            runtimeVersion = "2026.07.18.1",
            abi = "arm64-v8a",
        )
}
