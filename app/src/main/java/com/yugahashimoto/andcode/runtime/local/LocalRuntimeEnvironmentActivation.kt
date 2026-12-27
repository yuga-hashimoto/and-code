package com.yugahashimoto.andcode.runtime.local

import android.system.Os
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * POSIX mode `01777` (`rwxrwxrwt`): world-readable, world-writable, world-executable with the
 * sticky bit set.
 *
 * Java's [File] permission API cannot set the sticky bit and previously left the guest `/tmp` at
 * `0733`, causing tools such as Claude Code to warn that `/tmp` is world-writable without the
 * sticky bit and disable cross-session messaging.
 */
internal const val GUEST_TMP_DIR_MODE = 0b1_111_111_111

internal fun activateRuntimeEnvironment(
    active: File,
    staging: File,
    rollback: File,
    moveDirectory: (File, File) -> Unit = ::moveRuntimeDirectory,
    chmod: (File, Int) -> Unit = ::chmodWithAndroidOs,
    finalizeActivation: (File) -> Unit,
) {
    require(staging.isDirectory) { "Runtime staging environment is missing" }
    requireSameParent(active, staging, rollback)
    deleteRecursivelyRequired(rollback)
    normalizeRuntimeSymlinks(staging)
    repairDebianHardLinks(staging)

    var previousMoved = false
    var stagingActivated = false
    try {
        if (active.exists()) {
            moveDirectory(active, rollback)
            previousMoved = true
        }
        moveDirectory(staging, active)
        stagingActivated = true
        ensureEnvironmentGuestTmpDirectories(active, chmod)
        finalizeActivation(active)
        deleteRecursivelyRequired(rollback)
    } catch (error: Throwable) {
        if (stagingActivated && active.exists()) {
            runCatching { deleteRecursivelyRequired(active) }
                .exceptionOrNull()
                ?.let(error::addSuppressed)
        }
        if (previousMoved && rollback.exists() && !active.exists()) {
            runCatching { moveDirectory(rollback, active) }
                .exceptionOrNull()
                ?.let(error::addSuppressed)
        }
        throw error
    }
}

/**
 * Ensures every guest rootfs present inside [environment] (`rootfs` and optional
 * `antigravity-rootfs`) has a `/tmp` directory with mode [GUEST_TMP_DIR_MODE] (`01777`).
 *
 * Called both during activation and when opening an already-installed environment so existing
 * installs created before the sticky bit fix are upgraded in place.
 */
internal fun ensureEnvironmentGuestTmpDirectories(
    environment: File,
    chmod: (File, Int) -> Unit = ::chmodWithAndroidOs,
) {
    if (!environment.isDirectory) return
    listOf(File(environment, "rootfs"), File(environment, "antigravity-rootfs"))
        .filter(File::isDirectory)
        .forEach { rootfs -> ensureGuestTmpDirectory(rootfs, chmod) }
}

/**
 * Creates `tmp` inside [rootfs] if missing and applies POSIX mode [GUEST_TMP_DIR_MODE] (`01777`).
 *
 * Uses [chmod] (defaulting to [android.system.Os.chmod]) so the sticky bit is set. Failures such
 * as `ErrnoException` on restricted filesystems or `LinkageError` / unstubbed Android framework
 * errors in JVM unit tests are caught and fall back to Java's [File] permission methods.
 */
internal fun ensureGuestTmpDirectory(
    rootfs: File,
    chmod: (File, Int) -> Unit = ::chmodWithAndroidOs,
) {
    val tmpDir = File(rootfs, "tmp").apply { mkdirs() }
    val applied = runCatching { chmod(tmpDir, GUEST_TMP_DIR_MODE) }.isSuccess
    if (!applied) {
        tmpDir.setReadable(true, false)
        tmpDir.setWritable(true, false)
        tmpDir.setExecutable(true, false)
    }
}

internal fun chmodWithAndroidOs(
    path: File,
    mode: Int,
) {
    Os.chmod(path.absolutePath, mode)
}

/**
 * Makes PRoot's hard-link emulation survive an atomic environment directory move.
 *
 * `--link2symlink` represents hard links as absolute host paths. Packages installed while the
 * rootfs is staged therefore retain `environment.staging` in their link targets after activation.
 * Convert those links to relative paths, and also repair environments created by older releases.
 */
