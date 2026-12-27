package com.yugahashimoto.andcode.feature.workspace

import com.yugahashimoto.andcode.core.storage.DeviceStorage
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.runtime.local.deleteTreeWithoutFollowingLinks
import java.io.File
import java.nio.file.Files

/**
 * Path bookkeeping for the workspace list.
 *
 * Kept out of [WorkspaceViewModel] so it can be tested without Android's encrypted preferences,
 * which is where the deletion rules belong: they decide what gets erased from the device.
 */
object WorkspaceFolders {
    /** The sandbox path every runtime mounts the app's workspace directory at. */
    const val WORKSPACE_ROOT = "/workspace"

    const val GUEST_ROOT = "/"

    /** Below the usual 255-byte file name limit, with room for a "(1)"-style suffix. */
    private const val MAX_PROJECT_FOLDER_BYTES = 200
    private const val UTF8_ONE_BYTE_LIMIT = 0x80
    private const val UTF8_TWO_BYTE_LIMIT = 0x800
    private val DASH_RUNS = Regex("-{2,}")

    fun displayName(path: String): String = path.trimEnd('/').substringAfterLast('/').ifBlank { path }

    /** Leading slash, no trailing slash, no empty segments — `/` stays `/`. */
    fun normalize(path: String): String {
        val segments = path.trim().split('/').filter { it.isNotEmpty() && it != "." }
        return if (segments.isEmpty()) GUEST_ROOT else "/" + segments.joinToString("/")
    }

    fun parentOf(path: String): String {
        val normalized = normalize(path)
        if (normalized == GUEST_ROOT) return GUEST_ROOT
        return normalize(normalized.substringBeforeLast('/'))
    }

    fun childOf(
        path: String,
        name: String,
    ): String = normalize("${normalize(path)}/$name")

    /**
     * The folder a new project named [name] gets in the workspace (#917): letters, digits and
     * `._-` kept, anything else turned into a dash, no leading or trailing dash or dot, so neither
     * `.` nor `..` nor a hidden folder can come out of it. Null when nothing usable is left.
     */
    fun projectFolderName(name: String): String? {
        val kept = name.trim().map { if (it.isLetterOrDigit() || it in "._-") it else '-' }.joinToString("")
        val folder = takeUtf8Bytes(kept.replace(DASH_RUNS, "-").trim('-', '.'), MAX_PROJECT_FOLDER_BYTES).trimEnd('-', '.')
        return folder.ifEmpty { null }
    }

    /**
     * Makes the folder for a new project named [name] under [workspaceHostDir], the host side of
     * [WORKSPACE_ROOT]. A folder that is already there is refused rather than adopted, so a typo
     * can't pass off existing work as a new project.
     */
    fun createProjectFolder(
        workspaceHostDir: File,
        name: String,
    ): NewProjectFolder {
        val folder = projectFolderName(name) ?: return NewProjectFolder(NewProjectResult.INVALID)
        val hostDir = File(workspaceHostDir, folder)
        return when {
            hostDir.exists() -> NewProjectFolder(NewProjectResult.EXISTS)
            !hostDir.mkdirs() -> NewProjectFolder(NewProjectResult.FAILED)
            else -> NewProjectFolder(NewProjectResult.CREATED, childOf(WORKSPACE_ROOT, folder))
        }
    }

    /**
     * The longest start of [text] that fits in [maxBytes] of UTF-8, never cutting a character:
     * file systems count a name's bytes, so 100 Japanese letters (300 bytes) would not fit where
     * 100 Latin ones do. Surrogates never reach here, since [projectFolderName] turns them into dashes.
     */
    private fun takeUtf8Bytes(
        text: String,
        maxBytes: Int,
    ): String {
        var bytes = 0
        val end =
            text.indexOfFirst { char ->
                bytes +=
                    when {
                        char.code < UTF8_ONE_BYTE_LIMIT -> 1
                        char.code < UTF8_TWO_BYTE_LIMIT -> 2
                        else -> 3
                    }
                bytes > maxBytes
            }
        return if (end < 0) text else text.substring(0, end)
    }

    /** What [createProjectFolder] did, and the project's path in the runtime when it made one. */
    data class NewProjectFolder(
        val result: NewProjectResult,
        val path: String? = null,
    )

    fun isInsideWorkspaceRoot(path: String): Boolean {
        val normalized = normalize(path)
        return normalized != WORKSPACE_ROOT && normalized.startsWith("$WORKSPACE_ROOT/")
    }

    /**
     * Whether [path] owns the folders beneath it by prefix. The bare mounts own only
     * themselves: prefix-matching `/workspace` would relabel every folder under it, including
     * ones never registered.
     */
    fun prefixOwnsFolder(
        path: String,
        normalized: String,
    ): Boolean = path !in setOf(GUEST_ROOT, WORKSPACE_ROOT, "/root") && normalized.startsWith("$path/")

