package com.yugahashimoto.andcode.feature.workspace

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import com.yugahashimoto.andcode.R
import java.io.File
import java.io.FileNotFoundException

/**
 * Shows the workspace folder in Android's file picker and file managers, as Termux does for its
 * home folder (#893), so files and backups can be reached without the app. Only the system can bind
 * a documents provider, and the user picks every file it hands out.
 */
class WorkspaceDocumentsProvider : DocumentsProvider() {
    private val tree: WorkspaceDocumentTree by lazy {
        WorkspaceDocumentTree(File(requireNotNull(context).filesDir, "runtime/workspace"))
    }

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(projection ?: ROOT_COLUMNS)
        if (!tree.exists) return cursor
        val context = requireNotNull(context)
        cursor.newRow().apply {
            add(Root.COLUMN_ROOT_ID, WorkspaceDocumentTree.ROOT_ID)
            add(Root.COLUMN_DOCUMENT_ID, WorkspaceDocumentTree.ROOT_ID)
            add(Root.COLUMN_TITLE, context.getString(R.string.app_name))
            add(Root.COLUMN_SUMMARY, context.getString(R.string.workspace_documents_summary))
            add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD)
            add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
            add(Root.COLUMN_AVAILABLE_BYTES, tree.fileFor(WorkspaceDocumentTree.ROOT_ID).freeSpace)
            add(Root.COLUMN_MIME_TYPES, "*/*")
        }
        return cursor
    }

    override fun queryDocument(
        documentId: String,
        projection: Array<out String>?,
    ): Cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS).also { addRow(it, existing(documentId)) }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        tree.children(existing(parentDocumentId)).forEach { addRow(cursor, it) }
        cursor.setNotificationUri(requireNotNull(context).contentResolver, childrenUri(parentDocumentId))
        return cursor
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        val file = existing(documentId)
        if (file.isDirectory) throw FileNotFoundException(documentId)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }

    override fun createDocument(
        parentDocumentId: String,
        mimeType: String,
        displayName: String,
    ): String {
        val parent = existing(parentDocumentId)
        if (!parent.isDirectory) throw FileNotFoundException(parentDocumentId)
        val file = tree.newChild(parent, displayName)
        val created = if (mimeType == Document.MIME_TYPE_DIR) file.mkdir() else file.createNewFile()
        if (!created) throw FileNotFoundException(displayName)
        notifyChildrenChanged(parent)
        return tree.documentIdFor(file)
    }

    override fun deleteDocument(documentId: String) {
        if (documentId == WorkspaceDocumentTree.ROOT_ID) throw FileNotFoundException(documentId)
        val file = existing(documentId)
        try {
            tree.delete(file)
        } catch (e: java.io.IOException) {
            throw FileNotFoundException("$documentId: ${e.message}")
        }
        revokeDocumentPermission(documentId)
        file.parentFile?.let(::notifyChildrenChanged)
    }

    override fun renameDocument(
        documentId: String,
        displayName: String,
    ): String {
        if (documentId == WorkspaceDocumentTree.ROOT_ID) throw FileNotFoundException(documentId)
        val file = existing(documentId)
        val parent = requireNotNull(file.parentFile)
        val target = tree.newChild(parent, displayName)
        if (!file.renameTo(target)) throw FileNotFoundException(displayName)
        revokeDocumentPermission(documentId)
        notifyChildrenChanged(parent)
        return tree.documentIdFor(target)
    }

    override fun isChildDocument(
        parentDocumentId: String,
        documentId: String,
    ): Boolean = tree.isChild(parentDocumentId, documentId)

    override fun getDocumentType(documentId: String): String = mimeTypeOf(existing(documentId))

    /** The file behind [documentId]; one an agent deleted is reported missing rather than as empty. */
    private fun existing(documentId: String): File {
        val file = tree.fileFor(documentId)
        if (!file.exists()) throw FileNotFoundException(documentId)
        return file
    }

    private fun childrenUri(parentDocumentId: String) =
        DocumentsContract.buildChildDocumentsUri(authority(requireNotNull(context)), parentDocumentId)

    private fun notifyChildrenChanged(parent: File) {
        val parentId = runCatching { tree.documentIdFor(parent) }.getOrNull() ?: return
        requireNotNull(context).contentResolver.notifyChange(childrenUri(parentId), null)
    }

    private fun addRow(
        cursor: MatrixCursor,
        file: File,
    ) {
        val writable = file.canWrite()
        var flags = 0
        if (file.isDirectory) {
            if (writable) flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
        } else if (writable) {
            flags = flags or Document.FLAG_SUPPORTS_WRITE
        }
        val isRoot = tree.documentIdFor(file) == WorkspaceDocumentTree.ROOT_ID
        if (writable && !isRoot) flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        cursor.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, tree.documentIdFor(file))
            add(Document.COLUMN_DISPLAY_NAME, if (isRoot) requireNotNull(context).getString(R.string.app_name) else file.name)
            add(Document.COLUMN_MIME_TYPE, mimeTypeOf(file))
            add(Document.COLUMN_SIZE, if (file.isDirectory) null else file.length())
            add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
            add(Document.COLUMN_FLAGS, flags)
        }
    }

    private fun mimeTypeOf(file: File): String {
        if (file.isDirectory) return Document.MIME_TYPE_DIR
        val extension = file.name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }

    companion object {
        /** The provider's authority, as the manifest declares it. */
        fun authority(context: android.content.Context): String = "${context.packageName}.workspace.documents"

        private val ROOT_COLUMNS =
            arrayOf(
                Root.COLUMN_ROOT_ID,
                Root.COLUMN_DOCUMENT_ID,
                Root.COLUMN_TITLE,
                Root.COLUMN_SUMMARY,
                Root.COLUMN_FLAGS,
                Root.COLUMN_ICON,
                Root.COLUMN_AVAILABLE_BYTES,
                Root.COLUMN_MIME_TYPES,
            )
        private val DOCUMENT_COLUMNS =
            arrayOf(
                Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE,
                Document.COLUMN_SIZE,
                Document.COLUMN_LAST_MODIFIED,
                Document.COLUMN_FLAGS,
            )
    }
}
