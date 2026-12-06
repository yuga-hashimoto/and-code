package com.yugahashimoto.andcode.feature.workspace

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.feature.terminal.DevServer
import com.yugahashimoto.andcode.feature.terminal.DevServerStatus
import com.yugahashimoto.andcode.feature.terminal.StyledLine
import com.yugahashimoto.andcode.feature.terminal.TerminalKey
import com.yugahashimoto.andcode.feature.terminal.TerminalStyle
import com.yugahashimoto.andcode.feature.terminal.TerminalTextCopy
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily
import kotlinx.coroutines.launch

private val TerminalBackground = Color(0xFF1A1A2E)
private val AccentColor = Color(0xFF4EC9B0)
private val OutputColor = Color(0xFFD4D4D4)
private val ErrorColor = Color(0xFFF44747)
private val SystemColor = Color(0xFFDCDCAA)
private val OutputPadding = 8.dp
private val OutputTextStyle = TextStyle(fontFamily = CodeFontFamily, fontSize = 12.sp)

@Composable
fun TerminalScreen(
    state: TerminalUiState,
    onOpen: (columns: Int, rows: Int) -> Unit,
    onInputChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onKey: (TerminalKey) -> Unit,
    onPaste: (String) -> Unit,
    onRestart: () -> Unit,
    onClear: () -> Unit,
    /** Opens a server the shell started (its [DevServer.url]) in the in-app browser. */
    onOpenServer: (url: String) -> Unit,
) {
    val running = state.status == TerminalStatus.RUNNING
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    // Whoever types, presses a key or clears wants to see what happens next, wherever they had
    // scrolled to; only scrolling away by hand stops the view from following.
    var followOutput by remember { mutableStateOf(true) }
    // Selection mode wraps the output in a SelectionContainer and freezes auto-follow so the user
    // can drag system selection handles without new output pulling the list away.
    var selectMode by remember { mutableStateOf(false) }
    // Paint TerminalBackground edge-to-edge first, then apply the safe-drawing insets (system bars,
    // display cutout and IME) once, so the toolbar clears the status bar and the key row + input
    // bar track the soft keyboard in one layout pass without exposing the window background.
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .background(TerminalBackground)
                .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        TerminalToolbar(
            state = state,
            selectMode = selectMode,
            onToggleSelect = { selectMode = !selectMode },
            onCopyAll = {
                val copied = TerminalTextCopy.plainOutput(state.lines)
                if (copied.text.isEmpty()) {
                    Toast.makeText(context, R.string.terminal_nothing_to_copy, Toast.LENGTH_SHORT).show()
                } else {
                    clipboard.setText(AnnotatedString(copied.text))
                    val message =
                        if (copied.truncated) {
                            context.getString(R.string.terminal_copied_last_lines, copied.lineCount)
                        } else {
                            context.getString(R.string.terminal_output_copied)
                        }
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            },
            onRestart = {
                selectMode = false
                onRestart()
            },
            onClear = {
                selectMode = false
                followOutput = true
                onClear()
            },
        )
        TerminalServers(servers = state.servers, onOpen = onOpenServer)
        TerminalOutput(
            state = state,
            followOutput = followOutput,
            selectMode = selectMode,
            onFollowOutputChange = { followOutput = it },
            onCopyLine = { line ->
                val text = TerminalTextCopy.plainLine(line)
                if (text.isNotEmpty()) {
                    clipboard.setText(AnnotatedString(text))
                    Toast.makeText(context, R.string.terminal_line_copied, Toast.LENGTH_SHORT).show()
                }
            },
            onOpen = onOpen,
            modifier = Modifier.weight(1f),
        )
        TerminalKeyRow(
            enabled = running,
            onKey = {
                selectMode = false
                followOutput = true
                onKey(it)
            },
            onPaste = {
                // Read the clipboard only when the user taps Paste: polling it on recomposition
                // would trigger Android 12+'s clipboard-access toast on every frame.
                val text = clipboard.getText()?.text.orEmpty()
                if (text.isEmpty()) {
                    Toast.makeText(context, R.string.terminal_clipboard_empty, Toast.LENGTH_SHORT).show()
                } else {
                    selectMode = false
                    followOutput = true
                    onPaste(text)
                }
            },
        )
        TerminalInput(
            value = state.currentInput,
            enabled = running,
            onValueChange = onInputChange,
            onSubmit = {
                selectMode = false
                followOutput = true
                onSubmit()
            },
        )
    }
}

