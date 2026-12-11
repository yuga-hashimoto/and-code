package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.FakeOpenCodeProtocol
import com.yugahashimoto.andcode.runtime.FakeOpenCodeServer
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalRuntimeTargetCapabilitiesTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private var server: FakeOpenCodeServer? = null
    private val targets = mutableListOf<LocalRuntimeTarget>()

    @After
    fun tearDown() {
        targets.forEach(LocalRuntimeTarget::destroy)
        server?.shutdown()
    }

    @Test
    fun `a local V2 server hides raw config editing and MCP OAuth while keeping custom providers enabled`() =
        runBlocking {
            val fake = FakeOpenCodeServer(FakeOpenCodeProtocol.V2).also { server = it }
            val runtimeDir = temporaryFolder.newFolder("local-v2")
            runtimeDir.resolve("environment/rootfs/usr/local/bin/opencode").apply {
                parentFile.mkdirs()
                writeText("binary")
            }
            runtimeDir.resolve("metadata.json").writeText(
                """{"version":"2.4.6","port":${fake.port},"installedAt":123}""",
            )
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = runtimeDir,
                    abi = "arm64-v8a",
                    portProbe = { true },
                    processAlive = { true },
                )
            val target = LocalRuntimeTarget(manager).also(targets::add)

            target.connect().getOrThrow()

            val capabilities = target.capabilities
            assertFalse(capabilities.editMessages)
            assertFalse(capabilities.configEditing)
            assertFalse(capabilities.mcpOAuth)
            assertTrue(capabilities.customProviders)
            assertTrue(capabilities.questions)
        }

    @Test
    fun `applyLocalConfigChange restarts the local runtime manager and notifies the post-restart hook`() =
        runBlocking {
            val events = mutableListOf<String>()
            val metadata = LocalRuntimeMetadata(version = "2.4.6", port = 4097, installedAt = 123)
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.newFolder("restart-runtime"),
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
            val target =
                LocalRuntimeTarget(
                    runtimeManager = manager,
                    onAfterLocalRestart = { events += "service" },
                ).also(targets::add)

            target.applyLocalConfigChange()

            assertEquals(listOf("stop", "start", "service"), events)
        }
}
