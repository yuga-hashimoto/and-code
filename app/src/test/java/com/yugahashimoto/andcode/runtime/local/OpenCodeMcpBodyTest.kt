package com.yugahashimoto.andcode.runtime.local

import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class OpenCodeMcpBodyTest {
    @Test
    fun `remote body keeps url and headers for OpenCode only`() {
        val spec =
            OpenCodeMcpBody.toSpec(
                buildJsonObject {
                    put("name", " docs ")
                    putJsonObject("config") {
                        put("type", "remote")
                        put("url", "https://example.com/mcp")
                        putJsonObject("headers") { put("Authorization", "Bearer t") }
                    }
                },
            )

        assertEquals("docs", spec.name)
        assertEquals("https://example.com/mcp", spec.url)
        assertEquals(mapOf("Authorization" to "Bearer t"), spec.headers)
        assertEquals(setOf(AgentMcpConfig.OPENCODE), spec.agents)
    }

    @Test
    fun `local body keeps the argument list and environment`() {
        val spec =
            OpenCodeMcpBody.toSpec(
                buildJsonObject {
                    put("name", "files")
                    putJsonObject("config") {
                        put("type", "local")
                        putJsonArray("command") {
                            add("npx")
                            add("-y")
                            add("srv")
                        }
                        putJsonObject("environment") { put("K", "v") }
                    }
                },
            )

        assertEquals(listOf("npx", "-y", "srv"), spec.command)
        assertEquals(mapOf("K" to "v"), spec.env)
    }

    @Test
    fun `body without a name or a target is rejected`() {
        assertThrows(IllegalStateException::class.java) {
            OpenCodeMcpBody.toSpec(buildJsonObject { putJsonObject("config") { put("url", "https://x") } })
        }
        assertThrows(IllegalStateException::class.java) {
            OpenCodeMcpBody.toSpec(buildJsonObject { put("name", "x") })
        }
    }
}
