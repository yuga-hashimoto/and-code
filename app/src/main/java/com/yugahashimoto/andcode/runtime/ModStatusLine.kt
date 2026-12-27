package com.yugahashimoto.andcode.runtime

/** One run of text in a mod's status line, with the look its mod gave it. [color] is the mod's own value, such as `green` or `#33aa66`. */
data class ModStatusSpan(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val dim: Boolean = false,
    val color: String? = null,
)

/** What the agent's mods draw above the message box (#896): its rows, top to bottom, each a run of spans. */
data class ModStatusLine(
    val rows: List<List<ModStatusSpan>>,
)
