package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.diagnostics.provesRunProgress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CodexHistoryTest {
    private companion object {
        const val COMMAND_EXECUTION = "commandExecution"
        const val ITEM_COMPLETED = "item/completed"
        const val FIRST_REPLY = "first"
        const val SECOND_REPLY = "second"
        const val THIRD_REPLY = "third"
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }

    private fun parseObject(raw: String): JsonObject = json.parseToJsonElement(raw).jsonObject

    @Test
    fun `command ordering respects ties missing timestamps and turn boundaries`() {
        fun entry(
            turn: String,
            start: String,
        ) = parseObject("""{"turnId":"$turn","startedAtMs":$start,"item":{"type":"commandExecution"}}""")

        val entries = listOf(entry("a", "20"), entry("b", "10"), entry("b", "10"), entry("b", "null"), entry("b", "1"))
        val ordered = commandsInStartOrder(entries)
        entries.indices.forEach { assertTrue(entries[it] === ordered[it]) }
    }

    private fun newStore(): ClaudeMessageStore = ClaudeMessageStore(File(tempFolder.root, "codex-messages.json"), defaultCodexJson)

    @Test
    fun `background command finishing after final answer keeps its start position and reply time`() {
        fun item(
            id: String,
            start: Int,
            end: Int,
            type: String,
        ) = parseObject(
            """{"turnId":"t","startedAtMs":$start,"completedAtMs":$end,"item":{"type":"$type","id":"$id","status":"completed"}}""",
        )
        val entries =
            listOf(
                item("p", 29424, 29978, "agentMessage"),
                item("b", 47157, 47302, COMMAND_EXECUTION),
                item("c", 51866, 51873, COMMAND_EXECUTION),
                item("d", 56431, 56743, COMMAND_EXECUTION),
                item("e", 67714, 69867, COMMAND_EXECUTION),
                item("f", 73862, 75384, COMMAND_EXECUTION),
                parseObject(
                    """{"turnId":"t","startedAtMs":77754,"completedAtMs":79881,
                    "item":{"type":"agentMessage","phase":"final_answer","id":"z","text":"done"}}""",
                ),
                item("a", 32179, 122396, COMMAND_EXECUTION),
            )
        val reply = codexHistoryMessages("s", entries).single()
        assertEquals(listOf("p-text", "a", "b", "c", "d", "e", "f", "z-text"), reply.parts.map { it.id })
        assertEquals(79881L, reply.info.time.completed)
        val stale =
            reply.copy(
                parts = reply.parts.filterNot { it.id == "a" } + reply.parts[1],
                info = reply.info.copy(time = reply.info.time.copy(completed = 122396)),
            )
        assertEquals(reply, recoverCodexMessages(listOf(stale), listOf(reply)).single())
    }

    @Test
    fun `command without a start stays in place but cannot extend a final answer`() {
        val entries =
            listOf(
                parseObject(
                    """{"turnId":"t","completedAtMs":80000,
                    "item":{"type":"agentMessage","phase":"final_answer","id":"z","text":"done"}}""",
                ),
                parseObject(
                    """{"turnId":"t","completedAtMs":122000,
                    "item":{"type":"commandExecution","id":"a","status":"completed"}}""",
                ),
            )
        val reply = codexHistoryMessages("s", entries).single()
        assertEquals(listOf("z-text", "a"), reply.parts.map { it.id })
        assertEquals(80000L, reply.info.time.completed)
        val stale = reply.copy(info = reply.info.copy(time = reply.info.time.copy(completed = 122000)))
        assertEquals(reply, recoverCodexMessages(listOf(stale), listOf(reply)).single())
    }

    @Test
    fun `late and duplicate notifications replace the stored tool without reopening the turn`() {
        val store = newStore()
        val parser = CodexItemParser(store::list)

        fun send(
            method: String,
            raw: String,
        ): CodexItemParser.Parsed {
            val parsed = parser.handleNotification("s", method, parseObject(raw))
            parsed.messages.forEach { store.upsert("s", it) }
            return parsed
        }
        send("item/started", """{"turnId":"t","item":{"type":"commandExecution","id":"cmd","status":"inProgress"}}""")
        send(ITEM_COMPLETED, """{"turnId":"t","item":{"type":"agentMessage","id":"a","text":"done"}}""")
        send("turn/completed", """{"turn":{"id":"t"}}""")
        repeat(2) {
            val parsed =
                send(
                    ITEM_COMPLETED,
                    """{"turnId":"t","item":{"type":"commandExecution","id":"cmd","status":"completed","aggregatedOutput":"ok"}}""",
                )
            assertTrue((parsed.events.single() as com.yugahashimoto.andcode.core.api.OpenCodeEvent.MessagePartUpdated).settled)
            assertTrue(!parsed.events.single().provesRunProgress())
            val reply = store.list("s").single()
            assertEquals(listOf("cmd", "a-text"), reply.parts.map { it.id })
            assertEquals("done", reply.text)
            assertEquals("ok", reply.parts.first().state?.get("output")?.jsonPrimitive?.content)
        }
    }

    @Test
    fun `entries convert into ordered user and assistant messages across two turns with tools and timestamps`() {
        val entries =
            listOf(
                parseObject(
                    """
                    {
                      "turnId": "turn-1",
                      "item": {
                        "type": "userMessage",
                        "id": "um-1",
                        "content": [{"type": "text", "text": "Check files", "text_elements": []}],
                        "startedAtMs": 1795939368593,
                        "completedAtMs": 1795939368599
                      },
                      "startedAtMs": 1795939368593,
                      "completedAtMs": 1795939368599
                    }
                    """.trimIndent(),
                ),
                parseObject(
                    """
                    {
                      "turnId": "turn-1",
                      "item": {
                        "type": "commandExecution",
                        "id": "cmd-1",
                        "command": "ls -la",
                        "status": "completed",
                        "aggregatedOutput": "README.md\n"
                      },
                      "startedAtMs": 1795939369000,
                      "completedAtMs": 1795939369500
                    }
                    """.trimIndent(),
                ),
                parseObject(
                    """
                    {
                      "turnId": "turn-1",
                      "item": {
                        "type": "agentMessage",
                        "id": "am-1",
                        "text": "Found README.md.",
                        "phase": "final_answer"
                      },
                      "startedAtMs": 1795939370000,
                      "completedAtMs": 1795939370708
                    }
                    """.trimIndent(),
                ),
                parseObject(
                    """
                    {
                      "turnId": "turn-2",
                      "item": {
                        "type": "userMessage",
                        "id": "um-2",
                        "content": [{"type": "text", "text": "Reply with exactly three words.", "text_elements": []}],
                        "startedAtMs": 1795939400000,
                        "completedAtMs": 1795939400010
                      }
                    }
                    """.trimIndent(),
                ),
                parseObject(
                    """
                    {
                      "turnId": "turn-2",
                      "item": {
                        "type": "agentMessage",
                        "id": "am-2",
                        "text": "Exactly three words.",
                        "phase": "final_answer",
                        "startedAtMs": 1795939401000,
                        "completedAtMs": 1795939401200
                      }
                    }
                    """.trimIndent(),
                ),
            )

        val messages = codexHistoryMessages("thr-1", entries)

        assertEquals(4, messages.size)

        // Turn 1 user message
        assertEquals("um-1", messages[0].info.id)
        assertEquals("user", messages[0].info.role)
        assertEquals("Check files", messages[0].text)
        assertEquals(1795939368593L, messages[0].info.time.created)
        assertEquals(1795939368599L, messages[0].info.time.completed)

        // Turn 1 assistant message merges commandExecution and agentMessage in order, spanning both timestamps
        assertEquals("codex-turn-turn-1", messages[1].info.id)
        assertEquals("assistant", messages[1].info.role)
        assertEquals(2, messages[1].parts.size)
        assertEquals("tool", messages[1].parts[0].type)
        assertEquals("bash", messages[1].parts[0].tool)
        assertEquals("completed", messages[1].parts[0].state?.get("status")?.jsonPrimitive?.content)
        assertEquals("text", messages[1].parts[1].type)
        assertEquals("Found README.md.", messages[1].parts[1].text)
        assertEquals(1795939369000L, messages[1].info.time.created)
        assertEquals(1795939370708L, messages[1].info.time.completed)

        // Turn 2 falls back to item-level timestamps when entry-level ones are absent
        assertEquals("um-2", messages[2].info.id)
        assertEquals("user", messages[2].info.role)
        assertEquals("Reply with exactly three words.", messages[2].text)
        assertEquals(1795939400000L, messages[2].info.time.created)

        assertEquals("codex-turn-turn-2", messages[3].info.id)
        assertEquals("assistant", messages[3].info.role)
        assertEquals("Exactly three words.", messages[3].text)
        assertEquals(1795939401000L, messages[3].info.time.created)
        assertEquals(1795939401200L, messages[3].info.time.completed)
    }

    @Test
    fun `backfill pages across nextCursor, persists to store, and does not re-fetch on reload`() =
        runBlocking {
            val storeFile = File(tempFolder.root, "codex-messages.json")
            val store = ClaudeMessageStore(storeFile, defaultCodexJson)
            val seenParams = mutableListOf<JsonObject>()
            val pages =
                mapOf<String?, JsonObject>(
                    null to
                        parseObject(
                            """
                            {
                              "data": [
                                {
                                  "turnId": "turn-1",
                                  "item": {
                                    "type": "agentMessage",
                                    "id": "am-1",
                                    "text": "Hi there"
                                  },
                                  "startedAtMs": 2000,
                                  "completedAtMs": 2500
                                }
                              ],
                              "nextCursor": "cursor-page-2"
                            }
                            """.trimIndent(),
                        ),
                    "cursor-page-2" to
                        parseObject(
                            """
                            {
                              "data": [
                                {
                                  "turnId": "turn-1",
                                  "item": {
                                    "type": "userMessage",
                                    "id": "um-1",
                                    "content": [{"type": "text", "text": "Hello", "text_elements": []}]
                                  },
                                  "startedAtMs": 1000,
                                  "completedAtMs": 1005
                                }
                              ],
                              "nextCursor": null
                            }
                            """.trimIndent(),
                        ),
                )
            val backfill =
                CodexHistoryBackfill(
                    messageStore = store,
                    isTurnInFlight = { false },
                    fetchPage = { params ->
                        seenParams += params
                        val cursor = params["cursor"]?.jsonPrimitive?.contentOrNull
                        pages.getValue(cursor)
                    },
                )

            val messages = backfill.listMessages("thr-1")

            assertEquals(2, seenParams.size)
            assertEquals("thr-1", seenParams[0]["threadId"]?.jsonPrimitive?.content)
            assertEquals("desc", seenParams[0]["sortDirection"]?.jsonPrimitive?.content)
            assertNull(seenParams[0]["cursor"])
            assertEquals("cursor-page-2", seenParams[1]["cursor"]?.jsonPrimitive?.content)

            // Pages arrive newest-first; the transcript is restored to chronological order and the
            // page-1 reply therefore follows the page-2 prompt.
            assertEquals(listOf("Hello", "Hi there"), messages.map { it.text })

            // Subsequent call serves straight from the store without hitting the app-server again.
            val cached = backfill.listMessages("thr-1")
            assertEquals(2, seenParams.size)
            assertEquals(messages, cached)

            // Flush persisted to disk so a fresh store instance sees the backfilled transcript.
            val reloaded = ClaudeMessageStore(storeFile, defaultCodexJson).list("thr-1")
            assertEquals(listOf("Hello", "Hi there"), reloaded.map { it.text })
        }

    @Test
    fun `empty thread is remembered per process so reloads do not re-query`() =
        runBlocking {
            val store = newStore()
            var calls = 0
            val backfill =
                CodexHistoryBackfill(
                    messageStore = store,
                    isTurnInFlight = { false },
                    fetchPage = {
                        calls++
                        parseObject("""{"data": [], "nextCursor": null}""")
                    },
                )

            assertTrue(backfill.listMessages("thr-empty").isEmpty())
            assertTrue(backfill.listMessages("thr-empty").isEmpty())
            assertEquals(1, calls)
        }

    @Test
    fun `failing call falls back to the store without throwing and can succeed on a later retry`() =
        runBlocking {
            val store = newStore()
            var shouldFail = true
            var calls = 0
            val backfill =
                CodexHistoryBackfill(
                    messageStore = store,
                    isTurnInFlight = { false },
                    fetchPage = {
                        calls++
                        if (shouldFail) throw IllegalStateException("Method not found")
                        parseObject(
                            """
                            {
                              "data": [
                                {
                                  "turnId": "turn-1",
                                  "item": {
                                    "type": "userMessage",
                                    "id": "um-1",
                                    "content": [{"type": "text", "text": "Recovered", "text_elements": []}]
                                  },
                                  "startedAtMs": 5000
                                }
                              ],
                              "nextCursor": null
                            }
                            """.trimIndent(),
                        )
                    },
                )

            assertTrue(backfill.listMessages("thr-1").isEmpty())
            assertEquals(1, calls)

            shouldFail = false
            val recovered = backfill.listMessages("thr-1")
            assertEquals(2, calls)
            assertEquals(listOf("Recovered"), recovered.map { it.text })
        }

    @Test
    fun `does not backfill while a turn is in flight`() =
        runBlocking {
            val store = newStore()
            var calls = 0
            var inFlight = true
            val backfill =
                CodexHistoryBackfill(
                    messageStore = store,
                    isTurnInFlight = { inFlight },
                    fetchPage = {
                        calls++
                        parseObject("""{"data": [], "nextCursor": null}""")
                    },
                )

            assertTrue(backfill.listMessages("thr-live").isEmpty())
            assertEquals(0, calls)

            inFlight = false
            assertTrue(backfill.listMessages("thr-live").isEmpty())
            assertEquals(1, calls)
        }

    @Test
    fun `does not overwrite store if a turn starts while history fetch is suspended`() =
        runBlocking {
            val store = newStore()
            var inFlight = false
            val backfill =
                CodexHistoryBackfill(
                    messageStore = store,
                    isTurnInFlight = { inFlight },
                    fetchPage = {
                        // Simulate a turn starting in AndCode while the RPC was in flight.
                        inFlight = true
                        parseObject(
                            """
                            {
                              "data": [
                                {
                                  "turnId": "turn-old",
                                  "item": {
                                    "type": "userMessage",
                                    "id": "um-old",
                                    "content": [{"type": "text", "text": "Stale", "text_elements": []}]
                                  },
                                  "startedAtMs": 1000
                                }
                              ],
                              "nextCursor": null
                            }
                            """.trimIndent(),
                        )
                    },
                )

            assertTrue(backfill.listMessages("thr-race").isEmpty())
            assertFalse(store.list("thr-race").any { it.text == "Stale" })
        }

    @Test
    fun `paging stops at maxPages and keeps the newest entries in chronological order`() =
        runBlocking {
            val store = newStore()
            var calls = 0
            val seenParams = mutableListOf<JsonObject>()
            val backfill =
                CodexHistoryBackfill(
                    messageStore = store,
                    isTurnInFlight = { false },
                    fetchPage = { params ->
                        calls++
                        seenParams += params
                        // The newest page comes first: page 1 carries Msg 3, page 3 carries Msg 1.
                        val index = 4 - calls
                        parseObject(
                            """
                            {
                              "data": [
                                {
                                  "turnId": "turn-$index",
                                  "item": {
                                    "type": "userMessage",
                                    "id": "um-$index",
                                    "content": [{"type": "text", "text": "Msg $index", "text_elements": []}]
                                  },
                                  "startedAtMs": ${index * 1000L}
                                }
                              ],
                              "nextCursor": "cursor-${calls + 1}"
                            }
                            """.trimIndent(),
                        )
                    },
                    maxPages = 3,
                )

            val messages = backfill.listMessages("thr-capped")
            assertEquals(3, calls)
            assertTrue(seenParams.all { it["sortDirection"]?.jsonPrimitive?.content == "desc" })
            // The three newest entries survive the cap and are listed oldest to newest.
            assertEquals(listOf("Msg 1", "Msg 2", "Msg 3"), messages.map { it.text })
        }

    @Test
    fun `history marks a declined or unfinished tool part as an error`() {
        val entries =
            listOf(
                parseObject(
                    """
                    {
                      "turnId": "turn-1",
                      "item": {"type": "commandExecution", "id": "cmd-done", "command": "ls", "status": "completed"},
                      "startedAtMs": 1000
                    }
                    """.trimIndent(),
                ),
                parseObject(
                    """
                    {
                      "turnId": "turn-1",
                      "item": {"type": "commandExecution", "id": "cmd-running", "command": "sleep 1", "status": "inProgress"},
                      "startedAtMs": 2000
                    }
                    """.trimIndent(),
                ),
                parseObject(
                    """
                    {
                      "turnId": "turn-1",
                      "item": {"type": "fileChange", "id": "patch-declined", "status": "declined", "changes": []},
                      "startedAtMs": 3000
                    }
                    """.trimIndent(),
                ),
            )

        val parts = codexHistoryMessages("thr-1", entries).single().parts
        assertEquals("completed", parts[0].state?.get("status")?.jsonPrimitive?.content)
        assertEquals("error", parts[1].state?.get("status")?.jsonPrimitive?.content)
        assertEquals("error", parts[2].state?.get("status")?.jsonPrimitive?.content)
    }

    @Test
    fun `legacy thread falls back to thread read only for method-not-found and keeps turn order`() =
        runBlocking {
            val store = newStore()
            var readCalls = 0
            var readParams: JsonObject? = null
            val backfill =
                CodexHistoryBackfill(
                    messageStore = store,
                    isTurnInFlight = { false },
                    fetchPage = {
                        throw CodexJsonRpcClient.RpcError(-32601L, "thread/items/list is not supported yet")
                    },
                    readThread = { params ->
                        readCalls++
                        readParams = params
                        parseObject(
                            """
                            {
                              "thread": {
                                "id": "thr-legacy",
                                "turns": [
                                  {
                                    "id": "turn-1",
                                    "status": "completed",
                                    "startedAt": 1700000000,
                                    "completedAt": 1700000002,
                                    "items": [
                                      {"type": "userMessage", "id": "um-1",
                                       "content": [{"type": "text", "text": "Old question", "text_elements": []}]},
                                      {"type": "agentMessage", "id": "am-1", "text": "Old answer"}
                                    ]
                                  }
                                ]
                              }
                            }
                            """.trimIndent(),
                        )
                    },
                )

            val messages = backfill.listMessages("thr-legacy")

            assertEquals(1, readCalls)
            assertEquals("thr-legacy", readParams?.get("threadId")?.jsonPrimitive?.content)
            assertEquals("true", readParams?.get("includeTurns")?.jsonPrimitive?.content)
            // The prompt still precedes its reply even though both share the turn's timestamps:
            // thread/read items carry no timestamps of their own.
            assertEquals(listOf("Old question", "Old answer"), messages.map { it.text })
            assertEquals(1700000000000L, messages[0].info.time.created)
            assertEquals(1700000002000L, messages[0].info.time.completed)
            assertEquals(1700000000000L, messages[1].info.time.created)
            assertEquals(1700000002000L, messages[1].info.time.completed)
        }

    @Test
    fun `a legacy thread read keeps only the newest entries under the total cap`() =
        runBlocking {
            val store = newStore()
            val backfill =
                CodexHistoryBackfill(
                    messageStore = store,
                    isTurnInFlight = { false },
                    fetchPage = { throw CodexJsonRpcClient.RpcError(-32601L, "unsupported") },
                    readThread = {
                        parseObject(
                            """
                            {
                              "thread": {
                                "turns": [
                                  {"id": "turn-1", "startedAt": 1000, "items": [
                                    {"type": "userMessage", "id": "um-1",
                                     "content": [{"type": "text", "text": "Msg 1", "text_elements": []}]}]},
                                  {"id": "turn-2", "startedAt": 2000, "items": [
                                    {"type": "userMessage", "id": "um-2",
                                     "content": [{"type": "text", "text": "Msg 2", "text_elements": []}]}]},
                                  {"id": "turn-3", "startedAt": 3000, "items": [
                                    {"type": "userMessage", "id": "um-3",
                                     "content": [{"type": "text", "text": "Msg 3", "text_elements": []}]}]}
                                ]
                              }
                            }
                            """.trimIndent(),
                        )
                    },
                    pageSize = 1,
                    maxPages = 2,
                )

            val messages = backfill.listMessages("thr-legacy-capped")

            assertEquals(listOf("Msg 2", "Msg 3"), messages.map { it.text })
        }

    @Test
    fun `a failed legacy fallback returns the store and retries on a later open`() =
        runBlocking {
            val store = newStore()
            var readCalls = 0
            var readWorks = false
            val backfill =
                CodexHistoryBackfill(
                    messageStore = store,
                    isTurnInFlight = { false },
                    fetchPage = { throw CodexJsonRpcClient.RpcError(-32601L, "unsupported") },
                    readThread = {
                        readCalls++
                        if (!readWorks) throw CodexJsonRpcClient.RpcError(-32601L, "still unsupported")
                        parseObject(
                            """
                            {
                              "thread": {
                                "turns": [
                                  {"id": "turn-1", "startedAt": 1000, "items": [
                                    {"type": "userMessage", "id": "um-1",
                                     "content": [{"type": "text", "text": "Recovered", "text_elements": []}]}]}
                                ]
                              }
                            }
                            """.trimIndent(),
                        )
                    },
                )

            assertTrue(backfill.listMessages("thr-legacy").isEmpty())
            assertEquals(1, readCalls)

            readWorks = true
            val recovered = backfill.listMessages("thr-legacy")
            assertEquals(2, readCalls)
            assertEquals(listOf("Recovered"), recovered.map { it.text })
        }

    @Test
    fun `rpc errors other than method-not-found do not fall back to thread read`() =
        runBlocking {
            val store = newStore()
            var readCalls = 0
            val backfill =
                CodexHistoryBackfill(
                    messageStore = store,
                    isTurnInFlight = { false },
                    fetchPage = { throw CodexJsonRpcClient.RpcError(-32602L, "invalid params") },
                    readThread = {
                        readCalls++
                        parseObject("""{"thread": {"turns": []}}""")
                    },
                )

            assertTrue(backfill.listMessages("thr-1").isEmpty())
            assertEquals(0, readCalls)
        }

    @Test
    fun `concurrent callers fetch once and the waiter sees the stored result`() =
        runBlocking {
            val store = newStore()
            var calls = 0
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val backfill =
                CodexHistoryBackfill(
                    messageStore = store,
                    isTurnInFlight = { false },
                    fetchPage = {
                        calls++
                        started.complete(Unit)
                        release.await()
                        parseObject(
                            """
                            {
                              "data": [
                                {
                                  "turnId": "turn-1",
                                  "item": {
                                    "type": "userMessage",
                                    "id": "um-1",
                                    "content": [{"type": "text", "text": "Hello", "text_elements": []}]
                                  },
                                  "startedAtMs": 1000
                                }
                              ],
                              "nextCursor": null
                            }
                            """.trimIndent(),
                        )
                    },
                )

            val first = async { backfill.listMessages("thr-1") }
            started.await()
            // UNDISPATCHED runs the waiter up to its first suspension: the per-session lock, or the
            // fetch itself before the fix.
            val second = async(start = CoroutineStart.UNDISPATCHED) { backfill.listMessages("thr-1") }
            release.complete(Unit)

            assertEquals(listOf("Hello"), first.await().map { it.text })
            assertEquals(listOf("Hello"), second.await().map { it.text })
            assertEquals(1, calls)
        }

    @Test
    fun `a turn whose items are split by another turn keeps all of them`() {
        fun reply(
            turn: String,
            id: String,
        ) = parseObject("""{"turnId": "$turn", "item": {"type": "agentMessage", "id": "$id", "text": "$id"}}""")

        val messages =
            codexHistoryMessages(
                "thr-1",
                listOf(reply("turn-1", FIRST_REPLY), reply("turn-2", "other"), reply("turn-1", SECOND_REPLY)),
            )

        assertEquals(listOf(listOf(FIRST_REPLY, SECOND_REPLY), listOf("other")), messages.map { m -> m.parts.map { it.text } })
    }

    @Test
    fun `a send stops waiting for a history read that never answers`() =
        runBlocking {
            val backfill =
                CodexHistoryBackfill(
                    messageStore = newStore(),
                    isTurnInFlight = { false },
                    fetchPage = { awaitCancellation() },
                )

            withTimeout(5_000) { backfill.awaitBeforeSend("thr-hung", timeoutMillis = 50) }
        }

    @Test
    fun `an unanswered history read gives up and lets later reads through`() =
        runBlocking {
            var calls = 0
            val backfill =
                CodexHistoryBackfill(
                    messageStore = newStore(),
                    isTurnInFlight = { false },
                    fetchPage = {
                        calls++
                        awaitCancellation()
                    },
                    fetchTimeoutMillis = 50,
                )

            withTimeout(5_000) {
                assertTrue(backfill.listMessages("thr-hung").isEmpty())
                assertTrue(backfill.listMessages("thr-hung").isEmpty())
            }
            assertEquals(2, calls)
        }

    @Test
    fun `a session marked as having no history never fetches`() =
        runBlocking {
            var calls = 0
            val backfill =
                CodexHistoryBackfill(
                    messageStore = newStore(),
                    isTurnInFlight = { false },
                    fetchPage = {
                        calls++
                        parseObject("""{"data": [], "nextCursor": null}""")
                    },
                )

            backfill.markEmpty("thr-new")

            assertTrue(backfill.listMessages("thr-new").isEmpty())
            assertEquals(0, calls)
        }

    private fun prompt(id: String) =
        parseObject(
            """{"turnId":"$id","item":{"type":"userMessage","id":"u-$id","content":[{"type":"text","text":"$id"}]}}""",
        )

    private fun reply(
        id: String,
        text: String,
    ) = parseObject(
        """{"turnId":"$id","item":{"type":"agentMessage","id":"m-$id","text":"$text"}}""",
    )

    @Test
    fun restartRecoversGapAndTailEvenWhenCacheIsNonempty() =
        runBlocking {
            val cached = listOf(prompt("a"), reply("a", "A"), prompt("c"), reply("c", "C"))
            val full = cached.take(2) + prompt("b") + reply("b", "B") + cached.drop(2) + prompt("d") + reply("d", "D")
            val store = newStore()
            codexHistoryMessages("s", cached).forEach { store.upsert("s", it) }
            store.flush()
            var reads = 0
            val history =
                CodexHistoryBackfill(
                    messageStore = newStore(),
                    isTurnInFlight = { false },
                    fetchPage = {
                        reads++
                        parseObject("""{"data":[${full.asReversed().joinToString()}]}""")
                    },
                )
            val expected = listOf("a", "A", "b", "B", "c", "C", "d", "D")
            repeat(2) { assertEquals(expected, history.listMessages("s").map { it.text }) }
            assertEquals(1, reads)
            assertEquals(expected, newStore().list("s").map { it.text })
        }

    @Test
    fun localBranchAndStreamedTextSurviveShorterServerReplay() {
        val cached = codexHistoryMessages("s", listOf(prompt("a"), reply("a", "A"), prompt("branch"), reply("b", "part")))
        val history = codexHistoryMessages("s", listOf(prompt("a"), reply("a", "A"), reply("b", "pa")))
        assertEquals(listOf("a", "A", "branch", "part"), recoverCodexMessages(cached, history).map { it.text })
    }

    @Test
    fun checkpointPreservesDeltasAndFinalItemReplacesThem() {
        val parser = CodexItemParser()
        val store = newStore()
        val finalText = "hello!"
        val prefix = "prefix"
        for (chunk in listOf("hel", "lo")) {
            val body = parseObject("""{"turnId":"a","itemId":"m-a","delta":"$chunk"}""")
            val update = parser.handleNotification("s", "item/agentMessage/delta", body)
            val item = update.messages.single()
            val event = update.events.single() as OpenCodeEvent.MessagePartDelta
            assertEquals(chunk, event.delta)
            assertEquals(item.text, event.snapshot)
            assertEquals(item.text, event.textAfter(item.text))
            assertEquals(item.text, event.textAfter(""))
            assertEquals(finalText, event.textAfter(finalText))
            assertEquals(prefix + chunk, event.copy(snapshot = null).textAfter(prefix))
            store.upsert("s", item)
        }
        store.flush()
        assertEquals("hello", newStore().list("s").single().text)
        val complete = parser.handleNotification("s", ITEM_COMPLETED, reply("a", finalText)).messages.single()
        assertEquals(finalText, complete.text)
        assertEquals(1, complete.parts.size)
    }

    @Test
    fun newerStreamWinsWhenRecoveryIsStillReading() =
        runBlocking {
            val store = newStore()
            store.upsert("s", codexHistoryMessages("s", listOf(prompt("a"))).single())
            val history =
                CodexHistoryBackfill(
                    messageStore = store,
                    isTurnInFlight = { false },
                    fetchPage = {
                        store.upsert("s", codexHistoryMessages("s", listOf(reply("a", "live"))).single())
                        parseObject("""{"data":[${reply("a", "old")}]}""")
                    },
                )
            assertEquals(listOf("a", "live"), history.listMessages("s").map { it.text })
        }

    @Test
    fun interruptedReplyIsRecoveredBeforeNextCachedPromptWithoutDuplicates() {
        val before = listOf(prompt("a"), reply("a", FIRST_REPLY), prompt("b"))
        val after = listOf(prompt("c"), reply("c", THIRD_REPLY))
        val cached = codexHistoryMessages("s", before + after)
        val replay = codexHistoryMessages("s", before + reply("b", "interrupted") + after)
        val once = recoverCodexMessages(cached, replay)
        val twice = recoverCodexMessages(once, replay)
        assertEquals(listOf("a", FIRST_REPLY, "b", "interrupted", "c", THIRD_REPLY), once.map { it.text })
        assertEquals(once, twice)
    }

    @Test
    fun boundedReplayKeepsOlderTurnsAndIdenticalPrompts() {
        val cached = codexHistoryMessages("s", listOf(prompt("old"), reply("old", FIRST_REPLY), prompt("a"), reply("a", SECOND_REPLY)))
        val original = cached[2]
        val legacy = original.copy(info = original.info.copy(id = "item-1"))
        val repeated = original.copy(info = original.info.copy(id = "item-2"))
        val replay = listOf(legacy, cached.last(), repeated) + codexHistoryMessages("s", listOf(reply("b", THIRD_REPLY)))
        val restored = recoverCodexMessages(cached, replay)
        assertEquals(listOf("old", FIRST_REPLY, "a", SECOND_REPLY, "a", THIRD_REPLY), restored.map { it.text })
        assertEquals(original.info.id, restored[2].info.id)
        assertEquals(restored, recoverCodexMessages(restored, replay))
    }

    @Test
    fun staleSnapshotCannotReplaceLiveMessages() {
        val store = newStore()
        val live = codexHistoryMessages("s", listOf(prompt("a"), reply("a", "live")))
        store.upsert("s", live.first())
        val snapshot = store.list("s")
        store.upsert("s", live.last())
        assertFalse(store.restoreIfUnchanged("s", snapshot, emptyList()))
        assertEquals(live, store.list("s"))
    }

    @Test
    fun cappedReplayDoesNotDuplicateTheReplyAfterASteer() =
        runBlocking {
            val store = newStore()
            val steer =
                parseObject(
                    """{"turnId":"a","item":{"type":"userMessage","id":"steer","content":[{"type":"text","text":"change"}]}}""",
                )
            val answer = parseObject("""{"turnId":"a","item":{"type":"agentMessage","id":"after","text":"changed"}}""")
            val full = listOf(prompt("a"), reply("a", FIRST_REPLY), steer, answer)
            val cached = codexHistoryMessages("s", full)
            assertEquals(4, cached.size)
            cached.forEach { store.upsert("s", it) }
            val page = listOf(steer, answer, prompt("b"), reply("b", SECOND_REPLY)).asReversed()
            val history =
                CodexHistoryBackfill(
                    messageStore = store,
                    isTurnInFlight = { false },
                    fetchPage = { parseObject("""{"data":[${page.joinToString()}],"nextCursor":"older"}""") },
                    pageSize = 4,
                    maxPages = 1,
                )
            val result = history.listMessages("s")
            assertEquals(cached, result.take(4))
            assertEquals(listOf("a", FIRST_REPLY, "change", "changed", "b", SECOND_REPLY), result.map { it.text })
        }
}
