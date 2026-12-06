package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.PromptRequest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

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
