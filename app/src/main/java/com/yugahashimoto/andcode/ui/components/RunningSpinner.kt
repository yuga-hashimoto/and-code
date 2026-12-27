package com.yugahashimoto.andcode.ui.components

import android.view.View
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.progressSemantics
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

private const val STEPS = 12
private const val STEP_MILLIS = 80L
private const val ARC_DEGREES = 270f

/** The position of every [RunningSpinner] at the frame time [millis]. They share it, so they all move in the same frame. */
internal fun spinnerStep(millis: Long): Int = (millis / STEP_MILLIS % STEPS).toInt()

internal fun millisToNextSpinnerStep(millis: Long): Long = STEP_MILLIS - millis % STEP_MILLIS

/** Calls [onStep] with every step when it is due, and asks for no other frame. */
internal suspend fun turnSpinner(onStep: (Int) -> Unit) {
    val motion = currentCoroutineContext()[MotionDurationScale]
    while (true) {
        // Someone who turns the phone's animations off wants the ring to stand still, also while it is shown.
        if (motion?.scaleFactor == 0f) snapshotFlow { motion.scaleFactor }.first { it > 0f }
        // Waiting for a frame also stops the ring while the app is in the background.
        val pause =
            withInfiniteAnimationFrameMillis { now ->
                onStep(spinnerStep(now))
                millisToNextSpinnerStep(now)
            }
        delay(pause)
    }
}

/**
 * A small ring for work that can go on for a long time, such as an agent's turn.
 *
 * A progress indicator from Material moves in every frame, so the whole window is drawn 60 times a second for as long as
 * one exists, even in the closed drawer. On a Galaxy F41 that kept more than one CPU core busy for the whole turn. This
 * ring moves [STEPS] times per round instead, and stands still while no part of it is inside the window.
 *
 * It is drawn once and then only turned. Reading the step while drawing would record the whole window again for every
 * step, and turning it with `Modifier.graphicsLayer` counts as a change of the layout, after which Compose checks the
 * whole page again when an accessibility service is on.
 */
@Composable
fun RunningSpinner(
    modifier: Modifier = Modifier,
    size: Dp = 14.dp,
    color: Color = MaterialTheme.colorScheme.primary,
    strokeWidth: Dp = 2.dp,
) {
    var inWindow by remember { mutableStateOf(false) }
    val ring = rememberGraphicsLayer()
    val view = LocalView.current
    LaunchedEffect(inWindow, ring, view) {
        if (!inWindow) return@LaunchedEffect
        turnSpinner { step ->
            ring.rotationZ = step * 360f / STEPS
            view.showChangedLayers()
        }
    }
    Spacer(
        modifier
            .progressSemantics()
            .onGloballyPositioned { inWindow = !it.boundsInWindow().isEmpty }
            .size(size)
            .drawWithCache {
                val stroke = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round)
                // The default is the centre too, but before Android 10 the first layer of an app can keep its corner instead.
                ring.pivotOffset = this.size.center
                ring.record {
                    drawArc(
                        color = color,
                        startAngle = 0f,
                        sweepAngle = ARC_DEGREES,
                        useCenter = false,
                        topLeft = Offset(stroke.width / 2, stroke.width / 2),
                        size = Size(this.size.width - stroke.width, this.size.height - stroke.width),
                        style = stroke,
                    )
                }
                onDrawBehind { drawLayer(ring) }
            },
    )
}

/** Asks for a frame that shows the new position of a layer and draws nothing again, as a View does when it is turned. */
private fun View.showChangedLayers() {
    parent?.onDescendantInvalidated(this, this)
}
