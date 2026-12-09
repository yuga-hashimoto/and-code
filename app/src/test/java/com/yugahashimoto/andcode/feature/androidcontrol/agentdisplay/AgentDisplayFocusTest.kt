package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import com.yugahashimoto.andcode.runtime.local.AdbConnectionState
import com.yugahashimoto.andcode.runtime.local.AdbShellRunner
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeCommandResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AgentDisplayFocusTest {
    @Test
    fun `focused replies are parsed`() {
        assertEquals(FocusedTask(638, 0), parseFocusedReply("ok 638 0\n"))
        assertEquals(FocusedTask(638, null), parseFocusedReply("ok 638"))
        assertEquals(FocusedTask(5, 12), parseFocusedReply("some noise\nok 5 12\n"))
    }

    @Test
    fun `anything else is not a focused reply`() {
        listOf("", "ok", "error unsupported", "error failed", "ok x 1", "ok 1 x", "ok -1 0", "ok 1 2 3", "okay 1 2").forEach {
            assertNull(it, parseFocusedReply(it))
        }
    }

    @Test
    fun `only a task on another display is restored`() {
        assertEquals(638, taskToRestore(FocusedTask(638, 0), agentDisplayId = 12))
        assertNull(taskToRestore(FocusedTask(900, 12), agentDisplayId = 12))
        assertNull(taskToRestore(FocusedTask(638, null), agentDisplayId = 12))
        assertNull(taskToRestore(null, agentDisplayId = 12))
    }

    private val commands = mutableListOf<String>()
    private var focusedAnswer = LocalRuntimeCommandResult(0, "ok 638 0\n")
    private var refocusAnswer = LocalRuntimeCommandResult(0, "ok\n")
    private var sha: String? = "a".repeat(64)

    private fun focus(throwOn: String? = null) =
        AdbAgentDisplayFocus(
            adbStateProvider = { AdbConnectionState.Connected(37123) },
            adbShellRunner =
                AdbShellRunner { command, _ ->
                    commands += command
                    if (throwOn != null && command.contains(throwOn)) error("boom")
                    if (command.contains("client focused")) focusedAnswer else refocusAnswer
                },
            helperSha256 = { sha },
        )

    private fun sent() =
        commands.map {
            when {
                it.contains("client focused") -> "focused"
                it.contains("client refocus 638") -> "refocus 638"
                else -> "other"
            }
        }

    @Test
    fun `focus is read before the action and restored after it`() {
        val result =
            focus().keepingUserFocus(12) {
                commands += "ACTION"
                true
            }
        assertEquals(true, result)
        assertEquals(listOf("focused", "other", "refocus 638"), sent())
        assertEquals("ACTION", commands[1])
    }

    @Test
    fun `nothing is restored when the agent display already had focus`() {
        focusedAnswer = LocalRuntimeCommandResult(0, "ok 900 12\n")
        focus().keepingUserFocus(12) { commands += "ACTION" }
        assertEquals(listOf("focused", "other"), sent())
    }

    @Test
    fun `a failing focused call does not stop the action`() {
        focusedAnswer = LocalRuntimeCommandResult(1, "error unsupported\n")
        assertEquals(7, focus().keepingUserFocus(12) { 7 })
        assertEquals(listOf("focused"), sent())
    }

    @Test
    fun `a throwing runner is ignored and the action still runs`() {
        assertEquals(7, focus(throwOn = "client focused").keepingUserFocus(12) { 7 })
        assertEquals(7, focus(throwOn = "client refocus").keepingUserFocus(12) { 7 })
    }

    @Test
    fun `focus is restored even when the action throws, and the error is the action's`() {
        val error = assertThrows(IllegalStateException::class.java) { focus().keepingUserFocus(12) { error("tap failed") } }
        assertEquals("tap failed", error.message)
        assertEquals(listOf("focused", "refocus 638"), sent())
    }

    @Test
    fun `without a helper hash nothing is sent`() {
        sha = null
        assertEquals(1, focus().keepingUserFocus(12) { 1 })
        assertEquals(emptyList<String>(), commands)
    }
}
