package com.yugahashimoto.andcode

import android.app.Application
import android.content.Context
import android.net.nsd.NsdManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.startup.AppInitializer
import com.yugahashimoto.andcode.core.api.GitHubApiClient
import com.yugahashimoto.andcode.core.diagnostics.AnalyticsReporter
import com.yugahashimoto.andcode.core.diagnostics.CrashLog
import com.yugahashimoto.andcode.core.diagnostics.CrashReporter
import com.yugahashimoto.andcode.core.lifecycle.AppForeground
import com.yugahashimoto.andcode.core.lifecycle.ProcessLifecycleAppForeground
import com.yugahashimoto.andcode.core.locale.AppLanguage
import com.yugahashimoto.andcode.core.notification.RuntimeNotificationHelper
import com.yugahashimoto.andcode.core.runtime.RuntimeWorkTracker
import com.yugahashimoto.andcode.core.storage.DeviceStorage
import com.yugahashimoto.andcode.core.storage.DeviceStorageAccess
import com.yugahashimoto.andcode.core.util.debounceFalseEdge
import com.yugahashimoto.andcode.core.util.isActiveNetworkMetered
import com.yugahashimoto.andcode.core.util.localIpv4Address
import com.yugahashimoto.andcode.data.connection.SecureSettingsRepository
import com.yugahashimoto.andcode.data.repository.AgentCatalogCache
import com.yugahashimoto.andcode.data.repository.AndroidRuntimeActivityMessages
import com.yugahashimoto.andcode.data.repository.AndroidRuntimeCatalogMessages
import com.yugahashimoto.andcode.data.repository.MessageSearchRepository
import com.yugahashimoto.andcode.data.repository.ProviderCatalogCache
import com.yugahashimoto.andcode.data.repository.PullRequestStatusRepository
import com.yugahashimoto.andcode.data.repository.RuntimeActivityRepository
import com.yugahashimoto.andcode.data.repository.RuntimeCatalogRepository
import com.yugahashimoto.andcode.data.repository.SessionAutoArchiver
import com.yugahashimoto.andcode.data.repository.SessionPullRequestDiscovery
import com.yugahashimoto.andcode.data.repository.UsageRepository
import com.yugahashimoto.andcode.data.schedule.ScheduleRepository
import com.yugahashimoto.andcode.data.settings.AppPreferencesRepository
import com.yugahashimoto.andcode.di.appModule
import com.yugahashimoto.andcode.di.viewModelModule
import com.yugahashimoto.andcode.feature.actions.ProjectActionsFileReader
import com.yugahashimoto.andcode.feature.androidcontrol.AndroidControlBridge
import com.yugahashimoto.andcode.feature.androidcontrol.AndroidUiTreeSerializer
import com.yugahashimoto.andcode.feature.androidcontrol.AppAndroidControlExecutor
import com.yugahashimoto.andcode.feature.androidcontrol.MainScreenScreenshot
import com.yugahashimoto.andcode.feature.androidcontrol.SettledScreenExecutor
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.AgentDisplaySession
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.agentDisplayStatusProvider
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.createAgentDisplaySession
import com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay.withAgentDisplay
import com.yugahashimoto.andcode.feature.androidcontrol.apkArchivePackageName
import com.yugahashimoto.andcode.feature.androidcontrol.privileged.AndroidDeviceLockChecker
import com.yugahashimoto.andcode.feature.androidcontrol.privileged.AndroidTermuxCommandRunner
import com.yugahashimoto.andcode.feature.androidcontrol.privileged.AndroidTermuxStatusProvider
import com.yugahashimoto.andcode.feature.androidcontrol.privileged.FilePrivilegedAuditLogger
import com.yugahashimoto.andcode.feature.androidcontrol.privileged.FileSuBinaryInspector
import com.yugahashimoto.andcode.feature.androidcontrol.privileged.NativeRootCommandRunner
import com.yugahashimoto.andcode.feature.androidcontrol.privileged.PrivilegedExecConfirmationBus
import com.yugahashimoto.andcode.feature.androidcontrol.privileged.PrivilegedExecController
import com.yugahashimoto.andcode.feature.androidcontrol.privileged.PrivilegedExecMode
import com.yugahashimoto.andcode.feature.androidcontrol.privileged.TermuxRuntimeConfig
import com.yugahashimoto.andcode.feature.assistant.AnswerReader
import com.yugahashimoto.andcode.feature.assistant.ttsSettings
import com.yugahashimoto.andcode.feature.chat.InterruptedRunTracker
import com.yugahashimoto.andcode.feature.chat.ProcessExitReasons
import com.yugahashimoto.andcode.feature.schedule.AppScheduleStore
import com.yugahashimoto.andcode.feature.schedule.ScheduleBridge
import com.yugahashimoto.andcode.feature.schedule.ScheduleManager
import com.yugahashimoto.andcode.feature.settings.AgentSettingsBridge
import com.yugahashimoto.andcode.feature.settings.AppAgentSettingsStore
import com.yugahashimoto.andcode.feature.support.GitHubStarCoordinator
import com.yugahashimoto.andcode.feature.support.GitHubStarService
import com.yugahashimoto.andcode.feature.todooverlay.FloatingTodoOverlayController
import com.yugahashimoto.andcode.feature.todooverlay.canDrawOverlays
import com.yugahashimoto.andcode.feature.wakeword.VoskModelStore
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.local.AdbConnectionManager
import com.yugahashimoto.andcode.runtime.local.AdbPortFinder
import com.yugahashimoto.andcode.runtime.local.AdbShellRunner
import com.yugahashimoto.andcode.runtime.local.AgentAccountStore
import com.yugahashimoto.andcode.runtime.local.AgentAccounts
import com.yugahashimoto.andcode.runtime.local.AgentMcpConfig
import com.yugahashimoto.andcode.runtime.local.AndroidClaudeMessages
import com.yugahashimoto.andcode.runtime.local.AndroidCodexMessages
import com.yugahashimoto.andcode.runtime.local.AndroidLocalRuntimeMessages
import com.yugahashimoto.andcode.runtime.local.AntigravityController
import com.yugahashimoto.andcode.runtime.local.AntigravityRuntime
import com.yugahashimoto.andcode.runtime.local.AntigravityTarget
import com.yugahashimoto.andcode.runtime.local.ClaudeCodeController
import com.yugahashimoto.andcode.runtime.local.ClaudeCodeRuntime
import com.yugahashimoto.andcode.runtime.local.ClaudeCodeTarget
import com.yugahashimoto.andcode.runtime.local.ClaudeSignInFiles
import com.yugahashimoto.andcode.runtime.local.ClaudeWorkspaceFiles
import com.yugahashimoto.andcode.runtime.local.CodexController
import com.yugahashimoto.andcode.runtime.local.CodexKeepAliveService
import com.yugahashimoto.andcode.runtime.local.CodexRuntime
import com.yugahashimoto.andcode.runtime.local.CodexSignInFiles
import com.yugahashimoto.andcode.runtime.local.CodexTarget
import com.yugahashimoto.andcode.runtime.local.CustomProviderStore
import com.yugahashimoto.andcode.runtime.local.DebianPackageCachePruner
import com.yugahashimoto.andcode.runtime.local.DefaultLocalRuntimeUpdateEngine
import com.yugahashimoto.andcode.runtime.local.GitCloneRepository
import com.yugahashimoto.andcode.runtime.local.GitCredentialHelper
import com.yugahashimoto.andcode.runtime.local.GuestAdbLogPruner
import com.yugahashimoto.andcode.runtime.local.GuestAdbServer
import com.yugahashimoto.andcode.runtime.local.GuestBuildCaches
import com.yugahashimoto.andcode.runtime.local.KeepAliveInputs
import com.yugahashimoto.andcode.runtime.local.KeepAliveNeed
import com.yugahashimoto.andcode.runtime.local.LocalOpenCodeAcpRuntime
import com.yugahashimoto.andcode.runtime.local.LocalOpenCodeBackend
import com.yugahashimoto.andcode.runtime.local.LocalProviderCredentialStore
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeAccessCoordinator
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeCommandRunner
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeDiagnosticsCollector
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeInstaller
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeManager
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeMessages
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeProcessLauncher
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeReleaseClient
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeServiceController
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeStops
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeTarget
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeUpdater
import com.yugahashimoto.andcode.runtime.local.LocalTerminalSessionFactory
import com.yugahashimoto.andcode.runtime.local.LoopbackDevServerProbe
import com.yugahashimoto.andcode.runtime.local.OrphanedRootfsPruner
import com.yugahashimoto.andcode.runtime.local.ProjectActionRunner
import com.yugahashimoto.andcode.runtime.local.ProotTmpPruner
import com.yugahashimoto.andcode.runtime.local.RuntimeSessionLog
import com.yugahashimoto.andcode.runtime.local.StaleAttachmentPruner
import com.yugahashimoto.andcode.runtime.local.StartupCommandsRunner
import com.yugahashimoto.andcode.runtime.local.SystemPromptStore
import com.yugahashimoto.andcode.runtime.local.TerminalSessionFactory
import com.yugahashimoto.andcode.runtime.local.VerifiedRuntimeDownloader
import com.yugahashimoto.andcode.runtime.local.applyOpenCodeSystemPrompt
import com.yugahashimoto.andcode.runtime.local.createGuestAdbServer
import com.yugahashimoto.andcode.runtime.local.createGuestAdbShell
import com.yugahashimoto.andcode.runtime.local.isInProgress
import com.yugahashimoto.andcode.runtime.local.keepAliveNeeds
import com.yugahashimoto.andcode.startup.CatalogReconcileInitializer
import com.yugahashimoto.andcode.startup.LOCAL_RUNTIME_ID
import com.yugahashimoto.andcode.startup.RuntimeAutoStartInitializer
import com.yugahashimoto.andcode.startup.selectRuntimeExplicitly
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import okhttp3.Cache
import okhttp3.OkHttpClient
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import java.io.File

