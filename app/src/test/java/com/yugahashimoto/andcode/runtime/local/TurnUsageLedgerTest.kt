package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.acp.AcpPromptUsage
import com.yugahashimoto.andcode.core.api.OpenCodeCacheTokens
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodeSessionTokens
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.data.repository.UsageRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TurnUsageLedgerTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `recorded turns outlast the transcript and go with the chat`() {
        val ledger = TurnUsageLedger(folder.root)
        ledger.record("s", mapOf("m1" to RecordedTurnUsage(1, "opencode/big", OpenCodeSessionTokens(input = 10))))
        ledger.record("s", mapOf("m2" to RecordedTurnUsage(2, null, OpenCodeSessionTokens(output = 5))))
        ledger.record("s", mapOf("m2" to RecordedTurnUsage(2, null, OpenCodeSessionTokens(output = 7))))

        assertEquals(listOf(10L, 0L), TurnUsageLedger(folder.root).read("s").values.map { it.tokens.input })
        assertEquals(7L, ledger.read("s").getValue("m2").tokens.output)
        ledger.remove("s")
        assertTrue(ledger.read("s").isEmpty())
    }

    @Test
    fun `an unreadable ledger is left alone`() {
        val ledger = TurnUsageLedger(folder.root)
        val file = folder.root.resolve("s.json")
        file.writeText("invalid")
        ledger.record("s", mapOf("m" to RecordedTurnUsage(1, null, OpenCodeSessionTokens(input = 1))))

        assertEquals("invalid", file.readText())
        assertTrue(ledger.read("s").isEmpty())
    }

    @Test
    fun `usage keeps separate buckets and takes cached input out of an input that holds it`() {
        val separate = AcpPromptUsage(100, 20, 150, thoughtTokens = 5, cachedReadTokens = 25).toSessionTokens()
        assertEquals(OpenCodeSessionTokens(100, 20, 5, OpenCodeCacheTokens(read = 25)), separate)

        val inside = AcpPromptUsage(125, 25, 150, thoughtTokens = 5, cachedReadTokens = 25).toSessionTokens()
        assertEquals(OpenCodeSessionTokens(100, 20, 5, OpenCodeCacheTokens(read = 25)), inside)

        assertEquals(OpenCodeSessionTokens(3, 4), AcpPromptUsage(3, 4).toSessionTokens())
    }

    @Test
    fun `the usage screen counts recorded turns and the transcript's other replies once`() {
        val turns =
            UsageRepository.withRecordedUsage(
                messages =
                    listOf(
                        reply("m1", OpenCodeSessionTokens(input = 1)),
                        reply("old", OpenCodeSessionTokens(input = 2)),
                    ),
                recorded =
                    mapOf(
                        "m1" to RecordedTurnUsage(5, "opencode/big", OpenCodeSessionTokens(input = 10)),
                        "compacted" to RecordedTurnUsage(3, null, OpenCodeSessionTokens(output = 4)),
                    ),
            )

        assertEquals(listOf(2L, 10L, 4L), turns.map { it.tokens })
        assertEquals("opencode/big", turns[1].model)
    }

    private fun reply(
        id: String,
        tokens: OpenCodeSessionTokens,
    ) = OpenCodeMessage(
        OpenCodeMessageInfo(id = id, sessionId = "s", role = "assistant", time = OpenCodeTime(created = 9), tokens = tokens),
    )
}
