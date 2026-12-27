package com.yugahashimoto.andcode.feature.settings

import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.runtime.local.LocalOpenCodeAcpRuntime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubagentModelConfigTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `the sub-agents' model is read from the general agent`() {
        assertEquals("deepseek/v4-flash", SubagentModelConfig.current(obj("""{"agent":{"general":{"model":"deepseek/v4-flash"}}}""")))
        assertNull(SubagentModelConfig.current(obj("""{"agent":{"build":{"model":"a/b"}}}""")))
        assertNull(SubagentModelConfig.current(obj("""{"agent":{"general":{"model":""}}}""")))
        assertNull(SubagentModelConfig.current(obj("{}")))
    }

    @Test
    fun `setting a model writes it for each sub-agent and keeps the rest of their config`() {
        val saved = obj("""{"agent":{"general":{"prompt":"p"},"build":{"model":"x/y"}},"theme":"t"}""")

        val set = LocalOpenCodeAcpRuntime.mergeConfigPatch(saved, SubagentModelConfig.patch("deepseek/v4-flash"))
        assertEquals(
            obj(
                """{"agent":{"general":{"prompt":"p","model":"deepseek/v4-flash"},"build":{"model":"x/y"},
                    "explore":{"model":"deepseek/v4-flash"}},"theme":"t"}""",
            ),
            set,
        )

        val cleared = LocalOpenCodeAcpRuntime.mergeConfigPatch(set, SubagentModelConfig.patch(null))
        assertEquals(obj("""{"agent":{"general":{"prompt":"p"},"build":{"model":"x/y"},"explore":{}},"theme":"t"}"""), cleared)
        assertNull(SubagentModelConfig.current(cleared))
    }

    @Test
    fun `only signed-in providers' models are offered, in name order`() {
        val catalog =
            ProviderCatalog(
                all =
                    listOf(
                        OpenCodeProvider(
                            "zen",
                            "Zen",
                            mapOf(
                                "b" to OpenCodeModel("b", name = "Beta"),
                                "a" to OpenCodeModel("a", name = "Alpha"),
                                "old" to OpenCodeModel("old", name = "Old", status = "deprecated"),
                            ),
                        ),
                        OpenCodeProvider("off", "Off", mapOf("m" to OpenCodeModel("m"))),
                    ),
                connected = listOf("zen"),
            )

        assertEquals(
            listOf(SubagentModelChoice("zen/a", "Zen · Alpha"), SubagentModelChoice("zen/b", "Zen · Beta")),
            SubagentModelConfig.choices(catalog),
        )
    }

    @Test
    fun `a model the list does not know is shown by its id`() {
        assertEquals("gone/model", subagentModelLabel("gone/model", emptyList()))
        assertNull(subagentModelLabel(null, emptyList()))
    }
}
