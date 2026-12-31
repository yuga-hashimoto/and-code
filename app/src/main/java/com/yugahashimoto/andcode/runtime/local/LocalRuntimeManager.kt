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

@Serializable
data class LocalRuntimeMetadata(
    @SerialName("version") val version: String,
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
    /** Installed Alpine tool group ids, or null in older metadata files (derived from [fullDevelopmentToolsInstalled]). */
    @SerialName("installedToolGroups") val installedToolGroups: Set<String>? = null,
    /** Installed Debian tool group ids, or null in older metadata files (derived from [fullDebianDevelopmentToolsInstalled]). */
    @SerialName("installedDebianToolGroups") val installedDebianToolGroups: Set<String>? = null,
    /** Installed tool group ids unticked by the user to be left out at the next rebuild. */
    @SerialName("excludedToolGroupsOnRebuild") val excludedToolGroupsOnRebuild: Set<String> = emptySet(),
    /** Whether the user has chosen tool groups before, so that "none" is told apart from "not chosen yet". */
    @SerialName("toolGroupsChosen") val toolGroupsChosen: Boolean = false,
) {
    fun has(agent: LocalAgent): Boolean = agent.id in components

    fun installedAlpineToolGroups(): Set<DevelopmentToolGroup> =
        installedToolGroups?.let(DevelopmentToolGroup::fromIds)
            ?: if (fullDevelopmentToolsInstalled) DevelopmentToolGroup.ALL else emptySet()

    fun installedDebianToolGroups(): Set<DevelopmentToolGroup> =
        installedDebianToolGroups?.let(DevelopmentToolGroup::fromIds)
            ?: if (fullDebianDevelopmentToolsInstalled) DevelopmentToolGroup.ALL else emptySet()

    fun installedDevelopmentToolGroups(): Set<DevelopmentToolGroup> =
        if (has(LocalAgent.ANTIGRAVITY)) {
            installedAlpineToolGroups() intersect installedDebianToolGroups()
        } else {
            installedAlpineToolGroups()
        }

    fun excludedDevelopmentToolGroupsOnRebuild(): Set<DevelopmentToolGroup> = DevelopmentToolGroup.fromIds(excludedToolGroupsOnRebuild)

    fun hasFullDevelopmentTools(): Boolean = installedDevelopmentToolGroups() == DevelopmentToolGroup.ALL

    fun with(agent: LocalAgent): LocalRuntimeMetadata = copy(components = components + agent.id)

    fun without(agent: LocalAgent): LocalRuntimeMetadata = copy(components = components - agent.id)

    fun withToolGroups(
        alpine: Set<DevelopmentToolGroup> = installedAlpineToolGroups(),
        debian: Set<DevelopmentToolGroup> = if (has(LocalAgent.ANTIGRAVITY)) installedDebianToolGroups() else emptySet(),
        excludedOnRebuild: Set<DevelopmentToolGroup> = excludedDevelopmentToolGroupsOnRebuild(),
    ): LocalRuntimeMetadata {
        val effectiveDebian = if (has(LocalAgent.ANTIGRAVITY)) debian else emptySet()
        val effectiveExcluded = excludedOnRebuild intersect alpine
        return copy(
            fullDevelopmentToolsInstalled = alpine == DevelopmentToolGroup.ALL,
            fullDebianDevelopmentToolsInstalled = has(LocalAgent.ANTIGRAVITY) && effectiveDebian == DevelopmentToolGroup.ALL,
            installedToolGroups = DevelopmentToolGroup.toIds(alpine),
            installedDebianToolGroups = DevelopmentToolGroup.toIds(effectiveDebian),
            excludedToolGroupsOnRebuild = DevelopmentToolGroup.toIds(effectiveExcluded),
        )
    }
}

