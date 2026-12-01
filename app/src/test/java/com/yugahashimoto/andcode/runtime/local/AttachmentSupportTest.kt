package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.runtime.LocalAgent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

class AttachmentSupportTest {
    @Test
    fun `only images and pdf are model-sendable`() {
        assertTrue(AttachmentSupport.isModelSendable("image/png"))
        assertTrue(AttachmentSupport.isModelSendable("image/jpeg"))
        assertTrue(AttachmentSupport.isModelSendable("application/pdf"))
        assertFalse(AttachmentSupport.isModelSendable("application/zip"))
        assertFalse(AttachmentSupport.isModelSendable("text/plain"))
        assertFalse(AttachmentSupport.isModelSendable("video/mp4"))
    }

    @Test
    fun `codex does not treat pdf as model-sendable because it only accepts images`() {
        assertFalse(AttachmentSupport.isModelSendable("application/pdf", LocalAgent.CODEX))
        assertTrue(AttachmentSupport.isModelSendable("application/pdf", LocalAgent.OPEN_CODE))
        assertTrue(AttachmentSupport.isModelSendable("application/pdf", LocalAgent.CLAUDE_CODE))
        assertTrue(AttachmentSupport.isModelSendable("image/png", LocalAgent.CODEX))
    }

    @Test
    fun `host workspace maps guest paths under slash-workspace`() {
        val root = File("/data/app/runtime/workspace")
        assertEquals(root, AttachmentSupport.hostWorkspace("/workspace", root))
        assertEquals(File(root, "proj"), AttachmentSupport.hostWorkspace("/workspace/proj", root))
        assertEquals(File(root, "proj"), AttachmentSupport.hostWorkspace("/workspace/proj/", root))
        assertNull(AttachmentSupport.hostWorkspace("/home/remote/proj", root))
        assertNull(AttachmentSupport.hostWorkspace(null, root))
    }

    @Test
    fun `host workspace rejects a path that escapes the root`() {
        val root = File("/data/app/runtime/workspace")
        assertNull(AttachmentSupport.hostWorkspace("/workspace/../etc", root))
        assertNull(AttachmentSupport.hostWorkspace("/workspace/proj/../../etc", root))
    }

    /**
     * An Android-local agent can always read `/workspace`, so an attachment with no session
     * directory (or one outside the guest workspace) is copied to the runtime root instead of being
     * sent inline and rejected. The containment check still prevents a `..` path escaping the root.
     */
    @Test
    fun `local attachment directory falls back to the runtime workspace root`() {
        val root = File("/data/app/runtime/workspace")
        assertEquals(root, AttachmentSupport.localAttachmentDirectory(null, root))
        assertEquals(root, AttachmentSupport.localAttachmentDirectory("/home/remote/proj", root))
        assertEquals(root, AttachmentSupport.localAttachmentDirectory("/workspace/../etc", root))
        assertEquals(File(root, "proj"), AttachmentSupport.localAttachmentDirectory("/workspace/proj", root))
    }

    @Test
    fun `guest workspace path is the inverse of host mapping`() {
        val root = File("/data/app/runtime/workspace")
        val file = File(root, "proj/.andcode-attachments/archive.zip")
        assertEquals(
            "/workspace/proj/.andcode-attachments/archive.zip",
            AttachmentSupport.guestWorkspacePath(file, root),
        )
        assertNull(AttachmentSupport.guestWorkspacePath(File("/tmp/archive.zip"), root))
    }

    @Test
    fun `remote text-like attachments are sent as plain text and the data header is rewritten`() {
        val textMimes =
            listOf(
                "text/plain",
                "text/markdown",
                "application/javascript",
                "application/json",
                "application/xml",
                "application/x-sh",
                "application/x-python",
                "application/pgp-keys",
                "application/ld+json",
            )
        textMimes.forEach { mime ->
            val decision = AttachmentSupport.remoteAttachment(attachment(mime, "hello".toByteArray()))
            assertTrue("$mime should be text", decision is RemoteAttachmentDecision.SendAsText)
            val sent = (decision as RemoteAttachmentDecision.SendAsText).attachment
            assertEquals("text/plain", sent.mime)
            assertTrue(sent.url.startsWith("data:text/plain;base64,"))
        }
    }

    @Test
    fun `an octet stream that is utf8 without nul is sent as plain text`() {
        val decision =
            AttachmentSupport.remoteAttachment(
                attachment("application/octet-stream", "plain text\nsecond line".toByteArray()),
            )

        assertTrue(decision is RemoteAttachmentDecision.SendAsText)
        val sent = (decision as RemoteAttachmentDecision.SendAsText).attachment
        assertEquals("text/plain", sent.mime)
        assertTrue(sent.url.startsWith("data:text/plain;base64,"))
    }

    @Test
    fun `an octet stream with invalid utf8 or a nul byte is dropped`() {
        val invalidUtf8 = byteArrayOf(0xC3.toByte(), 0x28)
        val withNul = byteArrayOf('a'.code.toByte(), 0, 'b'.code.toByte())

        assertTrue(
            AttachmentSupport.remoteAttachment(attachment("application/octet-stream", invalidUtf8)) is
                RemoteAttachmentDecision.Drop,
        )
        assertTrue(
            AttachmentSupport.remoteAttachment(attachment("application/octet-stream", withNul)) is
                RemoteAttachmentDecision.Drop,
        )
    }

    @Test
    fun `archives and office documents a model cannot read are dropped`() {
        val binaryMimes =
            listOf(
                "application/zip",
                "application/vnd.android.package-archive",
                "application/epub+zip",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                "application/msword",
            )
        binaryMimes.forEach { mime ->
            val decision = AttachmentSupport.remoteAttachment(attachment(mime, byteArrayOf(1, 2, 3)))
            assertTrue("$mime should be dropped", decision is RemoteAttachmentDecision.Drop)
            assertEquals(
                RemoteAttachmentDropReason.BINARY_NOT_READABLE,
                (decision as RemoteAttachmentDecision.Drop).reason,
            )
        }
    }

    @Test
    fun `images pdf and unknown application types stay unchanged`() {
        listOf("image/png", "application/pdf", "application/vnd.example.thing").forEach { mime ->
            val original = attachment(mime, byteArrayOf(1, 2, 3))
            val decision = AttachmentSupport.remoteAttachment(original)
            assertTrue("$mime should be unchanged", decision is RemoteAttachmentDecision.SendAsIs)
            assertEquals(original, (decision as RemoteAttachmentDecision.SendAsIs).attachment)
        }
    }

    private fun attachment(
        mime: String,
        bytes: ByteArray,
    ): PromptAttachment {
        val encoded = Base64.getEncoder().encodeToString(bytes)
        return PromptAttachment(filename = "sample", mime = mime, url = "data:$mime;base64,$encoded")
    }
}
