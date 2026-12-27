package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.runtime.ModStatusLine
import com.yugahashimoto.andcode.runtime.ModStatusSpan

/** The line Claude Code mods draw, compact and read-only, right above the message box (#896). */
@Composable
internal fun ModStatusBar(
    status: ModStatusLine,
    modifier: Modifier = Modifier,
) {
    val base = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)) {
        // A few rows at most, so a tall mod never pushes the message box off the screen.
        status.rows.take(MAX_ROWS).forEach { row ->
            Text(
                text = annotated(row, base),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = base,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun annotated(
    row: List<ModStatusSpan>,
    base: Color,
): AnnotatedString =
    buildAnnotatedString {
        row.forEach { span ->
            val color = modColor(span.color) ?: base
            withStyle(
                SpanStyle(
                    color = if (span.dim) color.copy(alpha = DIM_ALPHA) else color,
                    fontWeight = if (span.bold) FontWeight.Bold else null,
                    fontStyle = if (span.italic) FontStyle.Italic else null,
                ),
            ) { append(span.text) }
        }
    }

private const val DIM_ALPHA = 0.6f

private const val MAX_ROWS = 3

private val NAMED_COLORS =
    mapOf(
        "black" to Color(0xFF616161),
        "red" to Color(0xFFE53935),
        "green" to Color(0xFF43A047),
        "yellow" to Color(0xFFF9A825),
        "blue" to Color(0xFF1E88E5),
        "magenta" to Color(0xFFD81B60),
        "cyan" to Color(0xFF00ACC1),
        "white" to Color(0xFFBDBDBD),
        "gray" to Color(0xFF9E9E9E),
        "grey" to Color(0xFF9E9E9E),
    )

/** A mod's color as the app draws it: a terminal color name (`green`, `greenBright`) or `#rgb` / `#rrggbb`; null otherwise. */
internal fun modColor(value: String?): Color? {
    val name = value?.trim() ?: return null
    if (name.startsWith("#")) return hexColor(name.drop(1))
    return NAMED_COLORS[name.removeSuffix("Bright").lowercase()]
}

private fun hexColor(hex: String): Color? {
    val full =
        when (hex.length) {
            3 -> hex.map { "$it$it" }.joinToString("")
            6 -> hex
            else -> return null
        }
    val rgb = full.toLongOrNull(HEX_RADIX) ?: return null
    return Color(OPAQUE or rgb)
}

private const val HEX_RADIX = 16
private const val OPAQUE = 0xFF000000L
