package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/**
 * Launches on-device `opencode acp` child processes inside the shared Alpine PRoot sandbox and
 * manages their cleanup when the runtime is updated, reinstalled, or deleted.
 */
class LocalRuntimeProcessLauncher(
    private val runtimeDirectory: File,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val procRoot: File = File("/proc"),
    private val processSignal: (Long) -> Unit = { pid ->
        android.os.Process.killProcess(pid.toInt())
    },
    private val githubToken: () -> String? = { null },
    private val beforeStart: (LocalRuntimeInstaller.InstalledRuntime) -> Unit = {},
    /** Read at each start: on a metered network OpenCode skips its model catalog and LSP downloads. */
    private val isMeteredNetwork: () -> Boolean = { false },
    private val maxLogBytes: Long = 1_048_576L,
) {
    @Volatile
    private var process: Process? = null

    @Volatile
    private var startedAtMillis: Long? = null

    private var lastExitCode: Int? = null
    private var lastExitAtMillis: Long? = null
    private var restartCount: Int = 0

    fun exitRecord(): Pair<Int?, Long?> = synchronized(this) { lastExitCode to lastExitAtMillis }

    fun restartCount(): Int = synchronized(this) { restartCount }

    /**
     * Starts an `opencode acp` child process with piped stdin/stdout for JSON-RPC 2.0 ACP traffic
     * and stderr appended to `logs/opencode-local.log` (stdout must carry only ACP messages).
     */
    @Synchronized
    fun startAcp(runtime: LocalRuntimeInstaller.InstalledRuntime): LocalOpenCodeAcpRuntime.AcpProcessHandle {
        process?.let { current ->
            if (current.isAlive) terminate(current)
            process = null
        }
        stopOrphanedOpenCodeMcpProcesses()
        beforeStart(runtime)
        val rootfs = runtime.rootfs
        val suite = runtime.commandSuite
        val logs = File(runtimeDirectory, "logs").apply { mkdirs() }
        val logFile = File(logs, "opencode-local.log")
        truncateLogFile(logFile, maxLogBytes)
        val workspace = File(runtimeDirectory, "workspace").apply { mkdirs() }
        val prootTmp = File(runtimeDirectory, "proot-tmp").apply { mkdirs() }

        val command =
            prootCommandPrefix(suite, rootfs, workspace) +
                listOf(
                    "-w",
                    "/workspace",
                    OPENCODE_BINARY,
                    "--print-logs",
                    "acp",
                )

        val builder =
            ProcessBuilder(command)
                .directory(runtimeDirectory)
                .redirectError(ProcessBuilder.Redirect.appendTo(logFile))
        builder.environment().apply {
            clear()
            putAll(
                localRuntimeEnvironment(
                    suiteEnvironment = suite.environment(),
                    prootTmp = prootTmp,
                    githubToken = githubToken(),
                    meteredNetwork = isMeteredNetwork(),
                ),
            )
        }
        val started = builder.start()
        process = started
        startedAtMillis = nowMillis()
        startExitMonitor(started)
        return JvmAcpProcessHandle(
            process = started,
            terminator = ::terminate,
            onDestroy = {
                synchronized(this) {
                    if (process === started) {
                        process = null
                        startedAtMillis = null
                    }
                }
            },
        )
    }

    @Synchronized
    fun stop() {
        process?.let(::terminate) ?: terminateResidualManagedProcesses()
        process = null
        startedAtMillis = null
    }

    fun isRunning(): Boolean = process?.isAlive == true

    @Synchronized
    fun metrics(): LocalRuntimeProcessMetrics? {
        val current = process?.takeIf(Process::isAlive)
        val pid = current?.let(::processId)
        val rssBytes =
            pid?.let { rootPid ->
                totalResidentSetBytes(
                    rootPid = rootPid,
                    statusReader = { processId ->
                        runCatching { File("/proc/$processId/status").readText() }.getOrNull()
                    },
                    childrenReader = ::readDirectChildPids,
                )
            }
        val uptime =
            if (current != null) (nowMillis() - (startedAtMillis ?: nowMillis())).coerceAtLeast(0L) else 0L
        val hasData = current != null || lastExitCode != null
        if (!hasData) return null
        return LocalRuntimeProcessMetrics(
            pid = pid,
            rssBytes = rssBytes,
            uptimeMillis = uptime,
            restartCount = restartCount,
            lastExitCode = lastExitCode,
            lastExitAtMillis = lastExitAtMillis,
        )
    }

    private fun startExitMonitor(process: Process) {
        Thread({
            process.waitFor()
            val exitCode = runCatching { process.exitValue() }.getOrNull()
            synchronized(this) {
                lastExitCode = exitCode
                lastExitAtMillis = nowMillis()
                restartCount++
            }
        }, "opencode-acp-exit-monitor").apply { isDaemon = true }.start()
    }

    private fun terminate(current: Process) {
        val roots =
            linkedSetOf<Long>().apply {
                processId(current)?.let(::add)
            }
        val terminationOrder =
            roots
                .flatMap { rootPid ->
                    processTreePostOrder(rootPid) { pid -> readDirectChildPids(pid, procRoot) }
                }
                .distinct()

        // Close stdin first so ACP stdio agents can flush and exit cleanly, then signal the
        // captured child tree before touching the PRoot root so MCP servers ignoring stdin EOF
        // (notably those launched through `uv tool uvx`) are terminated instead of reparenting.
        runCatching { current.outputStream.close() }
        if (current.isAlive) {
            current.waitFor(500, TimeUnit.MILLISECONDS)
        }
        terminationOrder.forEach { pid ->
            runCatching { processSignal(pid) }
        }
        if (current.isAlive) {
            current.destroy()
            if (!current.waitFor(2, TimeUnit.SECONDS)) {
                current.destroyForcibly()
                current.waitFor(1, TimeUnit.SECONDS)
            }
        }
    }

    private fun terminateResidualManagedProcesses() {
        findManagedRuntimeRootPids(runtimeDirectory, procRoot, requiredArgument = OPENCODE_BINARY)
            .flatMap { rootPid ->
                processTreePostOrder(rootPid) { pid -> readDirectChildPids(pid, procRoot) }
            }
            .distinct()
            .forEach { pid -> runCatching { processSignal(pid) } }
        stopOrphanedOpenCodeMcpProcesses()
    }

    /**
     * Kills MCP servers that outlived the previous server. The sweep itself lives in
     * [killOrphanedMcpServers] so a future ACP process launcher reclaims orphans the same way
     * instead of growing its own copy; this only adapts it to the launcher's injected proc root
     * and signal.
     */
    private fun stopOrphanedOpenCodeMcpProcesses() {
        killOrphanedMcpServers(procRoot = procRoot, processSignal = processSignal)
    }
}

