package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CodexHooksTest {
    @Test
    fun `lists effective hooks for the requested directory`() =
        runTest {
            val listing =
                requireNotNull(
                    listCodexHooks("/workspace/my project") { method, params ->
                        assertEquals("hooks/list", method)
                        assertEquals(json("""{"cwds":["/workspace/my project"]}"""), params)
                        json(
                            """
                            {
                              "data": [{
                                "cwd": "/workspace/my project",
                                "hooks": [
                                  {
                                    "eventName": "userPromptSubmit", "handlerType": "command", "source": "project",
                                    "sourcePath": "/workspace/my project/.codex/hooks.json", "timeoutSec": 7,
                                    "trustStatus": "modified", "command": "example-hook", "async": true,
                                    "key": "key", "currentHash": "sha256:example"
                                  },
                                  {
                                    "eventName": "preToolUse", "handlerType": "mcpTool", "source": "plugin",
                                    "sourcePath": "/plugins/hooks.json", "timeoutSec": 3,
                                    "server": "files", "tool": "list"
                                  }
                                ],
                                "warnings": ["One hook configuration warning"],
                                "errors": [{"path": "/invalid/hooks.json", "message": "Invalid definition"}]
                              }]
                            }
                            """.trimIndent(),
                        )
                    },
                )

            val (command, mcpTool) = listing.hooks
            assertEquals("example-hook", command.command)
            assertEquals("userPromptSubmit", command.eventName)
            assertEquals("project", command.source)
            assertEquals("/workspace/my project/.codex/hooks.json", command.sourcePath)
            assertEquals(7L, command.timeoutSec)
            assertEquals("modified", command.trustStatus)
            assertTrue(command.async)
            assertEquals("files", mcpTool.server)
            assertEquals("list", mcpTool.tool)
            assertNull(mcpTool.trustStatus)
            assertEquals(listOf("One hook configuration warning"), listing.warnings)
            assertEquals(listOf(CodexHookError("/invalid/hooks.json", "Invalid definition")), listing.errors)
        }

    @Test
    fun `an empty list is a successful response`() =
        runTest {
            val listing = listCodexHooks(TEST_WORKSPACE) { _, _ -> json("""{"data":[{"hooks":[]}]}""") }

            assertEquals(CodexHooksListing(emptyList()), listing)
        }

    @Test
    fun `a missing method is unavailable`() =
        runTest {
            val listing =
                listCodexHooks(TEST_WORKSPACE) { _, _ ->
                    throw CodexJsonRpcClient.RpcError(-32601L, "Method not found")
                }

            assertNull(listing)
        }

    @Test
    fun `an unknown request variant is unavailable`() =
        runTest {
            val listing =
                listCodexHooks(TEST_WORKSPACE) { _, _ ->
                    throw CodexJsonRpcClient.RpcError(-32600L, "Invalid request: unknown variant `hooks/list`, expected one of …")
                }

            assertNull(listing)
        }

    @Test
    fun `other RPC failures are surfaced as errors`() =
        runTest {
            val failure = CodexJsonRpcClient.RpcError(-32600L, "Invalid request: missing field `cwds`")
            try {
                listCodexHooks(TEST_WORKSPACE) { _, _ -> throw failure }
                fail("Expected the RPC error")
            } catch (error: CodexJsonRpcClient.RpcError) {
                assertSame(failure, error)
            }
        }

    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject

    private companion object {
        private const val TEST_WORKSPACE = "/workspace"
    }
}