internal fun normalizeRuntimeSymlinks(environment: File) {
    if (!environment.isDirectory) return
    val marker = File(environment, ".internal-symlinks-relative")
    if (marker.isFile) return

    val current = environment.toPath().toAbsolutePath().normalize()
    val possibleRoots =
        listOf(
            current,
            current.resolveSibling("environment.staging"),
            current.resolveSibling("environment.rollback"),
            current.resolveSibling("environment.failed"),
        )
    forEachSymlink(current) { link -> relativizeSymlink(link, current, possibleRoots) }
    marker.writeText("normalized\n")
}

/** What a hard link points to that PRoot made while the Debian environment still had its temporary name. */
private val RENAMED_DEBIAN_TARGET = Regex("/antigravity-rootfs\\.new-[^/]+/((?:.+/)?\\.l2s\\.[^/]+)$")

/**
 * Gives the hard links in a Debian environment that an earlier version installed their targets back, once.
 *
 * PRoot finds the target of such a link again after one folder above it was renamed, but not after two. The packages were
 * installed in `environment.staging/antigravity-rootfs.new-<n>`, and both names changed before the first use. So
 * `/usr/bin/perl` led nowhere, and packages that run a Perl script while they are installed failed. Where
 * [normalizeRuntimeSymlinks] had made the path relative, it led to the same missing folder.
 *
 * The new path is absolute, as PRoot writes it. It takes a relative one for an ordinary symlink.
 */
internal fun repairDebianHardLinks(environment: File) {
    val rootfs = File(environment, "antigravity-rootfs")
    val marker = File(environment, ".debian-hard-links-repaired")
    if (marker.isFile || !rootfs.isDirectory) return
    // As PRoot spells the folder, for example /data/data/<package> where the app says /data/user/0/<package>.
    val root = rootfs.toPath().toRealPath()
    forEachSymlink(root) { link ->
        // A link that cannot be replaced stays as it was, which must not keep the environment from opening.
        runCatching {
            val path = RENAMED_DEBIAN_TARGET.find(Files.readSymbolicLink(link).toString()) ?: return@runCatching
            val target = root.resolve(path.groupValues[1])
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) replaceSymlink(link, target)
        }
    }
    marker.writeText("repaired\n")
}

/**
 * Calls [action] for every symlink below [root].
 *
 * A guest rootfs carries directories the app's own uid cannot open - PRoot's bind-mount points
 * come out of the tarball with no permissions at all. Walking with a visitor lets those be
 * skipped; Files.walk would abort the whole traversal with an UncheckedIOException instead.
 */
