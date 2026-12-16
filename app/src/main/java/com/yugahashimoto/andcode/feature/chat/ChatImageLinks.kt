package com.yugahashimoto.andcode.feature.chat

import java.net.URI

// Codex formats guest file paths as sandbox: URIs. Decode once, without treating '+' as a space.
// Never reinterpret an authority, a nested scheme or a relative path as a guest file.
internal fun sandboxImagePath(url: String): String? {
    if (!url.startsWith("sandbox:/") || url.startsWith("sandbox://")) return null
    val path = runCatching { URI(url).path }.getOrNull() ?: return null
    return path.takeIf { it.isGuestImagePath() && '\u0000' !in it && ".." !in it.split('/') }
}

private fun String.isGuestImagePath(): Boolean = startsWith("/mnt/data/") || startsWith("/workspace/")

internal fun localImageLink(url: String): ChatImageSource? {
    val path = if (url.isGuestImagePath()) url else sandboxImagePath(url) ?: return null
    val mime = imageMime(null, path) ?: return null
    return ChatImageSource(url, mime, path.substringAfterLast('/'))
}
