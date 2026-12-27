package com.yugahashimoto.andcode.feature.chat

import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import com.yugahashimoto.andcode.R

private val LocalOpenMessageActions = compositionLocalOf<(() -> Unit)?> { null }

// Interactive content receives the pointer before the row behind it. Keep its own tap
// (for example, image preview) and handle long presses on the same target.
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.replyActions(onClick: (() -> Unit)? = null): Modifier {
    val open = LocalOpenMessageActions.current
    val reset = LocalChatSelectionReset.current
    val clearSelection: () -> Unit = { reset?.reset() }
    return when {
        open != null -> combinedClickable(onClick = onClick ?: clearSelection, onLongClick = open)
        onClick != null -> clickable(onClick = onClick)
        else -> this
    }
}

/** Keep the standard editing toolbar outside selectable reply text. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MessageActions(
    selectable: Boolean,
    clearSelection: () -> Unit,
    onOpen: (() -> Unit)?,
    onQuote: ((String) -> Unit)? = null,
    /** Whether this row goes on with the reply of the row above, whose actions a screen reader has already offered. */
    continued: Boolean = false,
    content: @Composable () -> Unit,
) {
    if (onOpen == null) {
        Box { content() }
        return
    }
    val actions = Modifier.combinedClickable(onClick = clearSelection, onLongClick = onOpen)
    if (!selectable) {
        Box(actions) { content() }
        return
    }
    val view = LocalView.current
    val latest =
        rememberUpdatedState {
            clearSelection()
            onOpen()
        }
    val clipboard = LocalClipboardManager.current
    val latestQuote = rememberUpdatedState(onQuote)
    val toolbar =
        remember(view, clipboard, onQuote != null) {
            ReplyToolbar(
                view,
                clipboard,
                if (onQuote == null) null else { selected -> latestQuote.value?.invoke(selected) },
            ) { latest.value() }
        }
    DisposableEffect(toolbar) { onDispose { toolbar.hide() } }
    Box(Modifier.fillMaxWidth()) {
        // A parent long-click competes with SelectionContainer. Handle gaps behind
        // reply text, but keep actions directly on code blocks, images and user bubbles.
        Box(Modifier.matchParentSize().then(if (continued) Modifier.clearAndSetSemantics {} else Modifier).then(actions))
        CompositionLocalProvider(
            LocalTextToolbar provides toolbar,
            LocalClipboardManager provides toolbar,
            LocalOpenMessageActions provides onOpen,
            content = content,
        )
    }
}

// SelectionContainer exposes its selected range through the synchronous copy callback.
// Redirect just that write for a quote. Ordinary copies use the original clipboard.
private class ReplyToolbar(
    private val view: View,
    private val clipboard: ClipboardManager,
    private val onQuote: ((String) -> Unit)?,
    private val onMessageActions: () -> Unit,
) : TextToolbar, ClipboardManager by clipboard {
    private var quoting = false
    private var mode: ActionMode? = null
    private var bounds = Rect.Zero
    private var copy: (() -> Unit)? = null
    private var selectAll: (() -> Unit)? = null

    override val status: TextToolbarStatus
        get() = if (mode == null) TextToolbarStatus.Hidden else TextToolbarStatus.Shown

    override fun setText(annotatedString: AnnotatedString) {
        if (quoting && onQuote != null) {
            if (annotatedString.text.isNotBlank()) onQuote(annotatedString.text)
        } else {
            clipboard.setText(annotatedString)
        }
    }

    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?,
    ) {
        bounds = rect
        copy = onCopyRequested
        selectAll = onSelectAllRequested
        val current = mode
        if (current == null) {
            mode = view.startActionMode(callback, ActionMode.TYPE_FLOATING)
        } else {
            current.invalidate()
            current.invalidateContentRect()
        }
    }

    override fun hide() {
        mode?.finish()
        mode = null
    }

    private fun quote() {
        quoting = true
        try {
            safely(copy)
        } finally {
            quoting = false
        }
    }

    /**
     * Runs a selection action from the floating toolbar. The toolbar can outlive the text it was
     * opened on: a streaming reply re-lays out, or the list scrolls it away, and Compose then throws
     * "unattached coordinates" from Select all or Copy (#897). The action is dropped and the toolbar
     * closed instead of taking the app down.
     */
    private fun safely(action: (() -> Unit)?) {
        try {
            action?.invoke()
        } catch (e: IllegalArgumentException) {
            hide()
        } catch (e: IllegalStateException) {
            hide()
        }
    }

    private val callback =
        object : ActionMode.Callback2() {
            override fun onCreateActionMode(
                mode: ActionMode,
                menu: Menu,
            ): Boolean {
                menu.add(Menu.NONE, android.R.id.copy, 0, android.R.string.copy)
                menu.add(Menu.NONE, android.R.id.selectAll, 1, android.R.string.selectAll)
                menu.add(Menu.NONE, R.string.add_to_chat, 2, R.string.add_to_chat)
                menu.add(Menu.NONE, R.string.message_actions, 3, R.string.message_actions)
                return true
            }

            override fun onPrepareActionMode(
                mode: ActionMode,
                menu: Menu,
            ): Boolean {
                menu.findItem(android.R.id.copy).isVisible = copy != null
                menu.findItem(android.R.id.selectAll).isVisible = selectAll != null
                menu.findItem(R.string.add_to_chat).isVisible = copy != null && onQuote != null
                return true
            }

            override fun onActionItemClicked(
                mode: ActionMode,
                item: MenuItem,
            ): Boolean {
                when (item.itemId) {
                    android.R.id.copy -> safely(copy)
                    android.R.id.selectAll -> safely(selectAll)
                    R.string.add_to_chat -> quote()
                    R.string.message_actions -> {
                        hide()
                        onMessageActions()
                    }
                    else -> return false
                }
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                if (this@ReplyToolbar.mode === mode) this@ReplyToolbar.mode = null
            }

            override fun onGetContentRect(
                mode: ActionMode,
                view: View,
                outRect: android.graphics.Rect,
            ) {
                outRect.set(bounds.left.toInt(), bounds.top.toInt(), bounds.right.toInt(), bounds.bottom.toInt())
            }
        }
}
