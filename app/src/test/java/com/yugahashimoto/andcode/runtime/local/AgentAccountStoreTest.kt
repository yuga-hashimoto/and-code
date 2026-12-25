package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class AgentAccountStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /** A sign-in as one part named "token", whose text is "label:secret". */
    private class FakeSignIn(var current: String? = null) : AgentSignInFiles {
        override fun currentLabel(): String? = current?.substringBefore(':')?.takeIf(String::isNotEmpty)

        override fun snapshot(): Map<String, ByteArray>? = current?.let { mapOf("token" to it.toByteArray()) }

        override fun restore(parts: Map<String, ByteArray>) {
            current = String(parts.getValue("token"))
        }

        override fun clear() {
            current = null
        }
    }

    private fun store(signIn: AgentSignInFiles) = AgentAccountStore(temporaryFolder.newFolder("accounts"), signIn)

    @Test
    fun `adding another account keeps the first and signs out here`() {
        val signIn = FakeSignIn("work@example.com:t1")
        val store = store(signIn)

        assertTrue(store.setAsideCurrent())

        assertNull(signIn.current)
        assertEquals(listOf("work@example.com"), store.accounts().map { it.label })
        assertFalse(store.accounts().single().active)
    }

    @Test
    fun `switching saves the refreshed tokens of the account it leaves`() {
        val signIn = FakeSignIn("work@example.com:t1")
        val store = store(signIn)
        store.setAsideCurrent()
        signIn.current = "me@example.com:p1"
        store.saveCurrent()
        val work = store.accounts().single { it.label == "work@example.com" }

        // The CLI renewed the personal account's tokens while it was signed in.
        signIn.current = "me@example.com:p2"
        assertTrue(store.switchTo(work.id))
        assertEquals("work@example.com:t1", signIn.current)

        val personal = store.accounts().single { it.label == "me@example.com" }
        assertTrue(store.switchTo(personal.id))
        assertEquals("me@example.com:p2", signIn.current)
        assertEquals(listOf(true, false), store.accounts().map { it.active })
    }

    @Test
    fun `an account signed in again replaces its own copy instead of adding one`() {
        val signIn = FakeSignIn("work@example.com:t1")
        val store = store(signIn)
        store.setAsideCurrent()
        signIn.current = "work@example.com:t9"

        store.saveCurrent()

        assertEquals(1, store.accounts().size)
        assertTrue(store.accounts().single().active)
    }

    @Test
    fun `nothing is copied for someone who keeps a single account`() {
        val signIn = FakeSignIn("me@example.com:p1")
        val store = store(signIn)

        assertTrue(store.saveCurrent())

        assertTrue(store.accounts().isEmpty())
    }

    @Test
    fun `a name changed in the guest cannot overwrite another saved account`() {
        val signIn = FakeSignIn("a@example.com:a1")
        val store = store(signIn)
        store.setAsideCurrent()
        signIn.current = "b@example.com:b1"
        store.saveCurrent()
        val a = store.accounts().single { it.label == "a@example.com" }
        val b = store.accounts().single { it.label == "b@example.com" }
        store.switchTo(a.id)

        // Something in the guest renames the account signed in now after another saved one.
        signIn.current = "b@example.com:a1"
        assertFalse(store.saveCurrent())
        assertFalse(store.switchTo(b.id))

        signIn.current = "a@example.com:a1"
        assertTrue(store.switchTo(b.id))
        assertEquals("b@example.com:b1", signIn.current)
    }

    @Test
    fun `after signing out, signing in again to a saved account refreshes its copy`() {
        val signIn = FakeSignIn("a@example.com:a1")
        val store = store(signIn)
        store.setAsideCurrent()
        signIn.current = "b@example.com:b1"
        store.saveCurrent()

        signIn.current = null
        store.saveCurrent()
        signIn.current = "a@example.com:a2"
        assertTrue(store.saveCurrent())

        val b = store.accounts().single { it.label == "b@example.com" }
        assertTrue(store.switchTo(b.id))
        val a = store.accounts().single { it.label == "a@example.com" }
        assertTrue(store.switchTo(a.id))
        assertEquals("a@example.com:a2", signIn.current)
    }

    @Test
    fun `a sign-in that names no account is never replaced`() {
        val signIn = FakeSignIn("work@example.com:t1")
        val store = store(signIn)
        store.setAsideCurrent()
        signIn.current = ":anonymous"

        assertFalse(store.switchTo(store.accounts().single().id))
        assertFalse(store.setAsideCurrent())
        assertEquals(":anonymous", signIn.current)
    }

    @Test
    fun `removing a saved account leaves the current sign-in alone`() {
        val signIn = FakeSignIn("work@example.com:t1")
        val store = store(signIn)
        store.setAsideCurrent()
        signIn.current = "me@example.com:p1"
        store.saveCurrent()

        store.accounts().forEach { store.remove(it.id) }
        store.remove("../escape")

        assertTrue(store.accounts().isEmpty())
        assertEquals("me@example.com:p1", signIn.current)
    }

    @Test
    fun `claude code moves its credentials and only the account entry of its config`() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val credentials = File(rootfs, "root/.claude/.credentials.json").apply { parentFile!!.mkdirs() }
        val config = File(rootfs, "root/.claude.json")
        credentials.writeText("""{"claudeAiOauth":{"accessToken":"a1"}}""")
        config.writeText("""{"mcpServers":{"fs":{}},"oauthAccount":{"emailAddress":"work@example.com"}}""")
        val files = ClaudeSignInFiles(rootfs)

        assertEquals("work@example.com", files.currentLabel())
        val work = files.snapshot()!!
        files.clear()
        assertFalse(credentials.exists())
        assertNull(files.currentLabel())
        assertTrue(JSONObject(config.readText()).has("mcpServers"))

        files.restore(work)
        assertEquals("""{"claudeAiOauth":{"accessToken":"a1"}}""", credentials.readText())
        val restored = JSONObject(config.readText())
        assertEquals("work@example.com", restored.getJSONObject("oauthAccount").getString("emailAddress"))
        assertTrue(restored.has("mcpServers"))
    }

    @Test
    fun `codex names the account from its id token, or an API key as such`() {
        val rootfs = temporaryFolder.newFolder("codex-rootfs")
        val auth = File(rootfs, "root/.codex/auth.json").apply { parentFile!!.mkdirs() }
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"email":"me@example.com"}""".toByteArray())
        auth.writeText("""{"OPENAI_API_KEY":null,"tokens":{"id_token":"h.$payload.s","refresh_token":"r"}}""")
        val files = CodexSignInFiles(rootfs)

        assertEquals("me@example.com", files.currentLabel())
        val saved = files.snapshot()!!
        files.clear()
        assertNull(files.currentLabel())
        files.restore(saved)
        assertEquals("me@example.com", files.currentLabel())

        auth.writeText("""{"OPENAI_API_KEY":"sk-test"}""")
        assertEquals("API key", files.currentLabel())
    }
}