class AndCodeApplication : Application() {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var settings: SecureSettingsRepository
        private set

    lateinit var preferences: AppPreferencesRepository
        private set

    /** The saved Claude Code sign-ins, switched on its settings screen (#877). */
    val claudeAccounts: AgentAccounts by lazy {
        AgentAccounts(
            store = AgentAccountStore(File(noBackupFilesDir, "agent-accounts/claude-code"), ClaudeSignInFiles(sharedRootfs())),
            // A turn, scheduled ones included, or a sign-in in progress would end up under two accounts.
            isBusy = { claudeCodeRuntime.hasTurnInFlight() || claudeCodeTarget.auth.state.value.isInProgress() },
            beforeChange = { claudeCodeRuntime.restartForNewSignIn() },
            afterChange = {
                // The finished sign-in still names the account it was made with; the card reads it first.
                claudeCodeTarget.auth.reset()
                claudeCodeController.refresh()
            },
            scope = applicationScope,
        )
    }

    /** The saved Codex sign-ins (#877). Its app-server keeps the account in memory, so it is restarted. */
    val codexAccounts: AgentAccounts by lazy {
        AgentAccounts(
            store = AgentAccountStore(File(noBackupFilesDir, "agent-accounts/codex"), CodexSignInFiles(sharedRootfs())),
            isBusy = { codexRuntime.hasTurnInFlight() },
            beforeChange = { codexRuntime.reloadSignIn() },
            afterChange = { codexController.refresh() },
            scope = applicationScope,
        )
    }

    /** The guest Linux environment every agent shares, where their sign-ins live. */
    private fun sharedRootfs(): File = File(filesDir, "runtime/environment/rootfs")

    /** Reads finished chat answers aloud while the chat's speaker switch is on (#873). */
    internal val answerReader: AnswerReader by lazy {
        AnswerReader(
            context = this,
            enabled = { preferences.state.value.readAnswersAloud },
            live = { preferences.state.value.readProgressAloud },
            ttsSettings = { settings.ttsSettings() },
        )
    }

    /**
     * The single source of truth for whether the device may suspend. Created at the very start of
     * [onCreate] so every collaborator built afterwards - the adb manager, the agent controllers,
     * the activity repository's bridge - can take it as a plain constructor dependency.
     */
    lateinit var runtimeWork: RuntimeWorkTracker
        private set

    /** Whether an activity of the app is on screen; see [AppForeground]. */
    lateinit var appForeground: AppForeground
        private set

    /**
     * Folds the open chat's task list, the floating-overlay opt-in, and the draw-over-other-apps
     * grant into the card the overlay service draws. App-scoped because the card has to keep
     * updating while the agent has switched the user into another app - after that, no
     * composition is collecting anything. Created lazily on first access (in `onCreate`, once
     * [preferences] and [appForeground] exist) so the property itself can stay a plain `val`.
     */
    val floatingTodoOverlay: FloatingTodoOverlayController by lazy { createFloatingTodoOverlay() }

    lateinit var localRuntimeManager: LocalRuntimeManager
        private set

    lateinit var localRuntimeController: LocalRuntimeServiceController
        private set

