package com.yugahashimoto.andcode.runtime.local

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.util.UUID

/**
 * Imports a SAF document tree into the local runtime workspace directory so
 * PRoot/OpenCode can access files as plain paths under /workspace.
 */
class SafWorkspaceImporter(
    private val context: Context,
    private val runtimeDirectory: File = File(context.filesDir, "runtime"),
) {
    fun importTree(treeUri: Uri): File {
        val source =
            DocumentFile.fromTreeUri(context, treeUri)
                ?: error("Unable to open selected folder")
        require(source.isDirectory) { "Selected document is not a folder" }
        val name =
            source.name?.replace(Regex("[^A-Za-z0-9._-]"), "_")
                ?.takeIf { it.isNotBlank() && it != "." && it != ".." }
                ?: "imported"
        val workspace = File(runtimeDirectory, "workspace")
        check(workspace.isDirectory || workspace.mkdirs()) { "Unable to create workspace directory" }
        var destination = File(workspace, name)
        while (!destination.mkdir()) {
            check(destination.exists()) { "Unable to create import directory" }
            destination = File(workspace, "$name-${UUID.randomUUID()}")
        }
        return try {
            copyDocument(source, destination)
            destination
        } catch (error: Exception) {
            destination.deleteRecursively()
            throw error
        }
    }

    private fun copyDocument(
        source: DocumentFile,
        destination: File,
    ) {
        when {
            source.isDirectory -> {
                check(destination.isDirectory || destination.mkdirs()) { "Unable to create imported directory" }
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(source.uri, DocumentsContract.getDocumentId(source.uri))
                val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val cursor =
                    context.contentResolver.query(childrenUri, columns, null, null, null)
                        ?: error("Unable to list selected folder")
                cursor.use {
                    val idColumn = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    while (it.moveToNext()) {
                        val id = it.getString(idColumn) ?: error("Document has no ID")
                        val uri = DocumentsContract.buildDocumentUriUsingTree(source.uri, id)
                        val child = DocumentFile.fromSingleUri(context, uri) ?: error("Unable to open selected document")
                        val childName = child.name ?: error("Document has no name")
                        require(childName != "." && childName != ".." && '/' !in childName && '\\' !in childName) {
                            "Invalid document name"
                        }
                        val childDest = File(destination, childName)
                        require(!childDest.exists()) { "Duplicate document name" }
                        copyDocument(child, childDest)
                    }
                }
            }
            source.isFile -> copyFile(source, destination)
            else -> error("Unable to determine document type")
        }
    }

    private fun copyFile(
        source: DocumentFile,
        destination: File,
    ) {
        destination.parentFile?.mkdirs()
        context.contentResolver.openInputStream(source.uri)?.use { input ->
            destination.outputStream().use { output -> input.copyTo(output) }
        } ?: error("Unable to read ${source.uri}")
    }
}
