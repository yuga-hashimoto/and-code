package com.yugahashimoto.andcode.feature.chat

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PendingActions
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeCommand
import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.core.api.OpenCodeSkill
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.core.api.RunRetry
import com.yugahashimoto.andcode.core.api.defaultAgentName
import com.yugahashimoto.andcode.core.api.selectablePrimaryAgents
import com.yugahashimoto.andcode.core.diagnostics.StallDiagnosis
import com.yugahashimoto.andcode.core.diagnostics.StallReason
import com.yugahashimoto.andcode.core.diagnostics.explain
import com.yugahashimoto.andcode.core.diagnostics.supportingDetail
import com.yugahashimoto.andcode.feature.assistant.SpeechTranscriptAccumulator
import com.yugahashimoto.andcode.feature.browser.PreviewTarget
import com.yugahashimoto.andcode.feature.browser.PreviewUiState
import com.yugahashimoto.andcode.feature.workspace.GitHubAutoAttachChips
import com.yugahashimoto.andcode.feature.workspace.GitHubReference
import com.yugahashimoto.andcode.feature.workspace.WorkspaceFolders
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.SubscriptionRateLimit
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.runtime.local.AntigravityPermissionMode
import com.yugahashimoto.andcode.runtime.local.ClaudePermissionMode
import com.yugahashimoto.andcode.runtime.local.SystemPromptPreset
import com.yugahashimoto.andcode.ui.components.HapticEvent
import com.yugahashimoto.andcode.ui.components.StatusChip
import com.yugahashimoto.andcode.ui.components.VolumeMeter
import com.yugahashimoto.andcode.ui.components.rememberHaptics
import com.yugahashimoto.andcode.ui.components.systemPromptPresetLabel
import com.yugahashimoto.andcode.ui.theme.AndCodeTheme
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/** What the long-press action sheet offers for one message: its id, its text to copy, and whether "Edit & resend" applies. */
private data class MessageActionTarget(
    val id: String,
    val text: String,
    val canEdit: Boolean,
)

