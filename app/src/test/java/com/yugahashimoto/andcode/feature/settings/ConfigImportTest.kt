package com.yugahashimoto.andcode.feature.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigImportTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `jsonc comments and trailing commas are read, but not inside strings`() {
        val text =
            """
            {
              // the docs server
              "mcp": {
                "docs": { "type": "remote", "url": "https://example.com/mcp", }, /* trailing */
              },
              "instructions": ["a // not a comment", "say \"/* hi */\""],
            }
            """.trimIndent()

        val parsed = ConfigImport.parse(text).getOrThrow()

        assertEquals(
            "https://example.com/mcp",
            parsed["mcp"]!!.jsonObject["docs"]!!.jsonObject["url"]!!.jsonPrimitive.content,
        )
        assertEquals(
            listOf("a // not a comment", "say \"/* hi */\""),
            (parsed["instructions"] as JsonArray).map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `a config that is not an object, or not json, fails`() {
        assertTrue(ConfigImport.parse("[1, 2]").isFailure)
        assertTrue(ConfigImport.parse("{ \"a\": ").isFailure)
        assertTrue(ConfigImport.parse("{\"theme\":\"dark\"} /*").isFailure)
    }

    @Test
    fun `provider, model and the built-in MCP servers are left out, and replaced settings are listed`() {
        val current =
            obj(
                """
                {"model":"local/qwen","mcp":{"and-code-android":{"type":"local"},"docs":{"url":"old"}},
                 "permission":{"edit":"ask"}}
                """.trimIndent(),
            )
        val imported =
            obj(
                """
                {"${'$'}schema":"https://opencode.ai/config.json","provider":{"x":{}},"model":"x/y",
                 "mcp":{"and-code-android":{"type":"remote"},"docs":{"url":"new"},"search":{"url":"s"}},
                 "permission":{"edit":"allow","bash":"ask"},"theme":"dark"}
                """.trimIndent(),
            )

        val plan = ConfigImport.plan(current, imported, setOf("and-code-android"))

        assertEquals(listOf("mcp", "permission", "theme"), plan.patch.keys.toList())
        assertEquals(setOf("docs", "search"), plan.patch["mcp"]!!.jsonObject.keys)
        assertEquals(listOf("mcp.docs", "permission.edit"), plan.replaced)
        assertEquals(listOf("\$schema", "provider", "model", "mcp.and-code-android"), plan.skipped)
    }

    @Test
    fun `a config holding only settings AndCode manages imports nothing`() {
        val plan =
            ConfigImport.plan(
                obj("{}"),
                obj("""{"provider":{},"mcp":{"and-code-android":{}}}"""),
                setOf("and-code-android"),
            )

        assertTrue(plan.patch.isEmpty())
        assertEquals(listOf("provider", "mcp.and-code-android"), plan.skipped)
    }

    @Test
    fun `a null setting or an MCP section that is not an object is left out, so it cannot wipe a section`() {
        val plan =
            ConfigImport.plan(
                obj("""{"mcp":{"docs":{}},"permission":{"edit":"ask"}}"""),
                obj("""{"mcp":null,"permission":null,"theme":"dark"}"""),
                emptySet(),
            )

        assertEquals(listOf("theme"), plan.patch.keys.toList())
        assertEquals(listOf("mcp", "permission"), plan.skipped)
    }
}
