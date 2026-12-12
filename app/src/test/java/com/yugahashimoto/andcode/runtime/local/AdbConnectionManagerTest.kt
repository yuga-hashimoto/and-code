package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.runtime.RuntimeWorkTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbConnectionManagerTest {
    @Test
    fun `REQUIRED_TOOLS includes adb diagnostic check`() {
        val adbTool = LocalRuntimeDiagnosticsCollector.REQUIRED_TOOLS.firstOrNull { it.id == "adb" }
        assertTrue("REQUIRED_TOOLS must contain an adb entry", adbTool != null)
        assertEquals("ADB", adbTool!!.label)
        assertTrue(adbTool.command.contains("adb"))
    }

    @Test
    fun `adb state sealed interface covers all connection lifecycle stages`() {
        val disconnected: AdbConnectionState = AdbConnectionState.Disconnected
        val discovered: AdbConnectionState = AdbConnectionState.Discovered(port = 5555, serviceName = "ADB")
        val pairing: AdbConnectionState = AdbConnectionState.Pairing(pairingPort = 37123)
        val connected: AdbConnectionState = AdbConnectionState.Connected(port = 5555)
        val error: AdbConnectionState = AdbConnectionState.Error(message = "failed")

        assertTrue(disconnected is AdbConnectionState.Disconnected)
        assertEquals(5555, (discovered as AdbConnectionState.Discovered).port)
        assertEquals(37123, (pairing as AdbConnectionState.Pairing).pairingPort)
        assertEquals(5555, (connected as AdbConnectionState.Connected).port)
        assertEquals("failed", (error as AdbConnectionState.Error).message)
    }

    @Test
    fun `pair goes to the LAN address instead of loopback`() =
        runTest {
            val runner = FakeShellRunner()
            val manager =
                AdbConnectionManager(
                    runner,
                    InMemoryAdbConnectionStore(),
                    nsdManagerProvider = { null },
                    localAddressProvider = { PAIRING_HOST },
                    runtimeWork = RuntimeWorkTracker(),
                )

            val result = manager.pair(PAIRING_PORT, PAIRING_CODE)

            assertTrue(result.isSuccess)
            assertTrue(runner.commands.any { it.contains(LAN_PAIR_COMMAND) })
            assertFalse(runner.commands.any { it.contains(LOOPBACK_PAIR_COMMAND) })
        }

    /**
     * Android 11 devices that do answer on loopback still need the old command, and a device with no
     * usable IPv4 address (airplane mode, IPv6-only network) must not make pairing unreachable.
     */
    @Test
    fun `pair falls back to loopback when no LAN address is known`() =
        runTest {
            val runner = FakeShellRunner()
            val manager =
                AdbConnectionManager(
                    runner,
                    InMemoryAdbConnectionStore(),
                    nsdManagerProvider = { null },
                    localAddressProvider = { null },
                    runtimeWork = RuntimeWorkTracker(),
                )

            manager.pair(PAIRING_PORT, PAIRING_CODE)

            assertTrue(runner.commands.any { it.contains(LOOPBACK_PAIR_COMMAND) })
        }

    @Test
    fun `pair falls back to loopback when the address provider is blank`() =
        runTest {
            val runner = FakeShellRunner()
            val manager =
                AdbConnectionManager(
                    runner,
                    InMemoryAdbConnectionStore(),
                    nsdManagerProvider = { null },
                    localAddressProvider = { "" },
                    runtimeWork = RuntimeWorkTracker(),
                )

            manager.pair(PAIRING_PORT, PAIRING_CODE)

            assertTrue(runner.commands.any { it.contains(LOOPBACK_PAIR_COMMAND) })
        }

    @Test
    fun `pair falls back to loopback when the address provider throws`() =
        runTest {
            val runner = FakeShellRunner()
            val manager =
                AdbConnectionManager(
                    runner,
                    InMemoryAdbConnectionStore(),
                    nsdManagerProvider = { null },
                    localAddressProvider = { error("no network") },
                    runtimeWork = RuntimeWorkTracker(),
                )

            val result = manager.pair(PAIRING_PORT, PAIRING_CODE)

            assertTrue(result.isSuccess)
            assertTrue(runner.commands.any { it.contains(LOOPBACK_PAIR_COMMAND) })
        }

    @Test
    fun `connect persists port and sets connected state`() =
        runTest {
            val store = InMemoryAdbConnectionStore()
            val runner = FakeShellRunner()
            val manager =
                AdbConnectionManager(
                    runner,
                    store,
                    nsdManagerProvider = { null },
                    localAddressProvider = { null },
                    runtimeWork = RuntimeWorkTracker(),
                )

            val result = manager.connect(5555)

            assertTrue(result.isSuccess)
            assertEquals(5555, store.loadConnectedPort())
            assertEquals(AdbConnectionState.Connected(5555), manager.state.value)
            assertTrue(runner.commands.any { it.contains("adb connect localhost:5555") })
        }

    @Test
    fun `connect failure sets error and does not persist`() =
        runTest {
            val store = InMemoryAdbConnectionStore()
            val runner = FakeShellRunner().apply { connectOk = false }
            val manager =
                AdbConnectionManager(
                    runner,
                    store,
                    nsdManagerProvider = { null },
                    localAddressProvider = { null },
                    runtimeWork = RuntimeWorkTracker(),
                )

            val result = manager.connect(5555)

            assertTrue(result.isFailure)
            assertNull(store.loadConnectedPort())
            assertTrue(manager.state.value is AdbConnectionState.Error)
        }

    @Test
    fun `disconnect clears persisted port`() =
        runTest {
            val store = InMemoryAdbConnectionStore().apply { saveConnectedPort(5555) }
            val runner = FakeShellRunner()
            val manager =
                AdbConnectionManager(
                    runner,
                    store,
                    nsdManagerProvider = { null },
                    localAddressProvider = { null },
                    runtimeWork = RuntimeWorkTracker(),
                )

            manager.disconnect()

            assertNull(store.loadConnectedPort())
            assertEquals(AdbConnectionState.Disconnected, manager.state.value)
        }

    @Test
    fun `restoreAndReconnect reconnects to persisted port`() =
        runTest {
            val store = InMemoryAdbConnectionStore().apply { saveConnectedPort(5555) }
            val runner = FakeShellRunner()
            val manager =
                AdbConnectionManager(
                    runner,
                    store,
                    nsdManagerProvider = { null },
                    localAddressProvider = { null },
                    runtimeWork = RuntimeWorkTracker(),
                )

            val restored = manager.restoreAndReconnect()

            assertTrue(restored)
            assertEquals(AdbConnectionState.Connected(5555), manager.state.value)
        }

    @Test
    fun `restoreAndReconnect returns false when no port saved`() =
        runTest {
            val store = InMemoryAdbConnectionStore()
            val runner = FakeShellRunner()
            val manager =
                AdbConnectionManager(
                    runner,
                    store,
                    nsdManagerProvider = { null },
                    localAddressProvider = { null },
                    runtimeWork = RuntimeWorkTracker(),
                )

            val restored = manager.restoreAndReconnect()

            assertFalse(restored)
            assertEquals(AdbConnectionState.Disconnected, manager.state.value)
        }

    @Test
    fun `observe an existing local transport without saving or reconnecting it`() =
        runTest {
            val store = InMemoryAdbConnectionStore()
            var devices = "List of devices attached\n192.168.0.3:5555\tdevice\n$PAIRING_HOST:39681\tdevice\n"
            val manager =
                AdbConnectionManager(
                    AdbShellRunner { command, _ ->
                        assertEquals("adb devices", command)
                        LocalRuntimeCommandResult(0, devices)
                    },
                    store,
                    nsdManagerProvider = { null },
                    localAddressProvider = { null },
                    runtimeWork = RuntimeWorkTracker(),
                    interfaceAddresses = { setOf(PAIRING_HOST) },
                )

            manager.publishDiscovered(12345, "another service")
            assertTrue(manager.checkConnection())
            assertEquals(AdbConnectionState.Connected(39681, observedSerial = "$PAIRING_HOST:39681"), manager.state.value)
            assertNull(store.loadConnectedPort())

            devices = "$PAIRING_HOST:39681\toffline\nlocalhost:0\tdevice\n192.168.0.3:5555\tdevice\n127.0.0.1:1234\tunauthorized"
            assertFalse(manager.checkConnection())
            assertEquals(AdbConnectionState.Disconnected, manager.state.value)
        }

    @Test
    fun `disconnect targets only the observed device and reports a remaining local transport`() =
        runTest {
            val commands = mutableListOf<String>()
            val manager =
                AdbConnectionManager(
                    AdbShellRunner { command, _ ->
                        commands.add(command)
                        val remaining = "127.0.0.1:4567\tdevice"
                        val output = if (commands.size == 1) "localhost:4567\tdevice\n$remaining" else remaining
                        LocalRuntimeCommandResult(0, output)
                    },
                    nsdManagerProvider = { null },
                    localAddressProvider = { null },
                    runtimeWork = RuntimeWorkTracker(),
                )

            manager.refreshExistingConnection()
            manager.disconnect()
            assertEquals(listOf("adb devices", "adb disconnect 'localhost:4567'", "adb devices"), commands)
            assertEquals(AdbConnectionState.Connected(4567, observedSerial = "127.0.0.1:4567"), manager.state.value)
        }

    @Test
    fun `checkConnection sets connected state from persisted port`() =
        runTest {
            val store = InMemoryAdbConnectionStore().apply { saveConnectedPort(5555) }
            val runner = FakeShellRunner()
            val manager =
                AdbConnectionManager(
                    runner,
                    store,
                    nsdManagerProvider = { null },
                    localAddressProvider = { null },
                    runtimeWork = RuntimeWorkTracker(),
                )

            manager.publishDiscovered(12345, "unrelated")
            val connected = manager.checkConnection()

            assertTrue(connected)
            assertEquals(AdbConnectionState.Connected(5555), manager.state.value)
            // Each shell starts its own adb server, so the check has to connect in the same command.
            assertEquals(listOf("adb connect localhost:5555 >/dev/null 2>&1; adb -s localhost:5555 get-state"), runner.commands)
        }

    /**
     * The wake-lock lease has to cover only the shell invocation itself, not the `Connected` state
     * that follows - a lease held for the whole connected duration would never let the device sleep
     * for anyone who has ever paired wireless debugging, since startAutoReconnect re-establishes
     * that state every 30 seconds.
     */
    @Test
    fun `connect holds the adb lease only while the shell command is running`() =
        runTest {
            val store = InMemoryAdbConnectionStore()
            val runtimeWork = RuntimeWorkTracker()
            var leaseHeldDuringCommand = false
            val runner =
                AdbShellRunner { _, _ ->
                    leaseHeldDuringCommand = runtimeWork.active.value
                    LocalRuntimeCommandResult(0, "connected to localhost:5555")
                }
            val manager =
                AdbConnectionManager(
                    runner,
                    store,
                    nsdManagerProvider = { null },
                    localAddressProvider = { null },
                    runtimeWork = runtimeWork,
                )

            manager.connect(5555)

            assertTrue("lease should be held while the shell command runs", leaseHeldDuringCommand)
            assertFalse("lease should be released once the command completes", runtimeWork.active.value)
        }

    @Test
    fun `checkConnection holds the adb lease only while the shell command is running`() =
        runTest {
            val store = InMemoryAdbConnectionStore().apply { saveConnectedPort(5555) }
            val runtimeWork = RuntimeWorkTracker()
            var leaseHeldDuringCommand = false
            val runner =
                AdbShellRunner { _, _ ->
                    leaseHeldDuringCommand = runtimeWork.active.value
                    LocalRuntimeCommandResult(0, "device")
                }
            val manager =
                AdbConnectionManager(
                    runner,
                    store,
                    nsdManagerProvider = { null },
                    localAddressProvider = { null },
                    runtimeWork = runtimeWork,
                )

            manager.checkConnection()

            assertTrue("lease should be held while the shell command runs", leaseHeldDuringCommand)
            assertFalse("lease should be released once the command completes", runtimeWork.active.value)
        }

    @Test
    fun `auto reconnect restores a dropped connection`() =
        runBlocking {
            val store = InMemoryAdbConnectionStore().apply { saveConnectedPort(5555) }
            val runner =
                FakeShellRunner().apply {
                    deviceConnected = false
                    connectOk = true
                }
            val manager =
                AdbConnectionManager(
                    runner,
                    store,
                    nsdManagerProvider = { null },
                    localAddressProvider = { null },
                    runtimeWork = RuntimeWorkTracker(),
                )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                manager.startAutoReconnect(scope, intervalMs = 10)
                withTimeout(3000) {
                    while (manager.state.value !is AdbConnectionState.Connected) delay(5)
                }
                assertEquals(AdbConnectionState.Connected(5555), manager.state.value)
                assertTrue(runner.commands.any { it.contains("adb connect localhost:5555") })
            } finally {
                scope.cancel()
            }
        }

    private companion object {
        private const val PAIRING_HOST = "192.168.0.2"
        private const val PAIRING_PORT = 43210
        private const val PAIRING_CODE = "123456"
        private const val LAN_PAIR_COMMAND = "echo '$PAIRING_CODE' | adb pair $PAIRING_HOST:$PAIRING_PORT"
        private const val LOOPBACK_PAIR_COMMAND = "echo '$PAIRING_CODE' | adb pair localhost:$PAIRING_PORT"
    }

    @Test
    fun `discovery leaves a pair in progress and a pairing error in place`() =
        runTest {
            val runner = FakeShellRunner()
            val manager = manager(runner)

            manager.publishDiscovered(40097, "adb-test")
            assertEquals(AdbConnectionState.Discovered(40097, "adb-test"), manager.state.value)

            // A port found while the pair command runs must not hide that pairing is in progress.
            var stateDuringPair: AdbConnectionState? = null
            runner.onCommand = { command ->
                if (command.contains("adb pair")) {
                    manager.publishDiscovered(40098, "adb-test")
                    stateDuringPair = manager.state.value
                }
            }
            runner.pairOk = false
            manager.pair(PAIRING_PORT, PAIRING_CODE)
            assertEquals(AdbConnectionState.Pairing(PAIRING_PORT), stateDuringPair)

            // The failed pair's error stays, and gains the port so the card can still offer Connect.
            val error = manager.state.value as AdbConnectionState.Error
            assertEquals("error: protocol fault (couldn't read status message): Success", error.message)
            manager.publishDiscovered(40099, "adb-test")
            assertEquals(error.copy(retryPort = 40099), manager.state.value)
        }

    @Test
    fun `a successful pair connects to the discovered port`() =
        runTest {
            val runner = FakeShellRunner()
            val manager = manager(runner)
            manager.publishDiscovered(40097, "adb-test")

            val result = manager.pair(PAIRING_PORT, PAIRING_CODE)

            assertTrue(result.isSuccess)
            assertEquals(AdbConnectionState.Connected(40097), manager.state.value)
            assertTrue(runner.commands.last().contains("adb connect localhost:40097"))
        }

    @Test
    fun `a successful pair with no port seen yet leaves Pairing`() =
        runTest {
            val manager = manager(FakeShellRunner())

            val result = manager.pair(PAIRING_PORT, PAIRING_CODE)

            assertTrue(result.isSuccess)
            assertEquals(AdbConnectionState.Disconnected, manager.state.value)
        }

    private fun manager(runner: FakeShellRunner) =
        AdbConnectionManager(
            runner,
            InMemoryAdbConnectionStore(),
            nsdManagerProvider = { null },
            localAddressProvider = { PAIRING_HOST },
            runtimeWork = RuntimeWorkTracker(),
        )
}