/** Cap for each agent's stderr log under `logs/`; trimmed to its newer half before every launch. */
internal const val MAX_AGENT_STDERR_LOG_BYTES = 1_048_576L

/**
 * Returns `[runtimeDirectory]/logs/[name]` ready to receive a newly launched agent's stderr.
 *
 * The agent CLIs append to these logs for the runtime's whole lifetime, and they sit in
 * app-private storage the user can't clear, so each launch first trims an oversized log.
 */
internal fun agentStderrLog(
    runtimeDirectory: File,
    name: String,
    maxBytes: Long = MAX_AGENT_STDERR_LOG_BYTES,
): File =
    File(runtimeDirectory, "logs/$name").also {
        it.parentFile?.mkdirs()
        truncateLogFile(it, maxBytes)
    }

internal fun truncateLogFile(
    logFile: File,
    maxBytes: Long,
) {
    if (!logFile.isFile) return
    val currentSize = logFile.length()
    if (currentSize <= maxBytes) return
    runCatching {
        // Read only the tail that is kept: a log that was never capped can be far larger than memory.
        val keepSize = (maxBytes / 2).coerceAtMost(currentSize)
        val tail = ByteArray(keepSize.toInt())
        RandomAccessFile(logFile, "r").use { file ->
            file.seek(currentSize - keepSize)
            file.readFully(tail)
        }
        val lineBreak = tail.indexOfFirst { it == '\n'.code.toByte() }
        val start = if (lineBreak >= 0 && lineBreak < tail.size - 1) lineBreak + 1 else 0
        logFile.writeBytes(tail.copyOfRange(start, tail.size))
    }
}

internal fun processTreePostOrder(
    rootPid: Long,
    childrenReader: (Long) -> List<Long>,
): List<Long> {
    val visited = mutableSetOf<Long>()
    val result = mutableListOf<Long>()

    fun visit(pid: Long) {
        if (!visited.add(pid)) return
        childrenReader(pid).forEach(::visit)
        result += pid
    }

    visit(rootPid)
    return result
}

