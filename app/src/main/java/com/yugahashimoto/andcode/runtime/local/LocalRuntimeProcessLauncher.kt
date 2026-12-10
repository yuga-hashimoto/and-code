package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class LocalRuntimeProcessLauncher(
    private val runtimeDirectory: File,
    private val portProbe: (Int) -> Boolean,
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

    @Volatile
    private var generation = 0L

    private var onExit: ((exitCode: Int?, pid: Long?, uptimeMillis: Long) -> Unit)? = null
    private var lastExitCode: Int? = null
    private var lastExitAtMillis: Long? = null
    private var restartCount: Int = 0

    fun setOnExit(callback: ((exitCode: Int?, pid: Long?, uptimeMillis: Long) -> Unit)?) {
        synchronized(this) { onExit = callback }
    }

    fun exitRecord(): Pair<Int?, Long?> = synchronized(this) { lastExitCode to lastExitAtMillis }

    fun restartCount(): Int = synchronized(this) { restartCount }

    @Synchronized
    fun start(runtime: LocalRuntimeInstaller.InstalledRuntime): Process {
        val port = runtime.metadata.port
        process?.let { current ->
            if (current.isAlive) return current
            terminate(current)
            process = null
        }
        beforeStart(runtime)
        // A server left over from an earlier app process still holds the port and the previous
        // secret. Stop it (and only it) so the new process can bind, then rotate the secret: a
        // value that leaked to whatever answered on this port while our server was down must not
        // work against the server we are about to start. Clients keep getting the old value until
        // the new server is listening, so the new one is never sent to a port someone else holds.
        stopResidualOpenCodeServers(port)
        val serverPassword = LocalServerAuth.beginRotation(runtimeDirectory)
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
                    "/usr/local/bin/opencode",
                    "serve",
                    "--hostname",
                    "127.0.0.1",
                    "--port",
                    port.toString(),
                )

        val builder =
            ProcessBuilder(command)
                .directory(runtimeDirectory)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
        builder.environment().apply {
            clear()
            putAll(
                localRuntimeEnvironment(
                    suiteEnvironment = suite.environment(),
                    prootTmp = prootTmp,
                    githubToken = githubToken(),
                    serverPassword = serverPassword,
                    meteredNetwork = isMeteredNetwork(),
                ),
            )
        }
        val started =
            try {
                builder.start()
            } catch (error: IOException) {
                LocalServerAuth.abortRotation(runtimeDirectory)
                throw error
            }
        process = started
        startedAtMillis = nowMillis()
        generation++
        val expectedGeneration = generation
        val startedPid = processId(started)
        val startedAt = startedAtMillis!!
        return try {
            waitUntilReady(started, port, logFile)
            LocalServerAuth.commitRotation(runtimeDirectory, serverPassword)
            startExitMonitor(started, expectedGeneration, startedPid, startedAt)
            started
        } catch (error: Throwable) {
            LocalServerAuth.abortRotation(runtimeDirectory)
            process = null
            startedAtMillis = null
            throw error
        }
    }

    @Synchronized
    fun stop() {
        process?.let(::terminate) ?: terminateResidualManagedProcesses()
        process = null
        startedAtMillis = null
    }

    fun isRunning(): Boolean = process?.isAlive == true

    fun isHealthy(port: Int): Boolean = process?.isAlive == true && portProbe(port)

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

    private fun startExitMonitor(
        process: Process,
        expectedGeneration: Long,
        pid: Long?,
        startedAt: Long,
    ) {
        Thread({
            process.waitFor()
            val exitCode = runCatching { process.exitValue() }.getOrNull()
            val uptime = (nowMillis() - startedAt).coerceAtLeast(0L)
            val callback: ((Int?, Long?, Long) -> Unit)? =
                synchronized(this) {
                    lastExitCode = exitCode
                    lastExitAtMillis = nowMillis()
                    restartCount++
                    if (generation == expectedGeneration) onExit else null
                }
            callback?.invoke(exitCode, pid, uptime)
        }, "opencode-exit-monitor").apply { isDaemon = true }.start()
    }

    private fun terminate(current: Process) {
        val roots =
            linkedSetOf<Long>().apply {
                processId(current)?.let(::add)
                addAll(findManagedRuntimeRootPids(runtimeDirectory, procRoot))
            }
        val terminationOrder =
            roots
                .flatMap { rootPid ->
                    processTreePostOrder(rootPid) { pid -> readDirectChildPids(pid, procRoot) }
                }
                .distinct()

        // Signal the captured tree before touching the root: destroying the PRoot root first lets
        // the guest tree exit and reparent to init during the wait, and whatever has not exited by
        // then (an MCP server ignoring stdin EOF, notably one launched through `uv tool uvx`) is
        // only reachable through the orphan sweep on the next start. Killing the captured PIDs
        // while the tree is still intact leaves nothing behind to sweep.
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
        findManagedRuntimeRootPids(runtimeDirectory, procRoot)
            .flatMap { rootPid ->
                processTreePostOrder(rootPid) { pid -> readDirectChildPids(pid, procRoot) }
            }
            .distinct()
            .forEach { pid -> runCatching { processSignal(pid) } }
        stopOrphanedOpenCodeMcpProcesses()
    }

    /**
     * Kills MCP servers that outlived the OpenCode server that spawned them.
     *
     * When the server (or its PRoot root) dies without [terminate] running first - killed under
     * memory pressure, crashed - its MCP children are reparented to init and every tree walk from
     * a root misses them. Most exit on stdin EOF, but a server launched through `uv tool uvx`
     * does not: observed on a real device, such pairs accumulated across restarts (each ~120 MB,
     * at oom_score_adj 0 so the low-memory killer never reclaimed them) while the healthier
     * server next to them was killed instead. A process reparented to init has no living owner,
     * so the only orphans this sweeps are ones nobody can still be using; see
     * [findOrphanedOpenCodeMcpPids] for the shape match that keeps it that narrow.
     */
    private fun stopOrphanedOpenCodeMcpProcesses() {
        findOrphanedOpenCodeMcpPids(procRoot)
            .flatMap { rootPid ->
                processTreePostOrder(rootPid) { pid -> readDirectChildPids(pid, procRoot) }
            }
            .distinct()
            .forEach { pid -> runCatching { processSignal(pid) } }
    }

    /**
     * Stops an `opencode serve` on [port] that this launcher did not start, typically one that
     * outlived an earlier app process. Other sandbox processes (Claude Code, Codex, terminals) share
     * the runtime directory and are left running.
     */
    private fun stopResidualOpenCodeServers(port: Int) {
        val roots = findResidualOpenCodeServerPids(runtimeDirectory, port, procRoot)
        if (roots.isNotEmpty()) {
            roots
                .flatMap { rootPid ->
                    processTreePostOrder(rootPid) { pid -> readDirectChildPids(pid, procRoot) }
                }
                .distinct()
                .forEach { pid -> runCatching { processSignal(pid) } }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RESIDUAL_STOP_TIMEOUT_SECONDS)
            while (portProbe(port) && System.nanoTime() < deadline) {
                Thread.sleep(100)
            }
        }
        // Even with no residual server to stop - the common case, where the previous server died
        // on its own - its orphaned MCP servers are still here. Every (re)start is the one
        // moment they can be reclaimed, so sweep them before binding the port.
        stopOrphanedOpenCodeMcpProcesses()
    }

    private fun waitUntilReady(
        process: Process,
        port: Int,
        logFile: File,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (System.nanoTime() < deadline) {
            if (!process.isAlive) {
                error("Local OpenCode exited during startup: ${tail(logFile)}")
            }
            if (portProbe(port)) return
            Thread.sleep(250)
        }
        process.destroyForcibly()
        process.waitFor(2, TimeUnit.SECONDS)
        runCatching { process.outputStream.close() }
        error("Local OpenCode did not become ready on port $port: ${tail(logFile)}")
    }

    private fun tail(file: File): String =
        runCatching {
            file.readLines().takeLast(20).joinToString("\n")
        }.getOrDefault("No runtime log was produced")
}

