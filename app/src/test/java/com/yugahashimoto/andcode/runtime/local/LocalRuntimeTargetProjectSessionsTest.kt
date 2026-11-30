package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.FakeOpenCodeProtocol
import com.yugahashimoto.andcode.runtime.FakeOpenCodeServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The local runtime's V1 server has the same exact-directory default as a remote one, so its target
 * must ask for the whole project too or subfolder chats never reach the app's session list.
 */
class LocalRuntimeTargetProjectSessionsTest {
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
    fun `the local v1 target includes chats started in a project subfolder`() =
        runBlocking {
            val fake = start(FakeOpenCodeProtocol.V1)
            val target =
                LocalRuntimeTarget(
                    LocalRuntimeManager(runtimeDirectory = temporaryFolder.newFolder(), abi = "arm64-v8a"),
                    backend = LocalOpenCodeBackend(portProvider = { fake.port }),
                ).also(targets::add)

            val sessions = target.listSessions()

            assertEquals(listOf("ses_sub", "ses_root", "ses_global"), sessions.map { it.id })
        }

    private fun start(protocol: FakeOpenCodeProtocol): FakeOpenCodeServer = FakeOpenCodeServer(protocol).also { server = it }
}