private class FakeShellRunner : AdbShellRunner {
    val commands = java.util.Collections.synchronizedList(mutableListOf<String>())

    @Volatile
    var deviceConnected: Boolean = true

    @Volatile
    var connectOk: Boolean = true

    @Volatile
    var pairOk: Boolean = true

    var onCommand: ((String) -> Unit)? = null

    override fun runShell(
        command: String,
        timeoutSeconds: Long,
    ): LocalRuntimeCommandResult {
        commands.add(command)
        onCommand?.invoke(command)
        return when {
            command.contains("get-state") ->
                if (deviceConnected) {
                    LocalRuntimeCommandResult(0, "device")
                } else {
                    LocalRuntimeCommandResult(1, "unknown")
                }
            command.contains("adb connect") ->
                if (connectOk) {
                    LocalRuntimeCommandResult(0, "connected to localhost:5555")
                } else {
                    LocalRuntimeCommandResult(1, "failed to connect")
                }
            command.contains("adb disconnect") -> LocalRuntimeCommandResult(0, "disconnected")
            command.contains("adb pair") ->
                if (pairOk) {
                    LocalRuntimeCommandResult(0, "Successfully paired")
                } else {
                    LocalRuntimeCommandResult(
                        1,
                        "Enter pairing code: * daemon not running; starting now at tcp:5037\n" +
                            "* daemon started successfully\nerror: protocol fault (couldn't read status message): Success\n",
                    )
                }
            else -> LocalRuntimeCommandResult(0, "")
        }
    }
}
