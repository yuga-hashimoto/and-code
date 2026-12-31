package com.yugahashimoto.andcode.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.TextStyle

// The official F-Droid build omits the prebuilt RaTeX AAR.
@Composable
internal fun ComplexDisplayMath(
    block: MarkdownBlock.ComplexMath,
    style: TextStyle,
) = DisplayMathSource(block, style)
