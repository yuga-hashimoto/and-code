package com.yugahashimoto.andcode.feature.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * What importing a config would do (#824).
 *
 * @property patch the part of the imported config that is merged into the runtime's config.
 * @property replaced settings already set to something else, as `key` or `section.key`.
 * @property skipped settings left as they are: AndCode's own MCP servers and the provider and
 *   model settings, which AndCode manages itself.
 */
internal data class ConfigImportPlan(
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
            val existing = current[key]
            if (incoming is JsonObject && existing is JsonObject) {
                incoming.forEach { (name, entry) ->
                    if (existing[name] != null && existing[name] != entry) replaced += "$key.$name"
                }
            } else if (existing != null && existing != incoming) {
                replaced += key
            }
            patch[key] = incoming
        }
        return ConfigImportPlan(JsonObject(patch), replaced, skipped)
    }

    /** [value] as it is imported under [key], or null when none of it is; what is left out goes in [skipped]. */
    private fun importable(
        key: String,
        value: JsonElement,
        builtInMcp: Set<String>,
        skipped: MutableList<String>,
    ): JsonElement? {
        if (key in keptKeys) {
            skipped += key
            return null
        }
        if (key != MCP || value !is JsonObject) return value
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
        var inString = false
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                out.append(c)
                if (c == '\\' && i + 1 < text.length) {
                    out.append(text[i + 1])
                    i++
                } else if (c == '"') {
                    inString = false
                }
                i++
            } else {
                val afterComment = commentEnd(text, i)
                when {
                    afterComment > i -> {
                        out.append(' ')
                        i = afterComment
                    }
                    c == ',' && nextSignificant(text, i + 1) in closers -> i++
                    else -> {
                        if (c == '"') inString = true
                        out.append(c)
                        i++
                    }
                }
            }
        }
        return out.toString()
    }

    /** Where a comment starting at [index] ends, or [index] when none starts there. */
    private fun commentEnd(
        text: String,
        index: Int,
    ): Int =
        when {
            text.startsWith("//", index) -> text.indexOf('\n', index).let { if (it < 0) text.length else it }
            text.startsWith("/*", index) -> text.indexOf("*/", index + 2).let { if (it < 0) text.length else it + 2 }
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
