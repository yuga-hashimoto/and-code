package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.PromptRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The chat drawer's name for a Claude Code session.
 *
 * Claude Code does not name its own conversations, so [ClaudeCodeTarget.sendMessage] derives a
 * stand-in title from the first prompt before invoking the runtime. Previously, copying the
 * pre-rename record snapshot when persisting a non-default model or effort overwrote that title
 * back to "Claude Code", leaving every chat in the drawer with the default name.
 */
class ClaudeCodeSessionTitleTest {
    @get:Rule val folder = TemporaryFolder()

    private fun target(): ClaudeCodeTarget = ClaudeCodeTarget(ClaudeCodeRuntime(folder.root, { null }))

    @Test
    fun `a new chat is named by a second Claude, which waits for the first answer`() {
        val starts = folder.newFile()
        val runtime = ClaudeCodeRuntime(folder.root, { runtimeWithFakeClaude(starts) })
        val target = ClaudeCodeTarget(runtime)

        runBlocking {
            val chat = target.createSession(null, "/workspace")
            target.sendMessage(chat.id, PromptRequest(text = "The login in @app.kt crashes"))
            // Well under the ten seconds it waits for an answer at most.
            withTimeout(5_000) { while (target.session(chat.id).title != "Login crash") delay(20) }
        }
        runtime.stopAll()

        // Without the "@", which would make the CLI attach the file.
        assertEquals(listOf("chat starts", "chat answers", "title for: The login in app.kt crashes"), starts.readLines())
    }

    @Test
    fun `a chat that the user names first asks for no title`() {
        val starts = folder.newFile()
        val runtime = ClaudeCodeRuntime(folder.root, { runtimeWithFakeClaude(starts) })
        val target = ClaudeCodeTarget(runtime)

        runBlocking {
            val chat = target.createSession(null, "/workspace")
            target.sendMessage(chat.id, PromptRequest(text = "The app crashes when I log in"))
            target.renameSession(chat.id, "My chat")
            withTimeout(5_000) { while (runtime.storedMessages(chat.id).none { it.info.role == "assistant" }) delay(20) }
            delay(500)
            assertEquals("My chat", target.session(chat.id).title)
        }
        runtime.stopAll()

        assertEquals(listOf("chat starts", "chat answers"), starts.readLines())
    }

    /** Stands in for PRoot, so for every Claude in it. One answers after half a second, the other gives a title once its input ends. */
    private fun runtimeWithFakeClaude(starts: File): LocalRuntimeInstaller.InstalledRuntime {
        val rootfs = folder.newFolder()
        File(rootfs, "usr/bin/claude").apply { parentFile.mkdirs() }.createNewFile()
        val fake = File(rootfs, "fake.sh")
        fake.writeText(
            """
            #!/bin/sh
            PATH=/usr/bin:/bin
            case "$*" in
            *--input-format*)
                echo "chat starts" >> $starts
                read -r message
                echo '{"type":"system","subtype":"init","session_id":"11111111-1111-4111-8111-111111111111"}'
                sleep 0.5
                echo "chat answers" >> $starts
                echo '{"type":"assistant","message":{"id":"m1","role":"assistant","content":[{"type":"text","text":"Hi"}]}}'
                exec cat > /dev/null ;;
            *haiku*)
                cat > /dev/null
                echo "title for: $(echo "$*" | tail -n 2 | head -n 1)" >> $starts
                echo "Login crash" ;;
            esac
            """.trimIndent(),
        )
        fake.setExecutable(true)
        return LocalRuntimeInstaller.InstalledRuntime(
            metadata = LocalRuntimeMetadata(version = "test", installedAt = 0),
            commandSuite = EmbeddedCommandSuite.Paths(rootfs, rootfs, rootfs, proot = fake, loader = rootfs),
            rootfs = rootfs,
            openCode = null,
        )
    }