private const val DRAFT_SAVE_DEBOUNCE_MS = 400L

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ChatHomeScreen(
    state: ChatUiState,
    providers: List<OpenCodeProvider>,
    agents: List<OpenCodeAgent>,
    selectedProviderId: String?,
    selectedModelId: String?,
    selectedAgentId: String?,
    runtimeTargets: List<RuntimeTarget>,
    selectedRuntimeId: String?,
    onSelectRuntime: (String) -> Unit,
    onSelectModel: (String, String) -> Unit,
    onSelectAgent: (String) -> Unit,
    /** Asks the runtime for its agents again; the mode chip calls it when its list is empty. */
    onRefreshAgents: () -> Unit = {},
    agentsLoading: Boolean = false,
    selectedVariant: String? = null,
    onSelectVariant: (String?) -> Unit = {},
    /**
     * Turns Codex's fast service tier on or off. The chip for it shows only while
     * [ChatUiState.fastModeAvailable], i.e. for a Codex model that lists the tier.
     */
    onToggleFastMode: (Boolean) -> Unit = {},
    attachments: List<PromptAttachment> = emptyList(),
    onAttach: () -> Unit = {},
    onRemoveAttachment: (Int) -> Unit = {},
    favoriteModelKeys: Set<String> = emptySet(),
    recentModelKeys: List<String> = emptyList(),
    hiddenModelKeys: Set<String> = emptySet(),
    onToggleFavorite: (String, String) -> Unit = { _, _ -> },
    /** Non-null only for runtimes that decide tool permissions per session, i.e. Claude Code. */
    claudePermissionMode: ClaudePermissionMode? = null,
    onSelectClaudePermissionMode: (ClaudePermissionMode) -> Unit = {},
    /**
     * System-prompt presets to switch between, empty for runtimes that cannot carry one.
     *
     * Switching is a per-task choice - Coding for one turn, Debug for the next - so it belongs on
     * the composer next to the thinking chip rather than only in settings.
     */
    systemPromptPresets: List<SystemPromptPreset> = emptyList(),
    selectedSystemPromptId: String? = null,
    onSelectSystemPrompt: (String?) -> Unit = {},
    /** The same, for Antigravity: non-null only while that runtime is the selected one. */
    antigravityPermissionMode: AntigravityPermissionMode? = null,
    onSelectAntigravityPermissionMode: (AntigravityPermissionMode) -> Unit = {},
    /**
     * Called once the model and runtime sheet closes.
     *
     * Switching runtime and picking a model happen in the same sheet, so anything that reacts to a
     * switch has to wait for the sheet to close or it acts on a half-made choice.
     */
    onModelPickerClosed: () -> Unit = {},
    onSelectQuestionAnswer: (String, Int, String) -> Unit,
    onSubmitQuestion: (String) -> Unit,
    onCancelQuestion: (String) -> Unit = {},
    onDismissQuestion: (String) -> Unit = {},
    onDismissTodoBar: (String) -> Unit = {},
    /** Hides one pull request badge above the composer, by its ref key. */
    onDismissPullRequest: (String) -> Unit = {},
    autoAcceptPermissions: Boolean = false,
    /** False for a runtime that never raises permission prompts, so the auto-accept chip is hidden. */
    supportsPermissions: Boolean = true,
    onToggleAutoAccept: (Boolean) -> Unit = {},
    sendBehavior: String = "interrupt",
    /**
     * True for a runtime that always queues a send behind a running turn instead of interrupting it
     * (Antigravity), so the composer offers send-while-running the same way the "queue" setting
     * does rather than hiding the send action behind the stop button.
     */
    forcesQueue: Boolean = false,
    enterToSend: Boolean = false,
    /** Whether reasoning/thinking cards should start expanded when the activity sheet opens. */
    autoExpandReasoning: Boolean = false,
    onSendMessage: (String) -> Unit,
    /** False for a runtime that cannot delete a message server-side, so "Edit & resend" is hidden. */
    canEditMessages: Boolean = false,
    /** Removes the last user message (and its reply) and hands its text back via [state]'s edit draft. */
    onEditLastMessage: () -> Unit = {},
    onEditDraftConsumed: () -> Unit = {},
    onPermission: (String, PermissionResponse, Boolean) -> Unit,
    onAbort: () -> Unit,
    /** Probes the quiet run again now, rather than waiting for the next scheduled check. */
    onRecheckStall: () -> Unit = {},
    onMic: () -> Unit,
    onNewChat: () -> Unit,
    onOpenLocalSetup: () -> Unit,
    onOpenRemoteSetup: () -> Unit,
    onRefreshCatalog: () -> Unit = {},
    onOpenProviderSettings: (() -> Unit)? = null,
    onOpenDrawer: () -> Unit,
    subagents: List<SubagentInfo> = emptyList(),
    onSubagentClick: (String) -> Unit = {},
    onReturnToParentSession: () -> Unit = {},
    githubRefs: List<GitHubReference> = emptyList(),
    onOpenUrl: (String) -> Unit = {},
    /** Where the preview is: gone, the full card, or collapsed to a floating button. */
    previewState: PreviewUiState = PreviewUiState.None,
    /** Reopenable targets: the last one, a detected static site, and loopback links in the chat. */
    previewTargets: List<PreviewTarget> = emptyList(),
    /** False while backgrounded, so the preview pauses and stops reloading. */
    isForeground: Boolean = true,
    /** Host-side workspace directory watched for live reload; null on remote runtimes. */
    previewWorkspaceDir: File? = null,
    /** The user's opt-in for the agent driving the browser; off means the preview is view-only. */
    agentControlEnabled: Boolean = false,
    onEnableAgentControl: (() -> Unit)? = null,
    onPreviewRequested: (PreviewTarget) -> Unit = {},
    onPreviewMinimize: () -> Unit = {},
    onPreviewRestore: () -> Unit = {},
    onExpandPreview: (PreviewTarget) -> Unit = {},
    onClosePreview: () -> Unit = {},
    sessionTools: SessionToolsUiState = SessionToolsUiState(),
    sessionToolsActions: SessionToolsActions = SessionToolsActions(),
    onImageAttachment: (Bitmap) -> Unit = {},
    /** Fetches and opens the diff dialog for a tapped [ChatPart.Patch] card. */
    onOpenPatchDiff: (ChatPart.Patch) -> Unit = {},
    onDismissPatchDiff: () -> Unit = {},
    /** Reads the unsent text kept for a session, for restoring after the app was closed. */
    onLoadDraft: (String) -> String? = { null },
    /** Keeps the composer's unsent text for a session; blank text clears it. */
    onSaveDraft: (String, String) -> Unit = { _, _ -> },
    /** Subscription quota snapshot for the selected runtime, or null when unknown/unsupported. */
    rateLimit: SubscriptionRateLimit? = null,
    supportsRateLimits: Boolean = false,
    canRefreshRateLimits: Boolean = false,
    rateLimitsRefreshing: Boolean = false,
    onRefreshRateLimits: () -> Unit = {},
    workspaces: List<WorkspaceRef> = emptyList(),
    onSelectWorkspace: (String) -> Unit = {},
) {
    // Saved state, not plain remember: the Activity is recreated on rotation and other
    // configuration changes, and a remembered field would come back empty. The TextFieldValue
    // saver also keeps the cursor and selection, not just the string (issue #355).
    var inputValue by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(""))
    }
    val input = inputValue.text
    val listState = rememberLazyListState()
    var showModelPicker by remember { mutableStateOf(false) }
    var showRateLimitSheet by remember { mutableStateOf(false) }
    val errorKind = classifyChatError(state.error)
    val runtimeNotReady = errorKind == ChatErrorKind.RUNTIME_NOT_READY && state.messages.isEmpty()
    val isAtBottom = remember { mutableStateOf(true) }
    var showActionSheet by remember { mutableStateOf<MessageActionTarget?>(null) }
    var activityGroupId by remember { mutableStateOf<String?>(null) }
    var selectedImage by remember { mutableStateOf<ChatImageSource?>(null) }
    var legacyDownload by remember { mutableStateOf<ChatImageSource?>(null) }
    val timelineEntries = remember(state.messages) { groupConversationTimeline(state.messages) }
    val clipboardManager = LocalClipboardManager.current
    val haptics = rememberHaptics()
    val coroutineScope = rememberCoroutineScope()
    var showSlashCommands by remember { mutableStateOf(false) }
    var showSidePanel by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val imageSaveLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/*")) { uri ->
            val source = legacyDownload
            legacyDownload = null
            if (uri != null && source != null) {
                coroutineScope.launch {
                    val saved = saveChatImageToUri(context, source, uri)
                    android.widget.Toast.makeText(
                        context,
                        if (saved) R.string.image_saved else R.string.image_save_failed,
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }

    val cameraLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.TakePicturePreview(),
        ) { bitmap ->
            if (bitmap != null) {
                onImageAttachment(bitmap)
            }
        }
    val cameraPermissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (granted) {
                cameraLauncher.launch(null)
            }
        }
    val showAttachFailure = {
        android.widget.Toast.makeText(
            context,
            R.string.attachment_load_failed,
            android.widget.Toast.LENGTH_SHORT,
        ).show()
    }
    val attachImageUris: suspend (List<Uri>) -> Unit = { uris ->
        uris.forEach { uri ->
            val bitmap = decodeImageUri(context, uri)
            if (bitmap != null) onImageAttachment(bitmap) else showAttachFailure()
        }
    }
    val galleryLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.PickMultipleVisualMedia(),
        ) { uris -> coroutineScope.launch { attachImageUris(uris) } }

    LaunchedEffect(listState) {
        snapshotFlow {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            val totalItems = info.totalItemsCount
            totalItems == 0 || lastVisible >= totalItems - 1
        }.collect { atBottom -> isAtBottom.value = atBottom }
    }

    LaunchedEffect(timelineEntries.size, state.permissions.size, state.pendingQuestions.size) {
        val totalItems = timelineEntries.size + state.permissions.size + state.pendingQuestions.size
        if (totalItems > 0 && isAtBottom.value) listState.animateScrollToItem(totalItems - 1)
    }

    // Dictation adds to what is already in the box (typed, or dictated before the microphone was
    // stopped and started again) instead of replacing it. The base is saveable and captured only
    // when dictation starts: leaving the screen and coming back must not take the transcript it
    // already wrote into the field as the base and append the same speech again.
    val dictating = state.isListening || state.isSpeechProcessing
    var textBeforeDictation by rememberSaveable { mutableStateOf("") }
    var dictationCaptured by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(dictating, state.partialText) {
        val capture =
            DictationComposerState(textBeforeDictation, dictationCaptured)
                .afterDictationChanged(dictating, inputValue.text)
        textBeforeDictation = capture.textBeforeDictation
        dictationCaptured = capture.captured
        if (dictating && state.partialText.isNotBlank()) {
            val text = SpeechTranscriptAccumulator.joinSpeech(capture.textBeforeDictation, state.partialText)
            inputValue = TextFieldValue(text, TextRange(text.length))
        }
    }

    // Keeps the unsent text beyond this composition: the saved state above survives rotation and
    // the system reclaiming the process, while the stored draft also survives the user closing the
    // app and gives each chat its own text. A draft restored on first show only fills an empty
    // field, so it never overwrites what is being typed or text carried over from before a
    // configuration change; moving to another chat swaps the field for that chat's draft instead
    // of leaking the previous chat's text into it. A chat without a session yet has nothing to
    // key a draft on and relies on the saved state alone.
    val draftSessionId = state.sessionId
    var lastDraftSessionId by remember { mutableStateOf(draftSessionId) }
    LaunchedEffect(draftSessionId) {
        val switched =
            lastDraftSessionId != null && draftSessionId != null && lastDraftSessionId != draftSessionId
        lastDraftSessionId = draftSessionId
        if (draftSessionId != null && (switched || inputValue.text.isEmpty())) {
            val draft = onLoadDraft(draftSessionId)?.takeIf { it.isNotEmpty() }.orEmpty()
            if (switched || draft.isNotEmpty()) {
                inputValue = TextFieldValue(draft, TextRange(draft.length))
            }
        }
    }
    LaunchedEffect(draftSessionId, input) {
        if (draftSessionId != null) {
            // Debounced so a burst of typing is one write; sending clears the stored draft itself.
            delay(DRAFT_SAVE_DEBOUNCE_MS)
            onSaveDraft(draftSessionId, input)
        }
    }

    // One-shot handoff from ChatViewModel.editLastUserMessage: it drops the message (and its
    // reply) from the transcript optimistically and deletes them server-side in the background,
    // handing its text back here so the composer opens on it ready to correct and resend rather
    // than the user having to retype it.
    LaunchedEffect(state.editDraft) {
        state.editDraft?.let { draft ->
            inputValue = TextFieldValue(draft, TextRange(draft.length))
            onEditDraftConsumed()
        }
    }

    // A subagent session is a detour, not a destination: the system back gesture returns to the
    // main agent instead of leaving the chat, matching the in-chat return banner.
    BackHandler(enabled = state.parentSession != null) { onReturnToParentSession() }
    BackHandler(enabled = showSidePanel) { showSidePanel = false }
    LaunchedEffect(showSidePanel) {
        if (showSidePanel) sessionToolsActions.onRefreshPreviewAvailability()
    }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .pointerInput(showSidePanel) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val onRightEdge = down.position.x > size.width - 80f || showSidePanel
                        if (!onRightEdge) return@awaitEachGesture
                        awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ ->
                            change.consume()
                        } ?: return@awaitEachGesture
                        var offset = 0f
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            val dragAmount = change.positionChange().x
                            if (dragAmount == 0f) continue
                            change.consume()
                            offset += dragAmount
                            if (offset < -100f) {
                                showSidePanel = true
                                break
                            }
                            if (offset > 100f && showSidePanel) {
                                showSidePanel = false
                                break
                            }
                        }
                    }
                },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background),
        ) {
            val projectLabel =
                remember(state.sessionId, state.sessionDirectory, state.selectedWorkspacePath, workspaces) {
                    resolveChatProjectLabel(state, workspaces)
                }
            val canSwitchProject = state.sessionId == null && workspaces.size > 1
            CenterAlignedTopAppBar(
                title = {
                    ChatTopBarTitle(
                        title = state.sessionTitle.ifBlank { stringResource(R.string.chat_home_title) },
                        projectLabel = projectLabel,
                        workspaces = workspaces,
                        selectedWorkspacePath = state.selectedWorkspacePath,
                        canSwitchProject = canSwitchProject,
                        onSelectWorkspace = onSelectWorkspace,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onOpenDrawer) {
                        Icon(Icons.Default.Menu, contentDescription = stringResource(R.string.menu_description))
                    }
                },
                actions = {
                    IconButton(onClick = { showSidePanel = true }) {
                        Icon(Icons.Default.Tune, contentDescription = stringResource(R.string.side_panel_tools_title))
                    }
                    IconButton(onClick = onNewChat) {
                        Icon(Icons.Default.Add, contentDescription = stringResource(R.string.new_chat))
                    }
                },
                colors =
                    TopAppBarDefaults.centerAlignedTopAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                        navigationIconContentColor = MaterialTheme.colorScheme.onBackground,
                        actionIconContentColor = MaterialTheme.colorScheme.onBackground,
                    ),
            )

            state.parentSession?.let { parent ->
                SubagentSessionBanner(
                    parentTitle = parent.title,
                    onReturn = onReturnToParentSession,
                )
            }

            val showsWelcome = !state.isLoadingHistory && !runtimeNotReady && showsChatWelcome(state)
            // The transcript is gone while the welcome shows, so its scroll position no longer
            // updates: without this, a chat left scrolled up would keep its "scroll down" button.
            LaunchedEffect(showsWelcome) { if (showsWelcome) isAtBottom.value = true }
            Box(modifier = Modifier.weight(1f)) {
                when {
                    state.isLoadingHistory -> LoadingState()
                    runtimeNotReady ->
                        RuntimeSetupRequiredState(
                            onOpenLocalSetup = onOpenLocalSetup,
                            onOpenRemoteSetup = onOpenRemoteSetup,
                        )
                    showsWelcome ->
                        ChatWelcome(
                            agent = runtimeTargets.firstOrNull { it.id == selectedRuntimeId }?.agent,
                            onSuggestion = { prompt ->
                                // Added to what is already typed rather than replacing it, so a
                                // draft (or a message being edited) is never lost to a tap.
                                val text = withStarter(inputValue.text, prompt)
                                inputValue = TextFieldValue(text, TextRange(text.length))
                            },
                        )
                    else -> {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            // "Edit & resend" is offered only on the conversation's very last user
                            // message: editing an earlier one would also discard every turn after
                            // it, which is a bigger, riskier action than this affordance is meant
                            // for (see issue #269).
                            val lastUserMessageId = state.messages.lastOrNull { it.isUser }?.id
                            items(timelineEntries, key = { it.id }) { entry ->
                                val copyable =
                                    when (entry) {
                                        is TimelineEntry.UserMessage ->
                                            MessageActionTarget(
                                                id = entry.message.id,
                                                text = entry.message.text,
                                                canEdit =
                                                    canEditMessages && !state.isRunning &&
                                                        entry.message.id == lastUserMessageId,
                                            )
                                        is TimelineEntry.Body ->
                                            MessageActionTarget(entry.messageId, entry.part.text, canEdit = false)
                                        is TimelineEntry.Image -> null
                                        is TimelineEntry.Activity -> null
                                        is TimelineEntry.Todo -> null
                                        is TimelineEntry.Error -> null
                                        is TimelineEntry.Footer -> null
                                    }
                                Box(
                                    modifier =
                                        if (copyable == null) {
                                            Modifier
                                        } else {
                                            Modifier.combinedClickable(
                                                onClick = {},
                                                onLongClick = { showActionSheet = copyable },
                                            )
                                        },
                                ) {
                                    TimelineEntryRow(
                                        entry,
                                        onOpenActivity = { activityGroupId = it },
                                        onImageClick = { selectedImage = it },
                                        onPreviewRequested = { url -> onPreviewRequested(PreviewTarget.Url(url)) },
                                        onOpenProviderSettings = onOpenProviderSettings,
                                    )
                                }
                            }
                            // A run that has gone quiet says so here, in place of the "Processing"
                            // label that otherwise looks identical whether it is working or dead.
                            if (state.isRunning && state.stall != null) {
                                item(key = "stall") {
                                    ChatStallCard(
                                        stall = state.stall,
                                        onRecheck = onRecheckStall,
                                        onStop = onAbort,
                                    )
                                }
                            } else if (state.isRunning && state.retry != null) {
                                // The runtime is waiting out a provider failure. Saying so beats a
                                // "Processing" label that reads the same as a model that is just slow.
                                item(key = "retry") { ChatRetryCard(retry = state.retry) }
                            } else if (state.isRunning && timelineEntries.isNotEmpty()) {
                                item(key = "processing") {
                                    Text(
                                        text = stringResource(R.string.processing),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            items(state.permissions, key = { "permission-${it.id}" }) { permission ->
                                PermissionCard(permission) { id, response, always ->
                                    haptics.perform(
                                        if (response == PermissionResponse.REJECT) HapticEvent.REJECT else HapticEvent.CONFIRM,
                                    )
                                    onPermission(id, response, always)
                                }
                            }
                            items(state.pendingQuestions, key = { "question-${it.request.id}" }) { question ->
                                QuestionCard(
                                    question = question,
                                    onAnswerSelected = onSelectQuestionAnswer,
                                    onSubmit = onSubmitQuestion,
                                    onCancel = onCancelQuestion,
                                    onDismiss = onDismissQuestion,
                                )
                            }
                            // Not while a stall is up: a turn that has produced nothing never
                            // cleared this flag, so the warning would sit directly above a chip
                            // cheerfully reporting that the same turn is thinking.
                            if (state.isThinking && state.stall == null && state.retry == null) {
                                item { StatusChip(text = stringResource(R.string.thinking), active = true) }
                            }
                            state.error?.let { error ->
                                item {
                                    ChatErrorCard(
                                        error = error,
                                        kind = errorKind ?: ChatErrorKind.GENERIC,
                                        onOpenLocalSetup = onOpenLocalSetup,
                                        onOpenRemoteSetup = onOpenRemoteSetup,
                                        onOpenProviderSettings = onOpenProviderSettings,
                                    )
                                }
                            }
                        }
                    }
                }

                if (!isAtBottom.value) {
                    SmallFloatingActionButton(
                        onClick = {
                            isAtBottom.value = true
                            coroutineScope.launch {
                                val totalItems = timelineEntries.size + state.permissions.size + state.pendingQuestions.size
                                if (totalItems > 0) listState.animateScrollToItem(totalItems - 1)
                            }
                        },
                        modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                    ) {
                        Icon(Icons.Default.ArrowDownward, contentDescription = stringResource(R.string.cd_scroll_to_bottom))
                    }
                }
            }

            SubagentsTrack(subagents = subagents, onSubagentClick = onSubagentClick)

            val latestTodoEntry = timelineEntries.filterIsInstance<TimelineEntry.Todo>().lastOrNull()
            val activeTodos =
                latestTodoEntry
                    // A file the agent deletes off its own disk, or a task list it never marks
                    // complete, never sends this app an update - so a manual dismissal, kept keyed
                    // to this specific update, is the only reliable way to close the bar.
                    ?.takeIf { it.id != state.dismissedTodoBarId }
                    ?.todos
                    ?.takeIf { list -> list.any { it.status != "completed" } }
            if (activeTodos != null && latestTodoEntry != null) {
                StickyTodoBar(
                    todos = activeTodos,
                    onDismiss = { onDismissTodoBar(latestTodoEntry.id) },
                )
            }

            when (val preview = previewState) {
                is PreviewUiState.Active ->
                    key(preview.target.key) {
                        ChatPreviewCard(
                            target = preview.target,
                            isForeground = isForeground,
                            workspaceDir = previewWorkspaceDir,
                            onMinimize = onPreviewMinimize,
                            onExpand = onExpandPreview,
                            onClose = onClosePreview,
                            agentControlEnabled = agentControlEnabled,
                            onEnableAgentControl = onEnableAgentControl,
                            modifier = Modifier.padding(bottom = 6.dp),
                        )
                    }
                PreviewUiState.None ->
                    if (previewTargets.isNotEmpty()) {
                        PreviewReopenBar(
                            targets = previewTargets,
                            onSelect = onPreviewRequested,
                            modifier = Modifier.padding(bottom = 6.dp),
                        )
                    }
                is PreviewUiState.Collapsed ->
                    // Sits directly above the message field, bottom-right, where it is easy to reach
                    // and clearly visible against the composer.
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        FloatingPreviewButton(onClick = onPreviewRestore)
                    }
            }

            if (!runtimeNotReady) {
                ChatComposer(
                    inputValue = inputValue,
                    onInputValueChange = {
                        inputValue = it
                        showSlashCommands = it.text.startsWith("/")
                    },
                    isRunning = state.isRunning,
                    onSend = {
                        if (input.isNotBlank() || state.attachments.isNotEmpty()) {
                            haptics.perform(HapticEvent.CONFIRM)
                            onSendMessage(input)
                            inputValue = TextFieldValue("")
                            showSlashCommands = false
                        }
                    },
                    onAbort = onAbort,
                    onMic = onMic,
                    isListening = state.isListening,
                    isSpeechProcessing = state.isSpeechProcessing,
                    modelLabel =
                        providers
                            .firstOrNull { it.id == selectedProviderId }
                            ?.models?.get(selectedModelId)
                            ?.name
                            ?: selectedModelId
                            ?: stringResource(R.string.chat_model_short_default),
                    onModelChipClick = {
                        onRefreshCatalog()
                        showModelPicker = true
                    },
                    agents = agents,
                    selectedAgentId = selectedAgentId,
                    onSelectAgent = onSelectAgent,
                    onRefreshAgents = onRefreshAgents,
                    agentsLoading = agentsLoading,
                    thinkingOptions =
                        providers
                            .firstOrNull { it.id == selectedProviderId }
                            ?.models?.get(selectedModelId)
                            ?.variants?.keys?.toList() ?: emptyList(),
                    selectedVariant = state.selectedVariant,
                    onSelectVariant = onSelectVariant,
                    fastModeAvailable = state.fastModeAvailable,
                    fastModeEnabled = state.fastModeEnabled,
                    fastModeDescription = state.fastModeDescription,
                    onToggleFastMode = onToggleFastMode,
                    attachments = state.attachments,
                    onAttach = onAttach,
                    onRemoveAttachment = onRemoveAttachment,
                    autoAcceptPermissions = autoAcceptPermissions,
                    supportsPermissions = supportsPermissions,
                    claudePermissionMode = claudePermissionMode,
                    onSelectClaudePermissionMode = onSelectClaudePermissionMode,
                    antigravityPermissionMode = antigravityPermissionMode,
                    onSelectAntigravityPermissionMode = onSelectAntigravityPermissionMode,
                    systemPromptPresets = systemPromptPresets,
                    selectedSystemPromptId = selectedSystemPromptId,
                    onSelectSystemPrompt = onSelectSystemPrompt,
                    onToggleAutoAccept = onToggleAutoAccept,
                    sendBehavior = sendBehavior,
                    forcesQueue = forcesQueue,
                    enterToSend = enterToSend,
                    contextTokensUsed = state.contextTokensUsed,
                    contextLimit =
                        providers
                            .firstOrNull { it.id == selectedProviderId }
                            ?.models?.get(selectedModelId)
                            ?.limit?.context ?: 0L,
                    tokensPerSecond = state.connectionQuality?.tokensPerSecond ?: 0.0,
                    showSlashCommands = showSlashCommands,
                    slashCommands = state.slashCommands,
                    slashSkills = state.slashSkills,
                    onSlashCommandSelect = { suggestion ->
                        val completed = suggestion.name + " "
                        inputValue = TextFieldValue(completed, TextRange(completed.length))
                        showSlashCommands = false
                    },
                    githubRefs = githubRefs,
                    pullRequests = state.pullRequests,
                    onOpenUrl = onOpenUrl,
                    onDismissPullRequest = onDismissPullRequest,
                    // The composer thumbnails render the ViewModel's previews directly: a local
                    // copy of the list drifted out of step with the attachments it stood for, so a
                    // removal could drop the wrong image or leave a thumbnail with nothing behind it.
                    attachedImages = state.imagePreviews,
                    onRemoveImage = { previewIndex ->
                        attachmentIndexForPreview(state.attachments, previewIndex)?.let(onRemoveAttachment)
                    },
                    onCameraLaunch = {
                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                            == PackageManager.PERMISSION_GRANTED
                        ) {
                            cameraLauncher.launch(null)
                        } else {
                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        }
                    },
                    onGalleryLaunch = {
                        galleryLauncher.launch(
                            androidx.activity.result.PickVisualMediaRequest(
                                ActivityResultContracts.PickVisualMedia.ImageOnly,
                            ),
                        )
                    },
                    onPasteImage = {
                        val clip = context.primaryClipOrNull()
                        coroutineScope.launch {
                            val uris = clip?.imageUris(context.contentResolver).orEmpty()
                            if (uris.isEmpty()) showAttachFailure() else attachImageUris(uris)
                        }
                    },
                    rateLimit = rateLimit,
                    selectedModelId = selectedModelId,
                    supportsRateLimits = supportsRateLimits,
                    rateLimitsRefreshing = rateLimitsRefreshing,
                    onRateLimitClick = { showRateLimitSheet = true },
                )
            }
        }

        if (showSidePanel) {
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.32f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { showSidePanel = false },
            )
        }

        AnimatedVisibility(
            visible = showSidePanel,
            enter = slideInHorizontally(initialOffsetX = { it }),
            exit = slideOutHorizontally(targetOffsetX = { it }),
            modifier = Modifier.align(Alignment.CenterEnd),
        ) {
            SessionToolsPanel(
                state = sessionTools.copy(usage = state.sessionUsage),
                actions = sessionToolsActions,
                onClose = { showSidePanel = false },
            )
        }
    }

    if (showRateLimitSheet) {
        RateLimitDetailSheet(
            backendName = state.backendName,
            rateLimit = rateLimit,
            selectedModelId = selectedModelId,
            canRefresh = canRefreshRateLimits,
            refreshing = rateLimitsRefreshing,
            onRefresh = onRefreshRateLimits,
            onDismiss = { showRateLimitSheet = false },
        )
    }

    if (showModelPicker) {
        ModelAndRuntimePickerSheet(
            runtimeTargets = runtimeTargets,
            selectedRuntimeId = selectedRuntimeId,
            onSelectRuntime = onSelectRuntime,
            providers = providers,
            selectedProviderId = selectedProviderId,
            selectedModelId = selectedModelId,
            onSelectModel = { providerId, modelId ->
                onSelectModel(providerId, modelId)
                showModelPicker = false
                onModelPickerClosed()
            },
            favoriteModelKeys = favoriteModelKeys,
            recentModelKeys = recentModelKeys,
            hiddenModelKeys = hiddenModelKeys,
            onToggleFavorite = onToggleFavorite,
            onConnectProvider =
                onOpenProviderSettings?.let { open ->
                    {
                        showModelPicker = false
                        onModelPickerClosed()
                        open()
                    }
                },
            onDismiss = {
                showModelPicker = false
                onModelPickerClosed()
            },
        )
    }

    activityGroupId?.let { groupId ->
        val parts = findActivityParts(state.messages, groupId)
        if (parts.isNotEmpty()) {
            AssistantActivitySheet(
                parts = parts,
                autoExpandReasoning = autoExpandReasoning,
                onDismiss = { activityGroupId = null },
                onOpenDiff = onOpenPatchDiff,
            )
        }
    }

    state.patchDiff?.let { patchDiff ->
        ChatDiffDialog(state = patchDiff, onDismiss = onDismissPatchDiff)
    }

    showActionSheet?.let { target ->
        ModalBottomSheet(onDismissRequest = { showActionSheet = null }) {
            Column(modifier = Modifier.padding(bottom = 32.dp)) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_copy)) },
                    onClick = {
                        clipboardManager.setText(AnnotatedString(target.text))
                        haptics.perform(HapticEvent.TICK)
                        showActionSheet = null
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_copy_markdown)) },
                    onClick = {
                        clipboardManager.setText(AnnotatedString(target.text))
                        haptics.perform(HapticEvent.TICK)
                        showActionSheet = null
                    },
                )
                if (target.canEdit) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_edit_message)) },
                        onClick = {
                            onEditLastMessage()
                            showActionSheet = null
                        },
                    )
                }
            }
        }
    }

    selectedImage?.let { source ->
        ChatImageViewerDialog(
            source = source,
            onDismiss = { selectedImage = null },
            onDownload = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    coroutineScope.launch {
                        val saved = saveChatImageToPictures(context, it)
                        android.widget.Toast.makeText(
                            context,
                            if (saved) R.string.image_saved else R.string.image_save_failed,
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                } else {
                    legacyDownload = it
                    imageSaveLauncher.launch(safeImageFilename(it))
                }
            },
        )
    }
}

/**
 * The composer text dictation is adding to, and whether that base was captured for the dictation
 * in progress.
 *
 * The screen can leave composition while dictation continues (the microphone is stopped from the
 * composer and the view model keeps listening across navigation). The capture is saveable so it is
 * restored on return; recapturing there would take the transcript already written into the field
 * as the base and add the same speech again.
 */
