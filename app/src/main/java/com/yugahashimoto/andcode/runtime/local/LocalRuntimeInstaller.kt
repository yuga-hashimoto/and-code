package com.yugahashimoto.andcode.runtime.local

import android.content.Context
import android.system.Os
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.LocalAgent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class LocalRuntimeInstaller(
    private val context: Context,
    private val runtimeDirectory: File,
    private val abi: String,
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val manifestReader: LocalRuntimeManifestReader = LocalRuntimeManifestReader(context),
    private val downloader: VerifiedRuntimeDownloader = VerifiedRuntimeDownloader(httpClient),
    private val accessCoordinator: LocalRuntimeAccessCoordinator = LocalRuntimeAccessCoordinator(),
    /**
     * The user's own addition to the shared agent context, read when the files are written.
     *
     * A provider rather than a value so a change made in Settings takes effect on the next
     * runtime start without rebuilding the installer.
     */
    private val userAgentInstructions: () -> String = { "" },
    private val chmod: (File, Int) -> Unit = ::chmodWithAndroidOs,
) {
    private val json: Json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

    // Serializes installs, tool-group installs, and rebuild-exclusion writes across the manager and
    // direct agent controllers. Always taken after LocalRuntimeManager.operationMutex; not reentrant.
    private val mutationMutex = Mutex()

    data class InstalledRuntime(
        val metadata: LocalRuntimeMetadata,
        val commandSuite: EmbeddedCommandSuite.Paths,
        val rootfs: File,
        /** Null when the sandbox was provisioned without the OpenCode agent. */
        val openCode: File?,
        /** Debian Bookworm rootfs for the glibc-linked official Antigravity binary. */
        val antigravityRootfs: File? = null,
    )

    /**
     * Provisions the shared Alpine sandbox and the requested [agents].
     *
     * Agents already recorded in the current install are carried over, so adding one never silently
     * removes another. The OpenCode binary — by far the largest download — is fetched only when
     * OpenCode is actually among the resulting agents.
     */
    suspend fun install(
        agents: Set<LocalAgent> = setOf(LocalAgent.OPEN_CODE),
        installFullDevelopmentTools: Boolean,
        onProgress: (Float?, String, LocalAgent?) -> Unit = { _, _, _ -> },
    ): InstalledRuntime =
        install(
            agents = agents,
            alpineToolGroups = if (installFullDevelopmentTools) DevelopmentToolGroup.ALL else emptySet(),
            debianToolGroups = if (installFullDevelopmentTools) DevelopmentToolGroup.ALL else emptySet(),
            onProgress = onProgress,
        )

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    suspend fun install(
        agents: Set<LocalAgent> = setOf(LocalAgent.OPEN_CODE),
        alpineToolGroups: Set<DevelopmentToolGroup> = emptySet(),
        debianToolGroups: Set<DevelopmentToolGroup> = alpineToolGroups,
        /**
         * Progress, the step to show, and which agent that step belongs to - null for the shared
         * Alpine environment every agent runs in. One install provisions the whole selection, so
         * without the third argument the setup guide attributed every step to OpenCode and showed
         * "Installing Claude Code" underneath the OpenCode heading.
         */
        onProgress: (Float?, String, LocalAgent?) -> Unit = { _, _, _ -> },
    ): InstalledRuntime =
        withRuntimeInstallLock(mutationMutex) {
            // A new step must not inherit the previous step's log or byte counters. Steps that do
            // have details publish them themselves right after this label change.
            var lastStep: String? = null
            val report: (Float?, String, LocalAgent?) -> Unit = { progress, step, agent ->
                if (step != lastStep) {
                    lastStep = step
                    InstallDetailsTracker.clear()
                }
                onProgress(progress, step, agent)
            }
            // The shared environment's own steps, which belong to no single agent.
            val onShared: (Float?, String) -> Unit = { progress, step -> report(progress, step, null) }
            val onClaude: (Float?, String) -> Unit = { progress, step -> report(progress, step, LocalAgent.CLAUDE_CODE) }
            val onAntigravity: (Float?, String) -> Unit = { progress, step -> report(progress, step, LocalAgent.ANTIGRAVITY) }
            val onCodex: (Float?, String) -> Unit = { progress, step -> report(progress, step, LocalAgent.CODEX) }
            runtimeDirectory.mkdirs()
            onShared(0.02f, context.getString(R.string.install_step_preparing_command_env))
            val existingMetadata = installedMetadata()
            val requestedAgents =
                agents + (
                    existingMetadata?.let {
                            existing ->
                        LocalAgent.entries.filter(existing::has)
                    } ?: emptyList()
                )
            // Runtimes created before this option existed already contain the full toolchain, and
            // adding another agent keeps the installed groups except any the user unticked for rebuild.
            val effectiveAlpineToolGroups = resolvedAlpineToolGroups(alpineToolGroups, existingMetadata)
            // The Debian rootfs is a separate environment with its own group set. Reusing the Alpine
            // groups would force the Debian toolchain onto users who only added Antigravity.
            val effectiveDebianToolGroups = resolvedDebianToolGroups(debianToolGroups, existingMetadata)
            require(requestedAgents.isNotEmpty()) { "At least one agent must be selected" }
            val commandSuite = EmbeddedCommandSuite(context, runtimeDirectory, abi).ensureInstalled()
            val manifest = manifestReader.read()
            val architecture = manifest.architecture(abi)
            val cache = File(runtimeDirectory, "cache").apply { mkdirs() }
            val staging = File(runtimeDirectory, "environment.staging")
            val active = File(runtimeDirectory, "environment")
            val rollback = File(runtimeDirectory, "environment.rollback")
            accessCoordinator.write {
                recoverInterruptedRuntimeEnvironment(
                    active = active,
                    rollback = rollback,
                    topLevelMetadata = File(runtimeDirectory, METADATA_FILE),
                )
            }
            deleteTreeWithoutFollowingLinks(staging)
            staging.mkdirs()

            try {
                val alpineArchive = File(cache, "alpine-${manifest.alpineVersion}-$abi.tar.gz")
                download(
                    architecture.alpineUrl,
                    alpineArchive,
                    architecture.alpineSha256,
                    0.05f,
                    0.22f,
                    context.getString(R.string.install_step_downloading_alpine),
                    onShared,
                )
                val withOpenCode = LocalAgent.OPEN_CODE in requestedAgents
                val openCodeArchive =
                    File(cache, openCodeArchiveName(manifest.openCodeVersion, abi)).takeIf { withOpenCode }?.also { archive ->
                        download(
                            architecture.openCodeUrl,
                            archive,
                            architecture.openCodeSha256,
                            0.24f,
                            0.72f,
                            context.getString(R.string.install_step_downloading_opencode),
                            onShared,
                        )
                    }

                val rootfs = File(staging, "rootfs").apply { mkdirs() }
                onShared(0.75f, context.getString(R.string.install_step_extracting_linux_env))
                alpineArchive.inputStream().use { RuntimeArchive.extractTarGz(it, rootfs) }

                val openCodeBinary =
                    openCodeArchive?.let { archive ->
                        onShared(0.85f, context.getString(R.string.install_step_extracting_opencode))
                        extractOpenCode(archive, staging, rootfs)
                    }
                configureRootfs(rootfs, commandSuite)
                val antigravityRootfs =
                    if (LocalAgent.ANTIGRAVITY in requestedAgents) {
                        onAntigravity(0.90f, context.getString(R.string.install_step_preparing_antigravity_rootfs))
                        DebianRootfsInstaller(runtimeDirectory, abi, downloader, httpClient, commandSuite).installInto(
                            File(staging, "antigravity-rootfs"),
                            toolGroups = effectiveDebianToolGroups,
                        ) { progress ->
                            onAntigravity(0.90f + progress * 0.03f, context.getString(R.string.install_step_preparing_antigravity_rootfs))
                        }
                    } else {
                        null
                    }
                if (antigravityRootfs != null) {
                    // The Debian rootfs is rebuilt from scratch, so without this the Antigravity
                    // token and agy's config are lost. Run before the provisioning below so the
                    // built-in MCP registrations merge into the carried
                    // root/.gemini/config/mcp_config.json (keeping the user's own servers) and the
                    // agent-context files land on top of the carried files. The guest settings
                    // file is excluded because DebianRootfsInstaller.installInto wrote a fresh one
                    // that AndCode owns. The result is ignored and anything unexpected is
                    // swallowed on purpose, like the Alpine carry-over below: a rebuild must not abort
                    // over a file that cannot be copied.
                    runCatching {
                        carryOverGuestHome(
                            currentRootfs = File(active, "antigravity-rootfs"),
                            stagingRootfs = antigravityRootfs,
                            keepFresh = setOf(AntigravityGuestSettings.RELATIVE_PATH),
                        )
                    }
                    ensureAndCodeAgentContext(
                        antigravityRootfs,
                        context,
                        userAgentInstructions(),
                        installedToolGroups = effectiveDebianToolGroups,
                        environment = AgentContextEnvironment.DEBIAN,
                    )
                    copyCaCertificates(rootfs, antigravityRootfs)
                    // Keep the Android-vision tool surface added for Claude/OpenCode available
                    // to agy's Debian tool runner as well. The scripts still fail closed when adb
                    // or Pillow is not installed; they are never silently replaced by a fork.
                    installAndroidHelperScripts(antigravityRootfs)
                    provisionBuiltInMcps(antigravityRootfs)
                }
                // Credentials and agent config live under /root inside the rootfs. Activation swaps
                // the whole environment directory, so without this the user is signed out of every
                // agent whenever another one is added or the runtime is reinstalled. It runs after
                // configureRootfs so the user's own files win over the fresh ones, and before the
                // agent context so that lands on top of the carried files.
                carryOverAlpineHome(File(active, "rootfs"), rootfs)
                // The carried configs replace the ones configureRootfs wrote, so a built-in server added
                // since this home was created would be missing (#609). Register them again; the merge
                // keeps the user's own servers.
                provisionBuiltInMcps(rootfs)
                ensureAndCodeAgentContext(
                    rootfs,
                    context,
                    userAgentInstructions(),
                    installedToolGroups = effectiveAlpineToolGroups,
                    environment = AgentContextEnvironment.ALPINE,
                )
                onShared(
                    0.91f,
                    context.getString(
                        if (effectiveAlpineToolGroups.isNotEmpty()) {
                            R.string.install_step_installing_dev_tools
                        } else {
                            R.string.install_step_installing_runtime_tools
                        },
                    ),
                )
                installPackages(
                    rootfs = rootfs,
                    suite = commandSuite,
                    packages = alpinePackagesFor(effectiveAlpineToolGroups),
                )
                if (DevelopmentToolGroup.includesGradle(effectiveAlpineToolGroups)) {
                    GradleInstaller(runtimeDirectory, downloader).installInto(rootfs)
                }
                if (LocalAgent.CLAUDE_CODE in requestedAgents) {
                    onClaude(0.93f, context.getString(R.string.install_step_installing_claude_code))
                    ClaudeCodeInstaller.installInto(rootfs, commandSuite, runtimeDirectory)
                    provisionClaudePermissionHook(rootfs)
                }
                if (LocalAgent.CODEX in requestedAgents) {
                    onCodex(0.935f, context.getString(R.string.install_step_downloading_codex))
                    // Into the staging rootfs like every other agent here, so it is swapped in with the
                    // environment and is not lost when a later install rebuilds the sandbox.
                    CodexInstaller.install(
                        rootfs,
                        abi,
                        runtimeDirectory,
                        accessCoordinator,
                        httpClient,
                        onBytes = InstallDetailsTracker::downloadProgress,
                    )
                }
                if (LocalAgent.ANTIGRAVITY in requestedAgents) {
                    onAntigravity(0.94f, context.getString(R.string.install_step_downloading_antigravity))
                    val antigravityRelease = resolveAntigravityRelease(abi, httpClient)
                    AntigravityInstaller(runtimeDirectory, downloader).installInto(
                        antigravityRootfs ?: rootfs,
                        { progress ->
                            onAntigravity(0.94f + progress * 0.04f, context.getString(R.string.install_step_installing_antigravity))
                        },
                        antigravityRelease,
                    )
                }

                val metadata =
                    LocalRuntimeMetadata(
                        version = if (withOpenCode) manifest.openCodeVersion else "",
                        installedAt = System.currentTimeMillis(),
                        runtimeVersion = manifest.runtimeVersion,
                        abi = abi,
                        components = requestedAgents.map(LocalAgent::id).toSet(),
                        toolGroupsChosen = existingMetadata?.toolGroupsChosen == true,
                    ).withToolGroups(
                        alpine = effectiveAlpineToolGroups,
                        debian = if (antigravityRootfs != null) effectiveDebianToolGroups else emptySet(),
                        excludedOnRebuild = emptySet(),
                    )
                File(staging, METADATA_FILE).writeText(json.encodeToString(metadata))
                onShared(0.96f, context.getString(R.string.install_step_activating_runtime))
                accessCoordinator.write {
                    activateRuntimeEnvironment(
                        active = active,
                        staging = staging,
                        rollback = rollback,
                        chmod = chmod,
                        finalizeActivation = { activated ->
                            replaceFileAtomically(
                                source = File(activated, METADATA_FILE),
                                destination = File(runtimeDirectory, METADATA_FILE),
                            )
                        },
                    )
                }
                // Archives are kept so a rebuild (adding an agent, a repair) need not download them
                // again, but one named for an older pin is never read again (#800).
                runCatching {
                    pruneStaleRuntimeArchives(
                        cache,
                        keep = setOf(alpineArchive.name, openCodeArchiveName(manifest.openCodeVersion, abi)),
                    )
                }
                onShared(1f, context.getString(R.string.install_step_done))
                InstalledRuntime(
                    metadata,
                    commandSuite,
                    File(active, "rootfs"),
                    openCodeBinary?.let { File(active, "rootfs/usr/local/bin/opencode") },
                    File(active, "antigravity-rootfs").takeIf { LocalAgent.ANTIGRAVITY in requestedAgents && it.isDirectory },
                )
            } catch (error: Throwable) {
                deleteTreeWithoutFollowingLinks(staging)
                throw error
            } finally {
                InstallDetailsTracker.clear()
            }
        }

    fun recoverInterruptedActivation(): Boolean =
        accessCoordinator.write {
            recoverInterruptedRuntimeEnvironment(
                active = File(runtimeDirectory, "environment"),
                rollback = File(runtimeDirectory, "environment.rollback"),
                topLevelMetadata = File(runtimeDirectory, METADATA_FILE),
            )
        }

    /**
     * The provisioned sandbox, or null when no usable Linux environment exists yet.
     *
     * The OpenCode binary is no longer part of the liveness check: a Claude Code-only sandbox is a
     * complete, usable runtime and callers that need OpenCode check [InstalledRuntime.openCode].
     */
    fun installedRuntime(): InstalledRuntime? =
        // Runs before every guest command, and only normalises files: it must not stop background guest processes.
        accessCoordinator.write(notifyListeners = false) {
            val active = File(runtimeDirectory, "environment")
            normalizeRuntimeSymlinks(active)
            repairDebianHardLinks(active)
            ensureEnvironmentGuestTmpDirectories(active, chmod)
            val metadataFile = File(runtimeDirectory, METADATA_FILE)
            val rootfs = File(active, "rootfs")
            if (!metadataFile.isFile || !rootfs.isDirectory) return@write null
            val metadata =
                runCatching {
                    json.decodeFromString<LocalRuntimeMetadata>(metadataFile.readText())
                }.getOrNull() ?: return@write null
            val commandSuite =
                runCatching {
                    EmbeddedCommandSuite(context, runtimeDirectory, abi).ensureInstalled()
                }.getOrNull() ?: return@write null
            InstalledRuntime(
                metadata,
                commandSuite,
                rootfs,
                File(rootfs, "usr/local/bin/opencode").takeIf { it.isFile },
                File(active, "antigravity-rootfs").takeIf { metadata.has(LocalAgent.ANTIGRAVITY) && it.isDirectory },
            )
        }?.also { installed ->
            refreshAgentContexts(File(runtimeDirectory, "environment"), installed.metadata, context, userAgentInstructions())
        }

    /** Metadata of the active install, without requiring the command suite to be extractable. */
    fun installedMetadata(): LocalRuntimeMetadata? = accessCoordinator.read { readInstalledMetadataUnlocked() }

    /**
     * The same metadata read without the runtime access lock.
     *
     * Startup's onboarding check runs synchronously on main and only asks which agents exist, so it
     * must not park behind a thread holding the coordinator's write lock. A read that lands in the
     * middle of a rewrite or swap of the file parses as null, the same answer as no install, which
     * is acceptable for that hint only. Anything that needs a consistent view of the active
     * environment must use [installedMetadata].
     */
    fun installedMetadataSnapshot(): LocalRuntimeMetadata? = readInstalledMetadataUnlocked()

    private fun readInstalledMetadataUnlocked(): LocalRuntimeMetadata? {
        val metadataFile = File(runtimeDirectory, METADATA_FILE)
        if (!metadataFile.isFile) return null
        return runCatching { json.decodeFromString<LocalRuntimeMetadata>(metadataFile.readText()) }.getOrNull()
    }

    /** Records [agent] as provisioned, so a later reinstall keeps it. */
    fun recordAgent(agent: LocalAgent) {
        accessCoordinator.write(notifyListeners = false) {
            val metadataFile = File(runtimeDirectory, METADATA_FILE)
            val metadata =
                runCatching { json.decodeFromString<LocalRuntimeMetadata>(metadataFile.readText()) }.getOrNull()
                    ?: return@write
            metadataFile.writeText(json.encodeToString(metadata.with(agent)))
        }
    }

    /**
     * Removes [agent] from the active environment and from the record of installed agents, so a later
     * install that rebuilds the environment does not bring it back (#602).
     *
     * The caller stops the agent's processes first. OpenCode is not removed here: it is the Linux
     * environment's own agent, and that environment is deleted from the local runtime screen. The
     * record is changed only once the files are gone, so a removal that fails leaves the agent
     * installed and recorded as it was.
     */
    fun removeAgent(agent: LocalAgent) {
        require(agent != LocalAgent.OPEN_CODE) { "OpenCode is removed together with the Linux environment" }
        accessCoordinator.write {
            val active = File(runtimeDirectory, "environment")
            val rootfs = File(active, "rootfs")
            when (agent) {
                LocalAgent.CLAUDE_CODE -> {
                    val suite = EmbeddedCommandSuite(context, runtimeDirectory, abi).ensureInstalled()
                    ClaudeCodeInstaller.uninstallFrom(rootfs, suite, runtimeDirectory)
                }
                LocalAgent.CODEX -> CodexInstaller.uninstallFrom(rootfs)
                LocalAgent.ANTIGRAVITY -> {
                    // Antigravity has a Debian environment of its own, which nothing else uses.
                    check(deleteTreeWithoutFollowingLinks(File(active, "antigravity-rootfs"))) {
                        "Could not remove the Antigravity environment"
                    }
                    AntigravityInstaller.uninstallFrom(rootfs)
                }
                LocalAgent.OPEN_CODE -> Unit
            }
            val metadataFile = File(runtimeDirectory, METADATA_FILE)
            val metadata =
                runCatching { json.decodeFromString<LocalRuntimeMetadata>(metadataFile.readText()) }.getOrNull()
                    ?: return@write
            val updated =
                metadata.without(agent).let {
                    // The Debian toolchain lived in the environment that was just deleted.
                    if (agent == LocalAgent.ANTIGRAVITY) {
                        it.withToolGroups(alpine = it.installedAlpineToolGroups(), debian = emptySet())
                    } else {
                        it
                    }
                }
            metadataFile.writeText(json.encodeToString(updated))
        }
    }

    private val toolGroupInstaller by lazy {
        DevelopmentToolGroupInstaller(
            context = context,
            runtimeDirectory = runtimeDirectory,
            abi = abi,
            downloader = downloader,
            httpClient = httpClient,
            accessCoordinator = accessCoordinator,
            json = json,
            userAgentInstructions = userAgentInstructions,
            installAlpinePackages = ::installPackages,
        )
    }

    /** Saves which installed tool groups should be left out the next time the environment is rebuilt. */
    suspend fun setExcludedToolGroupsOnRebuild(groups: Set<DevelopmentToolGroup>): LocalRuntimeMetadata? =
        withFreeRuntimeInstallLock(mutationMutex, { context.getString(R.string.diagnostics_storage_cache_busy) }) {
            withContext(Dispatchers.IO) { toolGroupInstaller.setExcludedOnRebuild(groups) }
        }

    /** Installs the optional toolchain into the active sandbox without rebuilding the runtime. */
    suspend fun installFullDevelopmentTools(onProgress: (Float?, String, LocalAgent?) -> Unit = { _, _, _ -> }): LocalRuntimeMetadata =
        installDevelopmentToolGroups(DevelopmentToolGroup.ALL, onProgress)

    /** Installs the selected optional tool [groups] into the active sandbox without rebuilding the runtime. */
    suspend fun installDevelopmentToolGroups(
        groups: Set<DevelopmentToolGroup>,
        onProgress: (Float?, String, LocalAgent?) -> Unit = { _, _, _ -> },
    ): LocalRuntimeMetadata =
        mutationMutex.withLock {
            toolGroupInstaller.installGroups(groups, onProgress)
        }

    fun bundledOpenCodeVersion(): String = manifestReader.read().openCodeVersion

    /**
     * Brings the active sandbox's Antigravity up to the newest official release.
     *
     * The release is resolved at update time — GitHub's `latest`, with this build's pin only as the
     * fallback when the lookup fails — so users no longer wait for an app release to receive new
     * Antigravity versions. When the guest already runs the resolved release (or something newer,
     * which a pin-degraded lookup can report) the ~90 MB download is skipped. Going through
     * [install] for any of this would provision a whole new environment directory to replace one
     * file; [AntigravityInstaller] swaps `agy` in place instead, leaving the Debian rootfs and
     * every agent's credentials untouched.
     *
     * Not serialised against [install]: that one builds a staging directory and swaps it in, so the
     * worst a concurrent run can do is discard this binary, which the next update reinstates. The
     * controller that owns both actions runs one at a time.
     */
    suspend fun updateAntigravity(onProgress: (Float) -> Unit = {}): String {
        val runtime = installedRuntime() ?: error("The Linux environment is not installed")
        val rootfs = runtime.antigravityRootfs ?: runtime.rootfs
        val release = resolveAntigravityRelease(abi, httpClient)
        val installed = AntigravityInstaller.installedVersion(rootfs)
        if (!shouldReplaceInstalledAntigravity(installed, release.version)) return installed!!
        return AntigravityInstaller(runtimeDirectory, downloader).installInto(rootfs, onProgress, release)
    }

    private fun extractOpenCode(
        archive: File,
        staging: File,
        rootfs: File,
    ): File {
        val extractDir = File(staging, "opencode-extract").apply { mkdirs() }
        try {
            archive.inputStream().use { RuntimeArchive.extractTarGz(it, extractDir) }
            val sourceBinary =
                RuntimeArchive.find(extractDir, "opencode")
                    ?: error("OpenCode archive did not contain the opencode binary")
            val binary = File(rootfs, "usr/local/bin/opencode")
            binary.parentFile?.mkdirs()
            sourceBinary.copyTo(binary, overwrite = true)
            require(binary.setExecutable(true, false) || binary.canExecute()) {
                "Unable to mark OpenCode executable"
            }
            return binary
        } finally {
            deleteTreeWithoutFollowingLinks(extractDir)
        }
    }

    private suspend fun download(
        url: String,
        destination: File,
        expectedSha256: String,
        startProgress: Float,
        endProgress: Float,
        label: String,
        onProgress: (Float?, String) -> Unit,
    ) {
        if (destination.isFile) {
            runCatching { RuntimeArchive.verifySha256(destination, expectedSha256) }
                .onSuccess {
                    onProgress(endProgress, label)
                    return
                }
            destination.delete()
        }
        downloader.download(
            url = url,
            destination = destination,
            expectedSha256 = expectedSha256,
            onBytes = { done, total -> InstallDetailsTracker.downloadProgress(done, total) },
            onProgress = { fraction ->
                onProgress(
                    fraction?.let {
                        startProgress + (endProgress - startProgress) * it.coerceIn(0f, 1f)
                    },
                    label,
                )
            },
        )
        onProgress(endProgress, label)
    }

    private fun installPackages(
        rootfs: File,
        suite: EmbeddedCommandSuite.Paths,
        packages: List<String>,
    ) {
        val prootTmp = File(runtimeDirectory, "proot-tmp").apply { mkdirs() }
        val apkCache = File(runtimeDirectory, "cache/apk").apply { mkdirs() }
        File(rootfs, "var/cache/apk").mkdirs()
        val command =
            listOf(
                suite.proot.absolutePath,
                "--kill-on-exit",
                "--link2symlink",
                "-0",
                "-r",
                rootfs.absolutePath,
                "-b",
                "/dev",
                "-b",
                "/proc",
                "-b",
                "/sys",
                "-b",
                "/system",
                "-b",
                "${apkCache.absolutePath}:/var/cache/apk",
                "-w",
                "/root",
                "/bin/sh",
                "-lc",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin " +
                    "/sbin/apk --cache-dir /var/cache/apk add ${packages.joinToString(" ")} && " +
                    "/usr/sbin/update-ca-certificates && " +
                    // Drop cached packages no installed package needs any more, such as the
                    // previous version after an upgrade (#800). A failed clean never fails the install.
                    "{ /sbin/apk --cache-dir /var/cache/apk cache clean || true; }",
            )
        val installLog =
            File(runtimeDirectory, "logs/tool-install.log").apply {
                parentFile?.mkdirs()
                delete()
            }
        InstallDetailsTracker.showLog(installLog)
        val process =
            ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.to(installLog))
                .apply {
                    environment().putAll(suite.environment())
                    environment()["PROOT_TMP_DIR"] = prootTmp.absolutePath
                }
                .start()
        val completed = process.waitFor(15, java.util.concurrent.TimeUnit.MINUTES)
        if (!completed) {
            process.destroyForcibly()
            error("Development tool installation timed out. $PACKAGE_INSTALL_RETRY_HINT")
        }
        require(process.exitValue() == 0) {
            // The hint sits between the headline and the raw log, or a 4000-character tail scrolls
            // it off the screen the error is read on.
            "Unable to install runtime packages. $PACKAGE_INSTALL_RETRY_HINT\n\n" +
                "Last log lines:\n${installLog.readText().takeLast(4000)}"
        }
    }

    private fun configureRootfs(
        rootfs: File,
        suite: EmbeddedCommandSuite.Paths,
    ) {
        configureBaseRootfsLayout(rootfs, chmod)
        // The compact Alpine archive intentionally omits a few SONAME symlinks. apk loads
        // libapk.so.3 by SONAME, so restore the link before installing agent dependencies.
        val libApk = File(rootfs, "usr/lib/libapk.so.3")
        if (!libApk.exists() && File(rootfs, "usr/lib/libapk.so.3.0.0").isFile) {
            Os.symlink("libapk.so.3.0.0", libApk.absolutePath)
        }
        installAndroidHelperScripts(rootfs)
        provisionBuiltInMcps(rootfs)
        require(suite.proot.isFile) { "PRoot launcher is unavailable" }
    }

    /**
     * Re-seeds the guest MCP servers (browser, schedule, settings, Android) and agent registrations on
     * runtimes that were installed before the provisioning existed. Idempotent and safe to call on
     * every start. Called on app start as well as on the OpenCode start, because a runtime without
     * OpenCode never starts the latter (#609). Synchronized so the two calls never interleave their
     * read-modify-write of the same config file.
     */
    @Synchronized
    fun provisionGuestCapabilitiesForExistingInstall() {
        val active = File(runtimeDirectory, "environment")
        listOf(File(active, "rootfs"), File(active, "antigravity-rootfs"))
            .filter(File::isDirectory)
            .forEach { rootfs ->
                ensureGuestTmpDirectory(rootfs, chmod)
                installAndroidHelperScripts(rootfs)
                provisionBuiltInMcps(rootfs)
                provisionClaudePermissionHook(rootfs)
            }
    }

    /** Installs the Claude Code PermissionRequest hook into an Alpine rootfs. */
    fun provisionClaudePermissionHook(rootfs: File = File(runtimeDirectory, "environment/rootfs")) {
        if (!rootfs.isDirectory) return
        runCatching {
            val script =
                context.assets.open("scripts/and-code-claude-permission-hook.sh").bufferedReader().use { it.readText() }
            ClaudePermissionHooks.installInto(rootfs, script)
        }
    }

    /** Registers every built-in guest MCP server with every agent in [rootfs]. */
    private fun provisionBuiltInMcps(rootfs: File) {
        provisionBrowserMcp(rootfs)
        provisionScheduleMcp(rootfs)
        provisionSettingsMcp(rootfs)
        provisionAndroidMcp(rootfs)
    }

    private fun provisionBrowserMcp(rootfs: File) =
        provisionBuiltInMcp(rootfs, BROWSER_MCP_NAME, BROWSER_MCP_BIN, BROWSER_MCP_TIMEOUT_MILLIS)

    private fun provisionScheduleMcp(rootfs: File) =
        provisionBuiltInMcp(rootfs, SCHEDULE_MCP_NAME, SCHEDULE_MCP_BIN, SCHEDULE_MCP_TIMEOUT_MILLIS)

    private fun provisionSettingsMcp(rootfs: File) =
        provisionBuiltInMcp(rootfs, SETTINGS_MCP_NAME, SETTINGS_MCP_BIN, SETTINGS_MCP_TIMEOUT_MILLIS)

    private fun provisionAndroidMcp(rootfs: File) =
        provisionBuiltInMcp(rootfs, ANDROID_MCP_NAME, ANDROID_MCP_BIN, ANDROID_MCP_TIMEOUT_MILLIS)

    /**
     * Registers a built-in guest MCP server with every agent (OpenCode, Claude Code, Antigravity)
     * so they all expose the same tools. User-added servers are kept.
     */
    private fun provisionBuiltInMcp(
        rootfs: File,
        name: String,
        bin: String,
        timeoutMillis: Int,
    ) {
        mergeJsonConfig(File(rootfs, "root/.config/opencode/opencode.json")) { root ->
            val mcp = root.optJSONObject("mcp") ?: JSONObject()
            mcp.put(name, builtInMcpEntry("opencode", bin, timeoutMillis))
            root.put("mcp", mcp)
        }
        mergeJsonConfig(File(rootfs, "root/.claude.json")) { root ->
            val servers = root.optJSONObject("mcpServers") ?: JSONObject()
            servers.put(name, builtInMcpEntry("claude", bin, timeoutMillis))
            root.put("mcpServers", servers)
        }
        mergeJsonConfig(File(rootfs, "root/.gemini/config/mcp_config.json")) { root ->
            val servers = root.optJSONObject("mcpServers") ?: JSONObject()
            servers.put(name, builtInMcpEntry("antigravity", bin, timeoutMillis))
            root.put("mcpServers", servers)
        }
    }

    private fun mergeJsonConfig(
        file: File,
        mutate: (JSONObject) -> Unit,
    ) = mergeGuestJsonConfig(file, mutate)

    private fun installAndroidHelperScripts(rootfs: File) {
        val binDir = File(rootfs, "usr/local/bin").apply { mkdirs() }
        File(binDir, "android-ui").delete()
        listOf(
            "android-vision.sh" to "android-vision",
            "android-screenshot.sh" to "android-screenshot",
            "android-instrument.sh" to "android-instrument",
            "android-app.sh" to "android-app",
            "android-build-setup.sh" to "android-build-setup",
            "andcode-browser-mcp.py" to "andcode-browser-mcp.py",
            "andcode-schedule-mcp.py" to "andcode-schedule-mcp.py",
            "andcode-settings-mcp.py" to "andcode-settings-mcp.py",
            "andcode-android-mcp.py" to "andcode-android-mcp.py",
        ).forEach {
                (assetName, scriptName) ->
            val scriptFile = File(binDir, scriptName)
            context.assets.open("scripts/$assetName").use { input ->
                scriptFile.outputStream().use { output -> input.copyTo(output) }
            }
            scriptFile.setExecutable(true, false)
        }
    }

    private fun copyCaCertificates(
        alpineRootfs: File,
        debianRootfs: File,
    ) {
        val source = File(alpineRootfs, "etc/ssl/certs/ca-certificates.crt")
        if (!source.isFile) return
        val destination = File(debianRootfs, "etc/ssl/certs/ca-certificates.crt")
        destination.parentFile?.mkdirs()
        source.copyTo(destination, overwrite = true)
    }

    internal companion object {
        private const val METADATA_FILE = "metadata.json"
        private const val BROWSER_MCP_NAME = "and-code-browser"
        private const val BROWSER_MCP_BIN = "/usr/local/bin/andcode-browser-mcp.py"

        // Above browser_handoff's own 110 s deadline (it blocks until the user finishes signing
        // in), so the server's timed-out reply reaches the agent before the client kills the call.
        private const val BROWSER_MCP_TIMEOUT_MILLIS = 120000
        private const val SCHEDULE_MCP_NAME = "and-code-schedule"
        private const val SCHEDULE_MCP_BIN = "/usr/local/bin/andcode-schedule-mcp.py"
        private const val SCHEDULE_MCP_TIMEOUT_MILLIS = 120000
        private const val SETTINGS_MCP_NAME = "and-code-settings"
        private const val SETTINGS_MCP_BIN = "/usr/local/bin/andcode-settings-mcp.py"
        private const val SETTINGS_MCP_TIMEOUT_MILLIS = 120000
        private const val ANDROID_MCP_NAME = "and-code-android"
        private const val ANDROID_MCP_BIN = "/usr/local/bin/andcode-android-mcp.py"

        // Covers per-call confirmation (up to 60 s) plus max native root command timeout (120 s).
        private const val ANDROID_MCP_TIMEOUT_MILLIS = 200000

        /** Required by OpenCode and AndCode's built-in Git, MCP, and Android-device features. */
        val REQUIRED_RUNTIME_PACKAGES =
            listOf(
                "bash",
                "git",
                "curl",
                "wget",
                "jq",
                "openssh-client",
                "ripgrep",
                "ca-certificates",
                "libstdc++",
                "android-tools",
                "python3",
                "py3-pillow",
                // The terminal gets its pty from `script`, which only this package has. It also stays in
                // the Basics group, for environments built before it was required.
                "util-linux",
            )

        /** Project-specific compilers, language SDKs, editors, and convenience utilities. */
        val OPTIONAL_DEVELOPMENT_PACKAGES = DevelopmentToolGroup.alpinePackages(DevelopmentToolGroup.ALL)
    }
}