    @Test
    fun `first prompt names the session even when model and effort differ from defaults`() {
        val sessionId: String
        runBlocking {
            val target = target()
            val session = target.createSession(null, "/workspace")
            sessionId = session.id
            assertEquals("Claude Code", session.title)

            // The runtime is not installed in unit tests, so runtime.send fails after the record
            // has been renamed and its model/effort persisted.
            runCatching {
                target.sendMessage(
                    sessionId,
                    PromptRequest(
                        text = "Fix the login crash",
                        providerId = ClaudeModels.PROVIDER_ID,
                        modelId = "opus",
                        variant = "high",
                    ),
                )
            }

            assertEquals("Fix the login crash", target.session(sessionId).title)
            assertEquals("Fix the login crash", target.listSessions(null).single().title)
        }
        // Reload from disk to verify the renamed title was persisted and not clobbered back.
        runBlocking {
            val reloaded = target()
            assertEquals("Fix the login crash", reloaded.session(sessionId).title)
            assertEquals("Fix the login crash", reloaded.listSessions(null).single().title)
        }
    }

    @Test
    fun `first prompt names the session when only effort differs from default`() =
        runBlocking {
            val target = target()
            val session = target.createSession(null, "/workspace")

            runCatching {
                target.sendMessage(
                    session.id,
                    PromptRequest(
                        text = "Explain the Gradle build",
                        providerId = ClaudeModels.PROVIDER_ID,
                        modelId = ClaudeModels.DEFAULT_MODEL,
                        variant = "medium",
                    ),
                )
            }

            assertEquals("Explain the Gradle build", target.listSessions(null).single().title)
        }

    @Test
    fun `subsequent prompts do not overwrite the first prompt title`() =
        runBlocking {
            val target = target()
            val session = target.createSession(null, "/workspace")

            runCatching {
                target.sendMessage(
                    session.id,
                    PromptRequest(
                        text = "First prompt title",
                        providerId = ClaudeModels.PROVIDER_ID,
                        modelId = "opus",
                    ),
                )
            }
            runCatching {
                target.sendMessage(
                    session.id,
                    PromptRequest(
                        text = "Second prompt should not replace it",
                        providerId = ClaudeModels.PROVIDER_ID,
                        modelId = "haiku",
                    ),
                )
            }

            assertEquals("First prompt title", target.listSessions(null).single().title)
        }

    @Test
    fun `explicit title is preserved while blank title falls back to first prompt`() =
        runBlocking {
            val target = target()
            val named = target.createSession("Custom title", "/workspace")
            val blank = target.createSession("   ", "/workspace")

            assertEquals("Custom title", named.title)
            assertEquals("Claude Code", blank.title)

            runCatching {
                target.sendMessage(named.id, PromptRequest(text = "Ignored for title"))
            }
            runCatching {
                target.sendMessage(blank.id, PromptRequest(text = "Derived from prompt"))
            }

            assertEquals("Custom title", target.session(named.id).title)
            assertEquals("Derived from prompt", target.session(blank.id).title)
        }

    @Test
    fun `first prompt uses first non-blank line and truncates long lines`() =
        runBlocking {
            val target = target()
            val multiline = target.createSession(null, "/workspace")
            val longLine = target.createSession(null, "/workspace")

            runCatching {
                target.sendMessage(multiline.id, PromptRequest(text = "\n  \n  Trimmed first line  \nSecond line"))
            }
            runCatching {
                target.sendMessage(
                    longLine.id,
                    PromptRequest(text = "This prompt is definitely longer than forty characters in total"),
                )
            }

            assertEquals("Trimmed first line", target.session(multiline.id).title)
            assertEquals("This prompt is definitely longer than fo…", target.session(longLine.id).title)
        }

    @Test
    fun `naming a session emits a SessionUpdated event for the chat header and drawer`() =
        runBlocking {
            val target = target()
            val session = target.createSession(null, "/workspace")
            var observed: OpenCodeEvent.SessionUpdated? = null
            val collector =
                launch {
                    observed = target.events().first { it is OpenCodeEvent.SessionUpdated } as OpenCodeEvent.SessionUpdated
                }
            kotlinx.coroutines.yield()

            runCatching {
                target.sendMessage(
                    session.id,
                    PromptRequest(
                        text = "Notify drawer immediately",
                        providerId = ClaudeModels.PROVIDER_ID,
                        modelId = "opus",
                    ),
                )
            }
            collector.join()

            assertEquals(session.id, observed?.session?.id)
            assertEquals("Notify drawer immediately", observed?.session?.title)
        }
}