internal data class DictationComposerState(
    val textBeforeDictation: String = "",
    val captured: Boolean = false,
) {
    /**
     * Captures the composer once when dictation starts, keeps the capture while the screen is
     * away, and clears it when dictation ends so the next one starts from the field's text then.
     */
    fun afterDictationChanged(
        dictating: Boolean,
        composerText: String,
    ): DictationComposerState =
        when {
            !dictating -> DictationComposerState()
            captured -> this
            else -> DictationComposerState(textBeforeDictation = composerText, captured = true)
        }
}

/**
 * Resolves the active project's short display name for the chat header.
 *
 * An open session is bound to its own [ChatUiState.sessionDirectory], never to whatever workspace
 * the composer last happened to select for blank chats. Before the first message creates a
 * session, [ChatUiState.selectedWorkspacePath] is the project that will own it.
 */
internal fun resolveChatProjectLabel(
    state: ChatUiState,
    workspaces: List<WorkspaceRef>,
): String? {
    val activePath =
        if (state.sessionId != null) {
            state.sessionDirectory?.takeIf { it.isNotBlank() }
        } else {
            state.selectedWorkspacePath?.takeIf { it.isNotBlank() }
        } ?: return null
    val normalized = WorkspaceFolders.normalize(activePath)
    val matched = workspaces.firstOrNull { WorkspaceFolders.normalize(it.path) == normalized }
    return matched?.name?.takeIf { it.isNotBlank() } ?: WorkspaceFolders.displayName(normalized)
}