private suspend fun <T> withRuntimeInstallLock(
    mutex: Mutex,
    block: suspend CoroutineScope.() -> T,
): T = mutex.withLock { whileUsingRuntimeCache(block) }

/** Fails at once with [busyMessage] instead of waiting out an install that can take many minutes. */
internal suspend fun <T> withFreeRuntimeInstallLock(
    mutex: Mutex,
    busyMessage: () -> String,
    block: suspend () -> T,
): T {
    check(mutex.tryLock()) { busyMessage() }
    return try {
        block()
    } finally {
        mutex.unlock()
    }
}

private fun builtInMcpEntry(
    agent: String,
    bin: String,
    timeoutMillis: Int,
): JSONObject =
    when (agent) {
        "claude" ->
            JSONObject()
                .put("type", "stdio")
                .put("command", bin)
                .put("args", JSONArray())
        "antigravity" -> JSONObject().put("command", bin)
        else ->
            JSONObject()
                .put("type", "local")
                .put("command", JSONArray(listOf(bin)))
                .put("enabled", true)
                .put("timeout", timeoutMillis)
    }

internal fun openCodeArchiveName(
    version: String,
    abi: String,
): String = "opencode-$version-$abi.tar.gz"

/**
 * Deletes the Alpine and OpenCode install archives in [cache] whose names are not in [keep],
 * i.e. those downloaded for an earlier pin. Other cache entries (the Debian rootfs, package
 * caches, update downloads) are left alone. Returns how many files were deleted.
 */
