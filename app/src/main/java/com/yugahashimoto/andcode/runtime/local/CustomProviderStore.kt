package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.data.connection.SecureSettingsRepository
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** A provider OpenCode's built-in catalogue does not know about: an OpenAI-compatible endpoint. */
@Serializable
data class CustomProviderDefinition(
    val id: String,
    val name: String,
    val baseUrl: String,
    val models: List<String>,
)

internal fun CustomProviderDefinition.normalized(): CustomProviderDefinition =
    copy(
        id = id.trim(),
        name = name.trim().ifEmpty { id.trim() },
        baseUrl = baseUrl.trim(),
        models = models.map(String::trim).filter(String::isNotEmpty).distinct(),
    )

/**
 * Providers the user typed in by hand because OpenCode's own catalogue does not offer their
 * platform, stored so a reinstalled or restarted local runtime does not forget them.
 *
 * Definitions live here rather than only in the running OpenCode process because the local
 * runtime's config is regenerated from this app's state, the same reasoning behind
 * [LocalProviderCredentialStore]. [syncToRuntime] writes them into `opencode.json` as a `provider`
 * entry using OpenCode's own OpenAI-compatible AI SDK adapter, on every local runtime start.
 */
class CustomProviderStore(
    private val load: () -> List<CustomProviderDefinition>,
    private val save: (List<CustomProviderDefinition>) -> Unit,
    private val loadSyncedIds: () -> Set<String> = { emptySet() },
    private val saveSyncedIds: (Set<String>) -> Unit = {},
    private val loadSyncedModelIds: () -> Map<String, Set<String>> = { emptyMap() },
    private val saveSyncedModelIds: (Map<String, Set<String>>) -> Unit = {},
    private val loadApiKeys: () -> Map<String, String> = { emptyMap() },
    private val json: Json = defaultJson,
) {
    constructor(settings: SecureSettingsRepository, json: Json = defaultJson) : this(
        load = { settings.customProviders },
        save = { settings.customProviders = it },
        loadSyncedIds = { settings.syncedCustomProviderIds },
        saveSyncedIds = { settings.syncedCustomProviderIds = it },
        loadSyncedModelIds = { settings.syncedCustomProviderModelIds },
        saveSyncedModelIds = { settings.syncedCustomProviderModelIds = it },
        loadApiKeys = { settings.providerApiKeys() },
        json = json,
    )

    fun definitions(): List<CustomProviderDefinition> = load()

    fun isCustom(providerId: String): Boolean = definitions().any { it.id == providerId.trim() }

    fun upsert(definition: CustomProviderDefinition) {
        val normalized = definition.normalized()
        require(normalized.id.isNotEmpty()) { "Provider id is required" }
        require(normalized.name.isNotEmpty()) { "Provider name is required" }
        require(normalized.baseUrl.isNotEmpty()) { "Base URL is required" }
        require(normalized.models.isNotEmpty()) { "At least one model id is required" }
        save(definitions().filterNot { it.id == normalized.id } + normalized)
    }

    fun remove(id: String) {
        val normalizedId = id.trim()
        save(definitions().filterNot { it.id == normalizedId })
    }

    /**
     * Merges stored definitions into the runtime's `opencode.json`, removing only the entries this
     * store previously wrote there itself (tracked via [loadSyncedIds]/[saveSyncedIds]) so a
     * provider defined some other way — or by hand-editing the file — is left untouched.
     *
     * Synchronized because a runtime start and a key change can both sync at once; each run reads
     * the stored keys inside the lock, so the last write always carries the newest key.
     */
    @Synchronized
    fun syncToRuntime(rootfs: File): File {
        val configFile = File(rootfs, "root/.config/opencode/opencode.json")
        val existingRoot = readExistingPayload(configFile)
        val providers = (existingRoot["provider"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()

        val current = definitions()
        val currentIds = current.map { it.id }.toSet()
        val previousSyncedModels = loadSyncedModelIds()
        val nextSyncedModels = mutableMapOf<String, Set<String>>()
        val apiKeys = loadApiKeys()
        (loadSyncedIds() - currentIds).forEach(providers::remove)
        current.forEach { definition ->
            // OpenCode 2.x has no integration for a provider defined in opencode.json, so its key
            // cannot go through the integration API; the provider's own options carry it instead.
            val configured = definition.toProviderConfig(apiKeys[definition.id]?.trim())
            val configuredModels = (configured["models"] as? JsonObject).orEmpty()
            val existingModels = (providers[definition.id] as? JsonObject)?.get("models") as? JsonObject
            val currentModelIds = definition.models.toSet()
            val removedModelIds = previousSyncedModels[definition.id].orEmpty() - currentModelIds
            val preservedExistingModels = existingModels.orEmpty().filterKeys { it !in removedModelIds }
            // Starting the runtime must not erase models added outside the app, or their custom
            // limits/options. Stored definitions supply missing ids and only models previously
            // written by this store are removed when an edit drops them.
            providers[definition.id] =
                JsonObject(
                    configured +
                        ("models" to JsonObject(configuredModels + preservedExistingModels)),
                )
            nextSyncedModels[definition.id] = currentModelIds
        }

        val updatedRoot = JsonObject(existingRoot + ("provider" to JsonObject(providers)))
        if (updatedRoot != existingRoot) {
            writeAtomically(configFile, json.encodeToString(updatedRoot))
        }
        saveSyncedIds(currentIds)
        saveSyncedModelIds(nextSyncedModels)
        return configFile
    }

    private fun readExistingPayload(configFile: File): JsonObject {
        if (!configFile.isFile) return JsonObject(emptyMap())
        return runCatching {
            json.parseToJsonElement(configFile.readText()).jsonObject
        }.getOrElse { error ->
            throw IllegalStateException(
                "Existing OpenCode opencode.json is invalid and was not modified",
                error,
            )
        }
    }

    private fun writeAtomically(
        destination: File,
        content: String,
    ) {
        destination.parentFile?.mkdirs()
        val temporary = File(destination.parentFile, "${destination.name}.tmp")
        temporary.delete()
        try {
            FileOutputStream(temporary).use { output ->
                output.write(content.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            temporary.setReadable(true, true)
            temporary.setWritable(true, true)
            Files.move(
                temporary.toPath(),
                destination.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            destination.setReadable(true, true)
            destination.setWritable(true, true)
        } finally {
            temporary.delete()
        }
    }

    companion object {
        private val defaultJson: Json =
            Json {
                ignoreUnknownKeys = true
                isLenient = true
                encodeDefaults = true
            }

        fun encodeList(
            definitions: List<CustomProviderDefinition>,
            json: Json = defaultJson,
        ): String = json.encodeToString(definitions)

        fun decodeList(
            raw: String?,
            json: Json = defaultJson,
        ): List<CustomProviderDefinition> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching { json.decodeFromString<List<CustomProviderDefinition>>(raw) }.getOrDefault(emptyList())
        }

        fun encodeSyncedModels(
            models: Map<String, Set<String>>,
            json: Json = defaultJson,
        ): String =
            json.encodeToString(
                models.entries
                    .associate { (providerId, modelIds) ->
                        providerId.trim() to modelIds.map(String::trim).filter(String::isNotEmpty).toSet()
                    }
                    .filterKeys(String::isNotEmpty),
            )

        fun decodeSyncedModels(
            raw: String?,
            json: Json = defaultJson,
        ): Map<String, Set<String>> {
            if (raw.isNullOrBlank()) return emptyMap()
            return runCatching {
                json.decodeFromString<Map<String, Set<String>>>(raw)
                    .mapKeys { it.key.trim() }
                    .filterKeys(String::isNotEmpty)
                    .mapValues { (_, ids) -> ids.map(String::trim).filter(String::isNotEmpty).toSet() }
            }.getOrDefault(emptyMap())
        }
    }
}

/** The OpenCode `provider.<id>` config shape for this definition, using its OpenAI-compatible AI SDK adapter. */
internal fun CustomProviderDefinition.toProviderConfig(apiKey: String? = null): JsonObject =
    buildJsonObject {
        put("npm", "@ai-sdk/openai-compatible")
        put("name", name)
        put(
            "options",
            buildJsonObject {
                put("baseURL", baseUrl)
                if (!apiKey.isNullOrBlank()) put("apiKey", apiKey)
            },
        )
        put(
            "models",
            buildJsonObject {
                models.forEach { modelId -> put(modelId, buildJsonObject { put("name", modelId) }) }
            },
        )
    }