@Composable
private fun ChatTopBarTitle(
    title: String,
    projectLabel: String?,
    workspaces: List<WorkspaceRef>,
    selectedWorkspacePath: String?,
    canSwitchProject: Boolean,
    onSelectWorkspace: (String) -> Unit,
) {
    var projectMenuExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(canSwitchProject) {
        if (!canSwitchProject) projectMenuExpanded = false
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = title,
            style =
                if (projectLabel != null) {
                    MaterialTheme.typography.titleMedium
                } else {
                    MaterialTheme.typography.titleLarge
                },
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (projectLabel != null) {
            Box {
                Row(
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(100.dp))
                            .then(
                                if (canSwitchProject) {
                                    Modifier.clickable { projectMenuExpanded = true }
                                } else {
                                    Modifier
                                },
                            )
                            .padding(horizontal = 6.dp, vertical = 1.dp)
                            .testTag("chat-project-label"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Folder,
                        contentDescription = stringResource(R.string.cd_folder),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(12.dp),
                    )
                    Text(
                        text = projectLabel,
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = CodeFontFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (canSwitchProject) {
                        Icon(
                            imageVector = Icons.Default.ArrowDropDown,
                            contentDescription = stringResource(R.string.cd_expand_dropdown),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
                if (canSwitchProject) {
                    DropdownMenu(
                        expanded = projectMenuExpanded,
                        onDismissRequest = { projectMenuExpanded = false },
                    ) {
                        val normalizedSelected = selectedWorkspacePath?.let(WorkspaceFolders::normalize)
                        workspaces.forEach { workspace ->
                            val selected =
                                normalizedSelected != null &&
                                    WorkspaceFolders.normalize(workspace.path) == normalizedSelected
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = workspace.name,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.Folder,
                                        contentDescription = null,
                                        tint =
                                            if (selected) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                        modifier = Modifier.size(18.dp),
                                    )
                                },
                                trailingIcon =
                                    if (selected) {
                                        {
                                            Icon(
                                                imageVector = Icons.Default.Check,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                onClick = {
                                    projectMenuExpanded = false
                                    onSelectWorkspace(workspace.path)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Shown while a subagent session is open. Subagent chats are opened from the parent conversation,
 * so they need an explicit way back to the main agent.
 */
@Composable
private fun SubagentSessionBanner(
    parentTitle: String,
    onReturn: () -> Unit,
) {
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 2.dp)
                .clickable(onClick = onReturn),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.subagent_session_label),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text =
                        stringResource(
                            R.string.subagent_return_to_parent,
                            parentTitle.ifBlank { stringResource(R.string.subagent_parent_untitled) },
                        ),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun StickyTodoBar(
    todos: List<TodoItem>,
    onDismiss: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val completedCount = todos.count { it.status == "completed" }
    val totalCount = todos.size
    val currentTask = todos.firstOrNull { it.status == "in_progress" }

    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp)
                .clickable { expanded = !expanded },
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.todo_timeline_progress, completedCount, totalCount),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(28.dp).testTag("todo-bar-dismiss"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.todo_bar_dismiss),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            LinearProgressIndicator(
                progress = { if (totalCount > 0) completedCount.toFloat() / totalCount else 0f },
                modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.outlineVariant,
            )
            if (expanded) {
                Spacer(Modifier.height(6.dp))
                todos.forEach { todo ->
                    val isCompleted = todo.status == "completed"
                    val isInProgress = todo.status == "in_progress"
                    Row(
                        modifier = Modifier.padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector =
                                when {
                                    isCompleted -> Icons.Default.CheckCircle
                                    isInProgress -> Icons.Default.PendingActions
                                    else -> Icons.Default.RadioButtonUnchecked
                                },
                            contentDescription = null,
                            tint =
                                when {
                                    isCompleted -> MaterialTheme.colorScheme.secondary
                                    isInProgress -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = todo.content,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color =
                                if (isCompleted) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                        )
                    }
                }
            } else if (currentTask != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = currentTask.content,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun LoadingState() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.dp)
    }
}

@Composable
private fun RuntimeSetupRequiredState(
    onOpenLocalSetup: () -> Unit,
    onOpenRemoteSetup: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 28.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        OpenCodeMark()
        Spacer(Modifier.height(22.dp))
        Text(
            text = stringResource(R.string.runtime_setup_required_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = stringResource(R.string.runtime_setup_required_body_compact),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(28.dp))
        Button(
            onClick = onOpenLocalSetup,
            modifier = Modifier.widthIn(max = 300.dp).fillMaxWidth(),
        ) {
            Text(stringResource(R.string.setup_this_android_action))
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = onOpenRemoteSetup,
            modifier = Modifier.widthIn(max = 300.dp).fillMaxWidth(),
        ) {
            Text(stringResource(R.string.connect_pc_mac_action))
        }
    }
}

@Composable
private fun OpenCodeMark() {
    Surface(
        modifier = Modifier.size(52.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Default.Terminal,
                contentDescription = stringResource(R.string.cd_app_logo),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(27.dp),
            )
        }
    }
}

@Composable
private fun ChatErrorCard(
    error: String,
    kind: ChatErrorKind,
    onOpenLocalSetup: () -> Unit,
    onOpenRemoteSetup: () -> Unit,
    onOpenProviderSettings: (() -> Unit)?,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            if (kind == ChatErrorKind.ZEN_FREE_TIER) {
                Text(
                    text = stringResource(R.string.chat_error_zen_free_tier_title),
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.chat_error_zen_free_tier_body),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (onOpenProviderSettings != null) {
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = onOpenProviderSettings) {
                        Text(stringResource(R.string.chat_error_zen_free_tier_action))
                    }
                }
            } else if (kind == ChatErrorKind.RUNTIME_NOT_READY) {
                Text(
                    text = stringResource(R.string.runtime_setup_required_title),
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.runtime_setup_required_body_compact),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onOpenLocalSetup) {
                        Text(stringResource(R.string.setup_short_action))
                    }
                    OutlinedButton(onClick = onOpenRemoteSetup) {
                        Text(stringResource(R.string.connect_short_action))
                    }
                }
            } else if (kind == ChatErrorKind.TRANSIENT_CONNECTION) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(
                        text = stringResource(R.string.chat_reconnecting),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                Text(text = error, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

/**
 * Says out loud that a run has stopped producing anything, and why the app thinks so.
 *
 * Without it a turn that died in the background is indistinguishable from one that is working: the
 * transcript just stops, under a spinner that never ends.
 */
@Composable
private fun ChatStallCard(
    stall: StallDiagnosis,
    onRecheck: () -> Unit,
    onStop: () -> Unit,
) {
    val context = LocalContext.current
    // Rounded rather than truncated: a run 2 minutes 50 seconds quiet is nearer 3 than 2.
    val silentMinutes = ((stall.silentForMillis + 30_000L) / 60_000L).toInt().coerceAtLeast(1)
    // A turn with something visible left to wait for (a long tool call, an unanswered approval, a
    // dropped event stream) is reported in the neutral outline; a run that is over, unreachable or
    // producing nothing at all earns the error red.
    val accent =
        if (stall.isStopped) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        modifier = Modifier.testTag("chat-stall-card"),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, if (stall.isStopped) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.WarningAmber,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.chat_stall_title),
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = pluralStringResource(R.plurals.chat_stall_silent_for, silentMinutes, silentMinutes),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            Text(text = stall.explain(context))
            stall.supportingDetail()?.let { detail ->
                Spacer(Modifier.height(4.dp))
                // Capped: a provider failure can arrive as a whole JSON error body.
                Text(
                    text = detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(12.dp))
            // Shared evenly rather than sized to their text: "Остановить выполнение" and its
            // Arabic counterpart do not fit beside another button on a narrow screen.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = onRecheck, modifier = Modifier.weight(1f).testTag("chat-stall-recheck")) {
                    Text(stringResource(R.string.chat_stall_recheck))
                }
                // Stopping goes through the runtime, so it is not offered when the runtime is the
                // thing that cannot be reached: the attempt would only fail and replace this card,
                // and its diagnosis, with a generic error.
                if (stall.reason != StallReason.RUNTIME_UNREACHABLE) {
                    OutlinedButton(onClick = onStop, modifier = Modifier.weight(1f).testTag("chat-stall-stop")) {
                        Text(stringResource(R.string.chat_stall_stop))
                    }
                }
            }
        }
    }
}

/**
 * Tells the user why a run that is still going is not producing anything: the provider failed and
 * the runtime is trying again by itself. A rate-limited or overloaded model can keep this up for a
 * long time, and without the card it is indistinguishable from one that is thinking slowly.
 */
@Composable
private fun ChatRetryCard(retry: RunRetry) {
    Surface(
        modifier = Modifier.testTag("chat-retry-card"),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.WarningAmber,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.chat_retry_title),
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.chat_retry_attempt, retry.attempt),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            retry.message?.let { message ->
                Spacer(Modifier.height(6.dp))
                // The provider's own words, capped: some return a whole JSON error body.
                Text(text = message, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.chat_retry_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ChatComposer(
    inputValue: TextFieldValue,
    onInputValueChange: (TextFieldValue) -> Unit,
    isRunning: Boolean,
    onSend: () -> Unit,
    onAbort: () -> Unit,
    onMic: () -> Unit,
    isListening: Boolean,
    isSpeechProcessing: Boolean,
    modelLabel: String,
    onModelChipClick: () -> Unit,
    agents: List<OpenCodeAgent>,
    selectedAgentId: String?,
    onSelectAgent: (String) -> Unit,
    onRefreshAgents: () -> Unit,
    agentsLoading: Boolean = false,
    thinkingOptions: List<String>,
    selectedVariant: String?,
    onSelectVariant: (String?) -> Unit,
    fastModeAvailable: Boolean,
    fastModeEnabled: Boolean,
    fastModeDescription: String?,
    onToggleFastMode: (Boolean) -> Unit,
    attachments: List<PromptAttachment>,
    onAttach: () -> Unit,
    onRemoveAttachment: (Int) -> Unit,
    autoAcceptPermissions: Boolean,
    supportsPermissions: Boolean,
    onToggleAutoAccept: (Boolean) -> Unit,
    claudePermissionMode: ClaudePermissionMode?,
    onSelectClaudePermissionMode: (ClaudePermissionMode) -> Unit,
    antigravityPermissionMode: AntigravityPermissionMode?,
    onSelectAntigravityPermissionMode: (AntigravityPermissionMode) -> Unit,
    systemPromptPresets: List<SystemPromptPreset>,
    selectedSystemPromptId: String?,
    onSelectSystemPrompt: (String?) -> Unit,
    sendBehavior: String,
    forcesQueue: Boolean,
    enterToSend: Boolean,
    contextTokensUsed: Long,
    contextLimit: Long,
    tokensPerSecond: Double,
    showSlashCommands: Boolean,
    slashCommands: List<OpenCodeCommand>,
    slashSkills: List<OpenCodeSkill>,
    onSlashCommandSelect: (SlashSuggestion) -> Unit,
    githubRefs: List<GitHubReference>,
    pullRequests: List<ChatPullRequest>,
    onOpenUrl: (String) -> Unit,
    onDismissPullRequest: (String) -> Unit,
    attachedImages: List<Bitmap>,
    onRemoveImage: (Int) -> Unit,
    onCameraLaunch: () -> Unit,
    onGalleryLaunch: () -> Unit,
    onPasteImage: () -> Unit,
    rateLimit: SubscriptionRateLimit? = null,
    selectedModelId: String? = null,
    supportsRateLimits: Boolean = false,
    rateLimitsRefreshing: Boolean = false,
    onRateLimitClick: () -> Unit = {},
) {
    val input = inputValue.text
    val voiceActive = isListening || isSpeechProcessing
    var showAttachMenu by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val currentOnPasteImage by rememberUpdatedState(onPasteImage)
    val baseTextToolbar = LocalTextToolbar.current
    val imagePasteToolbar =
        remember(baseTextToolbar, context) {
            ImagePasteTextToolbar(
                delegate = baseTextToolbar,
                canPasteImage = { context.clipboardHasImage() },
                onPasteImage = { currentOnPasteImage() },
            )
        }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        if (showSlashCommands) {
            val filtered = SlashCommandRegistry.suggestions(input, slashCommands, slashSkills)
            if (filtered.isNotEmpty()) {
                Card(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(bottom = 4.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Column(modifier = Modifier.padding(vertical = 4.dp)) {
                        filtered.forEach { suggestion ->
                            val description =
                                suggestion.descriptionRes?.let { stringResource(it) }
                                    ?: suggestion.description
                            DropdownMenuItem(
                                text = {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = suggestion.name,
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                },
                                onClick = { onSlashCommandSelect(suggestion) },
                            )
                        }
                    }
                }
            }
        }

        PullRequestLinkBar(
            pullRequests = pullRequests,
            onOpenUrl = onOpenUrl,
            onDismiss = onDismissPullRequest,
            modifier = Modifier.padding(bottom = 6.dp),
        )

        GitHubAutoAttachChips(
            references = githubRefs,
            onAttach = {},
            modifier = Modifier.padding(bottom = 4.dp),
        )

        if (attachedImages.isNotEmpty()) {
            LazyRow(
                modifier = Modifier.padding(bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(attachedImages) { index, bitmap ->
                    Box {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = stringResource(R.string.cd_attached_image),
                            modifier =
                                Modifier
                                    .size(56.dp)
                                    .clip(RoundedCornerShape(8.dp)),
                            contentScale = ContentScale.Crop,
                        )
                        Icon(
                            Icons.Default.Close,
                            contentDescription = stringResource(R.string.cd_remove_image),
                            modifier =
                                Modifier
                                    .size(18.dp)
                                    .align(Alignment.TopEnd)
                                    .clickable { onRemoveImage(index) },
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        ) {
            Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                if (attachments.isNotEmpty()) {
                    AttachmentTray(attachments = attachments, onRemove = onRemoveAttachment)
                    Spacer(Modifier.height(6.dp))
                }
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                ) {
                    if (input.isEmpty()) {
                        Text(
                            text = stringResource(R.string.chat_message_placeholder),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // A copied screenshot is an image, which the field itself cannot paste: the
                    // toolbar and the paste shortcut attach it instead (issue #401).
                    CompositionLocalProvider(LocalTextToolbar provides imagePasteToolbar) {
                        BasicTextField(
                            value = inputValue,
                            onValueChange = onInputValueChange,
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .testTag("chat-message-input")
                                    .onPreviewKeyEvent { event ->
                                        val pasteImage =
                                            event.type == KeyEventType.KeyDown &&
                                                // Holding the keys repeats KeyDown, which would attach the image again.
                                                event.nativeKeyEvent.repeatCount == 0 &&
                                                isPasteShortcut(event.key, event.isCtrlPressed, event.isShiftPressed) &&
                                                shouldPasteImage(clipboardManager.hasText(), context.clipboardHasImage())
                                        if (pasteImage) currentOnPasteImage()
                                        pasteImage
                                    },
                            minLines = 1,
                            maxLines = 4,
                            textStyle =
                                TextStyle(
                                    color = MaterialTheme.colorScheme.onSurface,
                                    fontSize = MaterialTheme.typography.bodyLarge.fontSize,
                                    lineHeight = MaterialTheme.typography.bodyLarge.lineHeight,
                                    // Follow the typed content's direction so Arabic (RTL) input lays
                                    // out correctly even when the app language is LTR (issue #341).
                                    textDirection = TextDirection.Content,
                                ),
                            keyboardOptions =
                                KeyboardOptions(
                                    imeAction =
                                        if (enterToSend) ImeAction.Send else ImeAction.Default,
                                ),
                            keyboardActions =
                                KeyboardActions(
                                    onSend = {
                                        if (enterToSend) {
                                            onSend()
                                        }
                                    },
                                ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        )
                    }
                }
                if (isListening || isSpeechProcessing) {
                    Spacer(Modifier.height(8.dp))
                    if (isListening) {
                        ListeningStatus(modifier = Modifier.fillMaxWidth())
                    } else {
                        ProcessingStatus(modifier = Modifier.fillMaxWidth())
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box {
                        AttachButton(onClick = { showAttachMenu = true })
                        DropdownMenu(
                            expanded = showAttachMenu,
                            onDismissRequest = { showAttachMenu = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.attach_file)) },
                                leadingIcon = {
                                    Icon(
                                        Icons.AutoMirrored.Filled.InsertDriveFile,
                                        contentDescription = stringResource(R.string.cd_attach_file),
                                        modifier = Modifier.size(18.dp),
                                    )
                                },
                                onClick = {
                                    showAttachMenu = false
                                    onAttach()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.attach_camera)) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.CameraAlt,
                                        contentDescription = stringResource(R.string.cd_camera),
                                        modifier = Modifier.size(18.dp),
                                    )
                                },
                                onClick = {
                                    showAttachMenu = false
                                    onCameraLaunch()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.attach_gallery)) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.PhotoLibrary,
                                        contentDescription = stringResource(R.string.cd_gallery),
                                        modifier = Modifier.size(18.dp),
                                    )
                                },
                                onClick = {
                                    showAttachMenu = false
                                    onGalleryLaunch()
                                },
                            )
                        }
                    }
                    CompactContextButton(
                        label = modelLabel,
                        maxWidth = 168.dp,
                        onClick = onModelChipClick,
                    )
                    Spacer(Modifier.weight(1f))
                    if (isListening) {
                        VolumeMeter(amplitude = 0.5f, idle = true)
                    }
                    val micContainerColor =
                        if (voiceActive) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        }
                    val micContentColor =
                        if (voiceActive) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    Surface(
                        modifier =
                            Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(19.dp))
                                .testTag("chat-mic-button"),
                        shape = RoundedCornerShape(19.dp),
                        color = micContainerColor,
                    ) {
                        IconButton(onClick = onMic, modifier = Modifier.fillMaxSize()) {
                            Icon(
                                if (voiceActive) Icons.Default.Stop else Icons.Default.Mic,
                                contentDescription =
                                    stringResource(if (voiceActive) R.string.stop_run else R.string.voice),
                                modifier = Modifier.size(21.dp),
                                tint = micContentColor,
                            )
                        }
                    }
                    if (isRunning) {
                        // A queueing runtime (the "queue" setting, or Antigravity which always
                        // queues) keeps the send action available mid-turn: the prompt waits behind
                        // the running turn instead of interrupting it, and rejecting it here left
                        // the user with no way to add to a long-running turn at all.
                        if (sendBehavior == "queue" || forcesQueue) {
                            Surface(
                                shape = RoundedCornerShape(100.dp),
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            ) {
                                Text(
                                    text = stringResource(R.string.status_queued),
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            FilledIconButton(
                                onClick = onSend,
                                enabled = input.isNotBlank() || attachments.isNotEmpty(),
                                modifier = Modifier.size(38.dp),
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.Send,
                                    contentDescription = stringResource(R.string.send_description),
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                        FilledIconButton(onClick = onAbort, modifier = Modifier.size(38.dp)) {
                            Icon(Icons.Default.Stop, contentDescription = stringResource(R.string.stop_run))
                        }
                    } else {
                        FilledIconButton(
                            onClick = onSend,
                            enabled = input.isNotBlank() || attachments.isNotEmpty(),
                            modifier = Modifier.size(38.dp),
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.Send,
                                contentDescription = stringResource(R.string.send_description),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                // Scrollable because the chips vary with the runtime: Claude Code shows permission,
                // thinking and system-prompt chips plus the context meter, which no longer fits a narrow
                // phone. None of the chips take a weight, so scrolling only affects overflow.
                modifier =
                    Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (claudePermissionMode != null) {
                    // Claude Code has a single agent and decides permissions per session, so the mode
                    // chip selects the permission mode. Auto-accept is an OpenCode concept and has no
                    // meaning here, so it is left out rather than shown as a dead toggle.
                    PermissionModeChip(
                        selectedLabel = claudePermissionMode.labelRes,
                        options = ClaudePermissionMode.entries.map { PermissionModeOption(it.cliValue, it.labelRes) },
                        onSelect = { id -> onSelectClaudePermissionMode(ClaudePermissionMode.fromCliValue(id)) },
                    )
                } else if (antigravityPermissionMode != null) {
                    // Antigravity decides the same way. Its modes were once offered through the agent
                    // chip below, where the globally remembered agent id overrode the mode settings
                    // chose; the choice now comes from - and goes back to - that same setting.
                    PermissionModeChip(
                        selectedLabel = antigravityPermissionMode.labelRes,
                        options = AntigravityPermissionMode.entries.map { PermissionModeOption(it.cliValue, it.labelRes) },
                        onSelect = { id -> onSelectAntigravityPermissionMode(AntigravityPermissionMode.fromCliValue(id)) },
                    )
                } else {
                    ModeChip(
                        agents = agents,
                        selectedAgentId = selectedAgentId,
                        onSelect = onSelectAgent,
                        onRefresh = onRefreshAgents,
                        loading = agentsLoading,
                    )
                    // Auto-accept answers permission prompts, so it only means something on a runtime
                    // that asks for permission. Antigravity decides permissions per invocation from its
                    // mode flag and never raises a prompt, which made this a switch that did nothing.
                    if (supportsPermissions) {
                        AutoAcceptChip(
                            enabled = autoAcceptPermissions,
                            onToggle = onToggleAutoAccept,
                        )
                    }
                }
                if (thinkingOptions.isNotEmpty()) {
                    ThinkingChip(
                        options = thinkingOptions,
                        selected = selectedVariant,
                        onSelect = onSelectVariant,
                    )
                }
                // Right after the effort chip: both decide how the model runs the next turn, so they
                // read as a pair. Only a Codex model with a fast tier offers it.
                if (fastModeAvailable) {
                    FastModeChip(
                        enabled = fastModeEnabled,
                        description = fastModeDescription,
                        onToggle = onToggleFastMode,
                    )
                }
                if (systemPromptPresets.isNotEmpty()) {
                    SystemPromptChip(
                        presets = systemPromptPresets,
                        selectedId = selectedSystemPromptId,
                        onSelect = onSelectSystemPrompt,
                    )
                }
                if (contextLimit > 0L) {
                    CompactContextMeter(
                        tokensUsed = contextTokensUsed,
                        contextLimit = contextLimit,
                    )
                }
                if (isRunning && tokensPerSecond >= 0.05) {
                    CompactTokenSpeed(tokensPerSecond)
                }
            }
            if (supportsRateLimits) {
                SubscriptionRateLimitRing(
                    rateLimit = rateLimit,
                    selectedModelId = selectedModelId,
                    refreshing = rateLimitsRefreshing,
                    onClick = onRateLimitClick,
                )
            }
        }
    }
}

@Composable
private fun AttachButton(onClick: () -> Unit) {
    Surface(
        modifier =
            Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(17.dp))
                .testTag("chat-attach-button"),
        shape = RoundedCornerShape(17.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        IconButton(onClick = onClick, modifier = Modifier.fillMaxSize()) {
            Icon(
                Icons.Default.Add,
                contentDescription = stringResource(R.string.chat_attach),
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ThinkingChip(
    options: List<String>,
    selected: String?,
    onSelect: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Surface(
            modifier =
                Modifier
                    .clip(RoundedCornerShape(100.dp))
                    .clickable(onClick = { expanded = true }),
            shape = RoundedCornerShape(100.dp),
            color =
                if (selected != null) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
            contentColor =
                if (selected != null) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(Icons.Default.Psychology, contentDescription = stringResource(R.string.cd_thinking), modifier = Modifier.size(14.dp))
                Text(
                    selected?.let { thinkingLevelLabel(it) } ?: stringResource(R.string.chat_thinking_default),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                )
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_thinking_default)) },
                onClick = {
                    onSelect(null)
                    expanded = false
                },
            )
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(thinkingLevelLabel(option)) },
                    onClick = {
                        onSelect(option)
                        expanded = false
                    },
                )
            }
        }
    }
}

/**
 * Turns Codex's fast service tier on or off for the turns that follow.
 *
 * A plain on/off pill in the same tokens as the thinking and auto-accept chips, so it reads as one
 * more setting on the row rather than a new kind of control. It carries switch semantics rather
 * than a click, so a screen reader also says whether it is on. The server's own wording for the
 * tier ("1.5x speed, increased usage") goes to the screen reader: a phone-width row has no room
 * for it.
 */
@Composable
private fun FastModeChip(
    enabled: Boolean,
    description: String?,
    onToggle: (Boolean) -> Unit,
) {
    val containerColor =
        if (enabled) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        }
    val contentColor =
        if (enabled) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
    Surface(
        modifier =
            Modifier
                .clip(RoundedCornerShape(100.dp))
                .toggleable(value = enabled, role = Role.Switch, onValueChange = onToggle)
                .testTag("chat-fast-mode"),
        shape = RoundedCornerShape(100.dp),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                Icons.Default.Bolt,
                contentDescription =
                    description
                        ?.takeIf { it.isNotBlank() }
                        ?.let { stringResource(R.string.cd_fast_mode_with_description, it) }
                        ?: stringResource(R.string.cd_fast_mode),
                modifier = Modifier.size(14.dp),
            )
            Text(
                stringResource(R.string.chat_fast_mode),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
            )
        }
    }
}

