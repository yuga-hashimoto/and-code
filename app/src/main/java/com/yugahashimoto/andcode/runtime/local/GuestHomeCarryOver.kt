package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Copies the guest `/root` home from [currentRootfs] into [stagingRootfs], returning the
 * rootfs-relative paths it could not carry.
 *
 * The guest home is copied entry by entry rather than with `File.copyRecursively`: a guest home
 * contains symlinks that dangle on the host (`/usr/bin/python3` is a guest path, not an Android
 * one), and `copyRecursively` follows or copies those links in ways that can throw and abort the
 * whole copy partway through - potentially dropping a sign-in that comes later in the walk.
 * Walking with a [SimpleFileVisitor] and no `FOLLOW_LINKS` recreates every symlink with its
 * original link text instead, and lets one unreadable or mismatched entry be skipped without
 * losing the rest of the home.
 *
 * [keepFresh] names rootfs-relative paths that a freshly provisioned rootfs already owns; those
 * paths, and the whole subtree of any directory named there, are left exactly as found. The
 * installer uses it for the guest settings file it writes itself.
 *
 * Download and build caches (see [DISPOSABLE_HOME_CACHES]) are not copied: the tool that made them
 * fetches them again, and copying them doubled their size on disk during every rebuild (#845).
 *
 * [linksReplaceDirectories] lets an old symlink take the place of a real directory the staging
 * rootfs already has: that directory is deleted, without following links inside it, and the link is
 * recreated. A directory that holds a [keepFresh] path is left alone and reported instead.
 */
internal fun carryOverGuestHome(
    currentRootfs: File,
    stagingRootfs: File,
    keepFresh: Set<String> = emptySet(),
    linksReplaceDirectories: Boolean = false,
): List<String> {
    val sourceRootfs = currentRootfs.toPath().toAbsolutePath().normalize()
    val sourceHome = sourceRootfs.resolve("root")
    if (!Files.isDirectory(sourceHome, LinkOption.NOFOLLOW_LINKS)) return emptyList()

    val failures = mutableListOf<String>()
    val destinationRootfs = stagingRootfs.toPath().toAbsolutePath().normalize()
    walkGuestHome(sourceRootfs, sourceHome, destinationRootfs, keepFresh, linksReplaceDirectories, failures)
    return failures
}

/**
 * Rootfs-relative folders under the guest home that only hold what can be downloaded or built again.
 *
 * Deliberately narrow. Caches that other folders hard-link into (uv, pnpm, bun) must be carried:
 * proot emulates a hard link with a symbolic link into the folder that held the original file, so
 * leaving such a cache behind would break what links to it. A link in place of one of these folders
 * is carried as a link.
 */
private val DISPOSABLE_HOME_CACHES =
    setOf(
        "root/.gradle/caches",
        "root/.gradle/daemon",
        "root/.gradle/wrapper/dists",
        "root/.npm/_cacache",
        "root/.cache/pip",
        "root/.cache/go-build",
    )

/**
 * Carries the Alpine guest home, which holds the Claude Code, Codex and OpenCode sign-ins, into a
 * rootfs the installer has already configured.
 *
 * Nothing is kept fresh: the MCP configs configuring wrote hold only the built-in servers, which
 * starting the runtime registers again (best effort), while the old ones also hold the user's own
 * settings. For the same reason a user's link (`~/.config` pointing into a dotfiles folder, say)
 * replaces the directory configuring created there. A rebuild must not abort over this copy.
 */
internal fun carryOverAlpineHome(
    currentRootfs: File,
    stagingRootfs: File,
) {
    runCatching {
        carryOverGuestHome(currentRootfs, stagingRootfs, linksReplaceDirectories = true)
    }
}

private fun walkGuestHome(
    sourceRootfs: Path,
    sourceHome: Path,
    destinationRootfs: Path,
    keepFresh: Set<String>,
    linksReplaceDirectories: Boolean,
    failures: MutableList<String>,
) {
    val freshPaths = keepFresh.mapTo(mutableSetOf()) { it.replace('\\', '/').trim('/') }
    val visitor =
        object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(
                directory: Path,
                attributes: BasicFileAttributes,
            ): FileVisitResult = visitGuestDirectory(directory, sourceRootfs, destinationRootfs, freshPaths, failures)

            override fun visitFile(
                file: Path,
                attributes: BasicFileAttributes,
            ): FileVisitResult =
                visitGuestFile(
                    file,
                    attributes,
                    sourceRootfs,
                    destinationRootfs,
                    freshPaths,
                    linksReplaceDirectories,
                    failures,
                )

            override fun visitFileFailed(
                file: Path,
                error: IOException,
            ): FileVisitResult = recordGuestFailure(file, sourceRootfs, failures)

            // The default rethrows a listing error and would end the whole walk, dropping every
            // entry that comes after this directory.
            override fun postVisitDirectory(
                directory: Path,
                error: IOException?,
            ): FileVisitResult = if (error == null) FileVisitResult.CONTINUE else recordGuestFailure(directory, sourceRootfs, failures)
        }

    try {
        Files.walkFileTree(sourceHome, visitor)
    } catch (error: IOException) {
        failures += "root"
    } catch (error: UnsupportedOperationException) {
        failures += "root"
    } catch (error: SecurityException) {
        failures += "root"
    }
}

