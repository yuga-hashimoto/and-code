package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

data class LocalRuntimeProcessMetrics(
    val pid: Long?,
    val rssBytes: Long?,
    val uptimeMillis: Long,
    val restartCount: Int = 0,
    val lastExitCode: Int? = null,
    val lastExitAtMillis: Long? = null,
)

data class LocalRuntimeCommandResult(
    val exitCode: Int,
    val output: String,
)

data class LocalRuntimeToolDefinition(
    val id: String,
    val label: String,
    val command: String,
)

data class LocalRuntimeToolCheck(
    val id: String,
    val label: String,
    val available: Boolean,
    val detail: String,
)

data class LocalRuntimeDiagnostics(
    val status: LocalRuntimeStatus,
    val version: String?,
    val abi: String,
    val runtimeBytes: Long,
    val freeBytes: Long,
    val process: LocalRuntimeProcessMetrics?,
    val tools: List<LocalRuntimeToolCheck>,
    val logTail: String,
    val collectedAtMillis: Long,
    val restartCount: Int = 0,
    val lastExitCode: Int? = null,
    val lastExitAtMillis: Long? = null,
    val storageScanning: Boolean = false,
)

@Suppress("LongParameterList")
class LocalRuntimeDiagnosticsCollector(
    private val runtimeDirectory: File,
    private val abi: String,
    private val statusProvider: () -> LocalRuntimeStatus,
    private val freeBytesProvider: () -> Long = {
        runtimeDirectory.parentFile?.usableSpace ?: runtimeDirectory.usableSpace
    },
    private val processMetricsProvider: () -> LocalRuntimeProcessMetrics?,
    private val commandExecutor: (LocalRuntimeToolDefinition) -> LocalRuntimeCommandResult,
    private val installedToolGroupsProvider: () -> Set<DevelopmentToolGroup> = { emptySet() },
    /**
     * Whether the Linux environment exists, whatever the agents in it
     * ([LocalRuntimeManager.runtimeEnvironmentInstalled]). It is checked separately from the status,
     * which reports [LocalRuntimeStatus.NotInstalled] for an environment set up without OpenCode
     * (for Claude Code or Codex only) because the status describes the OpenCode server.
     */
    private val environmentInstalledProvider: () -> Boolean = { false },
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val maxLogCharacters: Int = 12_000,
    private val messages: LocalRuntimeMessages = LocalRuntimeMessages,
) {
    init {
        require(maxLogCharacters >= 0)
    }

    private data class CachedChecks(
        val installed: Boolean,
        val toolGroups: Set<DevelopmentToolGroup>,
        val version: String?,
        val bytes: Long,
        val tools: List<LocalRuntimeToolCheck>,
    )

    private var cachedChecks: CachedChecks? = null

    private val scanMutex = Mutex()

    fun collect(): LocalRuntimeDiagnostics = runBlocking { collectForScreen(force = true) {} }

    // Serialize scans and reuse completed checks when reopening the screen.
    internal suspend fun collectForScreen(
        force: Boolean,
        onProgress: (LocalRuntimeDiagnostics) -> Unit,
    ): LocalRuntimeDiagnostics =
        scanMutex.withLock {
            val status = statusProvider()
            // An environment without OpenCode still has Git, Bash and the rest: check them rather than
            // reporting every tool as not installed.
            val installed =
                status !is LocalRuntimeStatus.UnsupportedAbi &&
                    (status !is LocalRuntimeStatus.NotInstalled || environmentInstalledProvider())
            val toolGroups = installedToolGroupsProvider()
            val cached =
                cachedChecks?.takeIf {
                    !force && it.installed == installed && it.toolGroups == toolGroups && it.version == status.versionOrNull()
                }
            val metrics = processMetricsProvider()
            val snapshot =
                LocalRuntimeDiagnostics(
                    status = status,
                    version = status.versionOrNull(),
                    abi = abi,
                    runtimeBytes = cached?.bytes ?: 0L,
                    storageScanning = cached == null,
                    freeBytes = freeBytesProvider().coerceAtLeast(0L),
                    process = metrics,
                    tools = cached?.tools.orEmpty(),
                    logTail = readLogTail(),
                    collectedAtMillis = nowMillis(),
                    restartCount = metrics?.restartCount ?: 0,
                    lastExitCode = metrics?.lastExitCode,
                    lastExitAtMillis = metrics?.lastExitAtMillis,
                )
            if (cached != null) return@withLock snapshot

            // Only the file walk runs alongside the guest shell. The shell serializes commands.
            coroutineScope {
                var current = snapshot
                val lock = Any()

                fun publish(change: (LocalRuntimeDiagnostics) -> LocalRuntimeDiagnostics) {
                    synchronized(lock) {
                        current = change(current)
                        onProgress(current)
                    }
                }

                onProgress(snapshot)
                val storage =
                    async(Dispatchers.IO) {
                        val bytes =
                            if (runtimeDirectory.isDirectory) {
                                runtimeDirectory.recursiveFileBytes(checkActive = { ensureActive() }) { total ->
                                    publish { it.copy(runtimeBytes = total) }
                                }
                            } else {
                                0L
                            }
                        publish { it.copy(runtimeBytes = bytes, storageScanning = false) }
                        bytes
                    }
                for (definition in toolDefinitions(toolGroups)) {
                    ensureActive()
                    val result = checkTool(definition, installed)
                    ensureActive()
                    publish { it.copy(tools = it.tools + result) }
                }
                val bytes = storage.await()
                cachedChecks = CachedChecks(installed, toolGroups, snapshot.version, bytes, current.tools)
                current
            }
        }

    private fun checkTool(
        definition: LocalRuntimeToolDefinition,
        installed: Boolean,
    ): LocalRuntimeToolCheck {
        if (!installed) {
            return LocalRuntimeToolCheck(
                id = definition.id,
                label = displayLabel(definition),
                available = false,
                detail = messages.diagnosticsToolNotInstalled,
            )
        }
        return runCatching { commandExecutor(definition) }
            .fold(
                onSuccess = { result ->
                    LocalRuntimeToolCheck(
                        id = definition.id,
                        label = displayLabel(definition),
                        available = result.exitCode == 0,
                        detail =
                            result.output.trim().ifBlank {
                                if (result.exitCode == 0) {
                                    messages.diagnosticsToolAvailable
                                } else {
                                    messages.diagnosticsToolExitCode(
                                        result.exitCode,
                                    )
                                }
                            },
                    )
                },
                onFailure = { error ->
                    LocalRuntimeToolCheck(
                        id = definition.id,
                        label = displayLabel(definition),
                        available = false,
                        detail = error.message?.takeIf(String::isNotBlank) ?: messages.diagnosticsToolCheckFailed,
                    )
                },
            )
    }

    private fun displayLabel(definition: LocalRuntimeToolDefinition): String =
        if (definition.id == "ca-certificates") messages.diagnosticsCaCertificates else definition.label

    private fun readLogTail(): String {
        if (maxLogCharacters == 0) return ""
        val logsDirectory = File(runtimeDirectory, "logs")
        if (!logsDirectory.isDirectory) return ""
        val combined =
            logsDirectory
                .listFiles()
                .orEmpty()
                .asSequence()
                .filter { it.isFile && it.extension.equals("log", ignoreCase = true) }
                .sortedBy { it.name }
                .joinToString(separator = "\n") { file -> readFileTail(file) }
        return combined.takeLast(maxLogCharacters)
    }

    private fun readFileTail(file: File): String =
        runCatching {
            RandomAccessFile(file, "r").use { input ->
                val requestedBytes = maxLogCharacters.toLong() * MAX_UTF8_BYTES_PER_CHARACTER
                val start = (input.length() - requestedBytes).coerceAtLeast(0L)
                input.seek(start)
                val byteCount = (input.length() - start).toInt()
                val bytes = ByteArray(byteCount)
                input.readFully(bytes)
                bytes.toString(Charsets.UTF_8).takeLast(maxLogCharacters)
            }
        }.getOrElse { error ->
            "${file.name}: ${error.message.orEmpty()}"
        }

    companion object {
        private const val MAX_UTF8_BYTES_PER_CHARACTER = 4L

        internal fun toolDefinitions(installedGroups: Set<DevelopmentToolGroup>): List<LocalRuntimeToolDefinition> {
            val enabledIds = installedGroups.flatMapTo(mutableSetOf()) { it.diagnosticToolIds }
            return REQUIRED_TOOLS + OPTIONAL_TOOLS.filter { it.id in enabledIds }
        }

        val REQUIRED_TOOLS =
            listOf(
                LocalRuntimeToolDefinition("opencode", "OpenCode", "/usr/local/bin/opencode --version"),
                LocalRuntimeToolDefinition("git", "Git", "git --version"),
                LocalRuntimeToolDefinition("bash", "Bash", "bash --version | head -n 1"),
                LocalRuntimeToolDefinition("curl", "curl", "curl --version | head -n 1"),
                LocalRuntimeToolDefinition("ssh", "SSH", "ssh -V"),
                LocalRuntimeToolDefinition("rg", "ripgrep", "rg --version | head -n 1"),
                LocalRuntimeToolDefinition(
                    "ca-certificates",
                    "CA certificates",
                    "test -s /etc/ssl/certs/ca-certificates.crt && echo installed",
                ),
                LocalRuntimeToolDefinition("adb", "ADB", "adb version | head -n 1"),
                LocalRuntimeToolDefinition("python3", "Python", "python3 --version"),
            )

        val OPTIONAL_TOOLS =
            listOf(
                LocalRuntimeToolDefinition("java", "Java", "java -version 2>&1 | head -n 1"),
                LocalRuntimeToolDefinition("gradle", "Gradle", "gradle --version 2>&1 | head -n 1"),
                LocalRuntimeToolDefinition("node", "Node.js", "node --version"),
                LocalRuntimeToolDefinition("npm", "npm", "npm --version"),
                LocalRuntimeToolDefinition("go", "Go", "go version"),
                LocalRuntimeToolDefinition("make", "Make", "make --version | head -n 1"),
                LocalRuntimeToolDefinition("gcc", "GCC", "gcc --version | head -n 1"),
            )
    }
}

