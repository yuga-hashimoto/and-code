package com.yugahashimoto.andcode.runtime.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class OpenCodeConfigMergeTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun merge(
        base: String,
        patch: String,
    ): JsonObject = LocalOpenCodeAcpRuntime.mergeConfigPatch(obj(base), obj(patch))

    @Test
    fun `a redefined MCP server takes nothing from the old definition`() {
        val merged =
            merge(
                """{"mcp":{"docs":{"type":"remote","url":"https://old.example","headers":{"Authorization":"Bearer t"}},
                    "other":{"type":"local","command":["x"]}}}""",
                """{"mcp":{"docs":{"type":"remote","url":"https://new.example"}}}""",
            )

        assertEquals(
            obj(
                """{"mcp":{"docs":{"type":"remote","url":"https://new.example"},
                    "other":{"type":"local","command":["x"]}}}""",
            ),
            merged,
        )
    }

    @Test
    fun `a partial MCP override without a type is still merged`() {
        val merged =
            merge(
                """{"mcp":{"docs":{"type":"remote","url":"https://a.example"}}}""",
                """{"mcp":{"docs":{"enabled":false}}}""",
            )

        assertEquals(obj("""{"mcp":{"docs":{"type":"remote","url":"https://a.example","enabled":false}}}"""), merged)
    }

    @Test
    fun `other sections are deep merged`() {
        val merged = merge("""{"permission":{"bash":{"a":"deny"}}}""", """{"permission":{"bash":{"b":"ask"}}}""")

        assertEquals(obj("""{"permission":{"bash":{"a":"deny","b":"ask"}}}"""), merged)
    }

    @Test
    fun `a null in the patch takes the key out`() {
        val merged =
            merge(
                """{"agent":{"general":{"model":"a/b","prompt":"p"}},"theme":"x"}""",
                """{"agent":{"general":{"model":null}}}""",
            )

        assertEquals(obj("""{"agent":{"general":{"prompt":"p"}},"theme":"x"}"""), merged)
    }

    @Test
    fun `nulls in a patch are dropped where nothing is saved`() {
        assertEquals(obj("""{"agent":{"general":{}}}"""), merge("{}", """{"agent":{"general":{"model":null}}}"""))
        assertEquals(
            obj("""{"agent":{"build":{"model":"a/b"},"general":{}}}"""),
            merge("""{"agent":{"build":{"model":"a/b"}}}""", """{"agent":{"general":{"model":null}}}"""),
        )
    }
}
