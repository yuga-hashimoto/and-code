package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.core.api.ProviderCatalog

/**
 * Models offered for Antigravity, read from `agy models`.
 *
 * Unlike Claude Code, the official CLI does enumerate what the signed-in account can actually use.
 * Since 1.1.17 each line is two whitespace-separated columns - the lowercase slug the CLI accepts on
 * `--model`, then a human label: `gemini-3.7-flash-low Gemini 3.7 Flash (Low)`. The 1.1.x releases
 * before that printed the bare slug only (`gemini-3.1-pro-high`). Only lines whose first token is a
 * slug are models: the CLI writes progress such as `Fetching available models...` and its errors to
 * stderr, and an older 1.1.1 release printed `Title Case (Variant)` headings. Treating any first
 * token as a slug made `Fetching` the default model, which the CLI then rejected on every send.
 */
object AntigravityModels {
    const val PROVIDER_ID = "antigravity"

    /** Shown until `agy models` has run once for a signed-in account. */
    private const val FALLBACK_MODEL = "default"

    /**
     * The reasoning-effort suffixes, and the only ones that split off a base slug.
     *
     * Measured against the CLI: `--model gemini-3.6-flash` alone was rejected with "requires
     * --effort (available: low, medium, high)", so an effort suffix belongs in `--effort`, not in
     * the model name; newer models add `xhigh`. The CLI's `--effort` flag also takes `max`, but no
     * listed model uses it as a suffix, and splitting it would break a model whose name merely ends
     * that way (`qwen-max`). `-thinking` is not an effort - `--model claude-opus-4-6-thinking` is
     * accepted as-is and adding `--effort` would conflict - so it stays part of the model slug.
     */
    private val EFFORT_SUFFIXES = setOf("low", "medium", "high", "xhigh")

    /**
     * What a model looks like on a line without a tab: it starts lowercase or with a digit, and its
     * separators (`-`, `.`, `_`, `:`, `/`, `@`, `+`, as custom models use) sit between letters or
     * digits. Progress lines, errors, headings and Title Case labels fail this. Lines in the
     * tab-separated listing are models whatever their first column looks like.
     */
    private val SLUG = Regex("^[a-z0-9][A-Za-z0-9]*(?:[-._:/@+][A-Za-z0-9]+)*$")

    /**
     * The first word of `Fetching available models...`, which earlier builds listed as a model and
     * which chats started then still carry.
     */
    private const val PROGRESS_LINE_ID = "Fetching"

    /** Splits a `models` line into its leading slug token and the display label after it. */
    private val WHITESPACE = Regex("\\s+")

    data class Entry(
        val base: String,
        val variant: String?,
        /** The CLI's own display name for the model, or null when the line carried no label. */
        val label: String? = null,
    ) {
        /** The slug the CLI prints and accepts on `--model` — never contains whitespace. */
        val slug: String get() = if (variant != null) "$base-$variant" else base
    }

    /**
     * Parses one model per non-blank line.
     *
     * The first whitespace-delimited token is always the slug; anything after it is the CLI's
     * display label for the picker. Within a bare slug (the pre-1.1.17 format), the last
     * hyphen-separated segment splits off only when it is a reasoning effort; `claude-sonnet-4-6`'s
     * last segment is `6` and `claude-opus-4-6-thinking`'s is `thinking`, so both stay whole -
     * splitting on every hyphen would cut version numbers like `4-6` apart.
     */
    fun parse(output: String): List<Entry> =
        output.lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .mapNotNull { line ->
                val firstBreak = WHITESPACE.find(line)?.range?.first ?: line.length
                val slug = line.take(firstBreak)
                if ('\t' !in line && !SLUG.matches(slug)) return@mapNotNull null
                entry(slug, line.drop(firstBreak).trim().takeIf(String::isNotEmpty))
            }
            .toList()

    private fun entry(
        slug: String,
        label: String?,
    ): Entry {
        val segments = slug.split('-')
        val last = segments.last()
        return if (segments.size > 1 && last in EFFORT_SUFFIXES) {
            Entry(segments.dropLast(1).joinToString("-"), last, label)
        } else {
            Entry(slug, null, label)
        }
    }

    /**
     * Groups parsed entries by base model name, in the order `agy models` printed them.
     *
     * An empty [entries] list (not signed in yet, or `agy models` failed) falls back to the single
     * placeholder model the picker showed before this existed, rather than an empty picker.
     */
    fun catalog(entries: List<Entry>): ProviderCatalog {
        if (entries.isEmpty()) {
            return ProviderCatalog(
                all =
                    listOf(
                        OpenCodeProvider(
                            PROVIDER_ID,
                            "Antigravity",
                            mapOf(FALLBACK_MODEL to OpenCodeModel(FALLBACK_MODEL, PROVIDER_ID, "Account default")),
                        ),
                    ),
                default = mapOf(PROVIDER_ID to FALLBACK_MODEL),
                connected = listOf(PROVIDER_ID),
            )
        }
        // One picker entry per line the CLI printed, effort included, rather than a base model plus
        // a separate effort chip. A model that has efforts *requires* one - the CLI rejects
        // `--model gemini-3.1-pro` with `--effort ""` - so an effort left unselected in another
        // control is not a valid state to be able to reach. Listing whole ids also keeps the picker
        // a one-to-one view of `agy models`. The CLI's own label (1.1.17+) names the row and the
        // bare slug stays the id/subtitle; older releases printed no label, so the id fills in.
        val models =
            entries.associate { entry ->
                val id = entry.slug
                id to OpenCodeModel(id = id, providerId = PROVIDER_ID, name = entry.label ?: id)
            }
        return ProviderCatalog(
            all = listOf(OpenCodeProvider(PROVIDER_ID, "Antigravity", models)),
            default = mapOf(PROVIDER_ID to entries.first().slug),
            connected = listOf(PROVIDER_ID),
        )
    }

    /**
     * CLI arguments for [model] (a base id from [catalog]) and [variant].
     *
     * A model that has efforts must carry one: measured against the CLI, `--model gemini-3.6-flash`
     * on its own fails with "requires --effort". A model that has none must not be given one, or the
     * CLI reports a conflict - hence `--effort` is emitted only for a real effort suffix.
     *
     * These must be placed *before* `--print`. `--print` takes the prompt as its value, so any flag
     * after it is swallowed as the prompt instead: `--print --mode accept-edits "hi"` sent the CLI
     * the literal prompt "--mode" and the model answered by explaining the flag.
     */
    fun cliArgs(
        model: String?,
        variant: String?,
    ): List<String> {
        val selected = model?.trim()?.takeIf(String::isNotEmpty) ?: return emptyList()
        // A stored id may carry its display label; only the first word is the slug.
        val slug = selected.split(WHITESPACE).first()
        if (selected == FALLBACK_MODEL || slug == PROGRESS_LINE_ID) return emptyList()
        // The picker's id is a whole CLI slug, so the effort is split back out of it here rather
        // than taken from [variant] - which is the chat's separate effort control and can legally be
        // unset. Reading it from the id means the pair sent to the CLI is always complete. Sessions
        // recorded while 1.1.17's two-column output was parsed whole carry a trailing display label
        // in the id, which never reaches `--model`.
        val entry = entry(slug, null)
        val effort = entry.variant ?: variant?.trim()?.lowercase()?.takeIf { it in EFFORT_SUFFIXES }
        return listOf("--model", entry.base) + (effort?.let { listOf("--effort", it) } ?: emptyList())
    }
}
