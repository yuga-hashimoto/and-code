package com.yugahashimoto.andcode.feature.chat

/**
 * Longest slice of a chat message that is laid out on screen. A tool or model can return megabytes
 * of text; measuring all of it in a `StaticLayout` on the main thread is an ANR, so the UI shows a
 * bounded slice and says it was shortened. The message itself keeps the full text for actions such
 * as copy.
 */
internal const val MAX_CHAT_DISPLAY_CHARS = 20_000

/** A display slice of [text], plus whether anything was left out. */
internal data class BoundedDisplayText(
    val text: String,
    val shortened: Boolean,
)

/**
 * Bounds [text] to [maxChars] code units for display.
 *
 * [keepTail] selects the newest end instead of the beginning: streamed reasoning grows at the end,
 * so its latest sentences matter most. A UTF-16 surrogate pair that straddles the cut is dropped
 * whole rather than emitting a lone high or low surrogate, which would render as a broken glyph.
 */
internal fun boundTextForDisplay(
    text: String,
    keepTail: Boolean = false,
    maxChars: Int = MAX_CHAT_DISPLAY_CHARS,
): BoundedDisplayText {
    require(maxChars >= 0) { "maxChars must not be negative" }
    if (text.length <= maxChars) return BoundedDisplayText(text, shortened = false)
    if (!keepTail) {
        var end = maxChars
        if (end > 0 && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
        return BoundedDisplayText(text.substring(0, end), shortened = true)
    }
    var start = text.length - maxChars
    if (start > 0 && text[start].isLowSurrogate() && text[start - 1].isHighSurrogate()) start++
    return BoundedDisplayText(text.substring(start), shortened = true)
}
