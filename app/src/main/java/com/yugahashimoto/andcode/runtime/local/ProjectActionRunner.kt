package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** How a project action run ended. */
sealed interface ProjectActionOutcome {
    data class Exited(val exitCode: Int) : ProjectActionOutcome

    /** Still running after the runner's timeout, and killed. */
    data object TimedOut : ProjectActionOutcome

    data object NotInstalled : ProjectActionOutcome

    data class StartFailed(val detail: String?) : ProjectActionOutcome
}

data class ProjectActionResult(
    val outcome: ProjectActionOutcome,
    /** The end of what the command printed, at most the runner's cap. */
    val output: String,
    /** True when earlier output was dropped to stay under the cap. */
    val truncated: Boolean,
)

/**
 * Runs a project action (issue #469) non-interactively in the project's folder and streams its output.
 *
 * A sibling of [LocalRuntimeCommandRunner] rather than an extension of it: that one serves quick
 * diagnostics, from `/root`, synchronized, for 15 seconds, keeping 4000 characters, and its callers
 * depend on exactly that. An action is a build or a test suite: it needs the workspace bound and its
 * own directory, minutes rather than seconds, output while it runs, a way to stop it, and enough of
 * the log to find the failing test.
 *
 * Stopping is cancelling the coroutine that called [run]: the process tree is killed and the call
 * throws [CancellationException]. PRoot's `--kill-on-exit` does not help here: it cleans up only when
 * PRoot exits on its own, not when it is killed, so a stop or timeout kills every guest process under
 * PRoot (see [killProcessTree]); otherwise a stopped `sleep 120` kept running after "Stopped".
 */
