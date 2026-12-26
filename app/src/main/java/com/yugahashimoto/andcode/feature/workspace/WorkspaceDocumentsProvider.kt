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
 * home folder (#893), so files and backups can be reached without the app, and next to it the
 * agents' skill and plugin folders (#905). Only the system can bind a documents provider, and the
 * user picks every file it hands out.
 */
class WorkspaceDocumentsProvider : DocumentsProvider() {
    private val workspace: WorkspaceDocumentTree by lazy {
        WorkspaceDocumentTree(File(requireNotNull(context).filesDir, "runtime/workspace"))
    }

    private val agentFolders: AgentFolders by lazy {
        AgentFolders(File(requireNotNull(context).filesDir, "runtime/environment/rootfs"))
    }

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(projection ?: ROOT_COLUMNS)
        val context = requireNotNull(context)
        if (workspace.exists) {
            addRoot(cursor, WorkspaceDocumentTree.ROOT_ID, context.getString(R.string.workspace_documents_summary))
        }
        if (agentFolders.exists) {
            addRoot(cursor, AgentFolders.ROOT_ID, context.getString(R.string.agent_folders_summary))
        }
        return cursor
    }

    override fun queryDocument(
        documentId: String,
        projection: Array<out String>?,
    ): Cursor {
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        if (documentId == AgentFolders.ROOT_ID) {
            addAgentFoldersRow(cursor)
        } else {
            val (tree, label) = treeFor(documentId)
            addRow(cursor, tree, existing(tree, documentId), label)
        }
        return cursor
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        if (parentDocumentId == AgentFolders.ROOT_ID) {
            agentFolders.entries().forEach { entry ->
                val (tree, label) = treeFor(agentFolders.idOf(entry))
                addRow(cursor, tree, existing(tree, tree.rootId), label)
            }
        } else {
            val (tree, _) = treeFor(parentDocumentId)
            tree.children(existing(tree, parentDocumentId)).forEach { addRow(cursor, tree, it, null) }
        }
        cursor.setNotificationUri(requireNotNull(context).contentResolver, childrenUri(parentDocumentId))
        return cursor
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        val (tree, _) = treeFor(documentId)
        val file = existing(tree, documentId)
        if (file.isDirectory) throw FileNotFoundException(documentId)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }

    override fun createDocument(
        parentDocumentId: String,
        mimeType: String,
        displayName: String,
    ): String {
        val (tree, _) = treeFor(parentDocumentId)
        val parent = existing(tree, parentDocumentId)
        if (!parent.isDirectory) throw FileNotFoundException(parentDocumentId)
        val file = tree.newChild(parent, displayName)
        val created =
            try {
                if (mimeType == Document.MIME_TYPE_DIR) file.mkdir() else file.createNewFile()
            } catch (e: java.io.IOException) {
                throw FileNotFoundException("$displayName: ${e.message}")
            }
        if (!created) throw FileNotFoundException(displayName)
        notifyChildrenChanged(tree, parent)
        return tree.documentIdFor(file)
    }

    override fun deleteDocument(documentId: String) {
        val (tree, _) = treeFor(documentId)
        if (documentId == tree.rootId) throw FileNotFoundException(documentId)
        val file = existing(tree, documentId)
        if (tree.documentIdFor(file) == tree.rootId) throw FileNotFoundException(documentId)
        try {
            tree.delete(file)
        } catch (e: java.io.IOException) {
            throw FileNotFoundException("$documentId: ${e.message}")
        }
        revokeDocumentPermission(documentId)
        file.parentFile?.let { notifyChildrenChanged(tree, it) }
    }

    override fun renameDocument(
        documentId: String,
        displayName: String,
    ): String {
        val (tree, _) = treeFor(documentId)
        if (documentId == tree.rootId) throw FileNotFoundException(documentId)
        val file = existing(tree, documentId)
        if (tree.documentIdFor(file) == tree.rootId) throw FileNotFoundException(documentId)
        val parent = requireNotNull(file.parentFile)
        val target = tree.newChild(parent, displayName)
        if (!file.renameTo(target)) throw FileNotFoundException(displayName)
        revokeDocumentPermission(documentId)
        notifyChildrenChanged(tree, parent)
        return tree.documentIdFor(target)
    }

    override fun isChildDocument(
        parentDocumentId: String,
        documentId: String,
    ): Boolean {
        if (parentDocumentId == AgentFolders.ROOT_ID) return agentFolders.treeFor(documentId) != null
        val parentTree = runCatching { treeFor(parentDocumentId).first }.getOrNull() ?: return false
        return documentId.startsWith(parentTree.rootId) && parentTree.isChild(parentDocumentId, documentId)
    }

    override fun getDocumentType(documentId: String): String {
        if (documentId == AgentFolders.ROOT_ID) return Document.MIME_TYPE_DIR
        val (tree, _) = treeFor(documentId)
        return mimeTypeOf(existing(tree, documentId))
    }

    /** The tree that holds [documentId], with the name its own folder is shown under. */
    private fun treeFor(documentId: String): Pair<WorkspaceDocumentTree, String> {
        val context = requireNotNull(context)
        if (documentId.startsWith(WorkspaceDocumentTree.ROOT_ID)) return workspace to context.getString(R.string.app_name)
        val (entry, tree) = agentFolders.treeFor(documentId) ?: throw FileNotFoundException(documentId)
        return tree to context.getString(labelOf(entry.kind), entry.agent)
    }

    /** The file behind [documentId]; one an agent deleted is reported missing rather than as empty. */
    private fun existing(
        tree: WorkspaceDocumentTree,
        documentId: String,
    ): File {
        val file = tree.fileFor(documentId)
        if (!file.exists()) throw FileNotFoundException(documentId)
        return file
    }

    private fun childrenUri(parentDocumentId: String) =
        DocumentsContract.buildChildDocumentsUri(authority(requireNotNull(context)), parentDocumentId)

    private fun notifyChildrenChanged(
        tree: WorkspaceDocumentTree,
        parent: File,
    ) {
        val parentId = runCatching { tree.documentIdFor(parent) }.getOrNull() ?: return
        requireNotNull(context).contentResolver.notifyChange(childrenUri(parentId), null)
    }

    private fun addRoot(
        cursor: MatrixCursor,
        rootId: String,
        summary: String,
    ) {
        cursor.newRow().apply {
            add(Root.COLUMN_ROOT_ID, rootId)
            add(Root.COLUMN_DOCUMENT_ID, rootId)
            add(Root.COLUMN_TITLE, requireNotNull(context).getString(R.string.app_name))
            add(Root.COLUMN_SUMMARY, summary)
            // The agents' listing takes no files itself, but a save picker hides a root without this flag.
            add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD)
            add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
            add(Root.COLUMN_AVAILABLE_BYTES, requireNotNull(context).filesDir.freeSpace)
            add(Root.COLUMN_MIME_TYPES, "*/*")
        }
    }

    /** The folder that lists the agents' folders; it is not a real folder, so nothing goes in it directly. */
    private fun addAgentFoldersRow(cursor: MatrixCursor) {
        cursor.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, AgentFolders.ROOT_ID)
            add(Document.COLUMN_DISPLAY_NAME, requireNotNull(context).getString(R.string.agent_folders_summary))
            add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
            add(Document.COLUMN_SIZE, null)
            add(Document.COLUMN_LAST_MODIFIED, null)
            add(Document.COLUMN_FLAGS, 0)
        }
    }

    /** One row; a tree's own folder is shown as [rootLabel] and can be neither deleted nor renamed. */
    private fun addRow(
        cursor: MatrixCursor,
        tree: WorkspaceDocumentTree,
        file: File,
        rootLabel: String?,
    ) {
        val writable = file.canWrite()
        var flags = 0
        if (file.isDirectory) {
            if (writable) flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
        } else if (writable) {
            flags = flags or Document.FLAG_SUPPORTS_WRITE
        }
        val id = tree.documentIdFor(file)
        val isRoot = id == tree.rootId
        if (writable && !isRoot) flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        cursor.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, id)
            add(Document.COLUMN_DISPLAY_NAME, if (isRoot && rootLabel != null) rootLabel else file.name)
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
        private fun labelOf(kind: AgentFolders.Kind): Int =
            when (kind) {
                AgentFolders.Kind.SKILLS -> R.string.agent_folder_skills
                AgentFolders.Kind.PLUGINS -> R.string.agent_folder_plugins
                AgentFolders.Kind.COMMANDS -> R.string.agent_folder_commands
                AgentFolders.Kind.AGENTS -> R.string.agent_folder_agents
            }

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