/**
 * Switches the system-prompt preset this chat sends with, without leaving it.
 *
 * Per chat, not per turn: [com.yugahashimoto.andcode.runtime.local.ClaudeCodeTarget] keeps one
 * preset id on the session and reads it for every turn, so a switch holds for the rest of the
 * conversation until it is switched again - the same scope as the thinking and permission chips it
 * sits beside. Settings still manages the presets themselves (adding, editing, deleting); picking
 * one for the chat in front of you is a one-tap move from here.
 */
@Composable
private fun SystemPromptChip(
    presets: List<SystemPromptPreset>,
    selectedId: String?,
    onSelect: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = presets.firstOrNull { it.id == selectedId }
    Box {
        Surface(
            modifier =
                Modifier
                    .clip(RoundedCornerShape(100.dp))
                    .clickable(onClick = { expanded = true }),
            shape = RoundedCornerShape(100.dp),
            color =
                if (selected != null) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
            contentColor =
                if (selected != null) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(Icons.Default.Tune, contentDescription = stringResource(R.string.cd_system_prompt), modifier = Modifier.size(14.dp))
                Text(
                    // A preset name is free text, so it is capped rather than allowed to push the
                    // context meter off the row.
                    text = selected?.let { systemPromptPresetLabel(it) } ?: stringResource(R.string.chat_system_prompt_default),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 96.dp),
                )
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.system_prompt_none)) },
                onClick = {
                    onSelect(null)
                    expanded = false
                },
            )
            presets.forEach { preset ->
                DropdownMenuItem(
                    text = { Text(systemPromptPresetLabel(preset)) },
                    onClick = {
                        onSelect(preset.id)
                        expanded = false
                    },
                )
            }
        }
    }
}

