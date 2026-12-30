package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

@Composable
internal fun DisplayMathSource(
    block: MarkdownBlock.ComplexMath,
    style: TextStyle,
) = DisplayMathText(AnnotatedString(block.source), style)

@Composable
internal fun DisplayMathText(
    text: AnnotatedString,
    style: TextStyle,
    tex: String? = null,
) {
    // The scroll origin follows layout direction even when glyph order is explicitly LTR.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        val modifier =
            if (tex != null) {
                Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp).semantics { contentDescription = tex }
            } else {
                // Allow verbatim fallback text to wrap and expose its own delimiters to screen readers.
                Modifier
            }
        key(LocalChatSelectionReset.current?.generation) {
            SelectionContainer {
                Text(text, style = style.copy(textDirection = TextDirection.Ltr), modifier = modifier)
            }
        }
    }
}
