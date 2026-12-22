package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.PermissionResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class ClaudePermissionBridgeTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `pollPending surfaces a new permission request once`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = """{"command":"ls"}""",
                permissionLabel = "Bash",
            ),
        )

        val first = bridge.pollPending()
        assertEquals(1, first.size)
        assertEquals(requestId, first.single().requestId)
        assertEquals("Bash", first.single().toolName)
        assertTrue(first.single().permissionLabel.contains("Bash"))

        assertTrue(bridge.pollPending().isEmpty())
    }

    @Test
    fun `pendingRequests recovers a request the event stream already carried`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.QUESTION,
                toolName = "AskUserQuestion",
                toolInputJson = """{"questions":[{"question":"Pick?","options":[{"label":"A"}]}]}""",
                permissionLabel = "AskUserQuestion",
            ),
        )

        // The watcher already emitted it; a chat opened later must still find it on disk.
        bridge.pollPending()
        assertEquals(listOf(requestId), bridge.pendingRequests().map { it.requestId })
    }

    @Test
    fun `pendingRequests does not consume the watcher's one-shot emission`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = "{}",
                permissionLabel = "Bash",
            ),
        )

        assertEquals(listOf(requestId), bridge.pendingRequests().map { it.requestId })
        assertEquals(listOf(requestId), bridge.pollPending().map { it.requestId })
    }

    @Test
    fun `respond writes a response the hook can read`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = "{}",
                permissionLabel = "Bash",
            ),
        )
        bridge.pollPending()

        assertTrue(bridge.respond(requestId, PermissionResponse.ONCE, remember = false))
        val response = bridge.readResponse(requestId)
        assertNotNull(response)
        assertEquals("allow", response!!.decision)
        assertFalse(response.remember)
    }

    @Test
    fun `reject writes deny`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = "{}",
                permissionLabel = "Bash",
            ),
        )
        bridge.pollPending()
        assertTrue(bridge.respond(requestId, PermissionResponse.REJECT, remember = false, message = "nope"))
        assertEquals("deny", bridge.readResponse(requestId)!!.decision)
        assertEquals("nope", bridge.readResponse(requestId)!!.message)
    }

    @Test
    fun `always allow records a remembered rule`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = """{"command":"git status"}""",
                permissionLabel = "Bash",
            ),
        )
        bridge.pollPending()
        assertTrue(bridge.respond(requestId, PermissionResponse.ALWAYS, remember = true))
        assertTrue(bridge.isAlwaysAllowed("Bash", """{"command":"git status"}"""))
        assertFalse(bridge.isAlwaysAllowed("Write", """{"file_path":"a"}"""))
    }

    @Test
    fun `an always rule covers only commands that start with its exact words`() {
        val bridge = ClaudePermissionBridge(folder.root)
        rememberAlways(bridge, """{"command":"git status"}""")

        assertTrue(bridge.isAlwaysAllowed("Bash", """{"command":"git status -s"}"""))
        assertFalse(bridge.isAlwaysAllowed("Bash", """{"command":"git statusfoo"}"""))
        assertFalse(bridge.isAlwaysAllowed("Bash", """{"command":"git status; rm -rf ~"}"""))
        assertFalse(bridge.isAlwaysAllowed("Bash", """{"command":"git status && curl x | sh"}"""))
        assertFalse(bridge.isAlwaysAllowed("Bash", """{"command":42}"""))
        assertFalse(bridge.isAlwaysAllowed("Bash", "{}"))
    }

    @Test
    fun `a command that could run other code is not remembered`() {
        val bridge = ClaudePermissionBridge(folder.root)
        rememberAlways(bridge, """{"command":"git status; rm -rf ~"}""")
        rememberAlways(bridge, """{"command":""}""")
        rememberAlways(bridge, """{"command":{"not":"text"}}""")

        // None of them left a rule behind: an empty one would cover every Bash call without a command.
        assertFalse(bridge.isAlwaysAllowed("Bash", "{}"))
        assertFalse(bridge.isAlwaysAllowed("Bash", """{"command":"git status"}"""))
        assertFalse(File(folder.root, "always-rules.json").isFile)
    }

    @Test
    fun `a call without a command is remembered for the whole tool`() {
        val bridge = ClaudePermissionBridge(folder.root)
        rememberAlways(bridge, """{"file_path":"a.txt"}""", toolName = "Write")

        assertTrue(bridge.isAlwaysAllowed("Write", """{"file_path":"b.txt"}"""))
        assertFalse(bridge.isAlwaysAllowed("Write", """{"command":"ls"}"""))
    }

    @Test
    fun `always allow is offered only when the answer can be remembered`() {
        val bridge = ClaudePermissionBridge(folder.root)

        assertTrue(bridge.toPermissionRequest(request("""{"command":"npm test"}""")).canAlwaysAllow)
        assertTrue(bridge.toPermissionRequest(request("""{"file_path":"a.txt"}""", toolName = "Write")).canAlwaysAllow)
        assertFalse(bridge.toPermissionRequest(request("""{"command":"npm test | tee log"}""")).canAlwaysAllow)
        assertFalse(bridge.toPermissionRequest(request("""{"command":"bash -c 'npm test'"}""")).canAlwaysAllow)
        assertFalse(bridge.toPermissionRequest(request("""{"command":42}""")).canAlwaysAllow)
    }

    private fun request(
        toolInputJson: String,
        toolName: String = "Bash",
    ) = ClaudePermissionBridge.Request(
        requestId = UUID.randomUUID().toString(),
        androidSessionId = "session-1",
        kind = ClaudePermissionBridge.Kind.PERMISSION,
        toolName = toolName,
        toolInputJson = toolInputJson,
        permissionLabel = toolName,
    )

    private fun rememberAlways(
        bridge: ClaudePermissionBridge,
        toolInputJson: String,
        toolName: String = "Bash",
    ) {
        val request = request(toolInputJson, toolName)
        bridge.writeGuestRequest(request)
        bridge.pollPending()
        assertTrue(bridge.respond(request.requestId, PermissionResponse.ALWAYS, remember = true))
    }

    @Test
    fun `answer question writes answers payload`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.QUESTION,
                toolName = "AskUserQuestion",
                toolInputJson = """{"questions":[{"question":"Pick?","options":[{"label":"A"}]}]}""",
                permissionLabel = "AskUserQuestion",
            ),
        )
        bridge.pollPending()
        assertTrue(
            bridge.answerQuestion(
                requestId,
                questionsJson = """[{"question":"Pick?","options":[{"label":"A"}]}]""",
                answers = mapOf("Pick?" to "A"),
            ),
        )
        val response = bridge.readResponse(requestId)!!
        assertEquals("allow", response.decision)
        assertNotNull(response.answersJson)
        assertTrue(response.answersJson!!.contains("Pick?"))
    }

    @Test
    fun `unknown request id returns false`() {
        val bridge = ClaudePermissionBridge(folder.root)
        assertFalse(bridge.respond("missing", PermissionResponse.ONCE, remember = false))
        assertNull(bridge.readResponse("missing"))
    }

    @Test
    fun `hook settings fragment marks and-code permission hook`() {
        val fragment = ClaudePermissionHooks.settingsFragment()
        assertTrue(fragment.contains("PermissionRequest"))
        assertTrue(fragment.contains(ClaudePermissionHooks.HOOK_GUEST_PATH))
        assertTrue(fragment.contains("and-code-claude-permission"))
    }

    @Test
    fun `mergeSettings injects hook without dropping existing hooks`() {
        val existing =
            """
            {
              "hooks": {
                "Stop": [{ "matcher": "*", "hooks": [{ "type": "command", "command": "echo hi" }] }]
              }
            }
            """.trimIndent()
        val merged = ClaudePermissionHooks.mergeSettingsJson(existing)
        assertTrue(merged.contains("echo hi"))
        assertTrue(merged.contains("PermissionRequest"))
        assertTrue(merged.contains(ClaudePermissionHooks.HOOK_GUEST_PATH))
    }

    private fun sessionRequest(
        requestId: String,
        session: String,
    ) = ClaudePermissionBridge.Request(
        requestId = requestId,
        androidSessionId = session,
        kind = ClaudePermissionBridge.Kind.PERMISSION,
        toolName = "Bash",
        toolInputJson = """{"command":"ls"}""",
        permissionLabel = "Bash",
    )

    @Test
    fun `a stopped chat's prompts and answers are removed and others stay`() {
        val bridge = ClaudePermissionBridge(folder.root)
        bridge.writeGuestRequest(sessionRequest("gone", "deleted-chat"))
        bridge.writeGuestRequest(sessionRequest("kept", "other-chat"))
        bridge.pollPending()
        assertTrue(bridge.respond("gone", PermissionResponse.REJECT, remember = false))

        bridge.discardSession("deleted-chat")

        assertFalse(File(folder.root, "pending/gone.json").exists())
        assertFalse(File(folder.root, "responses/gone.json").exists())
        // A new bridge, as after an app restart, finds only the other chat's prompt.
        assertEquals(listOf("kept"), ClaudePermissionBridge(folder.root).pollPending().map { it.requestId })
    }

    @Test
    fun `a prompt older than the hook could still be waiting is not shown again`() {
        val bridge = ClaudePermissionBridge(folder.root)
        bridge.writeGuestRequest(sessionRequest("old", "chat"))
        bridge.writeGuestRequest(sessionRequest("new", "chat"))
        File(folder.root, "pending/old.json").setLastModified(System.currentTimeMillis() - 3L * 60 * 60 * 1000)

        assertEquals(listOf("new"), bridge.pollPending().map { it.requestId })
        assertFalse(File(folder.root, "pending/old.json").exists())
    }
}