/**
 * A model variant's display label for the thinking chip.
 *
 * Claude Code, Antigravity and Codex all offer reasoning-effort slugs ("low", "medium", "high",
 * plus Claude Code's and Codex's "xhigh" and "max"); those get their proper names ("Extra High",
 * "Max") instead of the raw slug, which used to make the CLI's highest level ("max") look like just
 * another word next to "xhigh" rather than the new top tier it is. Codex adds "ultra" above "max"
 * and "minimal" and "none" below "low"; "none" reads "Off", since the chip then names thinking
 * that is switched off, and a bare "None" would look like no choice was made. Any other provider's
 * variant id - OpenCode's own models offer different ones - falls back to capitalizing the raw
 * value, as before.
 */
@Composable
private fun thinkingLevelLabel(level: String): String =
    when (level.lowercase()) {
        "none" -> stringResource(R.string.chat_thinking_level_none)
        "minimal" -> stringResource(R.string.chat_thinking_level_minimal)
        "low" -> stringResource(R.string.chat_thinking_level_low)
        "medium" -> stringResource(R.string.chat_thinking_level_medium)
        "high" -> stringResource(R.string.chat_thinking_level_high)
        "xhigh" -> stringResource(R.string.chat_thinking_level_xhigh)
        "max" -> stringResource(R.string.chat_thinking_level_max)
        "ultra" -> stringResource(R.string.chat_thinking_level_ultra)
        else -> level.replaceFirstChar { it.uppercase() }
    }

