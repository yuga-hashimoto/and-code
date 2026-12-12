package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalRuntimeServiceCommandTest {
    @Test
    fun `maps public service actions to runtime commands`() {
        assertEquals(
            LocalRuntimeServiceCommand.InstallAndStart,
            localRuntimeServiceCommand(LocalRuntimeService.ACTION_INSTALL_AND_START),
        )
        assertEquals(
            LocalRuntimeServiceCommand.InstallFullDevelopmentTools,
            localRuntimeServiceCommand(LocalRuntimeService.ACTION_INSTALL_FULL_DEVELOPMENT_TOOLS),
        )
        assertEquals(
            LocalRuntimeServiceCommand.Reinstall,
            localRuntimeServiceCommand(LocalRuntimeService.ACTION_REINSTALL),
        )
        assertEquals(
            LocalRuntimeServiceCommand.Update,
            localRuntimeServiceCommand(LocalRuntimeService.ACTION_UPDATE),
        )
        assertEquals(
            LocalRuntimeServiceCommand.Rollback,
            localRuntimeServiceCommand(LocalRuntimeService.ACTION_ROLLBACK),
        )
        assertEquals(
            LocalRuntimeServiceCommand.Delete,
            localRuntimeServiceCommand(LocalRuntimeService.ACTION_DELETE),
        )
        assertEquals(
            LocalRuntimeServiceCommand.KeepAlive,
            localRuntimeServiceCommand(LocalRuntimeService.ACTION_KEEP_ALIVE),
        )
        assertEquals(
            LocalRuntimeServiceCommand.StopKeepAlive,
            localRuntimeServiceCommand(LocalRuntimeService.ACTION_STOP_KEEP_ALIVE),
        )
        assertEquals(LocalRuntimeServiceCommand.Ignore, localRuntimeServiceCommand(null))
    }

    @Test
    fun `unknown action is ignored`() {
        assertEquals(LocalRuntimeServiceCommand.Ignore, localRuntimeServiceCommand("unknown"))
    }

    @Test
    fun `an install carries the selected agents`() {
        assertEquals(
            setOf(LocalAgent.OPEN_CODE, LocalAgent.CLAUDE_CODE, LocalAgent.ANTIGRAVITY),
            localRuntimeInstallAgents(
                arrayOf(LocalAgent.OPEN_CODE.id, LocalAgent.CLAUDE_CODE.id, LocalAgent.ANTIGRAVITY.id),
            ),
        )
    }

    @Test
    fun `an install with no selection means OpenCode`() {
        assertEquals(setOf(LocalAgent.OPEN_CODE), localRuntimeInstallAgents(null))
        assertEquals(setOf(LocalAgent.OPEN_CODE), localRuntimeInstallAgents(emptyArray()))
        assertEquals(setOf(LocalAgent.OPEN_CODE), localRuntimeInstallAgents(arrayOf("not-an-agent")))
    }

    @Test
    fun `an installing or updating runtime keeps the CPU awake regardless of active work`() {
        assertTrue(localRuntimeNeedsWakeLock(LocalRuntimeStatus.Installing(progress = 0.5f, step = "unpacking"), hasActiveWork = false))
        assertTrue(
            localRuntimeNeedsWakeLock(
                LocalRuntimeStatus.Updating(
                    currentVersion = "1.0.0",
                    targetVersion = "1.1.0",
                    progress = null,
                    step = "downloading",
                ),
                hasActiveWork = false,
            ),
        )
    }

    @Test
    fun `a runtime with nothing installed lets the device sleep regardless of active work`() {
        assertFalse(localRuntimeNeedsWakeLock(LocalRuntimeStatus.NotInstalled, hasActiveWork = true))
        assertFalse(localRuntimeNeedsWakeLock(LocalRuntimeStatus.Broken(reason = "missing rootfs"), hasActiveWork = true))
        assertFalse(localRuntimeNeedsWakeLock(LocalRuntimeStatus.UnsupportedAbi(abi = "x86"), hasActiveWork = true))
    }

    @Test
    fun `a ready runtime with active work stays awake`() {
        assertTrue(localRuntimeNeedsWakeLock(LocalRuntimeStatus.Ready(version = "1.0.0"), hasActiveWork = true))
    }

    @Test
    fun `a ready runtime with nothing in flight lets the device sleep`() {
        assertFalse(localRuntimeNeedsWakeLock(LocalRuntimeStatus.Ready(version = "1.0.0"), hasActiveWork = false))
    }
}
