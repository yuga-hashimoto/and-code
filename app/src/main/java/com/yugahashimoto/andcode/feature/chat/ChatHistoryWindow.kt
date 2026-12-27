package com.yugahashimoto.andcode.feature.chat

/** How many messages a long chat opens with, and how many more come in each time its list reaches the top (#830). */
internal const val HISTORY_PAGE = 120

/** The first shown message's id when the whole chat is shown. */
internal const val SHOW_ALL_HISTORY = ""

/**
 * Where a window of about [page] messages before [end] starts. It starts at a user message, so a turn is
 * never cut off from the prompt that began it.
 */
internal fun historyStart(
    messages: List<ChatMessage>,
    end: Int = messages.size,
    page: Int = HISTORY_PAGE,
): Int {
    var start = (end - page).coerceAtLeast(0)
    while (start > 0 && !messages[start].isUser) start--
    return start
}

/** The id of the first message a chat shows when it opens, or [SHOW_ALL_HISTORY] when it is short. */
internal fun openingFirstShown(messages: List<ChatMessage>): String {
    val start = historyStart(messages)
    return if (start == 0) SHOW_ALL_HISTORY else messages[start].id
}

/** The messages from [firstShown] on: all of them for [SHOW_ALL_HISTORY], or when that message is gone. */
internal fun List<ChatMessage>.fromFirstShown(firstShown: String): List<ChatMessage> {
    if (firstShown == SHOW_ALL_HISTORY) return this
    val index = indexOfFirst { it.id == firstShown }
    return if (index > 0) subList(index, size) else this
}

/** The first shown message once a page more of the older history is shown. */
internal fun earlierFirstShown(
    messages: List<ChatMessage>,
    firstShown: String,
): String {
    val index = messages.indexOfFirst { it.id == firstShown }
    if (index <= 0) return SHOW_ALL_HISTORY
    val start = historyStart(messages, end = index)
    return if (start == 0) SHOW_ALL_HISTORY else messages[start].id
}
