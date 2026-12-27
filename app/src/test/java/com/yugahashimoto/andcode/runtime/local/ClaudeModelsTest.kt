package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ClaudeModelsTest {
    @get:Rule val folder = TemporaryFolder()

    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

    private val expectedEfforts = listOf("low", "medium", "high", "xhigh", "max")

    private val initializeResponseLine =
        """
        {"type":"control_response","response":{"subtype":"success","request_id":"init-1","response":{"models":[
          {"value":"default","displayName":"Default (recommended)","description":"Opus 5.5 · Best for everyday, complex tasks"},
          {"value":"opus","displayName":"Opus 5.5","description":"Best for everyday, complex tasks"},
          {"value":"sonnet","displayName":"Sonnet 5.5","description":"Efficient for routine tasks"},
          {"value":"fable","displayName":"Fable 5.2","description":"Most capable for your hardest and longest-running tasks"},
          {"value":"haiku","displayName":"Haiku 5.5","description":"Fastest for quick answers"},
          {"value":"claude-fable-5-1","displayName":"Fable 5.1","description":"Previous Fable release"},
          {"value":"claude-haiku-4-5-20251001","displayName":"Haiku 4.5","description":"Previous Haiku release"},
          {"value":"claude-sonnet-5","displayName":"Sonnet 5","description":"Previous Sonnet release"},
          {"value":"claude-opus-5","displayName":"Opus 5","description":"Previous Opus release"},
          {"value":"claude-fable-5","displayName":"Fable 5","description":"Previous Fable release"},
          {"value":"claude-opus-4-8","displayName":"Opus 4.8","description":"Older Opus release"},
          {"value":"claude-opus-4-7","displayName":"Opus 4.7","description":"Older Opus release"},
          {"value":"claude-opus-4-6","displayName":"Opus 4.6","description":"Older Opus release"},
          {"value":"claude-sonnet-4-6","displayName":"Sonnet 4.6","description":"Older Sonnet release"}
        ],"commands":["/help"]}}}
        """.trimIndent().replace("\n", "")

    @Test
    fun `parses the initialize control response model list`() {
        val result = ClaudeModels.parseInitializeResponseLine(initializeResponseLine, json = json)
        val parsed = result as ClaudeModels.InitializeLineResult.Models

        assertEquals(14, parsed.models.size)
        assertEquals(
            ClaudeModelInfo(
                value = "default",
                displayName = "Default (recommended)",
                description = "Opus 5.5 · Best for everyday, complex tasks",
            ),
            parsed.models.first(),
        )
        assertEquals(
            ClaudeModelInfo(
                value = "claude-sonnet-4-6",
                displayName = "Sonnet 4.6",
                description = "Older Sonnet release",
            ),
            parsed.models.last(),
        )
    }

    @Test
    fun `parses the optional resolved model`() {
        val line =
            """
            {"type":"control_response","response":{"subtype":"success","request_id":"init-1","response":{"models":[
              {"value":"opus","displayName":"Opus","resolvedModel":"claude-opus-5-5"},
              {"value":"sonnet","displayName":"Sonnet 5.5"}
            ]}}}
            """.trimIndent().replace("\n", "")

        val parsed = ClaudeModels.parseInitializeResponseLine(line, json = json) as ClaudeModels.InitializeLineResult.Models

        assertEquals("claude-opus-5-5", parsed.models.first().resolvedModel)
        assertEquals(null, parsed.models.last().resolvedModel)
    }

    @Test
    fun `ignores hook lines and responses for other request ids`() {
        assertEquals(
            ClaudeModels.InitializeLineResult.Ignored,
            ClaudeModels.parseInitializeResponseLine("""{"type":"system","subtype":"hook_started"}""", json = json),
        )
        assertEquals(
            ClaudeModels.InitializeLineResult.Ignored,
            ClaudeModels.parseInitializeResponseLine(
                """{"type":"control_response","response":{"subtype":"success","request_id":"other","response":{"models":[]}}}""",
                json = json,
            ),
        )
        assertEquals(
            ClaudeModels.InitializeLineResult.Ignored,
            ClaudeModels.parseInitializeResponseLine("not json at all", json = json),
        )
    }

    @Test
    fun `fails soft on error or empty initialize responses`() {
        val errorResult =
            ClaudeModels.parseInitializeResponseLine(
                """{"type":"control_response","response":{"subtype":"error","request_id":"init-1","error":"not signed in"}}""",
                json = json,
            )
        assertTrue(errorResult is ClaudeModels.InitializeLineResult.Failed)

        val emptyResult =
            ClaudeModels.parseInitializeResponseLine(
                """{"type":"control_response","response":{"subtype":"success","request_id":"init-1","response":{"models":[]}}}""",
                json = json,
            )
        assertTrue(emptyResult is ClaudeModels.InitializeLineResult.Failed)
    }

    private val backgroundStarts = listOf(ClaudeModels.INITIALIZE_CLI_ARGS, ClaudeModels.titleCliArgs("Name this chat"))

    @Test
    fun `a start in the background starts no MCP server and leaves no session`() {
        for (arguments in backgroundStarts) {
            assertTrue("--strict-mcp-config" in arguments)
            // Strict mode still starts whatever an explicit `--mcp-config` names, so none may be given.
            assertTrue(arguments.none { it.startsWith("--mcp-config") })
            assertTrue("--no-session-persistence" in arguments)
        }
    }

    @Test
    fun `a start in the background runs no hooks`() {
        for (arguments in backgroundStarts) {
            // `--settings` outranks user, project and local settings, so none of them can undo this.
            val flag = arguments.indexOf("--settings")
            assertTrue("--settings is missing", flag >= 0)
            val settings = json.parseToJsonElement(arguments[flag + 1]).jsonObject
            // The whole object: anything else added here would override the user's own settings.
            assertEquals(JsonObject(mapOf("disableAllHooks" to JsonPrimitive(true))), settings)
        }
    }

    @Test
    fun `the question for a title is not taken for the name of a tool`() {
        val arguments = ClaudeModels.titleCliArgs("Name this chat")

        // The CLI's `--tools <tools...>` takes every value up to the next option.
        val tools = arguments.drop(arguments.indexOf("--tools") + 1).takeWhile { !it.startsWith("--") }
        assertEquals(listOf(""), tools)
        assertEquals("Name this chat", arguments.last())
    }

    @Test
    fun `a start in the background still reads the settings that configure the provider`() {
        // The first three skip settings files, where a provider's `env` and `apiKeyHelper` live, or
        // limit how the CLI signs in, so the lookup could list another account's models, or none.
        // `--safe-mode` has neither problem, but only CLIs from 2.1.169 on have it.
        val excluded = listOf("--setting-sources", "--bare", "--restricted", "--safe-mode")

        assertEquals(emptyList<String>(), backgroundStarts.flatten().filter { it.substringBefore('=') in excluded })
    }

    @Test
    fun `builds catalog from fetched models with aliases first and effort variants kept`() {
        val fetched =
            listOf(
                ClaudeModelInfo("claude-sonnet-4-6", "Sonnet 4.6"),
                ClaudeModelInfo("claude-opus-4-8", "Opus 4.8"),
                ClaudeModelInfo("default", "Default (recommended)", "Opus 5.5 · Best for everyday, complex tasks"),
                ClaudeModelInfo("opus", "Opus 5.5"),
                ClaudeModelInfo("sonnet", "Sonnet 5.5"),
                ClaudeModelInfo("fable", "Fable 5.2"),
                ClaudeModelInfo("haiku", "Haiku 5.5"),
            )

        val catalog = ClaudeModels.catalog(fetched = fetched)
        val provider = catalog.all.single()

        assertEquals(ClaudeModels.PROVIDER_ID, provider.id)
        assertEquals(
            listOf("default", "opus", "sonnet", "fable", "haiku", "claude-sonnet-4-6", "claude-opus-4-8"),
            provider.models.keys.toList(),
        )
        assertEquals("Default (recommended)", provider.models.getValue("default").name)
        assertEquals("Opus 4.8", provider.models.getValue("claude-opus-4-8").name)
        assertEquals(ClaudeModels.DEFAULT_MODEL, catalog.default[ClaudeModels.PROVIDER_ID])
        provider.models.values.forEach { model ->
            assertEquals(expectedEfforts, model.variants.keys.toList())
        }
    }

    @Test
    fun `names a versionless non-default model by its resolved model`() {
        val fetched =
            listOf(
                ClaudeModelInfo("default", "Default (recommended)", resolvedModel = "claude-opus-5-5"),
                ClaudeModelInfo("opus", "Opus", resolvedModel = "claude-opus-5-5"),
                ClaudeModelInfo("sonnet", "Sonnet"),
                ClaudeModelInfo("fable", "Fable 5.2"),
            )

        val models = ClaudeModels.catalog(fetched = fetched).all.single().models

        assertEquals("Default (recommended)", models.getValue("default").name)
        assertEquals("claude-opus-5-5", models.getValue("opus").name)
        assertEquals("Sonnet", models.getValue("sonnet").name)
        assertEquals("Fable 5.2", models.getValue("fable").name)
    }

    @Test
    fun `names a versionless model by the id learned from runs when the list gives none`() {
        val catalog =
            ClaudeModels.catalog(
                resolved = mapOf("sonnet" to "claude-sonnet-5-5"),
                fetched = listOf(ClaudeModelInfo("sonnet", "Sonnet")),
            )

        assertEquals("claude-sonnet-5-5", catalog.all.single().models.getValue("sonnet").name)
    }

    @Test
    fun `falls back to alias list and resolved names when nothing is cached`() {
        val catalog =
            ClaudeModels.catalog(
                resolved = mapOf("haiku" to "claude-haiku-5-5"),
                fetched = emptyList(),
            )
        val models = catalog.all.single().models

        assertEquals(listOf("fable", "opus", "sonnet", "haiku"), models.keys.toList())
        assertEquals("Fable", models.getValue("fable").name)
        assertEquals("Sonnet", models.getValue("sonnet").name)
        assertEquals("claude-haiku-5-5", models.getValue("haiku").name)
        models.values.forEach { model ->
            assertEquals(expectedEfforts, model.variants.keys.toList())
        }
    }

    @Test
    fun `keeps a remembered model id missing from the fetched list selectable and runnable`() {
        val fetched =
            listOf(
                ClaudeModelInfo("opus", "Opus 5.5"),
                ClaudeModelInfo("sonnet", "Sonnet 5.5"),
            )
        val retiredId = "claude-sonnet-4-5-20250929"

        val catalog =
            ClaudeModels.catalog(
                fetched = fetched,
                rememberedIds = listOf(retiredId, "sonnet"),
            )
        val models = catalog.all.single().models

        assertEquals(listOf("opus", "sonnet", retiredId), models.keys.toList())
        assertEquals(retiredId, models.getValue(retiredId).name)
        assertEquals(expectedEfforts, models.getValue(retiredId).variants.keys.toList())
        assertEquals(retiredId, ClaudeModels.cliModel(retiredId))
    }

    @Test
    fun `builds a numbered list_models control request`() {
        assertEquals(
            """{"type":"control_request","request_id":"list-1","request":{"subtype":"list_models"}}""",
            ClaudeModels.listModelsRequestJson(1),
        )
        assertEquals(
            """{"type":"control_request","request_id":"list-6","request":{"subtype":"list_models"}}""",
            ClaudeModels.listModelsRequestJson(6),
        )
        assertTrue(
            ClaudeModels.listModelsRequestJson(1)
                .contains(""""request_id":"${ClaudeModels.LIST_MODELS_REQUEST_ID_PREFIX}1""""),
        )
    }

    @Test
    fun `parses a list_models success and dedupes it like initialize`() {
        val line =
            """
            {"type":"control_response","response":{"subtype":"success","request_id":"list-2","response":{"models":[
              {"value":"default","displayName":"Default (recommended)"},
              {"value":"claude-account-only","displayName":"Account only","description":"Added by the account"},
              {"value":"claude-account-only","displayName":"Account duplicate"},
              {"value":"","displayName":"No value"},
              {"displayName":"No value either"}
            ]}}}
            """.trimIndent().replace("\n", "")

        val parsed =
            ClaudeModels.parseListModelsResponseLine(line, json = json) as
                ClaudeModels.InitializeLineResult.Models

        assertEquals(listOf("default", "claude-account-only"), parsed.models.map { it.value })
        assertEquals("Account only", parsed.models.last().displayName)
        assertEquals("Added by the account", parsed.models.last().description)
    }

    @Test
    fun `ignores initialize answers while parsing list_models`() {
        assertEquals(
            ClaudeModels.InitializeLineResult.Ignored,
            ClaudeModels.parseListModelsResponseLine(initializeResponseLine, json = json),
        )
    }

    @Test
    fun `ignores unrelated lines while parsing list_models`() {
        assertEquals(
            ClaudeModels.InitializeLineResult.Ignored,
            ClaudeModels.parseListModelsResponseLine("not json at all", json = json),
        )
        assertEquals(
            ClaudeModels.InitializeLineResult.Ignored,
            ClaudeModels.parseListModelsResponseLine("""{"type":"system","subtype":"hook_started"}""", json = json),
        )
        assertEquals(
            ClaudeModels.InitializeLineResult.Ignored,
            ClaudeModels.parseListModelsResponseLine(
                """{"type":"control_response","response":{"subtype":"success","request_id":"other","response":{"models":[]}}}""",
                json = json,
            ),
        )
    }

    @Test
    fun `fails soft on rejected or empty list_models answers`() {
        assertEquals(
            ClaudeModels.InitializeLineResult.Failed("control_response subtype=error"),
            ClaudeModels.parseListModelsResponseLine(
                """{"type":"control_response","response":{"subtype":"error","request_id":"list-1","error":"Unsupported control request subtype: list_models"}}""",
                json = json,
            ),
        )
        assertEquals(
            ClaudeModels.InitializeLineResult.Failed("models list was empty"),
            ClaudeModels.parseListModelsResponseLine(
                """{"type":"control_response","response":{"subtype":"success","request_id":"list-1","response":{"models":[]}}}""",
                json = json,
            ),
        )
    }

    @Test
    fun `target preserves a remembered model id across listProviders and listMessages`() =
        runBlocking {
            val retiredId = "claude-sonnet-4-5-20250929"
            File(folder.root, "claude-models.json").writeText(
                json.encodeToString(
                    ClaudeModelCatalogSnapshot.serializer(),
                    ClaudeModelCatalogSnapshot(
                        fetchedAtMillis = System.currentTimeMillis(),
                        models = listOf(ClaudeModelInfo("sonnet", "Sonnet 5.5")),
                    ),
                ),
            )
            File(folder.root, "claude-sessions.json").writeText(
                """
                [{"session":{"id":"s1","directory":"/workspace","title":"Old chat","time":{"created":1,"updated":1}},
                  "model":"$retiredId"}]
                """.trimIndent(),
            )
            val messageStore = ClaudeMessageStore(File(folder.root, "claude-messages.json"), json)
            messageStore.upsert(
                "s1",
                OpenCodeMessage(
                    info =
                        OpenCodeMessageInfo(
                            id = "m1",
                            sessionId = "s1",
                            role = "assistant",
                            time = OpenCodeTime(1, 1),
                        ),
                ),
            )
            messageStore.flush()

            val target = ClaudeCodeTarget(ClaudeCodeRuntime(folder.root, { null }))

            val providers = target.listProviders()
            assertTrue(retiredId in providers.all.single().models)

            val messages = target.listMessages("s1")
            assertEquals(
                OpenCodeModelReference(ClaudeModels.PROVIDER_ID, retiredId),
                messages.single().info.model,
            )
        }
}
