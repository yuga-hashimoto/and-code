package com.yugahashimoto.andcode.runtime.local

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

    private val targets = mutableListOf<LocalRuntimeTarget>()

    @After
    fun tearDown() {
        targets.forEach(LocalRuntimeTarget::destroy)
    }

    @Test
    fun `local ACP target exposes questions, permissions, custom providers, and hides raw config editing and MCP OAuth`() {
        val runtimeDir = temporaryFolder.newFolder("local-acp")
        val manager = LocalRuntimeManager(runtimeDirectory = runtimeDir, abi = "arm64-v8a")
        val acpRuntime =
            LocalOpenCodeAcpRuntime(
                runtimeDirectory = runtimeDir,
                installedRuntimeProvider = { null },
                processStarter = { error("not launched") },
            )
        val target =
            LocalRuntimeTarget(
                runtimeManager = manager,
                backend = LocalOpenCodeBackend(acpRuntime = acpRuntime),
            ).also(targets::add)

        val capabilities = target.capabilities
        assertFalse(capabilities.editMessages)
        assertFalse(capabilities.configEditing)
        assertFalse(capabilities.mcpOAuth)
        assertTrue(capabilities.customProviders)
        assertTrue(capabilities.questions)
        assertTrue(capabilities.permissions)
        assertTrue(capabilities.toolEvents)
        assertFalse(capabilities.forkSessions)
    }

    @Test
    fun `applyLocalConfigChange restarts the local runtime manager`() =
        runBlocking {
            val events = mutableListOf<String>()
            val metadata = LocalRuntimeMetadata(version = "2.4.6", installedAt = 123)
            val runtimeDir = temporaryFolder.newFolder("restart-runtime")
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = runtimeDir,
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
            val acpRuntime =
                LocalOpenCodeAcpRuntime(
                    runtimeDirectory = runtimeDir,
                    installedRuntimeProvider = { null },
                    processStarter = { error("not launched") },
                )
            val target =
                LocalRuntimeTarget(
                    runtimeManager = manager,
                    backend = LocalOpenCodeBackend(acpRuntime = acpRuntime),
                ).also(targets::add)

            target.applyLocalConfigChange()

            assertEquals(listOf("stop"), events)
        }
}