private fun visitGuestDirectory(
    directory: Path,
    sourceRootfs: Path,
    destinationRootfs: Path,
    keepFresh: Set<String>,
    failures: MutableList<String>,
): FileVisitResult {
    val relativePath = sourceRootfs.relativize(directory)
    val relative = relativeGuestPath(sourceRootfs, directory)
    if (isKeepFresh(relative, keepFresh) || relative in DISPOSABLE_HOME_CACHES) return FileVisitResult.SKIP_SUBTREE
    val carried =
        carryOrRecord(relative, failures) {
            carryDirectory(destinationRootfs.resolve(relativePath))
        }
    return if (carried) FileVisitResult.CONTINUE else FileVisitResult.SKIP_SUBTREE
}

private fun visitGuestFile(
    file: Path,
    attributes: BasicFileAttributes,
    sourceRootfs: Path,
    destinationRootfs: Path,
    keepFresh: Set<String>,
    linksReplaceDirectories: Boolean,
    failures: MutableList<String>,
): FileVisitResult {
    val relativePath = sourceRootfs.relativize(file)
    val relative = relativeGuestPath(sourceRootfs, file)
    if (!isKeepFresh(relative, keepFresh)) {
        carryOrRecord(relative, failures) {
            val destination = destinationRootfs.resolve(relativePath)
            if (linksReplaceDirectories && attributes.isSymbolicLink) {
                removeFreshDirectory(destination, relative, keepFresh)
            }
            carryFile(file, destination, attributes)
        }
    }
    return FileVisitResult.CONTINUE
}

private fun recordGuestFailure(
    file: Path,
    sourceRootfs: Path,
    failures: MutableList<String>,
): FileVisitResult {
    failures += relativeGuestPath(sourceRootfs, file)
    return FileVisitResult.CONTINUE
}

private fun relativeGuestPath(
    rootfs: Path,
    path: Path,
): String = rootfs.relativize(path).joinToString("/") { it.toString() }

private fun isKeepFresh(
    relativePath: String,
    keepFresh: Set<String>,
): Boolean = keepFresh.any { relativePath == it || relativePath.startsWith("$it/") }

private inline fun carryOrRecord(
    relativePath: String,
    failures: MutableList<String>,
    carry: () -> Unit,
): Boolean =
    try {
        carry()
        true
    } catch (error: IOException) {
        failures += relativePath
        false
    } catch (error: UnsupportedOperationException) {
        failures += relativePath
        false
    } catch (error: SecurityException) {
        failures += relativePath
        false
    }

private fun carryDirectory(destination: Path) {
    if (Files.isSymbolicLink(destination)) {
        throw IOException("Destination is a symlink: $destination")
    }
    if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS) &&
        !Files.isDirectory(destination, LinkOption.NOFOLLOW_LINKS)
    ) {
        throw IOException("Destination is not a directory: $destination")
    }
    Files.createDirectories(destination)
}

private fun carryFile(
    source: Path,
    destination: Path,
    attributes: BasicFileAttributes,
) {
    when {
        attributes.isSymbolicLink -> carrySymlink(source, destination)
        attributes.isRegularFile -> carryRegularFile(source, destination)
        // Sockets, fifos and device nodes cannot be recreated usefully on Android; skip them.
        else -> Unit
    }
}

private fun carrySymlink(
    source: Path,
    destination: Path,
) {
    val target = Files.readSymbolicLink(source)
    prepareFileDestination(destination)
    Files.createSymbolicLink(destination, target)
}

/**
 * Deletes [directory], if it is a real one, so a carried link can take its place. Refuses when it
 * holds a keepFresh path. A link inside it is removed without touching what it points to.
 */
private fun removeFreshDirectory(
    directory: Path,
    relativePath: String,
    keepFresh: Set<String>,
) {
    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return
    if (keepFresh.any { it.startsWith("$relativePath/") }) {
        throw IOException("Directory holds a keepFresh path: $directory")
    }
    if (!deleteTreeWithoutFollowingLinks(directory.toFile())) {
        throw IOException("Unable to remove directory: $directory")
    }
}

private fun carryRegularFile(
    source: Path,
    destination: Path,
) {
    prepareFileDestination(destination)
    Files.copy(source, destination)
    if (source.toFile().canExecute()) {
        destination.toFile().setExecutable(true, false)
    }
}

/**
 * Removes an old regular file so the carried entry can replace it, but refuses any destination
 * that is already a symlink: writing through that link could land outside the staging rootfs.
 */
private fun prepareFileDestination(destination: Path) {
    if (Files.isSymbolicLink(destination)) {
        throw IOException("Destination is a symlink: $destination")
    }
    if (!Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) return
    if (!Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)) {
        throw IOException("Destination is not a regular file: $destination")
    }
    Files.delete(destination)
}
