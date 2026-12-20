package app.inkhome.feature.library

internal data class BookPage<T>(val index: Int, val total: Int, val items: List<T>)

internal fun <T> List<T>.pageAt(requested: Int, perPage: Int): BookPage<T> {
    require(perPage > 0)
    val total = 1 + lastIndex.coerceAtLeast(0) / perPage
    val current = requested.coerceIn(0, total - 1)
    val from = current * perPage
    return BookPage(current, total, subList(from, minOf(size, from + perPage)))
}
