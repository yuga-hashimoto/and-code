package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.RuntimeState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class LocalRuntimeTargetStateTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `an update in progress does not stop the backend and broken states still do`() =
        runBlocking {
            val runtime = temporaryFolder.newFolder("target-runtime")
            writeRuntime(runtime)
            val prepareStarted = CompletableDeferred<Unit>()
            val releasePrepare = CompletableDeferred<Unit>()
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = runtime,
                    abi = "arm64-v8a",
                    updateEngine = GatedUpdateEngine(prepareStarted, releasePrepare),
                )
            val acpRuntime =
                LocalOpenCodeAcpRuntime(
                    runtimeDirectory = runtime,
                    installedRuntimeProvider = { null },
                    processStarter = { error("unused") },
                )
            val stopCalls = AtomicInteger()
            val target =
                LocalRuntimeTarget(
                    runtimeManager = manager,
                    backend = LocalOpenCodeBackend(acpRuntime),
                    stopBackendProcess = { stopCalls.incrementAndGet() },
                )

            val update = async(Dispatchers.IO) { manager.updateToLatest() }
            withTimeout(5_000) { prepareStarted.await() }
            awaitState("the update to be published") { target.state.value is RuntimeState.Connecting }
            assertEquals("a download must not stop the running chat", 0, stopCalls.get())

            releasePrepare.complete(Unit)
            assertTrue(update.await().isFailure)
            awaitState("the failed update to restore Ready") { target.state.value is RuntimeState.Connected }
            assertEquals(0, stopCalls.get())

            assertTrue(runtime.resolve("metadata.json").delete())
            assertTrue(manager.restart().isFailure)
            awaitState("the broken runtime to be published") { target.state.value is RuntimeState.Failed }
            assertEquals(1, stopCalls.get())

            manager.status()
            awaitState("the missing runtime to be published") { target.state.value is RuntimeState.Unavailable }
            assertEquals(2, stopCalls.get())

            target.destroy()
        }

    private suspend fun awaitState(
        description: String,
        condition: () -> Boolean,
    ) {
        val reached =
            withTimeoutOrNull(5_000) {
                while (!condition()) delay(POLL_INTERVAL_MILLIS)
                true
            } ?: false
        assertTrue("Timed out waiting for $description", reached)
    }

    private fun writeRuntime(runtime: File) {
        runtime.resolve("environment/rootfs/usr/local/bin/opencode").apply {
            parentFile.mkdirs()
            writeText("binary")
        }
        runtime.resolve("metadata.json").writeText("""{"version":"1.0.0","installedAt":1}""")
    }

    private class GatedUpdateEngine(
        private val prepareStarted: CompletableDeferred<Unit>,
        private val releasePrepare: CompletableDeferred<Unit>,
    ) : LocalRuntimeUpdateEngine {
        override suspend fun check(
            currentVersion: String,
            abi: String,
        ): LocalRuntimeUpdateCheck =
            LocalRuntimeUpdateCheck.Available(
                currentVersion = currentVersion,
                release =
                    LocalRuntimeRelease(
                        version = "2.0.0",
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
        ): PreparedRuntimeUpdate {
            prepareStarted.complete(Unit)
            releasePrepare.await()
            error("network failed")
        }

        override suspend fun activate(prepared: PreparedRuntimeUpdate): LocalRuntimeMetadata = error("unused")

        override suspend fun commit() = error("unused")

        override suspend fun recover(): LocalRuntimeMetadata? = null

        override suspend fun rollback(): LocalRuntimeMetadata = error("unused")

        override suspend fun rollbackVersion(): String? = null
    }

    private companion object {
        const val POLL_INTERVAL_MILLIS = 10L
    }
}
