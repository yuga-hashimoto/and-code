package com.yugahashimoto.andcode.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.BuildConfig
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.UrlLauncher
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.core.diagnostics.CrashLog
import com.yugahashimoto.andcode.core.launchSafely
import com.yugahashimoto.andcode.core.storage.DeviceStorage
import com.yugahashimoto.andcode.data.browser.GuestBrowserLastUrl
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.data.settings.DraftRepository
import com.yugahashimoto.andcode.data.settings.SessionContinuityRepository
import com.yugahashimoto.andcode.data.settings.SessionEffortRepository
import com.yugahashimoto.andcode.feature.actions.ProjectActionsOverlay
import com.yugahashimoto.andcode.feature.actions.ProjectActionsViewModel
import com.yugahashimoto.andcode.feature.activity.ActivityViewModel
import com.yugahashimoto.andcode.feature.androidcontrol.privileged.PrivilegedExecConfirmDialog
import com.yugahashimoto.andcode.feature.androidcontrol.rememberAndroidControlStatus
import com.yugahashimoto.andcode.feature.androidcontrol.shouldShowAndroidControlSetup
import com.yugahashimoto.andcode.feature.archive.ArchiveScreen
import com.yugahashimoto.andcode.feature.archive.ArchiveViewModel
import com.yugahashimoto.andcode.feature.archive.listArchivedChats
import com.yugahashimoto.andcode.feature.assistant.SpeechPermissions
import com.yugahashimoto.andcode.feature.assistant.SpeechRecognizerManager
import com.yugahashimoto.andcode.feature.assistant.SpeechResult
import com.yugahashimoto.andcode.feature.assistant.SpeechTranscriptAccumulator
import com.yugahashimoto.andcode.feature.assistant.VoiceDictationOutcome
import com.yugahashimoto.andcode.feature.assistant.VoiceDictationPolicy
import com.yugahashimoto.andcode.feature.assistant.VoiceDictationSilenceTracker
import com.yugahashimoto.andcode.feature.browser.BrowserCommand
import com.yugahashimoto.andcode.feature.browser.BrowserHandoff
import com.yugahashimoto.andcode.feature.browser.GuestBrowserCommandWatcher
import com.yugahashimoto.andcode.feature.browser.PreviewTarget
import com.yugahashimoto.andcode.feature.browser.PreviewUiState
import com.yugahashimoto.andcode.feature.browser.activeWorkspaceHostDirectory
import com.yugahashimoto.andcode.feature.browser.browserStatusFile
import com.yugahashimoto.andcode.feature.chat.ChatContinuation
import com.yugahashimoto.andcode.feature.chat.ChatHomeScreen
import com.yugahashimoto.andcode.feature.chat.ChatViewModel
import com.yugahashimoto.andcode.feature.chat.LocalToggleBackupModel
import com.yugahashimoto.andcode.feature.chat.SessionToolsActions
import com.yugahashimoto.andcode.feature.chat.SessionToolsUiState
import com.yugahashimoto.andcode.feature.chat.SubagentInfo
import com.yugahashimoto.andcode.feature.chat.agentBrowserPreviewTarget
import com.yugahashimoto.andcode.feature.chat.loopbackPreviewTargets
import com.yugahashimoto.andcode.feature.chat.runningSessionPreviewTargets
import com.yugahashimoto.andcode.feature.chat.runtimeModelCatalogue
import com.yugahashimoto.andcode.feature.inbox.InboxScreen
import com.yugahashimoto.andcode.feature.inbox.InboxViewModel
import com.yugahashimoto.andcode.feature.onboarding.AndroidSetupScreen
import com.yugahashimoto.andcode.feature.onboarding.OnboardingChoiceScreen
import com.yugahashimoto.andcode.feature.schedule.ScheduleEditorScreen
import com.yugahashimoto.andcode.feature.schedule.ScheduleListScreen
import com.yugahashimoto.andcode.feature.schedule.ScheduleRunsScreen
import com.yugahashimoto.andcode.feature.schedule.ScheduleViewModel
import com.yugahashimoto.andcode.feature.search.MessageSearchScreen
import com.yugahashimoto.andcode.feature.search.MessageSearchViewModel
import com.yugahashimoto.andcode.feature.settings.AndroidControlSetupSheet
import com.yugahashimoto.andcode.feature.settings.CodexSignInActions
import com.yugahashimoto.andcode.feature.settings.CodexSignInViewModel
import com.yugahashimoto.andcode.feature.settings.DiagnosticsSheet
import com.yugahashimoto.andcode.feature.settings.GitHubRepo
import com.yugahashimoto.andcode.feature.settings.SettingsViewModel
import com.yugahashimoto.andcode.feature.usage.UsageScreen
import com.yugahashimoto.andcode.feature.usage.UsageViewModel
import com.yugahashimoto.andcode.feature.wakeword.WakeWordService
import com.yugahashimoto.andcode.feature.wakeword.WakeWordSettingsPolicy
import com.yugahashimoto.andcode.feature.workspace.WorkspaceViewModel
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.runtime.local.AttachmentImporter
import com.yugahashimoto.andcode.runtime.local.AttachmentSupport
import com.yugahashimoto.andcode.runtime.local.GitCloneResult
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeOperationResult
import com.yugahashimoto.andcode.runtime.local.LoopbackDevServerProbe
import com.yugahashimoto.andcode.runtime.local.RemoteAttachmentDecision
import com.yugahashimoto.andcode.runtime.local.singleOtherImportedProject
import com.yugahashimoto.andcode.runtime.local.summarizeImportedProjects
import com.yugahashimoto.andcode.startup.LOCAL_RUNTIME_ID
import com.yugahashimoto.andcode.ui.navigation.ADB_SETTINGS_ROUTE
import com.yugahashimoto.andcode.ui.navigation.ClaudeSettingsActions
import com.yugahashimoto.andcode.ui.navigation.DRAWER_ROOT_ROUTES
import com.yugahashimoto.andcode.ui.navigation.ROUTE_ANDROID_SETUP
import com.yugahashimoto.andcode.ui.navigation.ROUTE_ARCHIVE
import com.yugahashimoto.andcode.ui.navigation.ROUTE_CHAT
import com.yugahashimoto.andcode.ui.navigation.ROUTE_GUEST_BROWSER
import com.yugahashimoto.andcode.ui.navigation.ROUTE_INBOX
import com.yugahashimoto.andcode.ui.navigation.ROUTE_ONBOARDING
import com.yugahashimoto.andcode.ui.navigation.ROUTE_REMOTE_CONNECTION
import com.yugahashimoto.andcode.ui.navigation.ROUTE_SCHEDULES
import com.yugahashimoto.andcode.ui.navigation.ROUTE_SCHEDULE_EDIT
import com.yugahashimoto.andcode.ui.navigation.ROUTE_SEARCH
import com.yugahashimoto.andcode.ui.navigation.ROUTE_SETTINGS
import com.yugahashimoto.andcode.ui.navigation.ROUTE_SETTINGS_AGENT_CODEX
import com.yugahashimoto.andcode.ui.navigation.ROUTE_SETTINGS_PROVIDERS
import com.yugahashimoto.andcode.ui.navigation.ROUTE_SETTINGS_VOICE
import com.yugahashimoto.andcode.ui.navigation.ROUTE_USAGE
import com.yugahashimoto.andcode.ui.navigation.ROUTE_WORKSPACES
import com.yugahashimoto.andcode.ui.navigation.SCHEDULE_DETAIL_ROUTE_PATTERN
import com.yugahashimoto.andcode.ui.navigation.SCHEDULE_EDIT_ARG_ID
import com.yugahashimoto.andcode.ui.navigation.SCHEDULE_EDIT_ROUTE_PATTERN
import com.yugahashimoto.andcode.ui.navigation.WORKSPACE_DETAIL_ROUTE
import com.yugahashimoto.andcode.ui.navigation.decodeRouteArg
import com.yugahashimoto.andcode.ui.navigation.guestBrowserRoute
import com.yugahashimoto.andcode.ui.navigation.scheduleDetailRoute
import com.yugahashimoto.andcode.ui.navigation.scheduleEditRoute
import com.yugahashimoto.andcode.ui.navigation.settingsNavGraph
import com.yugahashimoto.andcode.ui.navigation.terminalRoute
import com.yugahashimoto.andcode.ui.navigation.workspaceNavGraph
import com.yugahashimoto.andcode.ui.theme.AndCodeTheme
import com.yugahashimoto.andcode.ui.theme.AppTheme
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** How often the open chat asks GitHub whether its pull requests have moved on. */
private const val PULL_REQUEST_REFRESH_INTERVAL_MS = 30_000L
private const val VOICE_RESTART_DELAY_MS = 200L
private const val DRAWER_BUILD_DELAY_MS = 1_000L

private fun speechLocaleTag(context: android.content.Context): String {
    val locale =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            context.resources.configuration.locales[0]
        } else {
            @Suppress("DEPRECATION")
            context.resources.configuration.locale
        }
    return locale?.toLanguageTag()?.takeIf { it.isNotBlank() } ?: "en-US"
}

internal data class RelativeTimeParts(
    val minutes: Long,
    val hours: Long,
    val days: Long,
)

internal fun computeRelativeTimeParts(
    epochMillis: Long,
    nowMillis: Long,
): RelativeTimeParts {
    val diffMillis = (nowMillis - epochMillis).coerceAtLeast(0L)
    val minutes = diffMillis / 60_000L
    val hours = minutes / 60L
    val days = hours / 24L
    return RelativeTimeParts(minutes = minutes, hours = hours, days = days)
}

private fun relativeTimeLabel(
    context: android.content.Context,
    epochMillis: Long,
    nowMillis: Long = System.currentTimeMillis(),
): String {
    val parts = computeRelativeTimeParts(epochMillis = epochMillis, nowMillis = nowMillis)
    return when {
        parts.minutes < 1L -> context.getString(R.string.drawer_time_just_now)
        parts.hours < 1L -> context.getString(R.string.drawer_time_minutes_ago, parts.minutes)
        parts.days < 1L -> context.getString(R.string.drawer_time_hours_ago, parts.hours)
        else -> context.getString(R.string.drawer_time_days_ago, parts.days)
    }
}

private val CollapsedSectionsSaver =
    Saver<Set<String>, ArrayList<String>>(
        save = { ArrayList(it) },
        restore = { it.toSet() },
    )

/** A conversation waiting for the view model keyed to [targetRuntimeId] to pick it up. */
private data class PendingContinuation(
    val targetRuntimeId: String,
    val continuation: ChatContinuation,
)

