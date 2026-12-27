package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Fades at the sides of a code block where its lines go on past what is shown, so it reads as scrollable. */
@Composable
internal fun CodeScrollFades(
    scroll: ScrollState,
    surface: Color,
    modifier: Modifier = Modifier,
) {
    Box(modifier) {
        if (scroll.canScrollBackward) {
            Box(
                Modifier
                    .align(AbsoluteAlignment.CenterLeft)
                    .fillMaxHeight()
                    .width(CODE_FADE_WIDTH)
                    .background(Brush.horizontalGradient(listOf(surface, Color.Transparent))),
            )
        }
        if (scroll.canScrollForward) {
            Box(
                Modifier
                    .align(AbsoluteAlignment.CenterRight)
                    .fillMaxHeight()
                    .width(CODE_FADE_WIDTH)
                    .background(Brush.horizontalGradient(listOf(Color.Transparent, surface))),
            )
        }
    }
}

private val CODE_FADE_WIDTH = 24.dp
