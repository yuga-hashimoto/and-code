package com.yugahashimoto.andcode.feature.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.ProvideSafeUriHandler
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.feature.browser.isLoopbackPreviewUrl
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.ui.theme.AppShapes
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily
import com.yugahashimoto.andcode.ui.theme.LocalThemeColors
import com.yugahashimoto.andcode.ui.theme.Spacing
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.material.icons.filled.Image as ImageIcon

private val TOOL_CALL_ECHO_REGEX =
    Regex("""Called the [A-Za-z][A-Za-z ]*? tool with the following input: \{(?:[^{}]|\{[^{}]*\})*\}""")

private fun String.hideToolCallEcho(): String = TOOL_CALL_ECHO_REGEX.replace(this, "").replace(Regex("[ \t]+\n"), "\n").trim()

@Composable
fun MessageBubble(
    message: ChatMessage,
    onImageClick: (ChatImageSource) -> Unit = {},
) {
    val displayText = remember(message.text) { message.text.hideToolCallEcho() }
    // A pasted or agent-authored message can be megabytes long. Bound what Compose measures, but
    // keep `message.text` untouched: copy, edit and the transcript all need the full text.
    val boundedText = remember(displayText) { boundTextForDisplay(displayText) }
    // Your own messages sit on a quiet tonal surface rather than the accent colour: in a coding
    // chat the agent's answer is what you read, so the prompt should frame it, not shout over it.
    // The time moves under the bubble instead of beside it. The cap keeps a long prompt readable on a
    // tablet or an unfolded phone.
    Column(
        modifier = Modifier.fillMaxWidth().padding(start = 48.dp),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Surface(
            modifier = Modifier.widthIn(max = 340.dp),
            shape = RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = Spacing.md)) {
                // Images persist in the transcript as base64 data-URL file parts, so once the
                // message is recorded they render straight from the attachment and survive the
                // reload that follows a completed send. The transient imagePreviews bitmaps only
                // stand in for the optimistic echo before the message reaches the transcript, or
                // for runtimes whose attachment URLs are not inlineable data URLs.
                val imageAttachments = message.attachments.filter { it.mime.startsWith("image/") }
                imageAttachments.forEachIndexed { index, attachment ->
                    ChatImageThumbnail(
                        source =
                            ChatImageSource(
                                attachment.url,
                                attachment.mime,
                                attachment.filename,
                                message.imagePreviews.getOrNull(index),
                            ),
                        modifier = Modifier.widthIn(max = 280.dp).heightIn(max = 220.dp).padding(bottom = 8.dp),
                        onImageClick = onImageClick,
                    )
                }
                if (imageAttachments.isEmpty()) {
                    message.imagePreviews.forEachIndexed { index, bitmap ->
                        val source = ChatImageSource("preview:${message.id}:$index", "image/jpeg", preview = bitmap)
                        ChatImageThumbnail(
                            source = source,
                            modifier = Modifier.widthIn(max = 280.dp).heightIn(max = 220.dp).padding(bottom = 8.dp),
                            onImageClick = onImageClick,
                        )
                    }
                }
                message.attachments.forEach { attachment ->
                    if (attachment.mime.startsWith("image/")) return@forEach
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(bottom = 8.dp),
                    ) {
                        Icon(Icons.Default.Description, contentDescription = stringResource(R.string.cd_attachment))
                        Text(
                            text = attachment.filename,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (boundedText.text.isNotBlank()) {
                    LinkedText(
                        text = boundedText.text,
                        linkColor = MaterialTheme.colorScheme.primary,
                    )
                    if (boundedText.shortened) {
                        ChatDisplayShortenedNote()
                    }
                }
            }
        }
        Text(
            text =
                if (message.steered) {
                    stringResource(R.string.send_behavior_steer) + " · " + formatClockTime(message.timestamp)
                } else {
                    formatClockTime(message.timestamp)
                },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = Spacing.xs),
        )
    }
}

