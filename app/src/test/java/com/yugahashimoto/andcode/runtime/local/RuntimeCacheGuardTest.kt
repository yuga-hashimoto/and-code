package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RuntimeCacheGuardTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun runtimeWithCache(): File {
        val runtime = temporaryFolder.newFolder("runtime")
        File(runtime, "cache/apk").mkdirs()
        File(runtime, "cache/alpine.tar.gz").writeText("archive")
        File(runtime, "cache/apk/pkg.apk").writeText("package")
        File(runtime, "workspace").mkdirs()
        File(runtime, "workspace/notes.txt").writeText("keep")
        return runtime
    }

    @Test
    fun `clear empties the cache and leaves everything else`() {
        val runtime = runtimeWithCache()

        assertEquals(RuntimeCacheGuard.ClearResult.CLEARED, RuntimeCacheGuard.clear(runtime))

        assertTrue(File(runtime, "cache").isDirectory)
        assertEquals(0, File(runtime, "cache").listFiles()!!.size)
        assertEquals("keep", File(runtime, "workspace/notes.txt").readText())
    }

    @Test
    fun `clear refuses while an install is running and works once it ends`() =
        runTest {
            val runtime = runtimeWithCache()
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val install =
                async {
                    RuntimeCacheGuard.whileInstalling {
                        started.complete(Unit)
                        finish.await()
                    }
                }
            started.await()

            assertEquals(RuntimeCacheGuard.ClearResult.BUSY, RuntimeCacheGuard.clear(runtime))
            assertTrue(File(runtime, "cache/alpine.tar.gz").exists())

            finish.complete(Unit)
            install.await()
            assertEquals(RuntimeCacheGuard.ClearResult.CLEARED, RuntimeCacheGuard.clear(runtime))
            assertFalse(File(runtime, "cache/alpine.tar.gz").exists())
        }

    @Test
    fun `an install that fails still releases the cache`() =
        runTest {
            val runtime = runtimeWithCache()

            runCatching { RuntimeCacheGuard.whileInstalling { error("download failed") } }

            assertEquals(RuntimeCacheGuard.ClearResult.CLEARED, RuntimeCacheGuard.clear(runtime))
        }

    @Test
    fun `clear with no cache folder succeeds`() {
        assertEquals(RuntimeCacheGuard.ClearResult.CLEARED, RuntimeCacheGuard.clear(temporaryFolder.newFolder("empty")))
    }
}
