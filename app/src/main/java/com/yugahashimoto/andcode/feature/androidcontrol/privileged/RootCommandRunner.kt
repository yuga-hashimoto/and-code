package com.yugahashimoto.andcode.feature.androidcontrol.privileged

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Injectable runner for executing one-shot root commands outside PRoot.
 * Unit tests replace this with a fake to avoid touching `/system/bin/su`.
 */
fun interface RootCommandRunner {
    fun run(
        command: String,
        workingDirectory: File,
        timeoutMs: Long,
        maxOutputBytes: Int,
    ): PrivilegedExecResult
}

/**
 * Pure file check for `/system/bin/su` — MUST NOT execute the binary.
 */
fun interface SuBinaryInspector {
    fun inspect(): SuBinaryStatus
}

class FileSuBinaryInspector(
    private val suPath: String = DEFAULT_SU_PATH,
) : SuBinaryInspector {
    override fun inspect(): SuBinaryStatus {
        val file = File(suPath)
        val exists = file.exists() && file.isFile
        val executable = exists && file.canExecute()
        return SuBinaryStatus(path = suPath, exists = exists, executable = executable)
    }

    companion object {
        const val DEFAULT_SU_PATH = "/system/bin/su"
    }
}

/**
 * Runs a single command natively inside the AndCode app process via
 * `ProcessBuilder("/system/bin/su", "-c", command)`, bypassing PRoot completely.
 *
 * - One-shot only (stdin is closed immediately).
 * - Runs with `cwd = workingDirectory`.
 * - Enforces [timeoutMs] by calling `destroyForcibly()` when exceeded.
 * - Caps combined stdout + stderr at [maxOutputBytes] (default 64 KiB) while continuing to drain
 *   both streams so the child never deadlocks on a full OS pipe buffer.
 */
class NativeRootCommandRunner(
    private val suPath: String = FileSuBinaryInspector.DEFAULT_SU_PATH,
    private val nanoClock: () -> Long = System::nanoTime,
) : RootCommandRunner {
    override fun run(
        command: String,
        workingDirectory: File,
        timeoutMs: Long,
        maxOutputBytes: Int,
    ): PrivilegedExecResult {
        val startedNanos = nanoClock()
        val builder = ProcessBuilder(suPath, "-c", command)
        if (workingDirectory.isDirectory) {
            builder.directory(workingDirectory)
        }
        val process = builder.start()
        // One-shot non-interactive command: close stdin immediately so programs never block on read.
        runCatching { process.outputStream.close() }

        val remainingBudget = AtomicInteger(maxOutputBytes.coerceAtLeast(0))
        val truncated = AtomicBoolean(false)
        val stdoutBuffer = ByteArrayOutputStream()
        val stderrBuffer = ByteArrayOutputStream()

        val stdoutThread = startDrainThread("andcode-su-stdout", process.inputStream, stdoutBuffer, remainingBudget, truncated)
        val stderrThread = startDrainThread("andcode-su-stderr", process.errorStream, stderrBuffer, remainingBudget, truncated)

        val finished = process.waitFor(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            runCatching { process.waitFor(FORCE_KILL_WAIT_MS, TimeUnit.MILLISECONDS) }
        }
        runCatching { stdoutThread.join(STREAM_JOIN_TIMEOUT_MS) }
        runCatching { stderrThread.join(STREAM_JOIN_TIMEOUT_MS) }

        val durationMs = ((nanoClock() - startedNanos) / NANOS_PER_MILLI).coerceAtLeast(0L)
        val stdout = PrivilegedCommandPolicy.truncateUtf8Bytes(stdoutBuffer.toByteArray(), stdoutBuffer.size())
        val stderr = PrivilegedCommandPolicy.truncateUtf8Bytes(stderrBuffer.toByteArray(), stderrBuffer.size())
        val exitCode = if (finished) process.exitValue() else -1

        return PrivilegedExecResult(
            source = PrivilegedExecSource.SU,
            exitCode = exitCode,
            stdout = stdout,
            stderr = stderr,
            timedOut = !finished,
            truncated = truncated.get(),
            durationMs = durationMs,
        )
    }

    private fun startDrainThread(
        name: String,
        stream: InputStream,
        destination: ByteArrayOutputStream,
        remainingBudget: AtomicInteger,
        truncated: AtomicBoolean,
    ): Thread =
        Thread(
            {
                val chunk = ByteArray(READ_BUFFER_BYTES)
                runCatching {
                    stream.use { input ->
                        while (true) {
                            val read = input.read(chunk)
                            if (read <= 0) break
                            val toKeep = claimBudget(remainingBudget, read)
                            if (toKeep > 0) {
                                destination.write(chunk, 0, toKeep)
                            }
                            if (toKeep < read) {
                                truncated.set(true)
                            }
                        }
                    }
                }
            },
            name,
        ).apply {
            isDaemon = true
            start()
        }

    private fun claimBudget(
        remainingBudget: AtomicInteger,
        requested: Int,
    ): Int {
        while (true) {
            val current = remainingBudget.get()
            if (current <= 0) return 0
            val grant = minOf(current, requested)
            if (remainingBudget.compareAndSet(current, current - grant)) {
                return grant
            }
        }
    }

    private companion object {
        const val READ_BUFFER_BYTES = 4096
        const val FORCE_KILL_WAIT_MS = 1_000L
        const val STREAM_JOIN_TIMEOUT_MS = 1_000L
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
