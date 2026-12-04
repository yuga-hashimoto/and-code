package com.yugahashimoto.andcode.ui.navigation

import androidx.lifecycle.SavedStateHandle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutesTest {
    @Test
    fun `code viewer route round trips special paths`() {
        val runtimeId = "remote/id ?#"
        val workspacePath = "/repo with spaces/日本語#fragment"
        val filePath = "src/a+b?c=d%20.kt"

        val segments = codeViewerRoute(runtimeId, workspacePath, filePath).split('/')

        assertEquals(ROUTE_CODE_VIEWER, segments[0])
        assertEquals(runtimeId, decodeRouteArg(segments[1]))
        assertEquals(workspacePath, decodeRouteArg(segments[2]))
        assertEquals(filePath, decodeRouteArg(segments[3]))
    }

    @Test
    fun `terminal route round trips a workspace path`() {
        val directory = "/workspace/my app/日本語 #1?x=y"

        val route = terminalRoute(directory)

        assertTrue(route.startsWith("$ROUTE_TERMINAL?$TERMINAL_ARG_DIRECTORY="))
        assertEquals(directory, decodeRouteArg(route.substringAfter("$TERMINAL_ARG_DIRECTORY=")))
    }

    @Test
    fun `terminal route without a directory is the bare route`() {
        assertEquals(ROUTE_TERMINAL, terminalRoute(null))
        assertEquals(ROUTE_TERMINAL, terminalRoute("  "))
        assertEquals(ROUTE_TERMINAL, terminalRoute())
    }

    @Test
    fun `terminal route carries an initial command next to the directory`() {
        val directory = "/workspace/Projects/tiny db"
        val command = "handoff resume 'tiny db' --wait && echo ok"

        val route = terminalRoute(directory, command)

        val arguments =
            route.substringAfter('?').split('&').associate { it.substringBefore('=') to decodeRouteArg(it.substringAfter('=')) }
        assertEquals(mapOf(TERMINAL_ARG_DIRECTORY to directory, TERMINAL_ARG_COMMAND to command), arguments)
    }

    @Test
    fun `terminal route with only a command still matches the pattern's query`() {
        val route = terminalRoute(null, "ls")

        assertTrue(route.startsWith("$ROUTE_TERMINAL?$TERMINAL_ARG_COMMAND="))
        assertEquals("ls", decodeRouteArg(route.substringAfter("$TERMINAL_ARG_COMMAND=")))
    }

    @Test
    fun `a terminal command is handed out once per back stack entry`() {
        val savedState = SavedStateHandle()

        assertEquals("handoff send 'demo'", consumeTerminalCommand(savedState, "handoff send 'demo'"))
        assertNull(consumeTerminalCommand(savedState, "handoff send 'demo'"))
    }

    @Test
    fun `a terminal restored after the app was killed does not run its command again`() {
        val restored = SavedStateHandle(mapOf(TERMINAL_COMMAND_CONSUMED to true))

        assertNull(consumeTerminalCommand(restored, "handoff send 'demo'"))
    }

    @Test
    fun `a terminal without a command records nothing`() {
        val savedState = SavedStateHandle()

        assertNull(consumeTerminalCommand(savedState, null))
        assertEquals("later", consumeTerminalCommand(savedState, "later"))
    }
}
