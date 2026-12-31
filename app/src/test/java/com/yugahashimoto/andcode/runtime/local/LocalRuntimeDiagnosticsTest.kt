package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Paths

private const val TEST_RUNTIME_ABI = "arm64-v8a"

class LocalRuntimeDiagnosticsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `leaving the screen stops the scan before the next command`() =
        runBlocking {
            var commands = 0
            val scan =
                launch {
                    val collector =
                        LocalRuntimeDiagnosticsCollector(
                            runtimeDirectory = temporaryFolder.newFolder("cancelled"),
                            abi = TEST_RUNTIME_ABI,
                            statusProvider = { LocalRuntimeStatus.Ready("1.0") },
                            processMetricsProvider = { null },
                            commandExecutor = {
                                commands++
                                cancel()
                                LocalRuntimeCommandResult(0, "done")
                            },
                        )
                    collector.collectForScreen(false) {}
                }
            scan.join()
            assertTrue(scan.isCancelled)
            assertEquals(1, commands)
        }

    @Test
    fun `storage progress reports cumulative bytes without publishing every file`() {
        val dir = temporaryFolder.newFolder("progress")
        repeat(5) { dir.resolve("file$it").writeBytes(ByteArray(10)) }
        var clock = 0L
        val totals = mutableListOf<Long>()
        val finalBytes =
            dir.recursiveFileBytes(nowNanos = {
                clock += 60_000_000L
                clock
            }) { totals.add(it) }
        assertEquals(listOf(20L, 40L), totals)
        assertEquals(50L, finalBytes)
    }

    @Test
    fun `screen streams storage and tools and reuses checks until refresh or install changes`() =
        runBlocking {
            val runtime = temporaryFolder.newFolder("screen")
            val data = runtime.resolve("data").apply { writeBytes(ByteArray(10)) }
            var installedGroups = emptySet<DevelopmentToolGroup>()
            var commands = 0
            var free = 100L
            val collector =
                LocalRuntimeDiagnosticsCollector(
                    runtimeDirectory = runtime,
                    abi = TEST_RUNTIME_ABI,
                    statusProvider = { LocalRuntimeStatus.Ready("1.0") },
                    processMetricsProvider = { null },
                    freeBytesProvider = { free },
                    installedToolGroupsProvider = { installedGroups },
                    commandExecutor = {
                        commands++
                        LocalRuntimeCommandResult(0, "ok")
                    },
                )
            val updates = mutableListOf<LocalRuntimeDiagnostics>()
            val first = collector.collectForScreen(false) { updates.add(it) }
            assertTrue(updates.first().storageScanning)
            assertTrue(updates.first().tools.isEmpty())
            assertEquals(100L, updates.first().freeBytes)
            assertEquals((0..first.tools.size).toList(), updates.map { it.tools.size }.distinct())
            assertEquals(first, updates.last())
            assertFalse(first.storageScanning)
            assertEquals(10L, first.runtimeBytes)
            assertTrue(first.tools.isNotEmpty())
            data.writeBytes(ByteArray(20))
            free = 90L
            val second = collector.collectForScreen(false) { error("cache miss") }
            assertEquals(first.tools.size, commands)
            assertEquals(10L, second.runtimeBytes)
            assertEquals(90L, second.freeBytes)
            val refreshed = collector.collectForScreen(true) {}
            assertEquals(20L, refreshed.runtimeBytes)
            assertEquals(2 * first.tools.size, commands)
            installedGroups = setOf(DevelopmentToolGroup.NODE_JS)
            val afterPartial = collector.collectForScreen(false) {}
            assertEquals(first.tools.size + 2, afterPartial.tools.size)
            assertTrue(afterPartial.tools.any { it.id == "node" })
            assertTrue(afterPartial.tools.any { it.id == "npm" })
            assertFalse(afterPartial.tools.any { it.id == "go" })
            installedGroups = setOf(DevelopmentToolGroup.NODE_JS, DevelopmentToolGroup.GO)
            val afterAddingGo = collector.collectForScreen(false) {}
            assertEquals(afterPartial.tools.size + 1, afterAddingGo.tools.size)
            assertTrue(afterAddingGo.tools.any { it.id == "go" })
        }

    @Test
    fun `collects storage process logs and required tool checks`() {
        val runtime = temporaryFolder.newFolder("runtime")
        runtime.resolve("environment/rootfs/usr/local/bin").mkdirs()
        runtime.resolve("environment/rootfs/usr/local/bin/opencode").writeBytes(ByteArray(10))
        runtime.resolve("cache/archive.tar.gz").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(20))
        }
        runtime.resolve("logs/opencode-local.log").apply {
            parentFile.mkdirs()
            writeText("first\nsecond\nsecret-free-last\n")
        }
        val outputs =
            mapOf(
                "opencode" to LocalRuntimeCommandResult(0, "1.18.3"),
                "git" to LocalRuntimeCommandResult(0, "git version 2.54.0"),
                "bash" to LocalRuntimeCommandResult(0, "GNU bash, version 5.3.9"),
                "curl" to LocalRuntimeCommandResult(0, "curl 8.17.0"),
                "ssh" to LocalRuntimeCommandResult(127, "ssh: not found"),
                "rg" to LocalRuntimeCommandResult(0, "ripgrep 15.1.0"),
                "ca-certificates" to LocalRuntimeCommandResult(0, "installed"),
            )
        val collector =
            LocalRuntimeDiagnosticsCollector(
                runtimeDirectory = runtime,
                abi = TEST_RUNTIME_ABI,
                statusProvider = { LocalRuntimeStatus.Ready("1.18.3") },
                freeBytesProvider = { 500L },
                processMetricsProvider = {
                    LocalRuntimeProcessMetrics(pid = 42L, rssBytes = 123L, uptimeMillis = 4_000L)
                },
                commandExecutor = { check -> outputs.getValue(check.id) },
                nowMillis = { 10_000L },
                maxLogCharacters = 18,
            )

        val result = collector.collect()

        assertEquals("1.18.3", result.version)
        assertEquals(TEST_RUNTIME_ABI, result.abi)
        assertEquals(30L + "first\nsecond\nsecret-free-last\n".toByteArray().size, result.runtimeBytes)
        assertEquals(500L, result.freeBytes)
        assertEquals(42L, result.process?.pid)
        assertEquals(123L, result.process?.rssBytes)
        assertEquals(4_000L, result.process?.uptimeMillis)
        assertTrue(result.logTail.endsWith("secret-free-last\n"))
        assertTrue(result.logTail.length <= 18)
        assertTrue(result.tools.first { it.id == "git" }.available)
        assertFalse(result.tools.first { it.id == "ssh" }.available)
        assertEquals("ssh: not found", result.tools.first { it.id == "ssh" }.detail)
        assertEquals(10_000L, result.collectedAtMillis)
    }

    @Test
    fun `runtime usage counts each file once and does not follow symbolic links`() {
        val runtime = temporaryFolder.newFolder("runtime")
        val jdk = runtime.resolve("environment/rootfs/usr/lib/jvm/java-21-openjdk").apply { mkdirs() }
        jdk.resolve("lib.so").writeBytes(ByteArray(100))
        // OpenJDK's own layout: a link back to its directory, which a link-following walk descends
        // into until the kernel's link limit.
        Files.createSymbolicLink(jdk.resolve("jre").toPath(), Paths.get("."))
        // A link to the JDK directory and a PRoot-style hard link (a symbolic link to the file).
        Files.createSymbolicLink(jdk.parentFile.resolve("default-jvm").toPath(), Paths.get("java-21-openjdk"))
        Files.createSymbolicLink(runtime.resolve("lib-link.so").toPath(), jdk.resolve("lib.so").toPath())
        // A link out of the runtime must not pull in what it points to.
        val outside = temporaryFolder.newFolder("shared").apply { resolve("big.bin").writeBytes(ByteArray(1_000)) }
        Files.createSymbolicLink(runtime.resolve("storage").toPath(), outside.toPath())

        val collector =
            LocalRuntimeDiagnosticsCollector(
                runtimeDirectory = runtime,
                abi = TEST_RUNTIME_ABI,
                statusProvider = { LocalRuntimeStatus.NotInstalled },
                freeBytesProvider = { 0L },
                processMetricsProvider = { null },
                commandExecutor = { error("not installed") },
            )

        assertEquals(100L, collector.collect().runtimeBytes)
    }

    @Test
    fun `not installed skips guest commands and returns empty runtime metrics`() {
        val runtime = temporaryFolder.newFolder("not-installed")
        var commandCalls = 0
        val collector =
            LocalRuntimeDiagnosticsCollector(
                runtimeDirectory = runtime,
                abi = "x86_64",
                statusProvider = { LocalRuntimeStatus.NotInstalled },
                freeBytesProvider = { 900L },
                processMetricsProvider = { null },
                commandExecutor = {
                    commandCalls++
                    LocalRuntimeCommandResult(0, "unexpected")
                },
            )

        val result = collector.collect()

        assertEquals(0, commandCalls)
        assertEquals(0L, result.runtimeBytes)
        assertEquals(900L, result.freeBytes)
        assertTrue(result.tools.all { !it.available && it.detail == "Not installed" })
        assertTrue(result.logTail.isEmpty())
    }

    @Test
    fun `an environment set up without OpenCode still checks its tools`() {
        val runtime = temporaryFolder.newFolder("claude-only")
        val checked = mutableListOf<String>()
        val collector =
            LocalRuntimeDiagnosticsCollector(
                runtimeDirectory = runtime,
                abi = TEST_RUNTIME_ABI,
                // What LocalRuntimeManager reports when the environment has no OpenCode.
                statusProvider = { LocalRuntimeStatus.NotInstalled },
                freeBytesProvider = { 0L },
                processMetricsProvider = { null },
                environmentInstalledProvider = { true },
                commandExecutor = { definition ->
                    checked += definition.id
                    if (definition.id == "opencode") {
                        LocalRuntimeCommandResult(127, "sh: /usr/local/bin/opencode: not found")
                    } else {
                        LocalRuntimeCommandResult(0, "${definition.id} 1.0")
                    }
                },
            )

        val tools = collector.collect().tools.associateBy { it.id }

        assertEquals(LocalRuntimeDiagnosticsCollector.REQUIRED_TOOLS.map { it.id }, checked)
        assertTrue(tools.getValue("git").available)
        assertTrue(tools.getValue("bash").available)
        assertFalse(tools.getValue("opencode").available)
        assertEquals("sh: /usr/local/bin/opencode: not found", tools.getValue("opencode").detail)
    }

    @Test
    fun `full toolchain diagnostics include optional tools`() {
        val runtime = temporaryFolder.newFolder("full-toolchain")
        val collector =
            LocalRuntimeDiagnosticsCollector(
                runtimeDirectory = runtime,
                abi = TEST_RUNTIME_ABI,
                statusProvider = { LocalRuntimeStatus.Ready("1.18.3") },
                processMetricsProvider = { null },
                commandExecutor = { LocalRuntimeCommandResult(0, "installed") },
                installedToolGroupsProvider = { DevelopmentToolGroup.ALL },
            )

        val result = collector.collect()

        assertTrue(result.tools.any { it.id == "java" })
        assertTrue(result.tools.any { it.id == "node" })
    }

    @Test
    fun `diagnostics checks only the tools belonging to installed groups`() {
        val runtime = temporaryFolder.newFolder("partial-groups")
        val checked = mutableListOf<String>()
        val collector =
            LocalRuntimeDiagnosticsCollector(
                runtimeDirectory = runtime,
                abi = TEST_RUNTIME_ABI,
                statusProvider = { LocalRuntimeStatus.Ready("1.18.3") },
                processMetricsProvider = { null },
                commandExecutor = { definition ->
                    checked += definition.id
                    LocalRuntimeCommandResult(0, "installed")
                },
                installedToolGroupsProvider = { setOf(DevelopmentToolGroup.ANDROID_JAVA, DevelopmentToolGroup.C_CPP) },
            )

        val result = collector.collect()
        val ids = result.tools.map { it.id }

        assertEquals(ids, checked)
        assertTrue(ids.containsAll(listOf("git", "java", "gradle", "make", "gcc")))
        assertFalse("node" in ids)
        assertFalse("npm" in ids)
        assertFalse("go" in ids)
    }

    @Test
    fun `sums resident memory for the full runtime process tree`() {
        val statuses =
            mapOf(
                10L to "VmRSS:\t100 kB\n",
                11L to "VmRSS:\t400000 kB\n",
                12L to "VmRSS:\t5000 kB\n",
            )
        val children =
            mapOf(
                10L to listOf(11L),
                11L to listOf(12L),
                12L to emptyList(),
            )

        val result =
            totalResidentSetBytes(
                rootPid = 10L,
                statusReader = { statuses[it] },
                childrenReader = { children[it].orEmpty() },
            )

        assertEquals((100L + 400_000L + 5_000L) * 1024L, result)
    }

    @Test
    fun `discovers direct children by parent id from android proc status files`() {
        val proc = temporaryFolder.newFolder("proc")
        proc.resolve("10/status").apply {
            parentFile.mkdirs()
            writeText("Name:\tparent\nPPid:\t1\n")
        }
        proc.resolve("11/status").apply {
            parentFile.mkdirs()
            writeText("Name:\tchild\nPPid:\t10\n")
        }
        proc.resolve("12/status").apply {
            parentFile.mkdirs()
            writeText("Name:\tother\nPPid:\t2\n")
        }

        assertEquals(listOf(11L), readDirectChildPids(10L, proc))
    }

    @Test
    fun `an empty children file falls back to the parent id scan`() {
        // The children file is missing on some Android kernels, and for PRoot-traced guest
        // processes it lists no children even when there are some. An empty read must not be
        // taken as "childless" - that truncation is what let MCP servers survive cleanup.
        val proc = temporaryFolder.newFolder("proc-empty-children")
        proc.resolve("10/status").apply {
            parentFile.mkdirs()
            writeText("Name:\tparent\nPPid:\t1\n")
        }
        proc.resolve("10/task/10/children").apply {
            parentFile.mkdirs()
            writeText("")
        }
        proc.resolve("11/status").apply {
            parentFile.mkdirs()
            writeText("Name:\tchild\nPPid:\t10\n")
        }

        assertEquals(listOf(11L), readDirectChildPids(10L, proc))
    }

    @Test
    fun `parses resident memory from proc status`() {
        assertEquals(
            12_345L * 1024L,
            parseResidentSetBytes("Name:\topencode\nVmRSS:\t   12345 kB\nThreads:\t10\n"),
        )
        assertEquals(null, parseResidentSetBytes("Name:\topencode\n"))
    }
}
