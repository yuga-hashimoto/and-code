package com.yugahashimoto.andcode.feature.chat

/**
 * [this] without the blank lines before its first line of text and after its last (#930).
 *
 * A fence that opens or closes with empty lines drew a box several lines tall around one short
 * line, so it read as broken. The first line keeps its indentation, and nothing is copied when
 * there is nothing to drop.
 */
internal fun String.withoutBlankEdgeLines(): String {
    val firstText = indexOfFirst { !it.isWhitespace() }
    if (firstText < 0) return ""
    val start = lastIndexOf('\n', firstText) + 1
    val end = indexOfLast { !it.isWhitespace() } + 1
    return substring(start, end)
}
