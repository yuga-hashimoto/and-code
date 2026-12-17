package com.yugahashimoto.andcode.runtime.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CustomProviderStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `encode and decode round trip`() {
        val definitions = listOf(CustomProviderDefinition("acme", "Acme", "https://acme.example/v1", listOf("acme-large")))
        val encoded = CustomProviderStore.encodeList(definitions)
        assertEquals(definitions, CustomProviderStore.decodeList(encoded))
    }

    @Test
    fun `decode ignores malformed payload`() {
        assertEquals(emptyList<CustomProviderDefinition>(), CustomProviderStore.decodeList("not-json"))
        assertEquals(emptyList<CustomProviderDefinition>(), CustomProviderStore.decodeList(null))
    }

    @Test
    fun `upsert normalizes id, name and models before saving`() {
        val memory = memoryStore()

        memory.store.upsert(
            CustomProviderDefinition(
                id = "  acme  ",
                name = "  ",
                baseUrl = " https://acme.example/v1 ",
                models = listOf(" acme-large ", "", "acme-large", "acme-small"),
            ),
        )

        val saved = memory.store.definitions().single()
        assertEquals("acme", saved.id)
        assertEquals("acme", saved.name)
        assertEquals("https://acme.example/v1", saved.baseUrl)
        assertEquals(listOf("acme-large", "acme-small"), saved.models)
    }

    @Test
    fun `upsert replaces an existing definition with the same id`() {
        val memory = memoryStore()
        memory.store.upsert(CustomProviderDefinition("acme", "Acme", "https://old.example/v1", listOf("m1")))

        memory.store.upsert(CustomProviderDefinition("acme", "Acme Two", "https://new.example/v1", listOf("m2")))

        val saved = memory.store.definitions().single()
        assertEquals("Acme Two", saved.name)
        assertEquals("https://new.example/v1", saved.baseUrl)
        assertEquals(listOf("m2"), saved.models)
    }

    @Test
    fun `upsert rejects a definition with no models`() {
        val memory = memoryStore()

        assertThrows(IllegalArgumentException::class.java) {
            memory.store.upsert(CustomProviderDefinition("acme", "Acme", "https://acme.example/v1", emptyList()))
        }
    }

    @Test
    fun `remove drops the definition by id`() {
        val memory = memoryStore()
        memory.store.upsert(CustomProviderDefinition("acme", "Acme", "https://acme.example/v1", listOf("m1")))

        memory.store.remove("acme")

        assertTrue(memory.store.definitions().isEmpty())
    }

    @Test
    fun `sync writes a provider entry into opencode json`() {
        val rootfs = temp.newFolder("rootfs")
        val memory = memoryStore()
        memory.store.upsert(CustomProviderDefinition("acme", "Acme", "https://acme.example/v1", listOf("acme-large", "acme-small")))

        val configFile = memory.store.syncToRuntime(rootfs)

        assertTrue(configFile.exists())
        val provider = Json.parseToJsonElement(configFile.readText()).jsonObject["provider"]!!.jsonObject["acme"]!!.jsonObject
        assertEquals("@ai-sdk/openai-compatible", provider["npm"]!!.jsonPrimitive.content)
        assertEquals("Acme", provider["name"]!!.jsonPrimitive.content)
        assertEquals("https://acme.example/v1", provider["options"]!!.jsonObject["baseURL"]!!.jsonPrimitive.content)
        val models = provider["models"]!!.jsonObject
        assertTrue("acme-large" in models)
        assertTrue("acme-small" in models)
        assertEquals(setOf("acme"), memory.syncedIds)
    }

    @Test
    fun `sync writes the stored api key into the provider options and drops it once cleared`() {
        val rootfs = temp.newFolder("key-rootfs")
        val memory = memoryStore()
        memory.store.upsert(CustomProviderDefinition("acme", "Acme", "https://acme.example/v1", listOf("m1")))
        memory.apiKeys["acme"] = " sk-acme "

        val configFile = memory.store.syncToRuntime(rootfs)

        fun options() =
            Json.parseToJsonElement(configFile.readText()).jsonObject["provider"]!!
                .jsonObject["acme"]!!.jsonObject["options"]!!.jsonObject
        assertEquals("sk-acme", options()["apiKey"]!!.jsonPrimitive.content)
        assertEquals("https://acme.example/v1", options()["baseURL"]!!.jsonPrimitive.content)

        memory.apiKeys.remove("acme")
        memory.store.syncToRuntime(rootfs)

        assertFalse("apiKey" in options())
    }

    @Test
    fun `isCustom matches only stored definitions`() {
        val memory = memoryStore()
        memory.store.upsert(CustomProviderDefinition("acme", "Acme", "https://acme.example/v1", listOf("m1")))

        assertTrue(memory.store.isCustom("acme"))
        assertFalse(memory.store.isCustom("openai"))
    }

    @Test
    fun `sync preserves hand-written provider entries it does not own`() {
        val rootfs = temp.newFolder("preserve-rootfs")
        val configFile =
            File(rootfs, "root/.config/opencode/opencode.json").apply {
                parentFile.mkdirs()
                writeText("""{"provider":{"handwritten":{"npm":"@ai-sdk/openai-compatible","name":"Hand"}}}""")
            }
        val memory = memoryStore()
        memory.store.upsert(CustomProviderDefinition("acme", "Acme", "https://acme.example/v1", listOf("m1")))

        memory.store.syncToRuntime(rootfs)

        val providers = Json.parseToJsonElement(configFile.readText()).jsonObject["provider"]!!.jsonObject
        assertTrue("handwritten" in providers)
        assertTrue("acme" in providers)
    }

    @Test
    fun `sync removes an entry this store previously wrote once its definition is gone`() {
        val rootfs = temp.newFolder("removal-rootfs")
        val memory = memoryStore()
        memory.store.upsert(CustomProviderDefinition("acme", "Acme", "https://acme.example/v1", listOf("m1")))
        memory.store.syncToRuntime(rootfs)

        memory.store.remove("acme")
        val configFile = memory.store.syncToRuntime(rootfs)

        val providers = Json.parseToJsonElement(configFile.readText()).jsonObject["provider"]?.jsonObject.orEmpty()
        assertFalse("acme" in providers)
        assertTrue(memory.syncedIds.isEmpty())
    }

    @Test
    fun `malformed existing config is preserved and sync fails`() {
        val rootfs = temp.newFolder("malformed-rootfs")
        val configFile =
            File(rootfs, "root/.config/opencode/opencode.json").apply {
                parentFile.mkdirs()
                writeText("not-json")
            }
        val memory = memoryStore()
        memory.store.upsert(CustomProviderDefinition("acme", "Acme", "https://acme.example/v1", listOf("m1")))

        assertThrows(IllegalStateException::class.java) {
            memory.store.syncToRuntime(rootfs)
        }

        assertEquals("not-json", configFile.readText())
    }

    @Test
    fun `sync preserves existing model ids and metadata while adding missing stored models`() {
        val rootfs = temp.newFolder("models-rootfs")
        val configFile =
            File(rootfs, "root/.config/opencode/opencode.json").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    {
                      "disabled_providers": ["opencode"],
                      "provider": {
                        "acme": {
                          "models": {
                            "manual": {"name": "Manual model", "options": {"temperature": 0.5}},
                            "shared": {"name": "Custom name", "limit": {"context": 100000}}
                          }
                        }
                      }
                    }
                    """.trimIndent(),
                )
            }
        val before = Json.parseToJsonElement(configFile.readText()).jsonObject
        val originalModels = before["provider"]!!.jsonObject["acme"]!!.jsonObject["models"]!!.jsonObject
        val memory = memoryStore()
        memory.store.upsert(CustomProviderDefinition("acme", "Acme", "https://acme.example/v1", listOf("shared", "new")))

        memory.store.syncToRuntime(rootfs)

        val after = Json.parseToJsonElement(configFile.readText()).jsonObject
        val models = after["provider"]!!.jsonObject["acme"]!!.jsonObject["models"]!!.jsonObject
        assertEquals(setOf("manual", "shared", "new"), models.keys)
        assertEquals(originalModels["manual"], models["manual"])
        assertEquals(originalModels["shared"], models["shared"])
        assertEquals(before["disabled_providers"], after["disabled_providers"])

        memory.store.syncToRuntime(rootfs)
        assertEquals(after, Json.parseToJsonElement(configFile.readText()).jsonObject)
    }

    @Test
    fun `sync removes models previously written by this store when an edit drops them while keeping manual models`() {
        val rootfs = temp.newFolder("prune-models-rootfs")
        val configFile =
            File(rootfs, "root/.config/opencode/opencode.json").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    {
                      "provider": {
                        "acme": {
                          "models": {
                            "manual": {"name": "Manual model"}
                          }
                        }
                      }
                    }
                    """.trimIndent(),
                )
            }
        val acmeId = "acme"
        val initial = CustomProviderDefinition(acmeId, "Acme", "https://acme.example/v1", listOf("m1", "m2"))
        val memory = memoryStore()
        memory.store.upsert(initial)
        memory.store.syncToRuntime(rootfs)

        memory.store.upsert(initial.copy(models = listOf("m2")))
        memory.store.syncToRuntime(rootfs)

        val after = Json.parseToJsonElement(configFile.readText()).jsonObject
        val models = after["provider"]!!.jsonObject[acmeId]!!.jsonObject["models"]!!.jsonObject
        assertEquals(setOf("m2", "manual"), models.keys)
        assertEquals(mapOf(acmeId to setOf("m2")), memory.syncedModels)
    }

    @Test
    fun `encodeSyncedModels and decodeSyncedModels round trip and tolerate malformed payloads`() {
        val original = mapOf("provider-a" to setOf("model-1", "model-2"))
        val encoded = CustomProviderStore.encodeSyncedModels(original)
        assertEquals(original, CustomProviderStore.decodeSyncedModels(encoded))
        assertEquals(emptyMap<String, Set<String>>(), CustomProviderStore.decodeSyncedModels("not-json"))
        assertEquals(emptyMap<String, Set<String>>(), CustomProviderStore.decodeSyncedModels(null))
    }

    private fun memoryStore(): MemoryProviderStore {
        val definitions = mutableListOf<CustomProviderDefinition>()
        val syncedIds = mutableSetOf<String>()
        val syncedModels = mutableMapOf<String, Set<String>>()
        val apiKeys = mutableMapOf<String, String>()
        val store =
            CustomProviderStore(
                load = { definitions.toList() },
                save = {
                    definitions.clear()
                    definitions.addAll(it)
                },
                loadSyncedIds = { syncedIds.toSet() },
                saveSyncedIds = {
                    syncedIds.clear()
                    syncedIds.addAll(it)
                },
                loadSyncedModelIds = { syncedModels.toMap() },
                saveSyncedModelIds = {
                    syncedModels.clear()
                    syncedModels.putAll(it)
                },
                loadApiKeys = { apiKeys.toMap() },
            )
        return MemoryProviderStore(store, syncedIds, syncedModels, apiKeys)
    }

    private data class MemoryProviderStore(
        val store: CustomProviderStore,
        val syncedIds: MutableSet<String>,
        val syncedModels: MutableMap<String, Set<String>>,
        val apiKeys: MutableMap<String, String>,
    )
}
