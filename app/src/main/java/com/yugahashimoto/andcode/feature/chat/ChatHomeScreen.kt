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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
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
import com.yugahashimoto.andcode.core.api.selectablePrimaryAgents
import com.yugahashimoto.andcode.core.diagnostics.StallDiagnosis
import com.yugahashimoto.andcode.core.diagnostics.StallReason
import com.yugahashimoto.andcode.core.diagnostics.explain
import com.yugahashimoto.andcode.core.diagnostics.supportingDetail
import com.yugahashimoto.andcode.core.launchSafely
import com.yugahashimoto.andcode.data.settings.SessionEffort
import com.yugahashimoto.andcode.feature.assistant.SpeechTranscriptAccumulator
import com.yugahashimoto.andcode.feature.browser.PreviewTarget
import com.yugahashimoto.andcode.feature.browser.PreviewUiState
import com.yugahashimoto.andcode.feature.workspace.GitHubAutoAttachChips
import com.yugahashimoto.andcode.feature.workspace.GitHubReference
import com.yugahashimoto.andcode.feature.workspace.WorkspaceFolders
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.ModStatusLine
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.SubscriptionRateLimit
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.runtime.local.AntigravityPermissionMode
import com.yugahashimoto.andcode.runtime.local.ClaudePermissionMode
import com.yugahashimoto.andcode.runtime.local.SystemPromptPreset
import com.yugahashimoto.andcode.ui.components.HapticEvent
import com.yugahashimoto.andcode.ui.components.RunningSpinner
import com.yugahashimoto.andcode.ui.components.SessionStatus
import com.yugahashimoto.andcode.ui.components.StatusChip
import com.yugahashimoto.andcode.ui.components.StatusDot
import com.yugahashimoto.andcode.ui.components.VolumeMeter
import com.yugahashimoto.andcode.ui.components.rememberHaptics
import com.yugahashimoto.andcode.ui.projectKeyOf
import com.yugahashimoto.andcode.ui.theme.AndCodeTheme
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * What the long-press action sheet offers for one message: its id, its text to copy,
 * whether "Edit & resend" applies, and whether "Delete from here" applies.
 */
private data class MessageActionTarget(
    val id: String,
    val text: String,
    val canEdit: Boolean,
    val canDelete: Boolean,
    /** Any message with text can be read aloud from its menu, the user's own included (#1008). */
    val canReadAloud: Boolean = text.isNotBlank(),
)

private const val DRAFT_SAVE_DEBOUNCE_MS = 400L

