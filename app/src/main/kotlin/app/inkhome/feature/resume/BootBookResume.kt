package app.inkhome.feature.resume

import android.content.Context
import android.provider.Settings

/**
 * Target to automatically reopen on cold boot after power-off while reading (IH-25).
 */
internal sealed interface BootResumeTarget {
    data class Book(val bookId: String, val fallbackReaderPackage: String?) : BootResumeTarget
    data class ReaderApp(val readerPackage: String) : BootResumeTarget
}

/**
 * Pure snapshot of active-reading state across cold power-off / power-on cycles (IH-25).
 */
internal data class BootResumeSnapshot(
    val enabled: Boolean = true,
    val activeBookId: String? = null,
    val activeReaderPackage: String? = null,
    val activeAtBootCount: Int = -1,
    val lastConsumedBootCount: Int = -1
)

/**
 * Pure decision function for cold-boot book/reader auto-resume.
 *
 * Returns a [BootResumeTarget] ONLY when:
 * - the feature is enabled by the user,
 * - InkHome is starting as the system HOME launcher ([isHomeEntry]),
 * - reading was started from InkHome in a previous boot ([currentBootCount] > [activeAtBootCount]),
 * - the user did NOT return to InkHome before power-off (active target is still set),
 * - this boot has not already been consumed ([lastConsumedBootCount] != [currentBootCount]).
 */
internal fun evaluateBootResumeTarget(
    snapshot: BootResumeSnapshot,
    isHomeEntry: Boolean,
    currentBootCount: Int
): BootResumeTarget? {
    if (!snapshot.enabled || !isHomeEntry) return null
    if (currentBootCount <= 0 || snapshot.activeAtBootCount <= 0) return null
    if (currentBootCount <= snapshot.activeAtBootCount) return null
    if (snapshot.lastConsumedBootCount == currentBootCount) return null
    val bookId = snapshot.activeBookId?.takeIf { it.isNotBlank() }
    val readerPkg = snapshot.activeReaderPackage?.takeIf { it.isNotBlank() }
    return when {
        bookId != null -> BootResumeTarget.Book(bookId, readerPkg)
        readerPkg != null -> BootResumeTarget.ReaderApp(readerPkg)
        else -> null
    }
}

/** Backwards-compatible helper returning only the bookId when a book target is pending. */
internal fun evaluateBootBookResume(
    snapshot: BootResumeSnapshot,
    isHomeEntry: Boolean,
    currentBootCount: Int
): String? = (evaluateBootResumeTarget(snapshot, isHomeEntry, currentBootCount) as? BootResumeTarget.Book)?.bookId

/**
 * SharedPreferences-backed store for cold-boot reading session persistence.
 * Zero background services; reads Android's monotonic `Settings.Global.BOOT_COUNT`.
 */
internal object BootBookResumeStore {
    private const val PREFS_NAME = "inkhome_boot_resume"
    private const val KEY_ENABLED = "auto_resume_enabled"
    private const val KEY_BOOK_ID = "active_book_id"
    private const val KEY_READER_PKG = "active_reader_pkg"
    private const val KEY_BOOK_BOOT = "active_book_boot_count"
    private const val KEY_CONSUMED_BOOT = "last_consumed_boot_count"

    private val KNOWN_READER_PACKAGES = setOf(
        "com.flyersoft.moonreader",
        "com.flyersoft.moonreaderp",
        "com.neverland.alreaderext",
        "com.neverland.alreader",
        "org.koreader.launcher",
        "com.haoqing.app.hqreader",
        "com.foobnix.pro.pdf.reader",
        "com.foobnix.pdf.reader",
        "org.readera",
        "org.readera.premium",
        "com.faultexception.reader",
        "com.fbreader"
    )

    fun isReaderPackage(pkg: String, configuredReader: String): Boolean {
        val clean = pkg.trim()
        if (clean.isEmpty()) return false
        return clean == configuredReader.trim() || clean in KNOWN_READER_PACKAGES
    }

    fun currentBootCount(context: Context): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)

    fun load(context: Context): BootResumeSnapshot {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return BootResumeSnapshot(
            enabled = prefs.getBoolean(KEY_ENABLED, true),
            activeBookId = prefs.getString(KEY_BOOK_ID, null)?.takeIf { it.isNotBlank() },
            activeReaderPackage = prefs.getString(KEY_READER_PKG, null)?.takeIf { it.isNotBlank() },
            activeAtBootCount = prefs.getInt(KEY_BOOK_BOOT, -1),
            lastConsumedBootCount = prefs.getInt(KEY_CONSUMED_BOOT, -1)
        )
    }

    fun isEnabled(context: Context): Boolean = load(context).enabled

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    /** Called when InkHome dispatches a specific book to the reader app. */
    fun markBookOpened(context: Context, bookId: String, readerPackage: String? = null) {
        val boot = currentBootCount(context)
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BOOK_ID, bookId)
            .apply {
                val pkg = readerPackage?.trim().orEmpty()
                if (pkg.isNotEmpty()) putString(KEY_READER_PKG, pkg)
                else remove(KEY_READER_PKG)
            }
            .putInt(KEY_BOOK_BOOT, boot)
            .commit()
    }

    /** Called when user launches a reader app (e.g. Moon+ Reader / AlReaderX) from a home shortcut. */
    fun markReaderAppOpened(context: Context, readerPackage: String) {
        val pkg = readerPackage.trim()
        if (pkg.isEmpty()) return
        val boot = currentBootCount(context)
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_BOOK_ID)
            .putString(KEY_READER_PKG, pkg)
            .putInt(KEY_BOOK_BOOT, boot)
            .commit()
    }

    /**
     * Called when the user explicitly returns to InkHome within the SAME boot cycle.
     * Does NOT erase a pending cold-boot resume from a previous boot.
     */
    fun clearIfSameBoot(context: Context) {
        val boot = currentBootCount(context)
        val snap = load(context)
        val hasTarget = snap.activeBookId != null || snap.activeReaderPackage != null
        if (hasTarget && (boot <= 0 || snap.activeAtBootCount == boot)) {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_BOOK_ID)
                .remove(KEY_READER_PKG)
                .remove(KEY_BOOK_BOOT)
                .apply()
        }
    }

    /** Non-destructive check for a pending cold-boot resume target. */
    fun peekPendingBootResume(context: Context, isHomeEntry: Boolean): BootResumeTarget? {
        val boot = currentBootCount(context)
        return evaluateBootResumeTarget(load(context), isHomeEntry, boot)
    }

    /**
     * Marks the current boot's resume attempt as finished.
     * - When [keepActiveForNextBoot] is true (launch succeeded), updates [KEY_BOOK_BOOT] to [boot]
     *   so powering off AGAIN directly from the resumed reader will resume on the next boot too.
     * - When false (aborted by user interaction or permanent failure), clears the active target.
     */
    fun markBootResumeFinished(context: Context, keepActiveForNextBoot: Boolean) {
        val boot = currentBootCount(context)
        val editor = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_CONSUMED_BOOT, boot)
        if (keepActiveForNextBoot) {
            editor.putInt(KEY_BOOK_BOOT, boot)
        } else {
            editor.remove(KEY_BOOK_ID)
            editor.remove(KEY_READER_PKG)
            editor.remove(KEY_BOOK_BOOT)
        }
        editor.commit()
    }
}