internal fun readDirectChildPids(
    parentPid: Long,
    procRoot: File = File("/proc"),
): List<Long> {
    val standardChildren = File(procRoot, "$parentPid/task/$parentPid/children")
    if (standardChildren.isFile) {
        val fromFile =
            runCatching {
                standardChildren.readText()
                    .trim()
                    .split(Regex("\\s+"))
                    .mapNotNull(String::toLongOrNull)
                    .sorted()
            }.getOrNull()
        // An empty result must not shortcut the scan below: the children file is missing on some
        // Android kernels, and for PRoot-traced guest processes it does not list the guest's
        // children at all. Returning that empty list used to silently truncate every tree walk
        // built on this (termination, residual cleanup), which is how MCP servers spawned by a
        // stopped OpenCode server survived as orphans. A genuinely childless process simply scans
        // back empty, so falling through costs one /proc sweep, nothing more.
        if (!fromFile.isNullOrEmpty()) return fromFile
    }

    return procRoot.listFiles()
        .orEmpty()
        .asSequence()
        .filter(File::isDirectory)
        .mapNotNull { directory ->
            val pid = directory.name.toLongOrNull() ?: return@mapNotNull null
            val statusText =
                runCatching {
                    File(directory, "status").readText()
                }.getOrNull() ?: return@mapNotNull null
            pid.takeIf { parseParentProcessId(statusText) == parentPid }
        }
        .sorted()
        .toList()
}

