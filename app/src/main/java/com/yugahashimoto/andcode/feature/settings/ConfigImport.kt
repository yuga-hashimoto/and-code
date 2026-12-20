package com.yugahashimoto.andcode.feature.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * What importing a config would do (#824).
 *
 * @property patch the part of the imported config that is merged into the runtime's config.
 * @property replaced settings already set to something else, as `key` or `section.key`.
 * @property skipped settings left as they are: AndCode's own MCP servers and the provider and
 *   model settings, which AndCode manages itself.
 */
data class ConfigImportPlan(
    val patch: JsonObject,
    val replaced: List<String>,
    val skipped: List<String>,
)

/**
 * Reads an `opencode.json` or `opencode.jsonc` someone has elsewhere, for example on their OpenCode
 * server, and works out how it merges into the runtime's own config.
 */
internal object ConfigImport {
    private const val MCP = "mcp"

    /** Top-level settings AndCode sets up itself, which an imported config must not overwrite. */
    private val keptKeys =
        setOf("\$schema", "provider", "model", "small_model", "enabled_providers", "disabled_providers")

    private val closers = setOf('}', ']')

    /** Parses [text] as JSON with comments and trailing commas allowed; fails unless it is an object. */
    fun parse(text: String): Result<JsonObject> =
        runCatching {
            Json.parseToJsonElement(stripJsonc(text)) as? JsonObject
                ?: throw IllegalArgumentException("the config must be a JSON object")
        }

    fun plan(
        current: JsonObject,
        imported: JsonObject,
        builtInMcp: Set<String>,
    ): ConfigImportPlan {
        val patch = linkedMapOf<String, JsonElement>()
        val replaced = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        for ((key, value) in imported) {
            val incoming = importable(key, value, builtInMcp, skipped) ?: continue
            replaced += replacedBy(key, current[key], incoming)
            patch[key] = incoming
        }
        return ConfigImportPlan(JsonObject(patch), replaced, skipped)
    }

    /** The settings under [key] that [incoming] changes from what [existing] has. */
    private fun replacedBy(
        key: String,
        existing: JsonElement?,
        incoming: JsonElement,
    ): List<String> =
        when {
            incoming is JsonObject && existing is JsonObject ->
                incoming.filter { (name, entry) -> existing[name] != null && existing[name] != entry }.keys.map { "$key.$it" }
            existing != null && existing != incoming -> listOf(key)
            else -> emptyList()
        }

    /** [value] as it is imported under [key], or null when none of it is; what is left out goes in [skipped]. */
    private fun importable(
        key: String,
        value: JsonElement,
        builtInMcp: Set<String>,
        skipped: MutableList<String>,
    ): JsonElement? {
        // A null, or an MCP section that is not an object, would wipe the whole section on merge.
        val wipesSection = value is JsonNull || (key == MCP && value !is JsonObject)
        if (key in keptKeys || wipesSection) {
            skipped += key
            return null
        }
        if (value !is JsonObject || key != MCP) return value
        value.keys.filter { it in builtInMcp }.forEach { skipped += "$MCP.$it" }
        return JsonObject(value.filterKeys { it !in builtInMcp }).takeIf { it.isNotEmpty() }
    }

    /**
     * Drops `//` and block comments and trailing commas outside strings, so a `.jsonc` file reads
     * as plain JSON. A comment becomes a space, so it never joins two tokens together.
     */
    internal fun stripJsonc(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val afterComment = commentEnd(text, i)
            i =
                when {
                    c == '"' -> copyString(text, i, out)
                    afterComment > i -> {
                        out.append(' ')
                        afterComment
                    }
                    c == ',' && nextSignificant(text, i + 1) in closers -> i + 1
                    else -> {
                        out.append(c)
                        i + 1
                    }
                }
        }
        return out.toString()
    }

    /** Copies the string literal that opens at [start] into [out] and returns the index after it. */
    private fun copyString(
        text: String,
        start: Int,
        out: StringBuilder,
    ): Int {
        out.append(text[start])
        var i = start + 1
        while (i < text.length) {
            val c = text[i]
            out.append(c)
            i++
            if (c == '\\' && i < text.length) {
                out.append(text[i])
                i++
            } else if (c == '"') {
                return i
            }
        }
        return i
    }

    /** Where a comment starting at [index] ends, or [index] when none starts there. */
    private fun commentEnd(
        text: String,
        index: Int,
    ): Int =
        when {
            text.startsWith("//", index) -> text.indexOf('\n', index).let { if (it < 0) text.length else it }
            text.startsWith("/*", index) ->
                text.indexOf("*/", index + 2).let {
                    require(it >= 0) { "unterminated block comment" }
                    it + 2
                }
            else -> index
        }

    /** The first character from [from] on that is not whitespace or inside a comment, or null. */
    private fun nextSignificant(
        text: String,
        from: Int,
    ): Char? {
        var i = from
        while (i < text.length) {
            val skipped = commentEnd(text, i)
            if (skipped > i) {
                i = skipped
            } else if (text[i].isWhitespace()) {
                i++
            } else {
                return text[i]
            }
        }
        return null
    }
}
