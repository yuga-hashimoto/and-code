package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Adding or removing an MCP server on the local OpenCode target persists to `opencode.json`
 * so the on-demand `opencode acp` process picks it up on the next session/restart.
 */
class LocalRuntimeTargetMcpTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val runtimeDir: File by lazy { temporaryFolder.newFolder() }
    private val targets = mutableListOf<LocalRuntimeTarget>()

    @After
    fun tearDown() {
        targets.forEach(LocalRuntimeTarget::destroy)
    }

    @Test
    fun `adding a server saves it into opencode json with its headers`() =
        runBlocking {
            val target = target()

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
            assertEquals(mapOf("Authorization" to "Bearer t"), target.savedMcpServer("docs")?.headers)
        }

    @Test
    fun `removing a saved server deletes it from opencode json while preserving other config`() =
        runBlocking {
            val target = target()
            openCodeConfig().apply {
                parentFile.mkdirs()
                writeText(
                    """
                    {"provider":{"x":{}},"mcp":{
                      "docs":{"type":"remote","url":"https://example.com/mcp","enabled":true},
                      "other":{"type":"remote","url":"https://other.example/mcp","enabled":true}
                    }}
                    """.trimIndent(),
                )
            }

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
    }

    private fun openCodeConfig() = File(runtimeDir, "environment/rootfs/root/.config/opencode/opencode.json")

    private fun target(): LocalRuntimeTarget {
        runtimeDir.resolve("environment/rootfs/usr/local/bin/opencode").apply {
            parentFile.mkdirs()
            writeText("binary")
        }
        runtimeDir.resolve("metadata.json").writeText("""{"version":"1.18.3","installedAt":123}""")
        val manager = LocalRuntimeManager(runtimeDirectory = runtimeDir, abi = "arm64-v8a")
        val acpRuntime =
            LocalOpenCodeAcpRuntime(
                runtimeDirectory = runtimeDir,
                installedRuntimeProvider = {
                    val rootfs = File(runtimeDir, "environment/rootfs")
                    LocalRuntimeInstaller.InstalledRuntime(
                        metadata = LocalRuntimeMetadata(version = "1.18.3", installedAt = 123L),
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
                        openCode = File(rootfs, "usr/local/bin/opencode"),
                    )
                },
                processStarter = { error("not launched in MCP config tests") },
            )
        val backend = LocalOpenCodeBackend(acpRuntime = acpRuntime)
        return LocalRuntimeTarget(
            runtimeManager = manager,
            backend = backend,
            mcpConfig = AgentMcpConfig { listOf(File(runtimeDir, "environment/rootfs")) },
        ).also(targets::add)
    }
}
