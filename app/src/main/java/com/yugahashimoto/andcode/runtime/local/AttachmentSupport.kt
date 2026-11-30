package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.runtime.LocalAgent
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.Locale

/**
 * Which attachment MIME types a runtime can carry as an ordinary model file part, how a guest
 * `/workspace` path maps onto the on-device runtime directory, and what a remote runtime should do
 * with a file it cannot read.
 *
 * Providers reject file parts outside the small set of types they actually read (for example
 * `'file part media type application/zip' functionality not supported`). On an Android-local
 * runtime anything else is copied into the workspace and referenced by path, which every coding
 * agent can read with its own file tools. A remote runtime has no local workspace to copy into, so
 * text-like files are sent as `text/plain` and unreadable binary files are dropped instead of
 * failing the whole prompt. Video is not listed: [AttachmentImporter] converts it to image frames
 * before it ever reaches here.
 */
object AttachmentSupport {
    private const val PDF_MIME = "application/pdf"
    private const val OCTET_STREAM_MIME = "application/octet-stream"
    private const val PLAIN_TEXT_MIME = "text/plain"
    private const val WORKSPACE_ROOT = "/workspace"

    /**
     * MIME types a runtime can inline for a model to read directly. Codex's app-server only accepts
     * images, so a PDF there must follow the workspace-copy path instead of being silently dropped
     * by [com.yugahashimoto.andcode.runtime.local.codexTurnInput].
     */
    fun isModelSendable(
        mime: String,
        agent: LocalAgent? = null,
    ): Boolean {
        val normalized = mime.substringBefore(';').trim()
        if (normalized.startsWith("image/", ignoreCase = true)) return true
        return normalized.equals(PDF_MIME, ignoreCase = true) && agent != LocalAgent.CODEX
    }

    /**
     * Host directory for a guest workspace path such as `/workspace/my-project`, or null when the
     * path is not under `/workspace` (a remote runtime's own filesystem, for instance).
     */
    fun hostWorkspace(
        guestPath: String?,
        runtimeWorkspaceRoot: File,
    ): File? {
        val path = guestPath?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return null
        if (path != WORKSPACE_ROOT && !path.startsWith("$WORKSPACE_ROOT/")) return null
        val relative = path.removePrefix(WORKSPACE_ROOT).trim('/')
        if (relative.isEmpty()) return runtimeWorkspaceRoot
        val candidate = File(runtimeWorkspaceRoot, relative)
        // A session's directory is attacker-influenced, so re-check the resolved path stays inside
        // the local runtime directory: `..` segments must not copy the file elsewhere on the device.
        return runCatching {
            val root = runtimeWorkspaceRoot.canonicalPath.trimEnd(File.separatorChar)
            val resolved = candidate.canonicalPath
            candidate.takeIf { resolved == root || resolved.startsWith("$root${File.separator}") }
        }.getOrNull()
    }

    /**
     * Directory an Android-local runtime should copy a non-sendable attachment into.
     *
     * The session directory is a hint, not a requirement: the agent can always read `/workspace`,
     * so no selection or a path outside it falls back to the runtime workspace root instead of
     * sending the file inline and having the provider reject it. [hostWorkspace] still applies its
     * containment check, so `..` cannot escape the root.
     */
    fun localAttachmentDirectory(
        guestPath: String?,
        runtimeWorkspaceRoot: File,
    ): File = hostWorkspace(guestPath, runtimeWorkspaceRoot) ?: runtimeWorkspaceRoot

    /**
     * What to send for [attachment] on a remote runtime, which has no local workspace to copy into.
     *
     * The OpenCode request carries a file part as `{mime, filename, url}` (V1) or as a `data:` URI
     * whose header the V2 endpoint uses in place of a MIME field, so a coercion must rewrite both
     * the attachment's `mime` and its data-URL header.
     */
    internal fun remoteAttachment(attachment: PromptAttachment): RemoteAttachmentDecision {
        val mime = attachment.mime.substringBefore(';').trim()
        return when {
            isModelSendable(mime) -> RemoteAttachmentDecision.SendAsIs(attachment)
            isTextLikeMime(mime) -> RemoteAttachmentDecision.SendAsText(attachment.asPlainText())
            // An unknown type is text when its bytes say so.
            mime.equals(OCTET_STREAM_MIME, ignoreCase = true) ->
                if (decodeBase64DataUrl(attachment.url)?.let(::isUtf8TextWithoutNul) == true) {
                    RemoteAttachmentDecision.SendAsText(attachment.asPlainText())
                } else {
                    unreadable(attachment)
                }
            isUnreadableBinaryMime(mime) -> unreadable(attachment)
            else -> RemoteAttachmentDecision.SendAsIs(attachment)
        }
    }

