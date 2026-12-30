package com.yugahashimoto.andcode.feature.chat

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import io.ratex.DisplayItem
import io.ratex.RaTeXEngine
import io.ratex.RaTeXException
import io.ratex.RaTeXFontLoader
import io.ratex.RaTeXRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.ceil

// Bound the work sent to JNI and keep both dimensions within Compose's packed Constraints.
private const val MAX_TEX_CHARS = 4096
private const val MAX_DIMENSION_PX = 16_000f

private sealed interface MathLayout {
    data object Pending : MathLayout

    data object Source : MathLayout

    data class Ready(val renderer: RaTeXRenderer) : MathLayout
}

@Composable
internal fun ComplexDisplayMath(
    block: MarkdownBlock.ComplexMath,
    style: TextStyle,
) {
    val context = LocalContext.current.applicationContext
    val density = LocalDensity.current
    val fontPx = with(density) { style.fontSize.toPx() }
    val color = style.color.toArgb()
    // A new key also discards the previous canvas while a streamed edit or theme change is pending.
    key(block.tex, fontPx, color) {
        val layout by produceState<MathLayout>(MathLayout.Pending) {
            // Resume each layout on the UI thread, including under an unconfined test dispatcher.
            withContext(Dispatchers.Main.immediate) {
                value = withContext(Dispatchers.Default) { layoutMath(context, block.tex, fontPx, color) }
            }
        }
        val minHeight = with(density) { style.lineHeight.toDp() * 2 }
        Box(Modifier.fillMaxWidth().heightIn(min = minHeight), contentAlignment = Alignment.Center) {
            when (val current = layout) {
                MathLayout.Pending -> Text(block.tex, style = style.copy(textDirection = TextDirection.Ltr), maxLines = 2)
                MathLayout.Source -> DisplayMathSource(block, style)
                is MathLayout.Ready -> MathCanvas(current.renderer, block)
            }
        }
    }
}

private fun layoutMath(
    context: Context,
    tex: String,
    fontPx: Float,
    color: Int,
): MathLayout {
    // JNI forwards this string to a C API which cannot accept embedded NULs.
    if (tex.length > MAX_TEX_CHARS || '\u0000' in tex) return MathLayout.Source
    return try {
        RaTeXFontLoader.ensureLoaded(context)
        val list = RaTeXEngine.parseBlocking(tex, displayMode = true, color = color)
        val renderer = RaTeXRenderer(list, fontPx, RaTeXFontLoader::getTypeface)
        if (renderer.widthPx in 1f..MAX_DIMENSION_PX && renderer.totalHeightPx in 1f..MAX_DIMENSION_PX &&
            list.items.isNotEmpty() &&
            list.items.none { it is DisplayItem.GlyphPath && RaTeXFontLoader.getTypeface(it.font) == null }
        ) {
            MathLayout.Ready(renderer)
        } else {
            MathLayout.Source
        }
    } catch (_: RaTeXException) {
        MathLayout.Source
    } catch (_: LinkageError) {
        // A missing or incompatible native library must not break the chat.
        MathLayout.Source
    }
}

@Composable
private fun MathCanvas(
    renderer: RaTeXRenderer,
    block: MarkdownBlock.ComplexMath,
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val copy = stringResource(R.string.action_copy)
    val size =
        with(LocalDensity.current) {
            Modifier.requiredSize(ceil(renderer.widthPx).toDp(), ceil(renderer.totalHeightPx).toDp())
        }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(Modifier.horizontalScroll(rememberScrollState()).padding(4.dp)) {
            Canvas(
                size
                    .semantics {
                        contentDescription = block.tex
                        onClick(label = copy, action = null)
                    }
                    .replyActions {
                        clipboard.setText(AnnotatedString(block.source))
                        Toast.makeText(context, R.string.action_copied, Toast.LENGTH_SHORT).show()
                    },
            ) {
                renderer.draw(drawContext.canvas.nativeCanvas)
            }
        }
    }
}