internal fun pruneStaleRuntimeArchives(
    cache: File,
    keep: Set<String>,
): Int =
    cache.listFiles().orEmpty().count { file ->
        file.isFile && isVersionedRuntimeArchive(file.name) && file.name !in keep && file.delete()
    }

private fun isVersionedRuntimeArchive(name: String): Boolean =
    name.endsWith(".tar.gz") &&
        (name.startsWith("alpine-") || (name.startsWith("opencode-") && !name.startsWith("opencode-update-")))

internal fun resolvedAlpineToolGroups(
    requested: Set<DevelopmentToolGroup>,
    existing: LocalRuntimeMetadata?,
): Set<DevelopmentToolGroup> {
    val carried = existing?.let { it.installedAlpineToolGroups() - it.excludedDevelopmentToolGroupsOnRebuild() }.orEmpty()
    return requested + carried
}

internal fun resolvedDebianToolGroups(
    requested: Set<DevelopmentToolGroup>,
    existing: LocalRuntimeMetadata?,
): Set<DevelopmentToolGroup> {
    val carried = existing?.let { it.installedDebianToolGroups() - it.excludedDevelopmentToolGroupsOnRebuild() }.orEmpty()
    return requested + carried
}

private class DevelopmentToolGroupInstaller(
    private val context: Context,
    private val runtimeDirectory: File,
    private val abi: String,
    private val downloader: VerifiedRuntimeDownloader,
    private val httpClient: OkHttpClient,
    private val accessCoordinator: LocalRuntimeAccessCoordinator,
    private val json: Json,
    private val userAgentInstructions: () -> String,
    private val installAlpinePackages: (File, EmbeddedCommandSuite.Paths, List<String>) -> Unit,
) {
    fun setExcludedOnRebuild(groups: Set<DevelopmentToolGroup>): LocalRuntimeMetadata? =
        accessCoordinator.write(notifyListeners = false) {
            writeExcludedToolGroupsOnRebuild(runtimeDirectory, groups, json)
        }

    suspend fun installGroups(
        groups: Set<DevelopmentToolGroup>,
        onProgress: (Float?, String, LocalAgent?) -> Unit,
    ): LocalRuntimeMetadata =
        whileUsingRuntimeCache {
            val isActive: () -> Boolean = currentCoroutineContext().job::isActive
            InstallDetailsTracker.clear()
            try {
                val gradle = GradleInstaller(runtimeDirectory, downloader)
                val before = readMetadata()
                val updated =
                    if (needsGradleForGroupInstall(groups, before)) {
                        onProgress(null, context.getString(R.string.install_step_installing_dev_tools), null)
                        gradle.withArchive { applyLocked(groups, gradle, it, isActive, onProgress) }
                    } else {
                        applyLocked(groups, gradle, null, isActive, onProgress)
                    }
                if (updated != before) onProgress(1f, context.getString(R.string.install_step_done), null)
                refreshAgentContexts(File(runtimeDirectory, "environment"), updated, context, userAgentInstructions())
                updated
            } finally {
                InstallDetailsTracker.clear()
            }
        }

    private fun readMetadata(): LocalRuntimeMetadata? =
        accessCoordinator.read {
            val file = File(runtimeDirectory, "metadata.json")
            if (!file.isFile) return@read null
            runCatching { json.decodeFromString<LocalRuntimeMetadata>(file.readText()) }.getOrNull()
        }

    private fun applyLocked(
        groups: Set<DevelopmentToolGroup>,
        gradle: GradleInstaller,
        gradleArchive: File?,
        isActive: () -> Boolean,
        onProgress: (Float?, String, LocalAgent?) -> Unit,
    ): LocalRuntimeMetadata =
        accessCoordinator.write {
            val suite by lazy { EmbeddedCommandSuite(context, runtimeDirectory, abi).ensureInstalled() }
            applyDevelopmentToolGroupInstall(
                runtimeDirectory = runtimeDirectory,
                groups = groups,
                json = json,
                onStart = { onProgress(null, context.getString(R.string.install_step_installing_dev_tools), null) },
                installAlpine = { rootfs, missing -> installAlpinePackages(rootfs, suite, alpinePackagesFor(missing)) },
                installDebian = { rootfs, missing ->
                    repairDebianHardLinks(File(runtimeDirectory, "environment"))
                    DebianRootfsInstaller(runtimeDirectory, abi, downloader, httpClient, suite)
                        .installDevelopmentToolGroups(rootfs, missing, isActive = isActive)
                },
                unpackGradle = { rootfs -> gradle.unpackInto(rootfs, checkNotNull(gradleArchive) { "Gradle was not downloaded" }) },
            )
        }
}

