package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Archiving an Antigravity chat.
 *
 * The CLI has no archive of its own, so the flag lives on the session record. Without
 * [AntigravityTarget.archiveSession] the call fell through to the backend's "unsupported", which
 * the auto-archive settings and the drawer's archive action both swallow - chats piled up forever.
 */
class AntigravitySessionArchiveTest {
    @get:Rule val folder = TemporaryFolder()

    private fun target(): AntigravityTarget = AntigravityTarget(AntigravityRuntime(folder.root, { null }))

    @Test
    fun `an archived chat disappears from the session list but stays resolvable`() =
        runBlocking {
            val target = target()
            val kept = target.createSession("Keep me", "/workspace")
            val archived = target.createSession("Archive me", "/workspace")

            val result = target.archiveSession(archived.id)

            assertEquals("Archive me", result.title)
            assertEquals(listOf(kept.id), target.listSessions(null).map { it.id })
        }

    @Test
    fun `archiving an unknown session fails loudly`() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking { target().archiveSession("no-such-session") }
        }
    }

    @Test
    fun `archiving is idempotent`() =
        runBlocking {
            val target = target()
            val session = target.createSession("Archive me twice", "/workspace")

            target.archiveSession(session.id)
            target.archiveSession(session.id)

            assertEquals(emptyList<String>(), target.listSessions(null).map { it.id })
        }

    /** The flag lives on the persisted record, so the chat stays hidden after an app restart. */
    @Test
    fun `an archive survives a new runtime instance`() {
        runBlocking {
            val target = target()
            val session = target.createSession("Archive me", "/workspace")
            target.archiveSession(session.id)
        }
        runBlocking {
            assertEquals(emptyList<String>(), target().listSessions(null).map { it.id })
        }
    }

    /** Archived chats must not drag their workspace out of the picker. */
    @Test
    fun `the workspace of an archived chat is still offered`() =
        runBlocking {
            val target = target()
            val session = target.createSession("Archive me", "/workspace/note-articles")
            target.archiveSession(session.id)

            val workspaces = target.listWorkspaces()

            assertTrue(workspaces.any { it.path == "/workspace/note-articles" })
        }

    /** Renaming an archived chat must not resurrect it in the drawer. */
    @Test
    fun `a rename keeps an archived chat archived`() =
        runBlocking {
            val target = target()
            val session = target.createSession(null, "/workspace")
            target.archiveSession(session.id)

            target.renameSession(session.id, "Fix the login crash")

            assertEquals(emptyList<String>(), target.listSessions(null).map { it.id })
        }

    @Test
    fun `the archived list holds only archived chats, with when they were archived`() =
        runBlocking {
            val target = target()
            target.createSession("Keep me", "/workspace")
            val archived = target.createSession("Archive me", "/workspace/app")
            target.archiveSession(archived.id)

            val list = target.listArchivedSessions(null)

            assertEquals(listOf(archived.id), list.map { it.id })
            assertNotNull(list.single().time.archived)
            assertEquals(listOf(archived.id), target.listArchivedSessions("/workspace/app").map { it.id })
            assertEquals(emptyList<String>(), target.listArchivedSessions("/workspace").map { it.id })
        }

    /** An archived chat opened to read still resolves, with its title. */
    @Test
    fun `an archived chat is still found by id`() =
        runBlocking {
            val target = target()
            val session = target.createSession("Archive me", "/workspace")
            target.archiveSession(session.id)

            assertEquals("Archive me", target.session(session.id).title)
        }

    @Test
    fun `restoring brings a chat back and clears its archive time`() =
        runBlocking {
            val target = target()
            val session = target.createSession("Archive me", "/workspace")
            target.archiveSession(session.id)

            val restored = target.unarchiveSession(session.id)

            assertNull(restored.time.archived)
            assertEquals(listOf(session.id), target.listSessions(null).map { it.id })
            assertEquals(emptyList<String>(), target.listArchivedSessions(null).map { it.id })
        }

    /** The cleared flag is persisted too, so a restored chat stays in the drawer after a restart. */
    @Test
    fun `a restore survives a new instance`() {
        val id =
            runBlocking {
                val target = target()
                val session = target.createSession("Archive me", "/workspace")
                target.archiveSession(session.id)
                target.unarchiveSession(session.id)
                session.id
            }
        runBlocking {
            assertEquals(listOf(id), target().listSessions(null).map { it.id })
        }
    }

    @Test
    fun `restoring an unknown session fails loudly`() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking { target().unarchiveSession("no-such-session") }
        }
    }
}
