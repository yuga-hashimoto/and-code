package com.yugahashimoto.andcode.di

import android.os.Build
import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.core.api.GitHubApiClient
import com.yugahashimoto.andcode.core.notification.RuntimeNotificationHelper
import com.yugahashimoto.andcode.core.util.isActiveNetworkMetered
import com.yugahashimoto.andcode.data.connection.SecureSettingsRepository
import com.yugahashimoto.andcode.data.repository.AgentCatalogCache
import com.yugahashimoto.andcode.data.repository.AndroidRuntimeActivityMessages
import com.yugahashimoto.andcode.data.repository.AndroidRuntimeCatalogMessages
import com.yugahashimoto.andcode.data.repository.ProviderCatalogCache
import com.yugahashimoto.andcode.data.repository.PullRequestSessionStore
import com.yugahashimoto.andcode.data.repository.PullRequestStatusRepository
import com.yugahashimoto.andcode.data.repository.RuntimeActivityRepository
import com.yugahashimoto.andcode.data.repository.RuntimeCatalogRepository
import com.yugahashimoto.andcode.data.settings.AppPreferencesRepository
import com.yugahashimoto.andcode.data.settings.DraftRepository
import com.yugahashimoto.andcode.data.settings.DraftStore
import com.yugahashimoto.andcode.feature.wakeword.VoskModelStore
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.local.AgentMcpConfig
import com.yugahashimoto.andcode.runtime.local.AndroidLocalRuntimeMessages
import com.yugahashimoto.andcode.runtime.local.AntigravityRuntime
import com.yugahashimoto.andcode.runtime.local.AntigravityTarget
import com.yugahashimoto.andcode.runtime.local.CustomProviderStore
import com.yugahashimoto.andcode.runtime.local.DefaultLocalRuntimeUpdateEngine
import com.yugahashimoto.andcode.runtime.local.GitCredentialHelper
import com.yugahashimoto.andcode.runtime.local.LocalOpenCodeAcpRuntime
import com.yugahashimoto.andcode.runtime.local.LocalOpenCodeBackend
import com.yugahashimoto.andcode.runtime.local.LocalProviderCredentialStore
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeAccessCoordinator
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeCommandRunner
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeInstaller
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeManager
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeMessages
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeProcessLauncher
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeReleaseClient
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeServiceController
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeTarget
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeUpdater
import com.yugahashimoto.andcode.runtime.local.StartupCommandsRunner
import com.yugahashimoto.andcode.runtime.local.VerifiedRuntimeDownloader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module
import java.io.File