@Composable
private fun TerminalToolbar(
    state: TerminalUiState,
    selectMode: Boolean,
    onToggleSelect: () -> Unit,
    onCopyAll: () -> Unit,
    onRestart: () -> Unit,
    onClear: () -> Unit,
) {
    val message =
        when (state.status) {
            TerminalStatus.IDLE, TerminalStatus.STARTING -> stringResource(R.string.terminal_starting)
            TerminalStatus.RUNNING -> if (selectMode) stringResource(R.string.terminal_select_hint) else null
            TerminalStatus.EXITED -> stringResource(R.string.terminal_session_ended, state.exitCode ?: 0)
            TerminalStatus.FAILED ->
                when (state.failure) {
                    TerminalFailure.NOT_INSTALLED -> stringResource(R.string.terminal_not_installed)
                    TerminalFailure.START_FAILED, null ->
                        listOfNotNull(stringResource(R.string.terminal_start_failed), state.failureDetail).joinToString(" ")
                }
        }
    val messageColor =
        when {
            state.status == TerminalStatus.FAILED -> ErrorColor
            state.status == TerminalStatus.RUNNING && selectMode -> AccentColor
            else -> SystemColor
        }
    val canRestart = state.status == TerminalStatus.EXITED || state.status == TerminalStatus.FAILED
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = OutputPadding, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = message.orEmpty(),
            modifier = Modifier.weight(1f),
            color = messageColor,
            style = OutputTextStyle,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (canRestart) {
            TextButton(onClick = onRestart) {
                Text(stringResource(R.string.terminal_restart), color = AccentColor)
            }
        }
        IconButton(onClick = onToggleSelect) {
            Icon(
                Icons.Default.SelectAll,
                contentDescription = stringResource(if (selectMode) R.string.cd_terminal_select_done else R.string.cd_terminal_select),
                tint = if (selectMode) AccentColor else Color.White.copy(alpha = 0.7f),
            )
        }
        IconButton(onClick = onCopyAll) {
            Icon(
                Icons.Default.ContentCopy,
                contentDescription = stringResource(R.string.cd_terminal_copy_all),
                tint = Color.White.copy(alpha = 0.7f),
            )
        }
        IconButton(onClick = onClear) {
            Icon(
                Icons.Default.DeleteSweep,
                contentDescription = stringResource(R.string.cd_clear_terminal),
                tint = Color.White.copy(alpha = 0.7f),
            )
        }
    }
}

@Composable
private fun TerminalServers(
    servers: List<DevServer>,
    onOpen: (url: String) -> Unit,
) {
    if (servers.isEmpty()) return
    // Scrolls sideways instead of wrapping: a few servers fit, and the output below keeps its height.
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = OutputPadding, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        servers.forEach { server -> TerminalServerChip(server = server, onOpen = { onOpen(server.url) }) }
    }
}

@Composable
private fun TerminalServerChip(
    server: DevServer,
    onOpen: () -> Unit,
) {
    val running = server.status == DevServerStatus.RUNNING
    val color = if (running) AccentColor else Color.White.copy(alpha = 0.5f)
    val description =
        stringResource(if (running) R.string.cd_terminal_server_open else R.string.cd_terminal_server_stopped, server.port)
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier =
            Modifier
                .testTag("terminal-server-${server.port}")
                // The chip is drawn smaller than a finger; the touch target is not.
                .minimumInteractiveComponentSize()
                .heightIn(min = 32.dp)
                .clip(shape)
                .border(1.dp, color, shape)
                // Only a server that answers has a page to open; a stopped one is just a status.
                .then(if (running) Modifier.clickable(role = Role.Button, onClick = onOpen) else Modifier)
                .semantics(mergeDescendants = true) { contentDescription = description }
                .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.size(8.dp).background(color, CircleShape))
        Spacer(modifier = Modifier.width(8.dp))
        // A port is a number, not text: in a right-to-left language the colon must stay in front of it.
        Text(text = ":${server.port}", color = color, style = OutputTextStyle.copy(textDirection = TextDirection.Ltr))
        if (!running) {
            Spacer(modifier = Modifier.width(8.dp))
            Text(text = stringResource(R.string.terminal_server_stopped), color = color, style = OutputTextStyle)
        }
    }
}

