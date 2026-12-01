package com.yugahashimoto.andcode.feature.workspace

import com.yugahashimoto.andcode.core.runtime.RuntimeWorkTracker
import com.yugahashimoto.andcode.feature.terminal.DevServer
import com.yugahashimoto.andcode.feature.terminal.DevServerStatus
import com.yugahashimoto.andcode.feature.terminal.DevServerTracker
import com.yugahashimoto.andcode.feature.terminal.TerminalKey
import com.yugahashimoto.andcode.runtime.local.DevServerProbe
import com.yugahashimoto.andcode.runtime.local.LocalTerminalLauncher
import com.yugahashimoto.andcode.runtime.local.TerminalOpenRequest
import com.yugahashimoto.andcode.runtime.local.TerminalSession
import com.yugahashimoto.andcode.runtime.local.TerminalSessionFactory
import com.yugahashimoto.andcode.runtime.local.TerminalUnavailableException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private class FakeSession : TerminalSession {
        private val chunks = Channel<String>(Channel.UNLIMITED)
        private val exit = MutableStateFlow<Int?>(null)
        val written = mutableListOf<String>()
        var closed = false
            private set

        override val output: Flow<String> = chunks.receiveAsFlow()
        override val exitCode: StateFlow<Int?> = exit
        override val isAlive: Boolean get() = exit.value == null && !closed

        override fun write(text: String) {
            if (!closed) written += text
        }

        val resizes = mutableListOf<Pair<Int, Int>>()

        override fun resize(
            columns: Int,
            rows: Int,
        ) {
            resizes += columns to rows
        }

        override fun close() {
            closed = true
            finish(143)
        }

        fun emit(text: String) {
            chunks.trySend(text)
        }

        fun finish(code: Int) {
            exit.value = exit.value ?: code
            chunks.close()
        }
    }

    private class FakeFactory(
        private val failure: Throwable? = null,
        /** Runs while "opening", the way the screen can be closed during the real blocking open. */
        private val whileOpening: () -> Unit = {},
    ) : TerminalSessionFactory {
        val requests = mutableListOf<TerminalOpenRequest>()
        val sessions = mutableListOf<FakeSession>()

        override fun open(request: TerminalOpenRequest): TerminalSession {
            requests += request
            failure?.let { throw it }
            whileOpening()
            return FakeSession().also { sessions += it }
        }
    }

    /** Answers for the ports in [listening]; remembers every port it was asked about. */
    private class FakeProbe : DevServerProbe {
        val listening = mutableSetOf<Int>()
        val asked = mutableListOf<Int>()

        override suspend fun isListening(port: Int): Boolean {
            asked += port
            return port in listening
        }
    }

    private fun viewModel(
        factory: FakeFactory = FakeFactory(),
        work: RuntimeWorkTracker = RuntimeWorkTracker(),
        startDirectory: String? = "/workspace/app",
        probe: DevServerProbe = FakeProbe(),
        initialCommand: String? = null,
    ): TerminalViewModel =
        TerminalViewModel(factory, work, startDirectory, probe, ioDispatcher = dispatcher, initialCommand = initialCommand)

    private fun TerminalViewModel.screenText(): List<String> = state.value.lines.map { it.text }

    /** Lets one probe interval pass, so the next round of probes has run. */
    private fun TestScope.nextProbeRound() {
        advanceTimeBy(TerminalViewModel.SERVER_PROBE_INTERVAL_MILLIS)
        runCurrent()
    }

    @Test
    fun `waits for the screen to report its size before starting`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)

            runCurrent()

            assertEquals(TerminalStatus.IDLE, viewModel.state.value.status)
            assertTrue(factory.requests.isEmpty())
        }

    @Test
    fun `opens a session in the workspace with the measured size`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)

            viewModel.open(columns = 57, rows = 31)
            runCurrent()

            assertEquals(listOf(TerminalOpenRequest("/workspace/app", 57, 31)), factory.requests)
            assertEquals(TerminalStatus.RUNNING, viewModel.state.value.status)
        }

    @Test
    fun `a second open while a session runs is ignored`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)

            viewModel.open(60, 24)
            viewModel.open(60, 24)
            runCurrent()
            viewModel.open(60, 24)
            runCurrent()

            assertEquals(1, factory.requests.size)
        }

    @Test
    fun `shows output as it streams in`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()

            factory.sessions.single().emit("server listening\r\n")
            runCurrent()
            assertEquals(listOf("server listening", ""), viewModel.screenText())

            factory.sessions.single().emit("GET /\r\n")
            runCurrent()
            assertEquals(listOf("server listening", "GET /", ""), viewModel.screenText())
        }

    @Test
    fun `interprets colour codes in the output`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()

            factory.sessions.single().emit("\u001b[31mfail\u001b[0m")
            runCurrent()

            val line = viewModel.state.value.lines.single()
            assertEquals("fail", line.text)
            assertEquals(1, line.spans.size)
        }

    @Test
    fun `answers a program asking where the cursor is`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()

            factory.sessions.single().emit("ab\u001b[6n")
            runCurrent()

            assertEquals(listOf("\u001b[1;3R"), factory.sessions.single().written)
        }

    @Test
    fun `submitting sends the typed line with enter and clears the field`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()

            viewModel.updateInput("ls -la")
            viewModel.submit()

            assertEquals(listOf("ls -la\r"), factory.sessions.single().written)
            assertEquals("", viewModel.state.value.currentInput)
        }

    @Test
    fun `submitting an empty field still presses enter`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()

            viewModel.submit()

            assertEquals(listOf("\r"), factory.sessions.single().written)
        }

    @Test
    fun `keys are sent as terminal sequences`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()

            viewModel.sendKey(TerminalKey.CTRL_C)
            viewModel.sendKey(TerminalKey.UP)
            viewModel.sendKey(TerminalKey.TAB)
            viewModel.sendKey(TerminalKey.ESCAPE)
            viewModel.sendKey(TerminalKey.CTRL_D)

            assertEquals(listOf("\u0003", "\u001b[A", "\t", "\u001b", "\u0004"), factory.sessions.single().written)
        }

    @Test
    fun `input is dropped while no session is running`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)

            viewModel.updateInput("echo hi")
            viewModel.submit()
            viewModel.sendKey(TerminalKey.CTRL_C)
            runCurrent()

            assertTrue(factory.sessions.isEmpty())
            assertEquals("echo hi", viewModel.state.value.currentInput)
        }

    @Test
    fun `reports the exit code after draining the last output`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()

            factory.sessions.single().emit("bye\r\n")
            factory.sessions.single().finish(3)
            runCurrent()

            assertEquals(TerminalStatus.EXITED, viewModel.state.value.status)
            assertEquals(3, viewModel.state.value.exitCode)
            assertEquals(listOf("bye", ""), viewModel.screenText())
        }

    @Test
    fun `holds a runtime lease only while the session lives`() =
        runTest(dispatcher) {
            val work = RuntimeWorkTracker()
            val factory = FakeFactory()
            val viewModel = viewModel(factory, work)
            assertFalse(work.active.value)

            viewModel.open(60, 24)
            runCurrent()
            assertTrue(work.active.value)

            factory.sessions.single().finish(0)
            runCurrent()
            assertFalse(work.active.value)
        }

    @Test
    fun `closing the screen stops the session and releases the lease`() =
        runTest(dispatcher) {
            val work = RuntimeWorkTracker()
            val factory = FakeFactory()
            val viewModel = viewModel(factory, work)
            viewModel.open(60, 24)
            runCurrent()

            viewModel.close()
            runCurrent()

            assertTrue(factory.sessions.single().closed)
            assertFalse(work.active.value)
        }

    @Test
    fun `reports a missing runtime without keeping a lease`() =
        runTest(dispatcher) {
            val work = RuntimeWorkTracker()
            val viewModel = viewModel(FakeFactory(failure = TerminalUnavailableException()), work)

            viewModel.open(60, 24)
            runCurrent()

            assertEquals(TerminalStatus.FAILED, viewModel.state.value.status)
            assertEquals(TerminalFailure.NOT_INSTALLED, viewModel.state.value.failure)
            assertFalse(work.active.value)
        }

    @Test
    fun `reports any other start failure with its detail`() =
        runTest(dispatcher) {
            val work = RuntimeWorkTracker()
            val viewModel = viewModel(FakeFactory(failure = java.io.IOException("exec failed")), work)

            viewModel.open(60, 24)
            runCurrent()

            assertEquals(TerminalStatus.FAILED, viewModel.state.value.status)
            assertEquals(TerminalFailure.START_FAILED, viewModel.state.value.failure)
            assertEquals("exec failed", viewModel.state.value.failureDetail)
            assertFalse(work.active.value)
        }

    @Test
    fun `restart opens a new session after the old one ended and keeps the history`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()
            factory.sessions.single().emit("old\r\n")
            factory.sessions.single().finish(0)
            runCurrent()

            viewModel.restart()
            runCurrent()

            assertEquals(2, factory.sessions.size)
            assertEquals(TerminalStatus.RUNNING, viewModel.state.value.status)
            assertNull(viewModel.state.value.exitCode)
            assertTrue(viewModel.screenText().contains("old"))
        }

    @Test
    fun `a restarted shell is not confined to the old program's scroll region`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()
            // A program that set a scroll region and ended without releasing it.
            // Below the top row, so lines leaving the region would be lost rather than kept as history.
            factory.sessions.single().emit("\u001b[2;4r")
            factory.sessions.single().finish(0)
            runCurrent()

            viewModel.restart()
            runCurrent()
            factory.sessions.last().emit((1..8).joinToString("") { "out $it\r\n" })
            runCurrent()

            (1..8).forEach { assertTrue(viewModel.screenText().contains("out $it")) }
        }

    @Test
    fun `restart is ignored while a session is running`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()

            viewModel.restart()
            runCurrent()

            assertEquals(1, factory.sessions.size)
        }

    @Test
    fun `restart retries after a failed start`() =
        runTest(dispatcher) {
            val factory = FakeFactory(failure = java.io.IOException("boom"))
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()

            viewModel.restart()
            runCurrent()

            assertEquals(2, factory.requests.size)
        }

    @Test
    fun `clear empties the screen but not the session`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()
            factory.sessions.single().emit("noise\r\n")
            runCurrent()

            viewModel.clear()

            assertEquals(listOf(""), viewModel.screenText())
            assertEquals(TerminalStatus.RUNNING, viewModel.state.value.status)
            assertNotNull(factory.sessions.single())
            assertFalse(factory.sessions.single().closed)
        }

    @Test
    fun `exposes the cursor so the screen can draw it`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()

            factory.sessions.single().emit("ab\r\ncde")
            runCurrent()

            assertEquals(1, viewModel.state.value.cursorRow)
            assertEquals(3, viewModel.state.value.cursorColumn)
        }

    @Test
    fun `sizes the emulator and the pty to the same bounds`() =
        runTest(dispatcher) {
            val small = FakeFactory()
            viewModel(small).open(columns = 5, rows = 1)
            val large = FakeFactory()
            viewModel(large).open(columns = 500, rows = 500)
            runCurrent()

            assertEquals(
                TerminalOpenRequest("/workspace/app", LocalTerminalLauncher.MIN_COLUMNS, LocalTerminalLauncher.MIN_ROWS),
                small.requests.single(),
            )
            assertEquals(
                TerminalOpenRequest("/workspace/app", LocalTerminalLauncher.MAX_COLUMNS, LocalTerminalLauncher.MAX_ROWS),
                large.requests.single(),
            )
        }

    @Test
    fun `a key that edits the line sends the typed text first`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()

            viewModel.updateInput("git sta")
            viewModel.sendKey(TerminalKey.TAB)

            assertEquals(listOf("git sta", "\t"), factory.sessions.single().written)
            assertEquals("", viewModel.state.value.currentInput)
        }

    @Test
    fun `a key that does not edit the line leaves the typed text alone`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()

            viewModel.updateInput("half typed")
            viewModel.sendKey(TerminalKey.CTRL_C)

            assertEquals(listOf("\u0003"), factory.sessions.single().written)
            assertEquals("half typed", viewModel.state.value.currentInput)
        }

    @Test
    fun `a shell that opens after the screen was closed is ended, not leaked`() =
        runTest(dispatcher) {
            val work = RuntimeWorkTracker()
            lateinit var viewModel: TerminalViewModel
            val factory = FakeFactory(whileOpening = { viewModel.close() })
            viewModel = viewModel(factory, work)

            viewModel.open(60, 24)
            runCurrent()

            assertTrue(factory.sessions.single().closed)
            assertFalse(work.active.value)
        }

    @Test
    fun `clearing keeps the screen empty until the shell prints again`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()
            factory.sessions.single().emit("before\r\n")
            runCurrent()

            viewModel.clear()
            runCurrent()
            assertEquals(listOf(""), viewModel.screenText())

            factory.sessions.single().emit("after")
            runCurrent()
            assertEquals(listOf("after"), viewModel.screenText())
        }

    @Test
    fun `shows a server once the port it announced answers`() =
        runTest(dispatcher) {
            val probe = FakeProbe().apply { listening += 5173 }
            val factory = FakeFactory()
            val viewModel = viewModel(factory, probe = probe)
            viewModel.open(60, 24)
            runCurrent()

            factory.sessions.single().emit("  Local:   http://localhost:5173/\r\n")
            runCurrent()

            assertEquals(listOf(DevServer(5173, DevServerStatus.RUNNING)), viewModel.state.value.servers)
            viewModel.close()
        }

    @Test
    fun `does not show a port that was only typed and echoed`() =
        runTest(dispatcher) {
            val probe = FakeProbe()
            val factory = FakeFactory()
            val viewModel = viewModel(factory, probe = probe)
            viewModel.open(60, 24)
            runCurrent()

            factory.sessions.single().emit("$ curl http://localhost:8080/health\r\n")
            runCurrent()

            assertTrue(8080 in probe.asked)
            assertTrue(viewModel.state.value.servers.isEmpty())
            viewModel.close()
        }

    @Test
    fun `finds an address even when the colour codes split it`() =
        runTest(dispatcher) {
            val probe = FakeProbe().apply { listening += 5173 }
            val factory = FakeFactory()
            val viewModel = viewModel(factory, probe = probe)
            viewModel.open(60, 24)
            runCurrent()

            // Vite bolds the port number inside the URL.
            factory.sessions.single().emit("Local: \u001b[36mhttp://localhost:\u001b[1m5173\u001b[22m/\u001b[39m\r\n")
            runCurrent()

            assertEquals(listOf(5173), viewModel.state.value.servers.map { it.port })
            viewModel.close()
        }

    @Test
    fun `finds an address that arrives in two chunks`() =
        runTest(dispatcher) {
            val probe = FakeProbe().apply { listening += 3000 }
            val factory = FakeFactory()
            val viewModel = viewModel(factory, probe = probe)
            viewModel.open(60, 24)
            runCurrent()

            factory.sessions.single().emit("ready on http://local")
            runCurrent()
            factory.sessions.single().emit("host:3000\r\n")
            runCurrent()

            assertEquals(listOf(3000), viewModel.state.value.servers.map { it.port })
            viewModel.close()
        }

    @Test
    fun `lists every server the terminal announced`() =
        runTest(dispatcher) {
            val probe = FakeProbe().apply { listening += setOf(3000, 5173) }
            val factory = FakeFactory()
            val viewModel = viewModel(factory, probe = probe)
            viewModel.open(60, 24)
            runCurrent()

            factory.sessions.single().emit("api  http://localhost:3000\r\nweb  http://localhost:5173\r\n")
            runCurrent()

            assertEquals(listOf(3000, 5173), viewModel.state.value.servers.map { it.port })
            viewModel.close()
        }

    @Test
    fun `marks a server stopped when it stops answering and running again when it comes back`() =
        runTest(dispatcher) {
            val probe = FakeProbe().apply { listening += 5173 }
            val factory = FakeFactory()
            val viewModel = viewModel(factory, probe = probe)
            viewModel.open(60, 24)
            runCurrent()
            factory.sessions.single().emit("http://localhost:5173/\r\n")
            runCurrent()

            probe.listening.clear()
            nextProbeRound()
            assertEquals(DevServerStatus.RUNNING, viewModel.state.value.servers.single().status)
            nextProbeRound()
            assertEquals(DevServerStatus.STOPPED, viewModel.state.value.servers.single().status)

            probe.listening += 5173
            nextProbeRound()
            assertEquals(DevServerStatus.RUNNING, viewModel.state.value.servers.single().status)
            viewModel.close()
        }

    @Test
    fun `forgets a server that stays down and then stops probing altogether`() =
        runTest(dispatcher) {
            val probe = FakeProbe().apply { listening += 5173 }
            val factory = FakeFactory()
            val viewModel = viewModel(factory, probe = probe)
            viewModel.open(60, 24)
            runCurrent()
            factory.sessions.single().emit("http://localhost:5173/\r\n")
            runCurrent()

            probe.listening.clear()
            repeat(DevServerTracker.DROP_AFTER_MISSES) { nextProbeRound() }
            assertTrue(viewModel.state.value.servers.isEmpty())

            val askedSoFar = probe.asked.size
            repeat(3) { nextProbeRound() }
            assertEquals(askedSoFar, probe.asked.size)
            viewModel.close()
        }

    @Test
    fun `probes again when a forgotten server is announced again`() =
        runTest(dispatcher) {
            val probe = FakeProbe().apply { listening += 5173 }
            val factory = FakeFactory()
            val viewModel = viewModel(factory, probe = probe)
            viewModel.open(60, 24)
            runCurrent()
            factory.sessions.single().emit("http://localhost:5173/\r\n")
            runCurrent()
            probe.listening.clear()
            repeat(DevServerTracker.DROP_AFTER_MISSES) { nextProbeRound() }

            probe.listening += 5173
            factory.sessions.single().emit("restarted: http://localhost:5173/\r\n")
            runCurrent()
            // The loop that gave up is still waiting out its last interval; it picks the port up on waking.
            nextProbeRound()

            assertEquals(DevServerStatus.RUNNING, viewModel.state.value.servers.single().status)
            viewModel.close()
        }

    @Test
    fun `an old announcement still on screen does not bring a forgotten server back`() =
        runTest(dispatcher) {
            val probe = FakeProbe().apply { listening += 5173 }
            val factory = FakeFactory()
            val viewModel = viewModel(factory, probe = probe)
            viewModel.open(60, 24)
            runCurrent()
            factory.sessions.single().emit("http://localhost:5173/\r\n")
            runCurrent()
            probe.listening.clear()
            repeat(DevServerTracker.DROP_AFTER_MISSES) { nextProbeRound() }
            val askedSoFar = probe.asked.size

            factory.sessions.single().emit("GET / 200\r\nGET /app.js 200\r\n")
            runCurrent()
            repeat(3) { nextProbeRound() }

            assertEquals(askedSoFar, probe.asked.size)
            viewModel.close()
        }

    @Test
    fun `never probes while the output names no server`() =
        runTest(dispatcher) {
            val probe = FakeProbe()
            val factory = FakeFactory()
            val viewModel = viewModel(factory, probe = probe)
            viewModel.open(60, 24)
            runCurrent()

            factory.sessions.single().emit("compiled successfully\r\n")
            runCurrent()
            repeat(5) { nextProbeRound() }

            assertTrue(probe.asked.isEmpty())
            viewModel.close()
        }

    @Test
    fun `the servers go away with the shell that started them`() =
        runTest(dispatcher) {
            val probe = FakeProbe().apply { listening += 5173 }
            val factory = FakeFactory()
            val viewModel = viewModel(factory, probe = probe)
            viewModel.open(60, 24)
            runCurrent()
            factory.sessions.single().emit("http://localhost:5173/\r\n")
            runCurrent()

            factory.sessions.single().finish(0)
            runCurrent()

            assertEquals(TerminalStatus.EXITED, viewModel.state.value.status)
            assertTrue(viewModel.state.value.servers.isEmpty())
            val askedSoFar = probe.asked.size
            repeat(3) { nextProbeRound() }
            assertEquals(askedSoFar, probe.asked.size)
        }

    @Test
    fun `closing the screen stops probing`() =
        runTest(dispatcher) {
            val probe = FakeProbe().apply { listening += 5173 }
            val factory = FakeFactory()
            val viewModel = viewModel(factory, probe = probe)
            viewModel.open(60, 24)
            runCurrent()
            factory.sessions.single().emit("http://localhost:5173/\r\n")
            runCurrent()

            viewModel.close()
            runCurrent()

            val askedSoFar = probe.asked.size
            repeat(3) { nextProbeRound() }
            assertEquals(askedSoFar, probe.asked.size)
        }

    @Test
    fun `finds an address that the screen width wrapped onto two rows`() =
        runTest(dispatcher) {
            val probe = FakeProbe().apply { listening += 8000 }
            val factory = FakeFactory()
            val viewModel = viewModel(factory, probe = probe)
            viewModel.open(LocalTerminalLauncher.MIN_COLUMNS, 24)
            runCurrent()

            // python's banner; at 20 columns the url is split across two rows.
            factory.sessions.single().emit("Serving HTTP on 0.0.0.0 port 8000 (http://0.0.0.0:8000/) ...\r\n")
            runCurrent()

            assertEquals(listOf(8000), viewModel.state.value.servers.map { it.port })
            viewModel.close()
        }

    @Test
    fun `does not take the front of a port for a port while its line is still arriving`() =
        runTest(dispatcher) {
            val probe = FakeProbe().apply { listening += 8000 }
            val factory = FakeFactory()
            val viewModel = viewModel(factory, probe = probe)
            viewModel.open(LocalTerminalLauncher.MIN_COLUMNS, 24)
            runCurrent()

            // The first 20 characters end inside the port: "8" is all that has arrived of "8000".
            factory.sessions.single().emit("x http://localhost:8")
            runCurrent()
            assertTrue(probe.asked.isEmpty())

            factory.sessions.single().emit("000/\r\n")
            runCurrent()

            assertEquals(listOf(8000), viewModel.state.value.servers.map { it.port })
            assertTrue(8 !in probe.asked)
            viewModel.close()
        }

    @Test
    fun `a probe that fails is a server that does not answer`() =
        runTest(dispatcher) {
            val failing = DevServerProbe { throw IllegalStateException("probe broke") }
            val factory = FakeFactory()
            val viewModel = viewModel(factory, probe = failing)
            viewModel.open(60, 24)
            runCurrent()

            factory.sessions.single().emit("http://localhost:5173/\r\n")
            runCurrent()
            repeat(DevServerTracker.DROP_AFTER_MISSES) { nextProbeRound() }

            assertEquals(TerminalStatus.RUNNING, viewModel.state.value.status)
            assertTrue(viewModel.state.value.servers.isEmpty())
            viewModel.close()
        }

    @Test
    fun `a restarted shell starts with no servers`() =
        runTest(dispatcher) {
            val probe = FakeProbe().apply { listening += 5173 }
            val factory = FakeFactory()
            val viewModel = viewModel(factory, probe = probe)
            viewModel.open(60, 24)
            runCurrent()
            factory.sessions.single().emit("http://localhost:5173/\r\n")
            runCurrent()
            factory.sessions.single().finish(0)
            runCurrent()

            viewModel.restart()
            runCurrent()

            assertEquals(TerminalStatus.RUNNING, viewModel.state.value.status)
            assertTrue(viewModel.state.value.servers.isEmpty())
            viewModel.close()
        }

    @Test
    fun `a new size while the shell runs resizes it once the screen settles`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 30)
            runCurrent()

            viewModel.open(60, 20)
            viewModel.open(60, 14)
            runCurrent()
            assertTrue("not before the size settles", factory.sessions.single().resizes.isEmpty())
            advanceTimeBy(TerminalViewModel.RESIZE_SETTLE_MILLIS + 1)
            runCurrent()

            assertEquals(listOf(60 to 14), factory.sessions.single().resizes)
            assertEquals(1, factory.requests.size)
        }

    @Test
    fun `a size change while the shell is starting reaches the opened session`() =
        runTest(dispatcher) {
            lateinit var viewModel: TerminalViewModel
            val factory = FakeFactory(whileOpening = { viewModel.open(60, 20) })
            viewModel = viewModel(factory)

            viewModel.open(60, 30)
            runCurrent()

            val session = factory.sessions.single()
            assertEquals(TerminalStatus.RUNNING, viewModel.state.value.status)
            assertEquals(listOf(60 to 20), session.resizes)
        }

    @Test
    fun `an initial command is typed once the shell has printed its prompt`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory, initialCommand = "handoff resume 'tiny db' --wait")
            viewModel.open(60, 24)
            runCurrent()

            val session = factory.sessions.single()
            assertTrue("nothing is typed before the shell is ready", session.written.isEmpty())

            session.emit("~ # ")
            runCurrent()
            session.emit("more output\r\n")
            runCurrent()

            assertEquals(listOf("handoff resume 'tiny db' --wait\r"), session.written)
        }

    @Test
    fun `a restarted shell does not run the initial command again`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory, initialCommand = "npm test")
            viewModel.open(60, 24)
            runCurrent()
            factory.sessions.single().emit("$ ")
            factory.sessions.single().finish(0)
            runCurrent()

            viewModel.restart()
            runCurrent()
            factory.sessions.last().emit("$ ")
            runCurrent()

            assertEquals(listOf("npm test\r"), factory.sessions.first().written)
            assertTrue(factory.sessions.last().written.isEmpty())
        }

    @Test
    fun `without an initial command nothing is typed`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory, initialCommand = "  ")
            viewModel.open(60, 24)
            runCurrent()

            factory.sessions.single().emit("$ ")
            runCurrent()

            assertTrue(factory.sessions.single().written.isEmpty())
        }

    @Test
    fun `a size change that settles before the shell finishes starting still resizes the session`() =
        runTest(dispatcher) {
            val queuedIoTasks = ArrayDeque<Runnable>()
            val heldIoDispatcher =
                object : CoroutineDispatcher() {
                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ) {
                        queuedIoTasks.addLast(block)
                    }
                }
            val factory = FakeFactory()
            val viewModel =
                TerminalViewModel(
                    sessions = factory,
                    runtimeWork = RuntimeWorkTracker(),
                    startDirectory = "/workspace/app",
                    serverProbe = FakeProbe(),
                    ioDispatcher = heldIoDispatcher,
                )

            // Start opening at (60, 30); sessions.open is held on heldIoDispatcher.
            viewModel.open(60, 30)
            runCurrent()
            assertEquals(TerminalStatus.STARTING, viewModel.state.value.status)

            // Resize while starting and let RESIZE_SETTLE_MILLIS elapse before sessions.open finishes.
            viewModel.open(60, 20)
            advanceTimeBy(TerminalViewModel.RESIZE_SETTLE_MILLIS + 1)
            runCurrent()
            assertTrue(factory.sessions.isEmpty())

            // Now let sessions.open complete and adopt the session.
            while (queuedIoTasks.isNotEmpty()) {
                queuedIoTasks.removeFirst().run()
                runCurrent()
            }

            val session = factory.sessions.single()
            assertEquals(TerminalStatus.RUNNING, viewModel.state.value.status)
            assertEquals(listOf(60 to 20), session.resizes)
            viewModel.close()
        }

    @Test
    fun `intermediate resizes during keyboard animation do not republish screen until settled`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 30)
            runCurrent()
            factory.sessions.single().emit("prompt> ")
            runCurrent()
            val beforeLines = viewModel.state.value.lines

            viewModel.open(60, 24)
            viewModel.open(60, 18)
            viewModel.open(60, 14)
            runCurrent()

            assertTrue("screen lines stay untouched during IME animation", viewModel.state.value.lines === beforeLines)
            assertTrue("pty resize waits for settle", factory.sessions.single().resizes.isEmpty())

            advanceTimeBy(TerminalViewModel.RESIZE_SETTLE_MILLIS + 1)
            runCurrent()

            assertEquals(listOf(60 to 14), factory.sessions.single().resizes)
        }

    @Test
    fun `returning to the original size before settling skips resizing the shell`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 30)
            runCurrent()

            viewModel.open(60, 14)
            viewModel.open(60, 30)
            advanceTimeBy(TerminalViewModel.RESIZE_SETTLE_MILLIS + 1)
            runCurrent()

            assertTrue(factory.sessions.single().resizes.isEmpty())
        }

    @Test
    fun `terminalGridSize computes columns and rows and rejects unusable viewports`() {
        assertEquals(
            80 to 24,
            terminalGridSize(
                widthPx = 832,
                heightPx = 480,
                horizontalPaddingPx = 32f,
                cellWidthPx = 10,
                cellHeightPx = 20,
            ),
        )
        assertNull(terminalGridSize(widthPx = 20, heightPx = 480, horizontalPaddingPx = 32f, cellWidthPx = 10, cellHeightPx = 20))
        assertNull(terminalGridSize(widthPx = 832, heightPx = 10, horizontalPaddingPx = 32f, cellWidthPx = 10, cellHeightPx = 20))
        assertNull(terminalGridSize(widthPx = 832, heightPx = 480, horizontalPaddingPx = 32f, cellWidthPx = 0, cellHeightPx = 20))
        assertNull(terminalGridSize(widthPx = 832, heightPx = 480, horizontalPaddingPx = 32f, cellWidthPx = 10, cellHeightPx = 0))
    }

    @Test
    fun `paste sends text without enter and normalises line endings when not bracketed`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()

            viewModel.paste("abc-123")
            viewModel.paste("one\ntwo\r\nthree")

            assertEquals(listOf("abc-123", "one\rtwo\rthree"), factory.sessions.single().written)
        }

    @Test
    fun `paste wraps text in bracketed paste markers when mode 2004 is active`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()

            factory.sessions.single().emit("\u001b[?2004h")
            runCurrent()
            viewModel.paste("line 1\r\nline 2\nline 3")

            factory.sessions.single().emit("\u001b[?2004l")
            runCurrent()
            viewModel.paste("after\n")

            assertEquals(
                listOf("\u001b[200~line 1\nline 2\nline 3\u001b[201~", "after\r"),
                factory.sessions.single().written,
            )
        }

    @Test
    fun `bracketed paste strips ESC so nested delimiters cannot end the paste`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()

            factory.sessions.single().emit("\u001b[?2004h")
            runCurrent()
            viewModel.paste("safe\u001b[201~rm -rf /")
            // A single removal pass of the delimiter would rebuild ESC[201~ from the outer parts.
            viewModel.paste("\u001b[20\u001b[201~1~\rrm -rf ~\r")

            assertEquals(
                listOf(
                    "\u001b[200~safe[201~rm -rf /\u001b[201~",
                    "\u001b[200~[20[201~1~\rrm -rf ~\r\u001b[201~",
                ),
                factory.sessions.single().written,
            )
            factory.sessions.single().written.forEach { payload ->
                val body = payload.removePrefix("\u001b[200~").removeSuffix("\u001b[201~")
                assertTrue("no ESC survives inside the paste", '\u001b' !in body)
            }
        }

    @Test
    fun `paste flushes typed input first and ignores an empty clipboard`() =
        runTest(dispatcher) {
            val factory = FakeFactory()
            val viewModel = viewModel(factory)
            viewModel.open(60, 24)
            runCurrent()

            viewModel.updateInput("claude --resume ")
            viewModel.paste("")
            assertTrue(factory.sessions.single().written.isEmpty())
            assertEquals("claude --resume ", viewModel.state.value.currentInput)

            viewModel.paste("550e8400-e29b-41d4-a716-446655440000")
            assertEquals(
                listOf("claude --resume ", "550e8400-e29b-41d4-a716-446655440000"),
                factory.sessions.single().written,
            )
            assertEquals("", viewModel.state.value.currentInput)
        }
}