@Composable
fun AndCodeApp(
    onOpenAssistantSettings: () -> Unit,
    assistantActive: Boolean = false,
    appTheme: AppTheme = AppTheme.DARK,
    uiFontSize: Int = 16,
    chatDeepLink: ChatDeepLink? = null,
    onChatDeepLinkConsumed: () -> Unit = {},
) {
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val app = context.applicationContext as AndCodeApplication
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    var pendingSession by remember { mutableStateOf<Pair<String, String>?>(null) }

    // What was typed in the drawer's search when "Search messages" was tapped; the search screen
    // starts on it.
    var pendingSearchQuery by remember { mutableStateOf("") }
    // A chat that moves to another agent mid-session hands its transcript to the target runtime's
    // single chat view model through this one-shot seed, which is applied by [ChatViewModel.continueFrom].
    var pendingContinuation by remember { mutableStateOf<PendingContinuation?>(null) }
    val effortStore = remember { SessionEffortRepository(context.applicationContext) }
    val continuityStore = remember { SessionContinuityRepository(context.applicationContext) }
    var selectedWorkspace by remember { mutableStateOf<WorkspaceRef?>(null) }
    var notificationsEnabled by remember { mutableStateOf(true) }
    var showCloneDialog by remember { mutableStateOf(false) }
    var showDiagnostics by remember { mutableStateOf(false) }
    // The chat preview: gone, the full card, or collapsed to a floating button. The last target is
    // kept after Cancel so the "Preview" chip can restart it without asking the agent again.
    var previewState by remember { mutableStateOf<PreviewUiState>(PreviewUiState.None) }
    var lastPreviewTarget by remember { mutableStateOf<PreviewTarget?>(null) }
    var restoreAgentPreviewOnBrowserBack by remember { mutableStateOf(false) }

    val selectedRuntime by app.runtimeRegistry.selected.collectAsState()
    val runtimeTargets by app.runtimeRegistry.targets.collectAsState()
    val preferences by app.preferences.state.collectAsState()
    val readingAloud by app.answerReader.speaking.collectAsState()
    // The and-code-android MCP toggle flips from the settings screen or the built-in opt-in
    // dialog; either way the user just said yes to device control, so that is the moment to walk
    // them through the OS permissions Android only lets them grant themselves.
    var showAndroidControlSetup by rememberSaveable { mutableStateOf(false) }
    var androidControlWasEnabled by remember { mutableStateOf(preferences.androidDeviceControlEnabled) }
    LaunchedEffect(preferences.androidDeviceControlEnabled) {
        val enabled = preferences.androidDeviceControlEnabled
        if (shouldShowAndroidControlSetup(enabled = enabled, wasEnabled = androidControlWasEnabled)) {
            showAndroidControlSetup = true
        }
        androidControlWasEnabled = enabled
    }
    val antigravityState by app.antigravityController.state.collectAsState()
    val codexState by app.codexController.state.collectAsState()
    val codexSignInViewModel: CodexSignInViewModel =
        androidx.lifecycle.viewmodel.compose.viewModel(
            key = "setup-codex-sign-in",
            factory = ViewModelFactory { CodexSignInViewModel(app.codexTarget, onSignedIn = app.codexController::refresh) },
        )
    val codexSignInDialog by codexSignInViewModel.dialog.collectAsState()

    var collapsedSections by rememberSaveable(stateSaver = CollapsedSectionsSaver) {
        mutableStateOf(setOf<String>())
    }

    val workspaceViewModel: WorkspaceViewModel =
        viewModel(
            key = "workspaces",
            factory =
                ViewModelFactory {
                    WorkspaceViewModel(
                        app.runtimeRegistry,
                        app.catalogRepository,
                        app.localRuntimeManager,
                        app.localRuntimeController,
                        app.settings,
                        java.io.File(context.filesDir, "runtime/workspace"),
                        incompleteConnectionMessage = context.getString(R.string.connection_info_incomplete),
                        claudeCode = app.claudeCodeController,
                    )
                },
        )
    val workspaceState by workspaceViewModel.state.collectAsState()

    val activityViewModel: ActivityViewModel =
        viewModel(
            key = "activity",
            factory =
                ViewModelFactory {
                    ActivityViewModel(
                        catalog = app.catalogRepository,
                        activity = app.activityRepository,
                    )
                },
        )
    val activityState by activityViewModel.state.collectAsState()

    val settingsViewModel: SettingsViewModel =
        viewModel(
            key = "settings",
            factory =
                ViewModelFactory {
                    SettingsViewModel(
                        catalog = app.catalogRepository,
                        preferences = app.preferences,
                        credentials = app.providerCredentials,
                        customProviders = app.customProviders,
                        settings = app.settings,
                        registry = app.runtimeRegistry,
                        voskModels = app.voskModels,
                        providerDisconnectRejectedMessage = context.getString(R.string.provider_disconnect_rejected),
                        customProviderInvalidMessage = context.getString(R.string.provider_custom_invalid),
                        customProviderFetchNeedsBaseUrlMessage = context.getString(R.string.provider_custom_fetch_needs_base_url),
                        customProviderFetchEmptyMessage = context.getString(R.string.provider_custom_fetch_empty),
                        customProviderFetchFailedMessage = context.getString(R.string.provider_custom_fetch_failed),
                        providerApiKeyTimeoutMessage = context.getString(R.string.provider_api_key_save_timeout),
                        providerApiKeyRuntimeUnavailableMessage = context.getString(R.string.provider_api_key_runtime_unavailable),
                    )
                },
        )
    val settingsState by settingsViewModel.state.collectAsState()

    val scheduleViewModel: ScheduleViewModel =
        viewModel(
            key = "schedules",
            factory =
                ViewModelFactory {
                    ScheduleViewModel(app.scheduleRepository, app.scheduleManager)
                },
        )
    val schedules by scheduleViewModel.schedules.collectAsState()
    val scheduleRuns by scheduleViewModel.runs.collectAsState()

    // A crash the user hit while away from a computer is only recoverable from here. Copying is
    // what discards the record; closing the dialog only hides it, and the diagnostics sheet still
    // has it until it has been copied or a later crash replaces it.
    var lastCrash by remember { mutableStateOf(CrashLog.read(context)) }
    lastCrash?.let { report ->
        CrashReportDialog(
            report = report,
            onCopied = {
                CrashLog.clear(context)
                lastCrash = null
            },
            onDismiss = { lastCrash = null },
        )
    }

    // Which chat the user is actually looking at. A run that finishes while they are elsewhere has
    // to stay unread, so this is tracked separately from the chat view model's own session.
    val visibleChatSessionId = remember { mutableStateOf<String?>(null) }

    // A retained chat can drain its queue after the user has selected another runtime.
    val chatRuntimeId = selectedRuntime?.id
    val chatViewModel: ChatViewModel =
        viewModel(
            key = "chat-${selectedRuntime?.id ?: "none"}",
            factory =
                ViewModelFactory {
                    ChatViewModel(
                        backend = selectedRuntime,
                        continuityStore = continuityStore,
                        eventFlow = app.activityRepository.events.forRuntime(chatRuntimeId),
                        shouldAutoAccept = { app.preferences.state.value.autoAcceptPermissions },
                        pendingPermissions = { id -> app.activityRepository.state.value.permissionsFor(chatRuntimeId, id) },
                        effortStore = effortStore,
                        onPermissionResolved = app.activityRepository::resolvePermission,
                        onQuestionResolved = app.notifications::cancelQuestion,
                        onSessionCreated = app.catalogRepository::refreshSessionsOnly,
                        // Only Claude Code carries a system prompt, so the chat view model holds
                        // the choice and hands it here rather than reaching for that agent itself.
                        onApplySystemPrompt = { sessionId, presetId ->
                            app.claudeCodeController.selectSystemPrompt(presetId, sessionId)
                        },
                        onCodexFastModeChanged = app.preferences::setCodexFastMode,
                        initialCodexFastMode = app.settings.codexFastMode,
                        initialSendBehavior = preferences.sendBehavior,
                        compactionPolicy = app.preferences::compactionPolicy,
                        // Read live: a history load can finish before the runtime's catalogue has
                        // settled, and null then means "cannot confirm ownership, leave it alone".
                        // Keep in step with di/ViewModelModule.kt.
                        runtimeCatalogue = {
                            runtimeModelCatalogue(
                                catalog = app.catalogRepository.state.value,
                                selectedRuntimeId = app.runtimeRegistry.selected.value?.id,
                                preferences = app.preferences.state.value,
                            )?.let { catalogue ->
                                catalogue.copy(
                                    providers = settingsViewModel.chatProviders(catalogue.runtimeId, catalogue.providers),
                                    disconnectedProviderIds = settingsViewModel.disconnectedProviderIds(catalogue.runtimeId),
                                )
                            }
                        },
                        // A chat opened while its run is still in flight must look running, or the
                        // next send is treated as idle and interrupts (kills) that run.
                        isSessionRunning = { id -> id in app.activityRepository.state.value.activeSessionIds },
                        sessionRetry = app.activityRepository.retryOf,
                        onSessionAborted = { sessionId ->
                            app.activityRepository.markSessionAborted(sessionId)
                            // Stopping the run answers the "this run has gone quiet" notice.
                            app.notifications.cancelStalled(sessionId)
                        },
                        onRunStateChanged = { sessionId, running ->
                            if (running) {
                                // A new turn makes the answer still being read out of date.
                                app.answerReader.stop()
                                app.activityRepository.markSessionRunning(sessionId, chatRuntimeId)
                            } else {
                                // A chat the user is not currently looking at stays unread; the one
                                // on screen has just been read by definition.
                                app.activityRepository.markSessionFinished(
                                    sessionId = sessionId,
                                    unread = visibleChatSessionId.value != sessionId,
                                )
                            }
                        },
                        onTurnAnswered = { _, answer -> app.answerReader.read(answer) },
                        onTurnProgress = { _, text -> app.answerReader.readProgress(text) },
                        wantsTurnProgress = app.answerReader::wantsProgress,
                        onTurnFailed = { _, error -> app.answerReader.read(context.getString(R.string.voice_turn_failed, error)) },
                        draftRepo = DraftRepository(context.applicationContext),
                        monitorConnectionQuality = true,
                        resolvedPermissionFlow = app.activityRepository.resolvedPermissions,
                        pullRequestStatuses = app.pullRequestStatusRepository,
                        monitorStalls = true,
                        // Every activity event updates this state, so only real transitions of the
                        // stream's own health are forwarded.
                        streamErrorFlow =
                            app.activityRepository.state
                                .map { it.streamError }
                                .distinctUntilChanged(),
                        // Parks the connection probe and stall watchdog while the app is
                        // backgrounded - neither loop's result is visible to anyone until it is
                        // foreground again.
                        awaitForeground = { app.appForeground.foreground.first { visible -> visible } },
                        // Kept in step with di/ViewModelModule.kt.
                        publishFloatingTodoOverlay = true,
                        onFloatingTodoSnapshot = app.floatingTodoOverlay::publish,
                        onFloatingTodoClear = app.floatingTodoOverlay::clear,
                        floatingTodoOverlayEnabledFlow =
                            app.preferences.state.map { it.floatingTodoOverlayEnabled }.distinctUntilChanged(),
                        floatingTodoDismissals = app.floatingTodoOverlay.dismissals,
                        isMeteredNetwork = { com.yugahashimoto.andcode.core.util.isActiveNetworkMetered(app) },
                        videoNotSupportedMessage = context.getString(R.string.error_video_not_supported),
                        historyLoadTimeoutMessage = context.getString(R.string.chat_history_load_timeout),
                        subagentDefaultTitle = context.getString(R.string.subagent_default_type),
                        workspaceAttachmentNoteTemplate = context.getString(R.string.chat_workspace_attachment_note),
                    )
                },
        )
    val chatState by chatViewModel.uiState.collectAsState()
    // The target runtime already owns its chat view model (or just created a blank one). Hand the
    // carried conversation to it in place, then clear the seed so later selections do not replay it.
    LaunchedEffect(selectedRuntime?.id, pendingContinuation) {
        val pending = pendingContinuation ?: return@LaunchedEffect
        if (pending.targetRuntimeId != selectedRuntime?.id) return@LaunchedEffect
        chatViewModel.continueFrom(pending.continuation)
        pendingContinuation = null
    }

    // Not keyed on the runtime: actions exist only for the local one, and a run in progress must not
    // lose its output sheet because the user glanced at another runtime.
    val projectActionsViewModel: ProjectActionsViewModel =
        viewModel(
            key = "project-actions",
            factory =
                ViewModelFactory {
                    ProjectActionsViewModel(
                        readProjectFile = app.projectActionsFiles::read,
                        globalActionsJson = { app.preferences.state.value.globalProjectActions },
                        trustStore = app.settings,
                        executor = { command, directory, onOutput -> app.projectActionRunner.run(command, directory, onOutput) },
                        runtimeWork = app.runtimeWork,
                    )
                },
        )
    val projectActionsState by projectActionsViewModel.state.collectAsState()
    val runtimeCatalogState by app.catalogRepository.state.collectAsState()
    // The setting is read once as the ViewModel starts, so a change made in Settings while the chat
    // is alive has to be pushed in rather than waiting for the ViewModel to be recreated.
    LaunchedEffect(chatViewModel, preferences.sendBehavior) {
        chatViewModel.setSendBehavior(preferences.sendBehavior)
    }
    LaunchedEffect(chatViewModel, preferences.backupModelKeys) {
        chatViewModel.setBackupModels(preferences.backupModelKeys)
    }
    val appForeground by app.appForeground.foreground.collectAsState()

    // Where the live-reload watcher and the static preview read files from. Null on remote runtimes,
    // which have no host-side files on this phone.
    val previewWorkspaceDir =
        remember(chatState.sessionDirectory, chatState.selectedWorkspacePath, selectedRuntime?.id) {
            activeWorkspaceHostDirectory(
                workspacePath = chatState.sessionDirectory ?: chatState.selectedWorkspacePath,
                agent = selectedRuntime?.agent,
                runtimeDirectory = java.io.File(context.filesDir, "runtime"),
                deviceStorage = DeviceStorage.mounts(),
            )
        }
    val sessionPreviewTargets =
        remember(chatState.sessionId, chatState.messages, lastPreviewTarget) {
            buildList {
                lastPreviewTarget?.let(::add)
                addAll(loopbackPreviewTargets(chatState.messages))
            }.distinctBy { target -> target.key }
        }
    val devServerProbe = remember { LoopbackDevServerProbe() }
    var runningPreviewTargets by remember { mutableStateOf<List<PreviewTarget.Url>>(emptyList()) }
    var previewProbeNonce by remember { mutableIntStateOf(0) }
    LaunchedEffect(sessionPreviewTargets, selectedRuntime?.kind, appForeground, previewProbeNonce) {
        if (selectedRuntime?.kind != BackendKind.LOCAL || sessionPreviewTargets.isEmpty()) {
            runningPreviewTargets = emptyList()
            return@LaunchedEffect
        }
        if (!appForeground) return@LaunchedEffect
        runningPreviewTargets =
            runningSessionPreviewTargets(sessionPreviewTargets, devServerProbe::isListening)
    }
    LaunchedEffect(previewWorkspaceDir) {
        val statusFile = previewWorkspaceDir?.let(::browserStatusFile)
        BrowserHandoff.bindWorkspaceStatusFile(statusFile)
        if (statusFile != null) {
            withContext(Dispatchers.IO) {
                BrowserHandoff.clearStaleUserTakeover(statusFile)
            }
        }
    }
    LaunchedEffect(chatState.isRunning) {
        BrowserHandoff.updateAgentWorking(chatState.isRunning)
    }
    var previewSessionInitialized by remember { mutableStateOf(false) }
    LaunchedEffect(chatState.sessionId) {
        // Switching chats closes the old chat's preview, but the first composition must not clear a
        // preview the agent may have just requested before the session id settled.
        if (previewSessionInitialized) {
            BrowserHandoff.dismiss()
            restoreAgentPreviewOnBrowserBack = false
            previewState = PreviewUiState.None
            lastPreviewTarget = null
            runningPreviewTargets = emptyList()
        }
        previewSessionInitialized = true
    }

    fun showPreview(target: PreviewTarget) {
        lastPreviewTarget = target
        previewState = PreviewUiState.Active(target)
    }

    fun collapseActivePreview(targetOverride: PreviewTarget? = null) {
        (previewState as? PreviewUiState.Active)?.let {
            previewState = PreviewUiState.Collapsed(targetOverride ?: it.target)
        }
    }

    val speechManager = remember { SpeechRecognizerManager(context.applicationContext) }
    val voiceScope = rememberCoroutineScope()
    settingsViewModel.onProviderAuthCompleted = {
        navController.navigate(ROUTE_SETTINGS_PROVIDERS) {
            launchSingleTop = true
        }
    }
    settingsViewModel.onLocalRuntimeRestartNeeded = {
        workspaceViewModel.restartLocalRuntime()
    }
    var voiceJob by remember { mutableStateOf<Job?>(null) }
    var startVoiceAfterPermission by remember { mutableStateOf(false) }
    var startWakeWordAfterPermission by remember { mutableStateOf(false) }
    // Assigned after microphonePermissionLauncher exists below; startOrStopVoiceInput is declared
    // above it and reaches the handler through this holder instead of the launcher directly.
    var speechPermissionErrorHandler: (() -> Unit)? = null

    fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun stopVoiceInput() {
        voiceJob?.cancel()
        voiceJob = null
        chatViewModel.stopListening()
    }

    fun startOrStopVoiceInput() {
        if (voiceJob?.isActive == true) {
            stopVoiceInput()
            return
        }
        // An answer read out through the speaker would be heard by the microphone as dictation.
        app.answerReader.stop()
        chatViewModel.startListening()
        voiceJob =
            voiceScope.launch {
                val transcript = SpeechTranscriptAccumulator()
                val silence = VoiceDictationSilenceTracker()
                // Wake-word detection records straight from the microphone, while this dictation
                // records through SpeechRecognizer in another process. Left running, detection wins
                // the platform's arbitration and the recogniser is handed silence.
                val micToken = UUID.randomUUID().toString()
                WakeWordService.holdMicrophone(micToken)
                try {
                    while (true) {
                        silence.startSegment()
                        var outcome = VoiceDictationOutcome.RESTART
                        speechManager.startListening(speechLocaleTag(context)).collect { result ->
                            when (result) {
                                SpeechResult.Ready,
                                SpeechResult.Listening,
                                -> Unit
                                SpeechResult.Processing -> chatViewModel.showSpeechProcessing()
                                is SpeechResult.PartialResult -> {
                                    silence.onPartial(result.text)
                                    chatViewModel.updateSpeechPartial(transcript.preview(result.text))
                                }
                                is SpeechResult.Result -> {
                                    silence.onResult(result.text)
                                    transcript.append(result.text)
                                    chatViewModel.updateSpeechPartial(transcript.text)
                                }
                                is SpeechResult.Error -> {
                                    transcript.endSegment()
                                    outcome =
                                        VoiceDictationPolicy.outcomeFor(
                                            code = result.code,
                                            hasTranscript = transcript.text.isNotBlank(),
                                            consecutiveFailures = silence.endSegment(),
                                            keepListeningThroughPauses = true,
                                        )
                                    if (outcome == VoiceDictationOutcome.REPORT) {
                                        SpeechPermissions.reportDictationError(
                                            context = context,
                                            code = result.code,
                                            fallbackMessage = result.message,
                                            boundRecognitionPackage = speechManager.boundRecognitionPackage,
                                            onReportError = chatViewModel::reportSpeechError,
                                            permissionErrorHandler = speechPermissionErrorHandler,
                                        )
                                    }
                                }
                            }
                        }
                        transcript.endSegment()
                        silence.endSegment()
                        if (outcome != VoiceDictationOutcome.RESTART) break
                        delay(VOICE_RESTART_DELAY_MS)
                        chatViewModel.startListening()
                        if (transcript.text.isNotBlank()) {
                            chatViewModel.updateSpeechPartial(transcript.text)
                        }
                    }
                } finally {
                    WakeWordService.releaseMicrophone(micToken)
                    chatViewModel.stopListening()
                }
            }
    }

    // Showing another chat replaces the composer's transcript, so a dictation captured for the
    // previous chat must not keep writing into it. A send does not change the generation, and
    // merely navigating away from the screen and back does not either. Each runtime has its own
    // view model counting generations from zero, so switching runtime is keyed on the model too.
    LaunchedEffect(chatViewModel, chatState.chatGeneration) {
        if (voiceJob?.isActive == true) stopVoiceInput()
    }

    val microphonePermissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (granted && startVoiceAfterPermission) {
                startVoiceAfterPermission = false
                startOrStopVoiceInput()
            } else if (granted && startWakeWordAfterPermission) {
                startWakeWordAfterPermission = false
                if (WakeWordSettingsPolicy.canEnable(microphonePermission = true, assistantActive = assistantActive)) {
                    settingsViewModel.setWakeWordEnabled(true)
                    val started =
                        WakeWordService.start(
                            context,
                            settingsState.wakeWordModelLanguage,
                        )
                    if (!started) {
                        settingsViewModel.setWakeWordEnabled(false)
                        android.widget.Toast.makeText(
                            context,
                            R.string.wake_word_start_failed,
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                } else {
                    android.widget.Toast.makeText(
                        context,
                        R.string.wake_word_requires_assistant,
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                    onOpenAssistantSettings()
                }
            } else if (!granted) {
                startVoiceAfterPermission = false
                startWakeWordAfterPermission = false
                SpeechPermissions.reportDeniedPermission(context, chatViewModel::reportSpeechError)
            }
        }

    speechPermissionErrorHandler = {
        SpeechPermissions.reportPermissionError(
            context = context,
            boundRecognitionPackage = speechManager.boundRecognitionPackage,
            onReportError = chatViewModel::reportSpeechError,
            onRequestPermission = {
                startVoiceAfterPermission = true
                microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            },
        )
    }

    val notificationPermissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { /* optional */ }

    val workspaceImportLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocumentTree(),
        ) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            voiceScope.launch {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                    val imported =
                        withContext(Dispatchers.IO) {
                            com.yugahashimoto.andcode.runtime.local.SafWorkspaceImporter(context).importTree(uri)
                        }
                    val existing = app.settings.safWorkspaceUris.toMutableList()
                    if (uri.toString() !in existing) {
                        existing += uri.toString()
                        app.settings.safWorkspaceUris = existing
                    }
                    settingsViewModel.setAssistantWorkspacePath(imported.absolutePath)
                    workspaceViewModel.addProject("/workspace/${imported.name}")
                    workspaceViewModel.refresh()
                    chatViewModel.selectWorkspace("/workspace/${imported.name}")
                }
            }
        }

    val attachmentLauncher =
        rememberLauncherForActivityResult(
            // Several documents can be picked at once and each becomes its own attachment (#660).
            ActivityResultContracts.GetMultipleContents(),
        ) { uris ->
            if (uris.isEmpty()) return@rememberLauncherForActivityResult
            voiceScope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        val importer = AttachmentImporter(context)
                        val runtimeWorkspaceRoot = java.io.File(context.filesDir, "runtime/workspace")
                        val isLocalRuntime = selectedRuntime?.kind == BackendKind.LOCAL
                        // Only the on-device runtime mounts /workspace onto a local directory. A
                        // remote runtime may also spell its workspace /workspace, but there is no
                        // local mount to copy into, so its attachments are sent inline or dropped.
                        // A local runtime with no usable session directory still has /workspace:
                        // copy there instead of sending an unsupported file part.
                        val localWorkspaceDir =
                            if (isLocalRuntime) {
                                AttachmentSupport.localAttachmentDirectory(
                                    chatState.sessionDirectory ?: chatState.selectedWorkspacePath,
                                    runtimeWorkspaceRoot,
                                )
                            } else {
                                null
                            }

                        fun previewFor(attachment: PromptAttachment): android.graphics.Bitmap? =
                            if (com.yugahashimoto.andcode.runtime.local.VideoAttachmentHelper.isImageMime(
                                    attachment.mime,
                                )
                            ) {
                                runCatching {
                                    val base64 =
                                        attachment.url.substringAfter("base64,", missingDelimiterValue = "")
                                    if (base64.isEmpty()) return@runCatching null
                                    val bytes =
                                        android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
                                    com.yugahashimoto.andcode.feature.chat.decodeSampledBitmap(
                                        bytes,
                                        com.yugahashimoto.andcode.feature.chat.COMPOSER_PREVIEW_MAX_DIMENSION,
                                    )
                                }.getOrNull()
                            } else {
                                null
                            }

                        val ready = mutableListOf<PreparedAttachment>()
                        val dropped = mutableListOf<String>()
                        var failed = 0
                        // One unreadable document must not lose the others picked with it.
                        val imported =
                            uris.flatMap { uri ->
                                runCatching { importer.importAll(uri) }
                                    .onFailure { error ->
                                        failed++
                                        android.util.Log.w("AndCodeApp", "Failed to attach file", error)
                                    }.getOrDefault(emptyList())
                            }
                        imported.forEach { attachment ->
                            if (isLocalRuntime) {
                                // Every attachment also lands in the workspace so the agent can
                                // open it with its own tools: an image it is asked to edit (issue
                                // #642), or a PDF the model cannot read inline (issue #644). A MIME
                                // the provider rejects as a file part (zip, binaries, ...) is sent
                                // only by path; images and PDFs still go inline as well. If the copy
                                // fails, fall back to sending it as before.
                                val sendInline = AttachmentSupport.isModelSendable(attachment.mime, selectedRuntime?.agent)
                                val workspacePath = importer.guestCopy(attachment, localWorkspaceDir, runtimeWorkspaceRoot)
                                when {
                                    workspacePath == null ->
                                        ready += PreparedAttachment(attachment, previewFor(attachment))
                                    sendInline ->
                                        ready +=
                                            PreparedAttachment(
                                                attachment.copy(workspacePath = workspacePath),
                                                previewFor(attachment),
                                            )
                                    else ->
                                        ready +=
                                            PreparedAttachment(
                                                attachment.copy(url = "", workspacePath = workspacePath),
                                                preview = null,
                                            )
                                }
                            } else {
                                // A remote runtime has no local workspace, so rewrite what a model
                                // can read as text and drop binary types it cannot (rather than
                                // failing the whole prompt with "media type ... not supported").
                                when (val decision = AttachmentSupport.remoteAttachment(attachment)) {
                                    is RemoteAttachmentDecision.SendAsIs ->
                                        ready += PreparedAttachment(decision.attachment, previewFor(decision.attachment))
                                    is RemoteAttachmentDecision.SendAsText ->
                                        ready += PreparedAttachment(decision.attachment, preview = null)
                                    is RemoteAttachmentDecision.Drop -> dropped += decision.filename
                                }
                            }
                        }
                        AttachmentImportOutcome(ready, dropped, failed)
                    }
                }.onSuccess { outcome ->
                    outcome.ready.forEach { prepared ->
                        if (prepared.preview != null) {
                            chatViewModel.addImageAttachment(prepared.attachment, prepared.preview)
                        } else {
                            chatViewModel.addAttachment(prepared.attachment)
                        }
                    }
                    if (outcome.failedCount > 0) {
                        android.widget.Toast.makeText(
                            context,
                            context.getString(R.string.attachment_load_failed),
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                    if (outcome.droppedFilenames.isNotEmpty()) {
                        android.widget.Toast.makeText(
                            context,
                            context.getString(
                                R.string.attachment_binary_not_readable,
                                outcome.droppedFilenames.joinToString(", "),
                            ),
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                }.onFailure { error ->
                    android.util.Log.w("AndCodeApp", "Failed to attach file", error)
                    android.widget.Toast.makeText(
                        context,
                        context.getString(R.string.attachment_load_failed),
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }

    LaunchedEffect(Unit) {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            val granted =
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    LaunchedEffect(preferences.wakeWordEnabled, settingsState.wakeWordModelLanguage, assistantActive) {
        if (preferences.wakeWordEnabled && hasMicrophonePermission() && assistantActive) {
            val started =
                WakeWordService.start(
                    context,
                    language = settingsState.wakeWordModelLanguage,
                )
            if (!started) settingsViewModel.setWakeWordEnabled(false)
        } else {
            WakeWordService.stop(context)
            if (preferences.wakeWordEnabled) settingsViewModel.setWakeWordEnabled(false)
        }
    }

    DisposableEffect(speechManager) {
        onDispose {
            voiceJob?.cancel()
            speechManager.destroy()
        }
    }

    val requestVoiceInput: () -> Unit = {
        if (hasMicrophonePermission()) {
            startOrStopVoiceInput()
        } else {
            startVoiceAfterPermission = true
            microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun configureChatModel(
        providerId: String?,
        modelId: String?,
        fromPreferences: Boolean,
    ) {
        // Provider, model and agent are all remembered globally, so a selection made against one
        // runtime survives a switch to another that has never heard of it. Forwarding one is not a
        // cosmetic problem: the runtime rejects the prompt and no message is created at all. Each is
        // only passed on once the active runtime's catalogue confirms it, and dropping it lets the
        // runtime fall back to its own default.
        val model =
            settingsState.providers
                .firstOrNull { it.id == providerId }
                ?.models?.get(modelId)
        chatViewModel.selectConfiguration(
            providerId?.takeIf { model != null },
            modelId?.takeIf { model != null },
            preferences.agentId?.takeIf { id -> settingsState.agents.any { it.name == id } },
            model?.limit?.context ?: 0L,
            fastServiceTier = model?.codexFastServiceTier,
            fastByDefault = model?.codexFastByDefault == true,
            fastDescription = model?.codexFastDescription,
            fromPreferences = fromPreferences,
        )
    }

    LaunchedEffect(
        chatViewModel,
        runtimeCatalogState.runtime?.id,
        preferences.providerId,
        preferences.modelId,
        preferences.agentId,
        settingsState.providers,
        settingsState.agents,
    ) {
        if (runtimeCatalogState.runtime?.id != chatRuntimeId) return@LaunchedEffect
        configureChatModel(preferences.providerId, preferences.modelId, fromPreferences = true)
    }

    // The transcript's model can be older than the runtime's catalogue (the provider removed it).
    // Re-check whenever either side changes: a history load may finish before the catalogue does,
    // and the chat then needs the same fallback the saved-preference effect above uses.
    LaunchedEffect(
        runtimeCatalogState.runtime?.id,
        runtimeCatalogState.isRefreshing,
        runtimeCatalogState.providers,
        settingsState.providers,
        chatState.selectedProviderId,
        chatState.selectedModelId,
    ) {
        chatViewModel.revalidateModelSelection()
    }

    // What the composer falls back to before the chat has a selection of its own.
    //
    // The global preference is not usable as-is: it belongs to whichever runtime the user last
    // picked a model on, so after switching agent it names a model this runtime has never heard of.
    // selectConfiguration above already drops such a value from the chat state - and the composer
    // then fell straight back to the same stale preference, which is why the chip still read
    // Claude's "sonnet" under OpenCode. Validated against the active runtime's own catalogue, with
    // its default as the last resort.
    val activeProvider = settingsState.providers.firstOrNull { it.id == preferences.providerId }
    val fallbackProviderId =
        preferences.providerId?.takeIf { activeProvider != null }
            ?: settingsState.providers.firstOrNull()?.id
    val fallbackModelId =
        preferences.modelId?.takeIf { activeProvider?.models?.containsKey(it) == true }
            ?: settingsState.providers.firstOrNull { it.id == fallbackProviderId }?.models?.keys?.firstOrNull()

    LaunchedEffect(
        selectedRuntime?.id,
        workspaceState.workspaces,
        chatState.sessionId,
        chatState.selectedWorkspacePath,
    ) {
        if (chatState.sessionId != null) return@LaunchedEffect
        val currentPath = chatState.selectedWorkspacePath
        val available = workspaceState.workspaces
        if (currentPath == null && available.isNotEmpty()) {
            chatViewModel.selectWorkspace(available.first().path)
        }
    }

    // A notification tap. The chat may belong to another agent than the selected one, so move to
    // its runtime first — opening it against the wrong backend only loads an error. The effect is
    // keyed on the whole link (token included), so tapping twice for the same session still works,
    // and consuming resets the state so a stale link never navigates again.
    LaunchedEffect(chatDeepLink) {
        val link = chatDeepLink ?: return@LaunchedEffect
        onChatDeepLinkConsumed()
        val knownSession = app.catalogRepository.allSessions.value.firstOrNull { it.session.id == link.sessionId }
        val runtimeId = link.runtimeId ?: knownSession?.runtimeId
        if (runtimeId != null && (runtimeId != selectedRuntime?.id || runtimeId == LOCAL_RUNTIME_ID)) {
            app.selectRuntime(runtimeId)
        }
        app.activityRepository.markSessionRead(link.sessionId)
        val title = knownSession?.session?.title?.takeIf(String::isNotBlank) ?: link.sessionId
        pendingSession = link.sessionId to title
        navController.navigate(ROUTE_CHAT) { launchSingleTop = true }
    }

    // Lets the in-guest agent open or preview the browser for the user, or hand it over and wait,
    // by dropping a command file into the active workspace (see GuestBrowserCommandWatcher).
    GuestBrowserCommandWatcher(
        workspacePath = chatState.sessionDirectory ?: chatState.selectedWorkspacePath,
        agent = selectedRuntime?.agent,
        runtimeDirectory = java.io.File(context.filesDir, "runtime"),
        foreground = app.appForeground.foreground,
        allowRemotePreview = { preferences.guestBrowserAgentControlEnabled },
        onCommand = { command ->
            when (command) {
                is BrowserCommand.Open -> {
                    // Tear down any inline preview WebView before opening the full-screen browser
                    // so only one WebView target is alive for CDP at a time.
                    restoreAgentPreviewOnBrowserBack = false
                    collapseActivePreview()
                    navController.navigate(guestBrowserRoute(command.url)) { launchSingleTop = true }
                }
                is BrowserCommand.Preview -> {
                    restoreAgentPreviewOnBrowserBack = false
                    showPreview(
                        agentBrowserPreviewTarget(
                            url = command.url,
                            agentControlEnabled = preferences.guestBrowserAgentControlEnabled,
                        ),
                    )
                }
                is BrowserCommand.Handoff -> {
                    // The watcher has already recorded `awaiting_user`. A handoff never navigates:
                    // `launchSingleTop` would reuse the same entry and the WebView only loads its
                    // first URL, so a "navigate" here would be a no-op at best and a reload of the
                    // sign-in the user just completed at worst.
                    BrowserHandoff.begin(command.statusFile)
                }
            }
        },
    )

    val startDestination = remember { if (app.settings.onboardingCompleted) ROUTE_CHAT else ROUTE_ONBOARDING }
    // A setup guide the app was killed in reopens where it was left (#957), once per launch: leaving
    // the guide clears its progress, so returning to the screen it was opened from stays there.
    var setupResumeChecked by rememberSaveable { mutableStateOf(false) }
    val resumeSetupGuideOnce: () -> Unit = {
        if (!setupResumeChecked) {
            setupResumeChecked = true
            if (app.settings.setupGuideProgress != null) navController.navigate(ROUTE_ANDROID_SETUP) { launchSingleTop = true }
        }
    }
    val completeOnboardingAndGoToChat: () -> Unit = {
        app.settings.onboardingCompleted = true
        app.settings.setupGuideProgress = null
        navController.navigate(ROUTE_CHAT) {
            popUpTo(navController.graph.findStartDestination().id) { inclusive = true }
            launchSingleTop = true
        }
    }

    val appVersion =
        remember {
            runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            }.getOrNull().orEmpty()
        }

    val snackbarHostState = remember { SnackbarHostState() }
    val removals =
        remember(snackbarHostState) {
            DrawerRemovals(
                scope = voiceScope,
                offerUndo = { kind ->
                    // Ending an older offer first makes it commit immediately; offers never overlap.
                    snackbarHostState.currentSnackbarData?.dismiss()
                    val message =
                        context.getString(
                            if (kind == RemovalKind.DELETE) R.string.drawer_chat_deleted else R.string.drawer_chat_archived,
                        )
                    val result =
                        snackbarHostState.showSnackbar(
                            message = message,
                            actionLabel = context.getString(R.string.drawer_undo),
                            duration = SnackbarDuration.Short,
                        )
                    result == SnackbarResult.ActionPerformed
                },
                commit = { id, kind ->
                    val allTargets = app.runtimeRegistry.targets.value
                    // Route deletes and archives to the chat's owner when known; see deletionTargets (#811).
                    val owners = app.catalogRepository.allSessions.value.associate { it.session.id to it.runtimeId }
                    val targets = deletionTargets(id, owners, allTargets) { it.id }
                    val results =
                        coroutineScope {
                            targets.map { target ->
                                async {
                                    runCatching {
                                        when (kind) {
                                            RemovalKind.DELETE ->
                                                target.deleteSession(id).also { deleted ->
                                                    if (deleted) effortStore.clear(target.id, id)
                                                }
                                            RemovalKind.ARCHIVE -> {
                                                target.archiveSession(id)
                                                true
                                            }
                                        }
                                    }
                                }
                            }.awaitAll()
                        }
                    removalFailure(kind, results)?.let { throw it }
                    if (kind == RemovalKind.DELETE) {
                        allTargets.forEach { target -> continuityStore.clear(target.id, id) }
                    }
                    app.messageSearch.forget(id)
                    app.catalogRepository.refreshSessionsOnly()
                    // refreshSessionsOnly() only launches the refresh, so keep the row hidden
                    // until the catalog really drops it (or the wait times out).
                    if (awaitSessionGone(app.catalogRepository.allSessions, id)) {
                        app.preferences.setSessionsPinned(setOf(id), false)
                        app.preferences.forgetRestoredSessions(setOf(id))
                    }
                },
                onCommitFailed = { _, _, _ ->
                    app.catalogRepository.refreshSessionsOnly()
                    voiceScope.launch {
                        snackbarHostState.showSnackbar(context.getString(R.string.error_opencode_operation))
                    }
                },
            )
        }
    val pendingRemovals by removals.pending.collectAsState()

    // App-wide rather than per screen: the drawer shows its counts on every route.
    val inboxViewModel: InboxViewModel =
        viewModel(
            key = "inbox",
            factory =
                ViewModelFactory {
                    InboxViewModel(
                        catalog = app.catalogRepository,
                        activity = app.activityRepository,
                        registry = app.runtimeRegistry,
                        onStopped = app.notifications::cancelStalled,
                    )
                },
        )
    LaunchedEffect(pendingRemovals) { inboxViewModel.setHidden(pendingRemovals) }
    val inboxState by inboxViewModel.state.collectAsState()

    // Every runtime's chats, not just the selected one's: switching agent used to look like the
    // history had been wiped. Each row carries the runtime that owns it so opening one can switch.
    val allSessions by app.catalogRepository.allSessions.collectAsState()
    // Each chat's pull request state, keyed by session id, so drawer rows can badge the chats that
    // opened one without the user having to open them.
    val sessionPullRequests by app.pullRequestStatusRepository.sessionStatuses.collectAsState()
    var drawerClockMillis by remember { mutableStateOf(System.currentTimeMillis()) }
    val recentSessions =
        remember(
            allSessions,
            activityState.activeSessionIds,
            activityState.completedSessionIds,
            preferences.pinnedSessionIds,
            pendingRemovals,
            sessionPullRequests,
            workspaceState.workspaces,
            drawerClockMillis,
        ) {
            drawerRecentSessions(
                allSessions = allSessions,
                activeSessionIds = activityState.activeSessionIds,
                completedSessionIds = activityState.completedSessionIds,
                pinnedSessionIds = preferences.pinnedSessionIds,
                pendingRemoval = pendingRemovals,
                maxUnpinned = Int.MAX_VALUE,
                pullRequestStatuses = sessionPullRequests,
                projectWorkspaces = workspaceState.workspaces,
                timeLabel = { relativeTimeLabel(context, it, nowMillis = drawerClockMillis) },
            )
        }

    // The chats the drawer is about to show. Their transcripts are scanned so a badge does not
    // depend on the chat having been opened at least once. Keyed by identity and revision rather
    // than by the list itself: a badge arriving rebuilds the list but must not restart the scan.
    val discoverySessions =
        remember(allSessions, recentSessions) {
            val visibleIds = browsableSessions(recentSessions).mapTo(HashSet()) { it.id }
            allSessions.filter { it.session.id in visibleIds }
        }
    val discoveryKey =
        remember(discoverySessions) {
            discoverySessions.map { ref ->
                "${ref.runtimeId}:${ref.session.id}:${ref.session.time.updated ?: ref.session.time.created}"
            }
        }

    // Local agents that are actually provisioned. A target reports Unavailable while its agent is
    // missing, which is exactly the case the switcher must not offer.
    //
    // Observed, not read once: a local agent's target connects asynchronously after launch (Codex
    // checks its binary in the background), and reading `state.value` here left the drawer on the
    // state it had at first composition - an installed Codex stayed hidden until something else
    // happened to recompose it.
    val targetStates by
        remember(runtimeTargets) {
            combine(runtimeTargets.map { target -> target.state.map { state -> target.id to state } }) { pairs -> pairs.toMap() }
        }.collectAsState(initial = emptyMap())
    val drawerAgents =
        runtimeTargets.mapNotNull { target ->
            val agent = target.agent ?: return@mapNotNull null
            val state = targetStates[target.id] ?: target.state.value
            DrawerAgent(target.id, agent).takeIf { state !is RuntimeState.Unavailable }
        }

    val drawerState = rememberDrawerState(DrawerValue.Closed)
    LaunchedEffect(drawerState.isOpen) {
        if (!drawerState.isOpen) return@LaunchedEffect
        while (true) {
            drawerClockMillis = System.currentTimeMillis()
            kotlinx.coroutines.delay(60_000L)
        }
    }
    // Building the closed drawer delays the first frame of the app, so it waits until the chat has been
    // on screen for a moment, or until the drawer starts to move.
    var buildDrawer by remember { mutableStateOf(drawerState.isOpen) }
    LaunchedEffect(Unit) {
        withFrameNanos {}
        val closedAt = drawerState.currentOffset
        withTimeoutOrNull(DRAWER_BUILD_DELAY_MS) { snapshotFlow { drawerState.currentOffset }.first { it != closedAt } }
        buildDrawer = true
    }
    val drawerScope = rememberCoroutineScope()
    val currentRoute = backStackEntry?.destination?.route
    // The chat on screen, or null on any other screen; the drawer tints this row.
    val currentChatSessionId = chatState.sessionId?.takeIf { currentRoute == ROUTE_CHAT }
    var previousRoute by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(currentRoute) {
        val leftGuestBrowser = previousRoute?.startsWith(ROUTE_GUEST_BROWSER) == true
        previousRoute = currentRoute
        if (leftGuestBrowser && currentRoute == ROUTE_CHAT && restoreAgentPreviewOnBrowserBack) {
            restoreAgentPreviewOnBrowserBack = false
            val collapsed = (previewState as? PreviewUiState.Collapsed)?.target as? PreviewTarget.Url
            if (collapsed != null) {
                val resumedUrl = GuestBrowserLastUrl.create(context).load()
                showPreview(collapsed.copy(url = resumedUrl ?: collapsed.url))
            }
        }
    }

    LaunchedEffect(currentChatSessionId) {
        visibleChatSessionId.value = currentChatSessionId
    }

    // Only a chat actually on screen while the app is in front counts as being seen; a run
    // finishing behind a backgrounded app still belongs in the inbox.
    LaunchedEffect(currentChatSessionId, appForeground) {
        inboxViewModel.setVisibleSession(currentChatSessionId.takeIf { appForeground })
    }

    // Opening a chat and watching it finish counts as reading it.
    LaunchedEffect(currentRoute, chatState.sessionId, chatState.isRunning) {
        val sessionId = chatState.sessionId
        if (currentRoute == ROUTE_CHAT && sessionId != null && !chatState.isRunning) {
            app.activityRepository.markSessionRead(sessionId)
        }
    }

    val subagentInfos =
        remember(activityState.sessions, chatState.sessionId, activityState.activeSessionIds) {
            val parentId = chatState.sessionId ?: return@remember emptyList()
            activityState.sessions
                .filter { it.parentId == parentId && it.id in activityState.activeSessionIds }
                .map { session ->
                    SubagentInfo(
                        id = session.id,
                        name = session.title.ifBlank { session.slug ?: session.id.take(8) },
                        status = "running",
                        providerId = "",
                    )
                }
        }

    fun openDrawer() {
        keyboardController?.hide()
        buildDrawer = true
        drawerScope.launch { drawerState.open() }
    }

    fun closeDrawer() {
        drawerScope.launch { drawerState.close() }
    }

    /** Opens a chat for [sessionId], switching to its runtime first like the drawer does. */
    fun openSessionInChat(
        sessionId: String,
        title: String,
        runtimeId: String?,
    ) {
        // Nothing to open: a caller with no session would land the chat on a blank id.
        if (sessionId.isBlank()) return
        if (runtimeId != null && (runtimeId != selectedRuntime?.id || runtimeId == LOCAL_RUNTIME_ID)) {
            app.selectRuntime(runtimeId)
        }
        app.activityRepository.markSessionRead(sessionId)
        pendingSession = sessionId to title
        navController.navigate(ROUTE_CHAT) { launchSingleTop = true }
    }

    // The chat on screen, kept in the saved instance state: when Android ends the process while the
    // app is in the background, coming back reopens that chat instead of a blank one (#1010). A
    // launch from scratch has no saved state and starts as before.
    var openChatToRestore by rememberSaveable { mutableStateOf<List<String>?>(null) }
    val chatOnRestore = remember { openChatToRestore }
    LaunchedEffect(Unit) {
        val (runtimeId, sessionId, title) = chatOnRestore ?: return@LaunchedEffect
        // A notification tap that started the app wins: it names the chat the user asked for. A chat
        // already open means only the activity was recreated (a rotation): nothing was lost.
        val skip = pendingSession != null || chatDeepLink != null || chatState.sessionId != null
        if (skip || !app.settings.onboardingCompleted) return@LaunchedEffect
        if (runtimeId != selectedRuntime?.id || runtimeId == LOCAL_RUNTIME_ID) app.selectRuntime(runtimeId)
        // Left for the chat screen to open, without moving the user off the screen they came back to.
        pendingSession = sessionId to title
    }
    LaunchedEffect(chatState.sessionId, chatState.sessionTitle, chatState.isReadOnly, chatState.parentSession, selectedRuntime?.id) {
        val sessionId = chatState.sessionId
        val runtimeId = selectedRuntime?.id
        // Only a chat the user started themselves; a sub-chat or read-only view is not one to come back to.
        val topLevel = !chatState.isReadOnly && chatState.parentSession == null
        openChatToRestore =
            if (sessionId != null && runtimeId != null && topLevel) {
                listOf(runtimeId, sessionId, chatState.sessionTitle.ifBlank { sessionId })
            } else {
                null
            }
    }

    LaunchedEffect(drawerState.isOpen, discoveryKey, chatState.sessionId) {
        if (!drawerState.isOpen) return@LaunchedEffect
        keyboardController?.hide()
        // A pull request merged or closed elsewhere since the last look should be current when the
        // list with its badges appears.
        app.pullRequestStatusRepository.refreshTrackedSessions()
        // Chats never opened in this run have no remembered pull request yet; read their
        // transcripts so the badges do not wait for the user to visit each one.
        app.sessionPullRequestDiscovery.discover(discoverySessions, chatState.sessionId)
    }

    val drawerGesturesEnabled = currentRoute in DRAWER_ROOT_ROUTES
    var importingFromTerminal by remember { mutableStateOf(false) }

    AndCodeTheme(
        appTheme = AppTheme.fromKey(preferences.theme),
        uiFontSize = preferences.uiFontSize,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            ModalNavigationDrawer(
                drawerState = drawerState,
                gesturesEnabled = drawerGesturesEnabled,
                drawerContent = {
                    // Edge-to-edge: the window no longer shrinks for the keyboard, so the drawer pads for it
                    // itself; otherwise its search field sits behind the keyboard.
                    ModalDrawerSheet(modifier = Modifier.imePadding()) {
                        if (buildDrawer) {
                            AppDrawerContent(
                                recentSessions = recentSessions,
                                workspaces = workspaceState.workspaces,
                                selectedWorkspacePath = chatState.selectedWorkspacePath,
                                currentSessionId = currentChatSessionId,
                                onNewChat = {
                                    closeDrawer()
                                    pendingSession = null
                                    chatViewModel.newSession()
                                    chatViewModel.selectWorkspace(null)
                                    navController.navigate(ROUTE_CHAT) { launchSingleTop = true }
                                },
                                onSelectProject = { workspace ->
                                    closeDrawer()
                                    pendingSession = null
                                    chatViewModel.newSession()
                                    chatViewModel.selectWorkspace(workspace.path)
                                    navController.navigate(ROUTE_CHAT) { launchSingleTop = true }
                                },
                                agents = drawerAgents,
                                selectedRuntimeId = selectedRuntime?.id,
                                onSelectAgent = { agent ->
                                    closeDrawer()
                                    if (agent.runtimeId != selectedRuntime?.id) {
                                        app.selectRuntime(agent.runtimeId)
                                        pendingSession = null
                                    } else if (agent.runtimeId == LOCAL_RUNTIME_ID) {
                                        app.selectRuntime(agent.runtimeId)
                                    }
                                    navController.navigate(ROUTE_CHAT) { launchSingleTop = true }
                                },
                                onOpenSession = { id, title, runtimeId ->
                                    closeDrawer()
                                    // The list spans every agent, so the chat may belong to one that is not
                                    // selected; opening it has to move to its runtime first.
                                    openSessionInChat(id, title, runtimeId)
                                },
                                onNavigate = { route ->
                                    closeDrawer()
                                    navController.navigate(route) { launchSingleTop = true }
                                },
                                onDeleteSession = { sessionId -> removals.remove(sessionId, RemovalKind.DELETE) },
                                onArchiveSession = { sessionId -> removals.remove(sessionId, RemovalKind.ARCHIVE) },
                                onRenameSession = { sessionId, runtimeId, title ->
                                    voiceScope.launch {
                                        val targets = app.runtimeRegistry.targets.value
                                        val candidates =
                                            if (runtimeId == null) {
                                                targets
                                            } else {
                                                targets.filter { it.id == runtimeId }
                                            }
                                        val renamed =
                                            candidates.any { target ->
                                                try {
                                                    target.renameSession(sessionId, title)
                                                    true
                                                } catch (cancellation: CancellationException) {
                                                    throw cancellation
                                                } catch (exception: Exception) {
                                                    android.util.Log.w("AndCodeApp", "Failed to rename a chat", exception)
                                                    false
                                                }
                                            }
                                        if (renamed) {
                                            app.catalogRepository.refreshSessionsOnly()
                                        } else {
                                            snackbarHostState.showSnackbar(context.getString(R.string.drawer_rename_failed))
                                        }
                                    }
                                },
                                onBatchDelete = { sessionIds ->
                                    voiceScope.launch {
                                        val targets = app.runtimeRegistry.targets.value
                                        val owners =
                                            app.catalogRepository.allSessions.value.associate { it.session.id to it.runtimeId }
                                        // Owners only, one chat at a time per runtime (#811): a batch used to
                                        // start a fallback OpenCode server per chat at once and fail silently.
                                        val deleted =
                                            deleteOnOwners(sessionIds, owners, targets, { it.id }) { target, id ->
                                                target.deleteSession(id).also { if (it) effortStore.clear(target.id, id) }
                                            }
                                        deleted.forEach { id ->
                                            targets.forEach { target -> continuityStore.clear(target.id, id) }
                                            app.messageSearch.forget(id)
                                        }
                                        app.catalogRepository.refreshSessionsOnly()
                                        // Only chats that are really gone lose their pin and restore time.
                                        app.preferences.setSessionsPinned(deleted, false)
                                        app.preferences.forgetRestoredSessions(deleted)
                                        if (deleted.size < sessionIds.size) {
                                            snackbarHostState.showSnackbar(context.getString(R.string.drawer_delete_some_failed))
                                        }
                                    }
                                },
                                onBatchArchive = { sessionIds ->
                                    voiceScope.launch {
                                        val targets = app.runtimeRegistry.targets.value
                                        val owners =
                                            app.catalogRepository.allSessions.value.associate { it.session.id to it.runtimeId }
                                        val archived =
                                            runOnOwners(sessionIds, owners, targets, { it.id }) { target, id ->
                                                target.archiveSession(id)
                                                true
                                            }
                                        archived.forEach(app.messageSearch::forget)
                                        app.catalogRepository.refreshSessionsOnly()
                                        app.preferences.setSessionsPinned(archived, false)
                                        app.preferences.forgetRestoredSessions(archived)
                                    }
                                },
                                collapsedSections = collapsedSections,
                                onToggleSection = { section ->
                                    collapsedSections = toggledSection(collapsedSections, section)
                                },
                                onSetPinned = { ids, pin -> app.preferences.setSessionsPinned(ids, pin) },
                                onSearchMessages = { query ->
                                    closeDrawer()
                                    pendingSearchQuery = query
                                    navController.navigate(ROUTE_SEARCH) { launchSingleTop = true }
                                },
                                inboxWaiting = inboxState.content.needsYou,
                                inboxRunning = inboxState.content.running.size,
                                showImportFromTerminal = preferences.claudeImportTerminalSessionsEnabled,
                                importingFromTerminal = importingFromTerminal,
                                onImportFromTerminal = {
                                    if (!importingFromTerminal) {
                                        importingFromTerminal = true
                                        voiceScope.launch {
                                            val imported =
                                                try {
                                                    // Reading transcripts and writing the session list are disk work.
                                                    withContext(Dispatchers.IO) {
                                                        app.claudeCodeTarget.importTerminalSessions()
                                                    }.also { sessions ->
                                                        if (sessions.isNotEmpty()) {
                                                            app.catalogRepository.refreshSessionsOnly()
                                                        }
                                                    }
                                                } catch (cancellation: CancellationException) {
                                                    throw cancellation
                                                } catch (error: Exception) {
                                                    // A transcript folder the scan can't read must not take the app down.
                                                    Log.w("AndCodeApp", "Importing terminal sessions failed", error)
                                                    snackbarHostState.showSnackbar(
                                                        context.getString(
                                                            R.string.operation_failed_generic,
                                                            context.getString(R.string.drawer_import_from_terminal),
                                                        ),
                                                    )
                                                    emptyList()
                                                } finally {
                                                    importingFromTerminal = false
                                                }
                                            if (imported.isNotEmpty()) {
                                                val projectCounts = summarizeImportedProjects(imported)
                                                val breakdown =
                                                    projectCounts.joinToString(", ") { entry ->
                                                        context.getString(
                                                            R.string.drawer_import_terminal_sessions_project_count,
                                                            entry.count,
                                                            entry.displayName,
                                                        )
                                                    }
                                                val message =
                                                    context.resources.getQuantityString(
                                                        R.plurals.drawer_imported_terminal_sessions,
                                                        imported.size,
                                                        imported.size,
                                                        breakdown,
                                                    )
                                                val activeDir = chatState.sessionDirectory ?: chatState.selectedWorkspacePath
                                                val switchTargetDir = singleOtherImportedProject(projectCounts, activeDir)
                                                val result =
                                                    snackbarHostState.showSnackbar(
                                                        message = message,
                                                        actionLabel =
                                                            switchTargetDir?.let {
                                                                context.getString(R.string.drawer_import_terminal_sessions_switch)
                                                            },
                                                        duration =
                                                            if (switchTargetDir != null) {
                                                                SnackbarDuration.Long
                                                            } else {
                                                                SnackbarDuration.Short
                                                            },
                                                    )
                                                if (result == SnackbarResult.ActionPerformed && switchTargetDir != null) {
                                                    closeDrawer()
                                                    pendingSession = null
                                                    chatViewModel.newSession()
                                                    chatViewModel.selectWorkspace(switchTargetDir)
                                                    navController.navigate(ROUTE_CHAT) { launchSingleTop = true }
                                                }
                                            } else {
                                                snackbarHostState.showSnackbar(
                                                    context.getString(R.string.drawer_import_terminal_sessions_none),
                                                )
                                            }
                                        }
                                    }
                                },
                                drawerOpen = drawerState.isOpen,
                            )
                        } else {
                            // As wide as the content, because the drawer's closed position depends on it.
                            Spacer(Modifier.width(DrawerContentWidth))
                        }
                    }
                },
            ) {
                // ModalNavigationDrawer's content slot is transparent, so without an explicit
                // background here every screen shows the window's static (dark) windowBackground
                // instead of the selected theme's surface - most visible switching to Light.
                Surface(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .then(
                                if (drawerGesturesEnabled) {
                                    Modifier.onlyAllowDrawerEdgeSwipe(drawerIsOpen = drawerState.isOpen)
                                } else {
                                    Modifier
                                },
                            ),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    NavHost(
                        navController = navController,
                        startDestination = startDestination,
                    ) {
                        composable(ROUTE_USAGE) {
                            val usageViewModel: UsageViewModel =
                                viewModel(
                                    factory =
                                        ViewModelFactory {
                                            UsageViewModel(
                                                repository = app.usage,
                                                activeChats = { app.catalogRepository.allSessions.value },
                                            )
                                        },
                                )
                            val usageState by usageViewModel.state.collectAsState()
                            UsageScreen(
                                state = usageState,
                                onRangeChange = usageViewModel::setRange,
                                onRefresh = usageViewModel::reload,
                                onOpenChat = { row -> openSessionInChat(row.ref.session.id, row.ref.session.title, row.ref.runtimeId) },
                                onBack = { navController.popBackStack() },
                            )
                        }

                        composable(ROUTE_ONBOARDING) {
                            LaunchedEffect(Unit) { resumeSetupGuideOnce() }
                            OnboardingChoiceScreen(
                                onSelectAndroid = { navController.navigate(ROUTE_ANDROID_SETUP) },
                                onSelectRemote = { navController.navigate(ROUTE_REMOTE_CONNECTION) },
                            )
                        }

                        composable(ROUTE_ANDROID_SETUP) {
                            val localRuntimeStatus by app.localRuntimeManager.state.collectAsState()
                            val localRuntimeLastOperation by app.localRuntimeManager.lastOperation.collectAsState()
                            AndroidSetupScreen(
                                runtimeStatus = localRuntimeStatus,
                                claude = workspaceState.claude,
                                antigravity = antigravityState,
                                fullDevelopmentToolsInstalled = app.localRuntimeManager.fullDevelopmentToolsInstalled(),
                                fullDevelopmentToolsInstallFailed =
                                    (localRuntimeLastOperation as? LocalRuntimeOperationResult.Failed)?.operation ==
                                        "development-tools-install",
                                onStartSetup = { agents, installFullDevelopmentTools ->
                                    // Ticking Claude Code or Antigravity next to OpenCode used to install
                                    // neither of them: the two branches below were guarded on OpenCode
                                    // *not* being selected, and the OpenCode path never received the
                                    // selection at all, so it provisioned OpenCode alone. One install now
                                    // carries the whole selection, which is what LocalRuntimeInstaller
                                    // already knew how to do - and it must stay one install, because a
                                    // second one would race it for the same staging directory.
                                    if (com.yugahashimoto.andcode.runtime.LocalAgent.OPEN_CODE in agents) {
                                        workspaceViewModel.setupLocalRuntime(agents, installFullDevelopmentTools)
                                    } else if (com.yugahashimoto.andcode.runtime.LocalAgent.ANTIGRAVITY in agents) {
                                        app.antigravityController.install(agents, installFullDevelopmentTools)
                                    } else if (com.yugahashimoto.andcode.runtime.LocalAgent.CODEX in agents) {
                                        // No OpenCode to carry the install: Codex's own install provisions
                                        // the shared environment and every other selected agent with it.
                                        app.codexController.install(agents, installFullDevelopmentTools)
                                    } else if (com.yugahashimoto.andcode.runtime.LocalAgent.CLAUDE_CODE in agents) {
                                        workspaceViewModel.installClaudeCode(installFullDevelopmentTools)
                                    }
                                },
                                onSelectClaudePermissionMode = { mode ->
                                    workspaceViewModel.setClaudePermissionMode(mode, chatState.sessionId)
                                },
                                onBeginClaudeSignIn = workspaceViewModel::beginClaudeSignIn,
                                onSubmitClaudeSignInCode = workspaceViewModel::submitClaudeSignInCode,
                                onCancelClaudeSignIn = workspaceViewModel::cancelClaudeSignIn,
                                onSignOutClaude = workspaceViewModel::signOutClaude,
                                onBeginAntigravitySignIn = app.antigravityController::beginAuth,
                                onSubmitAntigravitySignInCode = app.antigravityController::submitAuthCode,
                                onCancelAntigravitySignIn = app.antigravityController::cancelAuth,
                                onSignOutAntigravity = app.antigravityController::logout,
                                codex = codexState,
                                codexSignInDialog = codexSignInDialog,
                                codexSignIn =
                                    CodexSignInActions(
                                        onOpen = codexSignInViewModel::open,
                                        onSelectMethod = codexSignInViewModel::selectMethod,
                                        onApiKeyChange = codexSignInViewModel::updateApiKey,
                                        onSubmit = codexSignInViewModel::submit,
                                        onDismiss = codexSignInViewModel::dismiss,
                                        onLaunchBrowser = { url -> UrlLauncher.openUrl(context, url) },
                                    ),
                                onSignOutCodex = app.codexController::signOut,
                                onRefreshCodexState = app.codexController::refresh,
                                onSelectAntigravityPermissionMode = { mode ->
                                    app.antigravityController.setPermissionMode(mode, chatState.sessionId)
                                },
                                onOpenUrl = { url ->
                                    UrlLauncher.openUrl(context, url)
                                },
                                settingsState = settingsState,
                                onOpenProviderAuth = settingsViewModel::openProviderAuth,
                                onSelectProviderAuthMethod = settingsViewModel::selectProviderAuthMethod,
                                onProviderAuthInput = settingsViewModel::updateProviderAuthInput,
                                onProviderApiKey = settingsViewModel::updateProviderApiKey,
                                onSubmitProviderAuth = settingsViewModel::submitProviderAuth,
                                onCompleteProviderOAuth = settingsViewModel::completeProviderOAuth,
                                onDisconnectProvider = settingsViewModel::disconnectProvider,
                                onDismissProviderAuth = settingsViewModel::dismissProviderAuth,
                                onRefreshProviderAuth = settingsViewModel::refreshProviderAuth,
                                onRefreshCatalog = app.catalogRepository::refreshProvidersOnly,
                                onRefreshClaudeState = workspaceViewModel::refreshClaudeCode,
                                onRefreshAntigravityState = app.antigravityController::refresh,
                                onConnectGitHub = { settingsViewModel.beginGitHubDeviceFlow() },
                                onOpenGitHubVerification = { url ->
                                    UrlLauncher.openUrl(context, url)
                                },
                                onDisconnectGitHub = settingsViewModel::disconnectGitHub,
                                onBack = { navController.popBackStack() },
                                onFinish = completeOnboardingAndGoToChat,
                                savedProgress = remember { app.settings.setupGuideProgress },
                                onProgressChange = { progress -> app.settings.setupGuideProgress = progress },
                            )
                        }

                        composable(ROUTE_CHAT) {
                            // Setup is marked finished once an agent is installed, so a guide killed on a later
                            // step starts here.
                            LaunchedEffect(Unit) { resumeSetupGuideOnce() }
                            // Keyed on the runtime too: a deep link that also switches the runtime must run
                            // against the view model of the new runtime, not the previous one's. While no
                            // runtime is selected yet (cold start) the chat backend does not exist and
                            // openSession would silently no-op — wait for one instead of dropping the request.
                            LaunchedEffect(pendingSession, selectedRuntime?.id) {
                                val pending = pendingSession ?: return@LaunchedEffect
                                if (selectedRuntime == null) return@LaunchedEffect
                                val knownDirectory =
                                    app.catalogRepository.allSessions.value
                                        .firstOrNull { it.session.id == pending.first }
                                        ?.session
                                        ?.directory
                                chatViewModel.openSession(pending.first, pending.second, directory = knownDirectory)
                                pendingSession = null
                            }
                            // A pull request is usually merged or closed on GitHub, not from here, so the
                            // badges are refreshed while the chat is on screen. The repository decides what
                            // is actually stale, so this only costs a request when something can change.
                            // repeatOnLifecycle stops the loop the instant the app leaves STARTED (backed
                            // out to another app, screen off) and restarts it fresh on return, rather than
                            // polling GitHub for badges nobody can see.
                            if (chatState.pullRequests.isNotEmpty()) {
                                val lifecycleOwner = LocalLifecycleOwner.current
                                LaunchedEffect(lifecycleOwner) {
                                    lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                                        while (true) {
                                            delay(PULL_REQUEST_REFRESH_INTERVAL_MS)
                                            chatViewModel.refreshPullRequests()
                                        }
                                    }
                                }
                            }
                            val activeRateLimitFlow =
                                remember(selectedRuntime?.id) {
                                    selectedRuntime?.rateLimits
                                        ?: kotlinx.coroutines.flow.MutableStateFlow(null)
                                }
                            val activeRateLimit by activeRateLimitFlow.collectAsState()
                            val modStatusLines by remember(selectedRuntime?.id) {
                                selectedRuntime?.modStatusLines ?: kotlinx.coroutines.flow.MutableStateFlow(emptyMap())
                            }.collectAsState()
                            var rateLimitsRefreshing by remember(selectedRuntime?.id) { mutableStateOf(false) }
                            LaunchedEffect(selectedRuntime?.id) {
                                val target = selectedRuntime ?: return@LaunchedEffect
                                if (!target.canRefreshRateLimits || target.rateLimits.value != null) return@LaunchedEffect
                                rateLimitsRefreshing = true
                                try {
                                    target.refreshRateLimits()
                                } finally {
                                    rateLimitsRefreshing = false
                                }
                            }
                            // The same directory the Terminal row opens in.
                            val actionsDirectory = chatState.sessionDirectory ?: chatState.selectedWorkspacePath
                            val actionsShown = actionsDirectory != null && projectActionsState.directory == actionsDirectory
                            val toggleBackupModel: ((String, String) -> Unit)? =
                                selectedRuntime?.id?.let { runtimeId ->
                                    { providerId, modelId -> app.preferences.toggleBackupModel(runtimeId, providerId, modelId) }
                                }
                            CompositionLocalProvider(LocalToggleBackupModel provides toggleBackupModel) {
                                ChatHomeScreen(
                                    state = chatState,
                                    providers = settingsState.providers,
                                    agents = settingsState.agents,
                                    agentsLoading = settingsState.agentsLoading,
                                    selectedProviderId = chatState.selectedProviderId ?: fallbackProviderId,
                                    selectedModelId = chatState.selectedModelId ?: fallbackModelId,
                                    selectedAgentId = chatState.selectedAgentId ?: settingsState.agentId,
                                    runtimeTargets = runtimeTargets,
                                    selectedRuntimeId = selectedRuntime?.id,
                                    claudePermissionMode =
                                        workspaceState.claude
                                            .takeIf { selectedRuntime?.agent == com.yugahashimoto.andcode.runtime.LocalAgent.CLAUDE_CODE }
                                            ?.permissionMode,
                                    supportsPermissions = selectedRuntime?.capabilities?.permissions != false,
                                    onSelectClaudePermissionMode = { mode ->
                                        workspaceViewModel.setClaudePermissionMode(mode, chatState.sessionId)
                                    },
                                    // Only Claude Code can carry one: its CLI takes --append-system-prompt,
                                    // while agy has no equivalent flag, so the chip stays off elsewhere
                                    // rather than offering a control that would do nothing.
                                    systemPromptPresets =
                                        workspaceState.claude
                                            .takeIf { selectedRuntime?.agent == com.yugahashimoto.andcode.runtime.LocalAgent.CLAUDE_CODE }
                                            ?.systemPromptPresets
                                            .orEmpty(),
                                    // The open chat's own preset, not the default new chats get: a session
                                    // keeps what it was created with, so naming the default here would show
                                    // a preset the send path is not going to use. Resolved off state rather
                                    // than by asking the backend, so a switch moves the chip on the tap
                                    // instead of on whatever recomposes next. A chat with no session yet
                                    // answers from its own draft, which is where its choice lives until the
                                    // first message creates the session to record it on.
                                    selectedSystemPromptId =
                                        workspaceState.claude
                                            .takeIf { selectedRuntime?.agent == com.yugahashimoto.andcode.runtime.LocalAgent.CLAUDE_CODE }
                                            ?.let { claude ->
                                                // Presence of the draft decides, not its id: choosing None
                                                // for this chat is a draft whose id is null, and an elvis
                                                // here would read that as "no draft" and show the default
                                                // while the first turn sent no prompt at all.
                                                val draft = chatState.draftSystemPrompt
                                                if (draft != null) draft.id else claude.systemPromptIdFor(chatState.sessionId)
                                            },
                                    onSelectSystemPrompt = chatViewModel::selectSystemPrompt,
                                    // The mode settings shows, so the chip is not left naming whatever agent id
                                    // another runtime last remembered - see AntigravityTarget.listAgents.
                                    antigravityPermissionMode =
                                        antigravityState
                                            .takeIf { selectedRuntime?.agent == com.yugahashimoto.andcode.runtime.LocalAgent.ANTIGRAVITY }
                                            ?.permissionMode,
                                    onSelectAntigravityPermissionMode = { mode ->
                                        app.antigravityController.setPermissionMode(mode, chatState.sessionId)
                                    },
                                    onSelectRuntime = { id ->
                                        if (id != selectedRuntime?.id) {
                                            if (chatState.messages.isNotEmpty()) {
                                                if (chatState.isRunning) chatViewModel.abort()
                                                val sourceLabel =
                                                    selectedRuntime?.let { target ->
                                                        target.agent?.let { agent -> context.getString(agent.displayNameRes) }
                                                            ?: target.displayName
                                                    }.orEmpty()
                                                val target = runtimeTargets.firstOrNull { it.id == id }
                                                // Local agents share the Android workspace paths, so carrying the
                                                // folder keeps the same project. A remote runtime may use different
                                                // paths, so it falls back to its own workspace catalogue.
                                                val carriedDirectory =
                                                    if (selectedRuntime?.kind == BackendKind.LOCAL && target?.kind == BackendKind.LOCAL) {
                                                        chatState.sessionDirectory ?: chatState.selectedWorkspacePath
                                                    } else {
                                                        null
                                                    }
                                                pendingContinuation =
                                                    PendingContinuation(
                                                        targetRuntimeId = id,
                                                        continuation =
                                                            ChatContinuation(
                                                                messages = chatState.messages,
                                                                sourceLabel = sourceLabel,
                                                                title = chatState.sessionTitle,
                                                                directory = carriedDirectory,
                                                            ),
                                                    )
                                            } else {
                                                pendingContinuation = null
                                            }
                                            app.selectRuntime(id)
                                        } else if (id == LOCAL_RUNTIME_ID) {
                                            app.selectRuntime(id)
                                        }
                                    },
                                    onOpenProviderSettings = {
                                        // OpenCode's provider list cannot connect Codex: its sign-in lives on
                                        // Codex's own settings screen.
                                        val codexSelected = selectedRuntime?.agent == com.yugahashimoto.andcode.runtime.LocalAgent.CODEX
                                        navController.navigate(if (codexSelected) ROUTE_SETTINGS_AGENT_CODEX else ROUTE_SETTINGS_PROVIDERS)
                                    },
                                    onSelectModel = { providerId, modelId ->
                                        configureChatModel(providerId, modelId, fromPreferences = false)
                                        settingsViewModel.selectModel(providerId, modelId)
                                    },
                                    onSelectAgent = settingsViewModel::selectAgent,
                                    onRefreshAgents = app.catalogRepository::refreshAgents,
                                    selectedVariant = chatState.selectedVariant,
                                    onSelectVariant = { variant ->
                                        chatViewModel.selectVariant(
                                            variant,
                                            chatState.selectedProviderId ?: fallbackProviderId,
                                            chatState.selectedModelId ?: fallbackModelId,
                                        )
                                    },
                                    onToggleFastMode = chatViewModel::setFastMode,
                                    onAttach = {
                                        if (!attachmentLauncher.launchSafely("*/*")) {
                                            android.widget.Toast.makeText(
                                                context,
                                                R.string.no_app_for_action,
                                                android.widget.Toast.LENGTH_SHORT,
                                            ).show()
                                        }
                                    },
                                    onRemoveAttachment = chatViewModel::removeAttachment,
                                    onImageAttachment = { bitmap ->
                                        voiceScope.launch {
                                            runCatching {
                                                withContext(Dispatchers.IO) {
                                                    val importer = AttachmentImporter(context)
                                                    val attachment = importer.import(bitmap)
                                                    // Gallery, camera and pasted images land in the workspace
                                                    // too, like picked files, so the agent can open them by
                                                    // path and a text-only model still gets them (#659).
                                                    val runtimeWorkspaceRoot = java.io.File(context.filesDir, "runtime/workspace")
                                                    val directory =
                                                        if (selectedRuntime?.kind == BackendKind.LOCAL) {
                                                            AttachmentSupport.localAttachmentDirectory(
                                                                chatState.sessionDirectory ?: chatState.selectedWorkspacePath,
                                                                runtimeWorkspaceRoot,
                                                            )
                                                        } else {
                                                            null
                                                        }
                                                    attachment.copy(
                                                        workspacePath = importer.guestCopy(attachment, directory, runtimeWorkspaceRoot),
                                                    )
                                                }
                                            }.onSuccess { attachment ->
                                                chatViewModel.addImageAttachment(
                                                    attachment,
                                                    com.yugahashimoto.andcode.feature.chat.composerPreviewOf(bitmap),
                                                )
                                            }
                                        }
                                    },
                                    favoriteModelKeys = settingsState.favoriteModelKeys,
                                    recentModelKeys = settingsState.recentModelKeys,
                                    hiddenModelKeys =
                                        settingsState.hiddenModelKeys.takeIf {
                                            selectedRuntime?.capabilities?.providerModelList == true
                                        }.orEmpty(),
                                    onToggleFavorite = settingsViewModel::toggleFavoriteModel,
                                    onSelectQuestionAnswer = chatViewModel::selectQuestionAnswer,
                                    onSubmitQuestion = chatViewModel::submitQuestion,
                                    onCancelQuestion = chatViewModel::cancelQuestion,
                                    onDismissQuestion = chatViewModel::dismissQuestion,
                                    onDismissTodoBar = chatViewModel::dismissTodoBar,
                                    onDismissPullRequest = chatViewModel::dismissPullRequest,
                                    autoAcceptPermissions = settingsState.autoAcceptPermissions,
                                    onToggleAutoAccept = settingsViewModel::setAutoAcceptPermissions,
                                    supportsSteering = selectedRuntime?.capabilities?.supportsSteering == true,
                                    onResolveSteer = chatViewModel::resolveUnconfirmedSteer,
                                    onSendAsyncReply = chatViewModel::sendAsyncReply,
                                    onSendWithBehavior = { text, mode ->
                                        stopVoiceInput()
                                        chatViewModel.sendWithBehavior(text, mode)
                                    },
                                    forcesQueue = selectedRuntime?.capabilities?.forcesQueue == true,
                                    enterToSend = preferences.enterToSend,
                                    autoExpandReasoning = preferences.autoExpandReasoning,
                                    onSendMessage = { text ->
                                        stopVoiceInput()
                                        chatViewModel.sendMessage(text)
                                    },
                                    onCancelQueuedMessage = chatViewModel::cancelQueuedMessage,
                                    canEditMessages = selectedRuntime?.capabilities?.editMessages == true,
                                    onEditLastMessage = {
                                        // The edit hands the old prompt to the composer, which a running
                                        // dictation would overwrite.
                                        stopVoiceInput()
                                        chatViewModel.editLastUserMessage()
                                    },
                                    onAnswerCompactionQuestion = chatViewModel::answerCompactionQuestion,
                                    onDismissCompactionQuestion = chatViewModel::dismissCompactionQuestion,
                                    onDeleteMessagesFrom = { messageId ->
                                        stopVoiceInput()
                                        chatViewModel.deleteMessagesFrom(messageId)
                                    },
                                    canForkSessions = selectedRuntime != null,
                                    onForkSession = { messageId ->
                                        stopVoiceInput()
                                        chatViewModel.forkSessionAt(messageId)
                                    },
                                    onEditDraftConsumed = chatViewModel::consumeEditDraft,
                                    onPermission = chatViewModel::respondToPermission,
                                    onAbort = chatViewModel::abort,
                                    onRecheckStall = chatViewModel::checkForStall,
                                    quietDurationMs = chatViewModel::quietDurationMs,
                                    onRetryReconnect = chatViewModel::retryReconnect,
                                    onRetryHistoryLoad = chatViewModel::retryHistoryLoad,
                                    rateLimit = activeRateLimit,
                                    supportsRateLimits = selectedRuntime?.supportsRateLimits == true,
                                    canRefreshRateLimits = selectedRuntime?.canRefreshRateLimits == true,
                                    rateLimitsRefreshing = rateLimitsRefreshing,
                                    onRefreshRateLimits = {
                                        val target = selectedRuntime
                                        if (target != null && target.canRefreshRateLimits && !rateLimitsRefreshing) {
                                            voiceScope.launch {
                                                rateLimitsRefreshing = true
                                                try {
                                                    target.refreshRateLimits()
                                                } finally {
                                                    rateLimitsRefreshing = false
                                                }
                                            }
                                        }
                                    },
                                    workspaces = workspaceState.workspaces,
                                    onSelectWorkspace = chatViewModel::selectWorkspace,
                                    modStatus =
                                        chatState.sessionId
                                            ?.takeIf { preferences.claudeModStatusLineEnabled }
                                            ?.let(modStatusLines::get),
                                    onMic = requestVoiceInput,
                                    onOpenVoiceSettings = { navController.navigate(ROUTE_SETTINGS_VOICE) { launchSingleTop = true } },
                                    readAnswersAloud = preferences.readAnswersAloud,
                                    onReadAnswersAloudChange = { enabled ->
                                        app.preferences.setReadAnswersAloud(enabled)
                                        if (!enabled) app.answerReader.stop()
                                    },
                                    readingAloud = readingAloud,
                                    onReadAloud = { text ->
                                        // Dictation would pick up the reading through the microphone.
                                        if (voiceJob?.isActive == true) stopVoiceInput()
                                        app.answerReader.readNow(text)
                                    },
                                    onStopReadingAloud = app.answerReader::stop,
                                    onNewChat = {
                                        pendingSession = null
                                        chatViewModel.newSession()
                                    },
                                    onOpenLocalSetup = {
                                        navController.navigate(ROUTE_ANDROID_SETUP) { launchSingleTop = true }
                                    },
                                    onOpenRemoteSetup = {
                                        navController.navigate(ROUTE_REMOTE_CONNECTION) { launchSingleTop = true }
                                    },
                                    onRefreshCatalog = app.catalogRepository::refreshProvidersOnly,
                                    onOpenDrawer = {
                                        app.catalogRepository.refreshSessionsOnly()
                                        openDrawer()
                                    },
                                    subagents = subagentInfos,
                                    onSubagentClick = { childSessionId ->
                                        val childSession = activityState.sessions.firstOrNull { it.id == childSessionId }
                                        app.activityRepository.markSessionRead(childSessionId)
                                        // The chat this was opened from is the way back, so open the child
                                        // directly instead of routing through pendingSession, which would drop
                                        // the parent.
                                        pendingSession = null
                                        chatViewModel.openSubagentSession(
                                            childSessionId,
                                            childSession?.title ?: childSessionId,
                                            directory = childSession?.directory,
                                        )
                                    },
                                    onOpenSubagent = { meta ->
                                        pendingSession = null
                                        chatViewModel.openSubagent(meta)
                                    },
                                    onReturnToParentSession = {
                                        pendingSession = null
                                        chatViewModel.openParentSession()
                                    },
                                    onOpenUrl = { url ->
                                        UrlLauncher.openUrl(context, url)
                                    },
                                    previewState = previewState,
                                    previewTargets = runningPreviewTargets,
                                    isForeground = appForeground,
                                    previewWorkspaceDir = previewWorkspaceDir,
                                    agentControlEnabled = preferences.guestBrowserAgentControlEnabled,
                                    onEnableAgentControl = { app.preferences.setGuestBrowserAgentControlEnabled(true) },
                                    onPreviewRequested = { target -> showPreview(target) },
                                    onPreviewMinimize = { collapseActivePreview() },
                                    onPreviewRestore = {
                                        (previewState as? PreviewUiState.Collapsed)?.let {
                                            previewState = PreviewUiState.Active(it.target)
                                        }
                                    },
                                    onExpandPreview = { target ->
                                        when (target) {
                                            is PreviewTarget.Url -> {
                                                if (target.agentControlled) {
                                                    restoreAgentPreviewOnBrowserBack = true
                                                    GuestBrowserLastUrl.create(context).save(target.url)
                                                } else {
                                                    restoreAgentPreviewOnBrowserBack = false
                                                }
                                                collapseActivePreview(target)
                                                navController.navigate(guestBrowserRoute(target.url)) { launchSingleTop = true }
                                            }
                                            is PreviewTarget.Static -> Unit
                                        }
                                    },
                                    onClosePreview = {
                                        BrowserHandoff.dismiss()
                                        restoreAgentPreviewOnBrowserBack = false
                                        previewState = PreviewUiState.None
                                    },
                                    sessionTools =
                                        SessionToolsUiState(
                                            runningPreviewTargets = runningPreviewTargets,
                                            workspaceLabel = chatState.sessionDirectory ?: chatState.selectedWorkspacePath,
                                            isLocalRuntime = selectedRuntime?.kind == BackendKind.LOCAL,
                                            // Only the rows of the project on screen: the list may still be
                                            // the previous chat's until the panel's refresh has read this one.
                                            projectActions = projectActionsState.actions.takeIf { actionsShown }.orEmpty(),
                                            projectActionsMalformed = projectActionsState.projectFileMalformed && actionsShown,
                                        ),
                                    sessionToolsActions =
                                        SessionToolsActions(
                                            onOpenPreview = { target -> showPreview(target) },
                                            onOpenFiles = {
                                                val activePath = chatState.sessionDirectory ?: chatState.selectedWorkspacePath
                                                val matched =
                                                    activePath?.let { path ->
                                                        workspaceState.workspaces.firstOrNull { it.path == path }
                                                            ?: WorkspaceRef(
                                                                id = path,
                                                                name = path.trimEnd('/').substringAfterLast('/').ifBlank { path },
                                                                path = path,
                                                            )
                                                    }
                                                if (matched != null) {
                                                    selectedWorkspace = matched
                                                    navController.navigate(WORKSPACE_DETAIL_ROUTE) { launchSingleTop = true }
                                                } else {
                                                    navController.navigate(ROUTE_WORKSPACES) { launchSingleTop = true }
                                                }
                                            },
                                            onOpenBrowser = {
                                                collapseActivePreview()
                                                navController.navigate(guestBrowserRoute("")) { launchSingleTop = true }
                                            },
                                            onOpenTerminal = {
                                                val activePath = chatState.sessionDirectory ?: chatState.selectedWorkspacePath
                                                navController.navigate(terminalRoute(activePath)) { launchSingleTop = true }
                                            },
                                            onRefreshPreviewAvailability = { previewProbeNonce += 1 },
                                            // The same directory the Terminal row opens in.
                                            onRefreshProjectActions = { projectActionsViewModel.refresh(actionsDirectory) },
                                            onRunProjectAction = projectActionsViewModel::select,
                                        ),
                                    onOpenPatchDiff = chatViewModel::openPatchDiff,
                                    onDismissPatchDiff = chatViewModel::dismissPatchDiff,
                                    onLoadDraft = { sessionId -> chatViewModel.loadDraft(sessionId)?.text },
                                    onSaveDraft = { sessionId, text -> chatViewModel.saveDraft(sessionId, text) },
                                    onComposerEdited = chatViewModel::onComposerEdited,
                                )
                            }
                            ProjectActionsOverlay(state = projectActionsState, viewModel = projectActionsViewModel)
                            LaunchedEffect(projectActionsState.terminalRequest) {
                                val request = projectActionsState.terminalRequest ?: return@LaunchedEffect
                                projectActionsViewModel.consumeTerminalRequest()
                                navController.navigate(terminalRoute(request.directory, request.command)) { launchSingleTop = true }
                            }
                        }

                        settingsNavGraph(
                            navController = navController,
                            settingsViewModel = settingsViewModel,
                            notificationsEnabled = { notificationsEnabled },
                            onToggleNotifications = { enabled ->
                                notificationsEnabled = enabled
                                if (enabled && android.os.Build.VERSION.SDK_INT >= 33) {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            },
                            appVersion = appVersion,
                            onOpenDrawer = { openDrawer() },
                            onOpenAssistantSettings = onOpenAssistantSettings,
                            assistantActive = { assistantActive },
                            runtimeTargets = { runtimeTargets },
                            workspaces = { workspaceState.workspaces },
                            onShowDiagnostics = { showDiagnostics = true },
                            preferences = { preferences },
                            appPreferences = app.preferences,
                            runtimeRegistry = app.runtimeRegistry,
                            context = context,
                            hasMicrophonePermission = { hasMicrophonePermission() },
                            claude = { workspaceState.claude },
                            claudeActions =
                                ClaudeSettingsActions(
                                    onInstall = workspaceViewModel::installClaudeCode,
                                    onUpdate = workspaceViewModel::updateClaudeCode,
                                    onSelectPermissionMode = { mode ->
                                        workspaceViewModel.setClaudePermissionMode(mode, chatState.sessionId)
                                    },
                                    onSignIn = workspaceViewModel::beginClaudeSignIn,
                                    onSubmitCode = workspaceViewModel::submitClaudeSignInCode,
                                    onCancelSignIn = workspaceViewModel::cancelClaudeSignIn,
                                    onSignOut = workspaceViewModel::signOutClaude,
                                    onRefresh = workspaceViewModel::refreshClaudeCode,
                                    onRemove = workspaceViewModel::uninstallClaudeCode,
                                    // The settings screen edits the default new chats get, so it
                                    // passes no session: handing it the open chat's id would also
                                    // rewrite that chat's own snapshot as a side effect. Per-chat
                                    // switching lives on the composer chip above, which passes the
                                    // session on purpose.
                                    onSelectSystemPrompt = { presetId ->
                                        workspaceViewModel.selectClaudeSystemPrompt(presetId)
                                    },
                                    onSaveSystemPromptPreset = { name, prompt, id ->
                                        workspaceViewModel.saveClaudeSystemPromptPreset(name, prompt, id)
                                    },
                                    onDeleteSystemPromptPreset = workspaceViewModel::deleteClaudeSystemPromptPreset,
                                ),
                            antigravity = { antigravityState },
                            antigravityActions =
                                com.yugahashimoto.andcode.ui.navigation.AntigravitySettingsActions(
                                    onInstall = app.antigravityController::install,
                                    onUpdate = app.antigravityController::update,
                                    onSelectPermissionMode = { mode ->
                                        app.antigravityController.setPermissionMode(mode, chatState.sessionId)
                                    },
                                    onSignIn = app.antigravityController::beginAuth,
                                    onSubmitCode = app.antigravityController::submitAuthCode,
                                    onCancelSignIn = app.antigravityController::cancelAuth,
                                    onSignOut = app.antigravityController::logout,
                                    onRemove = app.antigravityController::uninstall,
                                ),
                            onRequestWakeWordPermission = {
                                startWakeWordAfterPermission = true
                                microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            },
                        )

                        composable(ROUTE_INBOX) {
                            InboxScreen(
                                state = inboxState,
                                relativeTime = { relativeTimeLabel(context, it) },
                                onOpen = { chat -> openSessionInChat(chat.sessionId, chat.title, chat.runtimeId) },
                                onRespond = { approval, response, remember ->
                                    inboxViewModel.respond(approval.request, response, remember)
                                },
                                onStop = inboxViewModel::stop,
                                onReply = inboxViewModel::reply,
                                onMarkRead = inboxViewModel::markRead,
                                onMarkAllRead = inboxViewModel::markAllRead,
                                onConsumeFailure = inboxViewModel::consumeFailure,
                                onReplyFailureHandled = { chat -> inboxViewModel.consumeReplyFailure(chat.sessionId) },
                                onBack = { navController.popBackStack() },
                            )
                        }

                        composable(ROUTE_SEARCH) {
                            val searchViewModel: MessageSearchViewModel =
                                viewModel(
                                    factory =
                                        ViewModelFactory {
                                            MessageSearchViewModel(
                                                repository = app.messageSearch,
                                                activeChats = {
                                                    // A chat waiting on the drawer's Undo is as good as gone.
                                                    val hidden = removals.pending.value
                                                    app.catalogRepository.allSessions.value.filterNot { it.session.id in hidden }
                                                },
                                                archivedChats = {
                                                    listArchivedChats(app.runtimeRegistry.targets.value)
                                                        .map { RuntimeSessionRef(it.runtimeId, it.agent, it.session) }
                                                },
                                                initialQuery = pendingSearchQuery,
                                            )
                                        },
                                )
                            val searchState by searchViewModel.state.collectAsState()
                            MessageSearchScreen(
                                state = searchState,
                                onQueryChange = searchViewModel::setQuery,
                                onIncludeArchivedChange = searchViewModel::setIncludeArchived,
                                onOpen = { hit ->
                                    openSessionInChat(hit.ref.session.id, hit.ref.session.title, hit.ref.runtimeId)
                                },
                                onBack = { navController.popBackStack() },
                            )
                        }

                        composable(ROUTE_ARCHIVE) {
                            val archiveViewModel: ArchiveViewModel =
                                viewModel(
                                    factory =
                                        ViewModelFactory {
                                            ArchiveViewModel(
                                                targets = { app.runtimeRegistry.targets.value },
                                                onRestored = { chats ->
                                                    app.preferences.markSessionsRestored(chats.map { it.session.id })
                                                    // Also refreshes every other agent's chats: a restored chat can
                                                    // belong to one that is not selected.
                                                    app.catalogRepository.refreshSessionsOnly()
                                                },
                                                onDeleted = { chats ->
                                                    val ids = chats.mapTo(HashSet()) { it.session.id }
                                                    chats.forEach { chat ->
                                                        continuityStore.clear(chat.runtimeId, chat.session.id)
                                                        effortStore.clear(chat.runtimeId, chat.session.id)
                                                    }
                                                    ids.forEach(app.messageSearch::forget)
                                                    app.preferences.setSessionsPinned(ids, false)
                                                    app.preferences.forgetRestoredSessions(ids)
                                                },
                                            )
                                        },
                                )
                            val archiveState by archiveViewModel.state.collectAsState()
                            ArchiveScreen(
                                state = archiveState,
                                relativeTime = { relativeTimeLabel(context, it) },
                                onOpen = { chat -> openSessionInChat(chat.session.id, chat.session.title, chat.runtimeId) },
                                onRestore = archiveViewModel::restore,
                                onDeleteForever = archiveViewModel::deleteForever,
                                onConsumeOutcome = archiveViewModel::consumeOutcome,
                                onOpenAutoArchiveSettings = { navController.navigate(ROUTE_SETTINGS) { launchSingleTop = true } },
                                onBack = { navController.popBackStack() },
                            )
                        }

                        composable(ROUTE_SCHEDULES) {
                            ScheduleListScreen(
                                schedules = schedules,
                                runs = scheduleRuns,
                                runtimeTargets = runtimeTargets,
                                nextFireAt = app.scheduleManager::nextFireAt,
                                onOpenDrawer = { openDrawer() },
                                onNewSchedule = { navController.navigate(ROUTE_SCHEDULE_EDIT) { launchSingleTop = true } },
                                onOpenSchedule = { scheduleId ->
                                    navController.navigate(scheduleDetailRoute(scheduleId)) { launchSingleTop = true }
                                },
                                onEdit = { scheduleId ->
                                    navController.navigate(scheduleEditRoute(scheduleId)) { launchSingleTop = true }
                                },
                                onRunNow = { scheduleId ->
                                    scheduleViewModel.runNow(scheduleId)
                                    android.widget.Toast.makeText(
                                        context,
                                        R.string.schedule_run_now_started,
                                        android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                                },
                                onDelete = scheduleViewModel::delete,
                                onToggleEnabled = scheduleViewModel::setEnabled,
                                exactAlarmsAllowed = app.scheduleManager::exactAlarmsAllowed,
                                // Alarms armed while the permission was missing are inexact; granting it
                                // only takes effect once they are re-armed.
                                onExactAlarmsGranted = app.scheduleManager::rescheduleAll,
                            )
                        }

                        composable(
                            route = SCHEDULE_DETAIL_ROUTE_PATTERN,
                            arguments = listOf(navArgument("scheduleId") { type = NavType.StringType }),
                        ) { backStackEntry ->
                            val scheduleId = decodeRouteArg(backStackEntry.arguments?.getString("scheduleId").orEmpty())
                            val schedule = schedules.firstOrNull { it.id == scheduleId }
                            if (schedule == null) {
                                // Deleted while on screen; drop back to the list.
                                LaunchedEffect(Unit) { navController.popBackStack() }
                            } else {
                                ScheduleRunsScreen(
                                    schedule = schedule,
                                    runs = scheduleRuns.filter { it.scheduleId == scheduleId },
                                    titleForSession = { sessionId ->
                                        allSessions
                                            .firstOrNull { it.session.id == sessionId }
                                            ?.session?.title?.ifBlank { null }
                                    },
                                    onBack = { navController.popBackStack() },
                                    onEdit = { id -> navController.navigate(scheduleEditRoute(id)) { launchSingleTop = true } },
                                    onRunNow = { id ->
                                        scheduleViewModel.runNow(id)
                                        android.widget.Toast.makeText(
                                            context,
                                            R.string.schedule_run_now_started,
                                            android.widget.Toast.LENGTH_SHORT,
                                        ).show()
                                    },
                                    onOpenSession = { run ->
                                        openSessionInChat(run.sessionId, schedule.displayName, run.runtimeId)
                                    },
                                )
                            }
                        }

                        composable(
                            route = SCHEDULE_EDIT_ROUTE_PATTERN,
                            arguments =
                                listOf(
                                    navArgument(SCHEDULE_EDIT_ARG_ID) {
                                        type = NavType.StringType
                                        nullable = true
                                        defaultValue = null
                                    },
                                ),
                        ) { backStackEntry ->
                            val scheduleId =
                                backStackEntry.arguments?.getString(SCHEDULE_EDIT_ARG_ID)
                                    ?.takeIf(String::isNotBlank)
                                    ?.let(::decodeRouteArg)
                            ScheduleEditorScreen(
                                existing = scheduleId?.let { id -> schedules.firstOrNull { it.id == id } },
                                runtimeTargets = runtimeTargets,
                                providers = settingsState.providers,
                                workspaces = workspaceState.workspaces,
                                selectedRuntimeId = selectedRuntime?.id,
                                favoriteModelKeys = settingsState.favoriteModelKeys,
                                recentModelKeys = settingsState.recentModelKeys,
                                hiddenModelKeys = settingsState.hiddenModelKeys,
                                onToggleFavorite = settingsViewModel::toggleFavoriteModel,
                                onSave = { built ->
                                    if (scheduleId != null) {
                                        scheduleViewModel.update(built)
                                    } else {
                                        scheduleViewModel.create(built)
                                    }
                                    navController.popBackStack()
                                },
                                onBack = { navController.popBackStack() },
                            )
                        }

                        workspaceNavGraph(
                            navController = navController,
                            workspaceViewModel = workspaceViewModel,
                            selectedWorkspace = { selectedWorkspace },
                            onSelectWorkspace = { selectedWorkspace = it },
                            selectedRuntime = { selectedRuntime },
                            app = app,
                            onImportFolder = {
                                if (!workspaceImportLauncher.launchSafely(null)) {
                                    android.widget.Toast.makeText(
                                        context,
                                        R.string.no_app_for_action,
                                        android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            },
                            onShowCloneDialog = { showCloneDialog = true },
                            completeOnboardingAndGoToChat = completeOnboardingAndGoToChat,
                        )
                    }
                }
            }
            // After the drawer, so that a recreated activity also adds this handler after those of the content.
            CloseDrawerOnBack(drawerState, onClose = { closeDrawer() })
            SnackbarHost(
                hostState = snackbarHostState,
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .imePadding()
                        .padding(16.dp),
            )
        }

        if (showCloneDialog) {
            GithubCloneDialog(
                githubConfigured = !app.settings.githubToken.isNullOrBlank(),
                onClone = { url ->
                    val name = url.trim().removeSuffix("/").removeSuffix(".git").substringAfterLast('/')
                    // A clone can run for as long as the repository takes to fetch, entirely on the
                    // runtime's proot process, so it needs its own lease the same way an install or
                    // scheduled run does - nothing else already tracks this as active work.
                    app.runtimeWork.withLease("git-clone") {
                        withContext(Dispatchers.IO) { app.gitCloneRepository.clone(url, name) }
                    }
                },
                onListRepos = { settingsViewModel.listGitHubRepos() },
                onCloned = { serverPath ->
                    workspaceViewModel.addProject(serverPath)
                    workspaceViewModel.refresh()
                    chatViewModel.newSession()
                    chatViewModel.selectWorkspace(serverPath)
                },
                onDismiss = { showCloneDialog = false },
            )
        }

        if (showDiagnostics) {
            val runtimeStateFlow =
                remember(selectedRuntime) {
                    selectedRuntime?.state ?: MutableStateFlow(RuntimeState.Disconnected)
                }
            val runtimeState = runtimeStateFlow.collectAsState().value
            DiagnosticsSheet(
                onDismiss = { showDiagnostics = false },
                appVersion = BuildConfig.VERSION_NAME,
                connectionStatus =
                    when (runtimeState) {
                        is RuntimeState.Connected -> stringResource(R.string.connected_label)
                        RuntimeState.Connecting -> stringResource(R.string.runtime_status_starting)
                        else -> stringResource(R.string.disconnected_label)
                    },
                runtimeStatus =
                    when (runtimeState) {
                        RuntimeState.Disconnected -> stringResource(R.string.disconnected_label)
                        RuntimeState.Connecting -> stringResource(R.string.runtime_status_starting)
                        is RuntimeState.Connected -> stringResource(R.string.connected_version, runtimeState.version)
                        is RuntimeState.Unavailable -> runtimeState.reason
                        is RuntimeState.Failed -> runtimeState.message
                    },
            )
        }

        val pendingMcpOptIn =
            if (currentRoute != null &&
                currentRoute != ROUTE_ONBOARDING &&
                app.settings.onboardingCompleted &&
                lastCrash == null &&
                !showDiagnostics &&
                !showCloneDialog
            ) {
                com.yugahashimoto.andcode.data.settings.BuiltInMcpOptInCatalog.nextPendingPrompt(preferences)
            } else {
                null
            }
        if (pendingMcpOptIn != null) {
            AlertDialog(
                onDismissRequest = { app.preferences.markMcpOptInPrompted(pendingMcpOptIn.id) },
                title = { Text(stringResource(pendingMcpOptIn.titleRes)) },
                text = { Text(stringResource(pendingMcpOptIn.descriptionRes)) },
                confirmButton = {
                    Button(
                        onClick = {
                            pendingMcpOptIn.setEnabled(app.preferences, true)
                            app.preferences.markMcpOptInPrompted(pendingMcpOptIn.id)
                        },
                    ) {
                        Text(stringResource(R.string.mcp_opt_in_enable))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { app.preferences.markMcpOptInPrompted(pendingMcpOptIn.id) }) {
                        Text(stringResource(R.string.mcp_opt_in_keep_off))
                    }
                },
            )
        }

        if (showAndroidControlSetup) {
            AndroidControlSetupSheet(
                status = rememberAndroidControlStatus(),
                onOpenAccessibility = {
                    showAndroidControlSetup = false
                    runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                },
                onOpenNotificationAccess = {
                    showAndroidControlSetup = false
                    runCatching { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                },
                onOpenAdb = {
                    showAndroidControlSetup = false
                    navController.navigate(ADB_SETTINGS_ROUTE) { launchSingleTop = true }
                },
                onDismiss = { showAndroidControlSetup = false },
            )
        }

        val pendingPrivilegedPrompt by app.privilegedExecConfirmationBus.currentPrompt.collectAsState()
        pendingPrivilegedPrompt?.let { prompt ->
            PrivilegedExecConfirmDialog(
                prompt = prompt,
                onAllow = { app.privilegedExecConfirmationBus.respond(prompt.id, approved = true) },
                onDeny = { app.privilegedExecConfirmationBus.respond(prompt.id, approved = false) },
            )
        }
    }
}

private enum class CloneSource { REPOS, URL }

@Composable
private fun GithubCloneDialog(
    githubConfigured: Boolean,
    onClone: suspend (String) -> GitCloneResult,
    onListRepos: suspend () -> List<GitHubRepo>,
    onCloned: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var source by rememberSaveable { mutableStateOf(if (githubConfigured) CloneSource.REPOS else CloneSource.URL) }
    var url by rememberSaveable { mutableStateOf("") }
    var repos by remember { mutableStateOf<List<GitHubRepo>>(emptyList()) }
    var isLoadingRepos by remember { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
    var isCloning by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val cloneFailedMessage = stringResource(R.string.workspace_clone_failed)

    LaunchedEffect(githubConfigured) {
        if (githubConfigured) {
            isLoadingRepos = true
            repos = onListRepos()
            isLoadingRepos = false
        }
    }

    fun startClone(cloneUrl: String) {
        isCloning = true
        error = null
        scope.launch {
            val result = onClone(cloneUrl)
            if (result.exitCode == 0) {
                onCloned(result.serverPath)
                onDismiss()
            } else {
                error = result.output.lineSequence().lastOrNull { it.isNotBlank() }
                    ?: cloneFailedMessage.format(result.exitCode)
                isCloning = false
            }
        }
    }

    val filteredRepos =
        remember(repos, search) {
            if (search.isBlank()) {
                repos
            } else {
                repos.filter {
                    it.fullName.contains(search, ignoreCase = true)
                }
            }
        }

    AlertDialog(
        onDismissRequest = { if (!isCloning) onDismiss() },
        title = { Text(stringResource(R.string.workspace_clone_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!githubConfigured) {
                    Text(
                        text = stringResource(R.string.workspace_clone_requires_auth),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = source == CloneSource.REPOS,
                            onClick = { source = CloneSource.REPOS },
                            label = { Text(stringResource(R.string.workspace_clone_my_repos)) },
                        )
                        FilterChip(
                            selected = source == CloneSource.URL,
                            onClick = { source = CloneSource.URL },
                            label = { Text(stringResource(R.string.workspace_clone_url_tab)) },
                        )
                    }
                }

                if (source == CloneSource.REPOS && githubConfigured) {
                    OutlinedTextField(
                        value = search,
                        onValueChange = { search = it },
                        placeholder = { Text(stringResource(R.string.workspace_clone_search)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (isLoadingRepos) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.padding(vertical = 8.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text(stringResource(R.string.workspace_clone_loading_repos), style = MaterialTheme.typography.bodySmall)
                        }
                    } else {
                        LazyColumn(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 280.dp),
                        ) {
                            items(filteredRepos, key = { it.fullName }) { repo ->
                                RepoRow(
                                    repo = repo,
                                    enabled = !isCloning,
                                    onClick = { startClone(repo.cloneUrl) },
                                )
                            }
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = url,
                        onValueChange = {
                            url = it
                            error = null
                        },
                        label = { Text(stringResource(R.string.workspace_clone_url_label)) },
                        placeholder = { Text(stringResource(R.string.workspace_clone_url_placeholder)) },
                        singleLine = true,
                        enabled = !isCloning,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                error?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (isCloning) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text(
                            stringResource(R.string.workspace_clone_running),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (source == CloneSource.URL || !githubConfigured) {
                Button(
                    enabled = url.isNotBlank() && !isCloning,
                    onClick = { startClone(url.trim()) },
                ) {
                    Text(stringResource(R.string.workspace_clone_action))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isCloning) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

/** Shows the stack trace of the crash the app came back from, so it can be reported by hand. */
@Composable
private fun CrashReportDialog(
    report: String,
    onCopied: () -> Unit,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.crash_report_title)) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.crash_report_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = report,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = CodeFontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                clipboard.setText(AnnotatedString(report))
                onCopied()
            }) {
                Text(stringResource(R.string.crash_report_copy))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.crash_report_dismiss))
            }
        },
    )
}

@Composable
private fun RepoRow(
    repo: GitHubRepo,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                if (repo.isPrivate) Icons.Default.Lock else Icons.Default.Folder,
                contentDescription = stringResource(R.string.cd_repository),
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                repo.fullName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** One imported attachment plus the preview bitmap shown in the composer, when it has one. */
private data class PreparedAttachment(
    val attachment: PromptAttachment,
    val preview: android.graphics.Bitmap?,
)

/** Attachments ready to add and the filenames a remote runtime refused as unreadable. */
private data class AttachmentImportOutcome(
    val ready: List<PreparedAttachment>,
    val droppedFilenames: List<String>,
    /** Picked documents that could not be read at all. */
    val failedCount: Int = 0,
)

/**
 * Copies [attachment] into [directory] on the on-device runtime's workspace and returns the path
 * the guest sees it at, or null when there is no such directory or the copy fails.
 */
private fun AttachmentImporter.guestCopy(
    attachment: PromptAttachment,
    directory: java.io.File?,
    runtimeWorkspaceRoot: java.io.File,
): String? =
    directory
        ?.let { runCatching { writeToWorkspace(attachment, it) }.getOrNull() }
        ?.let { AttachmentSupport.guestWorkspacePath(it, runtimeWorkspaceRoot) }
