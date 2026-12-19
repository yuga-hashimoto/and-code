package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Removes old attachment copies from the on-device workspace (issue #801).
 *
 * Every attachment sent to a local agent is copied into `.andcode-attachments` inside the chat's
 * project folder at the moment it is picked, before the chat may even have a session. Only
 * Antigravity files them per session and removes them with the chat, so for OpenCode, Claude Code
 * and Codex they piled up for good. Files older than [MAX_AGE_MS] have long been read by the agent
 * that was sent them, so they are deleted; empty folders left behind go too.
 *
 * Symbolic links are never followed, so nothing outside an attachment folder can be touched.
 */
internal object StaleAttachmentPruner {
    const val MAX_AGE_MS: Long = 30L * 24 * 60 * 60 * 1000

    /** How deep below the workspace root a project folder holding attachments is looked for. */
    private const val SEARCH_DEPTH = 5
    private val skippedDirectoryNames = setOf("node_modules", ".git")

    /** Deletes attachment files under [workspaceRoot] last modified before `nowMs - maxAgeMs`; returns how many. */
    fun prune(
        workspaceRoot: File,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = MAX_AGE_MS,
    ): Int {
        if (!workspaceRoot.isDirectory) return 0
        val cutoff = nowMs - maxAgeMs
        return attachmentDirectories(workspaceRoot.toPath()).sumOf { pruneDirectory(it, cutoff) }
    }

    private fun attachmentDirectories(root: Path): List<Path> {
        val found = mutableListOf<Path>()
        Files.walkFileTree(
            root,
            emptySet(),
            SEARCH_DEPTH,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    val name = dir.fileName?.toString()
                    return when {
                        dir != root && name == ATTACHMENT_DIRECTORY -> {
                            found.add(dir)
                            FileVisitResult.SKIP_SUBTREE
                        }
                        name in skippedDirectoryNames -> FileVisitResult.SKIP_SUBTREE
                        else -> FileVisitResult.CONTINUE
                    }
                }

                // A directory at the depth limit is reported here rather than entered.
                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (attrs.isDirectory && file.fileName?.toString() == ATTACHMENT_DIRECTORY) found.add(file)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ): FileVisitResult = FileVisitResult.CONTINUE
            },
        )
        return found
    }

    private fun pruneDirectory(
        attachmentDirectory: Path,
        cutoff: Long,
    ): Int {
        var deleted = 0
        Files.walkFileTree(
            attachmentDirectory,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (attrs.lastModifiedTime().toMillis() < cutoff && runCatching { Files.delete(file) }.isSuccess) {
                        deleted++
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(
                    dir: Path,
                    exc: IOException?,
                ): FileVisitResult {
                    if (dir != attachmentDirectory) {
                        runCatching { Files.newDirectoryStream(dir).use { if (!it.iterator().hasNext()) Files.delete(dir) } }
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ): FileVisitResult = FileVisitResult.CONTINUE
            },
        )
        return deleted
    }
}
