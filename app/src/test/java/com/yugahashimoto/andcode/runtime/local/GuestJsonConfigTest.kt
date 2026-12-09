package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GuestJsonConfigTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun addServer(root: JSONObject) {
        val servers = root.optJSONObject("mcpServers") ?: JSONObject()
        servers.put("built-in", JSONObject().put("command", "/usr/local/bin/x"))
        root.put("mcpServers", servers)
    }

    @Test
    fun `keeps the user keys and servers`() {
        val file = folder.newFile(".claude.json")
        file.writeText("""{"oauthAccount":{"email":"a"},"mcpServers":{"mine":{"command":"y"}}}""")

        assertTrue(mergeGuestJsonConfig(file, ::addServer))

        val root = JSONObject(file.readText())
        assertEquals("a", root.getJSONObject("oauthAccount").getString("email"))
        assertTrue(root.getJSONObject("mcpServers").has("mine"))
        assertTrue(root.getJSONObject("mcpServers").has("built-in"))
        assertFalse(File(file.parentFile, ".claude.json.andcode-tmp").exists())
    }

    @Test
    fun `leaves a file that does not parse alone`() {
        val file = folder.newFile(".claude.json")
        file.writeText("""{"oauthAccount":{"email":"a"""")

        assertFalse(mergeGuestJsonConfig(file, ::addServer))

        assertEquals("""{"oauthAccount":{"email":"a"""", file.readText())
    }

    @Test
    fun `starts a missing or blank file from an empty object`() {
        val missing = File(folder.root, "root/.config/opencode/opencode.json")
        val blank = folder.newFile("blank.json").apply { writeText("  \n") }

        assertTrue(mergeGuestJsonConfig(missing, ::addServer))
        assertTrue(mergeGuestJsonConfig(blank, ::addServer))

        assertTrue(JSONObject(missing.readText()).getJSONObject("mcpServers").has("built-in"))
        assertTrue(JSONObject(blank.readText()).getJSONObject("mcpServers").has("built-in"))
    }

    @Test
    fun `does not rewrite a file that already has the change`() {
        val file = folder.newFile("mcp_config.json")
        mergeGuestJsonConfig(file, ::addServer)
        val written = file.readText()

        assertFalse(mergeGuestJsonConfig(file, ::addServer))
        assertEquals(written, file.readText())
    }
}
