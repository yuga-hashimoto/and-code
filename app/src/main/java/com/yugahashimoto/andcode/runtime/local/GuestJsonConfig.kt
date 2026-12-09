package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import java.io.File

/**
 * Applies [mutate] to the JSON object in [file] and writes it back only if it changed.
 *
 * These files are agent configs inside the guest (`opencode.json`, `.claude.json`,
 * `mcp_config.json`): they hold the user's own MCP servers and, for Claude Code, its sign-in. So a
 * file that does not parse is left alone instead of being rewritten from an empty object, and the
 * new content is written beside the file and renamed over it, so a reader never sees half a file.
 * A missing or blank file starts from an empty object.
 *
 * @return true when the file was written.
 */
internal fun mergeGuestJsonConfig(
    file: File,
    mutate: (JSONObject) -> Unit,
): Boolean {
    file.parentFile?.mkdirs()
    val text = if (file.isFile) file.readText() else ""
    val root = if (text.isBlank()) JSONObject() else runCatching { JSONObject(text) }.getOrNull() ?: return false
    val before = root.toString()
    mutate(root)
    if (root.toString() == before) return false
    val content = root.toString(2) + "\n"
    val temp = File(file.parentFile, "${file.name}.andcode-tmp")
    temp.writeText(content)
    if (!temp.renameTo(file)) {
        temp.delete()
        file.writeText(content)
    }
    return true
}
