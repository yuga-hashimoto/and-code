package com.yugahashimoto.andcode.runtime.remote

import com.yugahashimoto.andcode.data.connection.ConnectionProfile
import com.yugahashimoto.andcode.runtime.FakeOpenCodeProtocol
import com.yugahashimoto.andcode.runtime.FakeOpenCodeServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A chat started in a project subfolder must show up in the session list next to the project's root
 * chats. The V1 server only returns it when the request is scoped to the project, so these pin the
 * target's project-scoped listing and the limit that keeps busy subfolders from pushing it out.
 */
class RemoteRuntimeTargetProjectSessionsTest {
    private var server: FakeOpenCodeServer? = null

    @After
    fun tearDown() {
        server?.shutdown()
    }

    @Test
    fun `v1 project sessions include subfolder chats without duplicates or archived ones newest first`() =
        runBlocking {
            val fake = start(FakeOpenCodeProtocol.V1)

            val sessions = target(fake).listSessions()

            assertEquals(listOf("ses_sub", "ses_root", "ses_global"), sessions.map { it.id })
            assertEquals(listOf("/repo/sub", "/repo", "/"), sessions.map { it.directory })
        }

    @Test
    fun `v1 project request carries project scope and a high limit while the root request stays unscoped`() =
        runBlocking {
            val fake = start(FakeOpenCodeProtocol.V1)

            target(fake).listSessions()

            val sessionRequests = fake.sessionRequests()
            val project = sessionRequests.filter { it.requestUrl?.queryParameter("scope") == "project" }
            assertEquals(1, project.size)
            assertEquals("/repo", project.single().requestUrl?.queryParameter("directory"))
            assertEquals("1000", project.single().requestUrl?.queryParameter("limit"))

            val unscoped =
                sessionRequests.filter {
                    it.requestUrl?.queryParameter("scope") == null && it.requestUrl?.queryParameter("directory") == null
                }
            assertEquals(1, unscoped.size)
        }

    @Test
    fun `an explicit v1 folder lists only that folder without a project scope`() =
        runBlocking {
            val fake = start(FakeOpenCodeProtocol.V1)

            val sessions = target(fake).listSessions("/repo")

            assertEquals(listOf("ses_root"), sessions.map { it.id })
            val sessionRequests = fake.sessionRequests()
            assertEquals(1, sessionRequests.size)
            val request = sessionRequests.single()
            assertEquals("/repo", request.requestUrl?.queryParameter("directory"))
            assertNull(request.requestUrl?.queryParameter("scope"))
        }

    @Test
    fun `the target lists a v1 project with its subfolder chats`() =
        runBlocking {
            val fake = start(FakeOpenCodeProtocol.V1)

            val sessions = target(fake).listProjectSessions("/repo")

            assertEquals(listOf("ses_sub", "ses_root"), sessions.map { it.id })
        }

    @Test
    fun `v2 project sessions include subfolder chats and never send a scope`() =
        runBlocking {
            val fake = start(FakeOpenCodeProtocol.V2)

            val sessions = target(fake).listSessions()

            assertEquals(listOf("ses_sub", "ses_root", "ses_global"), sessions.map { it.id })
            val sessionRequests = fake.sessionRequests()
            assertTrue(sessionRequests.isNotEmpty())
            assertTrue(sessionRequests.all { it.requestUrl?.queryParameter("scope") == null })
        }

    /** Archived chats are listed the same way, so one archived in a subfolder is not missed. */
    @Test
    fun `v1 archived sessions include those archived in a project subfolder`() =
        runBlocking {
            val fake = start(FakeOpenCodeProtocol.V1)

            val archived = target(fake).listArchivedSessions()

            assertEquals(listOf("ses_archived_sub"), archived.map { it.id })
            assertTrue(fake.sessionRequests().any { it.requestUrl?.queryParameter("scope") == "project" })
        }

    private fun start(protocol: FakeOpenCodeProtocol): FakeOpenCodeServer = FakeOpenCodeServer(protocol).also { server = it }

    private fun target(fake: FakeOpenCodeServer): RemoteRuntimeTarget =
        RemoteRuntimeTarget(
            ConnectionProfile(
                id = "remote",
                name = "Remote",
                baseUrl = fake.baseUrl,
                username = "opencode",
                password = "pw",
                allowInsecureLan = true,
            ),
        )
}
