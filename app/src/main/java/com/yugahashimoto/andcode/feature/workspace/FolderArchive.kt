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
                            if (attributes.isRegularFile) {
                                try {
                                    Files.newInputStream(file)
                                } catch (error: IOException) {
                                    null
                                }
                            } else {
                                null
                            }
                        if (input == null) {
                            skipped++
                        } else {
                            input.use {
                                zip.putNextEntry(ZipEntry(entryName(root, file)))
                                copy(it, zip, checkActive)
                                zip.closeEntry()
                            }
                        }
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
        try {
            var entries = 0
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    checkActive()
                    val entry = zip.nextEntry ?: break
                    val file = entryFile(target, entry.name)
                    if (entry.isDirectory) {
                        file.mkdirs()
                    } else {
                        file.parentFile?.mkdirs()
                        file.outputStream().use { out ->
                            copy(zip, out) {
                                checkActive()
                                if (target.usableSpace < minFreeBytes) throw IOException("Not enough space")
                            }
                        }
                    }
                    entries++
                }
            }
            if (entries == 0) throw IOException("Not a ZIP file, or an empty one")
            return target
        } catch (error: Throwable) {
            target.deleteRecursively()
            throw error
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

    private fun entryFile(
        target: File,
        name: String,
    ): File {
        val parts = name.split('/').filter { it.isNotEmpty() && it != "." }
        if (name.startsWith("/") || parts.isEmpty() || ".." in parts) throw IOException("Unsafe entry: $name")
        return File(target, parts.joinToString("/"))
    }

    private fun entryName(
        root: Path,
        path: Path,
    ): String = root.relativize(path).joinToString("/") { it.toString() }

    private inline fun copy(
        input: InputStream,
        output: OutputStream,
        onChunk: () -> Unit,
    ) {
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            onChunk()
            val read = input.read(buffer)
            if (read < 0) return
            output.write(buffer, 0, read)
        }
    }
}