/** Always includes the required packages, so adding a group also completes an environment from an older version. */
internal fun alpinePackagesFor(groups: Set<DevelopmentToolGroup>): List<String> =
    (LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES + DevelopmentToolGroup.alpinePackages(groups)).distinct()

private fun needsGradleForGroupInstall(
    groups: Set<DevelopmentToolGroup>,
    existing: LocalRuntimeMetadata?,
): Boolean =
    DevelopmentToolGroup.includesGradle(groups) &&
        existing != null &&
        DevelopmentToolGroup.ANDROID_JAVA !in existing.installedAlpineToolGroups()

private fun refreshAgentContexts(
    active: File,
    metadata: LocalRuntimeMetadata,
    context: Context,
    userInstructions: String,
) {
    val rootfs = File(active, "rootfs")
    if (rootfs.isDirectory) {
        ensureAndCodeAgentContext(
            rootfs,
            context,
            userInstructions,
            installedToolGroups = metadata.installedAlpineToolGroups(),
            environment = AgentContextEnvironment.ALPINE,
        )
    }
    if (metadata.has(LocalAgent.ANTIGRAVITY)) {
        val antigravityRootfs = File(active, "antigravity-rootfs")
        if (antigravityRootfs.isDirectory) {
            ensureAndCodeAgentContext(
                antigravityRootfs,
                context,
                userInstructions,
                installedToolGroups = metadata.installedDebianToolGroups(),
                environment = AgentContextEnvironment.DEBIAN,
            )
        }
    }
}