internal fun parseParentProcessId(statusText: String): Long? =
    statusText.lineSequence()
        .firstOrNull { it.startsWith("PPid:") }
        ?.substringAfter("PPid:")
        ?.trim()
        ?.substringBefore(' ')
        ?.toLongOrNull()

internal fun totalResidentSetBytes(
    rootPid: Long,
    statusReader: (Long) -> String?,
    childrenReader: (Long) -> List<Long>,
): Long? {
    val pending = ArrayDeque<Long>().apply { add(rootPid) }
    val visited = mutableSetOf<Long>()
    var total = 0L
    var found = false
    while (pending.isNotEmpty()) {
        val pid = pending.removeFirst()
        if (!visited.add(pid)) continue
        statusReader(pid)?.let(::parseResidentSetBytes)?.let { rssBytes ->
            total += rssBytes
            found = true
        }
        childrenReader(pid).forEach(pending::addLast)
    }
    return total.takeIf { found }
}

internal fun parseResidentSetBytes(statusText: String): Long? {
    val valueKb =
        statusText.lineSequence()
            .firstOrNull { it.startsWith("VmRSS:") }
            ?.substringAfter("VmRSS:")
            ?.trim()
            ?.substringBefore(' ')
            ?.toLongOrNull()
    return valueKb?.times(1024L)
}

/**
 * Bytes of the regular files under this directory. Symbolic links are neither followed nor
 * counted. Following them over-counts badly in the guest. OpenJDK ships
 * `jre -> .` links, which a walk that follows links descends into again and again until the
 * kernel's link limit stops it, counting the JDK about 40 times (a 3 GB runtime showed as 36 GB).
 * PRoot also stores hard links as symbolic links, and following those counts the file twice.
 *
 * The folders in [except] are left out.
 */
internal fun File.recursiveFileBytes(
    nowNanos: () -> Long = System::nanoTime,
    checkActive: () -> Unit = {},
    except: Set<File> = emptySet(),
    onProgress: (Long) -> Unit,
): Long {
    var lastReport = nowNanos()
    var total = 0L
    Files.walkFileTree(
        toPath(),
        object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(
                directory: Path,
                attrs: BasicFileAttributes,
            ): FileVisitResult = if (directory.toFile() in except) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

            override fun visitFile(
                file: Path,
                attrs: BasicFileAttributes,
            ): FileVisitResult {
                checkActive()
                if (attrs.isRegularFile) {
                    total += attrs.size()
                    val now = nowNanos()
                    if (now - lastReport >= 120_000_000L) {
                        onProgress(total)
                        lastReport = now
                    }
                }
                return FileVisitResult.CONTINUE
            }

            // An unreadable entry is left out of the total rather than failing the whole report.
            override fun visitFileFailed(
                file: Path,
                exc: IOException,
            ): FileVisitResult {
                checkActive()
                return FileVisitResult.CONTINUE
            }

            // So is a directory whose listing fails part-way (the default rethrows).
            override fun postVisitDirectory(
                dir: Path,
                exc: IOException?,
            ): FileVisitResult {
                checkActive()
                return FileVisitResult.CONTINUE
            }
        },
    )
    return total
}

private fun LocalRuntimeStatus.versionOrNull(): String? =
    when (this) {
        is LocalRuntimeStatus.Ready -> version
        is LocalRuntimeStatus.Updating -> currentVersion
        else -> null
    }