@Composable
fun TimelineEntryRow(
    entry: TimelineEntry,
    onOpenActivity: (String) -> Unit = {},
    onOpenSubagent: (SubagentMeta) -> Unit = {},
    onImageClick: (ChatImageSource) -> Unit = {},
    onPreviewRequested: (String) -> Unit = {},
    errorActions: ErrorCardActions = ErrorCardActions(),
    /** Whether a [TimelineEntry.SubagentGroup] shows its cards; closed until the user opens it (#942). */
    subagentGroupOpen: Boolean = false,
    onToggleSubagentGroup: () -> Unit = {},
) {
    when (entry) {
        is TimelineEntry.UserMessage -> MessageBubble(entry.message, onImageClick)
        is TimelineEntry.Body -> MarkdownText(entry.section, onImageClick = onImageClick, onPreviewRequested = onPreviewRequested)
        is TimelineEntry.Image -> ImagePartView(entry.part, onImageClick)
        is TimelineEntry.Error -> ErrorPartCard(entry.part, errorActions)
        is TimelineEntry.Activity ->
            if (entry.fileChanges.isNotEmpty()) {
                FileChangeRows(
                    part = entry.parts.singleOrNull() as? ChatPart.Tool,
                    changes = entry.fileChanges,
                    onClick = { onOpenActivity(entry.id) },
                )
            } else {
                AssistantActivityRow(
                    parts = entry.parts,
                    onClick = { onOpenActivity(entry.id) },
                )
            }
        is TimelineEntry.Subagent ->
            SubagentCard(
                meta = entry.meta,
                onOpen = { onOpenSubagent(entry.meta) },
            )
        is TimelineEntry.SubagentGroup ->
            SubagentGroupRow(
                group = entry,
                open = subagentGroupOpen,
                onToggle = onToggleSubagentGroup,
                onOpenSubagent = onOpenSubagent,
            )
        is TimelineEntry.Todo -> TodoTimelineCard(entry.todos)
        is TimelineEntry.Footer -> MessageFooter(entry)
    }
}

/** An assistant turn that failed (provider error, retries exhausted, ...) surfaced in the chat. */
@Composable
private fun ErrorPartCard(
    part: ChatPart.Error,
    actions: ErrorCardActions,
) {
    val onOpenProviderSettings = actions.onOpenProviderSettings
    val onPickModel = actions.onPickModel
    val onSendReply = actions.onSendReply
    val sessionId = actions.sessionId
    val kind = classifyChatError(part.message)
    val guided = guidedErrorText(kind)
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
        shape = RoundedCornerShape(18.dp),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    Icons.Default.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
                Text(
                    text =
                        stringResource(guided?.first ?: R.string.error_session_failed),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text =
                    if (guided != null) {
                        stringResource(guided.second)
                    } else {
                        part.message
                    },
                color = MaterialTheme.colorScheme.onSurface,
                style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
            )
            if (kind.offersContinue()) {
                if (onSendReply != null && sessionId != null) InterruptedTurnActions(sessionId, onSendReply)
            } else if (guided != null && onPickModel != null && kind.picksAnotherModel()) {
                GuidedErrorActions(onPickModel, onOpenProviderSettings)
            } else if (guided != null && onOpenProviderSettings != null) {
                Spacer(Modifier.height(12.dp))
                Button(onClick = onOpenProviderSettings) {
                    Text(stringResource(R.string.chat_error_zen_free_tier_action))
                }
            }
        }
    }
}