    lateinit var localRuntimeDiagnosticsCollector: LocalRuntimeDiagnosticsCollector
        private set

    lateinit var runtimeRegistry: RuntimeRegistry
        private set

    /** The local runtime's run log, shared from Diagnostics (#1051). Outside the runtime folder, so a reinstall keeps it. */
    val runtimeSessionLog: RuntimeSessionLog by lazy { RuntimeSessionLog(File(filesDir, "runtime-logs")) }

    /** Token use and cost across every chat, for the usage page; see [UsageRepository]. */
    lateinit var usage: UsageRepository
        private set

    lateinit var catalogRepository: RuntimeCatalogRepository
        private set

    lateinit var activityRepository: RuntimeActivityRepository
        private set

    /** Explains, once, a run that the previous process died in the middle of (see #499). */
    lateinit var interruptedRuns: InterruptedRunTracker
        private set

    lateinit var notifications: RuntimeNotificationHelper
        private set

    lateinit var scheduleRepository: ScheduleRepository
        private set

    lateinit var scheduleManager: ScheduleManager
        private set

    lateinit var providerCredentials: LocalProviderCredentialStore
        private set

    lateinit var customProviders: CustomProviderStore
        private set

    lateinit var voskModels: VoskModelStore
        private set

    lateinit var gitCloneRepository: GitCloneRepository
        private set

    lateinit var commandRunner: LocalRuntimeCommandRunner
        private set

    /** Null until created, which is after [adbConnectionManager], whose state it follows. */
    @Volatile
    private var guestAdbServer: GuestAdbServer? = null

    private fun onGuestAdbServer(command: String): String = guestAdbServer?.useServer(command) ?: command

    lateinit var terminalSessions: TerminalSessionFactory
        private set

    lateinit var projectActionRunner: ProjectActionRunner
        private set

    lateinit var projectActionsFiles: ProjectActionsFileReader
        private set

    lateinit var claudeCodeRuntime: ClaudeCodeRuntime
        private set

    lateinit var claudeCodeTarget: ClaudeCodeTarget
        private set

    /** Shared by every agent that can carry a system-prompt preset. */
    lateinit var systemPromptStore: SystemPromptStore
        private set

    lateinit var claudeCodeController: ClaudeCodeController
        private set

    lateinit var adbConnectionManager: AdbConnectionManager
        private set

    /** Keeps the agent's invisible display alive while the setting is on; see [AgentDisplaySession]. */
    lateinit var agentDisplaySession: AgentDisplaySession
        private set

    lateinit var antigravityRuntime: AntigravityRuntime
        private set

    lateinit var antigravityTarget: AntigravityTarget
        private set

    lateinit var codexRuntime: CodexRuntime
        private set

    lateinit var codexTarget: CodexTarget
        private set

    lateinit var antigravityController: AntigravityController
        private set

    lateinit var codexController: CodexController
        private set

    /** Which agents the shared sandbox holds, for callers that must not pay for a full runtime check. */
    lateinit var localRuntimeInstaller: LocalRuntimeInstaller
        private set

    lateinit var runtimeMessages: LocalRuntimeMessages
        private set

    lateinit var githubStarCoordinator: GitHubStarCoordinator
        private set

    lateinit var pullRequestStatusRepository: PullRequestStatusRepository
        private set
    internal lateinit var httpClient: OkHttpClient
        private set
    internal lateinit var publicHttpClient: OkHttpClient
        private set

    /** Searches the text of every chat's messages; see [MessageSearchRepository]. */
    lateinit var messageSearch: MessageSearchRepository
        private set

    lateinit var sessionPullRequestDiscovery: SessionPullRequestDiscovery
        private set

    lateinit var deviceStorageAccess: DeviceStorageAccess
        private set

    /** Per-call host confirmation queue for native root and Termux execution; never auto-accepted. */
    val privilegedExecConfirmationBus: PrivilegedExecConfirmationBus = PrivilegedExecConfirmationBus()

