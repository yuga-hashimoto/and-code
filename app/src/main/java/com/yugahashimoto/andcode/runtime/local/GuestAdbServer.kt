package com.yugahashimoto.andcode.runtime.local

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** What [AdbConnectionManager] needs from the app's own adb server. */
interface AppAdbServer {
    /** The device did not answer: drop the server, and the possibly dead connection it holds. */
    fun onLinkFailed()

    /** The device answered: bring the server back if [onLinkFailed] dropped it. Does not block. */
    fun onLinkOk()
}

/** Starts the long-lived guest process. A seam so tests do not need proot. */
fun interface GuestAdbProcessLauncher {
    /** Calls [onStarted] with the process before a runtime write can begin, then returns. */
    @Throws(IOException::class)
    fun launch(
        commandText: String,
        onStarted: (Process) -> Unit,
    )
}

/**
 * Guest path of the server's socket. Short on purpose: its host path has to fit the 108 bytes of a
 * Unix socket address.
 */
internal const val GUEST_ADB_SOCKET_PATH = "/root/.adb.sock"

private const val GUEST_ADB_SOCKET_ENV = "ADB_SERVER_SOCKET=localfilesystem:$GUEST_ADB_SOCKET_PATH"

/** The guest shell command that runs the adb server in the foreground, so its proot owns it. */
internal const val GUEST_ADB_SERVER_COMMAND = "$GUEST_ADB_SOCKET_ENV exec adb server nodaemon"

/**
 * One long-lived adb server in the guest, held while wireless ADB is connected.
 *
 * Why: every ADB tool call runs in its own proot with `--kill-on-exit`, so the adb server it starts
 * dies with it and the next call starts another. Measured on a Galaxy F41 (#695), starting the
 * server costs about 3.5 s, while a command against a running server costs about 0.25 s. With this
 * server up, the `adb connect` that [com.yugahashimoto.andcode.feature.androidcontrol.AndroidControlBridge]
 * puts before every command answers "already connected" at once. Nothing else changes: if this
 * server is down, each command starts its own server exactly as before, so it is an optimisation and
 * never a dependency.
 *
 * Why a Unix socket and not adb's usual TCP port: an adb server does not authenticate its clients,
 * and on Android every app can reach `127.0.0.1:5037`. A server that stays up there would let any
 * installed app run commands as `shell` for as long as wireless debugging is connected. The socket
 * is a file in this app's private storage, which other apps cannot open. It also keeps this server
 * apart from the one a user or an agent runs in the guest terminal on the default port. Guest
 * commands reach it through [useServer], and [AdbServerClient] talks to it directly inside
 * [whileRunning].
 *
 * It holds no [com.yugahashimoto.andcode.core.runtime.RuntimeWorkTracker] lease, so an idle server
 * does not keep the device awake, and it never holds the runtime's read side beyond launching the
 * process ([LocalRuntimeCommandRunner.startBackground]), so a runtime update or rootfs rebuild is
 * never blocked by it. Instead it is a [RuntimeWriteListener]: it is stopped before any such write
 * and started again afterwards. It is also stopped when ADB leaves [AdbConnectionState.Connected],
 * and while the periodic check cannot reach the device ([onLinkFailed]), so a connection that died
 * inside it is not kept.
 *
 * An unexpected exit is restarted after 1 s, then 5 s. After [MAX_FAILURES] consecutive
 * failures it stays stopped (logged once) until the next [onConnected] or runtime write, and
 * the per-command path carries on alone.
 *
 * [ensureRunning] blocks for up to about 7 s while it waits for the server's socket; call it off the
 * main thread.
 */
