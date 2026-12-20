package app.inkhome.data.catalog

import app.inkhome.contracts.Access

internal data class Shelf(val entries: Map<String, Entry>, val members: Map<String, Set<String>>)
internal data class Scan(val shelf: Shelf, val counts: Counts)

internal fun scan(old: Shelf, roots: List<String>, index: Indexer, list: (String) -> List<Item>,
                  cached: (Entry) -> Boolean): Scan {
    val links = mutableMapOf<String, Set<String>>()
    val found = linkedMapOf<String, Item>()
    val failed = mutableMapOf<String, Access>()
    val counts = index.counts
    for (root in roots) {
        try {
            val files = list(root)
            links[root] = files.mapTo(mutableSetOf()) { it.id }
            files.forEach { found.putIfAbsent(it.id, it) }
        } catch (e: Exception) {
            counts.offline++
            val ids = old.members[root].orEmpty()
            links[root] = ids
            ids.forEach { failed[it] = if (e is SecurityException) Access.PERMISSION_REQUIRED else Access.STORAGE_OFFLINE }
        }
    }
    val entries = old.entries.toMutableMap()
    for ((id, previous) in old.entries) {
        if (id in found) continue
        val state = failed[id] ?: Access.MISSING
        if (state == Access.MISSING && previous.book.access != state) counts.missing++
        entries[id] = previous.copy(book = previous.book.copy(access = state))
    }
    for ((id, file) in found) {
        val prior = entries[id]
        entries[id] = index.update(file, prior, prior == null || cached(prior))
    }
    return Scan(Shelf(entries, links), counts)
}

internal fun detachRoot(old: Shelf, root: String): Shelf {
    val remaining = old.members - root
    val ids = remaining.values.flatten().toSet()
    val kept = old.entries.mapValues { (id, entry) ->
        if (id in ids) entry else entry.copy(book = entry.book.copy(access = Access.MISSING))
    }
    return Shelf(kept, remaining)
}
