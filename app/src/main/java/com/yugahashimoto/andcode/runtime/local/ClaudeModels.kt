package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File

/**
 * One model entry returned by Claude Code's stream-json `initialize` control response.
 *
 * Only the model fields are kept; the `account` block of the same response is never parsed or
 * persisted.
 */
@Serializable
data class ClaudeModelInfo(
    val value: String,
    val displayName: String,
    val description: String? = null,
)

/**
 * On-disk cache of the last fetched Claude Code model list, kept alongside
 * `claude-resolved-models.json` so the model picker never blocks on spawning the CLI.
 */
@Serializable
internal data class ClaudeModelCatalogSnapshot(
    val fetchedAtMillis: Long,
    val models: List<ClaudeModelInfo>,
)

internal class ClaudeModelCatalogCache(
    private val file: File,
    private val json: Json,
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var snapshot: ClaudeModelCatalogSnapshot? = loadFromDisk()

    @Synchronized
    fun models(): List<ClaudeModelInfo> = snapshot?.models.orEmpty()

    @Synchronized
    fun isFresh(): Boolean {
        val current = snapshot ?: return false
        if (current.models.isEmpty()) return false
        val age = clock() - current.fetchedAtMillis
        return age in 0 until ttlMillis
    }

    @Synchronized
    fun save(models: List<ClaudeModelInfo>) {
        if (models.isEmpty()) return
        val updated = ClaudeModelCatalogSnapshot(fetchedAtMillis = clock(), models = models)
        snapshot = updated
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(json.encodeToString(ClaudeModelCatalogSnapshot.serializer(), updated))
        }
    }

    private fun loadFromDisk(): ClaudeModelCatalogSnapshot? =
        runCatching {
            if (!file.isFile) return null
            json.decodeFromString(ClaudeModelCatalogSnapshot.serializer(), file.readText())
                .takeIf { it.models.isNotEmpty() }
        }.getOrNull()

    companion object {
        /** Fresh enough to pick up new releases without spawning PRoot on every picker tap. */
        const val DEFAULT_TTL_MILLIS = 6L * 60L * 60L * 1000L
    }
}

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

    /** Arguments for a non-persistent stream-json session used only to query `initialize`. */
    val INITIALIZE_CLI_ARGS: List<String> =
        listOf(
            "--print",
            "--input-format",
            "stream-json",
            "--output-format",
            "stream-json",
            "--verbose",
            "--no-session-persistence",
        )

    private val defaultJson =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    /** Outcome of inspecting one stdout line while waiting for the `initialize` control response. */
    sealed interface InitializeLineResult {
        /** Line is unrelated (e.g. a system hook event or blank line); keep reading. */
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
    ): InitializeLineResult {
        if (line.isBlank()) return InitializeLineResult.Ignored
        val root = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return InitializeLineResult.Ignored
        if (root.string("type") != "control_response") return InitializeLineResult.Ignored
        val outer = root["response"] as? JsonObject ?: return InitializeLineResult.Failed("missing response object")
        if (outer.string("request_id") != requestId) return InitializeLineResult.Ignored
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
                ClaudeModelInfo(value = value, displayName = displayName, description = description)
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
                        name = entry.displayName,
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

    private fun isAlias(value: String): Boolean = value == DEFAULT_ALIAS || value in ALIASES || !value.startsWith("claude-")

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
