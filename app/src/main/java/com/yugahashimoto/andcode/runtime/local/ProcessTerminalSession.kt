package com.yugahashimoto.andcode.runtime.local

import android.system.Os
import android.system.OsConstants
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A [TerminalSession] over a started [process]. Output and error are expected to be merged by the
 * caller (`redirectErrorStream`), which is also what a pty does.
 *
 * @param killTree ends [process] and everything it started; see [killProcessTree] for why signalling
 *   the root alone is not enough for a PRoot guest
 */
class ProcessTerminalSession(
    private val process: Process,
    private val killTree: (Process) -> Unit = ::killProcessTree,
    private val resizePipe: File? = null,
    private val writeResize: (File, String) -> Unit = ::writeToPipe,
    private val resizeRetryIntervalMillis: Long = RESIZE_RETRY_INTERVAL_MILLIS,
    private val resizeRetryTimeoutMillis: Long = RESIZE_RETRY_TIMEOUT_MILLIS,
    private val onClose: (() -> Unit)? = null,
) : TerminalSession {
    private val mutableExitCode = MutableStateFlow<Int?>(null)
    override val exitCode: StateFlow<Int?> = mutableExitCode.asStateFlow()

    private val closed = AtomicBoolean(false)

    /**
     * One thread for all input: a write blocks when the shell is not reading (a long `sleep`, a
     * paste larger than the pipe), and it must not stall the UI or reorder what was typed.
     */
    private val input =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "terminal-input").apply { isDaemon = true }
        }

    /** Resize delivery waits here, not on [input], so a retry never holds up typing. */
    private val resizes =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "terminal-resize").apply { isDaemon = true }
        }

    /** Guarded by [resizeLock]: the size the helper has not accepted yet, and its retry. */
    private val resizeLock = Any()
    private var pendingResize: String? = null
    private var resizeTask: ScheduledFuture<*>? = null
    private var resizeDeadlineNanos = 0L
    private var resizeFailure: Exception? = null

    init {
        Thread(
            {
                mutableExitCode.value = runCatching { process.waitFor() }.getOrDefault(EXIT_UNKNOWN)
                input.shutdown()
                synchronized(resizeLock) {
                    pendingResize = null
                    resizeTask?.cancel(false)
                    resizeTask = null
                }
                resizes.shutdownNow()
            },
            "terminal-exit",
        ).apply {
            isDaemon = true
            start()
        }
    }

    override val isAlive: Boolean get() = process.isAlive

    override val output: Flow<String> =
        flow {
            val reader = InputStreamReader(process.inputStream, Charsets.UTF_8)
            val buffer = CharArray(READ_CHUNK)
            try {
                while (true) {
                    val read = reader.read(buffer)
                    if (read < 0) break
                    val batch = StringBuilder(read).append(buffer, 0, read)
                    // Hand over what is already waiting in one piece, so a burst of output costs one
                    // screen update instead of one per read.
                    while (batch.length < MAX_BATCH && reader.ready()) {
                        val more = reader.read(buffer)
                        if (more < 0) break
                        batch.append(buffer, 0, more)
                    }
                    emit(batch.toString())
                }
            } catch (_: IOException) {
                // Closing the session destroys the process, which surfaces here as a failed read:
                // that is the end of the output, not an error worth reporting.
            }
        }.flowOn(Dispatchers.IO)

    override fun write(text: String) {
        if (closed.get()) return
        val bytes = text.toByteArray(Charsets.UTF_8)
        try {
            input.execute {
                try {
                    process.outputStream.apply {
                        write(bytes)
                        flush()
                    }
                } catch (_: IOException) {
                    // The shell has already gone: nothing is left to receive this input.
                }
            }
        } catch (_: RejectedExecutionException) {
            // Raced with the shell exiting; same as above.
        }
    }

    override fun resize(
        columns: Int,
        rows: Int,
    ) {
        val pipe = resizePipe ?: return
        synchronized(resizeLock) {
            if (closed.get()) return
            pendingResize = "$rows $columns\n"
            // Every new size gets the whole retry window to arrive in.
            resizeDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(resizeRetryTimeoutMillis)
            // A retry that is already waiting reads the newest size when it runs.
            if (resizeTask != null) return
            resizeFailure = null
            scheduleResize(pipe, delayMillis = 0)
        }
    }

    /**
     * Sends whichever size is current. Until the helper has created and opened its pipe, the write
     * fails with ENOENT or ENXIO; PRoot can still be starting, so it is worth another try. The
     * latest size wins: a resize that arrived while one was being written replaces the pending one.
     */
    private fun attemptResize(pipe: File) {
        val line =
            synchronized(resizeLock) {
                if (closed.get()) {
                    pendingResize = null
                    resizeTask = null
                    return
                }
                pendingResize ?: run {
                    resizeTask = null
                    return
                }
            }
        val failure =
            try {
                writeResize(pipe, line)
                null
            } catch (e: Exception) {
                e
            }
        synchronized(resizeLock) {
            if (closed.get()) {
                pendingResize = null
                resizeTask = null
                return
            }
            if (failure == null) {
                resizeFailure = null
                if (pendingResize == line) pendingResize = null
                if (pendingResize == null) {
                    resizeTask = null
                } else {
                    scheduleRetry(pipe)
                }
            } else {
                resizeFailure = failure
                scheduleRetry(pipe)
            }
        }
    }

    private fun scheduleRetry(pipe: File) {
        if (System.nanoTime() >= resizeDeadlineNanos) {
            pendingResize = null
            resizeTask = null
            Log.w(TAG, "Could not resize the terminal", resizeFailure)
            return
        }
        scheduleResize(pipe, resizeRetryIntervalMillis)
    }

    private fun scheduleResize(
        pipe: File,
        delayMillis: Long,
    ) {
        resizeTask =
            try {
                resizes.schedule({ attemptResize(pipe) }, delayMillis, TimeUnit.MILLISECONDS)
            } catch (_: RejectedExecutionException) {
                pendingResize = null
                null
            }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(resizeLock) {
            pendingResize = null
            resizeTask?.cancel(false)
            resizeTask = null
        }
        input.shutdownNow()
        resizes.shutdownNow()
        onClose?.invoke()
        // Walking /proc and signalling the tree blocks, and close() is called from the UI thread.
        Thread(
            {
                try {
                    // A shell that ended on its own has been reaped, its pid may already belong to
                    // something else, and its children are no longer found by walking from it.
                    if (process.isAlive) killTree(process)
                } catch (e: RuntimeException) {
                    Log.w(TAG, "Could not end the shell's process tree", e)
                } finally {
                    // Whatever the tree walk managed, the root must not outlive the session.
                    process.destroyForcibly()
                    resizePipe?.delete()
                }
            },
            "terminal-close",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private companion object {
        const val TAG = "ProcessTerminalSession"
        const val READ_CHUNK = 4_096
        const val MAX_BATCH = 64 * 1024
        const val EXIT_UNKNOWN = -1

        /** How often to retry a resize while the sandbox helper is still starting. */
        const val RESIZE_RETRY_INTERVAL_MILLIS = 250L

        /** PRoot can start slowly on a phone; after this long the helper is not coming. */
        const val RESIZE_RETRY_TIMEOUT_MILLIS = 15_000L
    }
}

/**
 * Writes [line] to the named pipe at [pipe] without waiting for a reader: opening a pipe for
 * writing would otherwise block until one appears, which it never does once the helper is gone.
 *
 * The workspace is writable from inside the sandbox, so the path may have been replaced: a link is
 * not followed, and nothing but a pipe is written to.
 */
private fun writeToPipe(
    pipe: File,
    line: String,
) {
    val fd = Os.open(pipe.path, OsConstants.O_WRONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW, 0)
    try {
        if (!OsConstants.S_ISFIFO(Os.fstat(fd).st_mode)) throw IOException("${pipe.name} is not a pipe")
        val bytes = line.toByteArray(Charsets.UTF_8)
        Os.write(fd, bytes, 0, bytes.size)
    } finally {
        Os.close(fd)
    }
}