@Composable
private fun TerminalOutput(
    state: TerminalUiState,
    followOutput: Boolean,
    selectMode: Boolean,
    onFollowOutputChange: (Boolean) -> Unit,
    onCopyLine: (StyledLine) -> Unit,
    onOpen: (columns: Int, rows: Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val cell = remember(density) { measurer.measure("M", OutputTextStyle).size }
    val horizontalPaddingPx = with(density) { OutputPadding.toPx() } * 2
    var gridSize by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var viewportHeightPx by remember { mutableIntStateOf(0) }

    // The shell is told this size when it starts and whenever it changes, so what it wraps lines
    // to matches the number of characters that fit across the screen. Using onSizeChanged instead
    // of BoxWithConstraints avoids subcomposing the output list on every frame of the IME animation.
    LaunchedEffect(gridSize) {
        val (columns, rows) = gridSize ?: return@LaunchedEffect
        onOpen(columns, rows)
    }

    // Follow the output until the reader scrolls away from the end, and again once they scroll
    // back to it. Only a drag changes this: the viewport also shrinks when the keyboard opens, and
    // new lines arrive below the fold before they are scrolled to, and neither of those means the
    // reader left the end - judging by "can scroll forward" at those moments would stop following
    // exactly when the keyboard comes up to type the next command.
    LaunchedEffect(listState) {
        var dragging = false
        launch {
            listState.interactionSource.interactions.collect { if (it is DragInteraction.Start) dragging = true }
        }
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (!scrolling && dragging) {
                dragging = false
                onFollowOutputChange(!listState.canScrollForward)
            }
        }
    }
    LaunchedEffect(state.lines, viewportHeightPx, followOutput, selectMode) {
        if (followOutput && !selectMode && state.lines.isNotEmpty()) listState.scrollToItem(state.lines.lastIndex)
    }

    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .onSizeChanged { size ->
                    viewportHeightPx = size.height
                    terminalGridSize(
                        widthPx = size.width,
                        heightPx = size.height,
                        horizontalPaddingPx = horizontalPaddingPx,
                        cellWidthPx = cell.width,
                        cellHeightPx = cell.height,
                    )?.let { measured ->
                        if (measured != gridSize) gridSize = measured
                    }
                },
    ) {
        val cursorRow = state.cursorRow.takeIf { state.status == TerminalStatus.RUNNING && !selectMode }
        if (selectMode) {
            // SelectionContainer is only mounted in select mode so normal scrolling and long-press
            // line copy keep working uninterrupted. The output is one Text rather than one per row:
            // Compose joins the text of separate selectables without line breaks, so a multi-row
            // selection would copy as a single line, and rows scrolled out of a LazyColumn would
            // drop out of the selection. The text is plain (no styling, no cursor cell) and capped
            // like "Copy all", so system Copy produces clean text.
            // Captured once on entering select mode: output that keeps arriving must not shift or
            // clear a selection being made. Leaving and re-entering select mode takes a fresh copy.
            val plain = remember { TerminalTextCopy.plainOutput(state.lines).text }
            val scrollState = rememberScrollState()
            LaunchedEffect(Unit) { scrollState.scrollTo(scrollState.maxValue) }
            SelectionContainer(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(scrollState)
                        .padding(horizontal = OutputPadding),
            ) {
                Text(
                    text = plain,
                    style = OutputTextStyle,
                    color = OutputColor,
                    softWrap = false,
                    overflow = TextOverflow.Clip,
                )
            }
        } else {
            TerminalOutputList(
                lines = state.lines,
                listState = listState,
                cursorRow = cursorRow,
                cursorColumn = state.cursorColumn,
                onCopyLine = onCopyLine,
            )
        }
    }
}

@Composable
private fun TerminalOutputList(
    lines: List<StyledLine>,
    listState: LazyListState,
    cursorRow: Int?,
    cursorColumn: Int,
    onCopyLine: (StyledLine) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = OutputPadding),
        state = listState,
    ) {
        itemsIndexed(lines) { index, line ->
            Text(
                text = line.toAnnotatedString(cursorColumn = cursorColumn.takeIf { index == cursorRow }),
                modifier =
                    Modifier.pointerInput(line) {
                        detectTapGestures(onLongPress = { onCopyLine(line) })
                    },
                style = OutputTextStyle,
                color = OutputColor,
                softWrap = false,
                maxLines = 1,
                overflow = TextOverflow.Clip,
            )
        }
    }
}

/**
 * Computes the terminal character grid `(columns, rows)` that fits inside a viewport of
 * [widthPx] by [heightPx], or `null` when the viewport or cell dimensions cannot fit even one cell.
 */
internal fun terminalGridSize(
    widthPx: Int,
    heightPx: Int,
    horizontalPaddingPx: Float,
    cellWidthPx: Int,
    cellHeightPx: Int,
): Pair<Int, Int>? {
    if (cellWidthPx <= 0 || cellHeightPx <= 0) return null
    val columns = ((widthPx - horizontalPaddingPx) / cellWidthPx).toInt()
    val rows = heightPx / cellHeightPx
    return if (columns > 0 && rows > 0) columns to rows else null
}

