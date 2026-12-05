package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.storage.DeviceStorage
import com.yugahashimoto.andcode.feature.workspace.WorkspaceFolders
import java.io.File

object AntigravitySandboxLauncher {
    /**
     * `script` allocates a PTY but only copies a window size from its own controlling terminal.
     * ProcessBuilder gives it pipes, so the slave PTY reports 0x0 and the official Bubble Tea TUI
     * renders an empty frame - including the sign-in screen that carries the OAuth URL. The size is
     * therefore set explicitly, and the width is chosen so the OAuth URL is never wrapped.
     */
    const val PTY_ROWS = 24
    const val PTY_COLUMNS = 1000

    fun command(
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        workspaceHostDir: String,
        arguments: List<String>,
        pty: Boolean,
        workingDirectory: String = WorkspaceFolders.WORKSPACE_ROOT,
    ): List<String> =
        buildList {
            addAll(mounts(runtime, workspaceHostDir, workingDirectory))
            if (pty) {
                add("/usr/bin/script")
                add("-qefc")
                add(ptyShellCommand(arguments))
                add("/dev/null")
            } else {
                add("/usr/local/bin/agy")
                addAll(arguments)
            }
        }

    /**
     * Runs [script] with the same mounts an Antigravity turn gets.
     *
     * The CLI protocol has no route for the workspace's git state, but the Debian rootfs already
     * contains `git`, so the sandbox's own tools answer it. Not a login shell: `/etc/profile.d`
     * narrows PATH to the OpenCode set, which hides `git` among others.
     */
    fun shellCommand(
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        workspaceHostDir: String,
        workingDirectory: String,
        script: String,
    ): List<String> =
        buildList {
            addAll(mounts(runtime, workspaceHostDir, workingDirectory))
            // Debian 12 has a merged /usr: `/bin/sh` only reaches the real interpreter through the
            // `/bin` -> `usr/bin` link, which a rootfs extracted by an older build may lack. Name
            // the interpreter directly, as [DebianRootfsInstaller] does.
            add("/usr/bin/sh")
            add("-c")
            add(script)
        }

    private fun mounts(
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        workspaceHostDir: String,
        workingDirectory: String,
    ): List<String> =
        buildList {
            val rootfs = runtime.antigravityRootfs ?: runtime.rootfs
            addAll(runtime.commandSuite.launcherArguments())
            add("--kill-on-exit")
            add("--link2symlink")
            add("-0")
            add("-r")
            add(rootfs.absolutePath)
            add("-b")
            add("/dev")
            add("-b")
            add("/proc")
            add("-b")
            add("/sys")
            add("-b")
            add("/system")
            add("-b")
            add("$workspaceHostDir:/workspace")
            // Empty until the user grants all-files access, so the sandbox is unchanged without it.
            addAll(DeviceStorage.bindArguments())
            add("-w")
            add(workingDirectory.ifBlank { WorkspaceFolders.WORKSPACE_ROOT })
        }

    /**
     * Resolves [requestedWorkspace] to a normalized guest directory that actually exists on the
     * host, falling back to `/workspace` so PRoot never fails to chdir into a missing or
     * unmounted folder.
     */
    internal fun resolveWorkingDirectory(
        rootfs: File,
        workspaceHostDir: File,
        requestedWorkspace: String,
        deviceStorage: DeviceStorage.Mounts = DeviceStorage.mounts(),
    ): String {
        val trimmed = requestedWorkspace.trim()
        if (trimmed.isEmpty()) return WorkspaceFolders.WORKSPACE_ROOT
        val normalized = WorkspaceFolders.normalize(trimmed)
        if (normalized.split('/').any { it == ".." }) return WorkspaceFolders.WORKSPACE_ROOT
        val hostDir = WorkspaceFolders.hostDirectory(rootfs, workspaceHostDir, normalized, deviceStorage)
        return if (hostDir?.isDirectory == true) normalized else WorkspaceFolders.WORKSPACE_ROOT
    }

    /** `stty` runs first so the TUI has a real window size, then `exec` hands the PTY to agy. */
    internal fun ptyShellCommand(arguments: List<String>): String =
        "stty rows $PTY_ROWS cols $PTY_COLUMNS 2>/dev/null; exec " +
            (listOf("/usr/local/bin/agy") + arguments).joinToString(" ", transform = ::shellQuote)

    internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    fun environment(
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        tmp: File,
        githubToken: String? = null,
    ): Map<String, String> =
        localRuntimeEnvironment(runtime.commandSuite.environment(), tmp) +
            mapOf(
                "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/system/bin:/system/xbin",
                "HOME" to "/root",
                "TERM" to "xterm-256color",
                "AGY_CLI_DISABLE_AUTO_UPDATE" to "1",
                "AGY_CLI_HIDE_ACCOUNT_INFO" to "1",
                "SSL_CERT_FILE" to "/etc/ssl/certs/ca-certificates.crt",
                "SSL_CERT_DIR" to "/etc/ssl/certs",
                "CI" to "1",
            ) + REMOTE_SESSION +
            githubToken.orEmpty().takeIf { it.isNotBlank() }?.let { mapOf("GH_TOKEN" to it) }.orEmpty()

    /**
     * The guest has no D-Bus session and no local browser, which is exactly the remote-shell shape
     * the official CLI already supports: it then keeps tokens in a file under the guest `$HOME`
     * instead of blocking on a keyring, and prints the OAuth URL for manual transfer.
     *
     * This must be applied to *every* agy invocation, not only sign-in: the token store is selected
     * per process, so a later `agy models` launched without these markers would look in the keyring
     * and report the user as signed out.
     */
    private val REMOTE_SESSION =
        mapOf(
            "SSH_CONNECTION" to "127.0.0.1 22 127.0.0.1 22",
            "SSH_CLIENT" to "127.0.0.1 22 22",
            "SSH_TTY" to "/dev/pts/0",
        )
}
