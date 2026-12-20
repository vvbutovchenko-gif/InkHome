package app.inkhome.contracts

enum class Access { READABLE, MISSING, PERMISSION_REQUIRED, STORAGE_OFFLINE }

data class BookRef(
    val id: String,
    val uri: String,
    val fileName: String,
    val mime: String,
    val firstSeenAtMillis: Long,
    val access: Access,
    val title: String? = null,
    val author: String? = null,
    val coverUri: String? = null
) {
    init { require(id.isNotBlank() && uri.isNotBlank()) }
}

enum class SortBy { NAME, ADDED, PROGRESS, AUTHOR, LAST_OPENED }
enum class ReadingFilter { ALL, NEW, READING, FINISHED, UNKNOWN }
data class Query(
    val text: String = "",
    val order: SortBy = SortBy.NAME,
    val descending: Boolean = false,
    val filter: ReadingFilter = ReadingFilter.ALL
)

interface Catalog {
    suspend fun books(query: Query = Query()): List<BookRef>
    suspend fun refresh(): ActionResult
}

enum class ReadingState { READING, BOOK_MENU, OUTSIDE, UNKNOWN }
data class ReaderSnapshot(
    val state: ReadingState,
    val bookId: String?,
    val source: String,
    val observedAtMillis: Long,
    val percent: Int? = null,
    val position: String? = null
) {
    init { require(percent == null || percent in 0..100) }

    val activeBookId: String?
        get() = when (state) {
            ReadingState.READING, ReadingState.BOOK_MENU -> bookId?.takeIf { it.isNotBlank() }
            else -> null
        }
}

sealed interface ActionResult {
    data object Done : ActionResult
    data object SettingsOpened : ActionResult
    data class Unsupported(val reason: String) : ActionResult
    data class Failure(val reason: String) : ActionResult
}

sealed interface OpenResult {
    data object Sent : OpenResult
    data class Confirmed(val bookId: String) : OpenResult
    data class Failure(val reason: String) : OpenResult
}

fun interface BookOpener { fun open(book: BookRef): OpenResult }
fun interface ReaderProbe { suspend fun snapshot(): ReaderSnapshot }

sealed interface DeviceAction {
    data object Home : DeviceAction
    data object Back : DeviceAction
    data object FullRefresh : DeviceAction
    data object LightPanel : DeviceAction
    data object Recents : DeviceAction
    data class SetLight(val percent: Int) : DeviceAction {
        init { require(percent in 0..100) }
    }
    data class Settings(val section: Section) : DeviceAction
}
enum class Section { SYSTEM, HOME, WIFI, POWER, GESTURES, KEYS, WALLPAPER, REFRESH }
fun interface DevicePort { fun perform(action: DeviceAction): ActionResult }

sealed interface SyncState {
    data object Idle : SyncState
    data object Requested : SyncState
    data object Confirmed : SyncState
    data class Failure(val reason: String) : SyncState
}
fun interface SyncPort { fun request(): SyncState }
