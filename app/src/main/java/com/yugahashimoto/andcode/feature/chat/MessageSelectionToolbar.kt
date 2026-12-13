package com.yugahashimoto.andcode.feature.chat

import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import com.yugahashimoto.andcode.R

/** Only clear focus inside the timeline. A tap in a gap must not dismiss the composer keyboard. */
internal class TimelineSelection(private val focusManager: FocusManager) {
    private var focused = false

    val modifier =
        Modifier
            .onFocusChanged { focused = it.hasFocus }
            .focusGroup()
            .pointerInput(this) {
                // Observe unconsumed taps without intercepting scroll or selection gestures.
                awaitEachGesture {
                    awaitFirstDown()
                    if (waitForUpOrCancellation() != null) dismiss()
                }
            }

    fun dismiss() {
        if (focused) focusManager.clearFocus()
    }
}

internal val LocalCodeBlockActions = compositionLocalOf<Modifier> { Modifier }

/** Scope the floating menu to read-only reply text. The composer keeps its editing toolbar. */
@Composable
internal fun MessageSelectionToolbar(
    enabled: Boolean,
    actions: Modifier,
    onMessageActions: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (!enabled) {
        Box(actions) { content() }
        return
    }
    val view = LocalView.current
    val latest = rememberUpdatedState(onMessageActions)
    val toolbar = remember(view) { ReplyToolbar(view) { latest.value() } }
    DisposableEffect(toolbar) { onDispose { toolbar.hide() } }
    Box(Modifier.fillMaxWidth()) {
        // A parent long-click competes with SelectionContainer (#696). Handle gaps behind
        // reply text, but keep actions directly on opaque code blocks and user bubbles.
        Box(Modifier.matchParentSize().then(actions))
        CompositionLocalProvider(
            LocalTextToolbar provides toolbar,
            LocalCodeBlockActions provides actions,
            content = content,
        )
    }
}

private class ReplyToolbar(
    private val view: View,
    private val onMessageActions: () -> Unit,
) : TextToolbar {
    private var mode: ActionMode? = null
    private var bounds = Rect.Zero
    private var copy: (() -> Unit)? = null
    private var selectAll: (() -> Unit)? = null

    override val status: TextToolbarStatus
        get() = if (mode == null) TextToolbarStatus.Hidden else TextToolbarStatus.Shown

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

    private val callback =
        object : ActionMode.Callback2() {
            override fun onCreateActionMode(
                mode: ActionMode,
                menu: Menu,
            ): Boolean {
                menu.add(Menu.NONE, android.R.id.copy, 0, android.R.string.copy)
                menu.add(Menu.NONE, android.R.id.selectAll, 1, android.R.string.selectAll)
                menu.add(Menu.NONE, R.string.message_actions, 2, R.string.message_actions)
                return true
            }

            override fun onPrepareActionMode(
                mode: ActionMode,
                menu: Menu,
            ): Boolean {
                menu.findItem(android.R.id.copy).isVisible = copy != null
                menu.findItem(android.R.id.selectAll).isVisible = selectAll != null
                return true
            }

            override fun onActionItemClicked(
                mode: ActionMode,
                item: MenuItem,
            ): Boolean {
                when (item.itemId) {
                    android.R.id.copy -> copy?.invoke()
                    android.R.id.selectAll -> selectAll?.invoke()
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