private fun writeExcludedToolGroupsOnRebuild(
    runtimeDirectory: File,
    groups: Set<DevelopmentToolGroup>,
    json: Json,
): LocalRuntimeMetadata? {
    val active = File(runtimeDirectory, "environment")
    val metadataFile = File(runtimeDirectory, "metadata.json")
    if (!metadataFile.isFile) return null
    val metadata = runCatching { json.decodeFromString<LocalRuntimeMetadata>(metadataFile.readText()) }.getOrNull() ?: return null
    val updated =
        metadata
            .withToolGroups(excludedOnRebuild = groups)
            .copy(toolGroupsChosen = metadata.toolGroupsChosen || metadata.installedAlpineToolGroups().isNotEmpty())
    val encoded = json.encodeToString(updated)
    if (active.isDirectory) {
        val staged = File(active, "metadata.json")
        staged.writeText(encoded)
        replaceFileAtomically(staged, metadataFile)
    } else {
        metadataFile.writeText(encoded)
    }
    return updated
}

/**
 * Installs missing optional tool [groups] into the active environment and writes updated metadata
 * only once every package install and Gradle unpack has succeeded.
 */
internal fun applyDevelopmentToolGroupInstall(
    runtimeDirectory: File,
    groups: Set<DevelopmentToolGroup>,
    json: Json,
    onStart: () -> Unit = {},
    installAlpine: (rootfs: File, alpineGroups: Set<DevelopmentToolGroup>) -> Unit,
    installDebian: (antigravityRootfs: File, debianGroups: Set<DevelopmentToolGroup>) -> Unit,
    unpackGradle: (rootfs: File) -> Unit,
): LocalRuntimeMetadata {
    val active = File(runtimeDirectory, "environment")
    val rootfs = File(active, "rootfs")
    val metadataFile = File(runtimeDirectory, "metadata.json")
    require(rootfs.isDirectory && metadataFile.isFile) {
        "The Linux environment is not installed"
    }
    val metadata = json.decodeFromString<LocalRuntimeMetadata>(metadataFile.readText())
    val currentAlpine = metadata.installedAlpineToolGroups()
    val currentDebian = metadata.installedDebianToolGroups()
    val hasAntigravity = metadata.has(LocalAgent.ANTIGRAVITY)
    val missingAlpine = groups - currentAlpine
    val missingDebian = if (hasAntigravity) groups - currentDebian else emptySet()
    val clearedExcluded = metadata.excludedDevelopmentToolGroupsOnRebuild() - groups
    if (missingAlpine.isEmpty() && missingDebian.isEmpty() && clearedExcluded == metadata.excludedDevelopmentToolGroupsOnRebuild()) {
        return metadata
    }

    if (missingAlpine.isNotEmpty() || missingDebian.isNotEmpty()) {
        onStart()
    }
    if (missingAlpine.isNotEmpty()) {
        installAlpine(rootfs, missingAlpine)
    }
    if (missingDebian.isNotEmpty()) {
        val antigravityRootfs = File(active, "antigravity-rootfs")
        require(antigravityRootfs.isDirectory) { "The Antigravity Linux environment is not installed" }
        installDebian(antigravityRootfs, missingDebian)
    }
    if (DevelopmentToolGroup.includesGradle(missingAlpine)) {
        unpackGradle(rootfs)
    }

    val updated =
        metadata.withToolGroups(
            alpine = currentAlpine + missingAlpine,
            debian = if (hasAntigravity) currentDebian + missingDebian else emptySet(),
            excludedOnRebuild = clearedExcluded,
        ).copy(toolGroupsChosen = true)
    val encoded = json.encodeToString(updated)
    val stagedMetadata = File(active, "metadata.json")
    stagedMetadata.writeText(encoded)
    replaceFileAtomically(stagedMetadata, metadataFile)
    return updated
}

