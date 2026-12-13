package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

@Serializable
data class LocalRuntimeMetadata(
    @SerialName("version") val version: String,
    @SerialName("port") val port: Int,
    @SerialName("installedAt") val installedAt: Long,
    @SerialName("runtimeVersion") val runtimeVersion: String = "legacy",
    @SerialName("abi") val abi: String = "unknown",
    /**
     * Agents provisioned into the sandbox, by [LocalAgent.id].
     *
     * Defaulted to OpenCode so runtimes installed before agents became selectable keep reporting
     * the agent they actually contain.
     */
    @SerialName("components") val components: Set<String> = setOf(LocalAgent.OPEN_CODE.id),
    /** Legacy runtimes installed the complete Alpine toolchain, but not its Debian equivalent. */
    @SerialName("fullDevelopmentToolsInstalled") val fullDevelopmentToolsInstalled: Boolean = true,
    @SerialName("fullDebianDevelopmentToolsInstalled") val fullDebianDevelopmentToolsInstalled: Boolean = false,
) {
    fun has(agent: LocalAgent): Boolean = agent.id in components

    fun hasFullDevelopmentTools(): Boolean =
        fullDevelopmentToolsInstalled && (!has(LocalAgent.ANTIGRAVITY) || fullDebianDevelopmentToolsInstalled)

    fun with(agent: LocalAgent): LocalRuntimeMetadata = copy(components = components + agent.id)

    fun without(agent: LocalAgent): LocalRuntimeMetadata = copy(components = components - agent.id)
}

