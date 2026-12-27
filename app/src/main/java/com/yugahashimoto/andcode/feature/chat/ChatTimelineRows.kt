package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** The space between two blocks of a reply, and so also between the rows that a long reply is cut into. */
internal val ReplyBlockSpacing = 6.dp

/** What the other rows of the chat have above them on top of [ReplyBlockSpacing], the spacing of the list. */
internal val ChatRowSpacing = 6.dp

/** An `item` of the chat list. */
internal fun LazyListScope.row(
    key: Any? = null,
    content: @Composable () -> Unit,
) = item(key = key) { Box(Modifier.padding(top = ChatRowSpacing)) { content() } }

/** `items` of the chat list. Those that [continues] picks belong to the row above and stay close to it. */
internal fun <T> LazyListScope.rows(
    items: List<T>,
    key: (T) -> Any,
    continues: (T) -> Boolean = { false },
    content: @Composable (T) -> Unit,
) = items(items, key = key) { item ->
    Box(if (continues(item)) Modifier else Modifier.padding(top = ChatRowSpacing)) { content(item) }
}
