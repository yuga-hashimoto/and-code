package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * One model entry returned by Claude Code's stream-json `initialize` or `list_models` control response.
 *
 * Only the model fields are kept; the `account` block of the same response is never parsed or
 * persisted.
 */
@Serializable
data class ClaudeModelInfo(
    val value: String,
    val displayName: String,
    val description: String? = null,
    /** Full model id the alias currently resolves to, when the CLI reports one. */
    val resolvedModel: String? = null,
)

/**
 * Models offered for Claude Code's `--model`.
 *
 * The CLI advertises the account's available models in its stream-json `initialize` control
 * response. When that list has been fetched and cached, the picker builds its catalog from it with
 * aliases first; before a fetch succeeds (fresh install, offline, not signed in, older CLI), it
 * falls back to the stable CLI aliases enriched with any resolved ids learned from run output.
 */
object ClaudeModels {
    const val PROVIDER_ID = "claude-code"

    /** Used until the user picks one; the mid-range alias is the safest assumption. */
    const val DEFAULT_MODEL = "sonnet"

    private const val DEFAULT_ALIAS = "default"

    /** Aliases the CLI accepts, in the order the fallback picker should show them. */
    private val ALIASES = listOf("fable", "opus", DEFAULT_MODEL, "haiku")

    /** Values `--effort` accepts. Surfaced as model variants so the chat's thinking chip picks them up. */
    private val EFFORT_LEVELS = listOf("low", "medium", "high", "xhigh", "max")

    const val INITIALIZE_REQUEST_ID = "init-1"

    /** Stream-json control request that returns the account's available models without running a turn. */
    const val INITIALIZE_REQUEST_JSON =
        """{"type":"control_request","request_id":"$INITIALIZE_REQUEST_ID","request":{"subtype":"initialize"}}"""

    /** Request ids of the `list_models` polls; anything else on stdout is unrelated. */
    const val LIST_MODELS_REQUEST_ID_PREFIX = "list-"

    /** How many `list_models` polls one lookup sends; the account fetch usually finishes in a few. */
    const val LIST_MODELS_POLL_COUNT = 6

    /** Spacing between `list_models` polls, so the CLI's own account fetch has time to land. */
    const val LIST_MODELS_POLL_INTERVAL_MILLIS = 500L

    /** How long the CLI is kept alive after the last poll before its stdin is closed. */
    const val LIST_MODELS_GRACE_MILLIS = 2_000L

    /** Stream-json control request that asks a live CLI process for its current model list. */
    fun listModelsRequestJson(poll: Int): String =
        """{"type":"control_request","request_id":"$LIST_MODELS_REQUEST_ID_PREFIX$poll","request":{"subtype":"list_models"}}"""

    /**
     * Arguments for a CLI that the app starts by itself in the background.
     *
     * It must leave no session behind, and must not run the user's or the project's hooks or start
     * their MCP servers: `--strict-mcp-config` with no `--mcp-config` leaves out the configured MCP
     * servers, and `disableAllHooks`, passed with `--settings` so that no user, project or local
     * settings file outranks it, turns the hooks off. Administrator-managed settings still outrank
     * both. The settings files are still read, because a provider's `env` and
     * `apiKeyHelper` live there; do not add `--setting-sources`, `--bare` or `--restricted`.
     * `--safe-mode` would also stop both, but only CLIs from 2.1.169 on have it.
     */
    private val BACKGROUND_CLI_ARGS: List<String> =
        listOf(
            "--no-session-persistence",
            "--strict-mcp-config",
            "--settings",
            """{"disableAllHooks":true}""",
        )

    /** Arguments for a stream-json session used only to query `initialize`. The last ones are [BACKGROUND_CLI_ARGS]. */
    val INITIALIZE_CLI_ARGS: List<String> =
        listOf(
            "--print",
            "--input-format",
            "stream-json",
            "--output-format",
            "stream-json",
            "--verbose",
        ) + BACKGROUND_CLI_ARGS

    /**
     * Arguments for one answer to [instruction] from the fastest model, without tools. `--tools` takes
     * every value up to the next option, so the instruction must not follow it directly.
     */
    fun titleCliArgs(instruction: String): List<String> =
        listOf("--print", "--model", "haiku", "--tools", "") + BACKGROUND_CLI_ARGS + instruction

    private val defaultJson =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    /**
     * Outcome of inspecting one stdout line while waiting for an `initialize` or `list_models`
     * control response.
     */
    sealed interface InitializeLineResult {
        /** Line is unrelated (e.g. a system hook event, a blank line or another request id); keep reading. */
        data object Ignored : InitializeLineResult

        /** Matching `control_response` succeeded with the account's available models. */
        data class Models(val models: List<ClaudeModelInfo>) : InitializeLineResult

        /** Matching `control_response` reported an error or an unusable model list. */
        data class Failed(val reason: String) : InitializeLineResult
    }

    /**
     * Parses one stdout line from Claude Code's stream-json `initialize` exchange.
     *
     * Never inspects or includes the response's `account` block so account details cannot leak
     * into logs or caches.
     */
    fun parseInitializeResponseLine(
        line: String,
        requestId: String = INITIALIZE_REQUEST_ID,
        json: Json = defaultJson,
    ): InitializeLineResult = parseResponseLine(line, json) { it == requestId }

    /**
     * Parses one stdout line from Claude Code's stream-json `list_models` exchange.
     *
     * Answers [InitializeLineResult.Ignored] unless the response is a `control_response` carrying a
     * [LIST_MODELS_REQUEST_ID_PREFIX] request id; never inspects or includes the `account` block.
     */
    fun parseListModelsResponseLine(
        line: String,
        json: Json = defaultJson,
    ): InitializeLineResult = parseResponseLine(line, json) { it != null && it.startsWith(LIST_MODELS_REQUEST_ID_PREFIX) }