internal fun findManagedRuntimeRootPids(
    runtimeDirectory: File,
    procRoot: File = File("/proc"),
    prootMarker: String = EmbeddedCommandSuite.PROOT_LIBRARY_NAME,
    requiredArgument: String? = null,
): List<Long> {
    val runtimeMarker = runtimeDirectory.absolutePath
    return procRoot.listFiles()
        .orEmpty()
        .asSequence()
        .filter(File::isDirectory)
        .mapNotNull { directory ->
            val pid = directory.name.toLongOrNull() ?: return@mapNotNull null
            val rawCommandLine =
                runCatching {
                    File(directory, "cmdline")
                        .readBytes()
                        .toString(Charsets.UTF_8)
                }.getOrNull() ?: return@mapNotNull null
            val commandLine = rawCommandLine.replace('\u0000', ' ')
            val arguments = rawCommandLine.split('\u0000')
            pid.takeIf {
                commandLine.contains(prootMarker) &&
                    commandLine.contains(runtimeMarker) &&
                    (requiredArgument == null || requiredArgument in arguments)
            }
        }
        .sorted()
        .toList()
}

internal const val OPENCODE_BINARY = "/usr/local/bin/opencode"

internal fun processId(process: Process): Long? {
    val methodValue =
        runCatching {
            // Look up on java.lang.Process rather than the package-private ProcessImpl subclass,
            // whose overridden pid() fails reflective invoke on JDK 17+.
            Process::class.java.getMethod("pid").invoke(process)
        }.getOrNull()
            ?: runCatching {
                process.javaClass.methods
                    .firstOrNull { it.name == "pid" && it.parameterCount == 0 }
                    ?.invoke(process)
            }.getOrNull()
    when (methodValue) {
        is Long -> return methodValue
        is Int -> return methodValue.toLong()
    }

    return sequenceOf("pid", "id")
        .mapNotNull { fieldName ->
            runCatching {
                process.javaClass.getDeclaredField(fieldName).apply { isAccessible = true }.get(process)
            }.getOrNull()
        }
        .mapNotNull { value ->
            when (value) {
                is Long -> value
                is Int -> value.toLong()
                else -> null
            }
        }
        .firstOrNull()
}

internal fun localRuntimeEnvironment(
    suiteEnvironment: Map<String, String>,
    prootTmp: File,
    githubToken: String? = null,
    meteredNetwork: Boolean = false,
): Map<String, String> =
    buildMap {
        putAll(suiteEnvironment)
        put("PROOT_TMP_DIR", prootTmp.absolutePath)
        put("HOME", "/root")
        put("USER", "root")
        put("LOGNAME", "root")
        put("SHELL", "/bin/bash")
        put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/system/bin:/system/xbin")
        put("JAVA_HOME", "/usr/lib/jvm/java-17-openjdk")
        put("TMPDIR", "/tmp")
        put("XDG_CONFIG_HOME", "/root/.config")
        put("XDG_CACHE_HOME", "/root/.cache")
        put("XDG_DATA_HOME", "/root/.local/share")
        put("XDG_STATE_HOME", "/root/.local/state")
        put("OPENCODE_CONFIG_DIR", "/root/.config/opencode")
        put("OPENCODE_CONFIG_CONTENT", AND_CODE_OPENCODE_CONFIG_CONTENT)
        put("OPENCODE_DISABLE_AUTOUPDATE", "true")
        // OpenCode 2.x ships its todowrite tool behind an opt-in flag; 1.x had it on and the chat's
        // todo panel is built on it. 1.x ignores the variable.
        put("OPENCODE_FLAGS", "todo")
        if (meteredNetwork) {
            put("OPENCODE_DISABLE_MODELS_FETCH", "true")
            put("OPENCODE_DISABLE_LSP_DOWNLOAD", "true")
        }
        put("USE_BUILTIN_RIPGREP", "0")
        githubToken?.takeIf(String::isNotBlank)?.let {
            put("OPENCODE_GITHUB_TOKEN", it)
            put("GH_TOKEN", it)
        }
    }

/**
 * The instruction files OpenCode is launched with: the AndCode environment blurb, and the
 * system-prompt preset the user selected (see [applyOpenCodeSystemPrompt]).
 */
private const val AND_CODE_OPENCODE_CONFIG_CONTENT =
    "{\"instructions\":[\"/root/.config/opencode/and-code-context.md\"," +
        "\"/root/.config/opencode/and-code-system-prompt.md\"]}"
