package app.inkhome.data.catalog

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document as Doc
import android.util.AtomicFile
import app.inkhome.contracts.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.coroutines.suspendCoroutine

internal object LibraryIO {
    private val worker = Executors.newSingleThreadExecutor()
    fun submit(task: () -> Unit) { worker.execute(task) }
    suspend fun <T> async(task: () -> T): T = suspendCoroutine { continuation ->
        submit { continuation.resumeWith(runCatching(task)) }
    }
}

private fun AtomicFile.replace(write: (java.io.FileOutputStream) -> Unit) {
    val stream = startWrite()
    try {
        write(stream)
        finishWrite(stream)
    } catch (e: Exception) {
        failWrite(stream)
        throw e
    }
}

private class CatalogStore(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "library-v1.json"))
    private val thumbs = File(context.cacheDir, "covers")
    fun read(): Shelf {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return Shelf(emptyMap(), emptyMap())
        val data = JSONObject(file.readFully().toString(Charsets.UTF_8))
        val records = data.getJSONArray("books")
        val entries = mutableMapOf<String, Entry>()
        for (i in 0 until records.length()) {
            val row = records.getJSONObject(i)
            fun optional(key: String) = if (row.isNull(key)) null else row.getString(key)
            val book = BookRef(row.getString("id"), row.getString("uri"), row.getString("name"),
                row.getString("mime"), row.getLong("added"), Access.valueOf(row.getString("access")),
                optional("title"), optional("author"), optional("cover"))
            entries[book.id] = Entry(book, row.getLong("size"), row.getLong("modified"),
                row.optLong("opened").takeIf { it > 0 }, row.optInt("progress", -1).takeIf { it in 0..100 })
        }
        val roots = data.getJSONObject("folders")
        val members = roots.keys().asSequence().associateWith { key ->
            val ids = roots.getJSONArray(key)
            (0 until ids.length()).mapTo(mutableSetOf()) { ids.getString(it) }
        }
        return Shelf(entries, members)
    }

    fun save(shelf: Shelf) {
        val records = JSONArray()
        for (row in shelf.entries.values) with(row.book) {
            records.put(JSONObject().put("id", id).put("uri", uri).put("name", fileName).put("mime", mime)
                .put("added", firstSeenAtMillis).put("access", access.name).put("title", title)
                .put("author", author).put("cover", coverUri).put("size", row.bytes)
                .put("modified", row.modified).put("opened", row.opened).put("progress", row.progress))
        }
        val roots = JSONObject()
        shelf.members.forEach { (key, ids) -> roots.put(key, JSONArray(ids.toList())) }
        val data = JSONObject().put("books", records).put("folders", roots)
        file.replace { it.write(data.toString().toByteArray()) }
    }

    fun thumbnail(id: String, data: ByteArray?): String? {
        val hash = MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") {
            (it.toInt() and 255).toString(16).padStart(2, '0')
        }
        val file = File(thumbs, "$hash.jpg")
        if (data == null) { file.delete(); return null }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, opts)
        if (opts.outWidth !in 1..16000 || opts.outHeight !in 1..16000) return null
        opts.inJustDecodeBounds = false
        opts.inSampleSize = 1
        while (opts.outWidth / opts.inSampleSize > 320 || opts.outHeight / opts.inSampleSize > 448) {
            opts.inSampleSize *= 2
        }
        opts.inPreferredConfig = Bitmap.Config.RGB_565
        val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size, opts) ?: return null
        try {
            thumbs.mkdirs()
            AtomicFile(file).replace { if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it)) throw IOException() }
            return Uri.fromFile(file).toString()
        } finally { bitmap.recycle() }
    }
}

private fun listFolder(resolver: ContentResolver, tree: Uri): List<Item> {
    val pending = ArrayDeque<String>()
    pending.add(DocumentsContract.getTreeDocumentId(tree))
    val visited = hashSetOf<String>()
    val out = ArrayList<Item>()
    val projection = arrayOf(Doc.COLUMN_DOCUMENT_ID, Doc.COLUMN_DISPLAY_NAME, Doc.COLUMN_MIME_TYPE,
        Doc.COLUMN_SIZE, Doc.COLUMN_LAST_MODIFIED)
    while (pending.isNotEmpty()) {
        val parent = pending.removeFirst()
        if (!visited.add(parent)) continue
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
        val rows = resolver.query(children, projection, null, null, null) ?: throw IOException("Storage unavailable")
        rows.use { c ->
            if (c.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                c.extras.containsKey(DocumentsContract.EXTRA_ERROR)) throw IOException("Incomplete folder")
            while (c.moveToNext()) {
                val key = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val type = c.getString(2).orEmpty()
                if (type == Doc.MIME_TYPE_DIR) {
                    pending.add(key)
                } else if (supported(name)) {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, key)
                    out += Item(tree.authority + ":" + key, uri.toString(), name, type,
                        if (c.isNull(3)) -1 else c.getLong(3), if (c.isNull(4)) 0 else c.getLong(4))
                }
            }
        }
    }
    return out
}