    private fun parseResponseLine(
        line: String,
        json: Json,
        matchesRequestId: (String?) -> Boolean,
    ): InitializeLineResult {
        if (line.isBlank()) return InitializeLineResult.Ignored
        val root = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return InitializeLineResult.Ignored
        if (root.string("type") != "control_response") return InitializeLineResult.Ignored
        val outer = root["response"] as? JsonObject ?: return InitializeLineResult.Failed("missing response object")
        if (!matchesRequestId(outer.string("request_id"))) return InitializeLineResult.Ignored
        val subtype = outer.string("subtype")
        if (subtype != "success") return InitializeLineResult.Failed("control_response subtype=$subtype")
        val payload = outer["response"] as? JsonObject ?: return InitializeLineResult.Failed("missing response payload")
        val entries = payload["models"] as? JsonArray ?: return InitializeLineResult.Failed("missing models array")
        val seen = linkedSetOf<String>()
        val models =
            entries.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val value = obj.string("value")?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
                if (!seen.add(value)) return@mapNotNull null
                val displayName = obj.string("displayName")?.trim()?.takeIf(String::isNotEmpty) ?: value
                val description = obj.string("description")?.trim()?.takeIf(String::isNotEmpty)
                val resolvedModel = obj.string("resolvedModel")?.trim()?.takeIf(String::isNotEmpty)
                ClaudeModelInfo(
                    value = value,
                    displayName = displayName,
                    description = description,
                    resolvedModel = resolvedModel,
                )
            }
        return if (models.isEmpty()) {
            InitializeLineResult.Failed("models list was empty")
        } else {
            InitializeLineResult.Models(models)
        }
    }

    /** CLI argument for [effort], or null to leave the model's own default in place. */
    fun cliEffort(effort: String?): String? = effort?.takeIf { it in EFFORT_LEVELS }

    /**
     * Builds the picker catalog from [fetched] when available, otherwise from [ALIASES] and
     * [resolved].
     *
     * Any model id in [rememberedIds] that is not already in the catalog is appended so reopened
     * sessions that point at an older or unlisted model stay selectable and keep effort variants.
     *
     * @param resolved alias to the model id Claude reported for it, as learned from run output.
     * @param fetched models returned by Claude Code's `initialize` control response.
     * @param rememberedIds model ids currently remembered by open sessions.
     */
    fun catalog(
        resolved: Map<String, String> = emptyMap(),
        fetched: List<ClaudeModelInfo> = emptyList(),
        rememberedIds: Collection<String> = emptyList(),
    ): ProviderCatalog {
        val variants = EFFORT_LEVELS.associateWith { JsonPrimitive(it) }
        val models = linkedMapOf<String, OpenCodeModel>()
        if (fetched.isNotEmpty()) {
            val (aliases, others) = fetched.partition { isAlias(it.value) }
            (aliases + others).forEach { entry ->
                models.putIfAbsent(
                    entry.value,
                    OpenCodeModel(
                        id = entry.value,
                        providerId = PROVIDER_ID,
                        name = modelName(entry, resolved),
                        variants = variants,
                    ),
                )
            }
        } else {
            ALIASES.forEach { alias ->
                models[alias] =
                    OpenCodeModel(
                        id = alias,
                        providerId = PROVIDER_ID,
                        name = resolved[alias] ?: alias.replaceFirstChar(Char::titlecase),
                        variants = variants,
                    )
            }
        }
        rememberedIds.forEach { rawId ->
            val id = rawId.trim()
            if (id.isNotEmpty() && id !in models) {
                models[id] =
                    OpenCodeModel(
                        id = id,
                        providerId = PROVIDER_ID,
                        name = resolved[id] ?: id,
                        variants = variants,
                    )
            }
        }
        val defaultModel = DEFAULT_MODEL.takeIf { it in models } ?: models.keys.firstOrNull() ?: DEFAULT_MODEL
        return ProviderCatalog(
            all =
                listOf(
                    OpenCodeProvider(
                        id = PROVIDER_ID,
                        name = "Claude Code",
                        models = models,
                    ),
                ),
            default = mapOf(PROVIDER_ID to defaultModel),
            connected = listOf(PROVIDER_ID),
        )
    }

    /**
     * CLI argument for [modelId].
     *
     * An id this build does not know about is still passed through: the CLI validates it, and
     * refusing it here would strand a session that remembers a newer alias or a full model name.
     */
    fun cliModel(modelId: String?): String? = modelId?.takeIf(String::isNotBlank)

    /** How a message names [modelId], the picker's id for it, so reopening the chat can select it again. */
    fun reference(modelId: String): OpenCodeModelReference = OpenCodeModelReference(PROVIDER_ID, modelId)

    /**
     * The picker name for a fetched entry.
     *
     * A versionless display name such as "Opus" says nothing a user can tell apart from another
     * Opus, so the CLI's own full id is more useful when it provides one, or the id learned from
     * runs when it does not. Entries that already name a version keep that friendlier name, and
     * `default` is a deliberate label rather than a model.
     */
    private fun modelName(
        entry: ClaudeModelInfo,
        resolved: Map<String, String>,
    ): String =
        if (entry.value != DEFAULT_ALIAS && entry.displayName.none { it.isDigit() }) {
            entry.resolvedModel ?: resolved[entry.value] ?: entry.displayName
        } else {
            entry.displayName
        }

    private fun isAlias(value: String): Boolean = value == DEFAULT_ALIAS || value in ALIASES || !value.startsWith("claude-")

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