@Suppress("TooManyFunctions", "LongParameterList")
class LocalRuntimeManager(
    private val runtimeDirectory: File,
    private val abi: String,
    private val installer: LocalRuntimeInstaller? = null,
    private val processLauncher: LocalRuntimeProcessLauncher? = null,
    /** Whether the `opencode acp` child process we started is still alive. */
    private val processAlive: () -> Boolean = { processLauncher?.isRunning() == true },
    private val updateEngine: LocalRuntimeUpdateEngine? = null,
    private val runtimeOperations: LocalRuntimeOperations? = null,
    private val onStopActiveProcess: suspend () -> Unit = {},
    /**
     * The system-prompt preset OpenCode should use, written into the guest instructions file when
     * the runtime is prepared.
     */
    private val systemPrompt: () -> String? = { null },
    private val messages: LocalRuntimeMessages = LocalRuntimeMessages,
    private val reinstallRunner: (
        suspend (
            agents: Set<LocalAgent>,
            alpineToolGroups: Set<DevelopmentToolGroup>,
            debianToolGroups: Set<DevelopmentToolGroup>,
            onProgress: (Float?, String, LocalAgent?) -> Unit,
        ) -> LocalRuntimeInstaller.InstalledRuntime
    )? = null,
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
     * Emits whenever the on-demand `opencode acp` process is stopped by a runtime operation (stop,
     * restart, update, reinstall, delete) while it was running, or the runtime stops being ready,
     * so observers can settle sessions whose turn died with that process.
     */
    val processExits: SharedFlow<Unit> = mutableProcessExits.asSharedFlow()

    private val mutableLastOperation = MutableStateFlow<LocalRuntimeOperationResult?>(null)
    val lastOperation: StateFlow<LocalRuntimeOperationResult?> = mutableLastOperation.asStateFlow()

    private fun updateState(next: LocalRuntimeStatus): LocalRuntimeStatus =
        synchronized(stateLock) {
            mutableState.value = next
            next
        }

    private fun isProcessRunning(): Boolean = processAlive()

    fun status(): LocalRuntimeStatus {
        val operation = mutableState.value
        if (operation is LocalRuntimeStatus.Installing || operation is LocalRuntimeStatus.Updating) {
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
                prepareInstalled(installed)
            }.onFailure { error ->
                updateState(LocalRuntimeStatus.Broken(error.message ?: messages.installFailed))
            }
        }

    suspend fun ensureRunning(): Result<LocalRuntimeStatus.Ready> =
        withContext(Dispatchers.IO) {
            operationMutex.withLock {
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
                val installed = installer?.installedRuntime()
                if (installed != null) {
                    return@withLock Result.success(prepareInstalled(installed))
                }
                Result.success(LocalRuntimeStatus.Ready(metadata.version).also(::updateState))
            }
        }

    /** Stops any active on-demand `opencode acp` child process without changing installed status. */
    suspend fun stop(): Result<Unit> =
        operationMutex.withLock {
            runCatching {
                stopForOperation()
            }
        }

    /**
     * Restores a runtime left half-swapped by an update the OS interrupted, e.g. by killing the
     * app between the binary and metadata swaps.
     *
     * Runs under [operationMutex] so it waits for an in-flight update, reinstall or delete instead
     * of racing it. The lazy ACP launch calls this so interactive use gets the recovery that used
     * to live on the resident-server start path.
     */
    suspend fun recoverInterruptedUpdate() =
        withContext(Dispatchers.IO) {
            operationMutex.withLock {
                runRecoveryStep { updateEngine?.recover() }
                if (runtimeOperations == null) {
                    runRecoveryStep { installer?.recoverInterruptedActivation() }
                }
            }
        }

    private suspend fun runRecoveryStep(step: suspend () -> Unit) {
        try {
            step()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            // Recovery is best-effort: a failure must not stop the caller from attempting a launch.
        }
    }

    /** Stops any active `opencode acp` child process so the next turn launches with fresh config/mounts. */
    suspend fun restart(): Result<LocalRuntimeStatus.Ready> =
        withContext(Dispatchers.IO) {
            operationMutex.withLock {
                runCatching {
                    stopForOperation()
                    val metadata = currentMetadataForOperation() ?: error("Local runtime is not installed")
                    LocalRuntimeStatus.Ready(metadata.version).also(::updateState)
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    updateState(LocalRuntimeStatus.Broken(error.message ?: messages.stopFailed))
                }
            }
        }

    suspend fun deleteRuntime(): Result<LocalRuntimeStatus.NotInstalled> =
        operationMutex.withLock {
            runCatching {
                withContext(Dispatchers.IO) {
                    stopForOperation()
                    if (runtimeDirectory.exists()) {
                        require(deleteTreeWithoutFollowingLinks(runtimeDirectory)) {
                            messages.deleteIncomplete
                        }
                    }
                }
                mutableLastOperation.value = null
                LocalRuntimeStatus.NotInstalled.also(::updateState)
            }.onFailure { error ->
                updateState(LocalRuntimeStatus.Broken(error.message ?: messages.deleteFailed))
            }
        }

    suspend fun reinstall(): Result<LocalRuntimeStatus.Ready> =
        operationMutex.withLock {
            mutableLastOperation.value = null
            stopForOperation()
            val previousMetadata = readMetadata()
            val runInstall: suspend (
                Set<LocalAgent>,
                Set<DevelopmentToolGroup>,
                Set<DevelopmentToolGroup>,
                (Float?, String, LocalAgent?) -> Unit,
            ) -> LocalRuntimeInstaller.InstalledRuntime =
                reinstallRunner ?: installer?.let { configured ->
                    { agents, alpineGroups, debianGroups, onProgress ->
                        configured.install(agents, alpineGroups, debianGroups, onProgress)
                    }
                } ?: return@withLock Result.failure(IllegalStateException("Local runtime installer is not configured"))
            runCatching {
                val options = reinstallInstallOptions(previousMetadata)
                val installed =
                    runInstall(
                        options.agents,
                        options.alpineToolGroups,
                        options.debianToolGroups,
                    ) { progress, step, agent ->
                        updateState(LocalRuntimeStatus.Installing(progress, step, agent))
                    }
                prepareInstalled(installed)
            }.onFailure { error ->
                val message = error.message ?: messages.reinstallFailed
                // The old environment is still there, so the next status check says Ready again. Only this keeps the failure visible.
                mutableLastOperation.value = LocalRuntimeOperationResult.Failed(operation = "reinstall", message = message)
                updateState(LocalRuntimeStatus.Broken(message))
            }
        }

    // UI readers must not wait on the installer's write lock during a long package download.
    fun fullDevelopmentToolsInstalled(): Boolean = readMetadata()?.hasFullDevelopmentTools() == true

    fun installedAlpineToolGroups(): Set<DevelopmentToolGroup> = readMetadata()?.installedAlpineToolGroups().orEmpty()

    fun runtimeEnvironmentInstalled(): Boolean = readMetadata() != null && File(runtimeDirectory, "environment/rootfs").isDirectory

    fun environmentState(): LocalRuntimeEnvironmentState {
        val metadata = readMetadata()
        val installed = metadata != null && File(runtimeDirectory, "environment/rootfs").isDirectory
        if (metadata == null) return LocalRuntimeEnvironmentState(environmentInstalled = installed)
        val alpine = metadata.installedAlpineToolGroups()
        val includesDebian = metadata.has(LocalAgent.ANTIGRAVITY)
        return LocalRuntimeEnvironmentState(
            environmentInstalled = installed,
            installedAlpineToolGroups = alpine,
            installedDebianToolGroups = if (includesDebian) metadata.installedDebianToolGroups() else emptySet(),
            excludedToolGroupsOnRebuild = metadata.excludedDevelopmentToolGroupsOnRebuild() intersect alpine,
            includesDebian = includesDebian,
            toolGroupsChosen = metadata.toolGroupsChosen,
        )
    }

    /** Does not take [operationMutex]: the installer keeps installs apart and refuses at once while one runs. */
    suspend fun setExcludedToolGroupsOnRebuild(groups: Set<DevelopmentToolGroup>) {
        installer?.setExcludedToolGroupsOnRebuild(groups)
    }

    suspend fun installDevelopmentToolGroups(groups: Set<DevelopmentToolGroup>): Result<Unit> =
        operationMutex.withLock {
            val configuredInstaller =
                installer
                    ?: return@withLock Result.failure(IllegalStateException("Local runtime installer is not configured"))
            if (groups.isEmpty()) return@withLock Result.success(Unit)
            val existing = configuredInstaller.installedMetadata()
            val alreadyInstalled = existing != null && groups.all { it in existing.installedDevelopmentToolGroups() }
            val hasExcludedInSelection =
                existing != null && (existing.excludedDevelopmentToolGroupsOnRebuild() intersect groups).isNotEmpty()
            if (alreadyInstalled && !hasExcludedInSelection) {
                return@withLock Result.success(Unit)
            }
            mutableLastOperation.value = null
            try {
                stopForOperation()
                configuredInstaller.installDevelopmentToolGroups(groups) { progress, step, agent ->
                    updateState(LocalRuntimeStatus.Installing(progress, step, agent))
                }
                val installed = configuredInstaller.installedRuntime() ?: error("Local runtime is not installed")
                prepareInstalled(installed)
                mutableLastOperation.value = null
                Result.success(Unit)
            } catch (error: Throwable) {
                val restoreError =
                    withContext(NonCancellable) {
                        runCatching {
                            val installed = configuredInstaller.installedRuntime() ?: error("Local runtime is not installed")
                            prepareInstalled(installed)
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
            val ready = LocalRuntimeStatus.Ready(current.version).also(::updateState)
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
            val ready = verifyAfterMutation()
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
            val ready = verifyAfterMutation()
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
        val restart = runCatching { verifyAfterMutation() }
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
        updateState(LocalRuntimeStatus.Ready(metadata.version))
    }

    private fun currentMetadataForOperation(): LocalRuntimeMetadata? = runtimeOperations?.currentMetadata() ?: readMetadata()

    private suspend fun stopForOperation() {
        val wasRunning = isProcessRunning()
        val operations = runtimeOperations
        if (operations != null) {
            operations.stop()
        } else {
            runCatching { onStopActiveProcess() }
            withContext(Dispatchers.IO) { processLauncher?.stop() }
        }
        if (wasRunning) mutableProcessExits.tryEmit(Unit)
    }

    private suspend fun verifyAfterMutation(): LocalRuntimeStatus.Ready {
        runtimeOperations?.let { return it.start() }
        val configuredInstaller =
            installer
                ?: error("Local runtime installer is not configured")
        val installed =
            configuredInstaller.installedRuntime()
                ?: error("Local runtime is not installed")
        return prepareInstalled(installed)
    }

    internal suspend fun prepareInstalled(installed: LocalRuntimeInstaller.InstalledRuntime): LocalRuntimeStatus.Ready =
        withContext(Dispatchers.IO) {
            runCatching { installer?.provisionGuestCapabilitiesForExistingInstall() }
            applyOpenCodeSystemPrompt(installed.rootfs, systemPrompt())
            val ready = LocalRuntimeStatus.Ready(installed.metadata.version)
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
        if (!metadata.has(LocalAgent.OPEN_CODE)) return LocalRuntimeStatus.NotInstalled
        val rootfs = File(runtimeDirectory, "environment/rootfs")
        val openCode = File(rootfs, "usr/local/bin/opencode")
        if (!rootfs.isDirectory || !openCode.isFile) {
            return LocalRuntimeStatus.Broken(messages.missingFiles)
        }
        if (metadata.version.isBlank()) {
            return LocalRuntimeStatus.Broken("Runtime metadata contains invalid values")
        }
        return LocalRuntimeStatus.Ready(metadata.version)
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
    }
}

internal data class ReinstallInstallOptions(
    val agents: Set<LocalAgent>,
    val alpineToolGroups: Set<DevelopmentToolGroup>,
    val debianToolGroups: Set<DevelopmentToolGroup>,
)

internal fun reinstallInstallOptions(previousMetadata: LocalRuntimeMetadata?): ReinstallInstallOptions =
    ReinstallInstallOptions(
        agents =
            previousMetadata?.components
                ?.mapNotNull(LocalAgent::fromId)
                ?.toSet()
                ?.takeIf(Set<LocalAgent>::isNotEmpty)
                ?: setOf(LocalAgent.OPEN_CODE),
        alpineToolGroups = resolvedAlpineToolGroups(emptySet(), previousMetadata),
        debianToolGroups = resolvedDebianToolGroups(emptySet(), previousMetadata),
    )