@Composable
private fun TerminalKeyRow(
    enabled: Boolean,
    onKey: (TerminalKey) -> Unit,
    onPaste: () -> Unit,
) {
    // Shared out evenly rather than scrolled: Ctrl+C is the key that matters most, and it must never
    // be one swipe away from where the arrows are. "Esc" and "Tab" are key caps, not words - they read
    // the same in every language - so, like "^C", they are not translated; the keys that are drawn as
    // symbols get a spoken description. Paste uses an icon so 9 keys still fit on narrow screens.
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
    ) {
        TerminalKeyButton("Esc", null, enabled) { onKey(TerminalKey.ESCAPE) }
        TerminalKeyButton("Tab", null, enabled) { onKey(TerminalKey.TAB) }
        TerminalKeyButton("^C", R.string.cd_terminal_interrupt, enabled) { onKey(TerminalKey.CTRL_C) }
        TerminalKeyButton("^D", R.string.cd_terminal_end_of_input, enabled) { onKey(TerminalKey.CTRL_D) }
        TerminalKeyButton("←", R.string.cd_terminal_key_left, enabled) { onKey(TerminalKey.LEFT) }
        TerminalKeyButton("↑", R.string.cd_terminal_key_up, enabled) { onKey(TerminalKey.UP) }
        TerminalKeyButton("↓", R.string.cd_terminal_key_down, enabled) { onKey(TerminalKey.DOWN) }
        TerminalKeyButton("→", R.string.cd_terminal_key_right, enabled) { onKey(TerminalKey.RIGHT) }
        TextButton(
            onClick = onPaste,
            enabled = enabled,
            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
            modifier = Modifier.weight(1f),
        ) {
            Icon(
                Icons.Default.ContentPaste,
                contentDescription = stringResource(R.string.cd_terminal_paste),
                modifier = Modifier.size(18.dp),
                tint = if (enabled) AccentColor else AccentColor.copy(alpha = 0.4f),
            )
        }
    }
}

@Composable
private fun RowScope.TerminalKeyButton(
    label: String,
    descriptionRes: Int?,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val description = descriptionRes?.let { stringResource(it) }
    TextButton(
        onClick = onClick,
        enabled = enabled,
        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
        modifier =
            Modifier
                .weight(1f)
                .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier),
    ) {
        Text(label, fontFamily = CodeFontFamily, color = if (enabled) AccentColor else AccentColor.copy(alpha = 0.4f))
    }
}

@Composable
private fun TerminalInput(
    value: String,
    enabled: Boolean,
    onValueChange: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = OutputPadding, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.weight(1f),
            textStyle = LocalTextStyle.current.copy(fontFamily = CodeFontFamily),
            placeholder = { Text(stringResource(R.string.terminal_input_hint), color = Color.White.copy(alpha = 0.4f)) },
            singleLine = true,
            keyboardOptions =
                KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Send,
                ),
            keyboardActions = KeyboardActions(onSend = { onSubmit() }),
            colors =
                TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    disabledContainerColor = Color.Transparent,
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    disabledIndicatorColor = Color.Transparent,
                    cursorColor = Color.White,
                ),
            enabled = enabled,
        )
        IconButton(onClick = onSubmit, enabled = enabled) {
            Icon(
                Icons.AutoMirrored.Filled.Send,
                contentDescription = stringResource(R.string.cd_send_command),
                tint = if (enabled) AccentColor else AccentColor.copy(alpha = 0.4f),
            )
        }
    }
}

private fun StyledLine.toAnnotatedString(cursorColumn: Int?): AnnotatedString {
    // An empty line still has to take up a row of the screen, and the cursor may sit past the text.
    val shown = text.padEnd(maxOf(1, (cursorColumn ?: -1) + 1))
    return buildAnnotatedString {
        append(shown)
        spans.forEach { addStyle(it.style.toSpanStyle(), it.start, it.end) }
        if (cursorColumn != null) {
            addStyle(SpanStyle(color = TerminalBackground, background = OutputColor), cursorColumn, cursorColumn + 1)
        }
    }
}

private fun TerminalStyle.toSpanStyle(): SpanStyle {
    val foreground = foreground?.let(::Color)
    val background = background?.let(::Color)
    // Inverse swaps the two, falling back to the screen's own colours for whichever was left default.
    val textColor = if (inverse) background ?: TerminalBackground else foreground
    val backColor = if (inverse) foreground ?: OutputColor else background
    return SpanStyle(
        color = textColor ?: Color.Unspecified,
        background = backColor ?: Color.Unspecified,
        fontWeight = if (bold) FontWeight.Bold else null,
        fontStyle = if (italic) FontStyle.Italic else null,
        textDecoration = if (underline) TextDecoration.Underline else null,
    )
}
