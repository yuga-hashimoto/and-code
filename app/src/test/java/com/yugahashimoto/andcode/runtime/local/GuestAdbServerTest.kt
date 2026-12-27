package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class GuestAdbServerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /** A process that stays alive until [exit] or [destroy]. */
    private class FakeProcess : Process() {
        private val done = CountDownLatch(1)

        @Volatile
        var destroyed = false

        fun exit() = done.countDown()

        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun waitFor(): Int {
            done.await()
            return 0
        }

        override fun waitFor(
            timeout: Long,
            unit: TimeUnit,
        ): Boolean = done.await(timeout, unit)

        override fun exitValue(): Int = if (done.count == 0L) 0 else throw IllegalThreadStateException()

        override fun destroy() {
            destroyed = true
            done.countDown()
        }

        override fun isAlive(): Boolean = done.count > 0
    }

    private class Harness(
        folder: TemporaryFolder,
        ready: (Int) -> Boolean = { true },
        whileIdle: (() -> Unit) -> Unit = { it() },
    ) {
        val processes = CopyOnWriteArrayList<FakeProcess>()
        val commands = CopyOnWriteArrayList<String>()
        val sleeps = CopyOnWriteArrayList<Long>()
        val polls = AtomicInteger()
        val clock = AtomicInteger()
        var launchFails = false
        val killed = CopyOnWriteArrayList<Process>()
        val server =
            GuestAdbServer(
                launcher =
                    GuestAdbProcessLauncher { command, onStarted ->
                        commands += command
                        if (launchFails) throw IOException("no runtime")
                        onStarted(FakeProcess().also { processes += it })
                    },
                logFile = File(folder.root, "logs/guest-adb-server.log"),
                socketOpen = { ready(polls.incrementAndGet()) },
                sleep = { sleeps += it },
                clock = { clock.get().toLong() },
                killTree = { killed += it },
                whileIdle = whileIdle,
            )
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "condition not met in time" }
            Thread.sleep(5)
        }
    }

    @Test
    fun `builds the exact guest command`() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val runtime =
            LocalRuntimeInstaller.InstalledRuntime(
                metadata = LocalRuntimeMetadata(version = "test", installedAt = 0),
                commandSuite =
                    EmbeddedCommandSuite.Paths(
                        home = rootfs,
                        tmp = rootfs,
                        nativeLibraryDirectory = rootfs,
                        proot = File("/proot"),
                        loader = rootfs,
                        loader32 = rootfs,
                    ),
                rootfs = rootfs,
                openCode = null,
                antigravityRootfs = rootfs,
            )

        val command = LocalRuntimeCommandRunner(rootfs, { runtime }).shellCommand(runtime, GUEST_ADB_SERVER_COMMAND)

        assertEquals(
            listOf(
                "/proot",
                "--kill-on-exit",
                "--link2symlink",
                "-0",
                "-r",
                rootfs.absolutePath,
                "-b",
                "/dev",
                "-b",
                "/proc",
                "-b",
                "/sys",
                "-b",
                "/system",
                "-w",
                "/root",
                "/bin/sh",
                "-lc",
                "ADB_SERVER_SOCKET=localfilesystem:/root/.adb.sock exec adb server nodaemon",
            ),
            command,
        )
    }

    @Test
    fun `ensureRunning starts once and a second call is a no op`() {
        val h = Harness(temporaryFolder)

        assertTrue(h.server.ensureRunning())
        assertTrue(h.server.ensureRunning())

        assertEquals(listOf("ADB_SERVER_SOCKET=localfilesystem:/root/.adb.sock exec adb server nodaemon"), h.commands)
        assertEquals(1, h.processes.size)
        assertTrue(h.server.isRunning)
        h.server.stop("test")
    }

    @Test
    fun `commands use the server only while it is up`() {
        val h = Harness(temporaryFolder)
        assertEquals("adb devices", h.server.useServer("adb devices"))

        assertTrue(h.server.ensureRunning())
        assertEquals(
            "export ADB_SERVER_SOCKET=localfilesystem:/root/.adb.sock; adb devices",
            h.server.useServer("adb devices"),
        )

        h.server.stop("test")
        assertEquals("adb devices", h.server.useServer("adb devices"))
    }

    @Test
    fun `reports ready on the third poll`() {
        val h = Harness(temporaryFolder, ready = { it >= 3 })

        assertTrue(h.server.ensureRunning())

        assertEquals(3, h.polls.get())
        assertFalse(h.processes.single().destroyed)
        h.server.stop("test")
    }

    @Test
    fun `a server that never opens its socket fails and is destroyed`() {
        val h = Harness(temporaryFolder, ready = { false })

        assertFalse(h.server.ensureRunning())

        assertTrue(h.processes.first().destroyed)
        assertEquals(h.processes.first(), h.killed.first())
        assertFalse(h.server.isRunning)
    }

    @Test
    fun `a stop while starting ends the process tree and is not reported as running`() {
        val polling = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        val h =
            Harness(temporaryFolder, ready = {
                polling.countDown()
                goOn.await(5, TimeUnit.SECONDS)
            })
        val starter = Thread { h.server.ensureRunning() }.apply { start() }
        assertTrue(polling.await(5, TimeUnit.SECONDS))

        h.server.stop("test")
        goOn.countDown()
        starter.join(5_000)

        assertEquals(listOf<Process>(h.processes.single()), h.killed.toList())
        assertFalse(h.server.isRunning)
        assertEquals("adb devices", h.server.useServer("adb devices"))
    }

    @Test
    fun `a failed link drops the server and a working one restores it only while connected`() {
        val h = Harness(temporaryFolder)
        assertTrue(h.server.onConnected())

        h.server.onLinkFailed()
        assertEquals(listOf<Process>(h.processes.single()), h.killed.toList())
        h.server.onLinkOk()
        waitUntil { h.processes.size == 2 && h.server.isRunning }
        h.server.onLinkOk()

        h.server.onDisconnected("test")
        h.server.onLinkOk()
        h.server.afterWrite()
        Thread.sleep(100)
        assertEquals(2, h.processes.size)
        assertFalse(h.server.isRunning)
    }

    @Test
    fun `connected starts the server and leaving connected stops it`() {
        val h = Harness(temporaryFolder)
        val state = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            h.server.attach(scope, state)
            Thread.sleep(50)
            assertTrue(h.processes.isEmpty())

            state.value = AdbConnectionState.Connected(4242)
            waitUntil { h.server.isRunning }

            state.value = AdbConnectionState.Disconnected
            waitUntil { h.processes.single().destroyed }
            assertFalse(h.server.isRunning)

            state.value = AdbConnectionState.Connected(4242)
            waitUntil { h.processes.size == 2 && h.server.isRunning }
        } finally {
            scope.cancel()
            h.server.stop("test")
        }
    }

    @Test
    fun `an unexpected exit restarts with backoff then gives up after three failures`() {
        val h = Harness(temporaryFolder)
        assertTrue(h.server.onConnected())

        h.processes[0].exit()
        waitUntil { h.processes.size == 2 }
        assertEquals(listOf(1_000L), h.sleeps)

        h.processes[1].exit()
        waitUntil { h.processes.size == 3 }
        assertEquals(listOf(1_000L, 5_000L), h.sleeps)

        h.processes[2].exit()
        waitUntil { !h.server.isRunning }
        Thread.sleep(100)
        assertEquals(3, h.processes.size)
        assertFalse(h.server.ensureRunning())
        assertEquals(3, h.processes.size)

        // The next Connected transition tries again.
        assertTrue(h.server.onConnected())
        assertEquals(4, h.processes.size)
        h.server.stop("test")
    }

    @Test
    fun `a failed launch is retried with backoff and gives up`() {
        val h = Harness(temporaryFolder)
        h.launchFails = true

        assertFalse(h.server.ensureRunning())
        waitUntil { h.commands.size == 3 }
        Thread.sleep(100)

        assertEquals(3, h.commands.size)
        assertEquals(listOf(1_000L, 5_000L), h.sleeps)
    }

    @Test
    fun `stopping on purpose does not restart`() {
        val h = Harness(temporaryFolder)
        assertTrue(h.server.ensureRunning())

        h.server.stop("test")
        Thread.sleep(100)

        assertTrue(h.processes.single().destroyed)
        assertEquals(1, h.processes.size)
        assertTrue(h.sleeps.isEmpty())
    }

    @Test
    fun `a runtime write stops the server and restarts it afterwards`() {
        val coordinator = LocalRuntimeAccessCoordinator()
        val h = Harness(temporaryFolder)
        val server =
            GuestAdbServer(
                launcher = GuestAdbProcessLauncher { _, onStarted -> onStarted(FakeProcess().also { h.processes += it }) },
                logFile = File(temporaryFolder.root, "log"),
                socketOpen = { true },
                sleep = {},
                writePending = { coordinator.writePending },
                killTree = {},
            )
        coordinator.addWriteListener(server)
        assertTrue(server.onConnected())

        coordinator.write {
            assertTrue(h.processes.single().destroyed)
            assertFalse(server.ensureRunning())
        }

        waitUntil { h.processes.size == 2 && server.isRunning }
        server.stop("test")
    }

    @Test
    fun `a write that opts out leaves the server alone`() {
        val coordinator = LocalRuntimeAccessCoordinator()
        val h = Harness(temporaryFolder)
        coordinator.addWriteListener(h.server)
        assertTrue(h.server.ensureRunning())

        coordinator.write(notifyListeners = false) {}

        assertFalse(h.processes.single().destroyed)
        h.server.stop("test")
    }

    @Test
    fun `a write waits for the running command before it stops the server`() {
        val coordinator = LocalRuntimeAccessCoordinator()
        val h = Harness(temporaryFolder)
        coordinator.addWriteListener(h.server)
        assertTrue(h.server.onConnected())
        val reading = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val reader =
            Thread {
                coordinator.read {
                    reading.countDown()
                    finish.await(5, TimeUnit.SECONDS)
                }
            }.apply { start() }
        assertTrue(reading.await(5, TimeUnit.SECONDS))
        val writer = Thread { coordinator.write {} }.apply { start() }
        waitUntil { coordinator.writePending }
        Thread.sleep(50)
        assertFalse(h.processes[0].destroyed)

        finish.countDown()
        reader.join(5_000)
        writer.join(5_000)
        assertTrue(h.processes[0].destroyed)
        h.server.onDisconnected("test")
    }

    @Test
    fun `a server that ended by itself is not killed by its old PID`() {
        val h = Harness(temporaryFolder)
        assertTrue(h.server.ensureRunning())
        h.processes.forEach { it.exit() }
        h.server.stop("test")

        assertTrue(h.processes[0] !in h.killed)
    }

    @Test
    fun `a failed link or a disconnect waits for the running command`() {
        val commandLock = Any()
        val h = Harness(temporaryFolder, whileIdle = { block -> synchronized(commandLock) { block() } })
        listOf<() -> Unit>(h.server::onLinkFailed, { h.server.onDisconnected("test") }).forEach { stop ->
            assertTrue(h.server.onConnected())
            val process = h.processes.last()
            val stopper =
                synchronized(commandLock) {
                    val thread = Thread { stop() }.apply { start() }
                    waitUntil { thread.state == Thread.State.BLOCKED }
                    assertFalse(process.destroyed)
                    thread
                }
            stopper.join(5_000)
            assertTrue(process.destroyed)
        }
    }

    @Test
    fun `every stop waits for a command that talks to the server directly`() {
        val h = Harness(temporaryFolder)
        val stops = listOf<() -> Unit>(h.server::onLinkFailed, h.server::beforeWrite, { h.server.onDisconnected("test") })
        for (stop in stops) {
            assertTrue(h.server.onConnected())
            val process = h.processes.last()
            lateinit var stopper: Thread
            val answer =
                h.server.whileRunning {
                    stopper = Thread { stop() }.apply { start() }
                    waitUntil { stopper.state == Thread.State.WAITING }
                    assertFalse(process.destroyed)
                    "done"
                }
            stopper.join(5_000)
            assertEquals("done", answer)
            assertTrue(process.destroyed)
        }

        assertNull(h.server.whileRunning { "no server" })
    }

    @Test
    fun `a stop waits for the direct commands of the phone tools`() {
        val h = Harness(temporaryFolder)
        lateinit var stopper: Thread
        val client =
            AdbServerClient(
                connect = {
                    stopper = Thread { h.server.onLinkFailed() }.apply { start() }
                    waitUntil { stopper.state == Thread.State.WAITING }
                    assertFalse(h.processes.last().destroyed)
                    throw IOException("no device")
                },
                timedOutMessage = { "" },
                clock = { 0L },
            )
        val runner = LocalRuntimeCommandRunner(temporaryFolder.root, { error("no guest shell here") })
        val shell = GuestAdbShell(runner, temporaryFolder.root, client) { h.server }
        val commands =
            listOf(
                { shell.runOnDevice("127.0.0.1:1", "input keyevent 4", 20) },
                { shell.askOnDevice("127.0.0.1:1", "helper", "ping", 5) },
            )
        for (command in commands) {
            assertTrue(h.server.onConnected())
            assertNull(command())
            stopper.join(5_000)
            assertTrue(h.processes.last().destroyed)
        }
    }

    @Test
    fun `a start overtaken by a stop ends its process before the launch returns`() {
        val launching = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        val process = FakeProcess()
        var destroyedInLaunch = false
        val server =
            GuestAdbServer(
                launcher =
                    GuestAdbProcessLauncher { _, onStarted ->
                        launching.countDown()
                        goOn.await(5, TimeUnit.SECONDS)
                        onStarted(process)
                        destroyedInLaunch = process.destroyed
                    },
                logFile = File(temporaryFolder.root, "log"),
                socketOpen = { true },
                killTree = {},
            )
        val starter = Thread { server.ensureRunning() }.apply { start() }
        assertTrue(launching.await(5, TimeUnit.SECONDS))
        server.stop("test")
        goOn.countDown()
        starter.join(5_000)

        assertTrue(destroyedInLaunch)
        assertFalse(server.isRunning)
    }

    @Test
    fun `a write lets a server that gave up try again`() {
        val coordinator = LocalRuntimeAccessCoordinator()
        val h = Harness(temporaryFolder)
        coordinator.addWriteListener(h.server)
        h.launchFails = true
        assertFalse(h.server.onConnected())
        waitUntil { h.commands.size == 3 }
        Thread.sleep(100)

        h.launchFails = false
        coordinator.write {}

        waitUntil { h.server.isRunning }
        h.server.stop("test")
    }

    @Test
    fun `overlapping writes restart the server once, after the last`() {
        val coordinator = LocalRuntimeAccessCoordinator()
        val h = Harness(temporaryFolder)
        coordinator.addWriteListener(h.server)
        assertTrue(h.server.onConnected())

        coordinator.write {
            coordinator.write {}
            Thread.sleep(50)
            assertEquals(1, h.processes.size)
        }

        waitUntil { h.processes.size == 2 && h.server.isRunning }
        h.server.stop("test")
    }
}
