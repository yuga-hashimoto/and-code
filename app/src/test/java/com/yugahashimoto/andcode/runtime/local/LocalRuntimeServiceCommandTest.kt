package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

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
        assertEquals(
            LocalRuntimeServiceCommand.StopRuntime,
            localRuntimeServiceCommand(LocalRuntimeService.ACTION_STOP_RUNTIME),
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
    fun `development tool groups extra decodes selected ids and defaults null to all`() {
        assertEquals(DevelopmentToolGroup.ALL, localRuntimeDevelopmentToolGroups(null))
        assertEquals(emptySet<DevelopmentToolGroup>(), localRuntimeDevelopmentToolGroups(emptyArray()))
        assertEquals(
            setOf(DevelopmentToolGroup.NODE_JS, DevelopmentToolGroup.GO),
            localRuntimeDevelopmentToolGroups(arrayOf(DevelopmentToolGroup.NODE_JS.id, DevelopmentToolGroup.GO.id, "unknown")),
        )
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

    @Test
    fun `localRuntimeShouldRenewWakeLock tracks installing updating active work and keep-alive`() {
        assertTrue(
            localRuntimeShouldRenewWakeLock(
                status = LocalRuntimeStatus.Installing(progress = 0.25f, step = "downloading"),
                hasActiveWork = false,
                keepAliveActive = false,
            ),
        )
        assertTrue(
            localRuntimeShouldRenewWakeLock(
                status =
                    LocalRuntimeStatus.Updating(
                        currentVersion = "1.0.0",
                        targetVersion = "1.1.0",
                        progress = null,
                        step = "unpacking",
                    ),
                hasActiveWork = false,
                keepAliveActive = false,
            ),
        )
        assertTrue(
            localRuntimeShouldRenewWakeLock(
                status = LocalRuntimeStatus.Ready(version = "1.0.0"),
                hasActiveWork = true,
                keepAliveActive = false,
            ),
        )
        assertTrue(
            localRuntimeShouldRenewWakeLock(
                status = LocalRuntimeStatus.Ready(version = "1.0.0"),
                hasActiveWork = false,
                keepAliveActive = true,
            ),
        )
        assertFalse(
            localRuntimeShouldRenewWakeLock(
                status = LocalRuntimeStatus.Ready(version = "1.0.0"),
                hasActiveWork = false,
                keepAliveActive = false,
            ),
        )
    }

    @Test
    fun `runWakeLockRenewalLoop renews WakeLock periodically during long installs and stops on cancel`() =
        runBlocking {
            val syncCount = AtomicInteger(0)
            val job =
                launch {
                    runWakeLockRenewalLoop(
                        status = LocalRuntimeStatus.Installing(progress = 0.4f, step = "extracting"),
                        hasActiveWork = false,
                        keepAliveActive = false,
                        renewalIntervalMillis = 15L,
                    ) {
                        syncCount.incrementAndGet()
                    }
                }
            withTimeout(2_000L) {
                while (syncCount.get() < 3) {
                    kotlinx.coroutines.delay(5L)
                }
            }
            job.cancel()
            job.join()
            assertTrue(syncCount.get() >= 3)

            // When renewal is not needed, only the initial sync runs.
            val idleSyncs = AtomicInteger(0)
            runWakeLockRenewalLoop(
                status = LocalRuntimeStatus.Ready(version = "1.0.0"),
                hasActiveWork = false,
                keepAliveActive = false,
                renewalIntervalMillis = 15L,
            ) {
                idleSyncs.incrementAndGet()
            }
            assertEquals(1, idleSyncs.get())
        }
}
