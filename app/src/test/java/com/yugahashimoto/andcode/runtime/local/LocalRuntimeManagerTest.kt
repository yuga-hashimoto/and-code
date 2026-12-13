package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors

class LocalRuntimeManagerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /**
     * The selected preset has to be on disk before the OpenCode server is launched: the collector
     * that keeps it in step afterwards only runs once [LocalRuntimeStatus.Ready] is published, so a
     * caller that awaits `start()` and sends immediately would otherwise beat it - and a freshly
     * installed guest filesystem has no file there at all.
     *
     * `portProbe` answers true so nothing is actually exec'd; what this pins is that the write
     * happens on the start path, ahead of the launch branch, rather than only from the collector.
     * The file-level behaviour is covered by [OpenCodeSystemPromptTest].
     */
    @Test
    fun `starting an installed runtime writes the selected prompt`() =
        runBlocking {
            val rootfs = temporaryFolder.newFolder("rootfs")
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    portProbe = { true },
                    processLauncher = LocalRuntimeProcessLauncher(temporaryFolder.root, { true }),
                    systemPrompt = { "Focus on debugging." },
                )

            val ready = manager.startInstalled(installedRuntime(rootfs))

            assertEquals("Focus on debugging.", File(rootfs, OPENCODE_SYSTEM_PROMPT_PATH).readText())
            assertEquals(4096, ready.port)
        }

    /** No preset selected has to clear the file, not leave the last one in place. */
    @Test
    fun `starting with no preset selected leaves no prompt file`() =
        runBlocking {
            val rootfs = temporaryFolder.newFolder("rootfs-none")
            val stale = File(rootfs, OPENCODE_SYSTEM_PROMPT_PATH)
            stale.parentFile?.mkdirs()
            stale.writeText("Be creative.")
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    portProbe = { true },
                    processLauncher = LocalRuntimeProcessLauncher(temporaryFolder.root, { true }),
                    systemPrompt = { null },
                )

            manager.startInstalled(installedRuntime(rootfs))

            assertTrue(!stale.exists())
        }

    private fun installedRuntime(rootfs: File): LocalRuntimeInstaller.InstalledRuntime =
        LocalRuntimeInstaller.InstalledRuntime(
            metadata = LocalRuntimeMetadata(version = "1.17.20", port = 4096, installedAt = 123),
            commandSuite =
                EmbeddedCommandSuite.Paths(
                    home = rootfs,
                    tmp = rootfs,
                    nativeLibraryDirectory = rootfs,
                    proot = rootfs,
                    loader = rootfs,
                    loader32 = rootfs,
                ),
            rootfs = rootfs,
            openCode = null,
        )

    @Test
    fun `arm64 without metadata is not installed`() {
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { false },
            )

        assertEquals(LocalRuntimeStatus.NotInstalled, manager.status())
    }

    @Test
    fun `unsupported abi is reported`() {
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "armeabi-v7a",
                portProbe = { false },
            )

        assertEquals(LocalRuntimeStatus.UnsupportedAbi("armeabi-v7a"), manager.status())
    }

    @Test
    fun `corrupt metadata is broken`() {
        temporaryFolder.newFile("metadata.json").writeText("not-json")
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { false },
            )

        assertTrue(manager.status() is LocalRuntimeStatus.Broken)
    }

    @Test
    fun `healthy metadata and port probe are ready`() {
        createRuntimeFiles()
        temporaryFolder.newFile("metadata.json").writeText(
            """{"version":"1.17.20","port":4096,"installedAt":123}""",
        )
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { port -> port == 4096 },
            )

        assertEquals(LocalRuntimeStatus.Ready("1.17.20", 4096), manager.status())
    }

    @Test
    fun `a running process that missed the probe stays ready`() {
        createRuntimeFiles()
        temporaryFolder.newFile("metadata.json").writeText(
            """{"version":"1.17.20","port":4096,"installedAt":123}""",
        )
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { false },
                processAlive = { true },
            )

        // The probe misses when the device is loaded — a Claude Code turn is enough. Calling that a
        // dead server had the watchdog restart a healthy OpenCode, which is what looked like a crash.
        assertEquals(LocalRuntimeStatus.Ready("1.17.20", 4096), manager.status())
    }

    @Test
    fun `metadata without a listening server is stopped`() {
        createRuntimeFiles()
        temporaryFolder.newFile("metadata.json").writeText(
            """{"version":"1.17.20","port":4096,"installedAt":123}""",
        )
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { false },
            )

        assertEquals(LocalRuntimeStatus.Stopped("1.17.20", 4096), manager.status())
    }

    @Test
    fun `local server password is generated for an installed runtime`() {
        createRuntimeFiles()
        temporaryFolder.newFile("metadata.json").writeText(
            """{"version":"1.17.20","port":4096,"installedAt":123}""",
        )
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { false },
            )

        val password = manager.localServerPassword()

        assertTrue(!password.isNullOrEmpty())
        assertEquals(password, LocalServerAuth.password(temporaryFolder.root))
        assertEquals(password, File(temporaryFolder.root, "server-password").readText().trim())
    }

    @Test
    fun `local server password is absent without installed metadata`() {
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { false },
            )

        assertNull(manager.localServerPassword())
    }

    @Test
    fun `legacy metadata defaults to the full development toolchain`() {
        val metadata =
            Json.decodeFromString<LocalRuntimeMetadata>(
                """{"version":"1.17.20","port":4096,"installedAt":123}""",
            )

        assertTrue(metadata.fullDevelopmentToolsInstalled)
        assertTrue(metadata.hasFullDevelopmentTools())
    }

    @Test
    fun `legacy Antigravity runtime still offers the Debian toolchain`() {
        val metadata =
            Json.decodeFromString<LocalRuntimeMetadata>(
                """{"version":"1.17.20","port":4096,"installedAt":123,"components":["opencode","antigravity"]}""",
            )

        assertTrue(metadata.fullDevelopmentToolsInstalled)
        assertFalse(metadata.hasFullDevelopmentTools())
        assertTrue(metadata.copy(fullDebianDevelopmentToolsInstalled = true).hasFullDevelopmentTools())
        assertTrue(metadata.without(LocalAgent.ANTIGRAVITY).hasFullDevelopmentTools())
    }

    @Test
    fun `delete runtime removes every managed file and returns not installed`() =
        runBlocking {
            val runtime = temporaryFolder.newFolder("managed-runtime")
            runtime.resolve("metadata.json").writeText(
                """{"version":"1.18.3","port":4097,"installedAt":123}""",
            )
            runtime.resolve("environment/rootfs/usr/local/bin/opencode").apply {
                parentFile.mkdirs()
                writeText("binary")
            }
            runtime.resolve("cache/archive.tar.gz").apply {
                parentFile.mkdirs()
                writeText("cache")
            }
            runtime.resolve("logs/opencode-local.log").apply {
                parentFile.mkdirs()
                writeText("log")
            }
            runtime.resolve("workspace/project/file.txt").apply {
                parentFile.mkdirs()
                writeText("workspace")
            }
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = runtime,
                    abi = "arm64-v8a",
                    portProbe = { false },
                )

            val result = manager.deleteRuntime()

            assertTrue(result.isSuccess)
            assertEquals(LocalRuntimeStatus.NotInstalled, result.getOrNull())
            assertTrue(!runtime.exists())
            assertEquals(LocalRuntimeStatus.NotInstalled, manager.status())
        }

    @Test
    fun `delete runtime keeps what a guest link points to`() =
        runBlocking {
            val runtime = temporaryFolder.newFolder("linked-runtime")
            val storage = temporaryFolder.newFolder("device-storage").apply { resolve("photo.jpg").writeText("photo") }
            val home = runtime.resolve("environment/rootfs/root").apply { mkdirs() }
            java.nio.file.Files.createSymbolicLink(home.resolve("storage").toPath(), storage.toPath())
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = runtime,
                    abi = "arm64-v8a",
                    portProbe = { false },
                )

            val result = manager.deleteRuntime()

            assertTrue(result.isSuccess)
            assertTrue(!runtime.exists())
            assertEquals("photo", storage.resolve("photo.jpg").readText())
        }

    @Test
    fun `restart stops the runtime before starting it again`() =
        runBlocking {
            val events = mutableListOf<String>()
            val metadata = LocalRuntimeMetadata(version = V2_TEST_VERSION, port = 4097, installedAt = 123)
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    runtimeOperations =
                        object : LocalRuntimeOperations {
                            override fun currentMetadata(): LocalRuntimeMetadata = metadata

                            override suspend fun stop() {
                                events += "stop"
                            }

                            override suspend fun start(): LocalRuntimeStatus.Ready {
                                events += "start"
                                return LocalRuntimeStatus.Ready(metadata.version, metadata.port)
                            }
                        },
                )

            val result = manager.restart()

            assertTrue(result.isSuccess)
            assertEquals(listOf("stop", "start"), events)
            assertEquals(LocalRuntimeStatus.Ready(V2_TEST_VERSION, 4097), result.getOrNull())
        }

    @Test
    fun `restart returns failure and marks runtime broken when stop fails`() =
        runBlocking {
            var startCalls = 0
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    runtimeOperations =
                        object : LocalRuntimeOperations {
                            override fun currentMetadata(): LocalRuntimeMetadata? = null

                            override suspend fun stop() {
                                error("stop boom")
                            }

                            override suspend fun start(): LocalRuntimeStatus.Ready {
                                startCalls++
                                error("should not start")
                            }
                        },
                )

            val result = manager.restart()

            assertTrue(result.isFailure)
            assertEquals(0, startCalls)
            assertEquals(LocalRuntimeStatus.Broken("stop boom"), manager.state.value)
        }

    @Test
    fun `restart runs on IO dispatcher and rethrows cancellation without marking broken`() =
        runBlocking {
            val callerThreadName = "test-caller-thread"
            val executor =
                Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, callerThreadName)
                }
            val callerDispatcher = executor.asCoroutineDispatcher()
            val observedThreads = mutableListOf<String>()
            val metadata = LocalRuntimeMetadata(version = V2_TEST_VERSION, port = 4097, installedAt = 123)
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    runtimeOperations =
                        object : LocalRuntimeOperations {
                            override fun currentMetadata(): LocalRuntimeMetadata = metadata

                            override suspend fun stop() {
                                observedThreads += Thread.currentThread().name
                            }

                            override suspend fun start(): LocalRuntimeStatus.Ready {
                                observedThreads += Thread.currentThread().name
                                throw CancellationException("cancelled")
                            }
                        },
                )

            try {
                val cancelled =
                    runCatching {
                        withContext(callerDispatcher) {
                            manager.restart()
                        }
                    }.exceptionOrNull()

                assertTrue(cancelled is CancellationException)
                assertEquals(2, observedThreads.size)
                observedThreads.forEach { threadName -> assertNotEquals(callerThreadName, threadName) }
                assertFalse(manager.state.value is LocalRuntimeStatus.Broken)
            } finally {
                executor.shutdownNow()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `processExits emits when a Ready runtime stops or restarts and not on cold start`() =
        runTest {
            createRuntimeFiles()
            val metadata =
                LocalRuntimeMetadata(
                    version = V2_TEST_VERSION,
                    port = 4097,
                    installedAt = 1L,
                )
            temporaryFolder.root.resolve("metadata.json").writeText(
                """{"version":"$V2_TEST_VERSION","port":4097,"installedAt":1}""",
            )
            var portOpen = false
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    portProbe = { portOpen },
                    runtimeOperations =
                        object : LocalRuntimeOperations {
                            override fun currentMetadata(): LocalRuntimeMetadata = metadata

                            override suspend fun stop() {
                                portOpen = false
                            }

                            override suspend fun start(): LocalRuntimeStatus.Ready {
                                portOpen = true
                                return LocalRuntimeStatus.Ready(metadata.version, metadata.port)
                            }
                        },
                )
            var exitCount = 0
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.processExits.collect { exitCount++ } }
            advanceUntilIdle()

            // Cold start from Stopped must not emit a process exit.
            assertTrue(manager.start().isSuccess)
            advanceUntilIdle()
            assertEquals(0, exitCount)

            // Restarting a Ready runtime emits a process exit.
            assertTrue(manager.restart().isSuccess)
            advanceUntilIdle()
            assertEquals(1, exitCount)

            // Detecting a dead server via status() (Ready -> Stopped) emits a process exit.
            portOpen = false
            assertTrue(manager.status() is LocalRuntimeStatus.Stopped)
            advanceUntilIdle()
            assertEquals(2, exitCount)

            collector.cancel()
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `processExits does not emit when update preparation fails while server stays running`() =
        runTest {
            createRuntimeFiles()
            temporaryFolder.root.resolve("metadata.json").writeText(
                """{"version":"$V2_TEST_VERSION","port":4097,"installedAt":1}""",
            )
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    portProbe = { true },
                    updateEngine =
                        object : LocalRuntimeUpdateEngine {
                            override suspend fun check(
                                currentVersion: String,
                                abi: String,
                            ): LocalRuntimeUpdateCheck =
                                LocalRuntimeUpdateCheck.Available(
                                    currentVersion = currentVersion,
                                    release =
                                        LocalRuntimeRelease(
                                            version = "2.5.0",
                                            releaseNotes = "",
                                            asset =
                                                LocalRuntimeReleaseAsset(
                                                    name = "opencode-linux-arm64.tar.gz",
                                                    url = "https://example.test/opencode.tar.gz",
                                                    sha256 = "0".repeat(64),
                                                    sizeBytes = 1024L,
                                                ),
                                        ),
                                )

                            override suspend fun prepare(
                                release: LocalRuntimeRelease,
                                onProgress: (Float?, String) -> Unit,
                            ): PreparedRuntimeUpdate = error("network failed")

                            override suspend fun activate(prepared: PreparedRuntimeUpdate): LocalRuntimeMetadata = error("activate unused")

                            override suspend fun rollback(): LocalRuntimeMetadata = error("rollback unused")

                            override suspend fun commit() = error("commit unused")

                            override suspend fun recover(): LocalRuntimeMetadata? = null

                            override suspend fun rollbackVersion(): String? = null
                        },
                )
            var exitCount = 0
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.processExits.collect { exitCount++ } }
            advanceUntilIdle()

            assertTrue(manager.state.value is LocalRuntimeStatus.Ready)
            assertTrue(manager.updateToLatest().isFailure)
            advanceUntilIdle()
            assertEquals(0, exitCount)
            assertTrue(manager.state.value is LocalRuntimeStatus.Ready)

            collector.cancel()
        }

    private fun createRuntimeFiles() {
        val binary = temporaryFolder.root.resolve("environment/rootfs/usr/local/bin/opencode")
        binary.parentFile.mkdirs()
        binary.writeText("binary")
    }

    private companion object {
        const val V2_TEST_VERSION = "2.4.6"
    }
}
