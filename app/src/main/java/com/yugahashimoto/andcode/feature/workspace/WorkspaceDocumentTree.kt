package com.yugahashimoto.andcode.feature.workspace

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Maps document ids to files under one folder for [WorkspaceDocumentsProvider]: the workspace
 * (#893), or one of the agents' skill and plugin folders (#905).
 *
 * A document id is [rootId] followed by the path relative to [root], so a folder that happens to
 * be called like the root cannot be mistaken for it. Only these folders are offered: the rest of
 * the Linux environment holds the agents' sign-in files. A link inside a folder may point anywhere
 * in that environment, so every file is resolved to its real path and refused when that path leaves
 * the folder.
 */
internal class WorkspaceDocumentTree(
    private val root: File,
    val rootId: String = ROOT_ID,
) {
    private val realRoot: File get() = root.canonicalFile

    val exists: Boolean get() = root.isDirectory

    /** The file behind [documentId], or [FileNotFoundException] when it is outside the folder. */
    fun fileFor(documentId: String): File {
        val relative = documentId.removePrefix(rootId)
        val climbs = relative.startsWith("/") || relative.split('/').any { it == ".." || it == "." }
        val file = if (relative.isEmpty()) realRoot else File(realRoot, relative)
        if (!documentId.startsWith(rootId) || climbs || !isInside(file)) throw FileNotFoundException(documentId)
        return file
    }

    /**
     * The id of [file], which must be inside the folder. The path is not resolved, so a link
     * keeps its own id and deleting it removes the link rather than what it points to. Only when
     * the path reaches the folder through a link above it is that part resolved, so the ids below a
     * link inside the folder stay the ones its listing gave out.
     */
    fun documentIdFor(file: File): String {
        val base = realRoot.path
        val normalized = file.absoluteFile.toPath().normalize().toFile()
        val path =
            if (normalized.path == base || normalized.path.startsWith("$base/")) {
                normalized.path
            } else {
                runCatching {
                    normalized.parentFile?.canonicalFile?.let { parent ->
                        File(parent, normalized.name).path
                    } ?: normalized.path
                }.getOrElse { throw FileNotFoundException(file.path) }
            }
        return when {
            path == base -> rootId
            path.startsWith("$base/") -> rootId + path.removePrefix("$base/")
            else -> throw FileNotFoundException(file.path)
        }
    }

    /** The children of [directory] whose real path stays in the folder. */
    fun children(directory: File): List<File> = directory.listFiles().orEmpty().filter(::isInside).sortedBy { it.name.lowercase() }

    /** True when [child] is [parent] itself or lies below it. */
    fun isChild(
        parentId: String,
        childId: String,
    ): Boolean {
        val parent = runCatching { fileFor(parentId).canonicalPath }.getOrNull() ?: return false
        val child = runCatching { fileFor(childId).canonicalPath }.getOrNull() ?: return false
        return child == parent || child.startsWith("$parent/")
    }

    /** A new file or folder named [displayName] in [parent], numbered when the name is taken. */
    fun newChild(
        parent: File,
        displayName: String,
    ): File {
        val name = displayName.replace('/', '_').trim().ifEmpty { "untitled" }
        if (name == "." || name == "..") throw FileNotFoundException(displayName)
        var candidate = File(parent, name)
        var copy = 1
        while (candidate.exists()) {
            val dot = name.lastIndexOf('.')
            val stem = if (dot > 0) name.substring(0, dot) else name
            val extension = if (dot > 0) name.substring(dot) else ""
            candidate = File(parent, "$stem ($copy)$extension")
            copy++
        }
        return candidate
    }

    /**
     * Deletes [file], and a folder with everything in it. Links are removed themselves and never
     * followed, so a link to a folder elsewhere does not empty that folder.
     */
    fun delete(file: File) {
        Files.walkFileTree(
            file.toPath(),
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(
                    path: Path,
                    attributes: BasicFileAttributes,
                ): FileVisitResult {
                    Files.delete(path)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(
                    directory: Path,
                    error: IOException?,
                ): FileVisitResult {
                    if (error != null) throw error
                    Files.delete(directory)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private fun isInside(file: File): Boolean {
        val base = realRoot.path
        val path = runCatching { file.canonicalPath }.getOrNull() ?: return false
        return path == base || path.startsWith("$base/")
    }

    companion object {
        const val ROOT_ID = "workspace:"
    }
}