/**
 * Initializes the base directories and guest configuration files for a fresh Alpine [rootfs],
 * ensuring `/tmp` has mode [GUEST_TMP_DIR_MODE] (`01777`, with the sticky bit set).
 */
internal fun configureBaseRootfsLayout(
    rootfs: File,
    chmod: (File, Int) -> Unit = ::chmodWithAndroidOs,
) {
    File(rootfs, "root").mkdirs()
    ensureGuestTmpDirectory(rootfs, chmod)
    File(rootfs, "workspace").mkdirs()
    File(rootfs, "etc/resolv.conf").apply {
        parentFile?.mkdirs()
        writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
    }
    File(rootfs, "etc/hosts").writeText("127.0.0.1 localhost\n::1 localhost\n")
    File(rootfs, "etc/profile.d/android-code.sh").apply {
        parentFile?.mkdirs()
        writeText(
            "export HOME=/root\n" +
                "export TMPDIR=/tmp\n" +
                "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/system/bin:/system/xbin\n" +
                "export JAVA_HOME=/usr/lib/jvm/java-17-openjdk\n" +
                "export OPENCODE_CONFIG_DIR=/root/.config/opencode\n",
        )
    }
    File(rootfs, "root/.config/opencode").mkdirs()
    File(rootfs, "root/.local/share/opencode").mkdirs()
}
