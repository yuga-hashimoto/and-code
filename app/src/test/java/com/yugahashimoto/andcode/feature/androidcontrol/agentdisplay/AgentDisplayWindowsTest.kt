package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentDisplayWindowsTest {
    private val main1 = AgentWindow(id = 1, displayId = 0, layer = 5)
    private val main2 = AgentWindow(id = 2, displayId = 0, layer = 9)
    private val agentLow = AgentWindow(id = 10, displayId = 7, layer = 1)
    private val agentHigh = AgentWindow(id = 11, displayId = 7, layer = 3)

    @Test
    fun `with the main screen and the agent display present only the agent display's windows come back, topmost first`() {
        val result = AgentDisplayWindows.select(mapOf(0 to listOf(main1, main2), 7 to listOf(agentLow, agentHigh)), 7)
        assertEquals(listOf(agentHigh, agentLow), result)
    }

    @Test
    fun `a missing agent display gives no windows, not the main screen's`() {
        assertTrue(AgentDisplayWindows.select(mapOf(0 to listOf(main1, main2)), 7).isEmpty())
    }

    @Test
    fun `an empty agent display gives no windows, not the main screen's`() {
        assertTrue(AgentDisplayWindows.select(mapOf(0 to listOf(main1, main2), 7 to emptyList()), 7).isEmpty())
    }

    @Test
    fun `no displays at all gives no windows`() {
        assertTrue(AgentDisplayWindows.select(emptyMap(), 7).isEmpty())
    }

    @Test
    fun `a window filed under the agent display but belonging to another is dropped`() {
        assertEquals(listOf(agentLow), AgentDisplayWindows.select(mapOf(7 to listOf(main1, agentLow)), 7))
    }

    @Test
    fun `blocked packages are dropped from the roots, whatever the operation`() {
        val roots = listOf("com.example.app", "com.x8bit.bitwarden", null, "com.lastpass.lpandroid")
        assertEquals(listOf("com.example.app", null), AgentDisplayPolicy.dropBlocked(roots) { it })
        assertTrue(AgentDisplayPolicy.dropBlocked(listOf("com.agilebits.onepassword")) { it }.isEmpty())
    }

    @Test
    fun `a gesture is refused when the topmost window is a blocked app`() {
        assertEquals(false, AgentDisplayPolicy.gestureAllowed("com.x8bit.bitwarden"))
        assertEquals(true, AgentDisplayPolicy.gestureAllowed("com.example.app"))
        assertEquals(true, AgentDisplayPolicy.gestureAllowed(null))
    }
}
