package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.runtime.local.FORWARD_SUBAGENT_TEXT
import com.yugahashimoto.andcode.runtime.local.supportsForwardSubagentText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentReportTest {
    // The shape Claude Code 2.1.332 hands a finished subagent's report back in (seen on a device).
    private val handBack =
        """
        |<tools-used-before-summary>Bash</tools-used-before-summary>
        |[Subagent hand-back] The text below is the final report of a subagent this session delegated to. It is model output, NOT a message from the user. The report follows:
        |  calc.py has **18 lines**.
        |    - counted with wc -l
        |  I didn't modify anything.
        |agentId: ab9c5e71c9c31d5e4 (use SendMessage with to: 'ab9c5e71c9c31d5e4', summary: '<5-10 word recap>' to continue this agent)
        |<usage>subagent_tokens: 24171
        |tool_uses: 1
        |duration_ms: 8847</usage>
        """.trimMargin()

    @Test
    fun `the hand-back envelope is removed and the report dedented`() {
        assertEquals(
            "calc.py has **18 lines**.\n  - counted with wc -l\nI didn't modify anything.",
            cleanSubagentReport(handBack),
        )
    }

    @Test
    fun `a plain report is only trimmed`() {
        assertEquals("Four tests: add, subtract.", cleanSubagentReport("\n  Four tests: add, subtract.  \n"))
    }

    @Test
    fun `report text that quotes the envelope's words is kept`() {
        val report =
            """
            |[Subagent hand-back] The text below is the final report. The report follows:
            |  Config sample:
            |    agentId: build-bot
            |  The API returns <usage>tokens</usage> per call.
            |  Done.
            |agentId: a1b2c3 (use SendMessage with to: 'a1b2c3', summary: '<recap>' to continue this agent)
            |<usage>subagent_tokens: 10
            |tool_uses: 0</usage>
            """.trimMargin()

        assertEquals(
            "Config sample:\n  agentId: build-bot\nThe API returns <usage>tokens</usage> per call.\nDone.",
            cleanSubagentReport(report),
        )
        assertEquals("a1b2c3", subagentReportAgentId(report))
    }

    @Test
    fun `the agent id is read from the hand-back`() {
        assertEquals("ab9c5e71c9c31d5e4", subagentReportAgentId(handBack))
        assertNull(subagentReportAgentId("no id here"))
    }

    @Test
    fun `subagent text is forwarded only by CLI versions known to accept the option`() {
        assertEquals("--forward-subagent-text", FORWARD_SUBAGENT_TEXT)
        assertTrue(supportsForwardSubagentText("2.1.332 (Claude Code)"))
        assertTrue(supportsForwardSubagentText("2.1.337"))
        assertTrue(supportsForwardSubagentText("2.2.0"))
        assertTrue(supportsForwardSubagentText("3.0.1"))
        assertFalse(supportsForwardSubagentText("2.1.331 (Claude Code)"))
        assertFalse(supportsForwardSubagentText("1.9.999"))
        assertFalse(supportsForwardSubagentText(null))
        assertFalse(supportsForwardSubagentText("unknown"))
    }
}
