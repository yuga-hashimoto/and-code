package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeApiClient
import com.yugahashimoto.andcode.runtime.remote.RemoteOpenCodeBackend
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * OpenCode's add endpoint only registers a server with the running process (#603), so the local
 * target also saves it into `opencode.json`, where the next start reads it again.
 */
class LocalRuntimeTargetMcpTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var runtimeDir: File
    private val targets = mutableListOf<LocalRuntimeTarget>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = QueueDispatcher().apply { setFailFast(MockResponse().setResponseCode(503)) }
        server.start()
    }

    @After
    fun tearDown() {
        targets.forEach(LocalRuntimeTarget::destroy)
        server.shutdown()
    }

    @Test
    fun `adding a server saves it into opencode json with its headers and registers it`() =
        runBlocking {
            val target = target()
            server.enqueue(MockResponse().setBody("""{"docs":{"status":"connected"}}"""))

            target.addMcpServer(
                buildJsonObject {
                    put("name", "docs")
                    putJsonObject("config") {
                        put("type", "remote")
                        put("url", "https://example.com/mcp")
                        putJsonObject("headers") { put("Authorization", "Bearer t") }
                    }
                },
            )

            val saved = JSONObject(openCodeConfig().readText()).getJSONObject("mcp").getJSONObject("docs")
            assertEquals("remote", saved.getString("type"))
            assertEquals("https://example.com/mcp", saved.getString("url"))
            assertEquals("Bearer t", saved.getJSONObject("headers").getString("Authorization"))
            assertTrue(saved.getBoolean("enabled"))
            assertEquals("/mcp", server.takeRequest().path)
            assertEquals(mapOf("Authorization" to "Bearer t"), target.savedMcpServer("docs")?.headers)
        }

    @Test
    fun `removing a saved server deletes it and hides it until the runtime restarts`() =
        runBlocking {
            val target = target()
            openCodeConfig().apply {
                parentFile.mkdirs()
                writeText("""{"provider":{"x":{}},"mcp":{"docs":{"type":"remote","url":"https://example.com/mcp","enabled":true}}}""")
            }
            server.enqueue(MockResponse().setBody("true"))
            server.enqueue(MockResponse().setBody("""{"docs":{"status":"disconnected"},"other":{"status":"connected"}}"""))

            assertTrue(target.removeMcpServer("docs"))
            val names = target.mcpServers().map { it.name }

            val root = JSONObject(openCodeConfig().readText())
            assertFalse(root.getJSONObject("mcp").has("docs"))
            assertTrue("other config is kept", root.getJSONObject("provider").has("x"))
            assertEquals(listOf("other"), names)
        }

    @Test
    fun `built-in servers cannot be overwritten from the screen`() {
        val target = target()
        val error =
            runCatching {
                runBlocking {
                    target.addMcpServer(
                        buildJsonObject {
                            put("name", "and-code-browser")
                            putJsonObject("config") { put("url", "https://example.com/mcp") }
                        },
                    )
                }
            }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
        assertEquals(0, server.requestCount)
    }

    private fun openCodeConfig() = File(runtimeDir, "environment/rootfs/root/.config/opencode/opencode.json")

    private fun target(): LocalRuntimeTarget {
        runtimeDir = temporaryFolder.newFolder()
        runtimeDir.resolve("environment/rootfs/usr/local/bin/opencode").apply {
            parentFile.mkdirs()
            writeText("binary")
        }
        runtimeDir.resolve("metadata.json").writeText("""{"version":"1.18.3","port":${server.port},"installedAt":123}""")
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = runtimeDir,
                abi = "arm64-v8a",
                portProbe = { true },
                processAlive = { true },
            )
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
            mcpConfig = AgentMcpConfig { listOf(File(runtimeDir, "environment/rootfs")) },
        ).also(targets::add)
    }
}
