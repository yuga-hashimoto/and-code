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
 * whole copy partway through - potentially dropping an Antigravity token that comes later in the
 * walk. Walking with a [SimpleFileVisitor] and no `FOLLOW_LINKS` recreates every symlink with its
 * original link text instead, and lets one unreadable or mismatched entry be skipped without
 * losing the rest of the home.
 *
 * [keepFresh] names rootfs-relative paths that a freshly provisioned rootfs already owns; those
 * paths, and the whole subtree of any directory named there, are left exactly as found. The
 * installer uses it for the guest settings file it writes itself.
 */
internal fun carryOverGuestHome(
    currentRootfs: File,
    stagingRootfs: File,
    keepFresh: Set<String> = emptySet(),
): List<String> {
    val sourceRootfs = currentRootfs.toPath().toAbsolutePath().normalize()
    val sourceHome = sourceRootfs.resolve("root")
    if (!Files.isDirectory(sourceHome, LinkOption.NOFOLLOW_LINKS)) return emptyList()

    val failures = mutableListOf<String>()
    val destinationRootfs = stagingRootfs.toPath().toAbsolutePath().normalize()
    walkGuestHome(sourceRootfs, sourceHome, destinationRootfs, keepFresh, failures)
    return failures
}

private fun walkGuestHome(
    sourceRootfs: Path,
    sourceHome: Path,
    destinationRootfs: Path,
    keepFresh: Set<String>,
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
            ): FileVisitResult = visitGuestFile(file, attributes, sourceRootfs, destinationRootfs, freshPaths, failures)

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
    if (isKeepFresh(relative, keepFresh)) return FileVisitResult.SKIP_SUBTREE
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
    failures: MutableList<String>,
): FileVisitResult {
    val relativePath = sourceRootfs.relativize(file)
    val relative = relativeGuestPath(sourceRootfs, file)
    if (!isKeepFresh(relative, keepFresh)) {
        carryOrRecord(relative, failures) {
            carryFile(file, destinationRootfs.resolve(relativePath), attributes)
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
