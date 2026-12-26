package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import com.yugahashimoto.andcode.feature.androidcontrol.withAdbConnect
import com.yugahashimoto.andcode.runtime.local.AdbConnectionState
import com.yugahashimoto.andcode.runtime.local.AdbShellRunner
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeCommandResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class AgentDisplaySessionTest {
    private val target = "127.0.0.1:37123"
    private val hash = "ab".repeat(32)

    /** Answers by the exact command, and records which commands ran, without the reconnect prefix. */
    private class FakeShell(
        private val target: String,
    ) : AdbShellRunner {
        val calls = mutableListOf<String>()
        val answers = mutableMapOf<String, () -> LocalRuntimeCommandResult>()
        var rawCommands = emptyList<String>()

        /** What the helper's socket answers when it is asked directly, and what it was asked. */
        var direct: String? = null
        val asked = mutableListOf<String>()

        override fun askOnDevice(
            target: String,
            socketName: String,
            line: String,
            timeoutSeconds: Long,
        ): String? = direct.also { asked += "$target $socketName $line" }

        /** What a command with no scripted answer returns, e.g. 127 while the guest runtime is not ready. */
        var unscripted = LocalRuntimeCommandResult(1, "")

        fun answer(
            command: String,
            result: () -> LocalRuntimeCommandResult,
        ) {
            answers[command] = result
            rawCommands = answers.keys.toList()
        }

        fun answer(
            command: String,
            exitCode: Int,
            output: String = "",
        ) = answer(command) { LocalRuntimeCommandResult(exitCode, output) }

        override fun runShell(
            command: String,
            timeoutSeconds: Long,
        ): LocalRuntimeCommandResult {
            val raw = rawCommands.firstOrNull { command == withAdbConnect(target, it) }
            calls += raw ?: "UNEXPECTED: $command"
            return raw?.let { answers.getValue(it)() } ?: unscripted
        }

        fun count(command: String) = calls.count { it == command }
    }

    private inner class Fixture(
        scope: TestScope,
        sdkInt: Int = 31,
        wanted: Boolean = true,
        adb: AdbConnectionState = AdbConnectionState.Connected(37123),
        stage: () -> StagedHelper = { StagedHelper(AgentDisplayCommands.GUEST_STAGED_APK, hash) },
    ) {
        val wantedFlow = MutableStateFlow(wanted)
        val adbFlow = MutableStateFlow(adb)
        val shell = FakeShell(target)
        val session =
            AgentDisplaySession(
                wanted = wantedFlow,
                adbState = adbFlow,
                shellRunner = shell,
                helperApk = HelperApkSource { stage() },
                displaySize = { AgentDisplaySize(1080, 2400, 210) },
                clock = { scope.currentTime },
                sdkInt = sdkInt,
                ioDispatcher = StandardTestDispatcher(scope.testScheduler),
            )

        /** The helper is not running, has no copy of the APK, and answers `state.json` with display 7. */
        fun freshDevice(displayId: Int = 7) {
            shell.answer(AgentDisplayCommands.ping(target, hash), 1)
            shell.answer(AgentDisplayCommands.sha256(target), 1)
            shell.answer(AgentDisplayCommands.push(target), 0, "1 file pushed")
            shell.answer(AgentDisplayCommands.start(target, 1080, 2400, 210, hash), 0)
            shell.answer(AgentDisplayCommands.readState(target), 0, "{\"displayId\":$displayId,\"pid\":99,\"version\":1}")
            shell.answer(AgentDisplayCommands.stop(target, hash), 0, "ok")
        }

        fun startIn(scope: TestScope) {
            session.start(scope.backgroundScope)
            scope.runCurrent()
        }
    }

    @Test
    fun `setting on with adb connected pushes, starts, polls and becomes ready`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.startIn(this)

            assertEquals(AgentDisplayState.Ready(7), f.session.state.value)
            assertEquals(
                listOf(
                    AgentDisplayCommands.ping(target, hash),
                    AgentDisplayCommands.sha256(target),
                    AgentDisplayCommands.push(target),
                    AgentDisplayCommands.start(target, 1080, 2400, 210, hash),
                    AgentDisplayCommands.readState(target),
                ),
                f.shell.calls,
            )
        }

    @Test
    fun `the push is skipped when the device already holds the same helper`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.shell.answer(AgentDisplayCommands.sha256(target), 0, "$hash  ${AgentDisplayCommands.DEVICE_APK}")
            f.startIn(this)

            assertEquals(AgentDisplayState.Ready(7), f.session.state.value)
            assertEquals(0, f.shell.count(AgentDisplayCommands.push(target)))
            assertEquals(1, f.shell.count(AgentDisplayCommands.start(target, 1080, 2400, 210, hash)))
        }

    @Test
    fun `a different hash on the device is pushed over`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.shell.answer(AgentDisplayCommands.sha256(target), 0, "ffff  ${AgentDisplayCommands.DEVICE_APK}")
            f.startIn(this)

            assertEquals(1, f.shell.count(AgentDisplayCommands.push(target)))
        }

    @Test
    fun `a helper left by an earlier process is adopted instead of replaced`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice(displayId = 12)
            f.shell.answer(AgentDisplayCommands.ping(target, hash), 0, "ok")
            f.startIn(this)

            assertEquals(AgentDisplayState.Ready(12), f.session.state.value)
            assertEquals(0, f.shell.count(AgentDisplayCommands.push(target)))
            assertEquals(0, f.shell.count(AgentDisplayCommands.start(target, 1080, 2400, 210, hash)))
        }

    @Test
    fun `waits for the state file while the helper comes up`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            var polls = 0
            f.shell.answer(AgentDisplayCommands.readState(target)) {
                polls++
                if (polls < 3) LocalRuntimeCommandResult(1, "") else LocalRuntimeCommandResult(0, "{\"displayId\":4}")
            }
            f.startIn(this)
            assertEquals(AgentDisplayState.Starting, f.session.state.value)

            advanceTimeBy(AgentDisplaySession.POLL_INTERVAL_MILLIS * 2 + 1)
            runCurrent()
            assertEquals(AgentDisplayState.Ready(4), f.session.state.value)
        }

    @Test
    fun `turning the setting off sends stop and goes off`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.startIn(this)
            assertEquals(AgentDisplayState.Ready(7), f.session.state.value)

            f.wantedFlow.value = false
            runCurrent()

            assertEquals(AgentDisplayState.Off, f.session.state.value)
            assertEquals(1, f.shell.count(AgentDisplayCommands.stop(target, hash)))
            // No pings after the stop.
            val pingsAtStop = f.shell.count(AgentDisplayCommands.ping(target, hash))
            advanceTimeBy(60_000)
            assertEquals(pingsAtStop, f.shell.count(AgentDisplayCommands.ping(target, hash)))
        }

    @Test
    fun `pings every ten seconds while ready`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.startIn(this)
            f.shell.answer(AgentDisplayCommands.ping(target, hash), 0, "ok")
            val before = f.shell.count(AgentDisplayCommands.ping(target, hash))

            advanceTimeBy(AgentDisplaySession.PING_INTERVAL_MILLIS * 3 + 1)

            assertEquals(before + 3, f.shell.count(AgentDisplayCommands.ping(target, hash)))
            assertEquals(AgentDisplayState.Ready(7), f.session.state.value)
        }

    @Test
    fun `adb disconnecting loses the display, and adb returning starts it again`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.startIn(this)

            f.adbFlow.value = AdbConnectionState.Disconnected
            runCurrent()
            assertEquals(AgentDisplayState.Lost("Wireless Debugging disconnected"), f.session.state.value)
            // Nothing can be sent over a dead link; the helper's watchdog does the cleanup.
            assertEquals(0, f.shell.count(AgentDisplayCommands.stop(target, hash)))

            f.adbFlow.value = AdbConnectionState.Connected(37123)
            runCurrent()
            assertEquals(AgentDisplayState.Ready(7), f.session.state.value)
        }

    @Test
    fun `turning the setting off while lost goes off without a stop`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.startIn(this)
            f.adbFlow.value = AdbConnectionState.Disconnected
            runCurrent()

            f.wantedFlow.value = false
            runCurrent()

            assertEquals(AgentDisplayState.Off, f.session.state.value)
            assertEquals(0, f.shell.count(AgentDisplayCommands.stop(target, hash)))
        }

    @Test
    fun `a start that never produces a state file is lost with the helper's last log line`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.shell.answer(AgentDisplayCommands.readState(target), 1)
            f.shell.answer(AgentDisplayCommands.readLogTail(target), 0, "starting\ncannot create the virtual display: SecurityException\n")
            f.startIn(this)

            advanceTimeBy(AgentDisplaySession.START_TIMEOUT_MILLIS + AgentDisplaySession.POLL_INTERVAL_MILLIS)
            runCurrent()

            assertEquals(
                AgentDisplayState.Lost("The agent display did not start: cannot create the virtual display: SecurityException"),
                f.session.state.value,
            )
        }

    @Test
    fun `a start timeout without a log still gives a reason`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.shell.answer(AgentDisplayCommands.readState(target), 1)
            f.startIn(this)

            advanceTimeBy(AgentDisplaySession.START_TIMEOUT_MILLIS + AgentDisplaySession.POLL_INTERVAL_MILLIS)
            runCurrent()

            assertEquals(AgentDisplayState.Lost("The agent display did not start in time."), f.session.state.value)
        }

    @Test
    fun `two failed pings in a row lose the display`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.startIn(this)
            f.shell.answer(AgentDisplayCommands.ping(target, hash), 1)

            advanceTimeBy(AgentDisplaySession.PING_INTERVAL_MILLIS + 1)
            assertEquals(AgentDisplayState.Ready(7), f.session.state.value)

            advanceTimeBy(AgentDisplaySession.PING_INTERVAL_MILLIS)
            assertEquals(AgentDisplayState.Lost(AgentDisplaySession.REASON_PING_FAILED), f.session.state.value)
        }

    @Test
    fun `one failed ping between good ones does not lose the display`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.startIn(this)
            val results = ArrayDeque(listOf(1, 0, 1, 0))
            f.shell.answer(AgentDisplayCommands.ping(target, hash)) {
                val code = results.removeFirst()
                LocalRuntimeCommandResult(code, if (code == 0) "ok" else "")
            }

            advanceTimeBy(AgentDisplaySession.PING_INTERVAL_MILLIS * 4 + 1)

            assertEquals(AgentDisplayState.Ready(7), f.session.state.value)
        }

    @Test
    fun `a ping that answers anything but ok counts as failed`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.startIn(this)
            f.shell.answer(AgentDisplayCommands.ping(target, hash), 0, "error unknown command")

            advanceTimeBy(AgentDisplaySession.PING_INTERVAL_MILLIS * 2 + 1)

            assertTrue(f.session.state.value is AgentDisplayState.Lost)
        }

    @Test
    fun `a failed push is lost with the adb message and the helper is not started`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.shell.answer(AgentDisplayCommands.push(target), 1, "adb: error: no space left on device")
            f.startIn(this)

            assertEquals(
                AgentDisplayState.Lost("Could not copy the agent display helper to the device: adb: error: no space left on device"),
                f.session.state.value,
            )
            assertEquals(0, f.shell.count(AgentDisplayCommands.start(target, 1080, 2400, 210, hash)))
        }

    @Test
    fun `a helper that cannot be staged is lost`() =
        runTest {
            val f = Fixture(this, stage = { throw IOException("disk full") })
            f.freshDevice()
            f.startIn(this)

            assertEquals(AgentDisplayState.Lost("Could not prepare the agent display helper: disk full"), f.session.state.value)
        }

    @Test
    fun `below Android 11 it never starts`() =
        runTest {
            val f = Fixture(this, sdkInt = 29)
            f.freshDevice()
            f.startIn(this)

            assertEquals(AgentDisplayState.Off, f.session.state.value)
            assertEquals(emptyList<String>(), f.shell.calls)
        }

    @Test
    fun `with the setting off, which includes Android control off, it never starts`() =
        runTest {
            val f = Fixture(this, wanted = false)
            f.freshDevice()
            f.startIn(this)
            advanceTimeBy(60_000)

            assertEquals(AgentDisplayState.Off, f.session.state.value)
            assertEquals(emptyList<String>(), f.shell.calls)
        }

    @Test
    fun `wanted but adb not connected stays off until it connects`() =
        runTest {
            val f = Fixture(this, adb = AdbConnectionState.Disconnected)
            f.freshDevice()
            f.startIn(this)

            assertEquals(AgentDisplayState.Off, f.session.state.value)
            assertEquals(emptyList<String>(), f.shell.calls)

            f.adbFlow.value = AdbConnectionState.Connected(37123)
            runCurrent()
            assertEquals(AgentDisplayState.Ready(7), f.session.state.value)
        }

    @Test
    fun `every command runs behind the adb reconnect prefix`() =
        runTest {
            val commands = mutableListOf<String>()
            val f = Fixture(this)
            val serial = "192.168.0.2:37123"
            f.adbFlow.value = AdbConnectionState.Connected(37123, observedSerial = serial)
            val session =
                AgentDisplaySession(
                    wanted = f.wantedFlow,
                    adbState = f.adbFlow,
                    shellRunner = { command, _ -> LocalRuntimeCommandResult(1, "").also { commands += command } },
                    helperApk = HelperApkSource { StagedHelper(AgentDisplayCommands.GUEST_STAGED_APK, hash) },
                    displaySize = { AgentDisplaySize(1080, 2400, 210) },
                    clock = { currentTime },
                    sdkInt = 31,
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                )
            session.start(backgroundScope)
            runCurrent()

            assertTrue(commands.isNotEmpty())
            assertTrue(commands.all { it.startsWith("adb connect '$serial' >/dev/null 2>&1; ") })
            assertEquals(withAdbConnect(serial, AgentDisplayCommands.ping(serial, hash)), commands.first())
        }

    @Test
    fun `pings skip the guest shell while the device can be reached directly`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.startIn(this)
            f.shell.calls.clear()
            f.shell.asked.clear()
            f.shell.direct = "ok"

            advanceTimeBy(AgentDisplaySession.PING_INTERVAL_MILLIS * 2 + 1)

            assertEquals(List(2) { "$target andcode-agent-display ping" }, f.shell.asked)
            assertEquals(emptyList<String>(), f.shell.calls)
            assertEquals(AgentDisplayState.Ready(7), f.session.state.value)
        }

    @Test
    fun `a helper that only answers directly is not adopted, because it may be of another version`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.shell.direct = "ok"
            f.startIn(this)

            assertEquals(AgentDisplayState.Ready(7), f.session.state.value)
            assertEquals(1, f.shell.count(AgentDisplayCommands.push(target)))
            assertEquals(emptyList<String>(), f.shell.asked)
        }

    @Test
    fun `a ping without a direct answer goes through the guest shell`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.startIn(this)
            f.shell.calls.clear()
            f.shell.answer(AgentDisplayCommands.ping(target, hash), 0, "ok")

            for (answer in listOf(null, "error unknown command")) {
                f.shell.direct = answer
                advanceTimeBy(AgentDisplaySession.PING_INTERVAL_MILLIS + 1)
            }

            assertEquals(List(2) { AgentDisplayCommands.ping(target, hash) }, f.shell.calls)
            assertEquals(AgentDisplayState.Ready(7), f.session.state.value)
        }

    @Test
    fun `retry delays grow from five seconds to a minute and stay there`() {
        assertEquals(listOf(5_000L, 15_000L, 30_000L, 60_000L, 60_000L, 60_000L), (0..5).map(::retryDelayMillis))
    }

    @Test
    fun `a first start while the runtime is not ready is retried until it works`() =
        runTest {
            val f = Fixture(this)
            f.shell.unscripted = LocalRuntimeCommandResult(127, "Linux runtime is not installed")
            f.startIn(this)

            assertTrue(f.session.state.value is AgentDisplayState.Lost)

            // The inputs never change; the runtime simply becomes ready.
            f.freshDevice()
            advanceTimeBy(5_000)
            runCurrent()

            assertEquals(AgentDisplayState.Ready(7), f.session.state.value)
        }

    @Test
    fun `retries back off while the start keeps failing`() =
        runTest {
            val f = Fixture(this)
            f.shell.unscripted = LocalRuntimeCommandResult(127, "not installed")
            f.shell.answer(AgentDisplayCommands.sha256(target), 127, "not installed")
            f.startIn(this)
            assertEquals(1, f.shell.count(AgentDisplayCommands.sha256(target)))

            advanceTimeBy(4_999)
            assertEquals(1, f.shell.count(AgentDisplayCommands.sha256(target)))
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, f.shell.count(AgentDisplayCommands.sha256(target)))
            // Next pause is 15 s.
            advanceTimeBy(14_999)
            assertEquals(2, f.shell.count(AgentDisplayCommands.sha256(target)))
            advanceTimeBy(1)
            runCurrent()
            assertEquals(3, f.shell.count(AgentDisplayCommands.sha256(target)))
        }

    @Test
    fun `a ping failure that loses the display is followed by a retry that recovers`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.startIn(this)
            f.shell.answer(AgentDisplayCommands.ping(target, hash), 1)

            advanceTimeBy(AgentDisplaySession.PING_INTERVAL_MILLIS * 2 + 1)
            assertEquals(AgentDisplayState.Lost(AgentDisplaySession.REASON_PING_FAILED), f.session.state.value)

            f.shell.answer(AgentDisplayCommands.ping(target, hash), 0, "ok")
            advanceTimeBy(5_000)
            runCurrent()

            assertEquals(AgentDisplayState.Ready(7), f.session.state.value)
        }

    @Test
    fun `turning the setting off ends the retries`() =
        runTest {
            val f = Fixture(this)
            f.shell.unscripted = LocalRuntimeCommandResult(127, "not installed")
            f.startIn(this)

            f.wantedFlow.value = false
            runCurrent()
            val callsAfterOff = f.shell.calls.size
            advanceTimeBy(300_000)

            assertEquals(AgentDisplayState.Off, f.session.state.value)
            assertEquals(callsAfterOff, f.shell.calls.size)
        }

    @Test
    fun `a helper that fails the hash check is lost with that reason`() =
        runTest {
            val f = Fixture(this)
            f.freshDevice()
            f.shell.answer(AgentDisplayCommands.start(target, 1080, 2400, 210, hash), 3, AgentDisplayCommands.HASH_MISMATCH_MESSAGE)
            f.startIn(this)

            assertEquals(
                AgentDisplayState.Lost("Could not start the agent display helper: ${AgentDisplayCommands.HASH_MISMATCH_MESSAGE}"),
                f.session.state.value,
            )
        }

    @Test
    fun `parseDisplayId reads a complete state file and nothing else`() {
        assertEquals(7, parseDisplayId("{\"displayId\":7,\"pid\":1,\"version\":1}\n"))
        assertEquals(0, parseDisplayId("{\"displayId\":0}"))
        assertEquals(null, parseDisplayId(""))
        assertEquals(null, parseDisplayId("{\"displayId\":"))
        assertEquals(null, parseDisplayId("{\"pid\":1}"))
        assertEquals(null, parseDisplayId("{\"displayId\":-1}"))
        assertEquals(null, parseDisplayId("cat: /data/local/tmp/andcode-agent-display/state.json: No such file or directory"))
    }
}