class GuestAdbServer(
    private val launcher: GuestAdbProcessLauncher,
    private val logFile: File,
    private val socketOpen: () -> Boolean,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val spawn: (Runnable) -> Unit = { task -> Thread(task, "guest-adb-server").apply { isDaemon = true }.start() },
    private val writePending: () -> Boolean = { false },
    /** Must end the guest's processes too: signalling PRoot alone orphans them, see [killProcessTree]. */
    private val killTree: (Process) -> Unit = ::killProcessTree,
    /** Runs its argument while no guest command is running, see [LocalRuntimeCommandRunner.whileIdle]. */
    private val whileIdle: (() -> Unit) -> Unit = { it() },
) : RuntimeWriteListener, AppAdbServer {
    private val lock = Any()
    private val generation = AtomicInteger()

    /** Held for reading by [whileRunning], and for writing by a stop that has to wait for it. */
    private val directUse = ReentrantReadWriteLock()

    @Volatile
    private var process: Process? = null

    /** Written under lock, and only by the current generation. */
    @Volatile
    private var ready = false

    // The four below are guarded by lock.
    private var supervising = false
    private var failures = 0
    private var gaveUp = false
    private var wanted = false

    /** True while a server this class started is alive and answered on its socket. */
    val isRunning: Boolean get() = ready && process?.isAlive == true

    /**
     * [command] pointed at this server while it is up, and unchanged otherwise, so the command then
     * starts a server of its own on adb's default port as it did before this class existed. Without
     * the check, a command that ran while this server was starting would bind the same socket and
     * leave this server running but unreachable.
     *
     * Call it as [LocalRuntimeCommandRunner.runShell]'s `prepareCommand`, so that no server can be
     * started between the check and the command.
     */
    fun useServer(command: String): String = if (isRunning) "export $GUEST_ADB_SOCKET_ENV; $command" else command

    /** What [block] returns while this server is up, null when it is down. The server is not stopped until it returns. */
    internal fun <T> whileRunning(block: () -> T?): T? = directUse.read { if (isRunning) block() else null }

    private fun stopWhenUnused(reason: String) = directUse.write { stop(reason) }

    /** Wireless ADB connected: allow the server again after a give-up, and start it. */
    fun onConnected(): Boolean {
        synchronized(lock) {
            wanted = true
            gaveUp = false
            failures = 0
        }
        return ensureRunning()
    }

    /** Wireless ADB left Connected: stop the server, once running commands are done, and stay stopped. */
    fun onDisconnected(reason: String) {
        synchronized(lock) { wanted = false }
        whileIdle { stopWhenUnused(reason) }
    }

    override fun onLinkFailed() = whileIdle { stopWhenUnused("the device did not answer") }

    override fun onLinkOk() = resume()

    /** Starts the server in the background if it is still wanted by the time the start happens. */
    private fun resume() {
        if (!isRunning) spawn { startServer(onlyIfWanted = true) }
    }

    /**
     * Cheap and idempotent: a no-op while a server is alive or being restarted, or after giving up.
     * Returns whether the server is up and answering when it returns.
     */
    fun ensureRunning(): Boolean = startServer(onlyIfWanted = false)

    private fun startServer(onlyIfWanted: Boolean): Boolean {
        val first = CompletableFuture<Boolean>()
        val gen: Int
        synchronized(lock) {
            if (supervising) return isRunning
            val unwanted = onlyIfWanted && !wanted
            if (gaveUp || unwanted || writePending()) return false
            supervising = true
            gen = generation.incrementAndGet()
        }
        spawn { supervise(gen, first) }
        return runCatching { first.get(FIRST_START_WAIT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }

    /** Destroys the server (if any) and waits briefly for it to go. Safe to call at any time. */
    fun stop(reason: String) {
        val victim: Process?
        synchronized(lock) {
            generation.incrementAndGet()
            supervising = false
            ready = false
            victim = process
            process = null
        }
        if (victim == null) return
        Log.i(TAG, "Stopping the guest adb server: $reason")
        destroy(victim)
    }

    override fun beforeWrite() = stopWhenUnused("runtime write")

    override fun afterWrite() {
        // The write may have repaired what made the server fail.
        synchronized(lock) {
            gaveUp = false
            failures = 0
        }
        resume()
    }

    private fun supervise(
        gen: Int,
        first: CompletableFuture<Boolean>,
    ) {
        var attempt = start(gen)
        first.complete(attempt != null)
        var startedAt = clock()
        while (true) {
            if (attempt != null) {
                attempt.waitFor()
                if (stale(gen)) return
                if (clock() - startedAt >= STABLE_MS) synchronized(lock) { failures = 0 }
                synchronized(lock) { if (!stale(gen)) ready = false }
            }
            val count =
                synchronized(lock) {
                    if (stale(gen)) return
                    failures += 1
                    if (failures >= MAX_FAILURES) {
                        gaveUp = true
                        supervising = false
                    }
                    failures
                }
            if (count >= MAX_FAILURES) {
                Log.w(TAG, "The guest adb server keeps failing; giving up until ADB reconnects")
                return
            }
            sleep(BACKOFF_MS[count - 1])
            if (stale(gen) || writePending()) return endSupervision(gen)
            attempt = start(gen)
            startedAt = clock()
        }
    }

    private fun endSupervision(gen: Int) {
        synchronized(lock) { if (!stale(gen)) supervising = false }
    }

    private fun stale(gen: Int) = generation.get() != gen

    /** Launches the process and waits for its socket. Returns null, with the process destroyed, on failure. */
    private fun start(gen: Int): Process? {
        var started: Process? = null
        try {
            launcher.launch(GUEST_ADB_SERVER_COMMAND) { if (register(it, gen)) started = it else destroy(it) }
        } catch (error: IOException) {
            Log.w(TAG, "Could not start the guest adb server", error)
        }
        val launched = started ?: return null
        drainToLog(launched)
        if (!awaitReady(launched, gen)) {
            Log.w(TAG, "The guest adb server did not open its socket in time")
            synchronized(lock) { if (process === launched) process = null }
            destroy(launched)
            return null
        }
        // A stop() since the last poll has already destroyed the process; do not claim it is up.
        val current =
            synchronized(lock) {
                val stillCurrent = !stale(gen)
                if (stillCurrent) ready = true
                stillCurrent
            }
        if (current) Log.i(TAG, "Guest adb server started")
        return launched.takeIf { current }
    }

    /** Makes [launched] the process that [stop] ends, unless a stop has already overtaken this start. */
    private fun register(
        launched: Process,
        gen: Int,
    ): Boolean =
        synchronized(lock) {
            val current = !stale(gen)
            if (current) {
                process = launched
                ready = false
            }
            current
        }

    private fun awaitReady(
        launched: Process,
        gen: Int,
    ): Boolean {
        repeat(READY_POLLS) {
            if (stale(gen) || !launched.isAlive) return false
            if (socketOpen()) return true
            sleep(READY_POLL_MS)
        }
        return !stale(gen) && launched.isAlive && socketOpen()
    }

    private fun destroy(victim: Process) {
        // The tree first: once PRoot is gone its children can no longer be found from it.
        // Only while it is alive: the PID of a process that has ended may belong to something else.
        if (victim.isAlive) runCatching { killTree(victim) }
        victim.destroy()
        if (!victim.waitFor(STOP_WAIT_MS, TimeUnit.MILLISECONDS)) {
            victim.destroyForcibly()
            victim.waitFor(STOP_WAIT_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** Keeps the pipe drained and copies up to [MAX_LOG_BYTES] of it to [logFile], truncated per start. */
    private fun drainToLog(launched: Process) {
        spawn {
            runCatching {
                logFile.parentFile?.mkdirs()
                logFile.outputStream().use { log -> copyCapped(launched.inputStream.buffered(), log) }
            }
        }
    }

    private fun copyCapped(
        input: java.io.InputStream,
        log: OutputStream,
    ) {
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var written = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return
            val room = (MAX_LOG_BYTES - written).coerceAtMost(read.toLong()).toInt()
            if (room > 0) {
                log.write(buffer, 0, room)
                log.flush()
                written += room
            }
        }
    }

    /**
     * Follows [adbState]: the server runs while ADB is connected. That is the only condition on
     * purpose. A connection needs the guest environment, whichever agents it was set up with, while
     * `LocalRuntimeStatus.Ready` is only reported for one that has OpenCode.
     */
    fun attach(
        scope: CoroutineScope,
        adbState: Flow<AdbConnectionState>,
    ) {
        scope.launch(Dispatchers.IO) {
            adbState
                .map { it is AdbConnectionState.Connected }
                .distinctUntilChanged()
                .collect { connected -> if (connected) onConnected() else onDisconnected("ADB is not connected") }
        }
    }

    companion object {
        private const val TAG = "GuestAdbServer"
        internal const val MAX_FAILURES = 3
        internal val BACKOFF_MS = longArrayOf(1_000L, 5_000L)
        private const val READY_POLLS = 50
        private const val READY_POLL_MS = 100L
        private const val FIRST_START_WAIT_MS = 7_000L
        private const val STOP_WAIT_MS = 1_000L
        private const val STABLE_MS = 60_000L
        private const val MAX_LOG_BYTES = 64L * 1024
        private const val COPY_BUFFER_BYTES = 4096
    }
}

/** Whether something accepts connections on the Unix socket at host path [socket]. No adb involved. */
private fun unixSocketOpen(socket: File): Boolean =
    try {
        connectToAdbServer(socket).close()
        true
    } catch (_: IOException) {
        false
    }

/** Host path of the server's socket. */
internal fun guestAdbSocket(runtimeDirectory: File) = File(runtimeDirectory, "environment/rootfs$GUEST_ADB_SOCKET_PATH")

/** Builds the app's [GuestAdbServer], wires it to the runtime and starts following [adbState]. */
fun createGuestAdbServer(
    scope: CoroutineScope,
    runtimeDirectory: File,
    commandRunner: LocalRuntimeCommandRunner,
    adbState: Flow<AdbConnectionState>,
): GuestAdbServer {
    val coordinator = commandRunner.accessCoordinator
    val server =
        GuestAdbServer(
            launcher = commandRunner::startBackground,
            logFile = File(File(runtimeDirectory, "logs"), "guest-adb-server.log"),
            socketOpen = { unixSocketOpen(guestAdbSocket(runtimeDirectory)) },
            writePending = { coordinator.writePending },
            whileIdle = commandRunner::whileIdle,
        )
    coordinator.addWriteListener(server)
    server.attach(scope, adbState)
    return server
}
