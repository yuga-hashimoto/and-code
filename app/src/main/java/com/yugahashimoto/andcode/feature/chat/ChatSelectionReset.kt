package com.yugahashimoto.andcode.feature.chat

import android.view.View
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull

/**
 * Bumped whenever the user taps empty chat space: every inline selection container keyed on it is
 * then recreated, which drops the selection and its toolbar. Each chat list owns its own instance;
 * screens that render Markdown without providing one leave the local null.
 */
@Stable
internal class ChatSelectionReset(
    private val clearComposerSelection: () -> Unit = {},
) {
    var generation: Int by mutableIntStateOf(0)
        private set

    fun reset() {
        generation += 1
        clearComposerSelection()
    }
}

internal val LocalChatSelectionReset = staticCompositionLocalOf<ChatSelectionReset?> { null }

/**
 * Clears any text selection when the user taps space that no other gesture consumed. The detector
 * never consumes events and ignores presses held long enough to start a selection, so links,
 * long-press selection and its drag handles, scrolling and fling all keep working.
 */
internal fun Modifier.clearChatSelectionOnTap(reset: ChatSelectionReset): Modifier =
    pointerInput(reset) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val up = waitForUpOrCancellation() ?: return@awaitEachGesture
            val heldForMs = up.uptimeMillis - down.uptimeMillis
            if (heldForMs < viewConfiguration.longPressTimeoutMillis) {
                reset.reset()
            }
        }
    }

internal const val COMPOSER_INPUT_TAG = "chat-message-input"

/**
 * A tap in BasicTextField moves the cursor but can leave the paste menu open when
 * the selection was already collapsed. Observe even consumed taps, after the field
 * has handled cursor placement. Never intercept a drag or the press opening a menu.
 */
internal fun Modifier.dismissComposerMenuOnTap(
    view: View,
    toolbar: TextToolbar,
): Modifier =
    pointerInput(view, toolbar) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (toolbar.status != TextToolbarStatus.Shown) return@awaitEachGesture
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Final).changes.singleOrNull() ?: return@awaitEachGesture
                if (change.id != down.id ||
                    (change.position - down.position).getDistance() > viewConfiguration.touchSlop ||
                    change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis
                ) {
                    return@awaitEachGesture
                }
                if (!change.pressed) {
                    view.dismissComposerSelection(collapseRange = !change.isConsumed)
                    break
                }
            }
        }
    }

/**
 * Use the field's own clear-selection action without detaching its input connection.
 * Compose 1.7 exposes its semantics owner through RootForTest, also implemented by
 * AndroidComposeView in production. No accessibility service is needed.
 */
internal fun View.dismissComposerSelection(collapseRange: Boolean = false) {
    val root = (this as? RootForTest)?.semanticsOwner?.unmergedRootSemanticsNode ?: return
    val field = root.findFocusedComposer() ?: return
    val setSelection = field.config.getOrNull(SemanticsActions.SetSelection)?.action ?: return
    // Padding taps have no native cursor placement. Collapse any remaining highlight.
    val range = field.config.getOrNull(SemanticsProperties.TextSelectionRange)
    if (collapseRange && range != null && !range.collapsed) {
        setSelection(range.max, range.max, true)
        return
    }
    // Android's unset selection (-1, -1) exits selection mode even when the cursor
    // is already collapsed. CoreTextField returns false for this no-text-change case.
    setSelection(-1, -1, true)
}

private fun SemanticsNode.findFocusedComposer(): SemanticsNode? {
    if (config.getOrNull(SemanticsProperties.TestTag) == COMPOSER_INPUT_TAG &&
        config.getOrNull(SemanticsProperties.Focused) == true
    ) {
        return this
    }
    // The composer follows the transcript. Visit it before walking any message rows.
    return children.asReversed().firstNotNullOfOrNull { it.findFocusedComposer() }
}
