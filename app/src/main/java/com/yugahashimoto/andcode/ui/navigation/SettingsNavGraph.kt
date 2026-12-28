package com.yugahashimoto.andcode.ui.navigation

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.BuildConfig
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.UrlLauncher
import com.yugahashimoto.andcode.data.settings.AppPreferences
import com.yugahashimoto.andcode.data.settings.AppPreferencesRepository
import com.yugahashimoto.andcode.data.update.AppUpdate
import com.yugahashimoto.andcode.data.update.AppUpdateCheck
import com.yugahashimoto.andcode.feature.androidcontrol.privileged.AndroidTermuxStatusProvider
import com.yugahashimoto.andcode.feature.androidcontrol.privileged.TermuxConstantsContract
import com.yugahashimoto.andcode.feature.assistant.TtsPreview
import com.yugahashimoto.andcode.feature.settings.AgentInstructionsScreen
import com.yugahashimoto.andcode.feature.settings.AgentSettingsScreen
import com.yugahashimoto.andcode.feature.settings.AntigravityAgentSettingsScreen
import com.yugahashimoto.andcode.feature.settings.ClaudeCodeAgentSettingsScreen
import com.yugahashimoto.andcode.feature.settings.CodexAgentSettingsScreen
import com.yugahashimoto.andcode.feature.settings.CodexSignInActions
import com.yugahashimoto.andcode.feature.settings.CodexSignInViewModel
import com.yugahashimoto.andcode.feature.settings.GitHubSettingsScreen
import com.yugahashimoto.andcode.feature.settings.ModelVisibilityScreen
import com.yugahashimoto.andcode.feature.settings.OpenCodeAgentSettingsScreen
import com.yugahashimoto.andcode.feature.settings.OpenCodeAgentSettingsViewModel
import com.yugahashimoto.andcode.feature.settings.ProjectActionsSettingsScreen
import com.yugahashimoto.andcode.feature.settings.ProviderSettingsScreen
import com.yugahashimoto.andcode.feature.settings.SettingsScreenV2
import com.yugahashimoto.andcode.feature.settings.SettingsViewModel
import com.yugahashimoto.andcode.feature.settings.SubagentModelActions
import com.yugahashimoto.andcode.feature.settings.SystemPromptScreen
import com.yugahashimoto.andcode.feature.settings.VoiceSettingsScreen
import com.yugahashimoto.andcode.feature.settings.openCodeSubagentModels
import com.yugahashimoto.andcode.feature.support.GitHubSupportSheetHost
import com.yugahashimoto.andcode.feature.todooverlay.rememberCanDrawOverlays
import com.yugahashimoto.andcode.feature.wakeword.VoskModelState
import com.yugahashimoto.andcode.feature.wakeword.WakeWordSettingsPolicy
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.ui.components.systemPromptPresetLabel

