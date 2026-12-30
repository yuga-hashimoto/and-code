package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.LocalAgent
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DevelopmentToolGroupsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

    @Test
    fun `all groups together are exactly the existing Alpine and Debian optional packages`() {
        val expectedAlpine =
            setOf(
                "tree",
                "file",
                "less",
                "nano",
                "vim",
                "github-cli",
                "openjdk17",
                "py3-pip",
                "nodejs",
                "npm",
                "make",
                "cmake",
                "gcc",
                "g++",
                "musl-dev",
                "pkgconf",
                "patch",
                "zip",
                "unzip",
                "sqlite",
                "go",
                "gcompat",
                "util-linux",
            )
        val expectedDebian =
            setOf(
                "tree",
                "file",
                "less",
                "nano",
                "vim",
                "gh",
                "openjdk-17-jdk-headless",
                "gradle",
                "python3-pip",
                "nodejs",
                "npm",
                "make",
                "cmake",
                "gcc",
                "g++",
                "libc6-dev",
                "pkg-config",
                "patch",
                "zip",
                "unzip",
                "sqlite3",
                "golang-go",
                "util-linux",
            )

        val alpine = DevelopmentToolGroup.alpinePackages(DevelopmentToolGroup.ALL)
        val debian = DevelopmentToolGroup.debianPackages(DevelopmentToolGroup.ALL)

        assertEquals(expectedAlpine, alpine.toSet())
        assertEquals(expectedAlpine.size, alpine.size)
        assertEquals(expectedDebian, debian.toSet())
        assertEquals(expectedDebian.size, debian.size)
        assertEquals(alpine, LocalRuntimeInstaller.OPTIONAL_DEVELOPMENT_PACKAGES)
        assertEquals(debian, DebianRootfsInstaller.OPTIONAL_DEVELOPMENT_PACKAGES)
    }

    @Test
    fun `approximate sizes include Debian only when requested and Gradle belongs only to Android and Java`() {
        assertEquals(90, DevelopmentToolGroup.BASICS.approximateSizeMb(includeDebian = false))
        assertEquals(185, DevelopmentToolGroup.BASICS.approximateSizeMb(includeDebian = true))
        assertEquals(430, DevelopmentToolGroup.ANDROID_JAVA.approximateSizeMb(includeDebian = false))
        assertEquals(835, DevelopmentToolGroup.ANDROID_JAVA.approximateSizeMb(includeDebian = true))
        assertEquals(65, DevelopmentToolGroup.NODE_JS.approximateSizeMb(includeDebian = false))
        assertEquals(260, DevelopmentToolGroup.NODE_JS.approximateSizeMb(includeDebian = true))
        assertEquals(6, DevelopmentToolGroup.PYTHON.approximateSizeMb(includeDebian = false))
        assertEquals(18, DevelopmentToolGroup.PYTHON.approximateSizeMb(includeDebian = true))
        assertEquals(290, DevelopmentToolGroup.C_CPP.approximateSizeMb(includeDebian = false))
        assertEquals(610, DevelopmentToolGroup.C_CPP.approximateSizeMb(includeDebian = true))
        assertEquals(350, DevelopmentToolGroup.GO.approximateSizeMb(includeDebian = false))
        assertEquals(810, DevelopmentToolGroup.GO.approximateSizeMb(includeDebian = true))

        assertTrue(DevelopmentToolGroup.includesGradle(setOf(DevelopmentToolGroup.ANDROID_JAVA)))
        assertFalse(DevelopmentToolGroup.includesGradle(DevelopmentToolGroup.ALL - DevelopmentToolGroup.ANDROID_JAVA))
    }

    @Test
    fun `legacy metadata flags derive installed groups as all, none, or all when absent`() {
        val flagTrue =
            json.decodeFromString<LocalRuntimeMetadata>(
                """{"version":"1.17.20","installedAt":1,"fullDevelopmentToolsInstalled":true}""",
            )
        val flagFalse =
            json.decodeFromString<LocalRuntimeMetadata>(
                """{"version":"1.17.20","installedAt":1,"fullDevelopmentToolsInstalled":false}""",
            )
        val noFlag =
            json.decodeFromString<LocalRuntimeMetadata>(
                """{"version":"1.17.20","installedAt":1}""",
            )
        val antigravityFlagTrue =
            json.decodeFromString<LocalRuntimeMetadata>(
                """{"version":"1.17.20","installedAt":1,"components":["opencode","antigravity"],""" +
                    """"fullDevelopmentToolsInstalled":true,"fullDebianDevelopmentToolsInstalled":true}""",
            )

        assertEquals(DevelopmentToolGroup.ALL, flagTrue.installedAlpineToolGroups())
        assertEquals(emptySet<DevelopmentToolGroup>(), flagFalse.installedAlpineToolGroups())
        assertEquals(DevelopmentToolGroup.ALL, noFlag.installedAlpineToolGroups())
        assertEquals(emptySet<DevelopmentToolGroup>(), noFlag.installedDebianToolGroups())
        assertEquals(DevelopmentToolGroup.ALL, antigravityFlagTrue.installedDebianToolGroups())
        assertTrue(antigravityFlagTrue.hasFullDevelopmentTools())
    }

    @Test
    fun `unknown group ids in metadata are ignored`() {
        val decoded =
            json.decodeFromString<LocalRuntimeMetadata>(
                """{"version":"1.17.20","installedAt":1,"components":["opencode","antigravity"],""" +
                    """"installedToolGroups":["nodejs","future-rust"],""" +
                    """"installedDebianToolGroups":["nodejs","unknown"],""" +
                    """"excludedToolGroupsOnRebuild":["nodejs","ghost"]}""",
            )

        assertEquals(setOf(DevelopmentToolGroup.NODE_JS), decoded.installedAlpineToolGroups())
        assertEquals(setOf(DevelopmentToolGroup.NODE_JS), decoded.installedDebianToolGroups())
        assertEquals(setOf(DevelopmentToolGroup.NODE_JS), decoded.excludedDevelopmentToolGroupsOnRebuild())
    }

    @Test
    fun `new metadata keeps legacy boolean flags consistent for older app versions`() {
        val base =
            LocalRuntimeMetadata(
                version = "1.19.6",
                installedAt = 1L,
                components = setOf(LocalAgent.OPEN_CODE.id, LocalAgent.ANTIGRAVITY.id),
            )

        val partial =
            base.withToolGroups(
                alpine = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS),
                debian = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS),
            )
        val partialJson = json.parseToJsonElement(json.encodeToString(partial)).jsonObject
        assertFalse(partialJson.getValue("fullDevelopmentToolsInstalled").jsonPrimitive.boolean)
        assertFalse(partialJson.getValue("fullDebianDevelopmentToolsInstalled").jsonPrimitive.boolean)

        val alpineOnlyFull =
            base.withToolGroups(
                alpine = DevelopmentToolGroup.ALL,
                debian = setOf(DevelopmentToolGroup.BASICS),
            )
        val alpineOnlyJson = json.parseToJsonElement(json.encodeToString(alpineOnlyFull)).jsonObject
        assertTrue(alpineOnlyJson.getValue("fullDevelopmentToolsInstalled").jsonPrimitive.boolean)
        assertFalse(alpineOnlyJson.getValue("fullDebianDevelopmentToolsInstalled").jsonPrimitive.boolean)

        val bothFull =
            base.withToolGroups(
                alpine = DevelopmentToolGroup.ALL,
                debian = DevelopmentToolGroup.ALL,
            )
        val bothFullJson = json.parseToJsonElement(json.encodeToString(bothFull)).jsonObject
        assertTrue(bothFullJson.getValue("fullDevelopmentToolsInstalled").jsonPrimitive.boolean)
        assertTrue(bothFullJson.getValue("fullDebianDevelopmentToolsInstalled").jsonPrimitive.boolean)
    }

    @Test
    fun `failed Alpine, Debian, or Gradle install leaves metadata unchanged`() {
        val runtimeDir =
            prepareRuntimeDirectory(
                components = setOf(LocalAgent.OPEN_CODE.id, LocalAgent.ANTIGRAVITY.id),
                alpineGroups = setOf(DevelopmentToolGroup.BASICS),
                debianGroups = setOf(DevelopmentToolGroup.BASICS),
            )
        val originalJson = File(runtimeDir, "metadata.json").readText()

        val alpineFailure =
            runCatching {
                applyDevelopmentToolGroupInstall(
                    runtimeDirectory = runtimeDir,
                    groups = setOf(DevelopmentToolGroup.NODE_JS),
                    json = json,
                    installAlpine = { _, _ -> error("apk failed") },
                    installDebian = { _, _ -> error("should not run") },
                    unpackGradle = { error("should not run") },
                )
            }
        assertTrue(alpineFailure.isFailure)
        assertEquals("apk failed", alpineFailure.exceptionOrNull()?.message)
        assertEquals(originalJson, File(runtimeDir, "metadata.json").readText())

        val debianFailure =
            runCatching {
                applyDevelopmentToolGroupInstall(
                    runtimeDirectory = runtimeDir,
                    groups = setOf(DevelopmentToolGroup.NODE_JS),
                    json = json,
                    installAlpine = { _, _ -> },
                    installDebian = { _, _ -> error("apt-get failed") },
                    unpackGradle = { error("should not run") },
                )
            }
        assertTrue(debianFailure.isFailure)
        assertEquals("apt-get failed", debianFailure.exceptionOrNull()?.message)
        assertEquals(originalJson, File(runtimeDir, "metadata.json").readText())

        val gradleFailure =
            runCatching {
                applyDevelopmentToolGroupInstall(
                    runtimeDirectory = runtimeDir,
                    groups = setOf(DevelopmentToolGroup.ANDROID_JAVA),
                    json = json,
                    installAlpine = { _, _ -> },
                    installDebian = { _, _ -> },
                    unpackGradle = { error("zip corrupted") },
                )
            }
        assertTrue(gradleFailure.isFailure)
        assertEquals("zip corrupted", gradleFailure.exceptionOrNull()?.message)
        assertEquals(originalJson, File(runtimeDir, "metadata.json").readText())
    }

    @Test
    fun `successful group install updates Alpine and Debian independently and unpacks Gradle only for Android and Java`() {
        val runtimeDir =
            prepareRuntimeDirectory(
                components = setOf(LocalAgent.OPEN_CODE.id, LocalAgent.ANTIGRAVITY.id),
                alpineGroups = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.ANDROID_JAVA),
                debianGroups = setOf(DevelopmentToolGroup.BASICS),
                excludedOnRebuild = setOf(DevelopmentToolGroup.BASICS),
            )
        var installedAlpine = emptySet<DevelopmentToolGroup>()
        var installedDebian = emptySet<DevelopmentToolGroup>()
        var gradleUnpacked = false

        val updated =
            applyDevelopmentToolGroupInstall(
                runtimeDirectory = runtimeDir,
                groups = setOf(DevelopmentToolGroup.ANDROID_JAVA, DevelopmentToolGroup.NODE_JS),
                json = json,
                installAlpine = { _, groups -> installedAlpine = groups },
                installDebian = { _, groups -> installedDebian = groups },
                unpackGradle = { gradleUnpacked = true },
            )

        assertEquals(setOf(DevelopmentToolGroup.NODE_JS), installedAlpine)
        assertEquals(setOf(DevelopmentToolGroup.ANDROID_JAVA, DevelopmentToolGroup.NODE_JS), installedDebian)
        assertFalse(gradleUnpacked)
        val onDisk = json.decodeFromString<LocalRuntimeMetadata>(File(runtimeDir, "metadata.json").readText())
        assertEquals(updated, onDisk)
        assertEquals(
            setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.ANDROID_JAVA, DevelopmentToolGroup.NODE_JS),
            onDisk.installedAlpineToolGroups(),
        )
        assertEquals(
            setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.ANDROID_JAVA, DevelopmentToolGroup.NODE_JS),
            onDisk.installedDebianToolGroups(),
        )
        assertEquals(setOf(DevelopmentToolGroup.BASICS), onDisk.excludedDevelopmentToolGroupsOnRebuild())
    }

    @Test
    fun `installing a group again clears it from excluded groups on rebuild and writes metadata to disk`() {
        val runtimeDir =
            prepareRuntimeDirectory(
                components = setOf(LocalAgent.OPEN_CODE.id, LocalAgent.ANTIGRAVITY.id),
                alpineGroups = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS, DevelopmentToolGroup.GO),
                debianGroups = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.GO),
                excludedOnRebuild = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS),
            )
        var installedAlpine = emptySet<DevelopmentToolGroup>()
        var installedDebian = emptySet<DevelopmentToolGroup>()

        val updated =
            applyDevelopmentToolGroupInstall(
                runtimeDirectory = runtimeDir,
                groups = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS),
                json = json,
                installAlpine = { _, groups -> installedAlpine = groups },
                installDebian = { _, groups -> installedDebian = groups },
                unpackGradle = { error("should not unpack Gradle") },
            )

        assertEquals(emptySet<DevelopmentToolGroup>(), installedAlpine)
        assertEquals(setOf(DevelopmentToolGroup.NODE_JS), installedDebian)
        val onDisk = json.decodeFromString<LocalRuntimeMetadata>(File(runtimeDir, "metadata.json").readText())
        assertEquals(updated, onDisk)
        assertEquals(emptySet<DevelopmentToolGroup>(), onDisk.excludedDevelopmentToolGroupsOnRebuild())
        assertTrue(onDisk.toolGroupsChosen)
        assertEquals(
            setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS, DevelopmentToolGroup.GO),
            onDisk.installedDebianToolGroups(),
        )
    }

    @Test
    fun `runtime manager derives environment state from metadata without exposing raw flags`() {
        val runtimeDir =
            prepareRuntimeDirectory(
                components = setOf(LocalAgent.OPEN_CODE.id, LocalAgent.ANTIGRAVITY.id),
                alpineGroups = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS),
                debianGroups = setOf(DevelopmentToolGroup.BASICS),
                excludedOnRebuild = setOf(DevelopmentToolGroup.BASICS),
            )
        val manager = LocalRuntimeManager(runtimeDirectory = runtimeDir, abi = "arm64-v8a")

        val state = manager.environmentState()

        assertTrue(state.environmentInstalled)
        assertTrue(state.includesDebian)
        assertEquals(setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS), state.installedAlpineToolGroups)
        assertEquals(setOf(DevelopmentToolGroup.BASICS), state.installedDebianToolGroups)
        assertEquals(setOf(DevelopmentToolGroup.BASICS), state.excludedToolGroupsOnRebuild)
        assertFalse(manager.fullDevelopmentToolsInstalled())
    }

    @Test
    fun `saving a choice fails at once while an install runs and works again afterwards`() =
        runTest {
            val mutex = Mutex(locked = true)
            var saved = 0

            val refused = runCatching { withFreeRuntimeInstallLock(mutex, { "install is running" }) { saved++ } }

            assertEquals("install is running", refused.exceptionOrNull()?.message)
            assertEquals(0, saved)
            assertTrue(mutex.isLocked)

            mutex.unlock()
            withFreeRuntimeInstallLock(mutex, { "install is running" }) { saved++ }
            assertEquals(1, saved)
            assertFalse(mutex.isLocked)
        }

    private fun prepareRuntimeDirectory(
        components: Set<String>,
        alpineGroups: Set<DevelopmentToolGroup>,
        debianGroups: Set<DevelopmentToolGroup>,
        excludedOnRebuild: Set<DevelopmentToolGroup> = emptySet(),
    ): File {
        val dir = temporaryFolder.newFolder("runtime-tool-groups")
        File(dir, "environment/rootfs").mkdirs()
        if (LocalAgent.ANTIGRAVITY.id in components) {
            File(dir, "environment/antigravity-rootfs").mkdirs()
        }
        val metadata =
            LocalRuntimeMetadata(
                version = "1.19.6",
                installedAt = 1L,
                components = components,
            ).withToolGroups(
                alpine = alpineGroups,
                debian = debianGroups,
                excludedOnRebuild = excludedOnRebuild,
            )
        File(dir, "metadata.json").writeText(json.encodeToString(metadata))
        return dir
    }
}
