package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.Collections

/**
 * Builds the PRoot invocation for the interactive terminal.
 *
 * Android gives a spawned process pipes, not a terminal, and Java cannot open a pty. The sandbox's
 * `script` can: it allocates one, runs the shell on its slave side and shuttles bytes between that
 * and our pipes. That is the same trick the Claude Code and Antigravity sign-in flows use. Because
 * the shell really has a controlling terminal, line editing, `Ctrl+C` (the line discipline turns the
 * byte into SIGINT for the foreground job), password prompts and `isatty` checks all behave.
 */
object LocalTerminalLauncher {
    const val MIN_COLUMNS = 20
    const val MAX_COLUMNS = 240
    const val MIN_ROWS = 5
    const val MAX_ROWS = 100

    /** Where a session's resize pipe lives inside the sandbox; the workspace is shared with the app. */
    const val RESIZE_PIPE_DIRECTORY = ".andcode/terminal"

    fun command(
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        workspaceHostDir: File,
        startDirectory: String?,
        columns: Int,
        rows: Int,
        resizePipeName: String? = null,
    ): List<String> =
        prootCommandPrefix(runtime.commandSuite, runtime.rootfs, workspaceHostDir) +
            listOf(
                // `script` picks the directory below, so a missing one cannot stop proot from starting.
                "-w",
                "/root",
                "/usr/bin/script",
                "-qefc",
                shellScript(
                    startDirectory,
                    columns,
                    rows,
                    resizePipeName?.let { "/workspace/$RESIZE_PIPE_DIRECTORY/$it" },
                ),
                "/dev/null",
            )

    /**
     * `script` copies a window size only from its own terminal, and ours is a pipe, so the pty would
     * report 0x0. `stty` sets it explicitly before the shell starts; the size is the one the screen
     * measured, so wrapped output lines up with what is drawn.
     */
    internal fun shellScript(
        startDirectory: String?,
        columns: Int,
        rows: Int,
        resizePipe: String? = null,
    ): String {
        val size = "stty rows ${rows.coerceIn(MIN_ROWS, MAX_ROWS)} cols ${columns.coerceIn(MIN_COLUMNS, MAX_COLUMNS)} 2>/dev/null"
        // Only an absolute path: anything else could be read by `cd` as an option or resolve against
        // a directory the user never chose.
        val directory =
            startDirectory
                ?.takeIf { it.startsWith("/") }
                ?.let { "cd ${AntigravitySandboxLauncher.shellQuote(it)} 2>/dev/null || cd /root" }
                ?: "cd /root"
        val shell = "if command -v bash >/dev/null 2>&1; then exec bash -l; else exec sh -l; fi"
        val resizer = resizePipe?.let { "${resizeHelper(it)}; " }.orEmpty()
        return "$size; $resizer$directory; $shell"
    }

    /**
     * The pty can only be resized from inside the sandbox, so a helper there reads "rows columns"
     * lines from a named pipe the app writes to and applies them with `stty -F`. Changing the size
     * makes the kernel send SIGWINCH to the foreground program, which redraws for the new screen.
     * The helper polls once a second whether the shell is still running and leaves with it, so it
     * never keeps the sandbox alive after the shell exits.
     */
    internal fun resizeHelper(pipe: String): String {
        val quoted = AntigravitySandboxLauncher.shellQuote(pipe)
        val directory = AntigravitySandboxLauncher.shellQuote(pipe.substringBeforeLast('/'))
        val loop =
            // Without the pipe open `read` would fail at once, every time, so the helper leaves instead.
            "trap '' HUP; exec 3<>$quoted || exit; while kill -0 \"\$p\" 2>/dev/null; do " +
                "if read -t 1 r c <&3; then stty -F \"\$t\" rows \"\$r\" cols \"\$c\" 2>/dev/null; fi; done; rm -f $quoted"
        return "if mkdir -p $directory 2>/dev/null && rm -f $quoted && mkfifo $quoted 2>/dev/null; then " +
            "t=\$(tty); p=\$\$; ($loop) </dev/null >/dev/null 2>&1 & fi"
    }

    fun environment(
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        prootTmp: File,
    ): Map<String, String> =
        localRuntimeEnvironment(runtime.commandSuite.environment(), prootTmp) +
            mapOf(
                "TERM" to "xterm-256color",
                "COLORTERM" to "truecolor",
                // musl ships only the C locales; this one is UTF-8, which is what the screen decodes.
                "LANG" to "C.UTF-8",
                // Claude Code's full-screen renderer draws on the alternate screen, which the terminal
                // screen does not emulate, so its input box and replies land in the wrong places. The
                // classic renderer writes inline, like any other program.
                "CLAUDE_CODE_DISABLE_ALTERNATE_SCREEN" to "1",
            )

    /**
     * Removes resize pipes left in [workspaceHostDir] by a killed app process. [keep] names the pipes
     * of sessions this process still has open, so their helper is left alone. Only this feature's
     * `*.size` entries are deleted; anything else in the directory belongs to someone else.
     */
    internal fun removeStaleResizePipes(
        workspaceHostDir: File,
        keep: Set<File> = emptySet(),
    ): Int =
        // Housekeeping on a path the sandbox can break: it must never stop the terminal opening.
        runCatching {
            val directory = File(workspaceHostDir, RESIZE_PIPE_DIRECTORY)
            // The sandbox can replace the directory with a link; nothing outside the workspace is deleted.
            if (!directory.canonicalFile.startsWith(workspaceHostDir.canonicalFile)) return 0
            val keptPaths = keep.mapTo(mutableSetOf()) { it.absolutePath }
            directory.listFiles()?.count {
                it.name.endsWith(RESIZE_PIPE_SUFFIX) && !it.isDirectory && it.absolutePath !in keptPaths && it.delete()
            } ?: 0
        }.getOrDefault(0)

