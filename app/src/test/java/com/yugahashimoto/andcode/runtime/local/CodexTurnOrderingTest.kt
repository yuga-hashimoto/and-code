package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class CodexTurnOrderingTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `a late start response cannot overwrite the next accepted model`() =
        runBlocking {
            val nextModel = "next"
            val loaded = CodexLoadedThreads()
            loaded.markLoaded("s", JsonObject(emptyMap()))
            val response = CompletableDeferred<Unit>()
            val first =
                async(start = CoroutineStart.UNDISPATCHED) {
                    loaded.withTurnLock("s") {
                        response.await()
                        loaded.acceptedModel("s", "first")
                    }
                }
            val next =
                async(start = CoroutineStart.UNDISPATCHED) {
                    loaded.withTurnLock("s") { loaded.acceptedModel("s", nextModel) }
                }
            val other =
                async(start = CoroutineStart.UNDISPATCHED) {
                    loaded.withTurnLock("other") { true }
                }
            assertFalse(next.isCompleted)
            assertTrue(other.isCompleted)
            response.complete(Unit)
            assertEquals("first", first.await())
            assertEquals(nextModel, next.await())
            assertEquals(nextModel, loaded.acceptedModel("s", null))
        }

    @Test
    fun `start response cannot resurrect a turn completed before the caller resumed`() =
        runBlocking {
            val runtime = CodexRuntime(folder.root, installedRuntimeProvider = { null })
            val client = CodexJsonRpcClient(ByteArrayOutputStream(), onNotification = runtime::handleNotification)
            val pending =
                async(start = CoroutineStart.UNDISPATCHED) {
                    runtime.startTurn("s") { client.call("turn/start") }
                }
            client.receiveLine("""{"id":1,"result":{"turn":{"id":"t"}}}""")
            client.receiveLine("""{"method":"turn/started","params":{"threadId":"s","turn":{"id":"t"}}}""")
            assertEquals("t", runtime.activeTurnId("s"))
            assertTrue(runtime.needsForeground.value)
            client.receiveLine("""{"method":"turn/completed","params":{"threadId":"s","turn":{"id":"t"}}}""")
            assertFalse(pending.isCompleted)
            pending.await()
            assertNull(runtime.activeTurnId("s"))
            assertFalse(runtime.needsForeground.value)
        }

    @Test
    fun `late completion cannot clear the replacement turn`() {
        val runtime = CodexRuntime(folder.root, installedRuntimeProvider = { null })
        val client = CodexJsonRpcClient(ByteArrayOutputStream(), onNotification = runtime::handleNotification)
        client.receiveLine("""{"method":"turn/started","params":{"threadId":"s","turn":{"id":"old"}}}""")
        client.receiveLine("""{"method":"turn/started","params":{"threadId":"s","turn":{"id":"new"}}}""")
        client.receiveLine("""{"method":"turn/completed","params":{"threadId":"s","turn":{"id":"old"}}}""")
        assertEquals("new", runtime.activeTurnId("s"))
        assertTrue(runtime.needsForeground.value)
    }
}
