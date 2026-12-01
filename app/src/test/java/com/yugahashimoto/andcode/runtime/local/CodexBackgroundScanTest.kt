package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The drawer scans every listed chat for pull request links. For Codex that must not pull each
 * chat's history from the app-server into the message store, which holds every chat in memory.
 *
 * Every app-server call starts by asking for the installed runtime, so counting those asks shows
 * whether a read went to the app-server.
 */
class CodexBackgroundScanTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private var runtimeLookups = 0

    private fun target() =
        CodexTarget(
            CodexRuntime(
                runtimeDirectory = temporaryFolder.root,
                installedRuntimeProvider = {
                    runtimeLookups++
                    null
                },
            ),
        )

    @Test
    fun `a background scan does not fetch the history of a chat the app has not read`() =
        runBlocking {
            val target = target()

            assertNull(target.listMessagesForScan("thr-external"))
            assertEquals(0, runtimeLookups)

            // Opening the chat still goes to the app-server for it.
            target.listMessages("thr-external")
            assertTrue(runtimeLookups > 0)
        }

    @Test
    fun `a background scan reads what the app already holds`() =
        runBlocking {
            val stored =
                OpenCodeMessage(
                    info = OpenCodeMessageInfo(id = "m-1", sessionId = "thr-1", role = "user", time = OpenCodeTime(1, 1)),
                    parts =
                        listOf(
                            OpenCodePart(id = "m-1-text", sessionId = "thr-1", messageId = "m-1", type = "text", text = "see the PR"),
                        ),
                )
            ClaudeMessageStore(File(temporaryFolder.root, "codex-messages.json"), defaultCodexJson).apply {
                upsert("thr-1", stored)
                flush()
            }

            val scanned = target().listMessagesForScan("thr-1")

            assertEquals(listOf("see the PR"), scanned?.map { it.text })
            assertEquals(0, runtimeLookups)
        }
}