    private const val RESIZE_PIPE_SUFFIX = ".size"

    /** Where [SHELL_PROFILE] goes in the rootfs; Alpine's `/etc/profile` sources every file there. */
    const val SHELL_PROFILE_PATH = "etc/profile.d/andcode-terminal.sh"

    /**
     * Makes `codex` typed in the terminal work there. By default its TUI talks to a background app
     * server that it starts and tracks by process start time, which fails inside PRoot ("failed to
     * read start time for pid-managed app server", and before that "this CLI has no complete local
     * package"), and it draws on the alternate screen, which the terminal screen does not emulate.
     * `--no-daemon` runs the app server in-process and `--no-alt-screen` draws inline, keeping the
     * output in the scrollback. Both are global flags; neither is added when the user already chose,
     * and `queue` and `--remote`, which need the shared server, are left alone. Only interactive
     * shells define the function, so scripts and agents calling `codex` get it unchanged.
     */
    internal val SHELL_PROFILE =
        """
        |# Written by AndCode for its terminal; changes here are replaced the next time it opens.
        |case ${'$'}- in
        |*i*)
        |    codex() {
        |        local daemon=--no-daemon screen=--no-alt-screen argument
        |        for argument in "${'$'}@"; do
        |            case ${'$'}argument in
        |            --no-daemon | --remote | --remote=*) daemon= ;;
        |            --no-alt-screen) screen= ;;
        |            esac
        |        done
        |        if [ "${'$'}{1-}" = queue ]; then daemon= screen=; fi
        |        command codex ${'$'}daemon ${'$'}screen "${'$'}@"
        |    }
        |    ;;
        |esac
        |
        """.trimMargin()

    /**
     * Writes [SHELL_PROFILE] into [rootfs] unless it is already there. The rootfs is writable from
     * inside the sandbox, so no link there is followed to write somewhere else.
     */
    fun installShellProfile(rootfs: File) {
        val profile = File(rootfs, SHELL_PROFILE_PATH)
        val directory = profile.parentFile ?: return
        if (!directory.canonicalFile.startsWith(rootfs.canonicalFile)) return
        if (Files.isRegularFile(profile.toPath(), LinkOption.NOFOLLOW_LINKS) && profile.readText() == SHELL_PROFILE) return
        directory.mkdirs()
        val partial = File(directory, ".${profile.name}.partial")
        // Whatever sits at the temporary name goes, a link included, and CREATE_NEW refuses a new one.
        Files.deleteIfExists(partial.toPath())
        Files.write(partial.toPath(), SHELL_PROFILE.toByteArray(), StandardOpenOption.CREATE_NEW)
        if (!partial.renameTo(profile)) partial.delete()
    }
}

/** Starts the terminal's shell in the installed runtime. */
class LocalTerminalSessionFactory(
    private val runtimeDirectory: File,
    private val installedRuntimeProvider: () -> LocalRuntimeInstaller.InstalledRuntime?,
    private val accessCoordinator: LocalRuntimeAccessCoordinator = LocalRuntimeAccessCoordinator(),
) : TerminalSessionFactory {
    /** Pipes of sessions this process still has open; stale-pipe cleanup must leave them alone. */
    private val livePipes = Collections.synchronizedSet(mutableSetOf<File>())

    /**
     * Holds the runtime's read lock only while the process is spawned. A shell may stay open for
     * hours, and the lock is fair: keeping it would make the next runtime update, and every command
     * queued behind that update, wait for the user to close the terminal.
     */
    override fun open(request: TerminalOpenRequest): TerminalSession =
        accessCoordinator.read {
            val runtime = installedRuntimeProvider() ?: throw TerminalUnavailableException()
            val prootTmp = File(runtimeDirectory, "proot-tmp").apply { mkdirs() }
            val workspace = File(runtimeDirectory, "workspace").apply { mkdirs() }
            val pipeName = "${java.util.UUID.randomUUID().toString().replace("-", "")}.size"
            val pipe = File(workspace, "${LocalTerminalLauncher.RESIZE_PIPE_DIRECTORY}/$pipeName")
            synchronized(livePipes) {
                LocalTerminalLauncher.removeStaleResizePipes(workspace, livePipes)
                livePipes += pipe
            }
            // Best effort: without it the shell still starts, only `codex` needs its flags typed.
            runCatching { LocalTerminalLauncher.installShellProfile(runtime.rootfs) }
            val process =
                try {
                    ProcessBuilder(
                        LocalTerminalLauncher.command(
                            runtime = runtime,
                            workspaceHostDir = workspace,
                            startDirectory = request.startDirectory,
                            columns = request.columns,
                            rows = request.rows,
                            resizePipeName = pipeName,
                        ),
                    )
                        .redirectErrorStream(true)
                        .apply {
                            environment().clear()
                            environment().putAll(LocalTerminalLauncher.environment(runtime, prootTmp))
                        }
                        .start()
                } catch (e: Exception) {
                    livePipes -= pipe
                    throw e
                }
            ProcessTerminalSession(process, resizePipe = pipe, onClose = { livePipes -= pipe })
        }
}