class LocalRuntimeManager(
    private val runtimeDirectory: File,
    private val abi: String,
    private val portProbe: (Int) -> Boolean = ::defaultPortProbe,
    private val installer: LocalRuntimeInstaller? = null,
    private val processLauncher: LocalRuntimeProcessLauncher? = null,
    /** Whether the server process we started is still alive, independent of whether it answers. */
    private val processAlive: () -> Boolean = { processLauncher?.isRunning() == true },
    private val updateEngine: LocalRuntimeUpdateEngine? = null,
    private val runtimeOperations: LocalRuntimeOperations? = null,
    /**
     * The system-prompt preset OpenCode should start with, read at start time.
     *
     * Written here rather than only from a collector watching [state]: the collector runs after
     * [LocalRuntimeStatus.Ready] is published, so the first turn of a freshly started runtime - one
     * whose guest filesystem a reinstall has just replaced - could go out before the file existed
     * and silently miss the preset.
     */
    private val systemPrompt: () -> String? = { null },
    private val messages: LocalRuntimeMessages = LocalRuntimeMessages,
) {
    private val json: Json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }
    private val operationMutex = Mutex()
    private val stateLock = Any()
    private val mutableState = MutableStateFlow(computeStatus())
    val state: StateFlow<LocalRuntimeStatus> = mutableState.asStateFlow()

    private val mutableProcessExits = MutableSharedFlow<Unit>(extraBufferCapacity = 16)

    /**
     * Emits whenever a running local OpenCode server process exits or is stopped, so observers can
     * settle sessions whose in-memory turn loop died with that process.
     */
    val processExits: SharedFlow<Unit> = mutableProcessExits.asSharedFlow()

    @Volatile
    private var onExitCallback: ((Int?, Long?, Long) -> Unit)? = null

    private val mutableLastOperation = MutableStateFlow<LocalRuntimeOperationResult?>(null)
    val lastOperation: StateFlow<LocalRuntimeOperationResult?> = mutableLastOperation.asStateFlow()

    init {
        processLauncher?.setOnExit { exitCode, pid, uptime ->
            mutableProcessExits.tryEmit(Unit)
            onExitCallback?.invoke(exitCode, pid, uptime)
        }
    }

    private fun updateState(next: LocalRuntimeStatus): LocalRuntimeStatus =
        synchronized(stateLock) {
            mutableState.value = next
            next
        }

    private fun isProcessRunning(): Boolean =
        mutableState.value is LocalRuntimeStatus.Ready ||
            processAlive() ||
            (currentMetadataForOperation()?.port?.let(portProbe) == true)

    fun status(): LocalRuntimeStatus {
        val operation = mutableState.value
        if (
            operation is LocalRuntimeStatus.Installing ||
            operation is LocalRuntimeStatus.Starting ||
            operation is LocalRuntimeStatus.Updating
        ) {
            return operation
        }
        val computed = computeStatus()
        val died =
            synchronized(stateLock) {
                val previous = mutableState.value
                mutableState.value = computed
                previous is LocalRuntimeStatus.Ready && computed !is LocalRuntimeStatus.Ready
            }
        if (died) mutableProcessExits.tryEmit(Unit)
        return computed
    }

    fun installedPort(): Int? = readMetadata()?.port

    /**
     * The basic-auth secret protecting the on-device OpenCode server, or null when nothing is
     * installed. See [LocalServerAuth] for why the server is not reachable without it.
     */
    fun localServerPassword(): String? = readMetadata()?.let { LocalServerAuth.password(runtimeDirectory) }

    fun isHealthy(): Boolean = installedPort()?.let(portProbe) == true

    fun setOnExit(callback: ((Int?, Long?, Long) -> Unit)?) {
        onExitCallback = callback
    }

    fun lastExitCode(): Int? = processLauncher?.exitRecord()?.first

    fun lastExitAtMillis(): Long? = processLauncher?.exitRecord()?.second

    fun restartCount(): Int = processLauncher?.restartCount() ?: 0

    suspend fun installAndStart(
        agents: Set<LocalAgent> = setOf(LocalAgent.OPEN_CODE),
        installFullDevelopmentTools: Boolean = false,
    ): Result<LocalRuntimeStatus.Ready> =
        operationMutex.withLock {
            val configuredInstaller =
                installer
                    ?: return@withLock Result.failure(IllegalStateException("Local runtime installer is not configured"))
            runCatching {
                val installed =
                    configuredInstaller.install(agents, installFullDevelopmentTools) { progress, step, agent ->
                        updateState(LocalRuntimeStatus.Installing(progress, step, agent))
                    }
                updateState(LocalRuntimeStatus.Stopped(installed.metadata.version, installed.metadata.port))
                startInstalled(installed)
            }.onFailure { error ->
                updateState(
                    LocalRuntimeStatus.Broken(
                        error.message ?: messages.installFailed,
                    ),
                )
            }
        }

    suspend fun start(): Result<LocalRuntimeStatus.Ready> =
        operationMutex.withLock {
            startLocked()
        }

    suspend fun ensureRunning(): Result<LocalRuntimeStatus.Ready> =
        withContext(Dispatchers.IO) {
            operationMutex.withLock {
                // A prior update/rollback can be interrupted (app killed mid-swap) in a way recovery
                // itself cannot repair - e.g. the expected binary for either version is simply gone.
                // Every other recovery caller in this class wraps the attempt; left bare here, that
                // exception used to escape ensureRunning() uncaught and crash the app on every
                // subsequent start of the local runtime.
                runCatching { updateEngine?.recover() }
                val metadata =
                    readMetadata()
                        ?: return@withLock Result.failure(IllegalStateException("Local runtime is not installed"))
                val bundledVersion = installer?.bundledOpenCodeVersion()
                if (updateEngine != null &&
                    bundledVersion != null &&
                    compareRuntimeVersions(metadata.version, bundledVersion) < 0
                ) {
                    val updated = updateToLatestLocked()
                    if (updated.isSuccess) return@withLock updated
                }
                // Same reasoning as computeStatus(): only restart a server that is genuinely gone. A
                // live process that missed a probe is busy, and stopping it here would end whatever it
                // was busy with.
                if (portProbe(metadata.port) || processAlive()) {
                    return@withLock Result.success(
                        LocalRuntimeStatus.Ready(metadata.version, metadata.port).also(::updateState),
                    )
                }
                processLauncher?.stop()
                startLocked()
            }
        }

    suspend fun stop(): Result<LocalRuntimeStatus.Stopped> =
        operationMutex.withLock {
            runCatching {
                val wasRunning = isProcessRunning()
                withContext(Dispatchers.IO) { processLauncher?.stop() }
                if (wasRunning) mutableProcessExits.tryEmit(Unit)
                val metadata = readMetadata() ?: error("Local runtime metadata is missing")
                LocalRuntimeStatus.Stopped(metadata.version, metadata.port).also(::updateState)
            }.onFailure { error ->
                updateState(
                    LocalRuntimeStatus.Broken(
                        error.message ?: messages.stopFailed,
                    ),
                )
            }
        }

    suspend fun restart(): Result<LocalRuntimeStatus.Ready> =
        withContext(Dispatchers.IO) {
            operationMutex.withLock {
                runCatching {
                    stopForOperation()
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    updateState(
                        LocalRuntimeStatus.Broken(
                            error.message ?: messages.stopFailed,
                        ),
                    )
                    return@withLock Result.failure(error)
                }
                startLocked()
            }
        }

    suspend fun deleteRuntime(): Result<LocalRuntimeStatus.NotInstalled> =
        operationMutex.withLock {
            runCatching {
                val wasRunning = isProcessRunning()
                withContext(Dispatchers.IO) {
                    processLauncher?.stop()
                    if (wasRunning) mutableProcessExits.tryEmit(Unit)
                    if (runtimeDirectory.exists()) {
                        require(deleteTreeWithoutFollowingLinks(runtimeDirectory)) {
                            messages.deleteIncomplete
                        }
                    }
                }
                mutableLastOperation.value = null
                LocalRuntimeStatus.NotInstalled.also(::updateState)
            }.onFailure { error ->
                updateState(
                    LocalRuntimeStatus.Broken(
                        error.message ?: messages.deleteFailed,
                    ),
                )
            }
        }

    suspend fun reinstall(): Result<LocalRuntimeStatus.Ready> =
        operationMutex.withLock {
            val wasRunning = isProcessRunning()
            withContext(Dispatchers.IO) { processLauncher?.stop() }
            if (wasRunning) mutableProcessExits.tryEmit(Unit)
            val previousMetadata = readMetadata()
            File(runtimeDirectory, METADATA_FILE).delete()
            val configuredInstaller =
                installer
                    ?: return@withLock Result.failure(IllegalStateException("Local runtime installer is not configured"))
            runCatching {
                val options = reinstallInstallOptions(previousMetadata)
                val installed =
                    configuredInstaller.install(
                        agents = options.agents,
                        installFullDevelopmentTools = options.installFullDevelopmentTools,
                        installFullDebianDevelopmentTools = options.installFullDebianDevelopmentTools,
                    ) { progress, step, agent ->
                        updateState(LocalRuntimeStatus.Installing(progress, step, agent))
                    }
                startInstalled(installed)
            }.onFailure { error ->
                updateState(
                    LocalRuntimeStatus.Broken(
                        error.message ?: messages.reinstallFailed,
                    ),
                )
            }
        }

    // UI readers must not wait on the installer's write lock during a long package download.
    fun fullDevelopmentToolsInstalled(): Boolean = readMetadata()?.hasFullDevelopmentTools() == true

    fun runtimeEnvironmentInstalled(): Boolean = readMetadata() != null && File(runtimeDirectory, "environment/rootfs").isDirectory

    suspend fun installFullDevelopmentTools(): Result<Unit> =
        operationMutex.withLock {
            val configuredInstaller =
                installer
                    ?: return@withLock Result.failure(IllegalStateException("Local runtime installer is not configured"))
            if (configuredInstaller.installedMetadata()?.hasFullDevelopmentTools() == true) {
                return@withLock Result.success(Unit)
            }
            mutableLastOperation.value = null
            val wasRunning = status() is LocalRuntimeStatus.Ready
            try {
                if (wasRunning) {
                    withContext(Dispatchers.IO) { processLauncher?.stop() }
                    mutableProcessExits.tryEmit(Unit)
                }
                configuredInstaller.installFullDevelopmentTools { progress, step, agent ->
                    updateState(LocalRuntimeStatus.Installing(progress, step, agent))
                }
                val installed = configuredInstaller.installedRuntime() ?: error("Local runtime is not installed")
                if (wasRunning) {
                    startInstalled(installed)
                } else {
                    updateState(LocalRuntimeStatus.Stopped(installed.metadata.version, installed.metadata.port))
                }
                mutableLastOperation.value = null
                Result.success(Unit)
            } catch (error: Throwable) {
                // A failed optional-tool download must not turn an otherwise usable runtime into a
                // broken one. Restore the state it had before the attempt; the persistent APK cache
                // lets the next retry reuse packages that finished downloading.
                val restoreError =
                    withContext(NonCancellable) {
                        runCatching {
                            val installed = configuredInstaller.installedRuntime() ?: error("Local runtime is not installed")
                            if (wasRunning) {
                                startInstalled(installed)
                            } else {
                                updateState(LocalRuntimeStatus.Stopped(installed.metadata.version, installed.metadata.port))
                            }
                        }.exceptionOrNull()
                    }
                if (restoreError != null) {
                    error.addSuppressed(restoreError)
                    updateState(LocalRuntimeStatus.Broken(error.message ?: messages.installFailed))
                }
                if (error is CancellationException) throw error
                mutableLastOperation.value =
                    LocalRuntimeOperationResult.Failed(
                        operation = "development-tools-install",
                        message = error.message ?: messages.installFailed,
                    )
                Result.failure(error)
            }
        }

    suspend fun checkForUpdate(): Result<LocalRuntimeUpdateCheck> =
        operationMutex.withLock {
            val engine =
                updateEngine
                    ?: return@withLock Result.failure(IllegalStateException("Local runtime updater is not configured"))
            val metadata =
                currentMetadataForOperation()
                    ?: return@withLock Result.failure(IllegalStateException("Local runtime is not installed"))
            runCatching { engine.check(metadata.version, abi) }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    mutableLastOperation.value =
                        LocalRuntimeOperationResult.Failed(
                            operation = "update-check",
                            message = error.message ?: messages.updateCheckFailed,
                        )
                }
        }

    suspend fun rollbackVersion(): String? =
        operationMutex.withLock {
            updateEngine?.rollbackVersion()
        }

    suspend fun updateToLatest(): Result<LocalRuntimeStatus.Ready> =
        operationMutex.withLock {
            updateToLatestLocked()
        }

    suspend fun rollback(): Result<LocalRuntimeStatus.Ready> =
        operationMutex.withLock {
            rollbackLocked()
        }

    private suspend fun updateToLatestLocked(): Result<LocalRuntimeStatus.Ready> {
        val engine =
            updateEngine
                ?: return Result.failure(IllegalStateException("Local runtime updater is not configured"))
        val current =
            currentMetadataForOperation()
                ?: return Result.failure(IllegalStateException("Local runtime is not installed"))
        val check =
            runCatching { engine.check(current.version, abi) }
                .getOrElse { error ->
                    if (error is CancellationException) throw error
                    mutableLastOperation.value =
                        LocalRuntimeOperationResult.Failed(
                            "update-check",
                            error.message ?: messages.updateCheckFailed,
                        )
                    return Result.failure(error)
                }

        if (check is LocalRuntimeUpdateCheck.UpToDate) {
            val ready =
                if (portProbe(current.port)) {
                    LocalRuntimeStatus.Ready(current.version, current.port)
                        .also(::updateState)
                } else {
                    startForOperation()
                }
            mutableLastOperation.value = LocalRuntimeOperationResult.UpdateSkipped(current.version)
            return Result.success(ready)
        }

        val available = check as LocalRuntimeUpdateCheck.Available
        val targetVersion = available.release.version
        updateState(
            LocalRuntimeStatus.Updating(
                currentVersion = current.version,
                targetVersion = targetVersion,
                progress = null,
                step = messages.preparingUpdate(),
            ),
        )
        val prepared =
            runCatching {
                engine.prepare(available.release) { progress, step ->
                    updateState(
                        LocalRuntimeStatus.Updating(
                            currentVersion = current.version,
                            targetVersion = targetVersion,
                            progress = progress,
                            step = step,
                        ),
                    )
                }
            }.getOrElse { error ->
                restoreStateBeforeMutation(current)
                if (error is CancellationException) throw error
                mutableLastOperation.value =
                    LocalRuntimeOperationResult.Failed(
                        "update-prepare",
                        error.message ?: messages.updatePrepareFailed,
                    )
                return Result.failure(error)
            }

        return try {
            stopForOperation()
            engine.activate(prepared)
            val ready = startForOperation()
            engine.commit()
            updateState(ready)
            mutableLastOperation.value =
                LocalRuntimeOperationResult.Updated(
                    fromVersion = current.version,
                    toVersion = ready.version,
                )
            Result.success(ready)
        } catch (error: Throwable) {
            val recovery =
                withContext(NonCancellable) {
                    restoreAfterFailedMutation(
                        engine = engine,
                        fallbackMetadata = current,
                        attemptedVersion = targetVersion,
                        originalError = error,
                        rollbackOperation = false,
                    )
                }
            if (error is CancellationException) throw error
            recovery
        }
    }

    private suspend fun rollbackLocked(): Result<LocalRuntimeStatus.Ready> {
        val engine =
            updateEngine
                ?: return Result.failure(IllegalStateException("Local runtime updater is not configured"))
        val current =
            currentMetadataForOperation()
                ?: return Result.failure(IllegalStateException("Local runtime is not installed"))
        val targetVersion =
            runCatching { engine.rollbackVersion() }
                .getOrElse { error ->
                    if (error is CancellationException) throw error
                    mutableLastOperation.value =
                        LocalRuntimeOperationResult.Failed(
                            "rollback-check",
                            error.message ?: messages.rollbackCheckFailed,
                        )
                    return Result.failure(error)
                }
                ?: return Result.failure(IllegalStateException("Rollback version is unavailable"))

        updateState(
            LocalRuntimeStatus.Updating(
                currentVersion = current.version,
                targetVersion = targetVersion,
                progress = null,
                step = messages.rollingBackTo(targetVersion),
            ),
        )
        return try {
            stopForOperation()
            engine.rollback()
            val ready = startForOperation()
            engine.commit()
            updateState(ready)
            mutableLastOperation.value =
                LocalRuntimeOperationResult.RolledBack(
                    fromVersion = current.version,
                    toVersion = ready.version,
                )
            Result.success(ready)
        } catch (error: Throwable) {
            val recovery =
                withContext(NonCancellable) {
                    restoreAfterFailedMutation(
                        engine = engine,
                        fallbackMetadata = current,
                        attemptedVersion = targetVersion,
                        originalError = error,
                        rollbackOperation = true,
                    )
                }
            if (error is CancellationException) throw error
            recovery
        }
    }

    private suspend fun restoreAfterFailedMutation(
        engine: LocalRuntimeUpdateEngine,
        fallbackMetadata: LocalRuntimeMetadata,
        attemptedVersion: String,
        originalError: Throwable,
        rollbackOperation: Boolean,
    ): Result<LocalRuntimeStatus.Ready> {
        runCatching { stopForOperation() }
            .exceptionOrNull()
            ?.let(originalError::addSuppressed)
        val recoveryError = runCatching { engine.recover() }.exceptionOrNull()
        recoveryError?.let(originalError::addSuppressed)
        val restoredMetadata = currentMetadataForOperation() ?: fallbackMetadata
        val restart = runCatching { startForOperation() }
        return restart.fold(
            onSuccess = { ready ->
                updateState(ready)
                mutableLastOperation.value =
                    if (rollbackOperation) {
                        LocalRuntimeOperationResult.RollbackFailedRestored(
                            attemptedVersion = attemptedVersion,
                            restoredVersion = ready.version,
                            reason = originalError.message ?: messages.startAfterRollbackFailed,
                        )
                    } else {
                        LocalRuntimeOperationResult.AutomaticRollback(
                            failedVersion = attemptedVersion,
                            restoredVersion = ready.version,
                            reason = originalError.message ?: messages.startAfterUpdateFailed,
                        )
                    }
                Result.failure(originalError)
            },
            onFailure = { restartError ->
                originalError.addSuppressed(restartError)
                updateState(
                    LocalRuntimeStatus.Broken(
                        messages.restoredButCannotStart(restoredMetadata.version, restartError.message.orEmpty()),
                    ),
                )
                mutableLastOperation.value =
                    LocalRuntimeOperationResult.Failed(
                        operation = if (rollbackOperation) "rollback-recovery" else "update-recovery",
                        message = originalError.message ?: messages.restoreFailed,
                    )
                Result.failure(originalError)
            },
        )
    }

    private fun restoreStateBeforeMutation(metadata: LocalRuntimeMetadata) {
        updateState(
            if (portProbe(metadata.port)) {
                LocalRuntimeStatus.Ready(metadata.version, metadata.port)
            } else {
                LocalRuntimeStatus.Stopped(metadata.version, metadata.port)
            },
        )
    }

    private fun currentMetadataForOperation(): LocalRuntimeMetadata? = runtimeOperations?.currentMetadata() ?: readMetadata()

    private suspend fun stopForOperation() {
        val wasRunning = isProcessRunning()
        val operations = runtimeOperations
        if (operations != null) {
            operations.stop()
        } else {
            withContext(Dispatchers.IO) { processLauncher?.stop() }
        }
        if (wasRunning) mutableProcessExits.tryEmit(Unit)
    }

    private suspend fun startForOperation(): LocalRuntimeStatus.Ready {
        runtimeOperations?.let { return it.start() }
        val configuredInstaller =
            installer
                ?: error("Local runtime installer is not configured")
        val installed =
            configuredInstaller.installedRuntime()
                ?: error("Local runtime is not installed")
        return startInstalled(installed)
    }

    private suspend fun startLocked(): Result<LocalRuntimeStatus.Ready> =
        runCatching {
            updateEngine?.recover()
            runtimeOperations?.let { operations ->
                val ready = operations.start()
                updateState(ready)
                return@runCatching ready
            }
            val configuredInstaller =
                installer
                    ?: error("Local runtime installer is not configured")
            withContext(Dispatchers.IO) {
                configuredInstaller.recoverInterruptedActivation()
            }
            val installed =
                configuredInstaller.installedRuntime()
                    ?: error("Local runtime is not installed")
            startInstalled(installed)
        }.onFailure { error ->
            if (error is CancellationException) throw error
            updateState(
                LocalRuntimeStatus.Broken(
                    error.message ?: messages.startFailed,
                ),
            )
        }

    /**
     * Internal rather than private so [LocalRuntimeManagerTest] can drive the start ordering
     * directly: every public entry point reaches this through [LocalRuntimeInstaller], which needs a
     * `Context` a JVM unit test has no way to supply.
     */
    internal suspend fun startInstalled(installed: LocalRuntimeInstaller.InstalledRuntime): LocalRuntimeStatus.Ready =
        withContext(Dispatchers.IO) {
            val launcher =
                processLauncher
                    ?: error("Local runtime process launcher is not configured")
            updateState(
                LocalRuntimeStatus.Starting(
                    installed.metadata.version,
                    installed.metadata.port,
                ),
            )
            // Runtimes installed before the guest MCP provisioning existed pick it up here; the
            // call is idempotent and a failure must never block the runtime start.
            runCatching { installer?.provisionGuestCapabilitiesForExistingInstall() }
            // Before the server starts, so its first turn already reads the selected preset.
            applyOpenCodeSystemPrompt(installed.rootfs, systemPrompt())
            if (!portProbe(installed.metadata.port)) launcher.start(installed)
            val ready =
                LocalRuntimeStatus.Ready(
                    installed.metadata.version,
                    installed.metadata.port,
                )
            updateState(ready)
            ready
        }

    private fun computeStatus(): LocalRuntimeStatus {
        if (abi !in SUPPORTED_ABIS) return LocalRuntimeStatus.UnsupportedAbi(abi)
        val metadataFile = File(runtimeDirectory, METADATA_FILE)
        if (!metadataFile.isFile) return LocalRuntimeStatus.NotInstalled
        val metadata =
            runCatching {
                json.decodeFromString<LocalRuntimeMetadata>(metadataFile.readText())
            }.getOrElse { error ->
                return LocalRuntimeStatus.Broken("Runtime metadata is invalid: ${error.message}")
            }
        // A sandbox provisioned for Claude Code only is not a broken OpenCode install: OpenCode was
        // never asked for, so it is simply not installed and the UI should offer to add it.
        if (!metadata.has(LocalAgent.OPEN_CODE)) return LocalRuntimeStatus.NotInstalled
        val rootfs = File(runtimeDirectory, "environment/rootfs")
        val openCode = File(rootfs, "usr/local/bin/opencode")
        if (!rootfs.isDirectory || !openCode.isFile) {
            return LocalRuntimeStatus.Broken(messages.missingFiles)
        }
        if (metadata.version.isBlank() || metadata.port !in 1..65535) {
            return LocalRuntimeStatus.Broken("Runtime metadata contains invalid values")
        }
        if (portProbe(metadata.port)) return LocalRuntimeStatus.Ready(metadata.version, metadata.port)
        // A missed probe is not proof of death. Our own child process is: if it is still running,
        // the server exists and is merely too busy to answer, and restarting it would destroy work
        // in progress rather than recover anything.
        if (processAlive()) {
            return LocalRuntimeStatus.Ready(metadata.version, metadata.port)
        }
        return LocalRuntimeStatus.Stopped(metadata.version, metadata.port)
    }

    private fun readMetadata(): LocalRuntimeMetadata? {
        val metadataFile = File(runtimeDirectory, METADATA_FILE)
        if (!metadataFile.isFile) return null
        return runCatching {
            json.decodeFromString<LocalRuntimeMetadata>(metadataFile.readText())
        }.getOrNull()
    }

    companion object {
        private const val METADATA_FILE = "metadata.json"
        private val SUPPORTED_ABIS = setOf("arm64-v8a", "x86_64")

        /**
         * Timeout for the liveness probe.
         *
         * A loopback connect to a listening socket returns in well under a millisecond, so a
         * generous limit costs nothing while the server is healthy. It matters only when the device
         * is loaded — and the heaviest load this app produces is a Claude Code turn, a 250 MB
         * binary running under PRoot. At the previous 300 ms the probe missed under that load, the
         * watchdog read it as a dead server, and a perfectly healthy OpenCode was killed and
         * restarted. That is the "OpenCode keeps crashing" the logs never showed a crash for.
         */
        private const val PROBE_TIMEOUT_MILLIS = 2_500

        fun defaultPortProbe(port: Int): Boolean =
            runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", port), PROBE_TIMEOUT_MILLIS)
                }
                true
            }.getOrDefault(false)
    }
}

internal data class ReinstallInstallOptions(
    val agents: Set<LocalAgent>,
    val installFullDevelopmentTools: Boolean,
    val installFullDebianDevelopmentTools: Boolean,
)

internal fun reinstallInstallOptions(previousMetadata: LocalRuntimeMetadata?): ReinstallInstallOptions =
    ReinstallInstallOptions(
        agents =
            previousMetadata?.components
                ?.mapNotNull(LocalAgent::fromId)
                ?.toSet()
                ?.takeIf(Set<LocalAgent>::isNotEmpty)
                ?: setOf(LocalAgent.OPEN_CODE),
        installFullDevelopmentTools = previousMetadata?.fullDevelopmentToolsInstalled == true,
        installFullDebianDevelopmentTools = previousMetadata?.fullDebianDevelopmentToolsInstalled == true,
    )