fun NavGraphBuilder.settingsNavGraph(
    navController: NavController,
    settingsViewModel: SettingsViewModel,
    // Getters throughout: NavHost remembers these lambdas, so anything passed as a value is frozen
    // at the composition that built the graph and never updates again.
    notificationsEnabled: () -> Boolean,
    onToggleNotifications: (Boolean) -> Unit,
    appVersion: String,
    onOpenDrawer: () -> Unit,
    onOpenAssistantSettings: () -> Unit,
    assistantActive: () -> Boolean,
    runtimeTargets: () -> List<com.yugahashimoto.andcode.runtime.RuntimeTarget>,
    workspaces: () -> List<com.yugahashimoto.andcode.runtime.WorkspaceRef>,
    onShowDiagnostics: () -> Unit,
    preferences: () -> AppPreferences,
    appPreferences: AppPreferencesRepository,
    runtimeRegistry: RuntimeRegistry,
    context: Context,
    hasMicrophonePermission: () -> Boolean,
    claude: () -> com.yugahashimoto.andcode.runtime.local.ClaudeCodeUiState,
    claudeActions: ClaudeSettingsActions,
    antigravity: () -> com.yugahashimoto.andcode.runtime.local.AntigravityControllerState,
    antigravityActions: AntigravitySettingsActions,
    onRequestWakeWordPermission: () -> Unit,
) {
    composable(ROUTE_SETTINGS) {
        val settingsState by settingsViewModel.state.collectAsState()
        var showSupportSheet by remember { mutableStateOf(false) }
        var showOverlayRationale by remember { mutableStateOf(false) }
        val overlayPermissionGranted = rememberCanDrawOverlays()
        val termuxPermissionLauncher =
            rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }
        val availableUpdate by rememberAvailableUpdate(context)
        val openOverlayPermissionSettings: () -> Unit = {
            runCatching {
                context.startActivity(
                    android.content.Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:${context.packageName}"),
                    ),
                )
            }
            Unit
        }

        SettingsScreenV2(
            assistantConfigured = assistantActive(),
            notificationsEnabled = notificationsEnabled(),
            onToggleNotifications = onToggleNotifications,
            analyticsEnabled = preferences().analyticsEnabled,
            onToggleAnalytics = appPreferences::setAnalyticsEnabled,
            onOpenDrawer = onOpenDrawer,
            onOpenAssistantSettings = onOpenAssistantSettings,
            onOpenVoiceSettings = { navController.navigate(ROUTE_SETTINGS_VOICE) },
            onOpenProviderSettings = { navController.navigate(ROUTE_SETTINGS_PROVIDERS) },
            onOpenAgentSettings = { navController.navigate(ROUTE_SETTINGS_AGENTS) },
            onOpenGitHubSettings = { navController.navigate(ROUTE_SETTINGS_GITHUB) },
            availableUpdate = availableUpdate,
            onOpenUpdate = { update -> UrlLauncher.openUrl(context, update.url) },
            onOpenAdb = { navController.navigate(ADB_SETTINGS_ROUTE) },
            onOpenLocalRuntime = { navController.navigate(LOCAL_RUNTIME_MANAGEMENT_ROUTE) },
            onOpenGuestBrowser = { navController.navigate(ROUTE_GUEST_BROWSER) },
            guestBrowserAgentControlEnabled = preferences().guestBrowserAgentControlEnabled,
            onToggleGuestBrowserAgentControl = appPreferences::setGuestBrowserAgentControlEnabled,
            androidDeviceControlEnabled = preferences().androidDeviceControlEnabled,
            onToggleAndroidDeviceControl = appPreferences::setAndroidDeviceControlEnabled,
            androidApkInstallEnabled = preferences().androidApkInstallEnabled,
            onToggleAndroidApkInstall = appPreferences::setAndroidApkInstallEnabled,
            rootExecMode = preferences().rootExecMode,
            onRootExecModeChange = appPreferences::setRootExecMode,
            termuxExecMode = preferences().termuxExecMode,
            onTermuxExecModeChange = { mode ->
                updateTermuxExecMode(context, appPreferences, mode) { permission ->
                    runCatching { termuxPermissionLauncher.launch(permission) }
                }
            },
            onClearPrivilegedAuditLog = {
                (context.applicationContext as? AndCodeApplication)?.privilegedAuditLogger?.clear()
            },
            onOpenAndroidAccessibilitySettings = {
                runCatching {
                    context.startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            },
            onOpenAndroidNotificationAccessSettings = {
                runCatching {
                    context.startActivity(android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }
            },
            onOpenRemoteConnection = { navController.navigate(ROUTE_REMOTE_CONNECTION) },
            onOpenWorkspaces = { navController.navigate(ROUTE_WORKSPACES) },
            onOpenDiagnostics = onShowDiagnostics,
            onOpenSupport = { showSupportSheet = true },
            onOpenMcp = { navController.navigate(ROUTE_SETTINGS_MCP) },
            onOpenServerInfo = { navController.navigate(ROUTE_SETTINGS_SERVER_INFO) },
            onOpenLegal = { navController.navigate(ROUTE_SETTINGS_LEGAL) },
            currentTheme = preferences().theme,
            onThemeChange = { appPreferences.setTheme(it) },
            currentLanguage = preferences().language,
            onLanguageChange = { language ->
                appPreferences.setLanguage(language)
                (context as? android.app.Activity)?.recreate()
            },
            uiFontSize = preferences().uiFontSize,
            onUiFontSizeChange = { appPreferences.setUiFontSize(it) },
            codeFontSize = preferences().codeFontSize,
            onCodeFontSizeChange = { appPreferences.setCodeFontSize(it) },
            syntaxTheme = preferences().syntaxTheme,
            onSyntaxThemeChange = { appPreferences.setSyntaxTheme(it) },
            hapticsEnabled = preferences().hapticsEnabled,
            onHapticsEnabledChange = appPreferences::setHapticsEnabled,
            toolCallDetailLevel = preferences().toolCallDetailLevel,
            onToolCallDetailLevelChange = { appPreferences.setToolCallDetailLevel(it) },
            autoExpandReasoning = preferences().autoExpandReasoning,
            onAutoExpandReasoningChange = { appPreferences.setAutoExpandReasoning(it) },
            sendBehavior = preferences().sendBehavior,
            onSendBehaviorChange = { appPreferences.setSendBehavior(it) },
            enterToSend = preferences().enterToSend,
            onEnterToSendChange = { appPreferences.setEnterToSend(it) },
            floatingTodoOverlayEnabled = preferences().floatingTodoOverlayEnabled,
            onToggleFloatingTodoOverlay = { enabled ->
                if (enabled && !overlayPermissionGranted) {
                    // The system permission is asked for only from this switch, with its rationale
                    // in front of it - never on first run and never by a chat or an agent.
                    showOverlayRationale = true
                } else {
                    appPreferences.setFloatingTodoOverlayEnabled(enabled)
                }
            },
            floatingTodoOverlayPermissionGranted = overlayPermissionGranted,
            onOpenFloatingTodoOverlayPermission = openOverlayPermissionSettings,
            onOpenAgentInstructions = { navController.navigate(ROUTE_SETTINGS_AGENT_INSTRUCTIONS) },
            onOpenProjectActions = { navController.navigate(ROUTE_SETTINGS_PROJECT_ACTIONS) },
            autoArchiveStaleEnabled = preferences().autoArchiveStaleEnabled,
            onAutoArchiveStaleEnabledChange = appPreferences::setAutoArchiveStaleEnabled,
            autoArchiveStaleDays = preferences().autoArchiveStaleDays,
            onAutoArchiveStaleDaysChange = appPreferences::setAutoArchiveStaleDays,
            autoArchiveMaxSessionsEnabled = preferences().autoArchiveMaxSessionsEnabled,
            onAutoArchiveMaxSessionsEnabledChange = appPreferences::setAutoArchiveMaxSessionsEnabled,
            autoArchiveMaxSessions = preferences().autoArchiveMaxSessions,
            onAutoArchiveMaxSessionsChange = appPreferences::setAutoArchiveMaxSessions,
            compactionMode = preferences().compactionMode,
            onCompactionModeChange = appPreferences::setCompactionMode,
            compactionThresholdPercent = preferences().compactionThresholdPercent,
            onCompactionThresholdPercentChange = appPreferences::setCompactionThresholdPercent,
            wakeWordEnabled = settingsState.wakeWordEnabled,
            keepRuntimeBetweenTurns = preferences().keepRuntimeBetweenTurns,
            onKeepRuntimeBetweenTurnsChange = appPreferences::setKeepRuntimeBetweenTurns,
        )

        if (showOverlayRationale) {
            AlertDialog(
                onDismissRequest = { showOverlayRationale = false },
                title = { Text(stringResource(R.string.floating_todo_overlay_rationale_title)) },
                text = { Text(stringResource(R.string.floating_todo_overlay_rationale_body)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showOverlayRationale = false
                            appPreferences.setFloatingTodoOverlayEnabled(true)
                            openOverlayPermissionSettings()
                        },
                    ) {
                        Text(stringResource(R.string.floating_todo_overlay_rationale_action))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showOverlayRationale = false }) {
                        Text(stringResource(R.string.cancel))
                    }
                },
            )
        }

        if (showSupportSheet) {
            GitHubSupportSheetHost(
                appVersion = appVersion,
                onDismiss = { showSupportSheet = false },
            )
        }
    }

    composable(ROUTE_SETTINGS_VOICE) {
        val settingsState by settingsViewModel.state.collectAsState()
        val voiceApp = context.applicationContext as com.yugahashimoto.andcode.AndCodeApplication
        val appPreferences by voiceApp.preferences.state.collectAsState()
        val androidTtsEngines =
            remember {
                com.yugahashimoto.andcode.feature.assistant.TTSManager.availableAndroidEngines(context)
                    .map { it.packageName to it.label }
            }
        // Held for as long as the screen is: building a TTS engine is slow enough that doing it on
        // the press would put the delay between the button and the first word.
        val previewScope = rememberCoroutineScope()
        val preview = remember(previewScope) { TtsPreview(context, previewScope) }
        val previewState by preview.state.collectAsState()
        val previewSample = stringResource(R.string.tts_preview_sample)
        DisposableEffect(preview) { onDispose(preview::release) }
        // The phrase, sensitivity and model are all read when the recogniser is built, so a change
        // only takes effect once the service has been restarted with it. Which is why applying is
        // an explicit press rather than something that follows typing: restarting per keystroke
        // reloaded a 40 MB model for every character of a phrase that was not finished yet.
        val restartWakeWord = {
            if (settingsState.wakeWordEnabled) {
                val restarted =
                    com.yugahashimoto.andcode.feature.wakeword.WakeWordService.start(
                        context,
                        settingsState.wakeWordModelLanguage,
                    )
                if (!restarted) settingsViewModel.setWakeWordEnabled(false)
            }
        }
        VoiceSettingsScreen(
            ttsEnabled = settingsState.ttsEnabled,
            ttsProvider = settingsState.ttsProvider,
            ttsAndroidEngine = settingsState.ttsAndroidEngine,
            androidTtsEngines = androidTtsEngines,
            ttsSpeechRate = settingsState.ttsSpeechRate,
            ttsPitch = settingsState.ttsPitch,
            ttsPreviewState = previewState,
            ttsOpenAiApiKey = settingsState.ttsOpenAiApiKey,
            ttsOpenAiVoice = settingsState.ttsOpenAiVoice,
            ttsOpenAiModel = settingsState.ttsOpenAiModel,
            ttsElevenLabsApiKey = settingsState.ttsElevenLabsApiKey,
            ttsElevenLabsVoiceId = settingsState.ttsElevenLabsVoiceId,
            ttsElevenLabsModel = settingsState.ttsElevenLabsModel,
            ttsBargeInEnabled = settingsState.ttsBargeInEnabled,
            continuousConversation = settingsState.continuousConversation,
            readProgressAloud = appPreferences.readProgressAloud,
            onReadProgressAloudChange = { enabled ->
                voiceApp.preferences.setReadProgressAloud(enabled)
                // Pieces already queued would otherwise keep playing after the switch went off.
                if (!enabled) voiceApp.answerReader.stop()
            },
            wakeWordEnabled = settingsState.wakeWordEnabled,
            wakeWordPhrase = settingsState.wakeWordPhrase,
            wakeWordSensitivity = settingsState.wakeWordSensitivity,
            wakeWordModelLanguage = settingsState.wakeWordModelLanguage,
            wakeWordModelStates = settingsState.wakeWordModelStates,
            assistantRuntimeId = settingsState.assistantRuntimeId,
            runtimeTargets = runtimeTargets(),
            workspaces = workspaces(),
            assistantProviderId = settingsState.assistantProviderId,
            assistantModelId = settingsState.assistantModelId,
            assistantWorkspacePath = settingsState.assistantWorkspacePath.orEmpty(),
            onTtsChange = settingsViewModel::setTtsEnabled,
            onTtsProviderChange = settingsViewModel::setTtsProvider,
            onTtsAndroidEngineChange = settingsViewModel::setTtsAndroidEngine,
            onTtsSpeechRateChange = settingsViewModel::setTtsSpeechRate,
            onTtsPitchChange = settingsViewModel::setTtsPitch,
            onTtsPreview = { preview.press(settingsViewModel.ttsSettings(), previewSample) },
            onTtsOpenAiApiKeyChange = settingsViewModel::setTtsOpenAiApiKey,
            onTtsOpenAiVoiceChange = settingsViewModel::setTtsOpenAiVoice,
            onTtsOpenAiModelChange = settingsViewModel::setTtsOpenAiModel,
            onTtsElevenLabsApiKeyChange = settingsViewModel::setTtsElevenLabsApiKey,
            onTtsElevenLabsVoiceIdChange = settingsViewModel::setTtsElevenLabsVoiceId,
            onTtsElevenLabsModelChange = settingsViewModel::setTtsElevenLabsModel,
            onTtsBargeInChange = settingsViewModel::setTtsBargeInEnabled,
            onContinuousChange = settingsViewModel::setContinuousConversation,
            onWakeWordChange = { enabled ->
                if (enabled) {
                    val microphonePermission = hasMicrophonePermission()
                    if (!microphonePermission) {
                        onRequestWakeWordPermission()
                    } else if (!WakeWordSettingsPolicy.canEnable(microphonePermission, assistantActive())) {
                        android.widget.Toast.makeText(
                            context,
                            com.yugahashimoto.andcode.R.string.wake_word_requires_assistant,
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                        onOpenAssistantSettings()
                    } else if (settingsState.wakeWordModelStates[settingsState.wakeWordModelLanguage] != VoskModelState.Installed) {
                        // The model is downloaded rather than packaged, so it genuinely may not be
                        // here. Start fetching it instead of switching on a service with nothing
                        // to listen with.
                        android.widget.Toast.makeText(
                            context,
                            com.yugahashimoto.andcode.R.string.wake_word_model_required,
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                        settingsViewModel.downloadWakeWordModel(settingsState.wakeWordModelLanguage)
                    } else {
                        settingsViewModel.setWakeWordEnabled(true)
                        val started =
                            com.yugahashimoto.andcode.feature.wakeword.WakeWordService.start(
                                context,
                                settingsState.wakeWordModelLanguage,
                            )
                        if (!started) {
                            settingsViewModel.setWakeWordEnabled(false)
                            android.widget.Toast.makeText(
                                context,
                                com.yugahashimoto.andcode.R.string.wake_word_start_failed,
                                android.widget.Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                } else {
                    settingsViewModel.setWakeWordEnabled(false)
                    com.yugahashimoto.andcode.feature.wakeword.WakeWordService.stop(context)
                }
            },
            onWakeWordApply = { phrase, sensitivity ->
                settingsViewModel.setWakeWordPhrase(phrase)
                settingsViewModel.setWakeWordSensitivity(sensitivity)
                restartWakeWord()
            },
            unknownWakeWordWords = settingsViewModel::unknownWakeWordWords,
            onWakeWordModelLanguageChange = { language ->
                settingsViewModel.setWakeWordModelLanguage(language)
                restartWakeWord()
            },
            onWakeWordModelDownload = { settingsViewModel.downloadWakeWordModel(settingsState.wakeWordModelLanguage) },
            onWakeWordModelCancel = { settingsViewModel.cancelWakeWordModelDownload(settingsState.wakeWordModelLanguage) },
            onWakeWordModelRemove = {
                // Removing the model the service is listening with would leave it running against
                // files that are no longer there.
                settingsViewModel.setWakeWordEnabled(false)
                com.yugahashimoto.andcode.feature.wakeword.WakeWordService.stop(context)
                settingsViewModel.removeWakeWordModel(settingsState.wakeWordModelLanguage)
            },
            onAssistantRuntimeChange = { runtimeId ->
                settingsViewModel.setAssistantRuntimeId(runtimeId.takeIf { it.isNotBlank() })
            },
            onAssistantModelChange = { providerId, modelId ->
                settingsViewModel.setAssistantModel(providerId, modelId)
            },
            favoriteModelKeys = settingsState.favoriteModelKeys,
            onToggleFavoriteModel = settingsViewModel::toggleFavoriteModel,
            onAssistantWorkspaceChange = { path ->
                settingsViewModel.setAssistantWorkspacePath(path)
            },
            onBack = { navController.popBackStack() },
        )
    }

    composable(ROUTE_SETTINGS_AGENTS) {
        AgentSettingsScreen(
            onOpenOpenCode = { navController.navigate(ROUTE_SETTINGS_AGENT_OPENCODE) },
            onOpenClaudeCode = { navController.navigate(ROUTE_SETTINGS_AGENT_CLAUDE) },
            onOpenAntigravity = { navController.navigate(ROUTE_SETTINGS_AGENT_ANTIGRAVITY) },
            onOpenCodex = { navController.navigate(ROUTE_SETTINGS_AGENT_CODEX) },
            onBack = { navController.popBackStack() },
        )
    }

    composable(ROUTE_SETTINGS_AGENT_OPENCODE) {
        val app = context.applicationContext as com.yugahashimoto.andcode.AndCodeApplication
        val openCodeViewModel: OpenCodeAgentSettingsViewModel =
            androidx.lifecycle.viewmodel.compose.viewModel(
                key = "settings-agent-opencode",
                factory =
                    com.yugahashimoto.andcode.ui.ViewModelFactory {
                        OpenCodeAgentSettingsViewModel(
                            runtimeState = app.localRuntimeManager.state,
                            lastOperationState = app.localRuntimeManager.lastOperation,
                            updateCheckProvider = app.localRuntimeManager::checkForUpdate,
                            rollbackVersionProvider = app.localRuntimeManager::rollbackVersion,
                            freeBytesProvider = { app.filesDir.usableSpace },
                            updateAction = app.localRuntimeController::update,
                            rollbackAction = app.localRuntimeController::rollback,
                            getString = { app.getString(it) },
                            subagentModels = openCodeSubagentModels(runtimeRegistry),
                            bundledVersionProvider = { app.localRuntimeInstaller.bundledOpenCodeVersion() },
                            versionHold =
                                OpenCodeAgentSettingsViewModel.VersionHold(
                                    held = { app.settings.openCodeHoldVersion },
                                    setHeld = { app.settings.openCodeHoldVersion = it },
                                ),
                        )
                    },
            )
        val openCodeState by openCodeViewModel.state.collectAsState()
        OpenCodeAgentSettingsScreen(
            state = openCodeState,
            onCheckForUpdate = openCodeViewModel::checkForUpdate,
            onRequestUpdate = openCodeViewModel::requestUpdate,
            onDismissUpdate = openCodeViewModel::dismissUpdate,
            onConfirmUpdate = openCodeViewModel::confirmUpdate,
            onRequestRollback = openCodeViewModel::requestRollback,
            onDismissRollback = openCodeViewModel::dismissRollback,
            onConfirmRollback = openCodeViewModel::confirmRollback,
            onToggleVersionHold = openCodeViewModel::setVersionHeld,
            onOpenSetup = { navController.navigate(ROUTE_ANDROID_SETUP) },
            onOpenProviderSettings = { navController.navigate(ROUTE_SETTINGS_PROVIDERS) },
            onOpenModelVisibility = { navController.navigate(ROUTE_SETTINGS_MODEL_VISIBILITY) },
            onOpenSystemPrompt = { navController.navigate(ROUTE_SETTINGS_SYSTEM_PROMPT) },
            // Read off the Claude Code state because the presets live in one store shared by every
            // agent that can carry one - the same list and selection this row is naming.
            systemPromptLabel =
                claude().let { state ->
                    state.systemPromptPresets.firstOrNull { it.id == state.systemPromptId }
                        ?.let { preset -> systemPromptPresetLabel(preset) }
                        ?: stringResource(R.string.system_prompt_none)
                },
            onOpenMcp = { navController.navigate(ROUTE_SETTINGS_MCP) },
            onBack = { navController.popBackStack() },
            subagentModel =
                SubagentModelActions(
                    onOpen = openCodeViewModel::openSubagentModelPicker,
                    onSelect = openCodeViewModel::chooseSubagentModel,
                    onDismiss = openCodeViewModel::dismissSubagentModelPicker,
                ),
        )
    }

    composable(ROUTE_SETTINGS_MODEL_VISIBILITY) {
        val settingsState by settingsViewModel.state.collectAsState()
        androidx.compose.runtime.LaunchedEffect(Unit) { settingsViewModel.refreshProviderAuth() }
        ModelVisibilityScreen(
            providers = settingsState.availableProviders.filter { it.id in settingsState.connectedProviderIds },
            hiddenModelKeys = settingsState.hiddenModelKeys,
            onToggleModelVisibility = settingsViewModel::toggleModelVisibility,
            onSetModelsVisible = settingsViewModel::setModelsVisible,
            onBack = { navController.popBackStack() },
        )
    }

    composable(ROUTE_SETTINGS_AGENT_CLAUDE) {
        // Claude Code can lose its login behind the app's back (a refused token renewal clears it),
        // so the page asks again each time it opens instead of trusting the last answer.
        androidx.compose.runtime.LaunchedEffect(Unit) { claudeActions.onRefresh() }
        val app = context.applicationContext as com.yugahashimoto.andcode.AndCodeApplication
        val claudeState = claude()
        val claudeAccounts by app.claudeAccounts.state.collectAsState()
        // A sign-in made with the Sign in button joins the saved accounts once it is there (#877).
        // The browser sign-in finishes in the auth state; the account name is read only on the next refresh.
        androidx.compose.runtime.LaunchedEffect(claudeState.signedInAccount, claudeState.auth) { app.claudeAccounts.refresh() }
        ClaudeCodeAgentSettingsScreen(
            claude = claudeState,
            onInstall = claudeActions.onInstall,
            onUpdate = claudeActions.onUpdate,
            onSelectPermissionMode = claudeActions.onSelectPermissionMode,
            onSignIn = claudeActions.onSignIn,
            onSubmitCode = claudeActions.onSubmitCode,
            onCancelSignIn = claudeActions.onCancelSignIn,
            onSignOut = claudeActions.onSignOut,
            onOpenSystemPrompt = { navController.navigate(ROUTE_SETTINGS_SYSTEM_PROMPT) },
            onOpenMcp = { navController.navigate(ROUTE_SETTINGS_MCP_CLAUDE) },
            onOpenUrl = { url ->
                UrlLauncher.openUrl(context, url)
            },
            onBack = { navController.popBackStack() },
            importTerminalSessionsEnabled = preferences().claudeImportTerminalSessionsEnabled,
            onToggleImportTerminalSessions = appPreferences::setClaudeImportTerminalSessionsEnabled,
            modStatusLineEnabled = preferences().claudeModStatusLineEnabled,
            onToggleModStatusLine = appPreferences::setClaudeModStatusLineEnabled,
            onRemove = claudeActions.onRemove,
            accounts = claudeAccounts,
            accountActions = app.claudeAccounts.actions(),
        )
    }

    composable(ROUTE_SETTINGS_SYSTEM_PROMPT) {
        val claudeState = claude()
        SystemPromptScreen(
            presets = claudeState.systemPromptPresets,
            selectedPresetId = claudeState.systemPromptId,
            onSelect = claudeActions.onSelectSystemPrompt,
            onSave = claudeActions.onSaveSystemPromptPreset,
            onDelete = claudeActions.onDeleteSystemPromptPreset,
            onBack = { navController.popBackStack() },
        )
    }

    composable(ROUTE_SETTINGS_AGENT_INSTRUCTIONS) {
        AgentInstructionsScreen(
            savedInstructions = preferences().agentInstructions,
            onSave = appPreferences::setAgentInstructions,
            onBack = { navController.popBackStack() },
        )
    }

    composable(ROUTE_SETTINGS_PROJECT_ACTIONS) {
        ProjectActionsSettingsScreen(
            savedJson = preferences().globalProjectActions,
            onSave = appPreferences::setGlobalProjectActions,
            onBack = { navController.popBackStack() },
        )
    }

    composable(ROUTE_SETTINGS_AGENT_ANTIGRAVITY) {
        AntigravityAgentSettingsScreen(
            antigravity = antigravity(),
            onInstall = antigravityActions.onInstall,
            onUpdate = antigravityActions.onUpdate,
            onSelectPermissionMode = antigravityActions.onSelectPermissionMode,
            onSignIn = antigravityActions.onSignIn,
            onSubmitCode = antigravityActions.onSubmitCode,
            onCancelSignIn = antigravityActions.onCancelSignIn,
            onSignOut = antigravityActions.onSignOut,
            onOpenMcp = { navController.navigate(ROUTE_SETTINGS_MCP_ANTIGRAVITY) },
            onOpenUrl = { url ->
                UrlLauncher.openUrl(context, url)
            },
            onBack = { navController.popBackStack() },
            onRemove = antigravityActions.onRemove,
        )
    }

    composable(ROUTE_SETTINGS_AGENT_CODEX) {
        val app = context.applicationContext as com.yugahashimoto.andcode.AndCodeApplication
        val codex by app.codexController.state.collectAsState()
        val signInViewModel: CodexSignInViewModel =
            androidx.lifecycle.viewmodel.compose.viewModel(
                key = "settings-agent-codex-sign-in",
                factory =
                    com.yugahashimoto.andcode.ui.ViewModelFactory {
                        CodexSignInViewModel(app.codexTarget, onSignedIn = app.codexController::refresh)
                    },
            )
        val signInDialog by signInViewModel.dialog.collectAsState()
        // Re-read on open: an install can have finished, or the account been signed out, since the last look.
        androidx.compose.runtime.LaunchedEffect(Unit) { app.codexController.refresh() }
        val codexAccounts by app.codexAccounts.state.collectAsState()
        androidx.compose.runtime.LaunchedEffect(codex.signedIn) { app.codexAccounts.refresh() }
        CodexAgentSettingsScreen(
            codex = codex,
            signInDialog = signInDialog,
            signIn =
                CodexSignInActions(
                    onOpen = signInViewModel::open,
                    onSelectMethod = signInViewModel::selectMethod,
                    onApiKeyChange = signInViewModel::updateApiKey,
                    onSubmit = signInViewModel::submit,
                    onDismiss = signInViewModel::dismiss,
                    onLaunchBrowser = { url -> UrlLauncher.openUrl(context, url) },
                ),
            onInstall = app.codexController::install,
            onUpdate = app.codexController::update,
            onSignOut = app.codexController::signOut,
            onOpenMcp = { navController.navigate(ROUTE_SETTINGS_MCP_CODEX) },
            onBack = { navController.popBackStack() },
            onRemove = app.codexController::uninstall,
            accounts = codexAccounts,
            accountActions = app.codexAccounts.actions(),
        )
    }

    composable(ROUTE_SETTINGS_PROVIDERS) {
        val settingsState by settingsViewModel.state.collectAsState()
        // Re-read on open: the runtime that owns providers may have started since the last look.
        androidx.compose.runtime.LaunchedEffect(Unit) { settingsViewModel.refreshProviderAuth() }
        ProviderSettingsScreen(
            state = settingsState,
            onOpenProviderAuth = settingsViewModel::openProviderAuth,
            onSelectProviderAuthMethod = settingsViewModel::selectProviderAuthMethod,
            onProviderAuthInput = settingsViewModel::updateProviderAuthInput,
            onProviderApiKey = settingsViewModel::updateProviderApiKey,
            onSubmitProviderAuth = settingsViewModel::submitProviderAuth,
            onCompleteProviderOAuth = settingsViewModel::completeProviderOAuth,
            onDisconnectProvider = settingsViewModel::disconnectProvider,
            onLaunchOAuthBrowser = { url ->
                if (!UrlLauncher.openUrl(context, url)) {
                    settingsViewModel.reportOAuthError(context.getString(R.string.provider_auth_failed))
                }
            },
            onDismissProviderAuth = settingsViewModel::dismissProviderAuth,
            onOpenAddCustomProvider = settingsViewModel::openAddCustomProvider,
            onCustomProviderIdChange = settingsViewModel::updateCustomProviderId,
            onCustomProviderNameChange = settingsViewModel::updateCustomProviderName,
            onCustomProviderBaseUrlChange = settingsViewModel::updateCustomProviderBaseUrl,
            onCustomProviderModelsChange = settingsViewModel::updateCustomProviderModels,
            onCustomProviderApiKeyChange = settingsViewModel::updateCustomProviderApiKey,
            onFetchCustomProviderModels = settingsViewModel::fetchCustomProviderModels,
            onEditCustomProvider = settingsViewModel::openEditCustomProvider,
            onSubmitCustomProvider = settingsViewModel::submitCustomProvider,
            onDismissCustomProviderDialog = settingsViewModel::dismissCustomProviderDialog,
            onRemoveCustomProvider = settingsViewModel::removeCustomProvider,
            onBack = { navController.popBackStack() },
        )
    }

    composable(ROUTE_SETTINGS_GITHUB) {
        val settingsState by settingsViewModel.state.collectAsState()
        GitHubSettingsScreen(
            state = settingsState,
            onConnect = settingsViewModel::beginGitHubDeviceFlow,
            onDisconnect = settingsViewModel::disconnectGitHub,
            onConnectWithToken = settingsViewModel::connectGitHubWithToken,
            onOpenVerification = { url ->
                if (!UrlLauncher.openUrl(context, url)) {
                    settingsViewModel.reportOAuthError(context.getString(R.string.provider_auth_failed))
                }
            },
            onBack = { navController.popBackStack() },
        )
    }

    composable(ROUTE_SETTINGS_MCP) {
        com.yugahashimoto.andcode.feature.settings.McpScreen(
            registry = runtimeRegistry,
            agent = com.yugahashimoto.andcode.runtime.LocalAgent.OPEN_CODE,
            onOpenBrowser = { url ->
                UrlLauncher.openUrl(context, url)
            },
            onBack = { navController.popBackStack() },
        )
    }

    composable(ROUTE_SETTINGS_MCP_CLAUDE) {
        com.yugahashimoto.andcode.feature.settings.McpScreen(
            registry = runtimeRegistry,
            agent = com.yugahashimoto.andcode.runtime.LocalAgent.CLAUDE_CODE,
            onOpenBrowser = {},
            onBack = { navController.popBackStack() },
        )
    }

    composable(ROUTE_SETTINGS_MCP_ANTIGRAVITY) {
        com.yugahashimoto.andcode.feature.settings.McpScreen(
            registry = runtimeRegistry,
            agent = com.yugahashimoto.andcode.runtime.LocalAgent.ANTIGRAVITY,
            onOpenBrowser = {},
            onBack = { navController.popBackStack() },
        )
    }

    composable(ROUTE_SETTINGS_MCP_CODEX) {
        com.yugahashimoto.andcode.feature.settings.McpScreen(
            registry = runtimeRegistry,
            agent = com.yugahashimoto.andcode.runtime.LocalAgent.CODEX,
            onOpenBrowser = {},
            onBack = { navController.popBackStack() },
        )
    }

    composable(ROUTE_SETTINGS_SERVER_INFO) {
        com.yugahashimoto.andcode.feature.settings.ServerInfoScreen(
            registry = runtimeRegistry,
            onBack = { navController.popBackStack() },
        )
    }

    composable(ROUTE_SETTINGS_LEGAL) {
        com.yugahashimoto.andcode.feature.settings.LegalScreen(
            onOpenDocument = { document -> navController.navigate(settingsLegalDocumentRoute(document.name)) },
            onBack = { navController.popBackStack() },
        )
    }

    composable(SETTINGS_LEGAL_DOCUMENT_ROUTE_PATTERN) { backStackEntry ->
        val docId = backStackEntry.arguments?.getString(SETTINGS_LEGAL_DOCUMENT_ARG_ID)
        val document = com.yugahashimoto.andcode.feature.settings.LegalDocument.fromId(docId)
        if (document != null) {
            com.yugahashimoto.andcode.feature.settings.LegalDocumentScreen(
                document = document,
                onBack = { navController.popBackStack() },
            )
        }
    }
}

/** Claude Code actions the settings graph forwards to its agent screen. */
data class ClaudeSettingsActions(
    val onInstall: () -> Unit,
    val onUpdate: () -> Unit,
    val onSelectPermissionMode: (com.yugahashimoto.andcode.runtime.local.ClaudePermissionMode) -> Unit,
    val onSignIn: () -> Unit,
    val onSubmitCode: (String) -> Unit,
    val onCancelSignIn: () -> Unit,
    val onSignOut: () -> Unit,
    val onSelectSystemPrompt: (String?) -> Unit,
    val onSaveSystemPromptPreset: (name: String, prompt: String, id: String?) -> Unit,
    val onDeleteSystemPromptPreset: (String) -> Unit,
    /** Re-reads install and sign-in state; run when the page opens. */
    val onRefresh: () -> Unit = {},
    /** Removes Claude Code from the device. */
    val onRemove: () -> Unit = {},
)

/** Antigravity actions the settings graph forwards to its agent screen. */
data class AntigravitySettingsActions(
    val onInstall: () -> Unit,
    val onUpdate: () -> Unit,
    val onSelectPermissionMode: (com.yugahashimoto.andcode.runtime.local.AntigravityPermissionMode) -> Unit,
    val onSignIn: () -> Unit,
    val onSubmitCode: (String) -> Unit,
    val onCancelSignIn: () -> Unit,
    val onSignOut: () -> Unit,
    /** Removes Antigravity and its Linux environment from the device. */
    val onRemove: () -> Unit = {},
)

private fun com.yugahashimoto.andcode.runtime.local.AgentAccounts.actions() =
    com.yugahashimoto.andcode.feature.settings.AgentAccountActions(
        onAdd = this::addAnother,
        onSwitch = this::switchTo,
        onRemove = this::remove,
    )

private fun updateTermuxExecMode(
    context: Context,
    appPreferences: AppPreferencesRepository,
    mode: String,
    requestPermission: (String) -> Unit,
) {
    appPreferences.setTermuxExecMode(mode)
    if (mode != "disabled") {
        val status = AndroidTermuxStatusProvider(context).inspect()
        if (status.installed && !status.runCommandPermissionGranted) {
            requestPermission(TermuxConstantsContract.PERMISSION_RUN_COMMAND)
        }
    }
}

/** A newer release than this build, in the builds that look for one (#928), or null. */
@Composable
private fun rememberAvailableUpdate(context: Context): State<AppUpdate?> =
    produceState<AppUpdate?>(null) {
        if (BuildConfig.CHECKS_FOR_APP_UPDATES) value = AppUpdateCheck(context, BuildConfig.VERSION_NAME).available()
    }
