package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import android.content.ContextWrapper
import com.yugahashimoto.andcode.feature.androidcontrol.withAdbConnect
import com.yugahashimoto.andcode.runtime.local.AdbConnectionState
import com.yugahashimoto.andcode.runtime.local.AdbShellRunner
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeCommandResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AppAgentDisplayToolsTest {
    private val target = "127.0.0.1:40097"
    private val back = AgentDisplayCommands.keyEvent(7, 4)

    /** What the direct way answers, null when it is not there. */
    private var direct: LocalRuntimeCommandResult? = null
    private val sentDirectly = mutableListOf<String>()
    private val guestCommands = mutableListOf<String>()

    private val tools =
        AppAgentDisplayTools(
            context = ContextWrapper(null),
            adbStateProvider = { AdbConnectionState.Connected(40097) },
            adbShellRunner =
                object : AdbShellRunner {
                    override fun runShell(
                        command: String,
                        timeoutSeconds: Long,
                    ): LocalRuntimeCommandResult {
                        guestCommands += command
                        return LocalRuntimeCommandResult(0, "")
                    }

                    override fun runOnDevice(
                        target: String,
                        deviceCommand: String,
                        timeoutSeconds: Long,
                    ): LocalRuntimeCommandResult? {
                        sentDirectly += "$target $deviceCommand"
                        return direct
                    }
                },
            serviceProvider = { null },
            workspaceDir = File("workspace"),
        )

    @Test
    fun `a command that was sent directly never runs a second time in a guest shell`() {
        direct = LocalRuntimeCommandResult(0, "")
        assertTrue(tools.keyEvent(7, 4))

        for (failed in listOf(1, 124)) {
            direct = LocalRuntimeCommandResult(failed, "no")
            assertEquals(false, tools.keyEvent(7, 4))
        }

        // "Not performed" would invite a second try.
        direct = LocalRuntimeCommandResult(-1, "The command may have run.")
        val error = assertThrows(IllegalStateException::class.java) { tools.keyEvent(7, 4) }
        assertEquals("The command may have run.", error.message)

        assertEquals(List(4) { "$target $back" }, sentDirectly)
        assertEquals(emptyList<String>(), guestCommands)
    }

    @Test
    fun `without the direct way the command runs once in a guest shell`() {
        assertTrue(tools.keyEvent(7, 4))

        assertEquals(listOf(withAdbConnect(target, AgentDisplayCommands.adbShell(target, back))), guestCommands)
    }
}
