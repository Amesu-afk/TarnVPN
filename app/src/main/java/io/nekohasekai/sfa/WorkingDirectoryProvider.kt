package io.nekohasekai.sfa

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import java.io.File

class WorkingDirectoryProvider : DocumentsProvider() {

    companion object {
        private const val ROOT_ID = "working_directory"
        private const val ROOT_DOC_ID = "root"

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_FLAGS,
            DocumentsContract.Root.COLUMN_ICON,
            DocumentsContract.Root.COLUMN_TITLE,
            DocumentsContract.Root.COLUMN_SUMMARY,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS,
            DocumentsContract.Document.COLUMN_SIZE,
        )

        private val SENSITIVE_NAMES = setOf(
            "cache.db",
            "configuration.json",
            "crash_reports",
            "oom_reports",
            "oom_draft",
        )
    }

    private val baseDir: File
        get() = context!!.getExternalFilesDir(null)!!

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        result.newRow().apply {
            add(DocumentsContract.Root.COLUMN_ROOT_ID, ROOT_ID)
            add(
                DocumentsContract.Root.COLUMN_FLAGS,
                DocumentsContract.Root.FLAG_SUPPORTS_CREATE or
                    DocumentsContract.Root.FLAG_SUPPORTS_IS_CHILD,
            )
            add(DocumentsContract.Root.COLUMN_ICON, R.mipmap.ic_launcher)
            add(DocumentsContract.Root.COLUMN_TITLE, context!!.getString(R.string.app_name))
            add(DocumentsContract.Root.COLUMN_SUMMARY, context!!.getString(R.string.working_directory))
            add(DocumentsContract.Root.COLUMN_DOCUMENT_ID, ROOT_DOC_ID)
        }
        return result
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val file = getFileForDocId(documentId)
        includeFile(result, documentId, file)
        return result
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val parent = getFileForDocId(parentDocumentId)
        parent.listFiles()?.forEach { file ->
            if (file.name in SENSITIVE_NAMES || file.name.startsWith("CrashReport-")) return@forEach
            val documentId = getDocIdForFile(file)
            if (isSensitiveDocumentId(documentId)) return@forEach
            includeFile(result, documentId, file)
        }
        return result
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val file = getFileForDocId(documentId)
        val accessMode = ParcelFileDescriptor.parseMode(mode)
        return ParcelFileDescriptor.open(file, accessMode)
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        validateDisplayName(displayName)
        val parent = getFileForDocId(parentDocumentId)
        val file = File(parent, displayName)
        if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
            file.mkdirs()
        } else {
            file.createNewFile()
        }
        val documentId = getDocIdForFile(file)
        if (isSensitiveDocumentId(documentId)) {
            file.delete()
            throw SecurityException("Reserved document name")
        }
        return documentId
    }

    override fun deleteDocument(documentId: String) {
        if (documentId == ROOT_DOC_ID) throw SecurityException("Working directory root cannot be deleted")
        val file = getLogicalFileForDocId(documentId)
        if (file.canonicalFile != file.absoluteFile) {
            throw SecurityException("Symbolic links cannot be deleted")
        }
        if (file.isDirectory) {
            file.deleteRecursively()
        } else {
            file.delete()
        }
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        if (documentId == ROOT_DOC_ID) throw SecurityException("Working directory root cannot be renamed")
        validateDisplayName(displayName)
        val file = getLogicalFileForDocId(documentId)
        if (file.canonicalFile != file.absoluteFile) {
            throw SecurityException("Symbolic links cannot be renamed")
        }
        val newFile = File(file.parentFile, displayName)
        val base = baseDir.canonicalFile
        val canonicalTarget = newFile.canonicalFile
        if (canonicalTarget != base && !canonicalTarget.path.startsWith(base.path + File.separator)) {
            throw SecurityException("Document escapes working directory")
        }
        if (!file.renameTo(newFile)) throw IllegalStateException("Rename failed")
        val renamedId = getDocIdForFile(newFile)
        if (isSensitiveDocumentId(renamedId)) {
            newFile.renameTo(file)
            throw SecurityException("Reserved document name")
        }
        return renamedId
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val parent = getFileForDocId(parentDocumentId)
        val child = getFileForDocId(documentId)
        return child == parent || child.path.startsWith(parent.path + File.separator)
    }

    private fun getFileForDocId(documentId: String): File = getLogicalFileForDocId(documentId).canonicalFile

    private fun getLogicalFileForDocId(documentId: String): File {
        if (documentId == ROOT_DOC_ID) return baseDir.canonicalFile
        validateDocumentId(documentId)
        val base = baseDir.canonicalFile
        val logical = File(base, documentId)
        val candidate = logical.canonicalFile
        if (candidate != base && !candidate.path.startsWith(base.path + File.separator)) {
            throw SecurityException("Document escapes working directory")
        }
        val relative = candidate.relativeTo(base).path.replace(File.separatorChar, '/')
        if (isSensitiveDocumentId(documentId) || isSensitiveDocumentId(relative)) {
            throw SecurityException("Reserved document")
        }
        return logical
    }

    private fun validateDocumentId(documentId: String) {
        if (documentId.isBlank() || documentId.startsWith("/") || documentId.startsWith("\\")) {
            throw SecurityException("Invalid document id")
        }
        if (documentId.split('/', '\\').any { it == ".." || it == "." }) {
            throw SecurityException("Invalid document id")
        }
    }

    private fun validateDisplayName(displayName: String) {
        if (displayName.isBlank() || displayName == "." || displayName == ".." ||
            displayName.contains('/') || displayName.contains('\\') || displayName in SENSITIVE_NAMES ||
            displayName.startsWith("CrashReport-")
        ) {
            throw SecurityException("Invalid document name")
        }
    }

    private fun isSensitiveDocumentId(documentId: String): Boolean {
        val first = documentId.substringBefore('/')
        return first in SENSITIVE_NAMES || first.startsWith("CrashReport-")
    }

    private fun getDocIdForFile(file: File): String {
        val path = file.absolutePath
        val basePath = baseDir.absolutePath
        return if (path == basePath) {
            ROOT_DOC_ID
        } else {
            path.removePrefix("$basePath/")
        }
    }

    private fun includeFile(result: MatrixCursor, documentId: String, file: File) {
        var flags = 0
        if (file.isDirectory) {
            flags = flags or DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE
        } else {
            flags = flags or DocumentsContract.Document.FLAG_SUPPORTS_WRITE
        }

        if (file.parentFile?.canWrite() == true) {
            flags = flags or DocumentsContract.Document.FLAG_SUPPORTS_DELETE
            flags = flags or DocumentsContract.Document.FLAG_SUPPORTS_RENAME
        }

        val mimeType = if (file.isDirectory) {
            DocumentsContract.Document.MIME_TYPE_DIR
        } else {
            getMimeType(file)
        }

        result.newRow().apply {
            add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, documentId)
            add(DocumentsContract.Document.COLUMN_MIME_TYPE, mimeType)
            add(DocumentsContract.Document.COLUMN_DISPLAY_NAME, file.name)
            add(DocumentsContract.Document.COLUMN_LAST_MODIFIED, file.lastModified())
            add(DocumentsContract.Document.COLUMN_FLAGS, flags)
            add(DocumentsContract.Document.COLUMN_SIZE, file.length())
        }
    }

    private fun getMimeType(file: File): String {
        val extension = file.extension.lowercase()
        if (extension.isNotEmpty()) {
            val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            if (mimeType != null) {
                return mimeType
            }
        }
        return "application/octet-stream"
    }
}
