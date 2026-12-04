package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The archived list reads `thread/list` page by page, so a long archive is not cut off after the
 * first page, and it never shows a live chat as archived when an older Codex ignores the filter.
 */
class CodexArchivedThreadsTest {
    @Test
    fun `follows the next cursor and asks for archived threads on every page`() =
        runBlocking {
            val sent = mutableListOf<JsonObject>()
            val pages = listOf(page(listOf("a1", "a2"), next = "c1"), page(listOf("a3"), next = null))

            val threads = codexArchivedThreads(activeIds = emptySet()) { params -> pages[sent.size].also { sent += params } }

            assertEquals(listOf("a1", "a2", "a3"), threads.ids())
            assertEquals(listOf("true", "true"), sent.map { it.getValue("archived").jsonPrimitive.content })
            assertNull(sent[0]["cursor"])
            assertEquals("c1", sent[1].getValue("cursor").jsonPrimitive.content)
        }

    @Test
    fun `stops after the page cap`() =
        runBlocking {
            var calls = 0

            val threads =
                codexArchivedThreads(activeIds = emptySet(), maxPages = 3) {
                    calls++
                    page(listOf("t$calls"), next = "c$calls")
                }

            assertEquals(3, calls)
            assertEquals(listOf("t1", "t2", "t3"), threads.ids())
        }

    @Test
    fun `stops when the server repeats a cursor`() =
        runBlocking {
            var calls = 0

            val threads =
                codexArchivedThreads(activeIds = emptySet()) {
                    calls++
                    page(listOf("t$calls"), next = "same")
                }

            assertEquals(2, calls)
            assertEquals(listOf("t1", "t2"), threads.ids())
        }

    /** An older Codex ignores `archived` and answers with the active threads. */
    @Test
    fun `leaves out threads the active list also returns`() =
        runBlocking {
            val threads = codexArchivedThreads(activeIds = setOf("live")) { page(listOf("live", "gone"), next = null) }

            assertEquals(listOf("gone"), threads.ids())
        }

    /**
     * An older Codex that ignores the filter but pages: the later pages are active threads beyond the
     * first page of the active list, so the walk must stop at the first page that shows the filter
     * was ignored instead of listing them as archived.
     */
    @Test
    fun `stops at a page that shows the filter was ignored`() =
        runBlocking {
            var calls = 0
            val pages = listOf(page(listOf("live"), next = "c1"), page(listOf("live2"), next = null))

            val threads = codexArchivedThreads(activeIds = setOf("live")) { pages[calls++] }

            assertEquals(1, calls)
            assertEquals(emptyList<String>(), threads.ids())
        }

    @Test
    fun `a thread repeated across pages is listed once`() =
        runBlocking {
            val pages = listOf(page(listOf("a1"), next = "c1"), page(listOf("a1", "a2"), next = null))
            var calls = 0

            val threads = codexArchivedThreads(activeIds = emptySet()) { pages[calls++] }

            assertEquals(listOf("a1", "a2"), threads.ids())
        }

    @Test
    fun `a response without data lists nothing`() =
        runBlocking {
            val threads = codexArchivedThreads(activeIds = emptySet()) { buildJsonObject { } }

            assertEquals(emptyList<String>(), threads.ids())
        }

    private fun page(
        ids: List<String>,
        next: String?,
    ): JsonObject =
        buildJsonObject {
            put("data", buildJsonArray { ids.forEach { id -> add(buildJsonObject { put("id", id) }) } })
            next?.let { put("nextCursor", JsonPrimitive(it)) }
        }

    private fun List<JsonObject>.ids(): List<String> = map { it.getValue("id").jsonPrimitive.content }
}
