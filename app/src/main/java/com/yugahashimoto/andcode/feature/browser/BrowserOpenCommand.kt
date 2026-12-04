package com.yugahashimoto.andcode.feature.browser

import android.os.Process
import com.yugahashimoto.andcode.core.storage.DeviceStorage
import com.yugahashimoto.andcode.feature.workspace.WorkspaceFolders
import com.yugahashimoto.andcode.runtime.LocalAgent
import org.json.JSONObject
import java.io.File
import java.net.URI

internal const val BROWSER_COMMAND_FILE = ".and-code/browser-command.json"
internal const val BROWSER_STATUS_FILE = ".and-code/browser-status.json"

/**
 * Rootfs-relative path (`/root/.and-code/browser-devtools.txt` inside the guest) where the app
 * publishes its WebView devtools socket name for `andcode-browser-mcp.py`. Kept in the guest home
 * rather than the active project directory so it never dirties `git status` or travels with
 * project handoff transfers.
 */
internal const val BROWSER_DEVTOOLS_FILE = "root/.and-code/browser-devtools.txt"

internal const val BROWSER_STATUS_AWAITING_USER = "awaiting_user"
internal const val BROWSER_STATUS_USER = "user"
internal const val BROWSER_STATUS_AGENT = "agent"
internal const val BROWSER_STATUS_DISMISSED = "dismissed"

/** Path to the workspace status file shared by the app and the in-guest browser MCP server. */
internal fun browserStatusFile(workspaceDir: File): File = File(workspaceDir, BROWSER_STATUS_FILE)

/** A command dropped by the in-guest agent into `.and-code/browser-command.json`. */
sealed interface BrowserCommand {
    /** Opens the full-screen guest browser. */
    data class Open(val url: String) : BrowserCommand

    /** Embeds the page in the conversation as a pinned preview. */
    data class Preview(val url: String) : BrowserCommand

    /**
     * Hands the page the user is already on to them and waits until they hand it back.
     *
     * It never carries a URL: acting on a URL here would reload the sign-in the user just
     * completed. [statusFile] is where the app records the outcome for the agent to poll.
     */
    data class Handoff(val statusFile: File) : BrowserCommand
}

/** Records the handoff state the agent polls; the file is the only cross-process channel. */
internal fun writeBrowserStatus(
    file: File,
    state: String,
) {
    runCatching {
        file.parentFile?.mkdirs()
        file.writeText(JSONObject().put("state", state).toString())
    }
}

/** Reads the current handoff/control state recorded in [file], or null if missing or unreadable. */
internal fun readBrowserStatus(file: File): String? =
    runCatching {
        if (!file.isFile) return null
        JSONObject(file.readText()).optString("state").takeIf { it.isNotBlank() }
    }.getOrNull()

/**
 * Publishes the name of this app's WebView devtools socket (`webview_devtools_remote_<pid>`) for the
 * in-guest MCP server. The guest cannot read `/proc/net/unix` on current Android (SELinux denies it
 * to `untrusted_app`), so it cannot discover the socket by scanning; it can still connect to it once
 * it knows the name.
 *
 * Written into the guest rootfs home (`/root/.and-code/browser-devtools.txt`) instead of the active
 * project folder so it never shows up in `git status`, gets committed, or travels with project
 * handoff transfers. The socket is process-global, so one file per rootfs serves every workspace.
 * Rewritten only when it changes, as this runs on every poll.
 */
internal fun publishDevtoolsSocketName(
    rootfsDir: File,
    pid: Int = Process.myPid(),
) {
    runCatching {
        val file = File(rootfsDir, BROWSER_DEVTOOLS_FILE)
        val name = "webview_devtools_remote_$pid"
        if (file.isFile && file.readText() == name) return
        file.parentFile?.mkdirs()
        file.writeText(name)
    }
}

/**
 * Resolves the active guest rootfs on the host for [agent]. Antigravity uses its dedicated Debian
 * rootfs when present; all other local agents share the Alpine rootfs.
 */
