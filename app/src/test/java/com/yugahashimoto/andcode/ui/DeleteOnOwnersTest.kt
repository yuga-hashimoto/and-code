package com.yugahashimoto.andcode.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class DeleteOnOwnersTest {
    private val targets = listOf("local-opencode", "claude", "codex")

    @Test
    fun `a chat with a known owner is deleted only there`() {
        val owners = mapOf("a" to "claude")

        assertEquals(listOf("claude"), deletionTargets("a", owners, targets) { it })
    }

    @Test
    fun `a chat with no known owner, or an owner that is gone, is tried everywhere`() {
        assertEquals(targets, deletionTargets("unknown", emptyMap(), targets) { it })
        assertEquals(targets, deletionTargets("a", mapOf("a" to "removed-runtime"), targets) { it })
    }

    @Test
    fun `only deleted chats are returned and a failure does not stop the batch`() =
        runTest {
            val owners = mapOf("a" to "local-opencode", "b" to "local-opencode", "c" to "claude")
            val calls = mutableListOf<Pair<String, String>>()

            val deleted =
                deleteOnOwners(listOf("a", "b", "c"), owners, targets, { it }) { target, id ->
                    calls += target to id
                    if (id == "b") error("ephemeral server timed out")
                    true
                }

            assertEquals(setOf("a", "c"), deleted)
            assertEquals(setOf("local-opencode" to "a", "local-opencode" to "b", "claude" to "c"), calls.toSet())
        }

    @Test
    fun `one runtime deletes its chats one at a time`() =
        runTest {
            val owners = mapOf("a" to "local-opencode", "b" to "local-opencode")
            val gates = mapOf("a" to CompletableDeferred<Unit>(), "b" to CompletableDeferred<Unit>())
            val started = mutableListOf<String>()

            val batch =
                async {
                    deleteOnOwners(listOf("a", "b"), owners, targets, { it }) { _, id ->
                        started += id
                        gates.getValue(id).await()
                        true
                    }
                }
            runCurrent()
            assertEquals(listOf("a"), started)

            gates.getValue("a").complete(Unit)
            runCurrent()
            assertEquals(listOf("a", "b"), started)

            gates.getValue("b").complete(Unit)
            assertEquals(setOf("a", "b"), batch.await())
        }

    @Test
    fun `runOnOwners routes batch archive only to owning targets and omits failures`() =
        runTest {
            val owners = mapOf("claude-1" to "claude", "codex-1" to "codex")
            val calls = mutableListOf<Pair<String, String>>()

            val archived =
                runOnOwners(listOf("claude-1", "codex-1"), owners, targets, { it }) { target, id ->
                    calls += target to id
                    if (id == "codex-1") error("codex unavailable")
                    true
                }

            assertEquals(setOf("claude-1"), archived)
            assertEquals(setOf("claude" to "claude-1", "codex" to "codex-1"), calls.toSet())
        }
}
