package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicReference

class LocalOpenCodeRuntimeSkillsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `skills reads the installed runtime off the caller's thread`() =
        runBlocking {
            val callerThread = Thread.currentThread()
            val providerThread = AtomicReference<Thread?>()
            val runtime =
                LocalOpenCodeAcpRuntime(
                    runtimeDirectory = folder.newFolder(),
                    installedRuntimeProvider = {
                        providerThread.set(Thread.currentThread())
                        null
                    },
                    processStarter = { error("skills must not launch ACP") },
                )

            runtime.skills()

            assertNotNull(providerThread.get())
            assertNotSame(callerThread, providerThread.get())
        }
}