    lateinit var privilegedAuditLogger: FilePrivilegedAuditLogger
        private set

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguage.applyTo(newBase))
    }

    /**
     * Holds the local runtime's keep-alive while an OpenCode, Claude Code or Antigravity turn runs
     * (#841). One combined flow, so one runtime going idle cannot stop it while another is mid-turn.
     * With [AppPreferences.keepRuntimeBetweenTurns] on, the hold is taken when the app opens or a turn
     * runs and kept until Stop on the notification or the setting releases it (#1012, #1036).
     */
    private fun holdKeepAliveDuringTurns(openCode: LocalOpenCodeAcpRuntime) {
        applicationScope.launch {
            combine(
                combine(openCode.needsForeground, claudeCodeRuntime.needsForeground, antigravityRuntime.needsForeground) { a, b, c ->
                    a || b || c
                },
                keepRuntimeBetweenTurns,
                LocalRuntimeStops.requests,
                // With keeping on, opening the app takes the hold too (#1036), but only while the
                // runtime is installed and usable: a hold for none would only keep the phone awake.
                appForeground.foreground,
                localRuntimeManager.state.map { it is LocalRuntimeStatus.Ready }.distinctUntilChanged(),
                ::KeepAliveInputs,
            ).keepAliveNeeds()
                .dropWhile { it == KeepAliveNeed.None }
                .collectLatest { need ->
                    if (need != KeepAliveNeed.None) {
                        localRuntimeController.startKeepAlive(betweenTurns = need == KeepAliveNeed.BetweenTurns)
                    } else {
                        delay(CODEX_KEEPALIVE_STOP_GRACE_MS)
                        localRuntimeController.stopKeepAlive()
                    }
                }
        }
    }

    private val keepRuntimeBetweenTurns by lazy { preferences.state.map { it.keepRuntimeBetweenTurns }.distinctUntilChanged() }

    override fun onCreate() {
        super.onCreate()
        // First, so a crash in the rest of this method is recorded too.
        CrashLog.install(this)
        // CrashLog handles the local file; Crashlytics adds remote fatal and non-fatal reporting.
        CrashReporter.install()
        startKoin {
            androidContext(this@AndCodeApplication)
            modules(appModule, viewModelModule)
        }
        appForeground = ProcessLifecycleAppForeground.install()
        // Created early so every collaborator constructed below - the adb manager, the agent
        // controllers, the activity repository's bridge - can take it as a plain constructor
        // dependency instead of a nullable one wired in after the fact.
        runtimeWork = RuntimeWorkTracker()
        settings = SecureSettingsRepository(this)
        // Analytics and crash reporting are explicitly opt-in; source-code tooling should not
        // silently collect usage data or crash reports.
        AnalyticsReporter.install(this, settings.analyticsEnabled)
        CrashReporter.setEnabled(settings.analyticsEnabled)
        preferences = AppPreferencesRepository(settings)
        floatingTodoOverlay.start(applicationScope)
        scheduleRepository = ScheduleRepository(this).also { it.reconcileStaleRuns() }
        deviceStorageAccess = DeviceStorageAccess(this)
        // Asked on every sandbox launch rather than captured once: the user can grant all-files
        // access from system settings and come straight back without the process restarting.
        DeviceStorage.install { deviceStorageAccess.mounts() }
        notifications = RuntimeNotificationHelper(this)
        providerCredentials = LocalProviderCredentialStore(settings)
        customProviders = CustomProviderStore(settings)
        // Keep the shared default client uncached so authenticated requests (GitHub tokens, custom
        // provider keys) and multi-MB runtime downloads never write secrets or archives to disk.
        httpClient = OkHttpClient()
        // Dedicated cached child client (single DiskLruCache owner per process) for public,
        // unauthenticated metadata endpoints such as GitHub release checks.
        publicHttpClient =
            httpClient.newBuilder()
                .cache(Cache(File(cacheDir, "public-http-cache"), HTTP_CACHE_SIZE_BYTES))
                .build()
        // Application-scoped so that navigating away from voice settings does not abandon a model
        // download half-written.
        voskModels = VoskModelStore(this, applicationScope, httpClient)
        githubStarCoordinator =
            GitHubStarCoordinator(
                settings = settings,
                service = GitHubStarService(client = httpClient, tokenProvider = { settings.githubToken }),
                scope = applicationScope,
            )
        pullRequestStatusRepository =
            PullRequestStatusRepository(
                api = GitHubApiClient(token = { settings.githubToken }, client = httpClient),
                scope = applicationScope,
                sessionStore = settings,
                isMeteredNetwork = { isActiveNetworkMetered(this) },
            )
        // The registry is read when a search runs, by which time it is set.
        messageSearch = MessageSearchRepository(targets = { runtimeRegistry.targets.value })
        val runtimeDirectory = File(filesDir, "runtime")
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        val accessCoordinator = LocalRuntimeAccessCoordinator()
        val installer =
            LocalRuntimeInstaller(
                context = this,
                runtimeDirectory = runtimeDirectory,
                abi = abi,
                accessCoordinator = accessCoordinator,
                userAgentInstructions = { settings.agentInstructions },
            )
        localRuntimeInstaller = installer
        // Built-in MCP servers are otherwise only re-registered when OpenCode starts, which never
        // happens on a runtime without OpenCode (#609). Idempotent, and a failure is ignored.
        applicationScope.launch { runCatching { installer.provisionGuestCapabilitiesForExistingInstall() } }
        // Attachment copies in the workspace are never removed with their chat (#801); clear out
        // month-old ones once per app start, off the main thread.
        applicationScope.launch {
            runCatching { StaleAttachmentPruner.prune(File(runtimeDirectory, "workspace")) }
            // What is left of build caches the user cleared, if the app was stopped halfway (#800).
            runCatching { GuestBuildCaches.deleteRemoved(runtimeDirectory) }
            // Scratch entries proot leaves behind when one of its processes is killed (#800).
            runCatching { ProotTmpPruner.prune(File(runtimeDirectory, "proot-tmp")) }
            // adb's own log, which every start of an adb server adds to (#800).
            runCatching { GuestAdbLogPruner.prune(runtimeDirectory) }
            // Half-built environments of an install that was killed, often gigabytes each (#845).
            runCatching { OrphanedRootfsPruner.prune(runtimeDirectory) }
            // Debian packages the environment no longer has, and what apt built from dropped lists (#800).
            runCatching { DebianPackageCachePruner.prune(runtimeDirectory) }
        }
        // Guest startup commands (issue #379): read from the workspace on every runtime start,
        // launched detached so they can neither block nor fail the start itself.
        val startupCommandsRunner =
            StartupCommandsRunner(
                runtimeDirectory = runtimeDirectory,
                githubToken = { settings.githubToken },
            )
        val launcher =
            LocalRuntimeProcessLauncher(
                runtimeDirectory = runtimeDirectory,
                githubToken = { settings.githubToken },
                isMeteredNetwork = { isActiveNetworkMetered(this) },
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
        commandRunner =
            LocalRuntimeCommandRunner(
                runtimeDirectory = runtimeDirectory,
                installedRuntimeProvider = installer::installedRuntime,
                accessCoordinator = accessCoordinator,
                messages = AndroidLocalRuntimeMessages(this),
            )
        terminalSessions = LocalTerminalSessionFactory(runtimeDirectory, installer::installedRuntime, accessCoordinator)
        projectActionRunner =
            ProjectActionRunner(
                runtimeDirectory = runtimeDirectory,
                installedRuntimeProvider = installer::installedRuntime,
                accessCoordinator = accessCoordinator,
                githubToken = { settings.githubToken },
                beforeStart = { installed ->
                    GitCredentialHelper(installed.rootfs) { settings.githubToken }.let { helper ->
                        if (settings.githubToken.isNullOrBlank()) helper.remove() else helper.install()
                    }
                },
            )
        projectActionsFiles =
            ProjectActionsFileReader(
                workspaceHostDir = File(runtimeDirectory, "workspace"),
                rootfsHostDir = { installer.installedRuntime()?.rootfs },
            )
        val claudeMessages = AndroidClaudeMessages(this)
        claudeCodeRuntime =
            ClaudeCodeRuntime(
                runtimeDirectory,
                installer::installedRuntime,
                accessCoordinator,
                claudeMessages,
                githubToken = { settings.githubToken },
                modStatusEnabled = { settings.claudeModStatusLineEnabled },
            )
        // One store for every agent that can carry a preset, so a prompt the user wrote for Claude
        // Code is the same one OpenCode offers. Claude Code passes it per session on the command
        // line; OpenCode reads it from an instructions file, which is kept in step below.
        systemPromptStore = SystemPromptStore(File(runtimeDirectory, "claude-system-prompts.json"))
        claudeCodeTarget =
            ClaudeCodeTarget(
                runtime = claudeCodeRuntime,
                messages = claudeMessages,
                systemPrompts = systemPromptStore,
                terminalImportEnabled = { preferences.state.value.claudeImportTerminalSessionsEnabled },
            )
        antigravityRuntime = AntigravityRuntime(runtimeDirectory, installer::installedRuntime, githubToken = { settings.githubToken })
        antigravityTarget = AntigravityTarget(antigravityRuntime)
        antigravityController = AntigravityController(installer, antigravityTarget, runtimeWork, applicationScope)
        val codexMessages = AndroidCodexMessages(this)
        codexRuntime =
            CodexRuntime(
                runtimeDirectory = runtimeDirectory,
                installedRuntimeProvider = installer::installedRuntime,
                accessCoordinator = accessCoordinator,
                messages = codexMessages,
                githubToken = { settings.githubToken },
            )
        codexTarget = CodexTarget(codexRuntime, codexMessages)
        // Codex is a child of this process, so it is cut off from the network the moment the app has
        // nothing in the foreground on some devices: hold the app there while Codex is signing in or
        // running a turn (see CodexKeepAliveService).
        // The "keep between replies" setting holds Codex too (#1012).
        applicationScope.launch {
            combine(
                codexRuntime.needsForeground,
                keepRuntimeBetweenTurns,
                LocalRuntimeStops.requests,
                ::KeepAliveInputs,
            ).keepAliveNeeds().collectLatest { need ->
                if (need != KeepAliveNeed.None) {
                    CodexKeepAliveService.start(this@AndCodeApplication, betweenTurns = need == KeepAliveNeed.BetweenTurns)
                } else {
                    // A short grace before stopping: a sign-in cancelled the moment it began would
                    // otherwise stop the service before its onCreate reached startForeground, which
                    // the platform treats as a broken foreground-service start. collectLatest drops
                    // this stop if Codex needs the foreground again within the grace period.
                    delay(CODEX_KEEPALIVE_STOP_GRACE_MS)
                    CodexKeepAliveService.stop(this@AndCodeApplication)
                }
            }
        }
        codexController = CodexController(codexRuntime, codexTarget, installer, abi, runtimeWork, applicationScope)
        runtimeMessages = AndroidLocalRuntimeMessages(this)
        gitCloneRepository =
            GitCloneRepository(
                runtimeDirectory = runtimeDirectory,
                installedRuntimeProvider = installer::installedRuntime,
                accessCoordinator = accessCoordinator,
                githubToken = { settings.githubToken },
            )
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
                    // Pass the whole output: OpenCode can print warning lines before the version,
                    // and the version parser picks the line that carries it (issue #708).
                    result.output.trim().ifEmpty { error("OpenCode update candidate returned no version") }
                },
                accessCoordinator = accessCoordinator,
                messages = runtimeMessages,
            )
        val updateEngine =
            DefaultLocalRuntimeUpdateEngine(
                releaseClient = LocalRuntimeReleaseClient(publicHttpClient, tokenProvider = { settings.githubToken }),
                updater = updater,
            )
        val localOpenCodeFiles =
            ClaudeWorkspaceFiles(
                workspaceHostDir = File(runtimeDirectory, "workspace"),
                rootfsHostDir = File(runtimeDirectory, "environment/rootfs"),
                deviceStorage = DeviceStorage::mounts,
            )
        val localOpenCodeAcpRuntime =
            LocalOpenCodeAcpRuntime(
                runtimeDirectory = runtimeDirectory,
                installedRuntimeProvider = installer::installedRuntime,
                processStarter = launcher::startAcp,
                // The manager is assigned just below; this runs only when an ACP call launches.
                beforeLaunch = { localRuntimeManager.recoverInterruptedUpdate() },
                commandRunner = { commandText, timeoutSeconds, workspaceDir ->
                    commandRunner.runShell(
                        commandText,
                        timeoutSeconds,
                        workspaceDirectory = workspaceDir,
                        outputLimit = LocalOpenCodeAcpRuntime.CLI_OUTPUT_LIMIT_CHARS,
                    )
                },
                providerCredentials = providerCredentials,
                customProviders = customProviders,
                systemPrompt = { systemPromptStore.selectedPrompt() },
                sessionLog = runtimeSessionLog,
                runLogDetails = {
                    listOf(
                        "AndCode ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, ${BuildConfig.FLAVOR})",
                        "Device ${Build.MANUFACTURER} ${Build.MODEL}",
                        "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                    )
                },
            )
        val localOpenCodeBackend =
            LocalOpenCodeBackend(
                acpRuntime = localOpenCodeAcpRuntime,
                files = localOpenCodeFiles,
                runInWorkspace = { directory, script ->
                    val quotedDir = "'" + directory.replace("'", "'\\''") + "'"
                    val res =
                        commandRunner.runShell(
                            commandText = "cd $quotedDir && $script",
                            timeoutSeconds = 30L,
                            workspaceDirectory = File(runtimeDirectory, "workspace"),
                        )
                    res.output.takeIf { res.exitCode == 0 }
                },
            )
        localRuntimeManager =
            LocalRuntimeManager(
                runtimeDirectory = runtimeDirectory,
                abi = abi,
                installer = installer,
                processLauncher = launcher,
                updateEngine = updateEngine,
                onStopActiveProcess = { localOpenCodeAcpRuntime.stop() },
                systemPrompt = { systemPromptStore.selectedPrompt() },
                messages = runtimeMessages,
            )
        // Keeps OpenCode's instructions file in step with the selected preset while the runtime is
        // up. The start sequence writes it too (see LocalRuntimeManager's systemPrompt), which is
        // what covers a freshly installed guest filesystem; this collector is for switches made
        // afterwards. Claude Code needs none of it - it takes the prompt on the command line.
        applicationScope.launch {
            // Watches the presets as well as the selection: editing the text of the preset already
            // selected leaves selectedId untouched, and OpenCode would have gone on reading the old
            // wording until the next switch or restart. Claude Code needs no equivalent - it reads
            // the prompt out of the store at send time.
            combine(
                localRuntimeManager.state,
                systemPromptStore.selectedId,
                systemPromptStore.presets,
            ) { status, _, _ -> status }
                .collect { status ->
                    if (status !is LocalRuntimeStatus.Ready) return@collect
                    val rootfs = installer.installedRuntime()?.rootfs ?: return@collect
                    applyOpenCodeSystemPrompt(rootfs, systemPromptStore.selectedPrompt())
                }
        }

        localRuntimeDiagnosticsCollector =
            LocalRuntimeDiagnosticsCollector(
                runtimeDirectory = runtimeDirectory,
                abi = abi,
                statusProvider = localRuntimeManager::status,
                processMetricsProvider = { localOpenCodeAcpRuntime.metrics() ?: launcher.metrics() },
                commandExecutor = commandRunner::run,
                installedToolGroupsProvider = localRuntimeManager::installedAlpineToolGroups,
                environmentInstalledProvider = localRuntimeManager::runtimeEnvironmentInstalled,
                messages = runtimeMessages,
            )
        localRuntimeController = LocalRuntimeServiceController(this)
        adbConnectionManager =
            AdbConnectionManager(
                shellRunner = AdbShellRunner { command, timeoutSeconds -> commandRunner.runShell(command, timeoutSeconds) },
                connectionStore = settings,
                nsdManagerProvider = { getSystemService(Context.NSD_SERVICE) as? NsdManager },
                localAddressProvider = { localIpv4Address(this) },
                runtimeWork = runtimeWork,
                messages = runtimeMessages,
                appServerRunner =
                    AdbShellRunner { command, timeoutSeconds ->
                        commandRunner.runShell(command, timeoutSeconds, prepareCommand = ::onGuestAdbServer)
                    },
                appServer = { guestAdbServer },
            )
        // Keep the persisted wireless-debugging link alive for the whole process lifetime. The
        // loop is a cheap no-op until the user has connected once, and it self-heals the link
        // whenever the adb server inside the Linux runtime is restarted. The wake-lock lease for
        // this work is taken inside AdbConnectionManager itself, around each shell invocation - a
        // live `Connected` state is not leased here, since for anyone who has ever paired wireless
        // debugging that state is re-established every 30 seconds and would hold the lock forever;
        // it instead blocks the idle auto-stop directly, in LocalRuntimeService.checkIdleStop.
        // A context of its own gives the search an NsdManager the ADB settings screen does not use.
        val adbPortFinder =
            AdbPortFinder { createPackageContext(packageName, 0).getSystemService(Context.NSD_SERVICE) as? NsdManager }
        adbConnectionManager.startAutoReconnect(
            applicationScope,
            isListening = LoopbackDevServerProbe()::isListening,
            findPort = adbPortFinder::find,
        )
        guestAdbServer =
            createGuestAdbServer(
                applicationScope,
                runtimeDirectory,
                commandRunner,
                adbConnectionManager.state,
            )
        holdKeepAliveDuringTurns(localOpenCodeAcpRuntime)
        runtimeRegistry =
            RuntimeRegistry(
                store = settings,
                localTarget =
                    LocalRuntimeTarget(
                        runtimeManager = localRuntimeManager,
                        backend = localOpenCodeBackend,
                        messages = runtimeMessages,
                        files = localOpenCodeFiles,
                        mcpConfig = AgentMcpConfig { listOf(File(runtimeDirectory, "environment/rootfs")).filter(File::isDirectory) },
                    ),
                additionalTargets = listOf(claudeCodeTarget, antigravityTarget, codexTarget),
            )
        // Surface the installed/version state to the workspace picker without waiting for the
        // first chat to touch Antigravity.
        applicationScope.launch { antigravityTarget.connect() }
        // A setup without OpenCode has nothing else to establish a default runtime: the auto-start
        // path only ever selects the OpenCode-local target, so a Codex-only install used to open on
        // no runtime at all and send nowhere. Fill an empty selection with Codex once it connects;
        // selectIfUnset never overrides a runtime the user picked.
        applicationScope.launch {
            var previous: RuntimeState? = null
            codexTarget.state.collect { state ->
                // Only when OpenCode is not part of this setup: with it installed, OpenCode's own
                // Ready path establishes the default, and Codex's quicker `--version` check would
                // otherwise win that race and pick a Codex that may not be signed in yet.
                val openCodeInstalled = installer.installedMetadata()?.has(LocalAgent.OPEN_CODE) == true
                if (state is RuntimeState.Connected && !openCodeInstalled) runtimeRegistry.selectIfUnset(codexTarget.id)
                // The chat's agent and model lists were read while Codex was unusable, so they held
                // another runtime's (an OpenCode "build" agent, no Codex model) until something else
                // refreshed them. Re-read them when Codex recovers from being unusable - not on the
                // first connect at launch, which RuntimeCatalogRepository already loads by itself.
                val recovered = state is RuntimeState.Connected && (previous is RuntimeState.Unavailable || previous is RuntimeState.Failed)
                val codexSelected = runtimeRegistry.selected.value?.id == codexTarget.id
                if (recovered && codexSelected && ::catalogRepository.isInitialized) catalogRepository.refresh()
                previous = state
            }
        }
        claudeCodeController =
            ClaudeCodeController(
                target = claudeCodeTarget,
                runtime = claudeCodeRuntime,
                installer = installer,
                scope = applicationScope,
                runtimeWork = runtimeWork,
                messages = claudeMessages,
            )
        val catalogCacheJson =
            Json {
                ignoreUnknownKeys = true
                isLenient = true
                encodeDefaults = true
            }
        val catalogCacheDir = File(filesDir, "catalog-cache")
        usage = UsageRepository(targets = { runtimeRegistry.targets.value })
        catalogRepository =
            RuntimeCatalogRepository(
                registry = runtimeRegistry,
                scope = applicationScope,
                providerCache = ProviderCatalogCache(catalogCacheDir, catalogCacheJson),
                agentCache = AgentCatalogCache(catalogCacheDir, catalogCacheJson),
                messages = AndroidRuntimeCatalogMessages(this),
            )
        // Publish a newly fetched Claude Code model list as soon as the background exchange
        // finishes, so an already-open picker updates without waiting for the next tap. An empty
        // list matters too: signing out clears the cache, and the refreshed picker drops the old
        // account's models (showing the aliases until the signed-out list has been fetched).
        applicationScope.launch {
            claudeCodeRuntime.availableModels().drop(1).collect {
                if (runtimeRegistry.selected.value?.id == claudeCodeTarget.id) {
                    catalogRepository.refreshProvidersOnly()
                }
            }
        }
        // Learns each recent chat's pull requests from its transcript, so the drawer can badge a
        // chat the user has never opened. Built after the registry it reads targets from.
        sessionPullRequestDiscovery =
            SessionPullRequestDiscovery(
                scope = applicationScope,
                loadMessages = { ref -> runtimeRegistry.target(ref.runtimeId)?.listMessagesForScan(ref.session.id) },
                onDiscovered = pullRequestStatusRepository::trackSession,
            )
        activityRepository =
            RuntimeActivityRepository(
                registry = runtimeRegistry,
                scope = applicationScope,
                onPermissionAsked = { request, title, runtimeId ->
                    notifications.notifyPermission(request, title, runtimeId)
                },
                onPermissionResolved = notifications::cancelPermission,
                onSessionIdle = { sessionId, title, runtimeId ->
                    AnalyticsReporter.recordRuntimeSessionCompleted()
                    notifications.notifySessionComplete(sessionId, title, runtimeId)
                    githubStarCoordinator.onSessionCompleted()
                },
                onSessionError = { sessionId, message, errorType, runtimeId ->
                    AnalyticsReporter.recordRuntimeSessionError()
                    // Report only the runtime id and error type: the raw message can echo prompts,
                    // model output, file paths and hosts, and stays on-device in the notification.
                    CrashReporter.recordRuntimeSessionError(runtimeId, errorType)
                    notifications.notifySessionError(sessionId, message, runtimeId)
                },
                onQuestionAsked = { request, title, runtimeId ->
                    notifications.notifyQuestion(request, title, runtimeId)
                },
                onQuestionResolved = notifications::cancelQuestion,
                // A run that dies in the background used to be silent by design: no event, no
                // notification, and a drawer spinner that never stopped.
                onSessionStalled = { sessionId, title, diagnosis, runtimeId ->
                    AnalyticsReporter.recordRuntimeSessionStalled(diagnosis.reason)
                    if (runtimeId == LOCAL_RUNTIME_ID) {
                        runtimeSessionLog.append("session $sessionId stalled: ${diagnosis.reason.name}")
                    }
                    notifications.notifySessionStalled(sessionId, title, diagnosis, runtimeId)
                },
                unreadStore = settings,
                messages = AndroidRuntimeActivityMessages(this),
            )
        SessionAutoArchiver(
            registry = runtimeRegistry,
            catalog = catalogRepository,
            activeSessionIds = { activityRepository.state.value.activeSessionIds },
            preferences = preferences.state,
            scope = applicationScope,
        ).start()
        // A chat or agent run in flight is real work happening on the runtime's proot process,
        // so it holds the device awake until the session settles - wired here rather than inside
        // the repository's own constructor, which has no reason to know about wake locks.
        //
        // debounceFalseEdge rides out a momentary SSE/HTTP blip: activeSessionIds is cleared the
        // instant the runtime target leaves Connected/Connecting (see RuntimeActivityRepository),
        // and releasing this lease on that same instant would let the device suspend mid-run and
        // freeze the proot child - precisely the failure the wake-lock rework exists to prevent.
        // Only a drop that holds for the whole grace window releases the lease.
        bridgeLeaseToWork(
            tag = "sessions",
            hasWork =
                activityRepository.state.map { it.activeSessionIds.isNotEmpty() }
                    .distinctUntilChanged()
                    .debounceFalseEdge(SESSIONS_LEASE_GRACE_MILLIS),
            scope = applicationScope,
        )
        // Read before anything new is recorded: whatever is stored belongs to the previous process.
        interruptedRuns = InterruptedRunTracker(store = settings, readExitReason = { ProcessExitReasons.readLast(this) })
        interruptedRuns.track(
            activeSessionIds = activityRepository.state.map { it.activeSessionIds },
            scope = applicationScope,
        )
        githubStarCoordinator.refresh()
        scheduleManager = ScheduleManager(this, scheduleRepository)
        // Re-arm alarms for schedules that were saved in a previous process lifetime.
        scheduleManager.rescheduleAll()
        // Let guest agents read and manage schedules through the and-code-schedule MCP server.
        // The guest can only be asking for something while it can run: the app is on screen, or
        // something holds runtimeWork (and with it the wake lock). With neither, the device is free
        // to suspend and the guest freezes with it, so the loop stays parked instead of polling for
        // the life of the process.
        val scheduleBridge = ScheduleBridge(File(runtimeDirectory, "workspace"), AppScheduleStore(scheduleRepository, scheduleManager))
        val scheduleBridgeActive =
            combine(appForeground.foreground, runtimeWork.active) { foreground, working -> foreground || working }
                .distinctUntilChanged()
        applicationScope.launch { scheduleBridge.run(scheduleBridgeActive) }
        // Same gating for the settings bridge: agents manage app settings and MCP servers through it.
        val agentSettingsBridge =
            AgentSettingsBridge(
                File(runtimeDirectory, "workspace"),
                AppAgentSettingsStore(preferences),
                AgentMcpConfig {
                    val environment = File(runtimeDirectory, "environment")
                    listOf(File(environment, "rootfs"), File(environment, "antigravity-rootfs")).filter(File::isDirectory)
                },
            )
        applicationScope.launch { agentSettingsBridge.run(scheduleBridgeActive) }
        // Opt-in Android device control MCP bridge (default OFF, user-only toggle in Settings).
        val androidControlWorkspace = File(runtimeDirectory, "workspace")
        val androidAdbShell = createGuestAdbShell(commandRunner, runtimeDirectory, runtimeMessages) { guestAdbServer }
        agentDisplaySession =
            createAgentDisplaySession(
                this,
                applicationScope,
                preferences.state,
                adbConnectionManager,
                androidAdbShell,
                androidControlWorkspace,
            )
        val androidAdbState = { adbConnectionManager.state.value }
        privilegedAuditLogger = FilePrivilegedAuditLogger(File(filesDir, FilePrivilegedAuditLogger.DEFAULT_RELATIVE_PATH))
        val termuxStatusProvider = AndroidTermuxStatusProvider(this)
        val privilegedExecController =
            PrivilegedExecController(
                workspaceDir = androidControlWorkspace,
                rootExecMode = { PrivilegedExecMode.fromWire(preferences.state.value.rootExecMode) },
                suBinaryInspector = FileSuBinaryInspector(),
                rootCommandRunner = NativeRootCommandRunner(),
                confirmer = privilegedExecConfirmationBus,
                auditLogger = privilegedAuditLogger,
                termux =
                    TermuxRuntimeConfig(
                        mode = { PrivilegedExecMode.fromWire(preferences.state.value.termuxExecMode) },
                        statusProvider = termuxStatusProvider,
                        commandRunner = AndroidTermuxCommandRunner(this, termuxStatusProvider),
                    ),
                deviceLockChecker = AndroidDeviceLockChecker(this),
            )
        // Block Accessibility/UI access to AndCode itself whenever root or Termux mode is active
        // (while leaving debug builds of AndCode inspectable when both privileged modes are off).
        applicationScope.launch {
            preferences.state
                .map(::isPrivilegedControlActive)
                .distinctUntilChanged()
                .collect(AndroidUiTreeSerializer::setBlockSelfPackage)
        }
        val androidControlBridge =
            AndroidControlBridge(
                workspaceDir = androidControlWorkspace,
                isEnabled = { preferences.state.value.androidDeviceControlEnabled },
                isApkInstallEnabled = { preferences.state.value.androidApkInstallEnabled },
                privilegedExec = privilegedExecController,
                executor =
                    withAgentDisplay(
                        base =
                            AppAndroidControlExecutor(
                                context = this,
                                adbStateProvider = androidAdbState,
                                adbShellRunner = androidAdbShell,
                                apkPackageName = { apkGuestPath -> apkArchivePackageName(this, androidControlWorkspace, apkGuestPath) },
                                agentDisplayStatus = agentDisplayStatusProvider(agentDisplaySession, preferences.state),
                                mainScreenScreenshot = MainScreenScreenshot(androidControlWorkspace),
                            ),
                        context = this,
                        session = agentDisplaySession,
                        preferences = preferences.state,
                        adbStateProvider = androidAdbState,
                        adbShellRunner = androidAdbShell,
                        workspaceDir = androidControlWorkspace,
                    ).let { SettledScreenExecutor(it, packageName) },
            )
        applicationScope.launch { androidControlBridge.run(scheduleBridgeActive) }
        observeForegroundForRuntimeRestart()
        scheduleDeferredInitialization()
    }

    /**
     * Keeps onboarding in step with the installed runtime on every actual entry into the foreground
     * - the app's own cold start included. A reinstalled APK landing on a device with the runtime
     * already set up must not be sent back through onboarding.
     *
     * There is no resident server to bring back any more: the on-device OpenCode process is spawned
     * on demand by [LocalOpenCodeAcpRuntime], so nothing is restarted here.
     */
    private fun observeForegroundForRuntimeRestart() {
        applicationScope.launch {
            appForeground.foreground.collect { inForeground ->
                if (!inForeground) return@collect
                val installedMetadata = localRuntimeInstaller::installedMetadata
                RuntimeAutoStartInitializer.syncOnboardingCompleted(this@AndCodeApplication, installedMetadata)
            }
        }
    }

    /**
     * Switches to [id] on an explicit user choice, refreshing the catalog if local OpenCode was
     * already selected while stopped so it boots on demand rather than staying disconnected.
     */
    fun selectRuntime(id: String) {
        selectRuntimeExplicitly(
            id = id,
            registry = runtimeRegistry,
            catalog = catalogRepository,
            localStatus = localRuntimeManager.state.value,
        )
    }

    /**
     * Keeps exactly one [RuntimeWorkTracker] lease under [tag] alive for as long as [hasWork]
     * reports true, releasing it the instant that flips - the lease's own idempotent release means
     * a lease this function no longer references is never touched twice.
     *
     * Also holds a CPU wake lock directly for the same span. [LocalRuntimeService] holds one of
     * its own, but only while the service itself is running: when the platform refuses the
     * foreground promotion the service gives up in `onCreate`, yet the server can still be started
     * on demand afterwards - leaving runs with no wake lock at all, so the first screen-off
     * suspends the device, freezes the PRoot child mid-stream, and every provider socket it held
     * comes back reset. This bridge lives in the application scope either way, so the lock follows
     * the sessions lease rather than the service's lifecycle. Held without a timeout because it
     * is released on the same edges (and in `finally`) as the lease it mirrors; process death
     * releases it regardless.
     */
    private fun bridgeLeaseToWork(
        tag: String,
        hasWork: Flow<Boolean>,
        scope: CoroutineScope,
    ) {
        val sessionsWakeLock =
            getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, SESSIONS_WAKELOCK_TAG)
                ?.apply { setReferenceCounted(false) }
        scope.launch {
            var lease: RuntimeWorkTracker.Lease? = null
            try {
                hasWork.collect { active ->
                    if (active) {
                        if (lease == null) {
                            lease = runtimeWork.acquire(tag)
                            runCatching { sessionsWakeLock?.acquire() }
                        }
                    } else {
                        lease?.release()
                        lease = null
                        if (sessionsWakeLock?.isHeld == true) {
                            runCatching { sessionsWakeLock.release() }
                        }
                    }
                }
            } finally {
                // A held lease outliving its flow would pin runtimeWork.active to true for the rest
                // of the process - the wake lock held forever, which is the exact symptom this
                // whole rework exists to remove. Both flows passed in today are StateFlows that
                // never end, so this is insurance rather than a live path.
                lease?.release()
                if (sessionsWakeLock?.isHeld == true) {
                    runCatching { sessionsWakeLock.release() }
                }
            }
        }
    }

    private fun createFloatingTodoOverlay(): FloatingTodoOverlayController =
        FloatingTodoOverlayController(
            context = this,
            enabledFlow = preferences.state.map { it.floatingTodoOverlayEnabled }.distinctUntilChanged(),
            isAppForegroundFlow = appForeground.foreground,
            overlayPermissionGranted = { canDrawOverlays(this) },
        )

    private fun scheduleDeferredInitialization() {
        Handler(Looper.getMainLooper()).post {
            AppInitializer.getInstance(this)
                .initializeComponent(CatalogReconcileInitializer::class.java)
            AppInitializer.getInstance(this)
                .initializeComponent(RuntimeAutoStartInitializer::class.java)
        }
    }

    private companion object {
        private const val CODEX_KEEPALIVE_STOP_GRACE_MS = 2_000L
        private const val HTTP_CACHE_SIZE_BYTES = 10L * 1024L * 1024L

        /**
         * How long [debounceFalseEdge] rides out a drop to "no active sessions" before releasing
         * the `"sessions"` wake-lock lease. Long enough to survive a transient SSE/HTTP blip during
         * a long agent run, short enough that a genuine end still releases the lock promptly.
         *
         * Three minutes rather than one: the drop this rides out is not only a blip, it is also
         * the runtime restarting under a run (an update, a crash restart) - and the server takes
         * longer than a minute to come back through those, MCP connections and all. Releasing the
         * lease into that window lets the device suspend with a run genuinely still in flight on
         * the other side of the restart, freezing the PRoot child and resetting the provider
         * sockets the resumed turn is about to open.
         */
        private const val SESSIONS_LEASE_GRACE_MILLIS = 180_000L
        private const val SESSIONS_WAKELOCK_TAG = "opencode:sessions"
    }
}

private fun isPrivilegedControlActive(prefs: com.yugahashimoto.andcode.data.settings.AppPreferences): Boolean =
    prefs.androidDeviceControlEnabled &&
        (
            PrivilegedExecMode.fromWire(prefs.rootExecMode) != PrivilegedExecMode.DISABLED ||
                PrivilegedExecMode.fromWire(prefs.termuxExecMode) != PrivilegedExecMode.DISABLED
        )
