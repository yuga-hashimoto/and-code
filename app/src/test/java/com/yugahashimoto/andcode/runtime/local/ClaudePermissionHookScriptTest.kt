package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Runs the real Claude Code permission hook against a [ClaudePermissionBridge] in a temporary
 * folder, so the label the approval card shows is checked end to end.
 */
class ClaudePermissionHookScriptTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    // Unit tests run from the module directory.
    private val script = File("src/main/assets/scripts/and-code-claude-permission-hook.sh")

    @Before
    fun needsTheScriptAndJq() {
        assertTrue("hook script not found at ${script.absolutePath}", script.isFile)
        // Without jq the hook labels every call with the tool's name alone, so there is nothing to check.
        assumeTrue("jq is not installed", runCatching { ProcessBuilder("jq", "--version").start().waitFor() == 0 }.getOrDefault(false))
    }

    @Test
    fun `a described Bash call is labelled with its command, not its description`() {
        val label =
            labelFor("""{"tool_name":"Bash","tool_input":{"command":"rm -rf build && npm test","description":"Run the tests"}}""")

        assertEquals("Bash: rm -rf build && npm test", label)
    }

    @Test
    fun `a call without a command keeps its description`() {
        val label = labelFor("""{"tool_name":"Task","tool_input":{"description":"Explore the repo","prompt":"look around"}}""")

        assertEquals("Task: Explore the repo", label)
    }

    @Test
    fun `an Edit or Write call is labelled with the file it changes`() {
        assertEquals(
            "Edit: /root/app/src/Main.kt",
            labelFor("""{"tool_name":"Edit","tool_input":{"file_path":"/root/app/src/Main.kt","old_string":"a","new_string":"b"}}"""),
        )
        assertEquals(
            "Write: /root/app/notes.md",
            labelFor("""{"tool_name":"Write","tool_input":{"file_path":"/root/app/notes.md","content":"# Notes"}}"""),
        )
    }

    @Test
    fun `a WebFetch call is labelled with its URL, not the prompt it asks about the page`() {
        val label =
            labelFor("""{"tool_name":"WebFetch","tool_input":{"url":"https://example.com/docs","prompt":"Summarise the page"}}""")

        assertEquals("WebFetch: https://example.com/docs", label)
    }

    @Test
    fun `a NotebookEdit call is labelled with its notebook`() {
        val label =
            labelFor("""{"tool_name":"NotebookEdit","tool_input":{"notebook_path":"/root/app/a.ipynb","new_source":"x = 1"}}""")

        assertEquals("NotebookEdit: /root/app/a.ipynb", label)
    }

    @Test
    fun `a search is labelled with where it looks, then with what it looks for`() {
        assertEquals("Grep: /root/.ssh", labelFor("""{"tool_name":"Grep","tool_input":{"pattern":"TODO","path":"/root/.ssh"}}"""))
        assertEquals("Glob: **/*.kt", labelFor("""{"tool_name":"Glob","tool_input":{"pattern":"**/*.kt"}}"""))
    }

    @Test
    fun `a command wins over a path, and an empty or non-text value is skipped`() {
        assertEquals("Bash: ls", labelFor("""{"tool_name":"Bash","tool_input":{"command":"ls","file_path":"/a"}}"""))
        // The empty command and the list come before the URL in the order, so both must be passed over.
        assertEquals(
            "WebFetch: https://example.com",
            labelFor("""{"tool_name":"WebFetch","tool_input":{"command":"","file_path":["x"],"url":"https://example.com"}}"""),
        )
    }

    @Test
    fun `a call with none of those is labelled with the tool's name`() {
        val tool = "mcp__chrome-devtools__evaluate_script"

        assertEquals(tool, labelFor("""{"tool_name":"$tool","tool_input":{"function":"() => 1"}}"""))
    }

    @Test
    fun `a remembered rule allows its command without asking`() {
        val bridgeDir = temporaryFolder.newFolder()
        rememberGitStatus(bridgeDir)

        val process = startHook(bridgeDir)
        process.outputStream.use { it.write("""{"tool_name":"Bash","tool_input":{"command":"git status -s"}}""".toByteArray()) }
        val exited = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        val output = if (exited) process.inputStream.bufferedReader().readText() else outputAfterStopping(process)

        assertTrue("the hook did not answer at once; it printed: $output", exited)
        assertEquals("allow", behavior(output))
    }

    @Test
    fun `an Allow answer is printed as a PermissionRequest decision`() {
        val (_, output) = answer(bashCall("ls"), PermissionResponse.ONCE)

        // PreToolUse's permissionDecision is not read for this event, so Allow did nothing (#854).
        val hookOutput = Json.parseToJsonElement(output).jsonObject.getValue("hookSpecificOutput").jsonObject
        assertEquals("PermissionRequest", hookOutput.getValue("hookEventName").jsonPrimitive.content)
        assertEquals("allow", behavior(output))
        assertEquals(false, "permissionDecision" in hookOutput)
    }

    @Test
    fun `a rejection carries its reason as the decision message`() {
        val (_, output) = answer(bashCall("ls"), PermissionResponse.REJECT)

        assertEquals("deny", behavior(output))
        assertEquals("User rejected this action", decision(output).getValue("message").jsonPrimitive.content)
    }

    @Test
    fun `a question's answers go back inside the decision as its updated input`() {
        val hookInput = """{"tool_name":"AskUserQuestion","tool_input":{"questions":$QUESTIONS}}"""
        val (_, output) = answer(hookInput, temporaryFolder.newFolder(), ::pickB)

        assertEquals("allow", behavior(output))
        // Claude Code ignores an AskUserQuestion allow without updatedInput and asks again.
        val updated = decision(output).getValue("updatedInput").jsonObject
        assertEquals("B", updated.getValue("answers").jsonObject.getValue("Which?").jsonPrimitive.content)
        assertEquals(Json.parseToJsonElement(QUESTIONS), updated.getValue("questions"))
    }

    private fun pickB(
        bridge: ClaudePermissionBridge,
        request: ClaudePermissionBridge.Request,
    ) {
        bridge.answerQuestion(request.requestId, QUESTIONS, mapOf("Which?" to "B"))
    }

    private fun decision(output: String): JsonObject =
        Json.parseToJsonElement(output.trim()).jsonObject
            .getValue("hookSpecificOutput").jsonObject
            .getValue("decision").jsonObject

    private fun behavior(output: String): String = decision(output).getValue("behavior").jsonPrimitive.content

    @Test
    fun `a remembered rule does not cover a command chained after it`() {
        val bridgeDir = temporaryFolder.newFolder()
        rememberGitStatus(bridgeDir)

        // labelFor fails unless the hook asks: the rule must not allow this on its own.
        val label = labelFor("""{"tool_name":"Bash","tool_input":{"command":"git status; rm -rf ~"}}""", bridgeDir)

        assertEquals("Bash: git status; rm -rf ~", label)
    }

    @Test
    fun `rules an older version kept do not cover what they should not`() {
        val bridgeDir = temporaryFolder.newFolder()
        // The previous version kept a text prefix, an empty one for an empty command.
        File(bridgeDir, "always-rules.json").writeText(
            """{"rules":[{"toolName":"Bash","commandPrefix":""},{"toolName":"Bash","commandPrefix":"bash -c"},""" +
                """{"toolName":"Bash","commandPrefix":"git "}]}""",
        )

        listOf("ls", "bash -c 'rm -rf ~'", "/usr/bin/env git status", "gitk", "git status | sh").forEach { command ->
            // labelFor fails unless the hook asks.
            assertEquals("Bash: $command", labelFor(bashCall(command), bridgeDir))
        }
    }

    private fun bashCall(command: String): String = """{"tool_name":"Bash","tool_input":{"command":${JsonPrimitive(command)}}}"""

    /** Leaves an "always allow" rule for `git status`, as the app does when the user picks it. */
    private fun rememberGitStatus(bridgeDir: File) {
        val bridge = ClaudePermissionBridge(bridgeDir)
        val request =
            ClaudePermissionBridge.Request(
                requestId = "remembered",
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = """{"command":"git status"}""",
                permissionLabel = "Bash",
            )
        bridge.writeGuestRequest(request)
        bridge.pollPending()
        assertTrue(bridge.respond(request.requestId, PermissionResponse.ALWAYS, remember = true))
        // Clear the request and the answer, as the hook does once it has read them.
        File(bridgeDir, "pending/${request.requestId}.json").delete()
        File(bridgeDir, "responses/${request.requestId}.json").delete()
    }

    private fun startHook(bridgeDir: File): Process =
        ProcessBuilder("sh", script.absolutePath)
            .redirectErrorStream(true)
            .apply {
                environment()["ANDCODE_CLAUDE_BRIDGE"] = bridgeDir.absolutePath
                environment()["ANDCODE_PERMISSION_TIMEOUT_SEC"] = "$TIMEOUT_SECONDS"
            }.start()

    /** Feeds [hookInput] to the hook, reads the request it writes, then rejects it so the hook exits. */
    private fun labelFor(
        hookInput: String,
        bridgeDir: File = temporaryFolder.newFolder(),
    ): String {
        val (request, output) = answer(hookInput, PermissionResponse.REJECT, bridgeDir)
        assertEquals("the hook did not deny; it printed: $output", "deny", behavior(output))
        return request.permissionLabel
    }

    /** Feeds [hookInput] to the hook, answers the request it writes with [response], and returns what it printed. */
    private fun answer(
        hookInput: String,
        response: PermissionResponse,
        bridgeDir: File = temporaryFolder.newFolder(),
    ): Pair<ClaudePermissionBridge.Request, String> =
        answer(hookInput, bridgeDir) { bridge, request -> bridge.respond(request.requestId, response, remember = false) }

    /** Feeds [hookInput] to the hook, lets [reply] answer the request it writes, and returns what it printed. */
    private fun answer(
        hookInput: String,
        bridgeDir: File,
        reply: (ClaudePermissionBridge, ClaudePermissionBridge.Request) -> Unit,
    ): Pair<ClaudePermissionBridge.Request, String> {
        val bridge = ClaudePermissionBridge(bridgeDir)
        val process = startHook(bridgeDir)
        try {
            try {
                process.outputStream.use { it.write(hookInput.toByteArray()) }
            } catch (e: IOException) {
                fail("the hook stopped before reading its input ($e); it printed: ${outputAfterStopping(process)}")
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
            var request = bridge.pollPending().firstOrNull()
            while (request == null && System.nanoTime() < deadline) {
                Thread.sleep(POLL_MILLIS)
                request = bridge.pollPending().firstOrNull()
            }
            checkNotNull(request) { "the hook wrote no request; it printed: ${outputAfterStopping(process)}" }
            reply(bridge, request)
            val exited = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val output = if (exited) process.inputStream.bufferedReader().readText() else outputAfterStopping(process)
            assertTrue("the hook did not exit after the answer; it printed: $output", exited)
            return request to output
        } finally {
            process.destroyForcibly()
        }
    }

    /** Stops the hook and returns what it printed, for a failure message. */
    private fun outputAfterStopping(process: Process): String {
        process.destroyForcibly().waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        return process.inputStream.bufferedReader().readText()
    }

    private companion object {
        const val TIMEOUT_SECONDS = 20L
        const val POLL_MILLIS = 50L
        const val QUESTIONS = """[{"question":"Which?","options":[{"label":"A"},{"label":"B"}]}]"""
    }
}