internal fun activeRootfsHostDirectory(
    agent: LocalAgent,
    runtimeDirectory: File,
): File =
    File(runtimeDirectory, "environment/antigravity-rootfs")
        .takeIf { agent == LocalAgent.ANTIGRAVITY && it.isDirectory }
        ?: File(runtimeDirectory, "environment/rootfs")

/**
 * Resolves the active guest workspace to the same host folder its PRoot process sees, or null when
 * the workspace is remote or the runtime is not local.
 */
internal fun activeWorkspaceHostDirectory(
    workspacePath: String?,
    agent: LocalAgent?,
    runtimeDirectory: File,
    deviceStorage: DeviceStorage.Mounts,
): File? {
    if (workspacePath == null || agent == null) return null
    val rootfs = activeRootfsHostDirectory(agent, runtimeDirectory)
    return WorkspaceFolders.hostDirectory(rootfs, File(runtimeDirectory, "workspace"), workspacePath, deviceStorage)
}

/**
 * Reads and consumes the agent's command.
 *
 * [allowRemotePreview] is the agent-control opt-in: the inline preview is a live WebView inside the
 * conversation, so by default it stays on loopback. An explicit agent `preview` of a public page is
 * allowed only when the user has turned that opt-in on; automatic link previews never reach here
 * with a public URL.
 */
internal fun consumeBrowserCommand(
    workspacePath: String?,
    agent: LocalAgent?,
    runtimeDirectory: File,
    deviceStorage: DeviceStorage.Mounts,
    allowRemotePreview: Boolean = false,
): BrowserCommand? {
    // A remote workspace can share a path with a local one, but its commands are not on this phone.
    if (workspacePath == null || agent == null) return null
    return runCatching {
        // Misses are the common case (polled once a second), so they return instead of throwing:
        // `runCatching` is inline and a non-local return leaves no exception behind.
        val rootfs = activeRootfsHostDirectory(agent, runtimeDirectory)
        val workspace =
            WorkspaceFolders.hostDirectory(rootfs, File(runtimeDirectory, "workspace"), workspacePath, deviceStorage)
                ?: return null
        // The devtools socket only exists after the user's agent-control opt-in, so the name is
        // published under the same opt-in.
        if (allowRemotePreview) publishDevtoolsSocketName(rootfs)
        val commandFile = File(workspace, BROWSER_COMMAND_FILE)
        if (!commandFile.isFile) return null
        val command = JSONObject(commandFile.readText())
        val url = command.optString("url")
        // An `open`/`preview` must name a real web page, never a javascript:/file: URL that would
        // let the agent reach past the browser. A `handoff` must not name one at all: it acts on the
        // page the user is already on, so acting on a URL here would silently mean something else.
        val parsed =
            when (command.optString("action")) {
                "open" -> BrowserCommand.Open(url).takeIf { isWebUrl(url) }
                "preview" ->
                    BrowserCommand.Preview(url).takeIf {
                        // Loopback pages are the feature's normal case; a public page is only ever
                        // embedded after the opt-in, and only over https so it cannot be tampered
                        // with on the way in.
                        isLoopbackPreviewUrl(url) || (allowRemotePreview && isHttpsUrl(url))
                    }
                "handoff" -> BrowserCommand.Handoff(File(workspace, BROWSER_STATUS_FILE)).takeIf { url.isBlank() }
                else -> null
            }
        // The agent writes this file directly. Deleting before parsing can discard a partial write;
        // only consume a complete, valid command, and do not carry it out if deletion fails.
        parsed
            ?.takeIf { commandFile.delete() }
            ?.also { consumed ->
                // Written before the banner is shown, on the watcher's IO thread, so the agent never
                // sees a stale "awaiting_user" from a previous handoff.
                if (consumed is BrowserCommand.Handoff) {
                    writeBrowserStatus(consumed.statusFile, BROWSER_STATUS_AWAITING_USER)
                }
            }
    }.getOrNull()
}

private fun isWebUrl(url: String): Boolean {
    val uri = URI(url)
    return uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank()
}

private fun isHttpsUrl(url: String): Boolean {
    val uri = URI(url)
    return uri.scheme?.lowercase() == "https" && !uri.host.isNullOrBlank()
}
