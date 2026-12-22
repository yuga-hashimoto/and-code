package com.yugahashimoto.andcode.feature.workspace

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Backs up a project folder as a ZIP and restores one (issue #840).
 *
 * Links are never followed or recreated, so an export holds only what is really inside the folder
 * and an import cannot write anywhere but into the new folder it makes.
 */
internal object FolderArchive {
    /** Space an import leaves free, so a huge or hostile archive cannot fill the phone. */
    private const val MIN_FREE_BYTES = 200L * 1024 * 1024
    private const val BUFFER_BYTES = 64 * 1024
    private const val ROOT_ENTRY = "./"

    /**
     * Writes everything under [folder] to [output] and returns how many entries had to be left out:
     * links, special files and files that could not be read. [checkActive] may throw to stop.
     */
    fun export(
        folder: File,
        output: OutputStream,
        checkActive: () -> Unit = {},
    ): Int {
        val root = folder.toPath()
        var skipped = 0
        ZipOutputStream(output.buffered()).use { zip ->
            // The folder itself, so an empty one still exports as an archive that imports again.
            zip.putNextEntry(ZipEntry(ROOT_ENTRY))
            zip.closeEntry()
            val visitor =
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(
                        directory: Path,
                        attributes: BasicFileAttributes,
                    ): FileVisitResult {
                        checkActive()
                        if (directory != root) {
                            zip.putNextEntry(ZipEntry(entryName(root, directory) + "/"))
                            zip.closeEntry()
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(
                        file: Path,
                        attributes: BasicFileAttributes,
                    ): FileVisitResult {
                        checkActive()
                        // Opened before the entry is started, so an unreadable file leaves no
                        // empty entry behind that a restore would take for its content.
                        val input =
                            if (attributes.isRegularFile) runCatching { Files.newInputStream(file) }.getOrNull() else null
                        if (input == null) {
                            skipped++
                        } else {
                            input.use {
                                zip.putNextEntry(ZipEntry(entryName(root, file)))
                                // Only what was there when the file was reached: a ZIP being written
                                // inside this folder would otherwise read itself until space ran out.
                                copy(it, zip, attributes.size(), checkActive)
                                zip.closeEntry()
                            }
                        }
                        return FileVisitResult.CONTINUE
                    }

                    // The default rethrows a listing error and would fail the whole export.
                    override fun postVisitDirectory(
                        directory: Path,
                        error: IOException?,
                    ): FileVisitResult {
                        if (error != null) skipped++
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(
                        file: Path,
                        error: IOException,
                    ): FileVisitResult {
                        skipped++
                        return FileVisitResult.CONTINUE
                    }
                }
            Files.walkFileTree(root, visitor)
        }
        return skipped
    }

    /**
     * Unpacks [input] into a new folder inside [parent], named after [name], and returns it. Nothing
     * that already exists is touched. Throws, leaving no folder behind, when the archive is empty or
     * unsafe or the phone runs short of space.
     */
    fun import(
        input: InputStream,
        parent: File,
        name: String,
        checkActive: () -> Unit = {},
        minFreeBytes: Long = MIN_FREE_BYTES,
    ): File {
        val target = newFolder(parent, name)
        return runCatching {
            if (unpack(input, target, checkActive, minFreeBytes) == 0) throw IOException("Not a ZIP file, or an empty one")
            target
        }.onFailure { target.deleteRecursively() }.getOrThrow()
    }

    /** Writes the entries of [input] into [target] and returns how many there were. */
    private fun unpack(
        input: InputStream,
        target: File,
        checkActive: () -> Unit,
        minFreeBytes: Long,
    ): Int {
        var entries = 0
        ZipInputStream(input.buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                checkActive()
                val file = entryFile(target, entry.name, entry.isDirectory)
                when {
                    file == null -> Unit
                    entry.isDirectory -> makeDirectory(file, target, minFreeBytes)
                    else -> writeFile(zip, file, checkActive, minFreeBytes)
                }
                entries++
                entry = zip.nextEntry
            }
        }
        return entries
    }

    /** A ZIP of nothing but folders still takes space, so folders are held to the same reserve. */
    private fun makeDirectory(
        file: File,
        target: File,
        minFreeBytes: Long,
    ) {
        if (target.usableSpace < minFreeBytes) throw IOException("Not enough space")
        if (!file.mkdirs() && !file.isDirectory) throw IOException("Cannot create ${file.name}")
    }

    private fun writeFile(
        input: InputStream,
        file: File,
        checkActive: () -> Unit,
        minFreeBytes: Long,
    ) {
        val folder = requireNotNull(file.parentFile)
        folder.mkdirs()
        file.outputStream().use { output ->
            copy(input, output, Long.MAX_VALUE) {
                checkActive()
                if (folder.usableSpace < minFreeBytes) throw IOException("Not enough space")
            }
        }
    }

    private fun newFolder(
        parent: File,
        name: String,
    ): File {
        val base =
            name
                .substringAfterLast('/')
                .removeSuffix(".zip")
                .trim()
                .trim('.')
                .ifEmpty { "imported" }
        val folder =
            generateSequence(1) { it + 1 }
                .map { File(parent, if (it == 1) base else "$base-$it") }
                .first { !Files.exists(it.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) }
        if (!folder.mkdir()) throw IOException("Cannot create a folder here")
        return folder
    }

    /**
     * Where entry [name] goes inside [target], or null for an entry that names the archive's own
     * root folder, such as `./`, which there is nothing to do for.
     */
    private fun entryFile(
        target: File,
        name: String,
        isDirectory: Boolean,
    ): File? {
        val parts = name.split('/').filter { it.isNotEmpty() && it != "." }
        if (name.startsWith("/") || ".." in parts) throw IOException("Unsafe entry: $name")
        if (parts.isEmpty()) {
            if (isDirectory) return null
            throw IOException("Unsafe entry: $name")
        }
        return File(target, parts.joinToString("/"))
    }

    private fun entryName(
        root: Path,
        path: Path,
    ): String = root.relativize(path).joinToString("/") { it.toString() }

    private inline fun copy(
        input: InputStream,
        output: OutputStream,
        limit: Long,
        onChunk: () -> Unit,
    ) {
        val buffer = ByteArray(BUFFER_BYTES)
        var remaining = limit
        while (remaining > 0) {
            onChunk()
            val read = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (read < 0) return
            output.write(buffer, 0, read)
            remaining -= read
        }
    }
}