private fun forEachSymlink(
    root: Path,
    action: (Path) -> Unit,
) {
    Files.walkFileTree(
        root,
        object : SimpleFileVisitor<Path>() {
            override fun visitFile(
                file: Path,
                attributes: BasicFileAttributes,
            ): FileVisitResult {
                if (attributes.isSymbolicLink) action(file)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(
                file: Path,
                error: IOException,
            ): FileVisitResult = FileVisitResult.CONTINUE
        },
    )
}

/** Rewrites [link] to point inside [current] when it still targets an older environment root. */
private fun relativizeSymlink(
    link: Path,
    current: Path,
    possibleRoots: List<Path>,
) {
    val target = Files.readSymbolicLink(link)
    if (!target.isAbsolute) return
    val normalizedTarget = target.normalize()
    val oldRoot = possibleRoots.firstOrNull(normalizedTarget::startsWith) ?: return
    val targetInCurrent = current.resolve(oldRoot.relativize(normalizedTarget))
    replaceSymlink(link, link.parent.relativize(targetInCurrent))
}

/** In one step: if the app were killed between deleting [link] and creating it again, it would be lost for good. */
private fun replaceSymlink(
    link: Path,
    target: Path,
) {
    val replacement = link.resolveSibling("${link.fileName}.andcode-new")
    Files.deleteIfExists(replacement)
    Files.createSymbolicLink(replacement, target)
    Files.move(replacement, link, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}

internal fun recoverInterruptedRuntimeEnvironment(
    active: File,
    rollback: File,
    topLevelMetadata: File,
    moveDirectory: (File, File) -> Unit = ::moveRuntimeDirectory,
): Boolean {
    if (!rollback.isDirectory) return false
    requireSameParent(active, rollback)
    val failed = File(active.parentFile, active.name + ".failed")
    deleteRecursivelyRequired(failed)
    if (active.exists()) moveDirectory(active, failed)
    try {
        moveDirectory(rollback, active)
        val restoredMetadata = File(active, "metadata.json")
        require(restoredMetadata.isFile) {
            "Rollback runtime metadata is missing"
        }
        replaceFileAtomically(restoredMetadata, topLevelMetadata)
        require(topLevelMetadata.isFile && topLevelMetadata.readBytes().contentEquals(restoredMetadata.readBytes())) {
            "Restored runtime metadata verification failed"
        }
        deleteRecursivelyRequired(failed)
        return true
    } catch (error: Throwable) {
        if (!active.exists() && failed.exists()) {
            runCatching { moveDirectory(failed, active) }
                .exceptionOrNull()
                ?.let(error::addSuppressed)
        }
        throw error
    }
}

internal fun replaceFileAtomically(
    source: File,
    destination: File,
) {
    require(source.isFile) { "Replacement source is missing: ${source.name}" }
    destination.parentFile?.mkdirs()
    val staged = File(destination.parentFile, destination.name + ".staged")
    val backup = File(destination.parentFile, destination.name + ".backup")
    staged.delete()
    if (!destination.exists() && backup.exists()) {
        require(backup.renameTo(destination)) {
            "Unable to recover ${destination.name} backup"
        }
    }
    FileOutputStream(staged).use { output ->
        source.inputStream().use { input -> input.copyTo(output) }
        output.fd.sync()
    }
    var previousMoved = false
    try {
        if (destination.exists()) {
            if (backup.exists()) {
                require(backup.delete()) { "Unable to remove stale ${backup.name}" }
            }
            require(destination.renameTo(backup)) {
                "Unable to preserve ${destination.name}"
            }
            previousMoved = true
        }
        require(staged.renameTo(destination)) {
            "Unable to activate ${destination.name}"
        }
        backup.delete()
    } catch (error: Throwable) {
        destination.delete()
        if (previousMoved && backup.exists()) {
            runCatching {
                require(backup.renameTo(destination)) {
                    "Unable to restore ${destination.name}"
                }
            }.exceptionOrNull()?.let(error::addSuppressed)
        }
        throw error
    } finally {
        staged.delete()
        if (destination.exists()) backup.delete()
    }
}

private fun moveRuntimeDirectory(
    source: File,
    destination: File,
) {
    require(source.parentFile?.canonicalFile == destination.parentFile?.canonicalFile) {
        "Atomic runtime directory move requires the same parent"
    }
    require(!destination.exists()) { "Runtime destination already exists: ${destination.name}" }
    require(source.renameTo(destination)) {
        "Unable to move ${source.name} to ${destination.name}"
    }
}

private fun requireSameParent(vararg files: File) {
    val parents = files.mapNotNull { it.parentFile?.canonicalFile }.distinct()
    require(parents.size == 1) { "Runtime activation directories must share one parent" }
}

private fun deleteRecursivelyRequired(file: File) {
    require(deleteTreeWithoutFollowingLinks(file)) { "Unable to delete ${file.name}" }
}

/**
 * `File.deleteRecursively` for the runtime's own trees, except that a symlink is removed itself and
 * never walked through. The guest can link to anything the app can reach - device storage, with
 * all-files access - and deleting an environment must not empty what such a link points to.
 *
 * Returns true when nothing is left.
 */
internal fun deleteTreeWithoutFollowingLinks(root: File): Boolean {
    val path = root.toPath()
    if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
    var complete = true

    fun remove(entry: Path): FileVisitResult {
        try {
            Files.deleteIfExists(entry)
        } catch (e: IOException) {
            complete = false
        }
        return FileVisitResult.CONTINUE
    }
    Files.walkFileTree(
        path,
        object : SimpleFileVisitor<Path>() {
            override fun visitFile(
                file: Path,
                attributes: BasicFileAttributes,
            ): FileVisitResult = remove(file)

            // A directory that cannot be opened, such as a PRoot mount point with no permissions,
            // can still be removed while it is empty.
            override fun visitFileFailed(
                file: Path,
                error: IOException,
            ): FileVisitResult = remove(file)

            override fun postVisitDirectory(
                directory: Path,
                error: IOException?,
            ): FileVisitResult = remove(directory)
        },
    )
    return complete
}