internal fun truncateLogFile(
    logFile: File,
    maxBytes: Long,
) {
    if (!logFile.isFile) return
    val currentSize = logFile.length()
    if (currentSize <= maxBytes) return
    runCatching {
        val keepSize = maxBytes / 2
        val bytes = logFile.readBytes()
        val cutPoint = (bytes.size - keepSize.toInt()).coerceAtLeast(0)
        val lineBreak = (cutPoint until bytes.size).firstOrNull { bytes[it] == '\n'.code.toByte() } ?: -1
        val start = if (lineBreak >= 0 && lineBreak < bytes.size - 1) lineBreak + 1 else cutPoint
        logFile.writeBytes(bytes.copyOfRange(start, bytes.size))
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
): List<Long> {
    val runtimeMarker = runtimeDirectory.absolutePath
    return procRoot.listFiles()
        .orEmpty()
        .asSequence()
        .filter(File::isDirectory)
        .mapNotNull { directory ->
            val pid = directory.name.toLongOrNull() ?: return@mapNotNull null
            val commandLine =
                runCatching {
                    File(directory, "cmdline")
                        .readBytes()
                        .toString(Charsets.UTF_8)
                        .replace('\u0000', ' ')
                }.getOrNull() ?: return@mapNotNull null
            pid.takeIf {
                commandLine.contains(prootMarker) &&
                    commandLine.contains(runtimeMarker)
            }
        }
        .sorted()
        .toList()
}

private const val RESIDUAL_STOP_TIMEOUT_SECONDS = 3L

private const val OPENCODE_BINARY = "/usr/local/bin/opencode"

/**
 * PIDs of PRoot roots running `opencode serve --port <port>` inside [runtimeDirectory].
 *
 * Narrower than [findManagedRuntimeRootPids], which matches every sandbox process: this one only
 * matches the server command line the launcher itself builds, so a residual server can be replaced
 * without ending the user's Claude Code, Codex or terminal sessions.
 */
internal fun findResidualOpenCodeServerPids(
    runtimeDirectory: File,
    port: Int,
    procRoot: File = File("/proc"),
    prootMarker: String = EmbeddedCommandSuite.PROOT_LIBRARY_NAME,
): List<Long> {
    val runtimeMarker = runtimeDirectory.absolutePath
    val portArgument = port.toString()
    return procRoot.listFiles()
        .orEmpty()
        .asSequence()
        .filter(File::isDirectory)
        .mapNotNull { directory ->
            val pid = directory.name.toLongOrNull() ?: return@mapNotNull null
            val arguments =
                runCatching {
                    File(directory, "cmdline")
                        .readBytes()
                        .toString(Charsets.UTF_8)
                        .split('\u0000')
                }.getOrNull() ?: return@mapNotNull null
            val binaryIndex = arguments.indexOf(OPENCODE_BINARY)
            val portIndex = arguments.indexOf("--port")
            pid.takeIf {
                arguments.any { it.contains(prootMarker) } &&
                    arguments.any { it.contains(runtimeMarker) } &&
                    binaryIndex >= 0 &&
                    arguments.getOrNull(binaryIndex + 1) == "serve" &&
                    portIndex > binaryIndex &&
                    arguments.getOrNull(portIndex + 1) == portArgument
            }
        }
        .sorted()
        .toList()
}

/**
 * PIDs of MCP server processes reparented to init (PPid 1), i.e. spawned by an OpenCode server
 * that is no longer alive to own them.
 *
 * Both halves of the match matter. PPid 1 alone would also catch whatever Android itself
 * reparented there, so the command line must look like an MCP server launch; the command line
 * alone would catch the MCP servers of a server that is still running, so the parent must
 * already be gone. The shapes covered are the ones this runtime produces: an entrypoint with
 * `-mcp` in its path or name (`andcode-*-mcp.py`, `linejs-mcp`, a `uv`-cached `...-mcp` binary,
 * a `uv tool uvx ...-mcp` wrapper), a Python module (`-m note_mcp`), or a bare `mcp` subcommand
 * (`node linejs mcp`). Children of a matched process (the Python under a `uvx` wrapper) have a
 * living parent and are collected by the caller's tree walk, not here.
 */
internal fun findOrphanedOpenCodeMcpPids(
    procRoot: File = File("/proc"),
): List<Long> =
    procRoot.listFiles()
        .orEmpty()
        .asSequence()
        .filter(File::isDirectory)
        .mapNotNull { directory ->
            val pid = directory.name.toLongOrNull() ?: return@mapNotNull null
            if (pid == 1L) return@mapNotNull null
            val statusText =
                runCatching { File(directory, "status").readText() }.getOrNull() ?: return@mapNotNull null
            if (parseParentProcessId(statusText) != 1L) return@mapNotNull null
            val arguments =
                runCatching {
                    File(directory, "cmdline")
                        .readBytes()
                        .toString(Charsets.UTF_8)
                        .split('\u0000')
                        .filter(String::isNotEmpty)
                }.getOrNull() ?: return@mapNotNull null
            pid.takeIf { looksLikeOpenCodeMcpServer(arguments) }
        }
        .sorted()
        .toList()

internal fun looksLikeOpenCodeMcpServer(arguments: List<String>): Boolean {
    if (arguments.isEmpty()) return false
    if (arguments.any { it.contains("-mcp") }) return true
    if (arguments.any { it == "mcp" }) return true
    return arguments.zipWithNext().any { (flag, module) -> flag == "-m" && module.contains("_mcp") }
}

internal fun processId(process: Process): Long? {
    val methodValue =
        runCatching {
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
    serverPassword: String? = null,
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
        // Only on a metered network: OpenCode then skips downloading models.dev/api.json at start
        // and uses its cached copy (or the snapshot in the binary). On Wi-Fi the fetch stays on so
        // newly released models still show up without an OpenCode update.
        //
        // The same goes for language servers (#567). OpenCode downloads one the first time a reply
        // touches a matching file - kotlin-lsp alone is a zip of several hundred MB - and when the
        // guest has no `unzip` (the default install) the extraction fails, so the next server start
        // downloads it all over again. Servers already installed keep working.
        if (meteredNetwork) {
            put("OPENCODE_DISABLE_MODELS_FETCH", "true")
            put("OPENCODE_DISABLE_LSP_DOWNLOAD", "true")
        }
        put("USE_BUILTIN_RIPGREP", "0")
        githubToken?.takeIf(String::isNotBlank)?.let {
            put("OPENCODE_GITHUB_TOKEN", it)
            put("GH_TOKEN", it)
        }
        // Without this the server's HTTP API is unauthenticated on a loopback port any other app
        // with INTERNET can reach; see LocalServerAuth.
        serverPassword?.takeIf(String::isNotBlank)?.let {
            put(LocalServerAuth.PASSWORD_ENV, it)
            put("OPENCODE_SERVER_USERNAME", LocalServerAuth.USERNAME)
        }
    }

/**
 * The instruction files OpenCode is launched with: the AndCode environment blurb, and the
 * system-prompt preset the user selected (see [applyOpenCodeSystemPrompt]).
 *
 * Only the paths are fixed here, at launch. OpenCode re-reads each file's content per turn, so
 * switching presets does not need a restart - but adding this second path to an already-running
 * server does, which is why a preset selected before the first restart after an update does
 * nothing.
 */
private const val AND_CODE_OPENCODE_CONFIG_CONTENT =
    "{\"instructions\":[\"/root/.config/opencode/and-code-context.md\"," +
        "\"/root/.config/opencode/and-code-system-prompt.md\"]}"
