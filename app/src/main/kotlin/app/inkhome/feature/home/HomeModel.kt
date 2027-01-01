package app.inkhome.feature.home

import app.inkhome.data.catalog.Entry
import app.inkhome.data.catalog.recentBooks
import app.inkhome.i18n.I18n

internal const val ALREADER = "com.neverland.alreaderext"
internal const val READER = "@reader"
internal const val FILES = "@files"
internal const val DEVICE = "@settings"
internal val defaultPins = listOf(READER, FILES, DEVICE)

internal enum class ShelfMode(private val ru: String, private val en: String) {
    FEATURED("Одна крупная и две недавние", "One large and two recent"),
    SINGLE("Одна книга", "Single book"),
    EQUAL("Три равные карточки", "Three equal cards");

    val label: String get() = I18n.tr(ru, en)
}

internal enum class Strip(private val ru: String, private val en: String) {
    QUICK("Быстрые действия", "Quick actions"),
    APPS("Приложения", "Apps"),
    SYNC("Облако книг и обновление", "Cloud books & updates");

    val label: String get() = I18n.tr(ru, en)
}

internal data class HomeOptions(
    val mode: ShelfMode = ShelfMode.FEATURED,
    val reader: String = ALREADER,
    val pins: List<String> = defaultPins,
    val hidden: Set<Strip> = emptySet()
) {
    /** Pinning an existing item swaps the two cells, keeping all three distinct. */
    fun pin(slot: Int, key: String): HomeOptions {
        require(slot in pins.indices && key.isNotBlank())
        val next = pins.toMutableList()
        val previous = pins.indexOf(key)
        if (previous >= 0) next[previous] = pins[slot]
        next[slot] = key
        return copy(pins = next)
    }

    fun encode(): Map<String, String> = mapOf(
        "mode" to mode.name, "reader" to reader,
        "pins" to pins.joinToString(","), "hidden" to hidden.joinToString(",") { it.name }
    )

    companion object {
        fun decode(values: Map<String, *>): HomeOptions {
            val pins = (values["pins"] as? String)?.split(',')
            return HomeOptions(
                ShelfMode.entries.find { it.name == values["mode"] } ?: ShelfMode.FEATURED,
                (values["reader"] as? String)?.takeIf { it.isNotBlank() } ?: ALREADER,
                pins?.takeIf { it.size == 3 && it.distinct().size == 3 && it.none(String::isBlank) } ?: defaultPins,
                Strip.entries.filter { it.name in (values["hidden"] as? String).orEmpty().split(',') }.toSet()
            )
        }
    }
}

internal data class Shelf(val entries: List<Entry>, val hasCatalog: Boolean) {
    val title get() = when {
        entries.isEmpty() -> I18n.tr("Моя полка", "My shelf")
        entries.first().progress in 0..99 -> I18n.tr("Продолжить чтение", "Continue reading")
        else -> I18n.tr("Недавно открывали", "Recently opened")
    }
}

internal fun homeShelf(rows: List<Entry>, mode: ShelfMode) = Shelf(
    rows.recentBooks().take(if (mode == ShelfMode.SINGLE) 1 else 3), rows.isNotEmpty()
)

/** A transient viewport. Never update the catalogue's opening history on a swipe. */
internal fun Shelf.atIndex(index: Int, mode: ShelfMode): Shelf {
    if (entries.isEmpty()) return this
    val start = index.coerceIn(entries.indices)
    val ordered = entries.drop(start) + entries.take(start)
    return copy(entries = if (mode == ShelfMode.SINGLE) ordered.take(1) else ordered)
}

internal sealed interface HomeAction {
    data class Read(val entry: Entry) : HomeAction
    data class App(val key: String) : HomeAction
    data object Library : HomeAction
    data object Wifi : HomeAction
    data object WifiSettings : HomeAction
    data object Light : HomeAction
    data object AllApps : HomeAction
    data object Sync : HomeAction
    data object SyncSettings : HomeAction
    data object Updates : HomeAction
    data object ControlPanel : HomeAction
    data object Gestures : HomeAction
    data object Hardware : HomeAction
    data object Wallpaper : HomeAction
    data object Diagnostics : HomeAction
    data object Customize : HomeAction
    data object SystemHome : HomeAction
    data object Close : HomeAction
}
