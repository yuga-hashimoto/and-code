package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeApiClient
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.remote.RemoteOpenCodeBackend
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalRuntimeTargetOnDemandStartTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val targets = mutableListOf<LocalRuntimeTarget>()

    @Before
    fun setUp() {
        server = MockWebServer()
        // A request with no queued response answers 503 at once. Without this, the passive paths
        // (health, listSessions) that reach the server waited out the client's 120 s read timeout
        // on every call, about 6 minutes for this class (#590). Queued responses still come first.
        server.dispatcher = QueueDispatcher().apply { setFailFast(MockResponse().setResponseCode(503)) }
        server.start()
    }

    @After
    fun tearDown() {
        targets.forEach(LocalRuntimeTarget::destroy)
        server.shutdown()
    }

    @Test
    fun `connect starts stopped runtime passively when allowed`() =
        runBlocking {
            server.enqueue(MockResponse().setBody("""{"healthy":true,"version":"1.18.3"}"""))
            val calls = mutableListOf<Boolean>()
            var running = false
            val manager = installedManager { running }
            val target =
                target(
                    manager = manager,
                    allowPassiveAutoStart = { true },
                    onDemandStart = { explicit ->
                        calls += explicit
                        running = true
                        Result.success(manager.status() as LocalRuntimeStatus.Ready)
                    },
                )

            val result = target.connect()

            assertTrue(result.isSuccess)
            assertEquals("1.18.3", result.getOrNull()?.version)
            assertEquals(listOf(false), calls)
            assertEquals(RuntimeState.Connected("1.18.3"), target.state.value)
        }

    @Test
    fun `connect does not start stopped runtime when passive auto-start is disallowed`() =
        runBlocking {
            val calls = mutableListOf<Boolean>()
            val manager = installedManager { false }
            val target =
                target(
                    manager = manager,
                    allowPassiveAutoStart = { false },
                    onDemandStart = { explicit ->
                        calls += explicit
                        Result.failure(AssertionError("onDemandStart should not run"))
                    },
                )

            val result = target.connect()

            assertTrue(result.isFailure)
            assertTrue(calls.isEmpty())
            assertEquals(RuntimeState.Disconnected, target.state.value)
        }

    @Test
    fun `connect does not start when runtime is not installed or broken`() =
        runBlocking {
            val calls = mutableListOf<Boolean>()
            val notInstalledManager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.newFolder("empty-runtime"),
                    abi = "arm64-v8a",
                    portProbe = { false },
                )
            val notInstalledTarget =
                target(
                    manager = notInstalledManager,
                    allowPassiveAutoStart = { true },
                    onDemandStart = { explicit ->
                        calls += explicit
                        Result.failure(AssertionError("should not run"))
                    },
                )
            assertTrue(notInstalledTarget.connect().isFailure)

            val brokenDir = temporaryFolder.newFolder("broken-runtime")
            brokenDir.resolve("metadata.json").writeText("not-json")
            val brokenManager =
                LocalRuntimeManager(
                    runtimeDirectory = brokenDir,
                    abi = "arm64-v8a",
                    portProbe = { false },
                )
            val brokenTarget =
                target(
                    manager = brokenManager,
                    allowPassiveAutoStart = { true },
                    onDemandStart = { explicit ->
                        calls += explicit
                        Result.failure(AssertionError("should not run"))
                    },
                )
            assertTrue(brokenTarget.connect().isFailure)
            assertTrue(calls.isEmpty())
        }

    @Test
    fun `createSession and sendMessage start stopped runtime as explicit user action even when passive auto-start is false`() =
        runBlocking {
            server.enqueue(MockResponse().setBody("""{"id":"s1","title":"Test","time":{"created":1,"updated":1}}"""))
            server.enqueue(MockResponse().setResponseCode(204))
            val calls = mutableListOf<Boolean>()
            var running = false
            val manager = installedManager { running }
            val target =
                target(
                    manager = manager,
                    allowPassiveAutoStart = { false },
                    onDemandStart = { explicit ->
                        calls += explicit
                        running = true
                        Result.success(manager.status() as LocalRuntimeStatus.Ready)
                    },
                )

            val session = target.createSession("Test", "/workspace")
            running = false
            target.sendMessage(session.id, PromptRequest(text = "hello"))

            assertEquals("s1", session.id)
            assertEquals(listOf(true, true), calls)
        }

    @Test
    fun `health starts stopped runtime passively only when allowed`() =
        runBlocking {
            server.enqueue(MockResponse().setBody("""{"healthy":true,"version":"1.18.3"}"""))
            val calls = mutableListOf<Boolean>()
            var running = false
            val manager = installedManager { running }
            val target =
                target(
                    manager = manager,
                    allowPassiveAutoStart = { true },
                    onDemandStart = { explicit ->
                        calls += explicit
                        running = true
                        Result.success(manager.status() as LocalRuntimeStatus.Ready)
                    },
                )

            val health = target.health()

            assertTrue(health.healthy)
            assertEquals(listOf(false), calls)
        }

    @Test
    fun `health does not start stopped runtime when passive auto-start is disallowed`() =
        runBlocking {
            val calls = mutableListOf<Boolean>()
            val manager = installedManager { false }
            val target =
                target(
                    manager = manager,
                    allowPassiveAutoStart = { false },
                    onDemandStart = { explicit ->
                        calls += explicit
                        Result.failure(AssertionError("health must respect allowPassiveAutoStart"))
                    },
                )

            runCatching { target.health() }

            assertTrue(calls.isEmpty())
        }

    @Test
    fun `listSessions never starts a stopped runtime`() =
        runBlocking {
            val calls = mutableListOf<Boolean>()
            val manager = installedManager { false }
            val target =
                target(
                    manager = manager,
                    allowPassiveAutoStart = { true },
                    onDemandStart = { explicit ->
                        calls += explicit
                        Result.failure(AssertionError("listSessions must stay passive"))
                    },
                )

            runCatching { target.listSessions() }

            assertTrue(calls.isEmpty())
        }

    @Test
    fun `listMessagesForScan returns null and never starts a stopped runtime`() =
        runBlocking {
            val calls = mutableListOf<Boolean>()
            val manager = installedManager { false }
            val target =
                target(
                    manager = manager,
                    allowPassiveAutoStart = { true },
                    onDemandStart = { explicit ->
                        calls += explicit
                        Result.failure(AssertionError("listMessagesForScan must stay passive"))
                    },
                )

            assertNull(target.listMessagesForScan("s1"))
            assertTrue(calls.isEmpty())
        }

    @Test
    fun `failed on-demand start leaves target disconnected and fails connect`() =
        runBlocking {
            val manager = installedManager { false }
            val target =
                target(
                    manager = manager,
                    allowPassiveAutoStart = { true },
                    onDemandStart = { Result.failure(IllegalStateException("start failed")) },
                )

            val result = target.connect()

            assertTrue(result.isFailure)
            assertEquals(RuntimeState.Disconnected, target.state.value)
        }

    private fun installedManager(isRunning: () -> Boolean): LocalRuntimeManager {
        val dir = temporaryFolder.newFolder()
        dir.resolve("environment/rootfs/usr/local/bin/opencode").apply {
            parentFile.mkdirs()
            writeText("binary")
        }
        dir.resolve("metadata.json").writeText("""{"version":"1.18.3","port":${server.port},"installedAt":123}""")
        return LocalRuntimeManager(
            runtimeDirectory = dir,
            abi = "arm64-v8a",
            portProbe = { isRunning() },
            processAlive = isRunning,
        )
    }

    private fun target(
        manager: LocalRuntimeManager,
        allowPassiveAutoStart: () -> Boolean,
        onDemandStart: suspend (Boolean) -> Result<LocalRuntimeStatus.Ready>,
    ): LocalRuntimeTarget {
        val backend =
            LocalOpenCodeBackend(
                portProvider = { server.port },
                backendFactory = { profile ->
                    val pinned = profile.copy(baseUrl = server.url("/").toString())
                    RemoteOpenCodeBackend(pinned, OpenCodeApiClient(pinned))
                },
            )
        return LocalRuntimeTarget(
            runtimeManager = manager,
            backend = backend,
            allowPassiveAutoStart = allowPassiveAutoStart,
            onDemandStart = onDemandStart,
        ).also(targets::add)
    }
}
