package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.PermissionRequest
import org.junit.Assert.assertEquals
import org.junit.Test

class PermissionSummaryTest {
    private fun request(
        permission: String,
        patterns: List<String>,
    ) = PermissionRequest(id = "p", sessionId = "s", permission = permission, patterns = patterns)

    @Test
    fun `claude code's long label goes in the box and its tool in the tag`() {
        val (tag, details) = permissionSummary(request("Bash: ls -la /very/long/path", listOf("Bash")))

        assertEquals("Bash", tag)
        assertEquals(listOf("Bash: ls -la /very/long/path"), details)
    }

    @Test
    fun `opencode's permission type is the tag and its commands the details`() {
        val (tag, details) = permissionSummary(request("bash", listOf("npm test", "npm run lint")))

        assertEquals("bash", tag)
        assertEquals(listOf("npm test", "npm run lint"), details)
    }

    @Test
    fun `a request with no patterns has nothing for the box`() {
        val (tag, details) = permissionSummary(request("edit", emptyList()))

        assertEquals("edit", tag)
        assertEquals(emptyList<String>(), details)
    }

    @Test
    fun `a short command never takes the tag's place`() {
        assertEquals("bash" to listOf("ls"), permissionSummary(request("bash", listOf("ls"))))
        assertEquals("edit" to listOf("*"), permissionSummary(request("edit", listOf("*"))))
    }

    @Test
    fun `claude code's label that is only the tool's name leaves the box empty`() {
        assertEquals("Bash" to emptyList<String>(), permissionSummary(request("Bash", listOf("Bash"))))

        val mcp = "mcp__chrome-devtools__evaluate_script"
        assertEquals(mcp to emptyList<String>(), permissionSummary(request(mcp, listOf(mcp))))
    }

    @Test
    fun `an opencode pattern that matches the type is still shown among others`() {
        assertEquals("bash" to listOf("ls", "bash"), permissionSummary(request("bash", listOf("ls", "bash"))))
    }

    @Test
    fun `a tag cut short in the header is shown in full in the box`() {
        val tag = "mcp__chrome-devtools__evaluate_script"

        assertEquals(listOf(tag), detailsWithFullTag(tag, emptyList(), tagCut = true))
        assertEquals(listOf(tag, "*.kt"), detailsWithFullTag(tag, listOf("*.kt"), tagCut = true))
    }

    @Test
    fun `a full tag is not repeated in the box`() {
        assertEquals(emptyList<String>(), detailsWithFullTag("Bash", emptyList(), tagCut = false))

        val label = "mcp__chrome-devtools__evaluate_script: document.title"
        val tag = "mcp__chrome-devtools__evaluate_script"
        assertEquals(listOf(label), detailsWithFullTag(tag, listOf(label), tagCut = true))
    }
}