    /**
     * The folders to show: what the runtime reports, plus the ones this device registered, minus
     * the ones the user removed.
     *
     * Removals have to be remembered rather than just unregistered. Most rows are not registrations
     * at all — the runtimes report a folder because a past chat ran there or because it sits on
     * disk — so dropping the registration left the row exactly where it was, which is what made
     * "remove from list" and "delete files" both look like they had done nothing.
     */
    fun visibleWorkspaces(
        runtimeWorkspaces: List<WorkspaceRef>,
        registered: List<WorkspaceRef>,
        hidden: Set<String>,
    ): List<WorkspaceRef> {
        val byPath = linkedMapOf<String, WorkspaceRef>()
        registered.forEach { byPath[it.path] = it }
        // The local runtimes already drop their own sandbox state directories; a remote
        // runtime's list is taken as is, since those paths can be real projects there.
        runtimeWorkspaces.forEach { ref ->
            val existing = byPath[ref.path]
            byPath[ref.path] =
                if (existing == null) {
                    ref
                } else {
                    // The registered row wins for the name, but the runtime's project
                    // identity still belongs to the same folder.
                    existing.copy(projectId = existing.projectId ?: ref.projectId)
                }
        }
        hidden.forEach { byPath.remove(it) }
        return byPath.values.toList()
    }

    /**
     * The on-device folder holding a workspace's files, or null when there is nothing to delete.
     *
     * Only folders under [WORKSPACE_ROOT] answer: that mount is the app's own directory, so it is
     * the one place a "delete files" is unambiguously about files this app put there. The whole
     * relative path is used — resolving by basename alone, as this once did, pointed at a
     * same-named folder directly under the mount whenever the workspace was nested.
     */
    fun deletableHostDirectory(
        workspaceHostDir: File,
        path: String,
    ): File? {
        if (!isInsideWorkspaceRoot(path)) return null
        val relative = normalize(path).removePrefix(WORKSPACE_ROOT).trim('/')
        if (relative.isEmpty()) return null
        return containedIn(workspaceHostDir, relative)
    }

    /**
     * Deletes a project's folder, true only when nothing is left on disk. Links are removed
     * themselves and never followed, so what a project only links to stays.
     *
     * A project reached through a link below [workspaceHostDir] is not the app's to erase: false,
     * with nothing deleted. Links at or above the workspace are how the device lays out its storage.
     */
    internal fun deleteFolder(
        workspaceHostDir: File,
        hostDir: File,
    ): Boolean {
        val base = workspaceHostDir.absoluteFile.normalize()
        val behindLink =
            generateSequence(hostDir.absoluteFile.normalize().parentFile) { it.parentFile }
                .takeWhile { it != base }
                .any { Files.isSymbolicLink(it.toPath()) }
        return !behindLink && deleteTreeWithoutFollowingLinks(hostDir)
    }

    /**
     * The host directory behind a sandbox path, for browsing.
     *
     * `/workspace` is a bind mount of the app's workspace directory, `/sdcard` and `/storage` are
     * bind mounts of the device's own storage, and everything else lives in the Linux rootfs the
     * runtimes are unpacked into, which is a plain directory tree this app owns.
     */
    fun hostDirectory(
        rootfsHostDir: File?,
        workspaceHostDir: File,
        path: String,
        deviceStorage: DeviceStorage.Mounts = DeviceStorage.Mounts.None,
    ): File? {
        val normalized = normalize(path)
        if (normalized == WORKSPACE_ROOT) return workspaceHostDir
        if (isInsideWorkspaceRoot(normalized)) {
            return containedIn(workspaceHostDir, normalized.removePrefix(WORKSPACE_ROOT).trim('/'))
        }
        // Ahead of the rootfs, so a `/sdcard` directory that happens to exist inside the rootfs
        // cannot shadow the device's own files once the mount is there.
        if (DeviceStorage.isDeviceStoragePath(normalized)) {
            return DeviceStorage.hostDirectory(deviceStorage, normalized)
        }
        val rootfs = rootfsHostDir ?: return null
        val relative = normalized.trim('/')
        return if (relative.isEmpty()) rootfs.absoluteFile.normalize() else containedIn(rootfs, relative)
    }

    /**
     * The bind-mount roots to show as synthetic entries when browsing [GUEST_ROOT].
     *
     * `/workspace` and the device storage mounts are bind mounts, so the rootfs usually has no entry
     * for any of them: the folder holding every imported and cloned project, and the phone's own
     * files, would both be missing from a plain listing of "/".
     */
    fun syntheticRootNames(mounts: DeviceStorage.Mounts): List<String> =
        listOf(displayName(WORKSPACE_ROOT)) + DeviceStorage.guestRoots(mounts).map(::displayName)

    /** [relative] resolved under [root], or null when it climbs back out of it. */
    private fun containedIn(
        root: File,
        relative: String,
    ): File? {
        val base = root.absoluteFile.normalize()
        val resolved = File(base, relative).absoluteFile.normalize()
        return resolved.takeIf { it.path.startsWith(base.path + File.separator) }
    }
}