    private fun unreadable(attachment: PromptAttachment): RemoteAttachmentDecision =
        RemoteAttachmentDecision.Drop(attachment.filename, RemoteAttachmentDropReason.BINARY_NOT_READABLE)

    /**
     * Guest path for a host file inside the local runtime workspace, or null when the file is not
     * under it - the inverse of [hostWorkspace], used to tell the agent where a copied file landed.
     */
    fun guestWorkspacePath(
        hostFile: File,
        runtimeWorkspaceRoot: File,
    ): String? {
        val root = runtimeWorkspaceRoot.absolutePath.trimEnd('/')
        val path = hostFile.absolutePath
        if (path != root && !path.startsWith("$root/")) return null
        return WORKSPACE_ROOT + path.removePrefix(root)
    }

    private fun isTextLikeMime(mime: String): Boolean {
        val normalized = mime.lowercase(Locale.ROOT)
        if (normalized.startsWith("text/")) return true
        if (normalized in TEXT_APPLICATION_MIMES) return true
        return normalized.startsWith("application/") &&
            (normalized.endsWith("+json") || normalized.endsWith("+xml"))
    }

    private fun isUnreadableBinaryMime(mime: String): Boolean {
        val normalized = mime.lowercase(Locale.ROOT)
        return normalized in UNREADABLE_BINARY_MIMES ||
            normalized.startsWith("application/vnd.openxmlformats-officedocument.") ||
            normalized.startsWith("application/vnd.oasis.opendocument.")
    }

    private fun PromptAttachment.asPlainText(): PromptAttachment {
        val payload = url.substringAfter(";base64,", missingDelimiterValue = "")
        if (!url.startsWith("data:", ignoreCase = true) || payload.isEmpty()) {
            return copy(mime = PLAIN_TEXT_MIME)
        }
        return copy(mime = PLAIN_TEXT_MIME, url = "data:$PLAIN_TEXT_MIME;base64,$payload")
    }

    private fun decodeBase64DataUrl(url: String): ByteArray? {
        if (!url.startsWith("data:", ignoreCase = true)) return null
        val marker = ";base64,"
        val markerIndex = url.indexOf(marker, ignoreCase = true)
        if (markerIndex < 0) return null
        return runCatching {
            Base64.getMimeDecoder().decode(url.substring(markerIndex + marker.length))
        }.getOrNull()
    }

    /**
     * True for bytes a text model can read: valid UTF-8 with no NUL. NUL is the cheap signal for a
     * binary payload that happens to decode as UTF-8 (a little-endian length prefix, for instance).
     */
    private fun isUtf8TextWithoutNul(bytes: ByteArray): Boolean {
        if (bytes.any { it == 0.toByte() }) return false
        val decoder =
            Charsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        return runCatching { decoder.decode(ByteBuffer.wrap(bytes)) }.isSuccess
    }

    private val TEXT_APPLICATION_MIMES =
        setOf(
            "application/ecmascript",
            "application/graphql",
            "application/javascript",
            "application/json",
            "application/ld+json",
            "application/pgp-keys",
            "application/pgp-signature",
            "application/rtf",
            "application/sql",
            "application/toml",
            "application/x-httpd-php",
            "application/x-javascript",
            "application/x-perl",
            "application/x-php",
            "application/x-python",
            "application/x-ruby",
            "application/x-sh",
            "application/x-shellscript",
            "application/x-tex",
            "application/x-yaml",
            "application/xml",
            "application/yaml",
        )

    private val UNREADABLE_BINARY_MIMES =
        setOf(
            "application/epub+zip",
            "application/gzip",
            "application/msword",
            "application/vnd.android.package-archive",
            "application/vnd.ms-excel",
            "application/vnd.ms-powerpoint",
            "application/vnd.rar",
            "application/x-7z-compressed",
            "application/x-bzip2",
            "application/x-executable",
            "application/x-gzip",
            "application/x-msdownload",
            "application/x-rar-compressed",
            "application/x-sharedlib",
            "application/x-tar",
            "application/x-xz",
            "application/x-zip-compressed",
            "application/zip",
        )
}

/** A remote runtime's decision for one [PromptAttachment]. */
internal sealed interface RemoteAttachmentDecision {
    /** The file part is already something the provider reads. */
    data class SendAsIs(val attachment: PromptAttachment) : RemoteAttachmentDecision

    /** The file is text, sent as `text/plain` with a matching data-URL header. */
    data class SendAsText(val attachment: PromptAttachment) : RemoteAttachmentDecision

    /** The file cannot be read by a model, so attaching it would fail the whole prompt. */
    data class Drop(
        val filename: String,
        val reason: RemoteAttachmentDropReason,
    ) : RemoteAttachmentDecision
}

/** Why a remote attachment was not included. */
internal enum class RemoteAttachmentDropReason {
    BINARY_NOT_READABLE,
}
