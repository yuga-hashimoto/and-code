package com.yugahashimoto.andcode.feature.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** What a tool call did to a file. */
enum class FileOp { WROTE, EDITED, DELETED }

/**
 * One file a tool call wrote, edited or deleted, shown as its own row in the chat (#1032).
 *
 * [added] and [removed] are null when the call doesn't say how many lines changed, so the row shows
 * the operation alone rather than a made-up zero.
 */
data class FileChange(
    val path: String,
    val op: FileOp,
    val added: Int? = null,
    val removed: Int? = null,
) {
    val name: String get() = path.trimEnd('/').substringAfterLast('/').ifEmpty { path }
}

/**
 * The files a tool call changed, read from its input (and OpenCode's `filediff` metadata where it has
 * one). It knows the edit and write tools of OpenCode and Claude Code (`edit`, `write`, `multiedit`)
 * and patches (OpenCode's `patch` text and Codex's file changes). Any other call gives an empty list
 * and stays in the collapsed activity row.
 */
internal fun fileChangesOf(
    toolName: String,
    input: JsonElement?,
    metadata: JsonElement? = null,
): List<FileChange> =
    when (toolName.lowercase()) {
        "write" -> listOfNotNull((input as? JsonObject)?.let(::writeChange))
        "edit" -> listOfNotNull((input as? JsonObject)?.let { editChange(it, metadata as? JsonObject) })
        "multiedit" -> listOfNotNull((input as? JsonObject)?.let(::multiEditChange))
        "patch", "apply_patch" -> patchChanges(input)
        else -> emptyList()
    }

private fun JsonObject.text(vararg keys: String): String? =
    keys.firstNotNullOfOrNull { key -> (this[key] as? JsonPrimitive)?.contentOrNull }

private fun JsonObject.path(): String? = text("filePath", "file_path", "path")?.takeIf { it.isNotBlank() }

private fun writeChange(input: JsonObject): FileChange? {
    val path = input.path() ?: return null
    return FileChange(path, FileOp.WROTE, added = input.text("content")?.let(::lineCount))
}

