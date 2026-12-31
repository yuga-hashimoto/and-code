package com.yugahashimoto.andcode.ui.navigation

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.feature.browser.GuestBrowserScreen
import com.yugahashimoto.andcode.feature.workspace.AdbSettingsScreen
import com.yugahashimoto.andcode.feature.workspace.AdbSettingsViewModel
import com.yugahashimoto.andcode.feature.workspace.AndroidCodeViewerMessages
import com.yugahashimoto.andcode.feature.workspace.CodeViewerScreen
import com.yugahashimoto.andcode.feature.workspace.CodeViewerViewModel
import com.yugahashimoto.andcode.feature.workspace.CodexHooksScreen
import com.yugahashimoto.andcode.feature.workspace.DevelopmentToolGroupActions
import com.yugahashimoto.andcode.feature.workspace.ExplorerArchiveActions
import com.yugahashimoto.andcode.feature.workspace.ExplorerFileActions
import com.yugahashimoto.andcode.feature.workspace.GitPanelActions
import com.yugahashimoto.andcode.feature.workspace.LocalRuntimeManagementScreen
import com.yugahashimoto.andcode.feature.workspace.LocalRuntimeManagementViewModel
import com.yugahashimoto.andcode.feature.workspace.RemoteConnectionScreen
import com.yugahashimoto.andcode.feature.workspace.TerminalScreen
import com.yugahashimoto.andcode.feature.workspace.TerminalViewModel
import com.yugahashimoto.andcode.feature.workspace.WorkspaceExplorerScreen
import com.yugahashimoto.andcode.feature.workspace.WorkspaceExplorerViewModel
import com.yugahashimoto.andcode.feature.workspace.WorkspaceViewModel
import com.yugahashimoto.andcode.feature.workspace.WorkspacesScreen
import com.yugahashimoto.andcode.feature.workspace.isOpenable
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.runtime.local.CodexTarget
import com.yugahashimoto.andcode.ui.ViewModelFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun NavGraphBuilder.workspaceNavGraph(
    navController: NavController,
    workspaceViewModel: WorkspaceViewModel,
    // Getters, not values: NavHost remembers the destination lambdas, so a value read here is the
    // one that existed when the graph was built. That is how the explorer came to be unreachable —
    // the workspace the user had just tapped still read as null and the screen popped straight back.
    selectedWorkspace: () -> WorkspaceRef?,
    onSelectWorkspace: (WorkspaceRef?) -> Unit,
    selectedRuntime: () -> RuntimeTarget?,
    app: AndCodeApplication,
    onImportFolder: () -> Unit,
    onShowCloneDialog: () -> Unit,
    completeOnboardingAndGoToChat: () -> Unit,
) {
    composable(ROUTE_REMOTE_CONNECTION) {
        RemoteConnectionScreen(
            onTestConnection = workspaceViewModel::testConnection,
            // Saving here is the user pressing "connect", so the PC becomes the active runtime even
            // when an Android-local runtime is already set up and selected.
            onSaveConnection = { form -> workspaceViewModel.saveConnection(form, activate = true) },
            onBack = { navController.popBackStack() },
            onConnected = completeOnboardingAndGoToChat,
        )
    }

    composable(ROUTE_WORKSPACES) {
        // Collected here rather than passed in: NavHost remembers the graph, so a state value
        // handed to this builder would stay frozen at whatever it was on first composition and
        // every later update — runtime installs, health checks — would never reach the screen.
        val workspaceState by workspaceViewModel.state.collectAsState()
        WorkspacesScreen(
            state = workspaceState,
            onSelectRuntime = workspaceViewModel::selectRuntime,
            // This screen edits the connection list and has its own per-target "select" action, so
            // saving must not move the running target under the user.
            onSaveConnection = { form -> workspaceViewModel.saveConnection(form, activate = false) },
            onDeleteConnection = workspaceViewModel::deleteConnection,
            onTestConnection = workspaceViewModel::testConnection,
            onRefresh = workspaceViewModel::refresh,
            onOpenWorkspace = { workspace ->
                onSelectWorkspace(workspace)
                navController.navigate(WORKSPACE_DETAIL_ROUTE)
            },
            onImportFolder = onImportFolder,
            onCloneGithub = onShowCloneDialog,
            onChooseFolder = workspaceViewModel::openFolderPicker,
            onBrowseFolderInto = workspaceViewModel::browseFolderInto,
            onBrowseFolderUp = workspaceViewModel::browseFolderUp,
            onConfirmFolder = { workspaceViewModel.confirmFolderPicker() },
            onDismissFolderPicker = workspaceViewModel::dismissFolderPicker,
            onDeviceStorageAccessChanged = workspaceViewModel::onDeviceStorageAccessChanged,
            onRemoveProject = workspaceViewModel::removeProject,
            onDeleteProjectFiles = workspaceViewModel::deleteProjectFiles,
            onDismissDeleteFailure = workspaceViewModel::dismissDeleteFailure,
            onCreateProject = workspaceViewModel::createProject,
            onBack = { navController.popBackStack() },
        )
    }

    composable(ADB_SETTINGS_ROUTE) {
        val adbViewModel: AdbSettingsViewModel =
            viewModel(
                factory =
                    ViewModelFactory {
                        AdbSettingsViewModel(
                            getString = { app.getString(it) },
                            adbState = app.adbConnectionManager.state,
                            adbPairAction = app.adbConnectionManager::pair,
                            adbConnectAction = app.adbConnectionManager::connect,
                            adbDisconnectAction = app.adbConnectionManager::disconnect,
                            adbRefreshConnection = app.adbConnectionManager::refreshExistingConnection,
                            adbStartDiscovery = app.adbConnectionManager::startDiscovery,
                            adbStopDiscovery = app.adbConnectionManager::stopDiscovery,
                        )
                    },
            )
        val adbState by adbViewModel.state.collectAsState()
        LaunchedEffect(adbViewModel) {
            app.appForeground.foreground.collect { visible ->
                if (visible) adbViewModel.refresh()
            }
        }
        AdbSettingsScreen(
            state = adbState,
            onBack = { navController.popBackStack() },
            onRefresh = adbViewModel::refresh,
            onShowAdbPairDialog = adbViewModel::showAdbPairDialog,
            onDismissAdbPairDialog = adbViewModel::dismissAdbPairDialog,
            onAdbPair = adbViewModel::adbPair,
            onAdbConnect = adbViewModel::adbConnect,
            onAdbDisconnect = adbViewModel::adbDisconnect,
        )
    }

    composable(LOCAL_RUNTIME_MANAGEMENT_ROUTE) {
        val managementViewModel: LocalRuntimeManagementViewModel =
            viewModel(
                key = "local-runtime-management",
                factory =
                    ViewModelFactory {
                        LocalRuntimeManagementViewModel(
                            runtimeState = app.localRuntimeManager.state,
                            lastOperationState = app.localRuntimeManager.lastOperation,
                            diagnosticsProvider = { force, onProgress ->
                                withContext(Dispatchers.IO) {
                                    app.localRuntimeDiagnosticsCollector.collectForScreen(force, onProgress)
                                }
                            },
                            repairAction = app.localRuntimeController::reinstall,
                            applyToolGroupsAction = { toInstall, excludedOnRebuild ->
                                app.localRuntimeManager.setExcludedToolGroupsOnRebuild(excludedOnRebuild)
                                toInstall.isEmpty() || app.localRuntimeController.installDevelopmentToolGroups(toInstall)
                            },
                            environmentStateProvider = app.localRuntimeManager::environmentState,
                            deleteAction = app.localRuntimeController::delete,
                            getString = { app.getString(it) },
                        )
                    },
            )
        val managementState by managementViewModel.state.collectAsState()
        LaunchedEffect(managementState.deleteCompleted) {
            if (managementState.deleteCompleted) {
                managementViewModel.consumeDeleteCompleted()
                workspaceViewModel.refresh()
                navController.popBackStack()
            }
        }
        val toolGroupActions =
            remember(managementViewModel) {
                DevelopmentToolGroupActions(
                    onToggleGroup = managementViewModel::toggleToolGroup,
                    onToggleInstallForAntigravity = managementViewModel::toggleInstallForAntigravity,
                    onApply = managementViewModel::applyToolGroups,
                )
            }
        LocalRuntimeManagementScreen(
            state = managementState,
            onBack = { navController.popBackStack() },
            onRefresh = managementViewModel::refresh,
            onRepair = managementViewModel::repair,
            toolGroupActions = toolGroupActions,
            onRequestDelete = managementViewModel::requestDelete,
            onDismissDelete = managementViewModel::dismissDelete,
            onConfirmDelete = managementViewModel::confirmDelete,
        )
    }

    composable(WORKSPACE_DETAIL_ROUTE) {
        val workspace = selectedWorkspace()
        val runtime = selectedRuntime()
        if (workspace == null || runtime == null) {
            LaunchedEffect(Unit) { navController.popBackStack() }
        } else {
            val explorerViewModel: WorkspaceExplorerViewModel =
                viewModel(
                    key = "workspace-explorer-${runtime.id}-${workspace.id}",
                    factory =
                        ViewModelFactory {
                            // Share, save and delete need the file on this device, which is exactly what
                            // lets a runtime edit files; a remote OpenCode server offers none of them.
                            // Git runs in the same on-device sandbox, so pull, push and branches go with it.
                            WorkspaceExplorerViewModel(
                                runtime,
                                workspace,
                                fileActions = runtime.capabilities.fileEditing,
                                gitRunner =
                                    if (runtime.capabilities.fileEditing) {
                                        { script, directory -> app.projectActionRunner.run(script, directory) }
                                    } else {
                                        null
                                    },
                            )
                        },
                )
            val explorerState by explorerViewModel.state.collectAsState()
            val fileActions =
                remember(explorerViewModel) {
                    ExplorerFileActions(localFile = explorerViewModel::localFile, delete = explorerViewModel::delete)
                }
            val contentResolver = LocalContext.current.applicationContext.contentResolver
            val archiveActions =
                remember(explorerViewModel) {
                    ExplorerArchiveActions(
                        export = { directory, uri ->
                            explorerViewModel.exportZip(directory) { contentResolver.openOutputStream(uri, "wt") }
                        },
                        import = { directory, name, uri ->
                            explorerViewModel.importZip(directory, name) { contentResolver.openInputStream(uri) }
                        },
                        dismissStatus = explorerViewModel::dismissArchiveStatus,
                    )
                }
            WorkspaceExplorerScreen(
                state = explorerState,
                onBack = { navController.popBackStack() },
                onRefresh = explorerViewModel::refresh,
                onOpenNode = { node ->
                    if (node.type == "directory") {
                        explorerViewModel.open(node)
                    } else {
                        // node.path is relative to the directory currently being browsed
                        // (explorerState.currentPath), not to the fixed workspace.path - the
                        // explorer can now navigate outside the original workspace root.
                        navController.navigate(codeViewerRoute(runtime.id, explorerState.currentPath, node.path))
                    }
                },
                onNavigateUp = explorerViewModel::navigateUp,
                onSearch = explorerViewModel::search,
                onRefreshChanges = explorerViewModel::refreshChanges,
                branches = explorerState.branches,
                onSwitchBranch = explorerViewModel::switchBranch,
                onCreateBranch = explorerViewModel::createBranch,
                onOpenTerminal = { navController.navigate(terminalRoute(workspace.path)) },
                onOpenCodexHooks =
                    if (runtime is CodexTarget) {
                        { navController.navigate(CodexHooksRoute.forDirectory(workspace.path)) }
                    } else {
                        null
                    },
                onOpenChange = { change ->
                    if (change.isOpenable()) {
                        navController.navigate(codeViewerRoute(runtime.id, workspace.path, change.displayPath))
                    }
                },
                fileActions = fileActions.takeIf { explorerState.fileActions },
                archiveActions = archiveActions.takeIf { explorerState.fileActions },
                gitActions =
                    remember(explorerViewModel) {
                        GitPanelActions(
                            pull = explorerViewModel::pull,
                            push = explorerViewModel::push,
                            dismissResult = explorerViewModel::dismissGitResult,
                        )
                    },
            )
        }
    }

    composable(CodexHooksRoute.PATTERN) { backStack ->
        val directory = backStack.arguments?.getString(CodexHooksRoute.DIRECTORY)?.let(::decodeRouteArg)
        if (directory != null) {
            CodexHooksScreen(
                directory = directory,
                loadHooks = app.codexRuntime::listHooks,
                onBack = { navController.popBackStack() },
                onOpenTerminal = { navController.navigate(terminalRoute(directory)) },
            )
        }
    }

    composable(TERMINAL_ROUTE_PATTERN) { backStack ->
        val directory = backStack.arguments?.getString(TERMINAL_ARG_DIRECTORY)?.let { decodeRouteArg(it) }
        val command =
            consumeTerminalCommand(
                backStack.savedStateHandle,
                backStack.arguments?.getString(TERMINAL_ARG_COMMAND)?.let { decodeRouteArg(it) },
            )
        // Scoped to this back stack entry: each terminal screen has its own shell, and it is ended
        // when the entry is popped.
        val terminalViewModel: TerminalViewModel =
            viewModel(
                key = "terminal",
                factory =
                    ViewModelFactory {
                        TerminalViewModel(app.terminalSessions, app.runtimeWork, directory, initialCommand = command)
                    },
            )
        val terminalState by terminalViewModel.state.collectAsState()
        TerminalScreen(
            state = terminalState,
            onOpen = terminalViewModel::open,
            onInputChange = terminalViewModel::updateInput,
            onSubmit = terminalViewModel::submit,
            onKey = terminalViewModel::sendKey,
            onPaste = terminalViewModel::paste,
            onRestart = terminalViewModel::restart,
            onClear = terminalViewModel::clear,
            onOpenServer = { url -> navController.navigate(guestBrowserRoute(url)) },
        )
    }

    composable(GUEST_BROWSER_ROUTE_PATTERN) { backStack ->
        val requestedUrl = backStack.arguments?.getString(GUEST_BROWSER_ARG_URL)?.let { decodeRouteArg(it) }
        val preferences by app.preferences.state.collectAsState()
        // Opened from Settings without a URL, the screen resumes the page the user was last on;
        // before any page has been visited there is none to guess at, because the runtime's HTTP
        // servers (opencode serve included) are APIs, not UIs, and the local one now requires basic
        // auth. In that case the URL bar stays empty for the user to fill in instead of loading a 401.
        GuestBrowserScreen(
            initialUrl = requestedUrl.orEmpty(),
            agentControlEnabled = preferences.guestBrowserAgentControlEnabled,
            onEnableAgentControl = { app.preferences.setGuestBrowserAgentControlEnabled(true) },
            onBack = { navController.popBackStack() },
        )
    }

    composable(CODE_VIEWER_ROUTE_PATTERN) { backStack ->
        val arguments =
            runCatching {
                Triple(
                    decodeRouteArg(requireNotNull(backStack.arguments?.getString("runtimeId"))),
                    decodeRouteArg(requireNotNull(backStack.arguments?.getString("workspacePath"))),
                    decodeRouteArg(requireNotNull(backStack.arguments?.getString("filePath"))),
                )
            }.getOrNull()
        val runtime = arguments?.first?.let { app.runtimeRegistry.target(it) }
        if (arguments == null || runtime == null) {
            LaunchedEffect(Unit) { navController.popBackStack() }
        } else {
            val viewerViewModel: CodeViewerViewModel =
                viewModel(
                    key = "code-viewer-${backStack.id}",
                    factory =
                        ViewModelFactory {
                            CodeViewerViewModel(
                                backend = runtime,
                                workspacePath = arguments.second,
                                filePath = arguments.third,
                                // Only a runtime whose workspace is a folder on this device can write a file; a
                                // remote OpenCode server has no write endpoint, so its viewer stays read-only.
                                // The selected workspace, not the folder being browsed, bounds what is editable.
                                editableRoot = if (runtime.capabilities.fileEditing) selectedWorkspace()?.path else null,
                                messages = AndroidCodeViewerMessages(app),
                            )
                        },
                )
            val viewerState by viewerViewModel.state.collectAsState()
            val preferences by app.preferences.state.collectAsState()
            CodeViewerScreen(
                state = viewerState,
                syntaxThemeKey = preferences.syntaxTheme,
                onBack = { navController.popBackStack() },
                onStartEditing = viewerViewModel::startEditing,
                onDraftChange = viewerViewModel::updateDraft,
                onSave = viewerViewModel::save,
                onStopEditing = viewerViewModel::stopEditing,
            )
        }
    }
}