@Composable
private fun AttachmentTray(
    attachments: List<PromptAttachment>,
    onRemove: (Int) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        attachments.forEachIndexed { index, attachment ->
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.InsertDriveFile,
                        contentDescription = stringResource(R.string.cd_attachment),
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        attachment.filename,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 120.dp),
                    )
                    Icon(
                        Icons.Default.Close,
                        contentDescription = stringResource(R.string.chat_remove_attachment),
                        modifier =
                            Modifier
                                .size(14.dp)
                                .clickable { onRemove(index) },
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun ModeChip(
    agents: List<OpenCodeAgent>,
    selectedAgentId: String?,
    onSelect: (String) -> Unit,
    onRefresh: () -> Unit = {},
    loading: Boolean = false,
) {
    var expanded by remember { mutableStateOf(false) }
    // Every primary agent the server reports is offered, not just build/plan: plugins such as
    // oh-my-opencode-slim register their own primary (`orchestrator`), and hiding it left users
    // unable to reach it. `agents` is normally narrowed upstream already; filtering again keeps
    // subagents and OpenCode's internal compaction/title/summary agents out even if a caller
    // passes the raw list.
    val selectableAgents = agents.selectablePrimaryAgents()
    // The selection is remembered across runtimes, so an id this runtime does not offer would
    // otherwise label the chip with another agent's name. An empty list is not a licence to trust
    // it either: that is exactly the state a stopped runtime is in.
    val label =
        selectedAgentId?.takeIf { id -> selectableAgents.any { it.name == id } }
            ?: agents.defaultAgentName()
            ?: "build"
    Box {
        Surface(
            modifier =
                Modifier
                    .widthIn(max = 92.dp)
                    .clickable(
                        onClick = {
                            expanded = true
                            if (selectableAgents.isEmpty() && !loading) onRefresh()
                        },
                    )
                    .testTag("chat-mode-chip"),
            shape = RoundedCornerShape(100.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (loading && selectableAgents.isEmpty()) {
                    val loadingDescription = stringResource(R.string.chat_agents_loading)
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp).semantics { contentDescription = loadingDescription },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        strokeWidth = 1.5.dp,
                    )
                } else {
                    Icon(
                        Icons.Outlined.Shield,
                        contentDescription = stringResource(R.string.cd_agent_mode),
                        modifier = Modifier.size(14.dp),
                    )
                }
                Text(
                    label,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    Icons.Default.ArrowDropDown,
                    contentDescription = stringResource(R.string.cd_expand_dropdown),
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (selectableAgents.isEmpty()) {
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(
                                if (loading) R.string.chat_agents_loading else R.string.chat_agents_load_failed,
                            ),
                        )
                    },
                    onClick = onRefresh,
                    enabled = !loading,
                    modifier = if (loading) Modifier.testTag("chat-mode-loading") else Modifier,
                )
            }
            selectableAgents.forEach { agent ->
                DropdownMenuItem(
                    text = { Text(agent.name) },
                    onClick = {
                        onSelect(agent.name)
                        expanded = false
                    },
                    modifier = Modifier.testTag("chat-mode-${agent.name}"),
                )
            }
        }
    }
}

