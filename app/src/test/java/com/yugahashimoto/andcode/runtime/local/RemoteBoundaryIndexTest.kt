package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteBoundaryIndexTest {
    private fun message(
        id: String,
        role: String,
        text: String,
    ) = OpenCodeMessage(
        info = OpenCodeMessageInfo(id = id, sessionId = "ses", role = role),
        parts = listOf(OpenCodePart(type = "text", text = text)),
    )

    private fun resolve(
        remote: List<OpenCodeMessage>,
        local: List<OpenCodeMessage>,
        id: String,
    ) = LocalOpenCodeAcpRuntime.resolveRemoteBoundaryIndex(remote, local, id)

    @Test
    fun `an id the server knows is used as is`() {
        val remote = listOf(message("msg_a", "user", "hi"), message("msg_b", "assistant", "ok"))

        assertEquals(1, resolve(remote, emptyList(), "msg_b"))
    }

    @Test
    fun `an id neither side knows resolves to nothing`() {
        assertNull(resolve(listOf(message("msg_a", "user", "hi")), emptyList(), "local_x"))
    }

    @Test
    fun `a reply split into several server messages starts at the first of them`() {
        // OpenCode can answer one prompt with several assistant messages (a tool step, then text);
        // the chat shows the whole turn as one reply.
        val remote =
            listOf(
                message("u1", "user", "first"),
                message("a1", "assistant", "one"),
                message("u2", "user", "second"),
                message("a2", "assistant", ""),
                message("a3", "assistant", "two"),
            )
        val local =
            listOf(
                message("l0", "user", "first"),
                message("l1", "assistant", "one"),
                message("l2", "user", "second"),
                message("l3", "assistant", "two"),
            )

        assertEquals(3, resolve(remote, local, "l3"))
        assertEquals(2, resolve(remote, local, "l2"))
        assertEquals(1, resolve(remote, local, "l1"))
    }

    @Test
    fun `repeated prompt text is told apart by its turn`() {
        val remote =
            listOf(
                message("u1", "user", "again"),
                message("a1", "assistant", "one"),
                message("u2", "user", "again"),
                message("a2", "assistant", "two"),
            )
        val local =
            listOf(
                message("l0", "user", "again"),
                message("l1", "assistant", "one"),
                message("l2", "user", "again"),
                message("l3", "assistant", "two"),
            )

        assertEquals(0, resolve(remote, local, "l0"))
        assertEquals(2, resolve(remote, local, "l2"))
        assertEquals(3, resolve(remote, local, "l3"))
    }

    @Test
    fun `a reply the server never stored points at the end of its turn`() {
        val remote = listOf(message("u1", "user", "first"), message("u2", "user", "second"))
        val local =
            listOf(
                message("l0", "user", "first"),
                message("l1", "assistant", "lost"),
                message("l2", "user", "second"),
            )

        // The boundary is the next prompt, which the caller must not delete for a reply.
        assertEquals(1, resolve(remote, local, "l1"))
    }

    @Test
    fun `a turn the server does not have points past the end`() {
        val remote = listOf(message("u1", "user", "first"), message("a1", "assistant", "one"))
        val local =
            listOf(
                message("l0", "user", "first"),
                message("l1", "assistant", "one"),
                message("l2", "user", "unsent"),
            )

        assertEquals(remote.size, resolve(remote, local, "l2"))
    }
}
