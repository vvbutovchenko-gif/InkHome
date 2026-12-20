package app.inkhome.data.catalog

import app.inkhome.contracts.*
import java.text.CollationKey
import java.text.Collator
import java.util.Locale

data class Entry(
    val book: BookRef, val bytes: Long, val modified: Long,
    val opened: Long? = null, val progress: Int? = null
) {
    val title get() = book.title?.takeIf { it.isNotBlank() } ?: book.fileName
    val status get() = when (progress) {
        null -> ReadingFilter.UNKNOWN
        0 -> ReadingFilter.NEW
        100 -> ReadingFilter.FINISHED
        else -> ReadingFilter.READING
    }
}

internal data class Item(
    val id: String, val uri: String, val name: String, val mime: String,
    val bytes: Long, val modified: Long
)
internal data class Counts(var added: Int = 0, var updated: Int = 0, var skipped: Int = 0,
                           var missing: Int = 0, var offline: Int = 0, var fallback: Int = 0)

private val formats = setOf(
        "epub","fb2","txt","pdf","djvu","djv","mobi","azw3","rtf","cbz","cbr",
        "doc","docx","odt","htm","html","chm","pdb","prc","tcr","md"
    )

internal fun supported(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase(Locale.ROOT) in formats || name.endsWith(".fb2.zip", true)

internal class Indexer(
    private val now: Long, private val extract: (Item) -> Metadata,
    private val cache: (String, ByteArray?) -> String?
) {
    val counts = Counts()
    fun update(item: Item, old: Entry?, thumbnailAvailable: Boolean): Entry {
        if (old != null && item.modified > 0 && item.bytes >= 0 &&
            old.bytes == item.bytes && old.modified == item.modified &&
            old.book.fileName == item.name && thumbnailAvailable) {
            counts.skipped++
            return old.copy(book = old.book.copy(access = Access.READABLE, uri = item.uri))
        }
        if (old == null) counts.added++ else counts.updated++
        val meta = try { extract(item) } catch (_: Exception) {
            counts.fallback++
            Metadata()
        }
        val cover = try { cache(item.id, meta.image) } catch (_: Exception) { null }
        val ref = BookRef(item.id, item.uri, item.name, item.mime, old?.book?.firstSeenAtMillis ?: now,
            Access.READABLE, meta.title, meta.author, cover)
        return Entry(ref, item.bytes, item.modified, old?.opened, old?.progress)
    }
}

internal fun List<Entry>.select(query: Query): List<Entry> {
    val terms = query.text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val filtered = filter { entry ->
        (query.filter == ReadingFilter.ALL || query.filter == entry.status) &&
            (terms.isEmpty() || listOfNotNull(entry.title, entry.book.author, entry.book.fileName).any { field ->
                terms.all { field.contains(it, true) }
            })
    }
    if (filtered.size <= 1) return filtered
    val collator = Collator.getInstance(Locale.forLanguageTag("ru")).apply { strength = Collator.SECONDARY }
    val needAuthorKey = query.order == SortBy.AUTHOR
    class Keyed(val entry: Entry, val titleKey: CollationKey, val authorKey: CollationKey?)
    val keyed = filtered.map { entry ->
        Keyed(entry, collator.getCollationKey(entry.title), if (needAuthorKey) entry.book.author?.let(collator::getCollationKey) else null)
    }
    val names = Comparator<Keyed> { a, b -> a.titleKey.compareTo(b.titleKey) }.thenBy { it.entry.book.id }
    fun <T : Comparable<T>> byField(value: (Keyed) -> T?) = Comparator<Keyed> { a, b ->
        val x = value(a)
        val y = value(b)
        when {
            x == null -> if (y == null) 0 else 1
            y == null -> -1
            query.descending -> y.compareTo(x)
            else -> x.compareTo(y)
        }
    }
    val order = when (query.order) {
        SortBy.NAME -> byField { it.titleKey }
        SortBy.AUTHOR -> byField { it.authorKey }
        SortBy.ADDED -> byField { it.entry.book.firstSeenAtMillis }
        SortBy.LAST_OPENED -> byField { it.entry.opened }
        SortBy.PROGRESS -> byField { it.entry.progress }
    }
    return keyed.sortedWith(order.then(names)).map { it.entry }
}

internal fun nextOpened(old: Long?, id: String, result: OpenResult, now: Long): Long? =
    when (result) {
        OpenResult.Sent -> now
        is OpenResult.Confirmed -> if (result.bookId == id) now else old
        is OpenResult.Failure -> old
    }

internal fun List<Entry>.recentBooks() = asSequence()
    .filter { it.opened != null && it.book.access == Access.READABLE }
    .sortedByDescending { it.opened }.take(3).toList()