internal class LocalCatalog private constructor(context: Context) : Catalog {
    companion object {
        @Volatile private var instance: LocalCatalog? = null
        fun get(context: Context) = instance ?: synchronized(this) {
            instance ?: LocalCatalog(context.applicationContext).also { instance = it }
        }
    }
    private val resolver = context.contentResolver
    private val store = CatalogStore(context)
    private var current: Shelf? = null
    private fun shelf() = current ?: store.read().also { current = it }
    private fun persist(value: Shelf) { store.save(value); current = value }

    override suspend fun books(query: Query) = LibraryIO.async { rows().select(query).map { it.book } }
    override suspend fun refresh(): ActionResult = LibraryIO.async {
        try {
            val result = rescan()
            if (result.offline > 0) ActionResult.Failure("Недоступно папок: ${result.offline}")
            else ActionResult.Done
        } catch (_: Exception) { ActionResult.Failure("Ошибка проверки библиотеки") }
    }

    // Synchronous methods below are serialized by LibraryIO. No polling, network or wake locks.
    fun rows() = shelf().entries.values.filter { it.book.access != Access.MISSING }
    fun folders() = shelf().members.keys.toList()
    fun attach(uri: Uri) {
        require(DocumentsContract.isTreeUri(uri))
        val rwFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            resolver.takePersistableUriPermission(uri, rwFlags)
        } catch (_: SecurityException) {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val old = shelf()
        if (uri.toString() !in old.members) {
            persist(old.copy(members = old.members + (uri.toString() to emptySet())))
        }
    }

    /**
     * Deletes a single book document via Android SAF (`DocumentsContract.deleteDocument`)
     * and removes it from the local catalog immediately. Returns null on success or a
     * user-facing Russian error message on failure.
     */
    fun deleteBook(entry: Entry): String? {
        val docUri = Uri.parse(entry.book.uri)
        val deleted = try {
            DocumentsContract.deleteDocument(resolver, docUri)
        } catch (_: SecurityException) {
            return "Нет прав на удаление в этой папке. Откройте «Папки библиотеки» → «Вернуть доступ» и выберите папку заново."
        } catch (_: Exception) {
            return "Не удалось удалить файл книги с устройства"
        }
        if (!deleted) {
            return "Система не подтвердила удаление файла"
        }
        store.thumbnail(entry.book.id, null)
        val before = shelf()
        val nextEntries = before.entries - entry.book.id
        val nextMembers = before.members.mapValues { (_, ids) -> ids - entry.book.id }
        persist(Shelf(nextEntries, nextMembers))
        return null
    }
    fun detach(root: String) {
        persist(detachRoot(shelf(), root))
        try { resolver.releasePersistableUriPermission(Uri.parse(root), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        catch (_: SecurityException) { /* Already revoked. */ }
    }
    fun rescan(): Counts {
        val before = shelf()
        val indexer = Indexer(System.currentTimeMillis(), { item ->
            BookMetadata.read(item.name) {
                resolver.openInputStream(Uri.parse(item.uri)) ?: throw IOException()
            }
        }, store::thumbnail)
        val scan = scan(before, folders().sorted(), indexer, { listFolder(resolver, Uri.parse(it)) }) {
            it.book.coverUri?.let { uri -> File(Uri.parse(uri).path!!).isFile } ?: true
        }
        if (scan.shelf != before) persist(scan.shelf)
        return scan.counts
    }

    fun record(id: String, result: OpenResult) {
        val before = shelf()
        val row = before.entries[id] ?: return
        val opened = nextOpened(row.opened, id, result, System.currentTimeMillis())
        if (row.opened != opened) persist(before.copy(entries = before.entries + (id to row.copy(opened = opened))))
    }

    fun acceptProgress(snapshot: ReaderSnapshot) {
        val id = snapshot.activeBookId ?: return
        val percent = snapshot.percent ?: return
        val before = shelf()
        val entry = before.entries[id] ?: return
        if (snapshot.observedAtMillis < (entry.opened ?: 0L)) return
        if (entry.progress != percent) persist(before.copy(entries = before.entries + (id to entry.copy(progress = percent))))
    }
}
