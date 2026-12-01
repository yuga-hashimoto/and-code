package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * Drives Claude Code's browser sign-in from inside the Android app.
 *
 * `claude auth login` is an interactive flow: it prints an authorization URL, waits for the user to
 * approve it in a browser, and then reads back the code the browser shows. There is no browser
 * inside the PRoot sandbox, so the app plays that role — it captures the URL, hands it to Android's
 * browser via an intent, and writes the code the user pastes back into the CLI's terminal.
 *
 * The installed runtime is looked up on [scope], never on the caller's thread: that lookup takes
 * the runtime write lock and can wait minutes behind an install or update. A caller on main used to
 * park there until the system raised an ANR.
 */
class ClaudeAuthCoordinator(
    private val runtimeDirectory: File,
    private val installedRuntimeProvider: () -> LocalRuntimeInstaller.InstalledRuntime?,
    private val accessCoordinator: LocalRuntimeAccessCoordinator = LocalRuntimeAccessCoordinator(),
    private val messages: ClaudeMessages = ClaudeMessages,
    private val githubToken: () -> String? = { null },
    private val onSignedIn: () -> Unit = {},
    private val onSignedOut: () -> Unit = {},
) {
    sealed interface State {
        data object Idle : State

        /** The CLI has started but has not printed a URL yet. */
        data object Starting : State

        /** The user needs to approve [url] in a browser and paste the resulting code back. */
        data class AwaitingBrowser(val url: String, val transcript: String) : State

        data object Verifying : State

        data class SignedIn(val account: String) : State

        data class Failed(val message: String, val transcript: String) : State
    }

    private val mutableState = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = mutableState.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    /**
     * Invalidates every process and lookup started by an earlier [begin].
     *
     * A provider call cannot be cancelled while it is blocked in the installer, so a stale lookup
     * compares its token with this generation before it starts a process or writes state.
     */
    private var generation = 0L
    private var lookupJob: Job? = null
    private var process: Process? = null
    private var readerJob: Job? = null
    private val transcript = StringBuilder()

    /** Reports the currently signed-in account, or null when Claude Code is not authenticated. */
    fun signedInAccount(): String? {
        val result = runCommand("${ClaudeCodeInstaller.CLAUDE_BINARY} auth status --text", timeoutSeconds = 60)
        if (result.exitCode != 0) return null
        val text = result.output.replace(ANSI_ESCAPE, "")
        if (NOT_LOGGED_IN.containsMatchIn(text)) return null
        return text.lineSequence()
            .map(String::trim)
            .firstOrNull { it.contains('@') || it.startsWith("Account", ignoreCase = true) }
            ?: text.lineSequence().map(String::trim).firstOrNull { it.isNotEmpty() }
    }

    /**
     * Starts sign-in and returns at once.
     *
     * The runtime lookup and process start run on [scope]. Starting again supersedes a lookup that
     * is still pending; the old token then cannot start a process or overwrite the newer state.
     */
    fun begin() {
        val (token, stopped) =
            synchronized(lock) {
                // The user is midway through approving a URL. Restarting would discard the process
                // whose terminal is waiting for their code.
                if (mutableState.value is State.AwaitingBrowser) return
                generation += 1
                val token = generation
                val stopped = stopLocked()
                transcript.setLength(0)
                mutableState.value = State.Starting
                token to stopped
            }
        stopped.cancel()
        val lookup =
            scope.launch {
                startLookup(token)
            }
        synchronized(lock) {
            if (token == generation) lookupJob = lookup else lookup.cancel()
        }
    }

    /** Sends the code the user copied from the browser back to the waiting CLI. */
    fun submitCode(code: String) {
        val trimmed = code.trim()
        if (trimmed.isEmpty()) return
        val (target, token) =
            synchronized(lock) {
                val running = process ?: return
                mutableState.value = State.Verifying
                running to generation
            }
        val failure =
            try {
                target.outputStream.write((trimmed + "\n").toByteArray())
                target.outputStream.flush()
                null
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                error
            }
        if (failure != null) {
            synchronized(lock) {
                if (token == generation && process === target) {
                    mutableState.value = State.Failed(failure.message ?: messages.submitCodeFailed, transcript.toString())
                }
            }
        }
    }

    /**
     * Stops the current sign-in without changing the published state.
     *
     * A pending lookup is invalidated rather than waited for; its provider call may still be
     * blocked in the installer, but it will discard its answer when it returns.
     */
    fun cancel() {
        val stopped =
            synchronized(lock) {
                generation += 1
                stopLocked()
            }
        stopped.cancel()
    }

    /** Stops sign-in and returns the published state to [State.Idle]. */
    fun reset() {
        val stopped =
            synchronized(lock) {
                generation += 1
                val stopped = stopLocked()
                mutableState.value = State.Idle
                stopped
            }
        stopped.cancel()
    }

    fun signOut(): LocalRuntimeCommandResult =
        runCommand("${ClaudeCodeInstaller.CLAUDE_BINARY} auth logout", timeoutSeconds = 60).also {
            mutableState.value = State.Idle
            onSignedOut()
        }

    private suspend fun startLookup(token: Long) {
        val runtime =
            try {
                installedRuntimeProvider()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                setStateIfCurrent(token, State.Failed(error.message ?: messages.signInStartFailed, ""))
                return
            }
        if (!isCurrent(token)) return
        if (runtime == null) {
            setStateIfCurrent(token, State.Failed(messages.runtimeMissing, ""))
            return
        }

        val started =
            try {
                ClaudeCodeInstaller.ensureDnsPreload(runtime.rootfs)
                ProcessBuilder(
                    ClaudeSandboxLauncher.command(
                        runtime = runtime,
                        workspaceHostDir = File(runtimeDirectory, "workspace").apply { mkdirs() },
                        workingDirectory = "/root",
                        arguments = listOf("auth", "login"),
                        pty = true,
                    ),
                ).directory(runtimeDirectory)
                    .redirectErrorStream(true)
                    .apply {
                        environment().clear()
                        environment().putAll(
                            ClaudeSandboxLauncher.environment(
                                runtime,
                                File(runtimeDirectory, "proot-tmp").apply { mkdirs() },
                                githubToken(),
                            ),
                        )
                    }
                    .start()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                setStateIfCurrent(token, State.Failed(error.message ?: messages.signInStartFailed, ""))
                return
            }

        val accepted =
            synchronized(lock) {
                if (token != generation) {
                    false
                } else {
                    process = started
                    readerJob = scope.launch { readProcess(token, started) }
                    true
                }
            }
        if (!accepted) {
            started.takeIf(Process::isAlive)?.destroyForcibly()
        }
    }

    private suspend fun readProcess(
        token: Long,
        started: Process,
    ) {
        try {
            started.inputStream.bufferedReader().forEachChunk { chunk -> onOutput(token, chunk) }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            // The process exited or was stopped; onProcessExit below turns that into the right
            // state, and a stale token is ignored there.
        }
        try {
            started.waitFor()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        }
        onProcessExit(token, started)
    }

    private fun onOutput(
        token: Long,
        chunk: String,
    ) {
        synchronized(lock) {
            if (token != generation) return
            transcript.append(chunk)
            if (transcript.length > MAX_TRANSCRIPT) transcript.delete(0, transcript.length - MAX_TRANSCRIPT)
            val current = mutableState.value
            val clean = transcript.toString().replace(ANSI_ESCAPE, "")
            if (current is State.Starting || current is State.AwaitingBrowser) {
                AUTH_URL.find(clean)?.value?.let { url ->
                    if (current !is State.AwaitingBrowser || current.url != url) {
                        mutableState.value = State.AwaitingBrowser(url, clean.takeLast(VISIBLE_TRANSCRIPT))
                        return
                    }
                }
            }
            if (current is State.AwaitingBrowser) {
                mutableState.value = current.copy(transcript = clean.takeLast(VISIBLE_TRANSCRIPT))
            }
        }
    }

    private fun onProcessExit(
        token: Long,
        started: Process,
    ) {
        val clean =
            synchronized(lock) {
                if (token != generation || process !== started) return
                process = null
                transcript.toString().replace(ANSI_ESCAPE, "")
            }
        // The CLI can exit 0 having only printed help, so success is confirmed against auth status
        // rather than inferred from the exit code.
        val exitCode = runCatching { started.exitValue() }.getOrDefault(-1)
        val account =
            if (exitCode == 0) {
                runCatching { signedInAccount() }.getOrNull()
            } else {
                null
            }
        setStateIfCurrent(
            token,
            when {
                account != null -> State.SignedIn(account)
                exitCode == 0 -> State.Failed(messages.signInIncomplete, clean.takeLast(VISIBLE_TRANSCRIPT))
                else -> State.Failed(messages.signInExited(exitCode), clean.takeLast(VISIBLE_TRANSCRIPT))
            },
        )
        if (account != null) onSignedIn()
    }

    private fun isCurrent(token: Long): Boolean = synchronized(lock) { token == generation }

    private fun setStateIfCurrent(
        token: Long,
        state: State,
    ) {
        synchronized(lock) {
            if (token == generation) mutableState.value = state
        }
    }

    private fun stopLocked(): StoppedWork {
        val stopped = StoppedWork(process, readerJob, lookupJob)
        process = null
        readerJob = null
        lookupJob = null
        return stopped
    }

    private data class StoppedWork(
        val process: Process?,
        val readerJob: Job?,
        val lookupJob: Job?,
    ) {
        fun cancel() {
            lookupJob?.cancel()
            readerJob?.cancel()
            process?.takeIf(Process::isAlive)?.destroyForcibly()
        }
    }

    private fun runCommand(
        command: String,
        timeoutSeconds: Long,
    ): LocalRuntimeCommandResult =
        LocalRuntimeCommandRunner(
            runtimeDirectory = runtimeDirectory,
            installedRuntimeProvider = installedRuntimeProvider,
            accessCoordinator = accessCoordinator,
            timeoutSeconds = timeoutSeconds,
        ).runShell(command, timeoutSeconds)

    private companion object {
        const val MAX_TRANSCRIPT = 8_000
        const val VISIBLE_TRANSCRIPT = 1_200
        val ANSI_ESCAPE = Regex("\\u001B\\[[;?\\d]*[ -/]*[@-~]|\\u001B\\][^\\u0007]*\\u0007")
        val AUTH_URL = Regex("https://[\\w.-]*(?:anthropic\\.com|claude\\.(?:ai|com))/[^\\s\"'()\\[\\]]*")
        val NOT_LOGGED_IN = Regex("not\\s+(logged|signed)\\s+in|no\\s+credentials", RegexOption.IGNORE_CASE)

        /**
         * Reads incrementally rather than by line: the CLI leaves its final prompt unterminated
         * while it waits for input, so a line-oriented reader would never surface it.
         */
        fun java.io.BufferedReader.forEachChunk(onChunk: (String) -> Unit) {
            val buffer = CharArray(1024)
            while (true) {
                val read = read(buffer)
                if (read < 0) break
                if (read > 0) onChunk(String(buffer, 0, read))
            }
        }
    }
}
