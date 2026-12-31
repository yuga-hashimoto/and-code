package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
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
                    processLauncher = LocalRuntimeProcessLauncher(temporaryFolder.root),
                    systemPrompt = { "Focus on debugging." },
                )

            val ready = manager.prepareInstalled(installedRuntime(rootfs))

            assertEquals("Focus on debugging.", File(rootfs, OPENCODE_SYSTEM_PROMPT_PATH).readText())
            assertEquals("1.17.20", ready.version)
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
                    processLauncher = LocalRuntimeProcessLauncher(temporaryFolder.root),
                    systemPrompt = { null },
                )

            manager.prepareInstalled(installedRuntime(rootfs))

            assertTrue(!stale.exists())
        }

    private fun installedRuntime(rootfs: File): LocalRuntimeInstaller.InstalledRuntime =
        LocalRuntimeInstaller.InstalledRuntime(
            metadata = LocalRuntimeMetadata(version = "1.17.20", installedAt = 123),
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
            )

        assertEquals(LocalRuntimeStatus.NotInstalled, manager.status())
    }

    @Test
    fun `unsupported abi is reported`() {
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "armeabi-v7a",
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
            )

        assertTrue(manager.status() is LocalRuntimeStatus.Broken)
    }

    @Test
    fun `healthy metadata and opencode binary are ready`() {
        createRuntimeFiles()
        temporaryFolder.newFile("metadata.json").writeText(
            """{"version":"1.17.20","installedAt":123}""",
        )
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
            )

        assertEquals(LocalRuntimeStatus.Ready("1.17.20"), manager.status())
    }

    @Test
    fun `legacy metadata defaults to the full development toolchain`() {
        val metadata =
            Json { ignoreUnknownKeys = true }.decodeFromString<LocalRuntimeMetadata>(
                """{"version":"1.17.20","port":4096,"installedAt":123}""",
            )

        assertTrue(metadata.fullDevelopmentToolsInstalled)
        assertTrue(metadata.hasFullDevelopmentTools())
    }

    @Test
    fun `legacy Antigravity runtime still offers the Debian toolchain`() {
        val metadata =
            Json { ignoreUnknownKeys = true }.decodeFromString<LocalRuntimeMetadata>(
                """{"version":"1.17.20","port":4096,"installedAt":123,"components":["opencode","antigravity"]}""",
            )

        assertTrue(metadata.fullDevelopmentToolsInstalled)
        assertFalse(metadata.hasFullDevelopmentTools())
        assertTrue(metadata.copy(fullDebianDevelopmentToolsInstalled = true).hasFullDevelopmentTools())
        assertTrue(metadata.without(LocalAgent.ANTIGRAVITY).hasFullDevelopmentTools())
    }

    @Test
    fun `failed repair keeps metadata so the next repair still knows agents and tool groups`() =
        runBlocking {
            val runtime = temporaryFolder.newFolder("repair-keeps-choice")
            val rootfs = runtime.resolve("environment/rootfs").apply { mkdirs() }
            val json = Json { encodeDefaults = true }
            val initialMetadata =
                LocalRuntimeMetadata(
                    version = V2_TEST_VERSION,
                    installedAt = 123L,
                    components = setOf(LocalAgent.OPEN_CODE.id, LocalAgent.CLAUDE_CODE.id, LocalAgent.ANTIGRAVITY.id),
                ).withToolGroups(
                    alpine = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS, DevelopmentToolGroup.GO),
                    debian = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.GO),
                    excludedOnRebuild = setOf(DevelopmentToolGroup.GO),
                )
            val metadataFile = runtime.resolve("metadata.json")
            metadataFile.writeText(json.encodeToString(initialMetadata))
            val attempts = mutableListOf<ReinstallInstallOptions>()
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = runtime,
                    abi = "arm64-v8a",
                    reinstallRunner = { agents, alpineGroups, debianGroups, _ ->
                        attempts += ReinstallInstallOptions(agents, alpineGroups, debianGroups)
                        if (attempts.size == 1) error("download failed")
                        installedRuntime(rootfs)
                    },
                )

            val first = manager.reinstall()
            assertTrue(first.isFailure)
            assertEquals("download failed", first.exceptionOrNull()?.message)
            assertTrue(metadataFile.isFile)
            // The next status check finds the old environment, so the failure has to be kept apart from it.
            manager.status()
            assertEquals(
                LocalRuntimeOperationResult.Failed(operation = "reinstall", message = "download failed"),
                manager.lastOperation.value,
            )

            val second = manager.reinstall()
            assertTrue(second.isSuccess)
            val expected =
                ReinstallInstallOptions(
                    agents = setOf(LocalAgent.OPEN_CODE, LocalAgent.CLAUDE_CODE, LocalAgent.ANTIGRAVITY),
                    alpineToolGroups = setOf(DevelopmentToolGroup.BASICS, DevelopmentToolGroup.NODE_JS),
                    debianToolGroups = setOf(DevelopmentToolGroup.BASICS),
                )
            assertEquals(listOf(expected, expected), attempts)
            assertEquals(null, manager.lastOperation.value)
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
            val metadata = LocalRuntimeMetadata(version = V2_TEST_VERSION, installedAt = 123)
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
                                return LocalRuntimeStatus.Ready(metadata.version)
                            }
                        },
                )

            val result = manager.restart()

            assertTrue(result.isSuccess)
            assertEquals(listOf("stop"), events)
            assertEquals(LocalRuntimeStatus.Ready(V2_TEST_VERSION), result.getOrNull())
        }

    @Test
    fun `restart with no tracked ACP process leaves another agent in the runtime directory running`() =
        runBlocking {
            val runtime = temporaryFolder.newFolder("runtime-other-agent")
            writeLaunchedRuntimeFiles(runtime)
            val procRoot = temporaryFolder.newFolder("proc-other-agent")
            writeManagedProcess(procRoot, PID_OPENCODE, runtime, "/usr/local/bin/opencode", "--print-logs", "acp")
            writeManagedProcess(procRoot, PID_OTHER_AGENT, runtime, "/usr/local/bin/codex", "exec", "--json")
            val signaled = mutableListOf<Long>()
            val launcher =
                LocalRuntimeProcessLauncher(
                    runtimeDirectory = runtime,
                    procRoot = procRoot,
                    processSignal = { signaled += it },
                )
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = runtime,
                    abi = "arm64-v8a",
                    processLauncher = launcher,
                )

            assertTrue(manager.restart().isSuccess)

            assertEquals(listOf(PID_OPENCODE), signaled)
        }

    @Test
    fun `restart after an ACP handle stopped leaves another agent in the runtime directory running`() =
        runBlocking {
            val runtime = temporaryFolder.newFolder("runtime-stopped-handle")
            writeLaunchedRuntimeFiles(runtime)
            val procRoot = temporaryFolder.newFolder("proc-stopped-handle")
            writeManagedProcess(procRoot, PID_OPENCODE, runtime, "/usr/local/bin/opencode", "--print-logs", "acp")
            writeManagedProcess(procRoot, PID_OTHER_AGENT, runtime, "/usr/local/bin/codex", "exec", "--json")
            val signaled = mutableListOf<Long>()
            val launcher =
                LocalRuntimeProcessLauncher(
                    runtimeDirectory = runtime,
                    procRoot = procRoot,
                    processSignal = { signaled += it },
                )

            val handle = launcher.startAcp(launchableInstalledRuntime(runtime))
            handle.destroy()
            signaled.clear()
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = runtime,
                    abi = "arm64-v8a",
                    processLauncher = launcher,
                )

            assertTrue(manager.restart().isSuccess)

            assertEquals(listOf(PID_OPENCODE), signaled)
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
            val metadata = LocalRuntimeMetadata(version = V2_TEST_VERSION, installedAt = 123)
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    runtimeOperations =
                        object : LocalRuntimeOperations {
                            override fun currentMetadata(): LocalRuntimeMetadata = metadata

                            override suspend fun stop() {
                                observedThreads += Thread.currentThread().name
                                throw CancellationException("cancelled")
                            }

                            override suspend fun start(): LocalRuntimeStatus.Ready {
                                error("not called")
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
                assertEquals(1, observedThreads.size)
                observedThreads.forEach { threadName -> assertNotEquals(callerThreadName, threadName) }
                assertFalse(manager.state.value is LocalRuntimeStatus.Broken)
            } finally {
                executor.shutdownNow()
            }
        }

    @Test
    fun `recoverInterruptedUpdate waits for an in-flight operation then runs update recovery`() =
        runBlocking {
            val stopEntered = CompletableDeferred<Unit>()
            val releaseStop = CompletableDeferred<Unit>()
            val recoveryRan = CompletableDeferred<Unit>()
            val metadata = LocalRuntimeMetadata(version = V2_TEST_VERSION, installedAt = 123)
            var recoveryCalls = 0
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    runtimeOperations =
                        object : LocalRuntimeOperations {
                            override fun currentMetadata(): LocalRuntimeMetadata = metadata

                            override suspend fun stop() {
                                stopEntered.complete(Unit)
                                releaseStop.await()
                            }

                            override suspend fun start(): LocalRuntimeStatus.Ready = LocalRuntimeStatus.Ready(metadata.version)
                        },
                    updateEngine =
                        object : LocalRuntimeUpdateEngine {
                            override suspend fun check(
                                currentVersion: String,
                                abi: String,
                            ): LocalRuntimeUpdateCheck = error("unused")

                            override suspend fun prepare(
                                release: LocalRuntimeRelease,
                                onProgress: (Float?, String) -> Unit,
                            ): PreparedRuntimeUpdate = error("unused")

                            override suspend fun activate(prepared: PreparedRuntimeUpdate): LocalRuntimeMetadata = error("unused")

                            override suspend fun commit() = error("unused")

                            override suspend fun recover(): LocalRuntimeMetadata? {
                                recoveryCalls++
                                recoveryRan.complete(Unit)
                                return null
                            }

                            override suspend fun rollback(): LocalRuntimeMetadata = error("unused")

                            override suspend fun rollbackVersion(): String? = null
                        },
                )

            val restart = async(Dispatchers.IO) { manager.restart() }
            withTimeout(5_000) { stopEntered.await() }
            val recovery = async(Dispatchers.IO) { manager.recoverInterruptedUpdate() }

            assertNull(withTimeoutOrNull(200) { recoveryRan.await() })

            releaseStop.complete(Unit)
            assertTrue(restart.await().isSuccess)
            recovery.await()
            assertEquals(1, recoveryCalls)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `processExits emits when a running ACP process is stopped or the runtime disappears and not otherwise`() =
        runTest {
            createRuntimeFiles()
            val metadata = LocalRuntimeMetadata(version = V2_TEST_VERSION, installedAt = 1L)
            val metadataFile = temporaryFolder.root.resolve("metadata.json")
            metadataFile.writeText("""{"version":"$V2_TEST_VERSION","installedAt":1}""")
            var processRunning = false
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    processAlive = { processRunning },
                    runtimeOperations =
                        object : LocalRuntimeOperations {
                            override fun currentMetadata(): LocalRuntimeMetadata = metadata

                            override suspend fun stop() {
                                processRunning = false
                            }

                            override suspend fun start(): LocalRuntimeStatus.Ready = LocalRuntimeStatus.Ready(metadata.version)
                        },
                )
            var exitCount = 0
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.processExits.collect { exitCount++ } }
            advanceUntilIdle()

            // Nothing is running yet (the process starts lazily on the first request): a stop is not an exit.
            assertTrue(manager.restart().isSuccess)
            advanceUntilIdle()
            assertEquals(0, exitCount)

            // Restarting while an `opencode acp` process is alive ends its in-flight turns.
            processRunning = true
            assertTrue(manager.restart().isSuccess)
            advanceUntilIdle()
            assertEquals(1, exitCount)

            // Losing the installed runtime under a Ready state (Ready -> NotInstalled) also emits.
            assertTrue(metadataFile.delete())
            assertTrue(manager.status() is LocalRuntimeStatus.NotInstalled)
            advanceUntilIdle()
            assertEquals(2, exitCount)

            collector.cancel()
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `processExits does not emit when update preparation fails while the process stays running`() =
        runTest {
            createRuntimeFiles()
            temporaryFolder.root.resolve("metadata.json").writeText(
                """{"version":"$V2_TEST_VERSION","installedAt":1}""",
            )
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    processAlive = { true },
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

    private fun writeLaunchedRuntimeFiles(runtime: File) {
        runtime.resolve("environment/rootfs/usr/local/bin/opencode").apply {
            parentFile.mkdirs()
            writeText("binary")
        }
        runtime.resolve("metadata.json").writeText(
            """{"version":"$V2_TEST_VERSION","installedAt":1}""",
        )
    }

    private fun writeManagedProcess(
        procRoot: File,
        pid: Long,
        runtime: File,
        vararg arguments: String,
    ) {
        procRoot.resolve("$pid/cmdline").apply {
            parentFile.mkdirs()
            writeText(
                buildList {
                    add(EmbeddedCommandSuite.PROOT_LIBRARY_NAME)
                    add("-r")
                    add(runtime.resolve("environment/rootfs").absolutePath)
                    addAll(arguments)
                }.joinToString("\u0000", postfix = "\u0000"),
            )
        }
    }

    private fun launchableInstalledRuntime(runtime: File): LocalRuntimeInstaller.InstalledRuntime {
        val rootfs = runtime.resolve("environment/rootfs").apply { mkdirs() }
        val proot =
            runtime.resolve("fake-proot").apply {
                writeText("#!/bin/sh\nexit 0\n")
                setExecutable(true, false)
            }
        return LocalRuntimeInstaller.InstalledRuntime(
            metadata = LocalRuntimeMetadata(version = V2_TEST_VERSION, installedAt = 1),
            commandSuite =
                EmbeddedCommandSuite.Paths(
                    home = runtime,
                    tmp = runtime,
                    nativeLibraryDirectory = runtime,
                    proot = proot,
                    loader = proot,
                    loader32 = proot,
                ),
            rootfs = rootfs,
            openCode = rootfs.resolve("usr/local/bin/opencode"),
        )
    }

    private companion object {
        const val V2_TEST_VERSION = "2.4.6"
        const val PID_OPENCODE = 600L
        const val PID_OTHER_AGENT = 601L
    }
}