@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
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
    /** Asks the runtime for its agents again; the Run settings pill calls it when the list is empty. */
    onRefreshAgents: () -> Unit = {},
    agentsLoading: Boolean = false,
    selectedVariant: String? = null,
    onSelectVariant: (String?) -> Unit = {},
    /**
     * Turns Codex's fast service tier on or off. The Run settings sheet offers it only while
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
     * Switching is a per-task choice - Coding for one turn, Debug for the next - so it belongs in
     * the composer's Run settings, beside the thinking level, rather than only in settings.
     */
    systemPromptPresets: List<SystemPromptPreset> = emptyList(),
    selectedSystemPromptId: String? = null,
    onSelectSystemPrompt: (String?) -> Unit = {},
    /** The same, for Antigravity: non-null only while that runtime is the selected one. */
    antigravityPermissionMode: AntigravityPermissionMode? = null,
    onSelectAntigravityPermissionMode: (AntigravityPermissionMode) -> Unit = {},
    onSelectQuestionAnswer: (String, Int, String) -> Unit,
    onSubmitQuestion: (String) -> Unit,
    onCancelQuestion: (String) -> Unit = {},
    onDismissQuestion: (String) -> Unit = {},
    onDismissTodoBar: (String) -> Unit = {},
    /** Hides one pull request badge above the composer, by its ref key. */
    onDismissPullRequest: (String) -> Unit = {},
    autoAcceptPermissions: Boolean = false,
    /** False for a runtime that never raises permission prompts, so Run settings leaves out auto-accept. */
    supportsPermissions: Boolean = true,
    onToggleAutoAccept: (Boolean) -> Unit = {},
    supportsSteering: Boolean = false,
    onSendWithBehavior: ((String, SendBehavior) -> Unit)? = null,
    onSendAsyncReply: ((String, String) -> Boolean)? = null,
    onResolveSteer: (String, Boolean) -> Unit = { _, _ -> },
    forcesQueue: Boolean = false,
    enterToSend: Boolean = false,
    /** Whether reasoning/thinking cards should start expanded when the activity sheet opens. */
    autoExpandReasoning: Boolean = false,
    onSendMessage: (String) -> Unit,
    /** Cancels a queued prompt before it is sent. */
    onCancelQueuedMessage: (String) -> Unit = {},
    /**
     * False for a runtime that cannot delete a message server-side, so "Edit & resend" and
     * "Delete from here" are hidden.
     */
    canEditMessages: Boolean = false,
    /** Removes the last user message (and its reply) and hands its text back via [state]'s edit draft. */
    onEditLastMessage: () -> Unit = {},
    /** Removes the tapped user message and everything after it from the chat and the model's context. */
    onDeleteMessagesFrom: (String) -> Unit = {},
    onAnswerCompactionQuestion: (Boolean) -> Unit = {},
    onDismissCompactionQuestion: () -> Unit = {},
    /** True when an active runtime is selected so the "Fork session" action is offered. */
    canForkSessions: Boolean = false,
    /** Forks the active session at the tapped message id into a new chat. */
    onForkSession: (String) -> Unit = {},
    onEditDraftConsumed: () -> Unit = {},
    onPermission: (String, PermissionResponse, Boolean) -> Unit,
    onAbort: () -> Unit,
    /** Probes the quiet run again now, rather than waiting for the next scheduled check. */
    onRecheckStall: () -> Unit = {},
    quietDurationMs: (String?) -> Long? = { null },
    /** Starts reconnecting again after the automatic attempts gave up. */
    onRetryReconnect: () -> Unit = {},
    /** Re-runs the history load after it failed or timed out, instead of leaving the spinner (#652). */
    onRetryHistoryLoad: () -> Unit = {},
    onMic: () -> Unit,
    /** A long press on the mic opens the voice settings: engine, voice and reading aloud (#873). */
    onOpenVoiceSettings: () -> Unit = {},
    /** The speaker switch by the message box: read each finished answer aloud (#873). */
    readAnswersAloud: Boolean = false,
    /** Absent where the app has no reader, and the switch is left out. */
    onReadAnswersAloudChange: ((Boolean) -> Unit)? = null,
    /** True while a reply is being read aloud, so its menu offers to stop instead. */
    readingAloud: Boolean = false,
    /** Reads one reply aloud from its long-press menu (#873); absent where the app has no reader. */
    onReadAloud: ((String) -> Unit)? = null,
    onStopReadingAloud: () -> Unit = {},
    onNewChat: () -> Unit,
    onOpenLocalSetup: () -> Unit,
    onOpenRemoteSetup: () -> Unit,
    onRefreshCatalog: () -> Unit = {},
    onOpenProviderSettings: (() -> Unit)? = null,
    onOpenDrawer: () -> Unit,
    subagents: List<SubagentInfo> = emptyList(),
    onSubagentClick: (String) -> Unit = {},
    /** Opens a Codex subagent thread from a subagent activity/collab card as a read-only chat. */
    onOpenSubagent: (SubagentMeta) -> Unit = {},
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
    /** The user writes or dictates a message. */
    onComposerEdited: () -> Unit = {},
    /** Subscription quota snapshot for the selected runtime, or null when unknown/unsupported. */
    rateLimit: SubscriptionRateLimit? = null,
    supportsRateLimits: Boolean = false,
    canRefreshRateLimits: Boolean = false,
    rateLimitsRefreshing: Boolean = false,
    onRefreshRateLimits: () -> Unit = {},
    workspaces: List<WorkspaceRef> = emptyList(),
    onSelectWorkspace: (String) -> Unit = {},
    /** What the agent's mods draw above the message box, or null when nothing is drawn or the user left it off (#896). */
    modStatus: ModStatusLine? = null,
) {
    // Saved state, not plain remember: the Activity is recreated on rotation and other
    // configuration changes, and a remembered field would come back empty. The TextFieldValue
    // saver also keeps the cursor and selection, not just the string (issue #355).
    var inputValue by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(""))
    }
    var quote by rememberSaveable(state.sessionId, state.chatGeneration) { mutableStateOf<String?>(null) }
    var quoteSource by rememberSaveable(state.sessionId, state.chatGeneration) { mutableStateOf<String?>(null) }
    val input = inputValue.text
    val listState = rememberLazyListState()
    val view = LocalView.current
    val selectionReset =
        remember(view) {
            ChatSelectionReset {
                view.dismissComposerSelection()
                val selection = inputValue.selection
                if (!selection.collapsed) {
                    inputValue = inputValue.copy(selection = TextRange(selection.max))
                }
            }
        }
    var showModelPicker by remember { mutableStateOf(false) }
    val openModelPicker: () -> Unit = {
        onRefreshCatalog()
        showModelPicker = true
    }
    var showRateLimitSheet by remember { mutableStateOf(false) }
    var showChatStatistics by remember { mutableStateOf(false) }
    val errorKind = classifyChatError(state.error)
    val runtimeNotReady = errorKind == ChatErrorKind.RUNTIME_NOT_READY && state.messages.isEmpty()
    val isAtBottom = remember { mutableStateOf(true) }
    var scrollAnchor by remember { mutableStateOf(ChatScrollAnchor()) }
    val runningNow by rememberUpdatedState(state.isRunning)
    var programmaticScroll by remember { mutableStateOf(false) }
    LaunchedEffect(state.sessionId) { scrollAnchor = ChatScrollAnchor() }
    var showActionSheet by remember { mutableStateOf<MessageActionTarget?>(null) }
    var deleteFromTarget by remember { mutableStateOf<MessageActionTarget?>(null) }
    var activityGroupId by remember { mutableStateOf<String?>(null) }
    var selectedImage by remember { mutableStateOf<ChatImageSource?>(null) }
    var legacyDownload by remember { mutableStateOf<ChatImageSource?>(null) }
    val replySections = remember { ReplySections() }
    // The sub-agent groups the user opened, per chat, so switching chats and back keeps them (#942).
    val openSubagentGroups = rememberSaveable(saver = OpenGroupsSaver) { mutableStateMapOf<String, Set<String>>() }
    // A long chat opens with its latest turns; older ones come in as its list reaches the top (#830).
    // Pinned to a message, so the turns that arrive later never push the oldest shown one out.
    // The window is chosen once the history has loaded: queued bubbles and live replies can show first.
    var pinnedFirstShown by rememberSaveable(state.sessionId) { mutableStateOf<String?>(null) }
    val historyReady = !state.isLoadingHistory && state.messages.isNotEmpty()
    val openingStart = remember(state.sessionId, historyReady) { openingFirstShown(state.messages) }
    val firstShown = pinnedFirstShown ?: openingStart
    LaunchedEffect(state.sessionId, historyReady) {
        if (pinnedFirstShown == null && historyReady) pinnedFirstShown = firstShown
    }
    val shownMessages = remember(state.messages, firstShown) { state.messages.fromFirstShown(firstShown) }
    val timelineEntries =
        remember(shownMessages, state.error) {
            replySections.cut(groupConversationTimeline(shownMessages)).withoutRepeatedErrors(state.error)
        }
    val clipboardManager = LocalClipboardManager.current
    val haptics = rememberHaptics()
    val coroutineScope = rememberCoroutineScope()
    var showSlashCommands by remember { mutableStateOf(false) }
    var showSlashHelp by remember { mutableStateOf(false) }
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

    val showAttachFailure = {
        android.widget.Toast.makeText(
            context,
            R.string.attachment_load_failed,
            android.widget.Toast.LENGTH_SHORT,
        ).show()
    }
    val showNoAppForAction = {
        android.widget.Toast.makeText(
            context,
            R.string.no_app_for_action,
            android.widget.Toast.LENGTH_SHORT,
        ).show()
    }
    val attachImageUris: suspend (List<Uri>) -> Unit = { uris ->
        uris.forEach { uri ->
            val bitmap = decodeImageUri(context, uri)
            if (bitmap != null) onImageAttachment(bitmap) else showAttachFailure()
        }
    }
    // The full-size photo goes to a cache file first: TakePicturePreview only returns a small
    // thumbnail (#693). The path survives the activity being recreated while the camera is open.
    var pendingCameraPath by rememberSaveable { mutableStateOf<String?>(null) }
    val cameraLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.TakePicture(),
        ) { saved ->
            val file = pendingCameraPath?.let(::File)
            pendingCameraPath = null
            if (file != null) {
                coroutineScope.launch {
                    if (saved && file.length() > 0) attachImageUris(listOf(Uri.fromFile(file)))
                    file.delete()
                }
            }
        }
    val launchCamera = {
        runCatching { newCameraCapture(context) }
            .onSuccess { (file, uri) ->
                pendingCameraPath = file.absolutePath
                if (!cameraLauncher.launchSafely(uri)) {
                    pendingCameraPath = null
                    file.delete()
                    showNoAppForAction()
                }
            }.onFailure { showAttachFailure() }
    }
    val cameraPermissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (granted) {
                launchCamera()
            }
        }
    val galleryLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.PickMultipleVisualMedia(),
        ) { uris -> coroutineScope.launch { attachImageUris(uris) } }

    val latestMessages by rememberUpdatedState(state.messages)
    LaunchedEffect(listState, firstShown) {
        if (firstShown == SHOW_ALL_HISTORY || shownMessages.size == state.messages.size) return@LaunchedEffect
        // Only a scroll of the user's reaches the top: the list starts there before it is taken to the end.
        snapshotFlow { listState.firstVisibleItemIndex <= 1 && listState.isScrollInProgress }.first { it }
        pinnedFirstShown = earlierFirstShown(latestMessages, firstShown)
    }

    LaunchedEffect(listState) {
        snapshotFlow {
            val info = listState.layoutInfo
            ChatScrollSnapshot(
                viewport = info.toChatListViewport(),
                lastVisibleSizePx = info.visibleItemsInfo.lastOrNull()?.size,
                viewportHeightPx = info.viewportSize.height,
                scrolling = listState.isScrollInProgress,
                programmatic = programmaticScroll,
                running = runningNow,
            )
        }.collect { snapshot ->
            if (snapshot.programmatic) return@collect
            val atBottom = snapshot.viewport.isAtBottom()
            isAtBottom.value = atBottom
            val afterScroll = scrollAnchor.onUserScrollChanged(isUserScrolling = snapshot.scrolling, isAtBottom = atBottom)
            val decision =
                afterScroll.onLayoutChanged(
                    viewportHeightPx = snapshot.viewportHeightPx,
                    totalItemsCount = snapshot.viewport.totalItemsCount,
                    isAtBottom = atBottom,
                    isRunning = snapshot.running,
                )
            scrollAnchor = decision.anchor
            if (decision.shouldScroll && !snapshot.scrolling) {
                programmaticScroll = true
                try {
                    listState.scrollToBottomOfList(animate = decision.animate)
                } catch (_: CancellationException) {
                    // User touch/drag interrupts animateScroll via MutatorMutex (a
                    // CancellationException subclass). Rethrow only if this collector's own
                    // coroutine was cancelled; otherwise keep observing scroll & IME resizes.
                    currentCoroutineContext().ensureActive()
                } finally {
                    programmaticScroll = false
                }
            }
        }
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
            onComposerEdited()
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
        if (showSidePanel) {
            sessionToolsActions.onRefreshPreviewAvailability()
            sessionToolsActions.onRefreshProjectActions()
        }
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
            // The chat view model is keyed by the selected runtime, so that target runs this chat.
            val runningTarget = runtimeTargets.firstOrNull { it.id == selectedRuntimeId }
            val agentName = runningTarget?.let { target -> target.agent?.let { stringResource(it.displayNameRes) } ?: target.displayName }
            CenterAlignedTopAppBar(
                title = {
                    ChatTopBarTitle(
                        title = state.sessionTitle.ifBlank { stringResource(R.string.chat_home_title) },
                        agentName = agentName,
                        status = chatHeaderStatus(state),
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
            LaunchedEffect(showsWelcome) {
                if (showsWelcome) {
                    isAtBottom.value = true
                    scrollAnchor = ChatScrollAnchor()
                }
            }
            Box(modifier = Modifier.weight(1f).fillMaxWidth().clearChatSelectionOnTap(selectionReset)) {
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
                        CompositionLocalProvider(LocalChatSelectionReset provides selectionReset) {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(start = 16.dp, top = 12.dp - ChatRowSpacing, end = 16.dp, bottom = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(ReplyBlockSpacing),
                            ) {
                                // "Edit & resend" is offered only on the conversation's very last user
                                // message: editing an earlier one would also discard every turn after
                                // it, which is a bigger, riskier action than this affordance is meant
                                // for (see issue #269).
                                val lastUserMessageId = state.messages.lastOrNull { it.isUser }?.id
                                rows(timelineEntries, key = { it.id }, continues = { it is TimelineEntry.Body && it.continued }) { entry ->
                                    val sessionId = state.sessionId?.takeUnless { state.isReadOnly }
                                    val body = (entry as? TimelineEntry.Body)?.part?.takeIf { it.asyncQuestions.isNotEmpty() }
                                    if (body != null && sessionId != null && onSendAsyncReply != null) {
                                        AsyncQuestionCard(sessionId, body, state.isConnected) { reply ->
                                            onSendAsyncReply(sessionId, reply)
                                        }
                                        return@rows
                                    }
                                    val copyable =
                                        when (entry) {
                                            is TimelineEntry.UserMessage -> {
                                                val carried = isCarriedMessageId(entry.message.id)
                                                MessageActionTarget(
                                                    id = entry.message.id,
                                                    text = entry.message.text,
                                                    canEdit =
                                                        canEditMessages && !state.isRunning && !carried &&
                                                            entry.message.id == lastUserMessageId,
                                                    canDelete = canEditMessages && !state.isRunning && !carried,
                                                )
                                            }
                                            is TimelineEntry.Body ->
                                                MessageActionTarget(
                                                    entry.messageId,
                                                    entry.part.text,
                                                    canEdit = false,
                                                    canDelete = false,
                                                    canReadAloud = true,
                                                )
                                            is TimelineEntry.Image -> null
                                            is TimelineEntry.Activity -> null
                                            is TimelineEntry.Subagent -> null
                                            is TimelineEntry.SubagentGroup -> null
                                            is TimelineEntry.Todo -> null
                                            is TimelineEntry.Error -> null
                                            is TimelineEntry.Footer -> null
                                        }
                                    MessageActions(
                                        selectable = entry is TimelineEntry.Body,
                                        onQuote =
                                            if (state.isReadOnly) {
                                                null
                                            } else {
                                                { selected ->
                                                    quote = selected
                                                    quoteSource = entry.id
                                                    selectionReset.reset()
                                                }
                                            },
                                        clearSelection = selectionReset::reset,
                                        onOpen = copyable?.let { target -> { showActionSheet = target } },
                                        continued = entry is TimelineEntry.Body && entry.continued,
                                    ) {
                                        val chatKey = state.sessionId.orEmpty()
                                        TimelineEntryRow(
                                            entry,
                                            onOpenActivity = { activityGroupId = it },
                                            onOpenSubagent = onOpenSubagent,
                                            onImageClick = { selectedImage = it },
                                            onPreviewRequested = { url -> onPreviewRequested(PreviewTarget.Url(url)) },
                                            errorActions =
                                                ErrorCardActions(
                                                    onOpenProviderSettings,
                                                    openModelPicker,
                                                    onSendAsyncReply,
                                                    state.sessionId,
                                                ),
                                            subagentGroupOpen = entry.id in openSubagentGroups[chatKey].orEmpty(),
                                            onToggleSubagentGroup = {
                                                val open = openSubagentGroups[chatKey].orEmpty()
                                                openSubagentGroups[chatKey] = if (entry.id in open) open - entry.id else open + entry.id
                                            },
                                        )
                                    }
                                }
                                // A diagnosis or provider retry takes precedence over the running timers.
                                if (state.isRunning && state.stall != null) {
                                    row(key = "stall") {
                                        ChatStallCard(
                                            stall = state.stall,
                                            onRecheck = onRecheckStall,
                                            onStop = onAbort,
                                        )
                                    }
                                } else if (state.isRunning && state.retry != null) {
                                    // The runtime is waiting out a provider failure. Saying so beats a
                                    // "Processing" label that reads the same as a model that is just slow.
                                    row(key = "retry") { ChatRetryCard(retry = state.retry) }
                                } else if (state.isRunning && timelineEntries.isNotEmpty()) {
                                    row(key = "processing") {
                                        val timedRun = state.takeIf { it.hasIndependentRunClock() }
                                        ChatProcessingIndicator(
                                            sessionId = timedRun?.sessionId,
                                            start = timedRun?.processingStartTime(),
                                            quietDurationMs = quietDurationMs,
                                            activity =
                                                remember(state.messages, state.latestPartId) {
                                                    runActivity(state.messages, state.latestPartId)
                                                },
                                            outputTokens = remember(state.messages) { estimatedOutputTokens(state.messages) },
                                        )
                                    }
                                }
                                state.backupModelSwitch?.let { switch ->
                                    row(key = "backup-model") {
                                        StatusChip(
                                            text = stringResource(R.string.chat_backup_model_switched, switch.from, switch.to),
                                            active = false,
                                        )
                                    }
                                }
                                rows(state.permissions, key = { "permission-${it.id}" }) { permission ->
                                    PermissionCard(permission) { id, response, always ->
                                        haptics.perform(
                                            if (response == PermissionResponse.REJECT) HapticEvent.REJECT else HapticEvent.CONFIRM,
                                        )
                                        onPermission(id, response, always)
                                    }
                                }
                                rows(state.pendingQuestions, key = { "question-${it.request.id}" }) { question ->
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
                                    row { StatusChip(text = stringResource(R.string.thinking), active = true) }
                                }
                                state.error?.let { error ->
                                    row {
                                        ChatErrorCard(
                                            error = error,
                                            kind = errorKind ?: ChatErrorKind.GENERIC,
                                            reconnectStalled = state.reconnectStalled,
                                            onRetryReconnect = onRetryReconnect,
                                            historyLoadFailed = state.historyLoadFailed,
                                            onRetryHistoryLoad = onRetryHistoryLoad,
                                            onOpenLocalSetup = onOpenLocalSetup,
                                            onOpenRemoteSetup = onOpenRemoteSetup,
                                            onOpenProviderSettings = onOpenProviderSettings,
                                            onPickModel = openModelPicker,
                                            modelInUse = modelInUse(providers, selectedProviderId, selectedModelId),
                                            showBackupModelHint = state.showBackupModelHint,
                                            onSwitchAgent =
                                                if (errorKind == ChatErrorKind.RATE_LIMITED ||
                                                    errorKind == ChatErrorKind.MODEL_REGION_LOCKED ||
                                                    errorKind == ChatErrorKind.AUTH_ERROR
                                                ) {
                                                    openModelPicker
                                                } else {
                                                    null
                                                },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (!isAtBottom.value) {
                    SmallFloatingActionButton(
                        onClick = {
                            scrollAnchor = scrollAnchor.copy(stickToBottom = true)
                            isAtBottom.value = true
                            coroutineScope.launch {
                                programmaticScroll = true
                                try {
                                    listState.scrollToBottomOfList(animate = true)
                                    // The reply may have grown while the jump was animating.
                                    listState.scrollToBottomOfList(animate = false)
                                } finally {
                                    programmaticScroll = false
                                }
                            }
                        },
                        modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                    ) {
                        Icon(Icons.Default.ArrowDownward, contentDescription = stringResource(R.string.cd_scroll_to_bottom))
                    }
                }
            }

            SubagentsTrack(subagents = subagents, onSubagentClick = onSubagentClick)

            // Read from the whole chat: its latest task list may sit in turns that are not shown yet.
            val latestTodo = remember(state.messages) { latestTodoEntry(state.messages) }
            val activeTodos =
                latestTodo
                    // A file the agent deletes off its own disk, or a task list it never marks
                    // complete, never sends this app an update - so a manual dismissal, kept keyed
                    // to this specific update, is the only reliable way to close the bar.
                    ?.takeIf { it.id != state.dismissedTodoBarId }
                    ?.todos
                    ?.takeIf { list -> list.any { it.status != "completed" } }
            if (activeTodos != null && latestTodo != null) {
                StickyTodoBar(
                    todos = activeTodos,
                    onDismiss = { onDismissTodoBar(latestTodo.id) },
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

            if (!runtimeNotReady && state.isReadOnly) {
                SubagentReadOnlyBar()
            } else if (!runtimeNotReady) {
                modStatus?.let { ModStatusBar(it) }
                quote?.let { text ->
                    QuotePreview(
                        text = text,
                        onLocate = {
                            val index = timelineEntries.indexOfFirst { it.id == quoteSource }
                            if (index >= 0) {
                                scrollAnchor = scrollAnchor.copy(stickToBottom = false)
                                coroutineScope.launch { listState.animateScrollToItem(index) }
                            }
                        },
                        onRemove = {
                            quote = null
                            quoteSource = null
                        },
                    )
                }
                val hasContent = quote != null || input.isNotBlank() || state.attachments.isNotEmpty()
                val selectedModel = providers.firstOrNull { it.id == selectedProviderId }?.models?.get(selectedModelId)
                ChatComposer(
                    hasContent = hasContent,
                    inputValue = inputValue,
                    onInputValueChange = {
                        if (it.text != input && it.text.isNotBlank()) onComposerEdited()
                        inputValue = it
                        showSlashCommands = it.text.startsWith("/")
                    },
                    isRunning = state.isRunning,
                    onSend = { mode ->
                        if (hasContent) {
                            val outgoing = quotedPrompt(quote, input)
                            haptics.perform(HapticEvent.CONFIRM)
                            if (mode == null || onSendWithBehavior == null) {
                                onSendMessage(outgoing)
                            } else {
                                onSendWithBehavior(outgoing, mode)
                            }
                            quote = null
                            quoteSource = null
                            inputValue = TextFieldValue("")
                            showSlashCommands = false
                        }
                    },
                    queuedMessages = state.queuedMessages,
                    onCancelQueuedMessage = onCancelQueuedMessage,
                    onAbort = onAbort,
                    onMic = onMic,
                    onOpenVoiceSettings = onOpenVoiceSettings,
                    readAnswersAloud = readAnswersAloud,
                    readingAloud = readingAloud,
                    onStopReadingAloud = onStopReadingAloud,
                    onReadAnswersAloudChange = onReadAnswersAloudChange,
                    isListening = state.isListening,
                    isSpeechProcessing = state.isSpeechProcessing,
                    modelLabel = composerModelLabel(state, providers, selectedModel?.name ?: selectedModelId),
                    onModelChipClick = openModelPicker,
                    agents = agents,
                    selectedAgentId = selectedAgentId,
                    onSelectAgent = onSelectAgent,
                    onRefreshAgents = onRefreshAgents,
                    agentsLoading = agentsLoading,
                    isCodex = selectedRuntimeId == LocalAgent.CODEX.targetId,
                    defaultEffort = selectedModel?.codexDefaultEffort,
                    thinkingOptions = selectedModel?.variants?.keys?.toList() ?: emptyList(),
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
                    supportsSteering = supportsSteering,
                    unconfirmedSteer = state.unconfirmedSteer,
                    onResolveSteer = onResolveSteer,
                    forcesQueue = forcesQueue,
                    enterToSend = enterToSend,
                    contextTokensUsed = state.contextTokensUsed,
                    contextLimit = state.contextWindowSize.takeIf { it > 0L } ?: selectedModel?.limit?.context ?: 0L,
                    tokensPerSecond = state.connectionQuality?.tokensPerSecond ?: 0.0,
                    showSlashCommands = showSlashCommands,
                    slashCommands = state.slashCommands,
                    slashSkills = state.slashSkills,
                    onSlashCommandSelect = { suggestion ->
                        showSlashCommands = false
                        if (suggestion !is SlashSuggestion.App) {
                            val completed = suggestion.name + " "
                            inputValue = TextFieldValue(completed, TextRange(completed.length))
                        } else {
                            inputValue = TextFieldValue("")
                            when (suggestion.command.action) {
                                SlashAction.NEW_CHAT, SlashAction.CLEAR -> onNewChat()
                                SlashAction.MODEL -> openModelPicker()
                                SlashAction.HELP -> showSlashHelp = true
                                // The composer opens these pickers itself.
                                SlashAction.AGENT, SlashAction.ATTACH -> Unit
                            }
                        }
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
                            launchCamera()
                        } else {
                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        }
                    },
                    onGalleryLaunch = {
                        val launched =
                            galleryLauncher.launchSafely(
                                androidx.activity.result.PickVisualMediaRequest(
                                    ActivityResultContracts.PickVisualMedia.ImageOnly,
                                ),
                            )
                        if (!launched) showNoAppForAction()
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
                    // Tapping the context meter opens the chat's statistics (#1032).
                    onContextMeterClick = { showChatStatistics = true },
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

    if (showChatStatistics) {
        ChatStatisticsSheet(
            usage = state.sessionUsage,
            messages = state.messages,
            onDismiss = { showChatStatistics = false },
        )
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

    if (showSlashHelp) {
        SlashHelpDialog(onDismiss = { showSlashHelp = false })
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
            },
            favoriteModelKeys = favoriteModelKeys,
            recentModelKeys = recentModelKeys,
            hiddenModelKeys = hiddenModelKeys,
            onToggleFavorite = onToggleFavorite,
            midConversation = state.messages.isNotEmpty(),
            backupModelKeys = state.backupModelKeys,
            onConnectProvider =
                onOpenProviderSettings?.let { open ->
                    {
                        showModelPicker = false
                        open()
                    }
                },
            onDismiss = { showModelPicker = false },
        )
    }

    activityGroupId?.let { groupId ->
        // The card's id came from the shown turns, so it is looked up there (#830).
        val parts = findActivityParts(shownMessages, groupId)
        if (parts.isNotEmpty()) {
            AssistantActivitySheet(
                parts = parts,
                autoExpandReasoning = autoExpandReasoning,
                onDismiss = { activityGroupId = null },
                onOpenDiff = onOpenPatchDiff,
                onOpenSubagent = { meta ->
                    activityGroupId = null
                    onOpenSubagent(meta)
                },
            )
        }
    }

    state.patchDiff?.let { patchDiff ->
        ChatDiffDialog(state = patchDiff, onDismiss = onDismissPatchDiff)
    }

    showActionSheet?.let { target ->
        val forkAllowed = canForkSessions && !state.isReadOnly
        val forkIdle = forkAllowed && !state.isRunning
        val forkCarried = isCarriedMessageId(target.id)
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
                if (target.canReadAloud && onReadAloud != null) {
                    DropdownMenuItem(
                        text = {
                            Text(stringResource(if (readingAloud) R.string.action_stop_reading_aloud else R.string.action_read_aloud))
                        },
                        onClick = {
                            if (readingAloud) onStopReadingAloud() else onReadAloud(target.text)
                            showActionSheet = null
                        },
                    )
                }
                if (forkIdle && !forkCarried) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_fork_session)) },
                        onClick = {
                            onForkSession(target.id)
                            haptics.perform(HapticEvent.TICK)
                            showActionSheet = null
                        },
                    )
                }
                if (target.canEdit && !state.isReadOnly) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_edit_message)) },
                        onClick = {
                            onEditLastMessage()
                            showActionSheet = null
                        },
                    )
                }
                if (target.canDelete && !state.isReadOnly) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(R.string.action_delete_from_here),
                                color = MaterialTheme.colorScheme.error,
                            )
                        },
                        onClick = {
                            deleteFromTarget = target
                            showActionSheet = null
                        },
                    )
                }
            }
        }
    }

    if (state.compactionQuestion != null) {
        AlertDialog(
            onDismissRequest = onDismissCompactionQuestion,
            title = { Text(stringResource(R.string.compaction_question_title)) },
            text = { Text(stringResource(R.string.compaction_question_body)) },
            confirmButton = {
                TextButton(onClick = { onAnswerCompactionQuestion(true) }) {
                    Text(stringResource(R.string.compaction_question_compact))
                }
            },
            dismissButton = {
                TextButton(onClick = { onAnswerCompactionQuestion(false) }) {
                    Text(stringResource(R.string.compaction_question_send))
                }
            },
        )
    }

    deleteFromTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteFromTarget = null },
            title = { Text(stringResource(R.string.delete_message_from_here_title)) },
            text = { Text(stringResource(R.string.delete_message_from_here_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteMessagesFrom(target.id)
                        deleteFromTarget = null
                    },
                ) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteFromTarget = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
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
                    if (!imageSaveLauncher.launchSafely(safeImageFilename(it))) {
                        legacyDownload = null
                        showNoAppForAction()
                    }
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
    // The longest workspace containing the active folder owns it: a session moved into a
    // `.worktree/<branch>` leaf of the repository is still that repository's chat.
    val matched =
        workspaces
            .map { WorkspaceFolders.normalize(it.path) to it }
            .filter { (path, _) ->
                normalized == path || WorkspaceFolders.prefixOwnsFolder(path, normalized)
            }
            .maxByOrNull { it.first.length }
            ?.second
    val fallbackPath = projectKeyOf(normalized).takeIf { it.isNotBlank() } ?: normalized
    return matched?.name?.takeIf { it.isNotBlank() } ?: WorkspaceFolders.displayName(fallbackPath)
}

