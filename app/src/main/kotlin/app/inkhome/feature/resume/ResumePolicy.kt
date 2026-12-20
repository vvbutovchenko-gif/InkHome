package app.inkhome.feature.resume

import app.inkhome.contracts.Access
import app.inkhome.contracts.BookOpener
import app.inkhome.contracts.BookRef
import app.inkhome.contracts.OpenResult
import app.inkhome.contracts.ReaderSnapshot
import app.inkhome.contracts.ReadingState

internal enum class ResumeCause { PREVIEW, HOME, WAKE, VERIFIED_BOOT }

internal sealed interface ResumePlan {
    data object LeaveReaderVisible : ResumePlan
    data class Shelf(val message: String? = null) : ResumePlan
    data class Restore(val bookId: String) : ResumePlan
}

/**
 * Pass only a snapshot verified at the sleep/shutdown boundary. A foreground package,
 * an old observation in the catalog or OpenResult.Sent is never such a snapshot.
 * On auto power-off the relevant boundary is the preceding sleep.
 */
internal fun resumePlan(
    cause: ResumeCause,
    snapshot: ReaderSnapshot? = null,
    readerAlreadyVisible: Boolean = false
): ResumePlan {
    if (cause == ResumeCause.HOME || cause == ResumeCause.PREVIEW) return ResumePlan.Shelf()
    if (readerAlreadyVisible) return ResumePlan.LeaveReaderVisible
    if (snapshot?.state == ReadingState.OUTSIDE) return ResumePlan.Shelf()
    val id = snapshot?.activeBookId
    if (id == null || snapshot.source.isBlank() || snapshot.observedAtMillis <= 0) {
        return ResumePlan.Shelf("Не удалось определить открытую книгу")
    }
    return ResumePlan.Restore(id)
}

/** The owner must claim the event durably before any external launch, even on failure. */
internal class ResumeAttempt(
    private val plan: ResumePlan.Restore,
    private val claimOnce: () -> Boolean
) {
    private var finished = false

    @Synchronized fun cancel() { finished = true }

    /** Called on the library queue with a freshly resolved book. Never retry automatically. */
    @Synchronized fun run(
        unlocked: Boolean,
        storageReady: Boolean,
        book: BookRef?,
        opener: BookOpener
    ): OpenResult? {
        if (finished || !unlocked || !storageReady) return null
        finished = true
        return try {
            if (!claimOnce()) return null
            if (book == null || book.id != plan.bookId || book.access != Access.READABLE) {
                return OpenResult.Failure("Книга недоступна. Проверьте папку в библиотеке")
            }
            when (val result = opener.open(book)) {
                is OpenResult.Confirmed -> if (result.bookId == plan.bookId) result
                    else OpenResult.Failure("Открытие выбранной книги не подтверждено")
                else -> result // Sent is deliberately not upgraded to Confirmed.
            }
        } catch (_: Exception) {
            OpenResult.Failure("Не удалось возобновить чтение")
        }
    }
}

internal enum class BootChange { UNKNOWN, FIRST_SAMPLE, SAME, CHANGED }

internal fun bootChange(previous: Int?, current: Int?): BootChange = when {
    current == null || current < 0 -> BootChange.UNKNOWN
    previous == null -> BootChange.FIRST_SAMPLE
    previous < 0 || current < previous -> BootChange.UNKNOWN
    previous == current -> BootChange.SAME
    else -> BootChange.CHANGED
}
