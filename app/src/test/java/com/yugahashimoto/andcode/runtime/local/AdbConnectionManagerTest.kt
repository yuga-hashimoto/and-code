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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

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
            assertEquals(AdbConnectionState.ManuallyDisconnected(5555), manager.state.value)
            assertTrue(runner.commands.isEmpty())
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
                        assertEquals(DEVICES_COMMAND, command)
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
    fun `manual disconnect leaves shared transports alone until explicit reconnect succeeds`() =
        runTest {
            val store = InMemoryAdbConnectionStore()
            val runner = FakeShellRunner().apply { devices = "localhost:4567\tdevice\n127.0.0.1:4567\tdevice" }
            val first = manager(runner, store)
            first.refreshExistingConnection()
            assertTrue(first.state.value is AdbConnectionState.Connected)
            first.disconnect()
            first.refreshExistingConnection()
            assertEquals(AdbConnectionState.ManuallyDisconnected(4567), first.state.value)

            val restarted = manager(runner, store)
            restarted.refreshExistingConnection()
            assertFalse(restarted.restoreAndReconnect())
            assertFalse(restarted.checkConnection())
            assertEquals(AdbConnectionState.ManuallyDisconnected(4567), restarted.state.value)
            restarted.publishDiscovered(5555, "new port")
            assertEquals(AdbConnectionState.ManuallyDisconnected(5555), restarted.state.value)
            assertEquals(listOf(DEVICES_COMMAND), runner.commands)

            runner.connectOk = false
            assertTrue(restarted.connect(5555).isFailure)
            restarted.refreshExistingConnection()
            assertTrue(restarted.state.value is AdbConnectionState.Error)
            assertNull(store.loadConnectedPort())
            runner.connectOk = true
            assertTrue(restarted.connect(5555).isSuccess)
            assertEquals(AdbConnectionState.Connected(5555), restarted.state.value)
            assertNull(store.manuallyDisconnectedPort())
            assertEquals(5555, store.loadConnectedPort())
        }

    @Test
    fun `discovery failure keeps the retry port after a failed manual connect`() =
        runTest {
            val store = InMemoryAdbConnectionStore().apply { markDisconnected(4567) }
            val runner = FakeShellRunner().apply { connectOk = false }
            val manager = manager(runner, store)
            assertTrue(manager.connect(5555).isFailure)
            manager.reportDiscoveryFailure("discovery unavailable")
            assertEquals(5555, (manager.state.value as AdbConnectionState.Error).retryPort)
            assertEquals(4567, store.manuallyDisconnectedPort())
        }

    @Test
    fun `explicit connect after restart reuses the matching IP transport without loopback`() =
        runTest {
            val store = InMemoryAdbConnectionStore().apply { markDisconnected(39681) }
            val serial = "$PAIRING_HOST:39681"
            val runner =
                FakeShellRunner().apply {
                    devices = "localhost:4567\tdevice\n$serial\tdevice"
                    connectOk = false
                }
            val manager = manager(runner, store)
            assertTrue(manager.connect(39681).isSuccess)
            assertEquals(listOf(DEVICES_COMMAND), runner.commands)
            assertEquals(AdbConnectionState.Connected(39681, observedSerial = serial), manager.state.value)
            assertNull(store.manuallyDisconnectedPort())
            assertNull(store.loadConnectedPort())
        }

    @Test
    fun `an in-flight reconnect cannot undo a manual disconnect`() =
        runTest {
            val store = InMemoryAdbConnectionStore().apply { saveConnectedPort(5555) }
            val runner = FakeShellRunner()
            val manager = manager(runner, store)
            runner.onCommand = { runBlocking { manager.disconnect() } }
            assertFalse(manager.restoreAndReconnect())
            assertNull(store.loadConnectedPort())
            assertEquals(AdbConnectionState.ManuallyDisconnected(5555), manager.state.value)
        }

    @Test
    fun `compressed IPv6 matches an expanded interface address and preserves the serial`() =
        runTest {
            val serial = "[2001:db8::2]:39681"
            val runner = FakeShellRunner().apply { devices = "[2001:db8::3]:5555\tdevice\n$serial\tdevice" }
            val manager = manager(runner)
            manager.refreshExistingConnection()
            assertEquals(AdbConnectionState.Connected(39681, observedSerial = serial), manager.state.value)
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

    private fun manager(
        runner: FakeShellRunner,
        store: AdbConnectionStore = InMemoryAdbConnectionStore(),
    ) = AdbConnectionManager(
        runner,
        store,
        nsdManagerProvider = { null },
        localAddressProvider = { PAIRING_HOST },
        runtimeWork = RuntimeWorkTracker(),
        interfaceAddresses = { setOf(PAIRING_HOST, "2001:db8:0:0:0:0:0:2") },
    )

    @Test
    fun `only the check of a saved port uses the app's own server`() =
        runTest {
            val runner = FakeShellRunner()
            val manager = managerWith(runner, FakeAppServer())

            // Nothing saved yet: this looks for a guest terminal's connection on the default server.
            manager.checkConnection()
            assertEquals(listOf(DEVICES_COMMAND), runner.commands.toList())

            manager.connect(39681)
            runner.commands.clear()
            manager.checkConnection()
            assertTrue(runner.commands.single().startsWith("own-server; adb connect localhost:39681"))
        }

    @Test
    fun `a failed check drops the app's own server and a working one restores it`() =
        runBlocking {
            val runner = FakeShellRunner()
            val server = FakeAppServer()
            val manager = managerWith(runner, server)
            manager.connect(39681)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                runner.deviceConnected = false
                runner.connectOk = false
                manager.startAutoReconnect(scope, intervalMs = 10)
                withTimeout(5_000) { while ("failed" !in server.events) delay(5) }
                assertFalse("ok" in server.events)

                runner.deviceConnected = true
                runner.connectOk = true
                withTimeout(5_000) { while ("ok" !in server.events) delay(5) }
            } finally {
                scope.cancel()
            }
        }

    /** adb answers on [openPort] only, as after wireless debugging restarted there. */
    private fun movedPortManager(
        store: AdbConnectionStore,
        openPort: Int,
        onConnect: () -> Unit = {},
    ) = AdbConnectionManager(
        shellRunner =
            AdbShellRunner { command, _ ->
                val open = "localhost:$openPort" in command
                if (open) onConnect()
                when {
                    !open -> LocalRuntimeCommandResult(1, "failed to connect")
                    "get-state" in command -> LocalRuntimeCommandResult(0, "device")
                    else -> LocalRuntimeCommandResult(0, "connected to localhost:$openPort")
                }
            },
        connectionStore = store,
        nsdManagerProvider = { null },
        localAddressProvider = { null },
        runtimeWork = RuntimeWorkTracker(),
    )

    private fun autoReconnecting(
        manager: AdbConnectionManager,
        findPort: suspend (Int) -> Int?,
        block: suspend () -> Unit,
    ) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            manager.startAutoReconnect(scope, intervalMs = 5, findPort = findPort)
            withTimeout(5_000) { block() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `auto reconnect follows wireless debugging to its new port and saves it`() {
        val store = InMemoryAdbConnectionStore().apply { saveConnectedPort(5555) }
        val manager = movedPortManager(store, openPort = 41000)

        autoReconnecting(manager, findPort = { 41000 }) {
            while (manager.state.value != AdbConnectionState.Connected(41000)) delay(5)
            while (store.loadConnectedPort() != 41000) delay(5)
        }
    }

    @Test
    fun `a found port that does not answer changes nothing`() {
        val store = InMemoryAdbConnectionStore().apply { saveConnectedPort(5555) }
        val manager = movedPortManager(store, openPort = 41000)
        val searches = AtomicInteger()

        autoReconnecting(manager, findPort = { 42000.also { searches.incrementAndGet() } }) {
            while (searches.get() < 3) delay(5)
        }

        assertEquals(5555, store.loadConnectedPort())
        assertEquals(AdbConnectionState.Disconnected, manager.state.value)
    }

    @Test
    fun `a working saved port is never searched for`() {
        val store = InMemoryAdbConnectionStore().apply { saveConnectedPort(5555) }
        val checks = AtomicInteger()
        val searches = AtomicInteger()
        val manager = movedPortManager(store, openPort = 5555, onConnect = { checks.incrementAndGet() })

        autoReconnecting(manager, findPort = { null.also { searches.incrementAndGet() } }) {
            while (checks.get() < 5) delay(5)
        }

        assertEquals(0, searches.get())
    }

    @Test
    fun `a disconnect by the user while the new port is tried is kept`() {
        val store = InMemoryAdbConnectionStore().apply { saveConnectedPort(5555) }
        lateinit var manager: AdbConnectionManager
        val tried = AtomicInteger()
        manager =
            movedPortManager(store, openPort = 41000, onConnect = {
                runBlocking { manager.disconnect() }
                tried.incrementAndGet()
            })

        autoReconnecting(manager, findPort = { 41000 }) {
            while (tried.get() == 0) delay(5)
            delay(50)
        }

        assertEquals(1, tried.get())
        assertNull(store.loadConnectedPort())
        assertEquals(AdbConnectionState.ManuallyDisconnected(5555), manager.state.value)
    }

    @Test
    fun `the search slows down while nothing is found`() {
        val store = InMemoryAdbConnectionStore().apply { saveConnectedPort(5555) }
        val checks = AtomicInteger()
        val searchedAt = CopyOnWriteArrayList<Int>()
        val manager =
            AdbConnectionManager(
                shellRunner =
                    AdbShellRunner { command, _ ->
                        if ("get-state" in command) checks.incrementAndGet()
                        LocalRuntimeCommandResult(1, "failed to connect")
                    },
                connectionStore = store,
                nsdManagerProvider = { null },
                localAddressProvider = { null },
                runtimeWork = RuntimeWorkTracker(),
            )

        autoReconnecting(manager, findPort = { null.also { searchedAt += checks.get() } }) {
            while (searchedAt.size < 6) delay(1)
        }

        assertEquals(listOf(1, 2, 3, 4, 11, 21), searchedAt.take(6))
    }

    private fun managerWith(
        runner: AdbShellRunner,
        server: AppAdbServer,
    ) = AdbConnectionManager(
        runner,
        InMemoryAdbConnectionStore(),
        nsdManagerProvider = { null },
        localAddressProvider = { null },
        runtimeWork = RuntimeWorkTracker(),
        appServerRunner = AdbShellRunner { command, timeout -> runner.runShell("own-server; $command", timeout) },
        appServer = { server },
    )

    private class FakeAppServer : AppAdbServer {
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()

        override fun onLinkFailed() {
            events += "failed"
        }

        override fun onLinkOk() {
            events += "ok"
        }
    }
}

private const val DEVICES_COMMAND = "adb devices"

private class FakeShellRunner : AdbShellRunner {
    val commands = java.util.Collections.synchronizedList(mutableListOf<String>())

    @Volatile
    var deviceConnected: Boolean = true

    var devices = ""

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
            command == DEVICES_COMMAND -> LocalRuntimeCommandResult(0, devices)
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
