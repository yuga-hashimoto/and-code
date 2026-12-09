package com.yugahashimoto.andcode.core.acp

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AcpAgentConfigTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `rejects blank id, displayName, or command`() {
        assertThrows(IllegalArgumentException::class.java) {
            AcpAgentConfig(id = " ", displayName = "FX", command = "fx")
        }
        assertThrows(IllegalArgumentException::class.java) {
            AcpAgentConfig(id = "fx", displayName = "", command = "fx")
        }
        assertThrows(IllegalArgumentException::class.java) {
            AcpAgentConfig(id = "fx", displayName = "FX", command = "   ")
        }
    }

    @Test
    fun `round-trips through kotlinx serialization`() {
        val config =
            AcpAgentConfig(
                id = "fx",
                displayName = "Vercel fx",
                command = "/usr/local/bin/fx",
                args = listOf("--acp"),
                env = mapOf("NO_COLOR" to "1"),
                enabled = true,
            )
        val encoded = json.encodeToString(config)
        assertEquals(config, json.decodeFromString<AcpAgentConfig>(encoded))
    }
}