@Composable
private fun PermissionModeChip(
    selectedLabel: Int,
    options: List<PermissionModeOption>,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Surface(
            modifier =
                Modifier
                    .clip(RoundedCornerShape(100.dp))
                    .clickable(onClick = { expanded = true })
                    .testTag("chat-permission-mode"),
            shape = RoundedCornerShape(100.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    Icons.Outlined.VerifiedUser,
                    contentDescription = stringResource(R.string.claude_permission_mode_label),
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    stringResource(selectedLabel),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    Icons.Default.ArrowDropDown,
                    contentDescription = stringResource(R.string.cd_expand_dropdown),
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(stringResource(option.labelRes)) },
                    onClick = {
                        onSelect(option.id)
                        expanded = false
                    },
                    modifier = Modifier.testTag("chat-permission-mode-${option.id}"),
                )
            }
        }
    }
}

/** One entry of the permission-mode chip, so the chip serves Claude Code and Antigravity alike. */
private data class PermissionModeOption(val id: String, val labelRes: Int)

@Composable
private fun AutoAcceptChip(
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    val containerColor =
        if (enabled) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        }
    val contentColor =
        if (enabled) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
    Surface(
        modifier =
            Modifier
                .clip(RoundedCornerShape(100.dp))
                .clickable(onClick = { onToggle(!enabled) })
                .testTag("chat-auto-accept"),
        shape = RoundedCornerShape(100.dp),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                if (enabled) Icons.Filled.VerifiedUser else Icons.Outlined.VerifiedUser,
                contentDescription = stringResource(R.string.chat_mode_auto_accept),
                modifier = Modifier.size(14.dp),
            )
            Text(
                stringResource(R.string.chat_auto_accept_short),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun ListeningStatus(modifier: Modifier = Modifier) {
    Row(
        modifier =
            modifier
                .background(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                    shape = RoundedCornerShape(16.dp),
                )
                .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.voice_state_listening),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun ProcessingStatus(modifier: Modifier = Modifier) {
    Row(
        modifier =
            modifier
                .background(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    shape = RoundedCornerShape(16.dp),
                )
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag("chat-voice-processing"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            strokeWidth = 2.dp,
        )
        Text(
            text = stringResource(R.string.processing),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CompactContextButton(
    label: String,
    maxWidth: androidx.compose.ui.unit.Dp,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Surface(
        modifier =
            Modifier
                .widthIn(max = maxWidth)
                .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(100.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (enabled) 1f else 0.55f),
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                modifier = Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                Icons.Default.ArrowDropDown,
                contentDescription = stringResource(R.string.cd_expand_dropdown),
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

@Composable
private fun CompactContextMeter(
    tokensUsed: Long,
    contextLimit: Long,
) {
    // Session token totals can exceed the model window; the meter represents window usage.
    val displayedTokens = tokensUsed.coerceIn(0L, contextLimit)
    val fraction = displayedTokens.toFloat() / contextLimit.toFloat()
    val barColor =
        when {
            fraction >= 0.9f -> MaterialTheme.colorScheme.error
            fraction >= 0.7f -> MaterialTheme.colorScheme.tertiary
            else -> MaterialTheme.colorScheme.primary
        }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier.padding(horizontal = 2.dp),
    ) {
        LinearProgressIndicator(
            progress = { fraction },
            modifier =
                Modifier
                    .width(34.dp)
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp)),
            color = barColor,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
            // Material3 defaults round the bar's cap, gap it from the track and draw a stop dot at
            // the far end. At this size that reads as two dots instead of one bar filling L to R.
            strokeCap = StrokeCap.Butt,
            gapSize = 0.dp,
            drawStopIndicator = {},
        )
        Text(
            text = "${formatTokenCount(displayedTokens)}/${formatTokenCount(contextLimit)}",
            style = MaterialTheme.typography.labelSmall,
            fontSize = 9.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun formatTokenCount(tokens: Long): String =
    when {
        tokens >= 1_000_000 -> "%.1fM".format(tokens / 1_000_000.0)
        tokens >= 1_000 -> "%.0fk".format(tokens / 1_000.0)
        else -> tokens.toString()
    }

@Composable
private fun CompactTokenSpeed(tokensPerSecond: Double) {
    Text(
        text = stringResource(R.string.chat_token_speed, formatTokenRate(tokensPerSecond)),
        style = MaterialTheme.typography.labelSmall,
        fontSize = 9.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 2.dp),
    )
}

private fun formatTokenRate(tokensPerSecond: Double): String =
    if (tokensPerSecond >= 10.0) "%.0f".format(tokensPerSecond) else "%.1f".format(tokensPerSecond)

@Preview(showBackground = true)
@Composable
private fun ChatHomeScreenEmptyPreview() {
    AndCodeTheme {
        ChatHomeScreen(
            state = ChatUiState(backendName = "OpenCode · 1.0.0", isConnected = true),
            providers = emptyList(),
            agents = emptyList(),
            selectedProviderId = null,
            selectedModelId = null,
            selectedAgentId = null,
            runtimeTargets = emptyList(),
            selectedRuntimeId = null,
            onSelectRuntime = {},
            onSelectModel = { _, _ -> },
            onSelectAgent = {},
            onSelectQuestionAnswer = { _, _, _ -> },
            onSubmitQuestion = {},
            onSendMessage = {},
            onPermission = { _, _, _ -> },
            onAbort = {},
            onMic = {},
            onNewChat = {},
            onOpenLocalSetup = {},
            onOpenRemoteSetup = {},
            onOpenDrawer = {},
        )
    }
}

/**
 * A Codex model with the full effort range and its fast tier switched on, at phone width, to check
 * that the effort and Fast chips sit side by side and the row still fits.
 */
@Preview(showBackground = true, widthDp = 360)
@Composable
private fun ChatHomeScreenCodexFastPreview() {
    val efforts = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra")
    AndCodeTheme {
        ChatHomeScreen(
            state =
                ChatUiState(
                    backendName = "Codex",
                    isConnected = true,
                    selectedVariant = "ultra",
                    fastModeAvailable = true,
                    fastModeEnabled = true,
                    fastModeDescription = "1.5x speed, increased usage",
                ),
            providers =
                listOf(
                    OpenCodeProvider(
                        id = "openai",
                        name = "OpenAI (Codex)",
                        models =
                            mapOf(
                                "gpt-6-astra" to
                                    OpenCodeModel(
                                        id = "gpt-6-astra",
                                        providerId = "openai",
                                        name = "GPT-6-Astra",
                                        variants = efforts.associateWith { JsonPrimitive(it) },
                                    ),
                            ),
                    ),
                ),
            agents = emptyList(),
            selectedProviderId = "openai",
            selectedModelId = "gpt-6-astra",
            selectedAgentId = null,
            runtimeTargets = emptyList(),
            selectedRuntimeId = null,
            onSelectRuntime = {},
            onSelectModel = { _, _ -> },
            onSelectAgent = {},
            onSelectQuestionAnswer = { _, _, _ -> },
            onSubmitQuestion = {},
            onSendMessage = {},
            onPermission = { _, _, _ -> },
            onAbort = {},
            onMic = {},
            onNewChat = {},
            onOpenLocalSetup = {},
            onOpenRemoteSetup = {},
            onOpenDrawer = {},
        )
    }
}