private fun editChange(
    input: JsonObject,
    metadata: JsonObject?,
): FileChange? {
    val path = input.path() ?: return null
    val reported = metadata?.get("filediff") as? JsonObject
    val additions = (reported?.get("additions") as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
    val deletions = (reported?.get("deletions") as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
    if (additions != null && deletions != null) {
        return FileChange(path, FileOp.EDITED, additions.toInt(), deletions.toInt())
    }
    // Replacing every match changes an unknown number of places, so the count is left out.
    val replaceAll = input.text("replaceAll", "replace_all") == "true"
    val old = input.text("oldString", "old_string")
    val new = input.text("newString", "new_string")
    if (replaceAll || old == null || new == null) return FileChange(path, FileOp.EDITED)
    val (added, removed) = lineDelta(old, new)
    return FileChange(path, FileOp.EDITED, added, removed)
}

private fun multiEditChange(input: JsonObject): FileChange? {
    val path = input.path() ?: return null
    val edits = (input["edits"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
    var added = 0
    var removed = 0
    edits.forEach { edit ->
        val old = edit.text("oldString", "old_string")
        val new = edit.text("newString", "new_string")
        if (old == null || new == null || edit.text("replaceAll", "replace_all") == "true") {
            return FileChange(path, FileOp.EDITED)
        }
        val (a, r) = lineDelta(old, new)
        added += a
        removed += r
    }
    return if (edits.isEmpty()) FileChange(path, FileOp.EDITED) else FileChange(path, FileOp.EDITED, added, removed)
}

/** OpenCode's patch tool takes `patchText`; Codex's file changes arrive as a list of `{path, kind, diff}`. */
private fun patchChanges(input: JsonElement?): List<FileChange> =
    when (input) {
        is JsonArray -> input.mapNotNull { (it as? JsonObject)?.let(::codexChange) }
        is JsonObject -> input.text("patchText", "patch", "input")?.let(::patchTextChanges).orEmpty()
        is JsonPrimitive -> input.contentOrNull?.let(::patchTextChanges).orEmpty()
        else -> emptyList()
    }

private fun codexChange(change: JsonObject): FileChange? {
    val path = change.text("path")?.takeIf { it.isNotBlank() } ?: return null
    val kind =
        when (val raw = change["kind"]) {
            is JsonObject -> raw.text("type")
            is JsonPrimitive -> raw.contentOrNull
            else -> null
        }?.lowercase()
    val diff = change.text("diff")
    return when (kind) {
        // A new file's diff is its content, which may itself hold `+` or `@@` lines.
        "add" -> FileChange(path, FileOp.WROTE, added = diff?.let(::lineCount))
        "delete" -> FileChange(path, FileOp.DELETED)
        else -> {
            val counts = diff?.let(::unifiedDiffCounts)
            FileChange(path, FileOp.EDITED, counts?.first, counts?.second)
        }
    }
}

private val PATCH_FILE_HEADER = Regex("""^\*\*\* (Add|Update|Delete) File: (.+)$""")

/** Reads the `*** Add/Update/Delete File:` sections of an apply-patch text, counting `+` and `-` lines. */
internal fun patchTextChanges(text: String): List<FileChange> {
    val changes = mutableListOf<FileChange>()
    var current: FileChange? = null
    text.lineSequence().forEach { line ->
        val header = PATCH_FILE_HEADER.find(line.trimEnd())
        when {
            header != null -> {
                current?.let { changes += it }
                val op =
                    when (header.groupValues[1]) {
                        "Add" -> FileOp.WROTE
                        "Delete" -> FileOp.DELETED
                        else -> FileOp.EDITED
                    }
                val counted = op != FileOp.DELETED
                current = FileChange(header.groupValues[2].trim(), op, if (counted) 0 else null, if (op == FileOp.EDITED) 0 else null)
            }
            current == null -> Unit
            line.startsWith("+") -> current = current?.let { it.copy(added = it.added?.plus(1)) }
            line.startsWith("-") -> current = current?.let { it.copy(removed = it.removed?.plus(1)) }
        }
    }
    current?.let { changes += it }
    return changes
}

/**
 * A unified diff's added and removed lines. The `+++`/`---` file headers before a file's first hunk
 * don't count; inside a hunk they are changed lines (an added `++i` reads `+++i`).
 */
internal fun unifiedDiffCounts(diff: String): Pair<Int, Int> {
    var added = 0
    var removed = 0
    var inHunk = false
    diff.lineSequence().forEach { line ->
        when {
            line.startsWith("@@") -> inHunk = true
            line.startsWith("diff ") -> inHunk = false
            !inHunk && (line.startsWith("+++") || line.startsWith("---")) -> Unit
            line.startsWith("+") -> added++
            line.startsWith("-") -> removed++
        }
    }
    return added to removed
}

internal fun lineCount(text: String): Int {
    if (text.isEmpty()) return 0
    val lines = text.count { it == '\n' }
    return if (text.endsWith('\n')) lines else lines + 1
}

/**
 * Lines added and removed by replacing [old] with [new], leaving out the lines they share at the
 * start and the end: an edit usually repeats a few unchanged lines around the change to find its
 * place, and those aren't changes.
 */
internal fun lineDelta(
    old: String,
    new: String,
): Pair<Int, Int> {
    val before = if (old.isEmpty()) emptyList() else old.removeSuffix("\n").split('\n')
    val after = if (new.isEmpty()) emptyList() else new.removeSuffix("\n").split('\n')
    var start = 0
    while (start < before.size && start < after.size && before[start] == after[start]) start++
    var end = 0
    while (end < before.size - start && end < after.size - start && before[before.size - 1 - end] == after[after.size - 1 - end]) end++
    return (after.size - start - end) to (before.size - start - end)
}
