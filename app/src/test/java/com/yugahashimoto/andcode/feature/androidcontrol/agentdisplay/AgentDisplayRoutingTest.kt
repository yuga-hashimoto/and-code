package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentDisplayRoutingTest {
    private val api31 = 31

    @Test
    fun `setting off always means the main screen, whatever the session says`() {
        listOf(
            AgentDisplayState.Off,
            AgentDisplayState.Starting,
            AgentDisplayState.Ready(5),
            AgentDisplayState.Lost("gone"),
        ).forEach { state ->
            assertEquals(state.toString(), AgentDisplayRoute.MainScreen, routeUiTools(false, state, api31))
        }
    }

    @Test
    fun `an api level below 30 means the main screen`() {
        assertEquals(AgentDisplayRoute.MainScreen, routeUiTools(true, AgentDisplayState.Off, 29))
        assertEquals(AgentDisplayRoute.MainScreen, routeUiTools(true, AgentDisplayState.Ready(5), 29))
    }

    @Test
    fun `setting on and the display ready targets that display`() {
        assertEquals(AgentDisplayRoute.AgentDisplay(5), routeUiTools(true, AgentDisplayState.Ready(5), 30))
        assertEquals(AgentDisplayRoute.AgentDisplay(5), routeUiTools(true, AgentDisplayState.Ready(5), 35))
    }

    @Test
    fun `setting on and a ready display that is the main screen is unavailable`() {
        assertTrue(routeUiTools(true, AgentDisplayState.Ready(0), api31) is AgentDisplayRoute.Unavailable)
    }

    @Test
    fun `setting on and the display lost is unavailable and says why`() {
        assertEquals(
            AgentDisplayRoute.Unavailable(
                "The agent display is not running (Wireless Debugging disconnected). Turn it on again in Settings, or turn off " +
                    "\"Run agent apps in the background\" to use the main screen.",
            ),
            routeUiTools(true, AgentDisplayState.Lost("Wireless Debugging disconnected"), api31),
        )
    }

    @Test
    fun `setting on and the display starting is unavailable`() {
        assertEquals(
            AgentDisplayRoute.Unavailable("The agent display is still starting. Try again in a few seconds."),
            routeUiTools(true, AgentDisplayState.Starting, api31),
        )
    }

    @Test
    fun `setting on and the session off is unavailable`() {
        val route = routeUiTools(true, AgentDisplayState.Off, api31)
        assertTrue(route is AgentDisplayRoute.Unavailable)
        assertTrue((route as AgentDisplayRoute.Unavailable).message.startsWith("The agent display is not running ("))
    }

    @Test
    fun `back maps to its key code`() {
        assertEquals(4, AgentDisplayGlobalActions.keyCode("back"))
        assertEquals(4, AgentDisplayGlobalActions.keyCode("BACK"))
    }

    @Test
    fun `home is refused because the agent display has no home screen`() {
        val error = assertThrows(IllegalArgumentException::class.java) { AgentDisplayGlobalActions.keyCode("home") }
        assertEquals("There is no home screen on the agent display. Use back, or launch another app.", error.message)
    }

    @Test
    fun `a launch is refused only for the app in front on the main screen`() {
        assertEquals(
            "com.android.settings is open on your screen. Close it there first, or turn off \"Run agent apps in the background\".",
            launchRefusal("com.android.settings", "com.android.settings"),
        )
        assertEquals(null, launchRefusal("com.android.settings", "com.example.other"))
        assertEquals(null, launchRefusal("com.android.settings", null))
        assertEquals(null, launchRefusal(null, null))
    }

    @Test
    fun `recents, notifications and quick settings are refused with an explanation`() {
        listOf("recents", "notifications", "quick_settings").forEach { action ->
            val error = assertThrows(IllegalArgumentException::class.java) { AgentDisplayGlobalActions.keyCode(action) }
            assertTrue(error.message, error.message!!.startsWith("$action is not available on the agent display"))
            assertTrue(error.message, error.message!!.contains("only exists on the user's screen"))
        }
    }

    @Test
    fun `an unknown global action is refused`() {
        assertThrows(IllegalArgumentException::class.java) { AgentDisplayGlobalActions.keyCode("power") }
    }

    @Test
    fun `only the two permission controller packages count as a permission dialog`() {
        assertTrue(isPermissionDialogPackage("com.android.permissioncontroller"))
        assertTrue(isPermissionDialogPackage("com.google.android.permissioncontroller"))
        assertEquals(false, isPermissionDialogPackage("com.android.settings"))
        assertEquals(false, isPermissionDialogPackage(null))
    }
}
