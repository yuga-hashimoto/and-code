package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeMessage

/**
 * OpenCode's placeholder for a chat it has not named yet: `New session - <ISO time>`, or
 * `Child session - <ISO time>` for a subagent's chat (upstream `Session.isDefaultTitle`).
 */
private val openCodeDefaultTitle =
    Regex("""^(New session|Child session) - \d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?Z$""")

private const val STAND_IN_TITLE_LENGTH = 40

internal fun isOpenCodeDefaultTitle(title: String): Boolean = title.isBlank() || openCodeDefaultTitle.matches(title.trim())

/**
 * The title to show for an on-device OpenCode chat (issue #757).
 *
 * OpenCode names a chat with a model call of its own, and its ACP server never reports the result,
 * so a chat whose naming failed or has not finished yet stays on the placeholder. While the server
 * title is still that placeholder, the first line of the chat's first message stands in, as it does
 * for Claude Code and Antigravity. The stand-in is computed when read and never stored, so a real
 * title OpenCode writes later still wins. A title the user set always wins.
 */
internal fun openCodeDisplayTitle(
    serverTitle: String?,
    customTitle: String?,
    messages: () -> List<OpenCodeMessage>,
): String {
    customTitle?.takeIf(String::isNotBlank)?.let { return it }
    val server = serverTitle.orEmpty()
    if (!isOpenCodeDefaultTitle(server)) return server
    return firstPromptTitle(messages()) ?: server
}

private fun firstPromptTitle(messages: List<OpenCodeMessage>): String? {
    val prompt = messages.firstOrNull { it.info.role == "user" }?.text ?: return null
    val line = prompt.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty) ?: return null
    if (line.length <= STAND_IN_TITLE_LENGTH) return line
    // Never cut an emoji or other surrogate pair in half.
    val end = if (line[STAND_IN_TITLE_LENGTH - 1].isHighSurrogate()) STAND_IN_TITLE_LENGTH - 1 else STAND_IN_TITLE_LENGTH
    return line.take(end).trimEnd() + "…"
}
