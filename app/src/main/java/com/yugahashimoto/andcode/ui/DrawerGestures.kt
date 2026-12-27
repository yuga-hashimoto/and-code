package com.yugahashimoto.andcode.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val DrawerEdgeWidth = 48.dp

internal fun isDrawerGestureAllowed(
    startX: Float,
    edgeWidthPx: Float,
    drawerIsOpen: Boolean,
): Boolean = drawerIsOpen || startX in 0f..edgeWidthPx

/**
 * Keeps the drawer's built-in drag behavior while limiting its gesture start area to the leading
 * edge. The drawer remains responsible for tracking the finger and settling to an anchor.
 *
 * Put this on the drawer's content, not on the ModalNavigationDrawer itself. Pointer events reach
 * the inner node first in the main pass, and the drawer's own drag handler sits inside any modifier
 * passed to the drawer, so there it ran first and a swipe from the middle still opened the drawer.
 * On the content it runs after the content's own scrollers but before the drawer.
 */
internal fun Modifier.onlyAllowDrawerEdgeSwipe(
    edgeWidth: Dp = DrawerEdgeWidth,
    drawerIsOpen: Boolean = false,
): Modifier =
    pointerInput(edgeWidth, drawerIsOpen) {
        val edgeWidthPx = edgeWidth.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (isDrawerGestureAllowed(down.position.x, edgeWidthPx, drawerIsOpen)) {
                return@awaitEachGesture
            }

            awaitHorizontalTouchSlopOrCancellation(down.id) { change, overSlop ->
                if (overSlop > 0f) change.consume()
            }
        }
    }

/**
 * Makes Back close the drawer. The handler is added only while the drawer is open, so it is newer
 * than the handlers of the screen behind it, and Android asks the newest one first. The handler of
 * `ModalDrawerSheet(drawerState = ...)` is added with the sheet, so later screens would win over it.
 * The target value counts too: `isOpen` stays false until the opening animation has finished.
 */
@Composable
internal fun CloseDrawerOnBack(
    drawerState: DrawerState,
    onClose: () -> Unit,
) {
    if (drawerState.isOpen || drawerState.targetValue == DrawerValue.Open) BackHandler(onBack = onClose)
}