@Suppress("LongParameterList") // All but the first two have defaults; most are seams for JVM tests.
class ProjectActionRunner(
    private val runtimeDirectory: File,
    private val installedRuntimeProvider: () -> LocalRuntimeInstaller.InstalledRuntime?,
    private val accessCoordinator: LocalRuntimeAccessCoordinator = LocalRuntimeAccessCoordinator(),
    private val githubToken: () -> String? = { null },
    /**
     * Runs before each command starts, inside the runtime: the app writes the saved GitHub token
     * into the sandbox's Git setup here, as an OpenCode launch does, so `git pull` and `git push`
     * work without OpenCode having run first. A failure here does not stop the command.
     */
    private val beforeStart: (LocalRuntimeInstaller.InstalledRuntime) -> Unit = {},
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val maxOutputCharacters: Int = DEFAULT_MAX_OUTPUT_CHARACTERS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Ends the PRoot process and every guest process under it; replaced in JVM tests. */
    private val killTree: (Process) -> Unit = ::killProcessTree,
    /** Overridable so a JVM test can supply a fake [Process] instead of a real guest command. */
    private val processStarter: (command: List<String>, environment: Map<String, String>) -> Process = { command, environment ->
        ProcessBuilder(command)
            .redirectErrorStream(true)
            .apply {
                environment().clear()
                environment().putAll(environment)
            }
            .start()
    },
) {
    init {
        require(timeoutMillis > 0)
        require(maxOutputCharacters > 0)
    }

    /**
     * Runs [commandText] in [directory] (a path in the sandbox) and returns once it has ended.
     * [onOutput] receives the kept output so far, after every chunk the command prints; it is called
     * from a background thread.
     */
    suspend fun run(
        commandText: String,
        directory: String,
        onOutput: (String) -> Unit = {},
    ): ProjectActionResult =
        withContext(ioDispatcher) {
            val output = CappedOutput(maxOutputCharacters)
            // Held only while the process is spawned, like the terminal: a run can take minutes, and
            // the lock is fair, so keeping it would make a runtime update wait for the build.
            val started =
                try {
                    accessCoordinator.read {
                        installedRuntimeProvider()?.let { runtime ->
                            runCatching { beforeStart(runtime) }
                            processStarter(guestCommand(runtime, commandText, directory), guestEnvironment(runtime))
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withContext ProjectActionResult(ProjectActionOutcome.StartFailed(e.message), "", false)
                }
            val process = started ?: return@withContext ProjectActionResult(ProjectActionOutcome.NotInstalled, "", false)
            // A plain thread, not a child coroutine: a blocked read cannot be cancelled, and a stop
            // must not wait for it. It ends by itself once the pipe closes.
            val reader = thread(isDaemon = true, name = "project-action-output") { readOutput(process, output, onOutput) }
            try {
                val exitCode = withTimeoutOrNull(timeoutMillis) { runInterruptible { process.waitFor() } }
                if (exitCode == null) kill(process)
                // What the command printed just before exiting is still in the pipe. Something it left
                // running in the background could hold the pipe open for good, so the wait is bounded.
                runInterruptible { reader.join(DRAIN_MILLIS) }
                ProjectActionResult(
                    outcome = exitCode?.let { ProjectActionOutcome.Exited(it) } ?: ProjectActionOutcome.TimedOut,
                    output = output.text(),
                    truncated = output.truncated,
                )
            } finally {
                if (process.isAlive) kill(process)
            }
        }

    private fun readOutput(
        process: Process,
        output: CappedOutput,
        onOutput: (String) -> Unit,
    ) {
        try {
            // A reader rather than raw bytes, so a character split across two reads is decoded whole.
            process.inputStream.reader(Charsets.UTF_8).use { reader ->
                val buffer = CharArray(READ_BUFFER_CHARACTERS)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    output.append(buffer, count)
                    onOutput(output.text())
                }
            }
        } catch (_: IOException) {
            // The process was killed under the read: what was read so far is what there is.
        }
    }

    private fun kill(process: Process) {
        runCatching { killTree(process) }
        process.destroyForcibly()
        runCatching { process.waitFor(KILL_WAIT_SECONDS, TimeUnit.SECONDS) }
    }

    /**
     * `cd` runs in the guest shell rather than as PRoot's `-w`, so a folder that no longer exists is
     * reported in the output and fails the run instead of silently running somewhere else.
     */
    internal fun guestCommand(
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        commandText: String,
        directory: String,
    ): List<String> =
        prootCommandPrefix(runtime.commandSuite, runtime.rootfs, File(runtimeDirectory, "workspace").apply { mkdirs() }) +
            listOf(
                "-w",
                "/root",
                "/bin/sh",
                "-lc",
                "cd -- ${AntigravitySandboxLauncher.shellQuote(directory)} || exit 1\n$commandText",
            )

    private fun guestEnvironment(runtime: LocalRuntimeInstaller.InstalledRuntime): Map<String, String> =
        localRuntimeEnvironment(
            suiteEnvironment = runtime.commandSuite.environment(),
            prootTmp = File(runtimeDirectory, "proot-tmp").apply { mkdirs() },
            githubToken = githubToken(),
        ) + mapOf("LANG" to "C.UTF-8")

    companion object {
        /** Long enough for a test suite or a build on a phone; Stop is there for anything shorter. */
        const val DEFAULT_TIMEOUT_MILLIS = 10L * 60 * 1000

        /** About 200 KB of text: enough to find a failing test, small enough to draw. */
        const val DEFAULT_MAX_OUTPUT_CHARACTERS = 200_000
        private const val READ_BUFFER_CHARACTERS = 8_192
        private const val KILL_WAIT_SECONDS = 2L
        private const val DRAIN_MILLIS = 2_000L
    }
}

/** Keeps the last [limit] characters appended, the end of a log being the part worth reading. */
internal class CappedOutput(private val limit: Int) {
    private val buffer = StringBuilder()

    var truncated = false
        private set

    @Synchronized
    fun append(
        characters: CharArray,
        count: Int,
    ) {
        buffer.appendRange(characters, 0, count)
        val excess = buffer.length - limit
        if (excess > 0) {
            buffer.deleteRange(0, excess)
            truncated = true
        }
    }

    @Synchronized
    fun text(): String = buffer.toString()
}
