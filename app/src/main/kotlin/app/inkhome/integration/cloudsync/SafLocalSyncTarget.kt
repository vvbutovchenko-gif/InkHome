package app.inkhome.integration.cloudsync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document as Doc
import java.io.IOException
import java.io.OutputStream

/**
 * Android SAF (Storage Access Framework) one-way destination target.
 *
 * Strictly additive: only creates subfolders and writes downloaded book files;
 * never deletes user files. Cleans up a freshly created empty/partial document
 * only if the download stream fails mid-transfer.
 */
class SafLocalSyncTarget(context: Context) : LocalSyncTarget {
    private val resolver = context.applicationContext.contentResolver

    override fun hasWriteAccess(treeUri: String): Boolean {
        val parsed = try {
            Uri.parse(treeUri)
        } catch (_: RuntimeException) {
            return false
        }
        if (!DocumentsContract.isTreeUri(parsed)) return false
        return try {
            resolver.persistedUriPermissions.any { perm ->
                perm.uri == parsed && perm.isReadPermission && perm.isWritePermission
            }
        } catch (_: RuntimeException) {
            false
        }
    }

    override fun listFiles(treeUri: String, relativeDir: List<String>): List<LocalFileEntry> {
        val tree = Uri.parse(treeUri)
        val dirDocId = findDirectoryId(tree, relativeDir, createMissing = false) ?: return emptyList()
        return queryChildren(tree, dirDocId)
            .filter { !it.isDir }
            .map { LocalFileEntry(name = it.name, size = it.size, documentId = it.documentId) }
    }

    override fun writeFile(
        treeUri: String,
        relativeDir: List<String>,
        fileName: String,
        mimeType: String,
        writer: (OutputStream) -> Long
    ): Boolean {
        val cleanName = CloudInputParser.sanitizeSegment(fileName) ?: return false
        val tree = Uri.parse(treeUri)
        val dirDocId = findDirectoryId(tree, relativeDir, createMissing = true) ?: return false
        val existing = queryChildren(tree, dirDocId).firstOrNull {
            !it.isDir && it.name.equals(cleanName, ignoreCase = true)
        }

        val targetUri: Uri
        val createdNew: Boolean
        if (existing != null) {
            targetUri = DocumentsContract.buildDocumentUriUsingTree(tree, existing.documentId)
            createdNew = false
        } else {
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, dirDocId)
            targetUri = DocumentsContract.createDocument(resolver, parentUri, mimeType, cleanName)
                ?: return false
            createdNew = true
        }

        try {
            val out = resolver.openOutputStream(targetUri, "wt")
                ?: throw IOException("Не удалось открыть файл для записи")
            out.use { stream ->
                writer(stream)
            }
            return true
        } catch (e: Exception) {
            if (createdNew) {
                runCatching { DocumentsContract.deleteDocument(resolver, targetUri) }
            }
            if (e is CloudCancelledException) throw e
            return false
        }
    }

    private fun findDirectoryId(tree: Uri, segments: List<String>, createMissing: Boolean): String? {
        var currentId = try {
            DocumentsContract.getTreeDocumentId(tree)
        } catch (_: RuntimeException) {
            return null
        }
        for (raw in segments) {
            val segment = CloudInputParser.sanitizeSegment(raw) ?: return null
            val match = queryChildren(tree, currentId).firstOrNull {
                it.isDir && it.name.equals(segment, ignoreCase = true)
            }
            if (match != null) {
                currentId = match.documentId
            } else if (createMissing) {
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, currentId)
                val created = DocumentsContract.createDocument(resolver, parentUri, Doc.MIME_TYPE_DIR, segment)
                    ?: return null
                currentId = DocumentsContract.getDocumentId(created)
            } else {
                return null
            }
        }
        return currentId
    }

    private fun queryChildren(tree: Uri, parentDocId: String): List<SafChild> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId)
        val projection = arrayOf(
            Doc.COLUMN_DOCUMENT_ID,
            Doc.COLUMN_DISPLAY_NAME,
            Doc.COLUMN_MIME_TYPE,
            Doc.COLUMN_SIZE
        )
        val out = ArrayList<SafChild>()
        resolver.query(childrenUri, projection, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val docId = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2).orEmpty()
                val size = if (c.isNull(3)) -1L else c.getLong(3)
                out += SafChild(
                    documentId = docId,
                    name = name,
                    isDir = mime == Doc.MIME_TYPE_DIR,
                    size = size
                )
            }
        }
        return out
    }

    private data class SafChild(
        val documentId: String,
        val name: String,
        val isDir: Boolean,
        val size: Long
    )
}