val appModule =
    module {

        single<File> { File(androidContext().filesDir, "runtime") }

        single { CoroutineScope(SupervisorJob() + Dispatchers.IO) }

        single { SecureSettingsRepository(androidContext()) }

        single { AppPreferencesRepository(get()) }

        single<DraftStore> { DraftRepository(androidContext()) }

        single { RuntimeNotificationHelper(androidContext()) }

        single { AndroidRuntimeActivityMessages(androidContext()) }

        single { AndroidRuntimeCatalogMessages(androidContext()) }

        single { LocalProviderCredentialStore(get()) }

        single { CustomProviderStore(get()) }

        single { VoskModelStore(androidContext(), get(), get()) }

        single { (androidContext().applicationContext as AndCodeApplication).httpClient }

        single { LocalRuntimeAccessCoordinator() }

        single<LocalRuntimeMessages> { AndroidLocalRuntimeMessages(androidContext()) }

        single {
            val runtimeDirectory: File = get()
            val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
            val settings: SecureSettingsRepository = get()
            LocalRuntimeInstaller(
                context = androidContext(),
                runtimeDirectory = runtimeDirectory,
                abi = abi,
                accessCoordinator = get(),
                userAgentInstructions = { settings.agentInstructions },
            )
        }

        single {
            val settings: SecureSettingsRepository = get()
            val providerCredentials: LocalProviderCredentialStore = get()
            val customProviders: CustomProviderStore = get()
            val runtimeDirectory: File = get()
            // Guest startup commands (issue #379): read from the workspace on every runtime start,
            // launched detached so they can neither block nor fail the start itself.
            val startupCommandsRunner =
                StartupCommandsRunner(
                    runtimeDirectory = runtimeDirectory,
                    githubToken = { settings.githubToken },
                )
            LocalRuntimeProcessLauncher(
                runtimeDirectory = runtimeDirectory,
                githubToken = { settings.githubToken },
                isMeteredNetwork = { isActiveNetworkMetered(androidContext()) },
                beforeStart = { installed ->
                    runCatching { providerCredentials.syncToRuntime(installed.rootfs) }
                    runCatching { customProviders.syncToRuntime(installed.rootfs) }
                    runCatching {
                        GitCredentialHelper(installed.rootfs) { settings.githubToken }.let { helper ->
                            if (settings.githubToken.isNullOrBlank()) helper.remove() else helper.install()
                        }
                    }
                    runCatching { startupCommandsRunner.schedule(installed) }
                },
            )
        }

        single {
            val runtimeDirectory: File = get()
            val installer: LocalRuntimeInstaller = get()
            LocalRuntimeCommandRunner(
                runtimeDirectory = runtimeDirectory,
                installedRuntimeProvider = installer::installedRuntime,
                accessCoordinator = get(),
                messages = get(),
            )
        }

        single {
            val runtimeDirectory: File = get()
            val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
            val httpClient: OkHttpClient = get()
            val commandRunner: LocalRuntimeCommandRunner = get()
            val verifiedDownloader = VerifiedRuntimeDownloader(httpClient)
            val updater =
                LocalRuntimeUpdater(
                    runtimeDirectory = runtimeDirectory,
                    abi = abi,
                    downloadAsset = { asset, destination, progress ->
                        verifiedDownloader.download(
                            url = asset.url,
                            destination = destination,
                            expectedSha256 = asset.sha256,
                            expectedSizeBytes = asset.sizeBytes,
                            onProgress = progress,
                        )
                    },
                    candidateVersionProvider = { candidate ->
                        val result =
                            commandRunner.runShell(
                                commandText = "/usr/local/bin/${candidate.name} --version",
                                timeoutSeconds = 30L,
                            )
                        require(result.exitCode == 0) {
                            "OpenCode update candidate validation failed: ${result.output}"
                        }
                        result.output.lineSequence().firstOrNull(String::isNotBlank)
                            ?: error("OpenCode update candidate returned no version")
                    },
                    accessCoordinator = get(),
                    messages = get(),
                )
            val publicHttpClient = (androidContext().applicationContext as AndCodeApplication).publicHttpClient
            val updateEngine =
                DefaultLocalRuntimeUpdateEngine(
                    releaseClient =
                        get<SecureSettingsRepository>().let { settings ->
                            LocalRuntimeReleaseClient(publicHttpClient, tokenProvider = { settings.githubToken })
                        },
                    updater = updater,
                )
            LocalRuntimeManager(
                runtimeDirectory = runtimeDirectory,
                abi = abi,
                installer = get(),
                processLauncher = get(),
                updateEngine = updateEngine,
                messages = get(),
            )
        }

        single { LocalRuntimeServiceController(androidContext()) }

        single {
            RuntimeRegistry(
                store = get(),
                localTarget =
                    run {
                        val runtimeDirectory: File = get()
                        val installer: LocalRuntimeInstaller = get()
                        val launcher: LocalRuntimeProcessLauncher = get()
                        val runner: LocalRuntimeCommandRunner = get()
                        val acpRuntime =
                            LocalOpenCodeAcpRuntime(
                                runtimeDirectory = runtimeDirectory,
                                installedRuntimeProvider = installer::installedRuntime,
                                processStarter = launcher::startAcp,
                                commandRunner = { cmd, timeout, ws ->
                                    runner.runShell(
                                        cmd,
                                        timeout,
                                        workspaceDirectory = ws,
                                        outputLimit = LocalOpenCodeAcpRuntime.CLI_OUTPUT_LIMIT_CHARS,
                                    )
                                },
                                providerCredentials = get(),
                                customProviders = get(),
                            )
                        LocalRuntimeTarget(
                            runtimeManager = get(),
                            backend = LocalOpenCodeBackend(acpRuntime = acpRuntime),
                            messages = get(),
                            mcpConfig = AgentMcpConfig { listOf(File(runtimeDirectory, "environment/rootfs")).filter(File::isDirectory) },
                        )
                    },
                additionalTargets =
                    listOf(
                        AntigravityTarget(
                            AntigravityRuntime(get(), (get<LocalRuntimeInstaller>())::installedRuntime),
                        ),
                        // The application's own instance, not a second CodexTarget: Codex runs one
                        // long-lived app-server whose approvals and threads a second runtime would
                        // not see. Resolved lazily, after AndCodeApplication.onCreate has built it.
                        (androidContext().applicationContext as AndCodeApplication).codexTarget,
                    ),
            )
        }

        single {
            val settings: SecureSettingsRepository = get()
            GitHubApiClient(token = { settings.githubToken }, client = get())
        }

        single<PullRequestSessionStore> { get<SecureSettingsRepository>() }

        single {
            PullRequestStatusRepository(
                api = get(),
                scope = get(),
                sessionStore = get(),
                isMeteredNetwork = { isActiveNetworkMetered(androidContext()) },
            )
        }

        single {
            // Keep this in step with AndCodeApplication's hand-built repository: the screens use
            // that one today, but a Koin-resolved catalog must not lose the on-disk caches.
            val cacheDir = File(androidContext().filesDir, "catalog-cache")
            val cacheJson =
                Json {
                    ignoreUnknownKeys = true
                    isLenient = true
                    encodeDefaults = true
                }
            RuntimeCatalogRepository(
                registry = get(),
                scope = get(),
                providerCache = ProviderCatalogCache(cacheDir, cacheJson),
                agentCache = AgentCatalogCache(cacheDir, cacheJson),
                messages = get<AndroidRuntimeCatalogMessages>(),
            )
        }

        single {
            val notifications: RuntimeNotificationHelper = get()
            RuntimeActivityRepository(
                registry = get(),
                scope = get(),
                onPermissionAsked = { request, title, runtimeId ->
                    notifications.notifyPermission(request, title, runtimeId)
                },
                onSessionIdle = { sessionId, title, runtimeId ->
                    notifications.notifySessionComplete(sessionId, title, runtimeId)
                },
                onSessionError = { sessionId, message, _, runtimeId ->
                    notifications.notifySessionError(sessionId, message, runtimeId)
                },
                onQuestionAsked = { request, title, runtimeId ->
                    notifications.notifyQuestion(request, title, runtimeId)
                },
                onQuestionResolved = notifications::cancelQuestion,
                messages = get<AndroidRuntimeActivityMessages>(),
            )
        }
    }