/**
 * Whether the chat's run needs the user, is working, or is idle, for the dot in the top bar. An
 * approval comes first: a run that is blocked on one is also still running.
 */
internal fun chatHeaderStatus(state: ChatUiState): SessionStatus =
    when {
        state.permissions.isNotEmpty() -> SessionStatus.PERMISSION
        state.isRunning -> SessionStatus.RUNNING
        state.isConnected -> SessionStatus.WAITING
        else -> SessionStatus.IDLE
    }

@Composable
private fun ChatTopBarTitle(
    title: String,
    agentName: String?,
    status: SessionStatus,
    projectLabel: String?,
    workspaces: List<WorkspaceRef>,
    selectedWorkspacePath: String?,
    canSwitchProject: Boolean,
    onSelectWorkspace: (String) -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = title,
            style =
                if (projectLabel != null || agentName != null) {
                    MaterialTheme.typography.titleMedium
                } else {
                    MaterialTheme.typography.titleLarge
                },
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        // One quiet line under the title: whether the run is working or needs you, which agent
        // runs it, then the project. A glance at the top says if the run you left is still going.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (agentName != null) {
                ChatAgentStatus(agentName = agentName, status = status)
            }
            if (agentName != null && projectLabel != null) {
                Text(
                    text = "·",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
            if (projectLabel != null) {
                ChatProjectLabel(
                    projectLabel = projectLabel,
                    workspaces = workspaces,
                    selectedWorkspacePath = selectedWorkspacePath,
                    canSwitchProject = canSwitchProject,
                    onSelectWorkspace = onSelectWorkspace,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
    }
}

@Composable
private fun ChatAgentStatus(
    agentName: String,
    status: SessionStatus,
) {
    val statusLabel =
        stringResource(
            when (status) {
                SessionStatus.PERMISSION -> R.string.chat_status_needs_approval
                SessionStatus.RUNNING -> R.string.chat_status_running
                SessionStatus.WAITING -> R.string.chat_status_connected
                else -> R.string.chat_status_disconnected
            },
        )
    Row(
        // Read as one item, "Claude Code, Running": the dot alone says it only by its colour.
        modifier =
            Modifier
                .semantics(mergeDescendants = true) { stateDescription = statusLabel }
                .testTag("chat-agent-status"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // A fixed slot, as wide as the running spinner, so the centred line does not shift sideways
        // as the state changes. The spinner's own progress semantics would be a second stop for
        // TalkBack, after the row has already said "Running".
        Box(modifier = Modifier.size(12.dp), contentAlignment = Alignment.Center) {
            StatusDot(status = status, size = 6.dp, modifier = Modifier.clearAndSetSemantics {})
        }
        Text(
            text = agentName,
            // A remote server's name can be long; capped so that on a 360 dp phone the project
            // beside it, which a new chat taps to switch, keeps room for its folder and a few letters.
            modifier = Modifier.widthIn(max = 112.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ChatProjectLabel(
    projectLabel: String,
    workspaces: List<WorkspaceRef>,
    selectedWorkspacePath: String?,
    canSwitchProject: Boolean,
    onSelectWorkspace: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var projectMenuExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(canSwitchProject) {
        if (!canSwitchProject) projectMenuExpanded = false
    }
    Box(modifier = modifier) {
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

@Suppress("LongMethod", "LongParameterList")
@Composable
private fun ChatErrorCard(
    error: String,
    kind: ChatErrorKind,
    reconnectStalled: Boolean,
    onRetryReconnect: () -> Unit,
    onOpenLocalSetup: () -> Unit,
    onOpenRemoteSetup: () -> Unit,
    onOpenProviderSettings: (() -> Unit)?,
    onSwitchAgent: (() -> Unit)? = null,
    historyLoadFailed: Boolean = false,
    onRetryHistoryLoad: () -> Unit = {},
    /** Opens the model picker, offered first when another model is the way out (#989). */
    onPickModel: (() -> Unit)? = null,
    /** The model the chat is on, shown with such an error so it is visible which one hit it. */
    modelInUse: String? = null,
    /** True on a rate limit with no backup model set, to say how one is added (#1081). */
    showBackupModelHint: Boolean = false,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            val guided = guidedErrorText(kind)
            if (guided != null) {
                Text(
                    text = stringResource(guided.first),
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(guided.second),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (modelInUse != null && kind.picksAnotherModel()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.chat_error_model_in_use, modelInUse),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (onPickModel != null && kind.picksAnotherModel()) {
                    GuidedErrorActions(onPickModel, onOpenProviderSettings)
                } else if (onSwitchAgent != null) {
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = onSwitchAgent) {
                        Text(stringResource(R.string.chat_error_switch_agent))
                    }
                    if (onOpenProviderSettings != null) {
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(onClick = onOpenProviderSettings) {
                            Text(stringResource(R.string.chat_error_zen_free_tier_action))
                        }
                    }
                } else if (onOpenProviderSettings != null) {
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
            } else if (kind == ChatErrorKind.TRANSIENT_CONNECTION && reconnectStalled) {
                Text(
                    text = stringResource(R.string.chat_reconnect_stalled),
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onRetryReconnect) {
                    Text(stringResource(R.string.chat_reconnect_retry))
                }
            } else if (kind == ChatErrorKind.TRANSIENT_CONNECTION) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    RunningSpinner(size = 16.dp)
                    Text(
                        text = stringResource(R.string.chat_reconnecting),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (historyLoadFailed) {
                    HistoryLoadRetryButton(onRetryHistoryLoad)
                }
            } else {
                Text(text = error, color = MaterialTheme.colorScheme.error)
                if (historyLoadFailed) {
                    HistoryLoadRetryButton(onRetryHistoryLoad)
                }
                if (onSwitchAgent != null && (kind == ChatErrorKind.RATE_LIMITED || kind == ChatErrorKind.AUTH_ERROR)) {
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = onSwitchAgent) {
                        Text(stringResource(R.string.chat_error_switch_agent))
                    }
                }
                BackupModelHint(show = showBackupModelHint && kind == ChatErrorKind.RATE_LIMITED)
            }
        }
    }
}

/** The Try again button offered when the initial transcript read failed or timed out (#652). */
@Composable
private fun HistoryLoadRetryButton(onRetry: () -> Unit) {
    Spacer(Modifier.height(8.dp))
    OutlinedButton(onClick = onRetry) {
        Text(stringResource(R.string.chat_reconnect_retry))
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
    // OpenCode also retries an exhausted free allowance, which only clears after a while, so the
    // card says so and how to go on rather than only that it is trying again (#1084).
    val freeQuota = retry.waitsOnFreeQuota()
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
                    text = stringResource(if (freeQuota) R.string.chat_error_zen_free_quota_title else R.string.chat_retry_title),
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
                text = stringResource(if (freeQuota) R.string.chat_error_zen_free_quota_body else R.string.chat_retry_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatComposer(
    hasContent: Boolean,
    inputValue: TextFieldValue,
    onInputValueChange: (TextFieldValue) -> Unit,
    isRunning: Boolean,
    onSend: (SendBehavior?) -> Unit,
    queuedMessages: List<QueuedMessageUi> = emptyList(),
    onCancelQueuedMessage: (String) -> Unit = {},
    onAbort: () -> Unit,
    onMic: () -> Unit,
    /** A long press on the mic opens the voice settings: engine, voice and reading aloud (#873). */
    onOpenVoiceSettings: () -> Unit = {},
    readAnswersAloud: Boolean,
    // While an answer is read aloud, the speaker becomes a Stop that leaves the setting as it is (#873).
    readingAloud: Boolean = false,
    onStopReadingAloud: () -> Unit = {},
    onReadAnswersAloudChange: ((Boolean) -> Unit)?,
    isListening: Boolean,
    isSpeechProcessing: Boolean,
    modelLabel: String,
    onModelChipClick: () -> Unit,
    agents: List<OpenCodeAgent>,
    selectedAgentId: String?,
    onSelectAgent: (String) -> Unit,
    onRefreshAgents: () -> Unit,
    agentsLoading: Boolean = false,
    isCodex: Boolean,
    defaultEffort: String?,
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
    supportsSteering: Boolean,
    unconfirmedSteer: ChatMessage?,
    onResolveSteer: (String, Boolean) -> Unit,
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
    onContextMeterClick: (() -> Unit)? = null,
) {
    val input = inputValue.text
    val voiceActive = isListening || isSpeechProcessing
    var showAttachMenu by remember { mutableStateOf(false) }
    var showRunSettings by remember { mutableStateOf(false) }
    val openRunSettings = {
        showRunSettings = true
        // Opening the sheet on an OpenCode runtime whose agents never loaded retries the load, as
        // tapping the old mode chip did.
        // Claude Code and Antigravity show a permission mode there instead of agents.
        val showsAgents = !isCodex && claudePermissionMode == null && antigravityPermissionMode == null
        if (showsAgents && agents.selectablePrimaryAgents().isEmpty() && !agentsLoading) {
            onRefreshAgents()
        }
    }
    // App commands run here instead of reaching the agent (issue #758). The agent and attach pickers
    // live in this composer, so it opens them; the caller clears the input and runs the rest.
    val selectSlashSuggestion: (SlashSuggestion) -> Unit = { suggestion ->
        when ((suggestion as? SlashSuggestion.App)?.command?.action) {
            SlashAction.AGENT -> openRunSettings()
            SlashAction.ATTACH -> showAttachMenu = true
            else -> Unit
        }
        onSlashCommandSelect(suggestion)
    }
    // Sending a bare app command typed in full runs it, as picking it from the popup does.
    val sendOrRunSlashCommand: (SendBehavior?) -> Unit = { behavior ->
        val appCommand = SlashCommandRegistry.appCommandFor(input, slashCommands, slashSkills)
        if (appCommand != null) selectSlashSuggestion(SlashSuggestion.App(appCommand)) else onSend(behavior)
    }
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

    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val imeVisible by remember(imeInsets, density) {
        derivedStateOf { imeInsets.getBottom(density) > 0 }
    }

    // Union navigationBars and ime so the composer pads by max(navBar, ime) and never sums both
    // insets when the keyboard is open. MainActivity disables decorFitsSystemWindows so adjustResize
    // does not shrink the window a second time underneath this padding.
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(horizontal = 10.dp, vertical = if (imeVisible) 4.dp else 8.dp),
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
                                onClick = { selectSlashSuggestion(suggestion) },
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

        unconfirmedSteer?.let { message ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(
                        R.string.steer_unconfirmed,
                        message.text.ifBlank { message.attachments.firstOrNull()?.filename.orEmpty() },
                    ),
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = { onResolveSteer(message.id, false) }) { Text(stringResource(R.string.cancel)) }
                TextButton(
                    enabled = input.isEmpty() && attachments.isEmpty(),
                    onClick = { onResolveSteer(message.id, true) },
                ) { Text(stringResource(R.string.edit_description)) }
            }
        }

        if (queuedMessages.isNotEmpty()) {
            QueuedMessagesBar(
                queuedMessages = queuedMessages,
                onCancel = onCancelQueuedMessage,
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }

        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .dismissComposerMenuOnTap(LocalView.current, baseTextToolbar),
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
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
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
                                    .testTag(COMPOSER_INPUT_TAG)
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
                                            sendOrRunSlashCommand(null)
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
                    // Held inside a weighted container so a long model name ellipsizes on narrow
                    // phones instead of pushing the send and stop buttons past the right edge.
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        CompactContextButton(
                            label = modelLabel,
                            maxWidth = 168.dp,
                            onClick = onModelChipClick,
                        )
                    }
                    if (isListening) {
                        VolumeMeter(amplitude = 0.5f, idle = true)
                    }
                    if (readingAloud) {
                        StopReadingAloudButton(onClick = onStopReadingAloud)
                    } else if (onReadAnswersAloudChange != null) {
                        ReadAnswersAloudToggle(checked = readAnswersAloud, onCheckedChange = onReadAnswersAloudChange)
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
                        val haptics = rememberHaptics()
                        val openVoiceSettingsLabel = stringResource(R.string.voice_settings_row)
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxSize()
                                    .combinedClickable(
                                        role = Role.Button,
                                        onLongClickLabel = openVoiceSettingsLabel,
                                        onLongClick = {
                                            haptics.perform(HapticEvent.LONG_PRESS)
                                            onOpenVoiceSettings()
                                        },
                                        onClick = onMic,
                                    ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                if (voiceActive) Icons.Default.Stop else Icons.Default.Mic,
                                contentDescription =
                                    stringResource(if (voiceActive) R.string.stop_run else R.string.voice),
                                modifier = Modifier.size(21.dp),
                                tint = micContentColor,
                            )
                        }
                    }
                    ComposerAction(
                        isRunning = isRunning,
                        hasContent = hasContent,
                        supportsSteering = supportsSteering,
                        forcesQueue = forcesQueue,
                        onSend = sendOrRunSlashCommand,
                        onAbort = onAbort,
                    )
                }
            }
        }
        Spacer(Modifier.height(if (imeVisible) 4.dp else 6.dp))
        val runSettings =
            RunSettings(
                agents = agents,
                selectedAgentId = selectedAgentId,
                agentsLoading = agentsLoading,
                permissionMode =
                    when {
                        // Claude Code has a single agent and decides permissions per session, so the
                        // mode section selects the permission mode. Auto-accept is an OpenCode concept
                        // and has no meaning here, so the sheet leaves it out.
                        claudePermissionMode != null ->
                            PermissionModeSelection(
                                selectedId = claudePermissionMode.cliValue,
                                selectedLabelRes = claudePermissionMode.labelRes,
                                options = ClaudePermissionMode.entries.map { PermissionModeOption(it.cliValue, it.labelRes) },
                                onSelect = { id -> onSelectClaudePermissionMode(ClaudePermissionMode.fromCliValue(id)) },
                            )
                        // Antigravity decides the same way. Its modes were once offered through the
                        // agent chip, where the globally remembered agent id overrode the mode settings
                        // chose; the choice now comes from - and goes back to - that same setting.
                        antigravityPermissionMode != null ->
                            PermissionModeSelection(
                                selectedId = antigravityPermissionMode.cliValue,
                                selectedLabelRes = antigravityPermissionMode.labelRes,
                                options = AntigravityPermissionMode.entries.map { PermissionModeOption(it.cliValue, it.labelRes) },
                                onSelect = { id -> onSelectAntigravityPermissionMode(AntigravityPermissionMode.fromCliValue(id)) },
                            )
                        else -> null
                    },
                supportsAutoAccept = supportsPermissions,
                autoAccept = autoAcceptPermissions,
                isCodex = isCodex,
                defaultEffort = defaultEffort,
                thinkingOptions = thinkingOptions,
                selectedThinking = selectedVariant,
                fastModeAvailable = fastModeAvailable,
                fastModeEnabled = fastModeEnabled,
                fastModeDescription = fastModeDescription,
                systemPromptPresets = systemPromptPresets,
                selectedSystemPromptId = selectedSystemPromptId,
            )
        if (showRunSettings) {
            RunSettingsSheet(
                settings = runSettings,
                actions =
                    RunSettingsActions(
                        onSelectAgent = onSelectAgent,
                        onRefreshAgents = onRefreshAgents,
                        onToggleAutoAccept = onToggleAutoAccept,
                        onSelectThinking = onSelectVariant,
                        onToggleFastMode = onToggleFastMode,
                        onSelectSystemPrompt = onSelectSystemPrompt,
                    ),
                onDismiss = { showRunSettings = false },
            )
        }
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                // Still scrollable: the run-settings chip names the mode and thinking level, and with
                // the context meter and token speed beside it a narrow phone can run out of width.
                modifier =
                    Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                RunSettingsChip(
                    settings = runSettings,
                    onClick = openRunSettings,
                )
                if (contextLimit > 0L) {
                    CompactContextMeter(
                        tokensUsed = contextTokensUsed,
                        contextLimit = contextLimit,
                        onClick = onContextMeterClick,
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

private const val MAX_VISIBLE_QUEUED_MESSAGES = 3

@Composable
private fun QueuedMessagesBar(
    queuedMessages: List<QueuedMessageUi>,
    onCancel: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val visibleMessages = queuedMessages.take(MAX_VISIBLE_QUEUED_MESSAGES)
    val overflowCount = (queuedMessages.size - visibleMessages.size).coerceAtLeast(0)
    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .testTag("queued-messages-bar"),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Schedule,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = stringResource(R.string.queued_messages_header, queuedMessages.size),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.height(4.dp))
            visibleMessages.forEachIndexed { index, item ->
                if (index > 0) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    )
                }
                val preview =
                    item.text
                        .replace('\n', ' ')
                        .trim()
                        .ifEmpty { stringResource(R.string.queued_message_attachment_fallback) }
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "${index + 1}. $preview",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color =
                            if (index == 0) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                    )
                    IconButton(
                        onClick = { onCancel(item.id) },
                        modifier =
                            Modifier
                                .size(32.dp)
                                .testTag("cancel-queued-message-${item.id}"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.cd_cancel_queued_message),
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (overflowCount > 0) {
                Text(
                    text = stringResource(R.string.queued_messages_more, overflowCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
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
    onClick: (() -> Unit)? = null,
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
    val openLabel = stringResource(R.string.chat_stats_open)
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier =
            Modifier
                .then(if (onClick != null) Modifier.clickable(onClickLabel = openLabel, onClick = onClick) else Modifier)
                .padding(horizontal = 2.dp)
                .testTag("chat-context-meter"),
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

@Preview(showBackground = true, widthDp = 360)
@Composable
private fun ChatHomeScreenQueuedPreview() {
    AndCodeTheme {
        ChatHomeScreen(
            state =
                ChatUiState(
                    backendName = "Antigravity",
                    isConnected = true,
                    isRunning = true,
                    queuedMessages =
                        listOf(
                            QueuedMessageUi("q1", "Fix the layout so the stop button stays visible"),
                            QueuedMessageUi("q2", "Run the tests to verify"),
                        ),
                ),
            providers = emptyList(),
            agents = emptyList(),
            selectedProviderId = null,
            selectedModelId = null,
            selectedAgentId = null,
            runtimeTargets = emptyList(),
            selectedRuntimeId = null,
            forcesQueue = true,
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
 * that the Run settings pill naming both still fits the row.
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
                    selectedProviderId = "openai",
                    selectedModelId = "gpt-6-astra",
                    effort = SessionEffort("openai", "gpt-6-astra", "ultra"),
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
