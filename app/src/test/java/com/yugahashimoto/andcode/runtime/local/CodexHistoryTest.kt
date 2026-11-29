package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.runBlocking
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
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }

    private fun parseObject(raw: String): JsonObject = json.parseToJsonElement(raw).jsonObject

    private fun newStore(): ClaudeMessageStore = ClaudeMessageStore(File(tempFolder.root, "codex-messages.json"), defaultCodexJson)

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
                                    "type": "userMessage",
                                    "id": "um-1",
                                    "content": [{"type": "text", "text": "Hello", "text_elements": []}]
                                  },
                                  "startedAtMs": 1000,
                                  "completedAtMs": 1005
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
                                    "type": "agentMessage",
                                    "id": "am-1",
                                    "text": "Hi there"
                                  },
                                  "startedAtMs": 2000,
                                  "completedAtMs": 2500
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
            assertEquals("asc", seenParams[0]["sortDirection"]?.jsonPrimitive?.content)
            assertNull(seenParams[0]["cursor"])
            assertEquals("cursor-page-2", seenParams[1]["cursor"]?.jsonPrimitive?.content)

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
    fun `paging stops at maxPages even if the server keeps returning cursors`() =
        runBlocking {
            val store = newStore()
            var calls = 0
            val backfill =
                CodexHistoryBackfill(
                    messageStore = store,
                    isTurnInFlight = { false },
                    fetchPage = {
                        calls++
                        parseObject(
                            """
                            {
                              "data": [
                                {
                                  "turnId": "turn-$calls",
                                  "item": {
                                    "type": "userMessage",
                                    "id": "um-$calls",
                                    "content": [{"type": "text", "text": "Msg $calls", "text_elements": []}]
                                  },
                                  "startedAtMs": ${calls * 1000L}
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
            assertEquals(listOf("Msg 1", "Msg 2", "Msg 3"), messages.map { it.text })
        }
}
