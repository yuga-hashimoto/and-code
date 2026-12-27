package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.data.repository.UsageRepository
import com.yugahashimoto.andcode.feature.usage.UsageRange
import com.yugahashimoto.andcode.feature.usage.UsageReport
import com.yugahashimoto.andcode.runtime.LocalAgent
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CodexUsageStoreTest {
    @Test
    fun `implicit turns follow the loaded thread model and accepted overrides`() {
        val loaded = CodexLoadedThreads()
        val selected = "explicit"
        val result = defaultCodexJson.parseToJsonElement("""{"model":"configured"}""").jsonObject
        loaded.markLoaded("s", result)
        assertEquals("configured", loaded.acceptedModel("s", null))
        assertEquals(selected, loaded.acceptedModel("s", selected))
        assertEquals(selected, loaded.acceptedModel("s", null))
        assertNull(loaded.acceptedModel("unknown", null))
        val resumed = CodexLoadedThreads()
        resumed.markLoaded("s", result)
        assertEquals("configured", resumed.acceptedModel("s", null))
    }

    @get:Rule
    val folder = TemporaryFolder()

    private fun sample(total: Long): JsonObject =
        defaultCodexJson.parseToJsonElement(
            """{"total":{"totalTokens":$total},"last":{"inputTokens":1000,"cachedInputTokens":600,
            "outputTokens":200,"reasoningOutputTokens":50,"totalTokens":1200}}""",
        ).jsonObject

    @Test
    fun `the session observer reads existing counts and follows only that session`() =
        runBlocking {
            val runtime = CodexRuntime(folder.root, { error("Unexpected runtime access") })
            val store = runtime.usage
            store.started("s", "a")
            store.record("s", "a", sample(1200))
            val observed =
                withTimeout(5000) {
                    CodexTarget(runtime).observeUsage("s")
                        .onEach {
                            store.started("other", "a")
                            store.record("other", "a", sample(1200))
                            store.record("s", "a", sample(2400))
                        }.take(2)
                        .toList()
                }
            assertEquals(listOf(400L, 800L), observed.map { it.single().tokens.input })
        }

    @Test
    fun `live usage survives reopening without importing earlier costs or fetching history`() =
        runBlocking {
            val runtime = CodexRuntime(folder.root, { error("Unexpected runtime access") })

            fun notify(
                method: String,
                body: String,
            ) {
                runtime.handleNotification(method, defaultCodexJson.parseToJsonElement(body))
            }

            fun record(total: Long) {
                notify("thread/tokenUsage/updated", """{"threadId":"s","turnId":"a","tokenUsage":${sample(total)}}""")
            }
            record(50000)
            notify("turn/started", """{"threadId":"s","turn":{"id":"a"}}""")
            record(51200)
            record(51200)
            notify("turn/completed", """{"threadId":"s","turn":{"id":"a","status":"completed"}}""")
            record(52400)
            assertNull(runtime.activeTurnId("s"))
            assertTrue(runtime.storedMessages("s").isEmpty())
            val target = CodexTarget(CodexRuntime(folder.root, { error("Unexpected scan") }))
            val ref = RuntimeSessionRef(target.id, LocalAgent.CODEX, OpenCodeSession(id = "s"))
            val repository = UsageRepository(targets = { listOf(target) })
            val chats = repository.collect(listOf(ref)).last().chats
            val report = UsageReport.build(chats, UsageRange.ALL, System.currentTimeMillis())
            assertEquals(2400L, report.totals.tokens)
            assertEquals(1, report.totals.turns)
            assertEquals(0, report.untrackedChats)
            assertEquals(2400L, report.agents.single().totals.tokens)
            assertNull(report.totals.cost)
        }

    @Test
    fun `cached input and reasoning are subsets and sessions do not share counters`() {
        val store = CodexUsageStore(folder.root)
        for (id in listOf("s", "other")) {
            store.started(id, "a")
            store.record(id, "a", sample(1200))
            store.model(id, "a", "test-model")
        }
        store.started("s", "b")
        store.record("s", "b", sample(2400))
        store.record("s", "b", sample(1200))
        assertEquals(2, store.read("s").size)
        store.remove("s")
        store.record("s", "b", sample(3600))
        assertTrue(store.read("s").isEmpty())
        val row = store.read("other").single()
        assertEquals("test-model", row.model)
        assertEquals(400L, row.tokens.input)
        assertEquals(600L, row.tokens.cache?.read)
        assertEquals(150L, row.tokens.output)
        assertEquals(50L, row.tokens.reasoning)
    }

    @Test
    fun `a model reported before the start belongs only to the matching turn`() {
        val store = CodexUsageStore(folder.root)
        store.model("s", "a", "first")
        store.record("s", "a", sample(1200))
        assertTrue(store.read("s").isEmpty())
        store.started("s", "a")
        store.record("s", "a", sample(2400))
        store.started("s", "b")
        store.record("s", "b", sample(3600))
        assertEquals(listOf("first", null), store.read("s").map { it.model })
    }

    @Test
    fun `a gap credits only the last call and a corrupt ledger is preserved`() {
        val store = CodexUsageStore(folder.root)
        store.started("s", "a")
        store.record("s", "a", sample(1200))
        store.record("s", "a", sample(6000))
        assertEquals(800L, store.read("s").single().tokens.input)
        val ledger = folder.root.resolve("s.json")
        ledger.writeText("invalid")
        store.record("s", "a", sample(7200))
        assertEquals("invalid", ledger.readText())
    }

    @Test
    fun `invalid snapshots do not advance the high water mark`() {
        val store = CodexUsageStore(folder.root)
        store.started("s", "a")
        store.record("s", "a", JsonObject(emptyMap()))
        store.record("s", "a", sample(-1))
        store.record("s", "other", sample(2400))
        assertTrue(store.read("s").isEmpty())
        store.record("s", "a", sample(1200))
        assertEquals(1, store.read("s").size)
    }

    @Test
    fun `a later turn counts again after Codex restarts its total`() {
        val store = CodexUsageStore(folder.root)
        store.started("s", "a")
        store.record("s", "a", sample(6000))
        store.record("s", "a", sample(4800))
        store.started("s", "b")
        store.record("s", "b", sample(1200))
        store.record("s", "b", sample(2400))
        assertEquals(listOf(1, 2), store.read("s").map { it.tokens.input.toInt() / 400 })
    }
}
