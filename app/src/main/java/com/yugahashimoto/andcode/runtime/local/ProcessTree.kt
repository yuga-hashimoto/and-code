package com.yugahashimoto.andcode.runtime.local

import java.io.File

/**
 * Kills a whole process tree when the JVM only holds a handle to its root.
 *
 * `Process.destroy()`/`destroyForcibly()` signals a single OS process - the native PRoot binary.
 * Confirmed on a real device: killing that process, even with SIGKILL sent directly (not through the
 * JVM), left the guest processes it had exec'd into (`script`, `agy`) alive and reparented to init,
 * indefinitely - six such orphaned sign-in sessions accumulated over repeated attempts and kept
 * contending with every new one. PRoot's `--kill-on-exit` only cleans up when PRoot itself decides to
 * exit on its own terms; it is not a reaction to being killed from outside.
 *
 * Not specific to Antigravity: anything launched as a PRoot guest process needs this to be stopped,
 * the interactive terminal's shell (and the dev servers it started) included.
 *
 * [processId], [processTreePostOrder] and [readDirectChildPids] already exist in this package for
 * `LocalRuntimeProcessLauncher`'s equivalent OpenCode/Claude cleanup; this reuses them rather than
 * re-walking `/proc` a second way.
 */
internal fun killProcessTree(
    process: Process,
    processSignal: (Long) -> Unit = { pid -> android.os.Process.killProcess(pid.toInt()) },
) {
    // The id of a process that has ended can belong to another one by now.
    if (!process.isAlive) return
    val rootPid = processId(process) ?: return
    processTreePostOrder(rootPid) { pid -> readDirectChildPids(pid) }
        .forEach { pid ->
            if (pid == rootPid && !process.isAlive) return@forEach
            runCatching { processSignal(pid) }
        }
}

/**
 * Kills MCP servers that outlived the agent process that spawned them.
 *
 * When an agent process (the local OpenCode server today, an ACP stdio bridge tomorrow) dies
 * without a tree kill running first - killed under memory pressure, crashed - its MCP children
 * are reparented to init and every tree walk from a root misses them. Most exit on stdin EOF,
 * but a server launched through `uv tool uvx` does not: observed on a real device, such pairs
 * accumulated across restarts (~120 MB each, at oom_score_adj 0 so the low-memory killer never
 * reclaimed them) while the healthier agent process next to them was killed instead - sessions
 * ending mid-turn with no error in any log. A process reparented to init has no living owner,
 * so the only orphans this sweeps are ones nobody can still be using; [findOrphanedMcpServerPids]
 * holds the shape match that keeps it that narrow. Call it before launching a replacement
 * agent process: that is the one moment the previous generation's orphans can be reclaimed.
 */
internal fun killOrphanedMcpServers(
    procRoot: File = File("/proc"),
    processSignal: (Long) -> Unit = { pid -> android.os.Process.killProcess(pid.toInt()) },
) {
    findOrphanedMcpServerPids(procRoot)
        .flatMap { rootPid -> processTreePostOrder(rootPid) { pid -> readDirectChildPids(pid, procRoot) } }
        .distinct()
        .forEach { pid -> runCatching { processSignal(pid) } }
}

/**
 * PIDs of MCP server processes reparented to init (PPid 1), i.e. spawned by an agent process
 * that is no longer alive to own them.
 *
 * Both halves of the match matter. PPid 1 alone would also catch whatever Android itself
 * reparented there, so the command line must look like an MCP server launch; the command line
 * alone would catch the MCP servers of an agent that is still running, so the parent must
 * already be gone. The shapes covered are the ones this runtime produces: an entrypoint with
 * `-mcp` in its path or name (`andcode-*-mcp.py`, `linejs-mcp`, a `uv`-cached `...-mcp` binary,
 * a `uv tool uvx ...-mcp` wrapper), a Python module (`-m note_mcp`), or a bare `mcp` subcommand
 * (`node linejs mcp`). Children of a matched process (the Python under a `uvx` wrapper) have a
 * living parent and are collected by the caller's tree walk, not here.
 */
internal fun findOrphanedMcpServerPids(procRoot: File = File("/proc")): List<Long> =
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
            pid.takeIf { looksLikeMcpServerCommand(arguments) }
        }
        .sorted()
        .toList()

internal fun looksLikeMcpServerCommand(arguments: List<String>): Boolean {
    // Only the launch positions count: the program itself, the script or module an interpreter
    // runs, the package a runner fetches, and a subcommand right after the entry. A detached job
    // of the user's whose other arguments happen to mention MCP (a `-mcp.json` config, a
    // `my-mcp-project/` folder in a path) is not an MCP server and must survive.
    val program = arguments.firstOrNull()?.substringAfterLast('/') ?: return false
    val rest = arguments.drop(1)
    return when {
        PACKAGE_RUNNER.matches(program) ->
            // `uv tool uvx --python 3.13 <package>`: option values sit between the runner and the
            // package, so any positional that names an `-mcp` package counts.
            rest.any { !it.startsWith("-") && it !in RUNNER_SUBCOMMANDS && it.isMcpEntry() }
        INTERPRETER.matches(program) -> {
            val moduleFlag = rest.indexOf("-m")
            val entryIndex = rest.indexOfFirst { !it.startsWith("-") }
            if (moduleFlag >= 0 && (entryIndex < 0 || moduleFlag < entryIndex)) {
                rest.getOrNull(moduleFlag + 1)?.contains("_mcp") == true
            } else {
                entryIndex >= 0 && (rest[entryIndex].isMcpEntry() || rest.getOrNull(entryIndex + 1) == "mcp")
            }
        }
        else -> program.contains("-mcp") || rest.firstOrNull() == "mcp"
    }
}

private fun String.isMcpEntry(): Boolean = trimEnd('/').substringAfterLast('/').contains("-mcp")

private val INTERPRETER = Regex("python[0-9.]*|node|nodejs|bun|deno")
private val PACKAGE_RUNNER = Regex("uv|uvx|npx|pipx")
private val RUNNER_SUBCOMMANDS = setOf("tool", "run", "uvx", "exec", "x")