@Composable
fun PermissionCard(
    permission: PermissionRequest,
    onPermission: (String, PermissionResponse, Boolean) -> Unit,
) {
    // One glance, one thumb: what the agent wants to run, in a code block, then every answer on one
    // compact row with the one given most often, "Allow once", last, under the thumb.
    val warningColor = LocalThemeColors.current.warning
    val (tag, details) = remember(permission) { permissionSummary(permission) }
    var tagCut by remember(permission.id) { mutableStateOf(false) }
    val shown = remember(tag, details, tagCut) { detailsWithFullTag(tag, details, tagCut) }
    Surface(
        shape = AppShapes.lg,
        color = warningColor.copy(alpha = 0.07f),
        border = BorderStroke(1.dp, warningColor.copy(alpha = 0.35f)),
    ) {
        Column(
            modifier = Modifier.padding(Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            PermissionHeader(tag, warningColor, onTagCut = { tagCut = true })
            if (shown.isNotEmpty()) {
                PermissionDetails(permission.id, shown)
            } else {
                Text(
                    text = stringResource(R.string.permission_chat_confirmation),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // Equal shares of one row, free to wrap: "Allow once" runs long in Russian, French or Arabic,
            // and a clipped label on the button you press most is worse. The row takes the tallest label.
            Row(
                modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                // A full step apart: "Always allow", the broadest grant, sits next to the answer pressed most.
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                // Material keeps each at least 48dp tall for touch; the row is short because it is one row.
                val buttonModifier = Modifier.weight(1f).fillMaxHeight()
                val padding = PaddingValues(horizontal = Spacing.sm, vertical = 6.dp)
                OutlinedButton(
                    onClick = { onPermission(permission.id, PermissionResponse.REJECT, false) },
                    modifier = buttonModifier,
                    contentPadding = padding,
                ) {
                    PermissionButtonLabel(stringResource(R.string.reject))
                }
                // Only when the answer can keep something: a command that chains or redirects is
                // approved once whatever is tapped.
                if (permission.canAlwaysAllow) {
                    OutlinedButton(
                        onClick = { onPermission(permission.id, PermissionResponse.ALWAYS, true) },
                        modifier = buttonModifier,
                        contentPadding = padding,
                    ) {
                        PermissionButtonLabel(stringResource(R.string.always_allow))
                    }
                }
                Button(
                    onClick = { onPermission(permission.id, PermissionResponse.ONCE, false) },
                    modifier = buttonModifier,
                    contentPadding = padding,
                ) {
                    PermissionButtonLabel(stringResource(R.string.allow_once))
                }
            }
        }
    }
}

/** The card's title, with the tool's name in a short tag that reports when it had to be cut. */
@Composable
private fun PermissionHeader(
    tag: String,
    warningColor: Color,
    onTagCut: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Icon(
            Icons.Default.Security,
            contentDescription = stringResource(R.string.cd_permission),
            tint = warningColor,
            modifier = Modifier.size(18.dp),
        )
        Text(
            stringResource(R.string.permission_required),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
        )
        // The tool's name only, kept short: the long part (the command) belongs in the box below.
        Surface(shape = AppShapes.pill, color = warningColor.copy(alpha = 0.16f), contentColor = warningColor) {
            Text(
                text = tag,
                fontFamily = CodeFontFamily,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { layout -> if (layout.hasVisualOverflow) onTagCut() },
                modifier =
                    Modifier
                        .widthIn(max = PermissionCardSizes.TAG_MAX_WIDTH.dp)
                        .padding(horizontal = Spacing.sm, vertical = 2.dp),
            )
        }
    }
}

/** The request in a code box, cut to a few lines with a button to show the rest. */
@Composable
private fun PermissionDetails(
    permissionId: String,
    details: List<String>,
) {
    var expanded by remember(permissionId) { mutableStateOf(false) }
    var overflow by remember(permissionId) { mutableStateOf(false) }
    Surface(
        shape = AppShapes.sm,
        color = MaterialTheme.colorScheme.background.copy(alpha = 0.6f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            details.forEach { detail ->
                Text(
                    text = detail,
                    fontFamily = CodeFontFamily,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = if (expanded) Int.MAX_VALUE else PermissionCardSizes.DETAIL_MAX_LINES,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { layout -> if (layout.hasVisualOverflow) overflow = true },
                )
            }
            // What is approved must be readable in full first: a long command's tail can hold the part
            // that matters.
            if (overflow) {
                TextButton(
                    onClick = { expanded = !expanded },
                    contentPadding = PaddingValues(horizontal = Spacing.sm, vertical = 0.dp),
                ) {
                    Text(
                        stringResource(if (expanded) R.string.collapse else R.string.permission_show_all),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionButtonLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
}

/**
 * What the permission card shows: a short tag in its header and the details in its code box. Claude
 * Code sends its tool as the one pattern and a label "Tool: ..." holding what it does, or only the
 * tool's name when there is nothing to add; OpenCode and Codex send a permission type (bash, edit)
 * and the commands or paths as patterns.
 */
internal fun permissionSummary(permission: PermissionRequest): Pair<String, List<String>> {
    val only = permission.patterns.singleOrNull()
    return when {
        only != null && permission.permission.startsWith("$only: ") -> only to listOf(permission.permission)
        // The one pattern only repeats the label (Claude Code's bare tool name, as for most MCP tools,
        // or an OpenCode type with that same pattern): the tag already says all of it.
        only != null && permission.permission == only -> only to emptyList()
        else -> permission.permission to permission.patterns
    }
}

/**
 * The details with the tag put first in full when the header had to cut it short, unless a detail
 * already starts with it. A long tool name (an MCP tool's, say) must stay readable before it is allowed.
 */
internal fun detailsWithFullTag(
    tag: String,
    details: List<String>,
    tagCut: Boolean,
): List<String> = if (tagCut && details.none { it.startsWith(tag) }) listOf(tag) + details else details

internal object PermissionCardSizes {
    const val TAG_MAX_WIDTH = 120
    const val DETAIL_MAX_LINES = 6
}

@Composable
private fun InlineText(
    inlines: List<MarkdownInline>,
    style: TextStyle,
    linkColor: Color,
    codeBackground: Color,
    onImageClick: (ChatImageSource) -> Unit,
) {
    val annotated =
        remember(inlines, linkColor, codeBackground, onImageClick) {
            renderInline(inlines, codeBackground, linkColor, onImageClick)
        }
    // A reply outside a code fence can be one enormous paragraph. Lay out a bounded slice of it,
    // keeping the spans.
    val bounded = remember(annotated) { boundTextForDisplay(annotated.text) }
    val shown = if (bounded.shortened) annotated.subSequence(0, bounded.text.length) else annotated
    // Agent-authored Markdown can contain file:// links: the default UriHandler would
    // forward those to another app and crash with FileUriExposedException (issue #300).
    ProvideSafeUriHandler {
        // A new generation disposes this container and with it the selection and its toolbar, which
        // is the only way to clear them when the user taps outside every inline selection (issue #696).
        key(LocalChatSelectionReset.current?.generation) {
            SelectionContainer {
                // Resolve paragraph direction from the content (first-strong heuristic) instead of
                // the app layout direction, so mixed Arabic/English text (issue #341) is not laid out
                // with a forced base direction that visually reverses line starts and ends.
                Column {
                    Text(text = shown, style = style.copy(textDirection = TextDirection.Content))
                    if (bounded.shortened) {
                        ChatDisplayShortenedNote()
                    }
                }
            }
        }
    }
}

@Composable
private fun RowScope.TableCellText(
    text: String,
    style: TextStyle,
    linkColor: Color,
    codeBackground: Color,
    onImageClick: (ChatImageSource) -> Unit,
) {
    val inlines = remember(text) { MarkdownLite.parseInline(text) }
    Box(
        modifier =
            Modifier
                .weight(1f)
                .padding(end = 8.dp),
    ) {
        InlineText(
            inlines = inlines,
            style = style,
            linkColor = linkColor,
            codeBackground = codeBackground,
            onImageClick = onImageClick,
        )
    }
}

@Composable
private fun LinkedText(
    text: String,
    linkColor: Color,
) {
    val style = LocalTextStyle.current
    val inlines = remember(text) { MarkdownLite.parseInline(text) }
    val annotated =
        remember(inlines, linkColor) {
            buildAnnotatedString {
                // User text is shown plain (no emphasis styling), but a link nested inside emphasis
                // is still walked so `**http://localhost:4200**` remains tappable.
                fun appendPlain(nodes: List<MarkdownInline>) {
                    nodes.forEach { inline ->
                        when (inline) {
                            is MarkdownInline.Link ->
                                withLink(linkAnnotation(inline.url, linkColor)) { append(inline.text) }
                            is MarkdownInline.Bold -> appendPlain(inline.inlines)
                            is MarkdownInline.Italic -> appendPlain(inline.inlines)
                            is MarkdownInline.Strikethrough -> appendPlain(inline.inlines)
                            else -> append(inline.text)
                        }
                    }
                }
                appendPlain(inlines)
            }
        }
    // Same file:// guard as InlineText above (issue #300).
    ProvideSafeUriHandler {
        // Content-based paragraph direction for mixed RTL/LTR input (issue #341).
        Text(text = annotated, style = style.copy(textDirection = TextDirection.Content))
    }
}

@Composable
private fun MarkdownText(
    text: String,
    onImageClick: (ChatImageSource) -> Unit = {},
    onPreviewRequested: (String) -> Unit = {},
) {
    val blocks = remember(text) { MarkdownLite.parse(text) }
    val codeInlineBackground = MaterialTheme.colorScheme.surfaceVariant
    val linkColor = MaterialTheme.colorScheme.primary
    val bodyStyle =
        MaterialTheme.typography.bodyLarge.copy(
            color = MaterialTheme.colorScheme.onSurface,
        )
    Column(verticalArrangement = Arrangement.spacedBy(ReplyBlockSpacing)) {
        blocks.forEach { block ->
            when (block) {
                is MarkdownBlock.Heading ->
                    InlineText(
                        inlines = block.inlines,
                        style =
                            when (block.level) {
                                1 -> MaterialTheme.typography.titleLarge
                                2 -> MaterialTheme.typography.titleMedium
                                else -> MaterialTheme.typography.titleSmall
                            }.copy(fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface),
                        linkColor = linkColor,
                        codeBackground = codeInlineBackground,
                        onImageClick = onImageClick,
                    )
                is MarkdownBlock.Paragraph -> {
                    val currentInlines = mutableListOf<MarkdownInline>()

                    @Composable
                    fun flushInlines() {
                        if (currentInlines.isNotEmpty()) {
                            InlineText(
                                inlines = currentInlines.toList(),
                                style = bodyStyle,
                                linkColor = linkColor,
                                codeBackground = codeInlineBackground,
                                onImageClick = onImageClick,
                            )
                            currentInlines.clear()
                        }
                    }
                    val previewUrl =
                        block.inlines.firstNotNullOfOrNull { inline ->
                            (inline as? MarkdownInline.Link)?.url?.takeIf(::isLoopbackPreviewUrl)
                        }
                    block.inlines.forEach { inline ->
                        if (inline is MarkdownInline.Image) {
                            flushInlines()
                            MarkdownImageView(inline, onImageClick)
                        } else {
                            currentInlines += inline
                        }
                    }
                    flushInlines()
                    if (previewUrl != null) {
                        PreviewLinkChip(previewUrl, onPreviewRequested)
                    }
                }
                is MarkdownBlock.DisplayMath -> {
                    val scrollState = rememberScrollState()
                    // TextDirection controls glyph order, while the scroll origin follows layout direction.
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        key(LocalChatSelectionReset.current?.generation) {
                            SelectionContainer {
                                Text(
                                    text = block.formula,
                                    style = bodyStyle.copy(textDirection = TextDirection.Ltr),
                                    modifier = Modifier.horizontalScroll(scrollState).padding(vertical = 4.dp),
                                )
                            }
                        }
                    }
                }
                is MarkdownBlock.CodeBlock -> CodeBlockView(block.code)
                is MarkdownBlock.BulletList ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        block.items.forEach { item ->
                            Row {
                                Text("•  ", color = MaterialTheme.colorScheme.onSurface)
                                InlineText(item, bodyStyle, linkColor, codeInlineBackground, onImageClick)
                            }
                        }
                    }
                is MarkdownBlock.OrderedList ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        block.items.forEachIndexed { index, item ->
                            Row {
                                Text("${index + 1}.  ", color = MaterialTheme.colorScheme.onSurface)
                                InlineText(item, bodyStyle, linkColor, codeInlineBackground, onImageClick)
                            }
                        }
                    }
                is MarkdownBlock.Blockquote ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ) {
                        Box(
                            modifier =
                                Modifier.padding(
                                    start = 10.dp,
                                    end = 8.dp,
                                    top = 6.dp,
                                    bottom = 6.dp,
                                ),
                        ) {
                            InlineText(
                                inlines = block.inlines,
                                style = bodyStyle.copy(color = MaterialTheme.colorScheme.onSurfaceVariant),
                                linkColor = linkColor,
                                codeBackground = codeInlineBackground,
                                onImageClick = onImageClick,
                            )
                        }
                    }
                is MarkdownBlock.Table ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surface,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ) {
                        Column(
                            modifier = Modifier.padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(modifier = Modifier.fillMaxWidth()) {
                                block.headers.forEach { header ->
                                    TableCellText(
                                        text = header,
                                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                        linkColor = linkColor,
                                        codeBackground = codeInlineBackground,
                                        onImageClick = onImageClick,
                                    )
                                }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
                            block.rows.forEach { row ->
                                val padded =
                                    row.take(block.headers.size) +
                                        List((block.headers.size - row.size).coerceAtLeast(0)) { "" }
                                Row(modifier = Modifier.fillMaxWidth()) {
                                    padded.forEach { cell ->
                                        TableCellText(
                                            text = cell,
                                            style = MaterialTheme.typography.bodyMedium,
                                            linkColor = linkColor,
                                            codeBackground = codeInlineBackground,
                                            onImageClick = onImageClick,
                                        )
                                    }
                                }
                            }
                        }
                    }
                is MarkdownBlock.HorizontalRule ->
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
                    )
            }
        }
    }
}

@Composable
private fun CodeBlockView(code: String) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    // Code fences can hold generated output of any size. Show a bounded slice, but copy the full
    // `code` from the button below.
    // Bounded first, so a block of megabytes is not copied whole just to drop its blank edges.
    val boundedCode = remember(code) { boundTextForDisplay(code).let { it.copy(text = it.text.withoutBlankEdgeLines()) } }
    Surface(
        modifier = Modifier.fillMaxWidth().replyActions(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Box {
            Column(modifier = Modifier.absolutePadding(top = 10.dp, right = 52.dp, bottom = 10.dp)) {
                val scroll = rememberScrollState()
                // Code reads left to right in every locale, and so do its scrolling and the fades at its edges.
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Box {
                        Text(
                            text = boundedCode.text,
                            modifier =
                                Modifier
                                    .horizontalScroll(scroll)
                                    .absolutePadding(left = 10.dp),
                            fontFamily = CodeFontFamily,
                            // Code is always laid out LTR, even in RTL app locales (issue #341).
                            style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                        )
                        // A line cut off at the edge looked like the whole line: a fade says that it goes on (#930).
                        CodeScrollFades(scroll, MaterialTheme.colorScheme.surface, Modifier.matchParentSize())
                    }
                }
                if (boundedCode.shortened) {
                    Box(modifier = Modifier.absolutePadding(left = 10.dp)) {
                        ChatDisplayShortenedNote()
                    }
                }
            }
            IconButton(
                onClick = {
                    clipboard.setText(AnnotatedString(code))
                    Toast.makeText(context, R.string.chat_code_copied, Toast.LENGTH_SHORT).show()
                },
                modifier =
                    Modifier
                        .align(AbsoluteAlignment.TopRight)
                        .testTag("chat-code-block-copy"),
            ) {
                Icon(
                    imageVector = Icons.Filled.ContentCopy,
                    contentDescription = stringResource(R.string.chat_copy_code),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

internal data class DataImage(val mime: String, val base64: String)

/** Longest `data:` header read when looking for the comma that ends it. */
private const val DATA_URL_HEADER_LIMIT = 1024
private const val DATA_URL_PREFIX = "data:"
private const val BASE64_MARKER = ";base64"

/**
 * The MIME type of a base64 image `data:` URL, read from its header alone; null for anything else.
 *
 * A file part can carry a multi-megabyte payload, and finding its type used to copy that payload, up
 * to twice per call: [parseDataImageUri] copied it to hand back the base64, and when that came back
 * null (a part whose declared type is not an image, such as an `application/octet-stream` or PDF
 * data URL) the extension fallback in [imageMime] copied it again through `lowercase()`, which is
 * where a Crashlytics OOM asked for 76 MB. Only the first [DATA_URL_HEADER_LIMIT] characters are read.
 */
internal fun dataImageMime(url: CharSequence): String? {
    if (!url.startsWith(DATA_URL_PREFIX)) return null
    val end = minOf(url.length, DATA_URL_HEADER_LIMIT)
    var comma = -1
    for (index in DATA_URL_PREFIX.length until end) {
        if (url[index] == ',') {
            comma = index
            break
        }
    }
    if (comma < 0) return null
    val meta = url.subSequence(DATA_URL_PREFIX.length, comma).toString()
    if (!meta.endsWith(BASE64_MARKER)) return null
    return meta.removeSuffix(BASE64_MARKER).takeIf { it.startsWith("image/") }
}

internal fun parseDataImageUri(url: String): DataImage? {
    val mime = dataImageMime(url) ?: return null
    // The header was found above, so its comma is the first one. This is the only copy of the payload.
    return DataImage(mime, url.substring(url.indexOf(',') + 1))
}

private fun decodeDataImage(url: String): android.graphics.Bitmap? {
    val data = parseDataImageUri(url) ?: return null
    return runCatching {
        val bytes = android.util.Base64.decode(data.base64, android.util.Base64.DEFAULT)
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }.getOrNull()
}

internal fun imageFileCandidates(
    url: String,
    workspaceHostDir: File,
    rootfsDirs: List<File> = emptyList(),
): List<File> {
    if (url.startsWith("data:") || url.startsWith("http://") || url.startsWith("https://")) {
        return emptyList()
    }
    if (url.startsWith("sandbox:")) {
        val path = sandboxImagePath(url) ?: return emptyList()
        return if (path.startsWith("/workspace/")) {
            listOf(File(workspaceHostDir, path.removePrefix("/workspace/")))
        } else {
            rootfsDirs.map { File(it, path.removePrefix("/")) }
        }
    }
    val raw = if (url.startsWith("file://")) url.removePrefix("file://") else url
    return buildList {
        when {
            raw == "/workspace" -> add(workspaceHostDir)
            raw.startsWith("/workspace/") -> add(File(workspaceHostDir, raw.removePrefix("/workspace/")))
        }
        if (raw.startsWith("/")) {
            rootfsDirs.forEach { rootfs -> add(File(rootfs, raw.removePrefix("/"))) }
        }
        add(File(raw))
        if (!raw.startsWith("/")) add(File(workspaceHostDir, raw))
    }
        .distinctBy { it.path }
}

internal fun resolveImageFile(
    url: String,
    workspaceHostDir: File,
    rootfsDirs: List<File> = emptyList(),
): File? = imageFileCandidates(url, workspaceHostDir, rootfsDirs).firstOrNull { it.exists() }

internal fun decodeImageFromUrlOrPath(
    url: String,
    workspaceHostDir: File,
    rootfsDirs: List<File> = emptyList(),
): Bitmap? {
    if (url.startsWith("data:")) {
        return decodeDataImage(url)
    }
    val path = resolveImageFile(url, workspaceHostDir, rootfsDirs)?.absolutePath ?: return null
    return runCatching {
        val options =
            BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
        BitmapFactory.decodeFile(path, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null

        val maxDim = 1024
        var sampleSize = 1
        while (options.outWidth / sampleSize > maxDim || options.outHeight / sampleSize > maxDim) {
            sampleSize *= 2
        }
        val decodeOptions =
            BitmapFactory.Options().apply {
                inSampleSize = sampleSize
            }
        BitmapFactory.decodeFile(path, decodeOptions)
    }.getOrNull()
}

@Composable
private fun MarkdownImageView(
    image: MarkdownInline.Image,
    onImageClick: (ChatImageSource) -> Unit,
) {
    ChatImageThumbnail(
        source = ChatImageSource(image.url, "image/*", image.text.ifBlank { null }),
        modifier = Modifier.widthIn(max = 320.dp).heightIn(max = 320.dp).padding(vertical = 4.dp),
        onImageClick = onImageClick,
    )
}

@Composable
private fun ImagePartView(
    part: ChatPart.Image,
    onImageClick: (ChatImageSource) -> Unit,
) {
    ChatImageThumbnail(
        source = ChatImageSource(part.url, part.mime, part.filename),
        modifier = Modifier.widthIn(max = 320.dp).heightIn(max = 320.dp),
        onImageClick = onImageClick,
    )
}

@Composable
private fun ChatImageThumbnail(
    source: ChatImageSource,
    modifier: Modifier,
    onImageClick: (ChatImageSource) -> Unit,
) {
    val context = LocalContext.current
    val bitmapState =
        produceState(initialValue = source.preview, source.url) {
            value = loadChatImageBitmap(context, source)
        }
    val bitmap = bitmapState.value
    // Scrolled back into view, the image is read again. It keeps its height until then, so that the chat does not jump.
    var lastHeight by rememberSaveable(source.url) { mutableIntStateOf(0) }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = source.filename ?: stringResource(R.string.cd_image_preview),
            modifier =
                modifier
                    .onSizeChanged { lastHeight = it.height }
                    .testTag("chat-image-thumbnail")
                    .replyActions { onImageClick(source.copy(preview = bitmap)) },
            contentScale = ContentScale.Fit,
        )
    } else {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
            modifier =
                modifier
                    .heightIn(min = with(LocalDensity.current) { lastHeight.toDp() })
                    .testTag("chat-image-thumbnail")
                    .replyActions { onImageClick(source) },
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(10.dp),
            ) {
                Icon(Icons.Default.ImageIcon, contentDescription = null)
                Text(
                    text = source.filename ?: source.mime,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * A [LinkAnnotation] Compose's own text-link handling can dispatch without a competing
 * `pointerInput`, so it does not swallow gestures a long-press ancestor (e.g. the message bubble's
 * copy/edit action sheet) needs to see - see [LinkedText] for the bug this avoids.
 */
internal fun linkAnnotation(
    url: String,
    color: Color,
    onImageClick: ((ChatImageSource) -> Unit)? = null,
): LinkAnnotation {
    val styles = TextLinkStyles(style = SpanStyle(color = color, textDecoration = TextDecoration.Underline))
    if (onImageClick != null) {
        val image = localImageLink(url)
        if (image != null) return LinkAnnotation.Clickable(url, styles) { onImageClick(image) }
    }
    return LinkAnnotation.Url(url, styles)
}

private fun renderInline(
    inlines: List<MarkdownInline>,
    codeBackground: Color,
    linkColor: Color,
    onImageClick: (ChatImageSource) -> Unit,
): AnnotatedString =
    buildAnnotatedString {
        // Emphasis is rendered by recursing into its parsed children, so a link nested inside bold
        // or italic (e.g. `**http://localhost:4200**`) keeps its link annotation - see
        // MarkdownInline.Bold.
        fun appendInlines(nodes: List<MarkdownInline>) {
            nodes.forEach { inline ->
                when (inline) {
                    is MarkdownInline.Plain -> append(inline.text)
                    is MarkdownInline.Bold ->
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { appendInlines(inline.inlines) }
                    is MarkdownInline.Italic ->
                        withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { appendInlines(inline.inlines) }
                    is MarkdownInline.Strikethrough ->
                        withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { appendInlines(inline.inlines) }
                    is MarkdownInline.Code -> {
                        val start = length
                        withStyle(
                            SpanStyle(fontFamily = CodeFontFamily, background = codeBackground),
                        ) { append(inline.text) }
                        addStringAnnotation("code", inline.text, start, length)
                    }
                    is MarkdownInline.Link -> {
                        withLink(linkAnnotation(inline.url, linkColor, onImageClick)) { append(inline.text) }
                    }
                    is MarkdownInline.Image -> {
                        withLink(linkAnnotation(inline.url, linkColor, onImageClick)) {
                            append(inline.text.ifBlank { "[Image]" })
                        }
                    }
                }
            }
        }
        appendInlines(inlines)
    }

private val clockTimeFormat = SimpleDateFormat("HH:mm", Locale.US)

private fun formatClockTime(epochMs: Long): String = clockTimeFormat.format(Date(epochMs))

/**
 * The small, localised note shown whenever [boundTextForDisplay] dropped part of a message.
 * It uses the surrounding content colour so it reads correctly on the user bubble, a code block
 * surface and an activity card without a per-call-site colour.
 */
@Composable
internal fun ChatDisplayShortenedNote() {
    Text(
        text = stringResource(R.string.chat_text_shortened_for_display),
        modifier = Modifier.padding(top = 4.dp),
        style = MaterialTheme.typography.labelSmall,
        color = LocalContentColor.current.copy(alpha = 0.7f),
    )
}

@Composable
private fun MessageFooter(entry: TimelineEntry.Footer) {
    val minutes = entry.durationMs / 60_000L
    val durationLabel =
        when {
            entry.durationMs <= 0L -> null
            minutes < 1L -> stringResource(R.string.chat_response_duration_under_minute)
            else -> stringResource(R.string.chat_response_duration, minutes)
        }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
    ) {
        if (durationLabel != null) {
            Text(
                text = durationLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (entry.completedAt > 0L) {
            Text(
                text = formatClockTime(entry.completedAt),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
