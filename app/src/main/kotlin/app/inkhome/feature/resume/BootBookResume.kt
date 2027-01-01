package app.inkhome.feature.resume

import android.content.Context
import android.provider.Settings

/**
 * Pure snapshot of active-reading state across cold power-off / power-on cycles (IH-25).
 */
internal data class BootResumeSnapshot(
    val enabled: Boolean = true,
    val activeBookId: String? = null,
    val activeAtBootCount: Int = -1,
    val lastConsumedBootCount: Int = -1
)

/**
 * Pure decision function for cold-boot book auto-resume.
 *
 * Returns the bookId to reopen automatically ONLY when:
 * - the feature is enabled by the user,
 * - InkHome is starting as the system HOME launcher ([isHomeEntry]),
 * - a book was opened from InkHome in a previous boot ([currentBootCount] > [activeAtBootCount]),
 * - the user did NOT return to InkHome before power-off ([activeBookId] is still set),
 * - this boot has not already been consumed ([lastConsumedBootCount] != [currentBootCount]).
 */
internal fun evaluateBootBookResume(
    snapshot: BootResumeSnapshot,
    isHomeEntry: Boolean,
    currentBootCount: Int
): String? {
    if (!snapshot.enabled || !isHomeEntry) return null
    val bookId = snapshot.activeBookId?.takeIf { it.isNotBlank() } ?: return null
    if (currentBootCount <= 0 || snapshot.activeAtBootCount <= 0) return null
    if (currentBootCount <= snapshot.activeAtBootCount) return null
    if (snapshot.lastConsumedBootCount == currentBootCount) return null
    return bookId
}

/**
 * SharedPreferences-backed store for cold-boot reading session persistence.
 * Zero background services; reads Android's monotonic `Settings.Global.BOOT_COUNT`.
 */
internal object BootBookResumeStore {
    private const val PREFS_NAME = "inkhome_boot_resume"
    private const val KEY_ENABLED = "auto_resume_enabled"
    private const val KEY_BOOK_ID = "active_book_id"
    private const val KEY_BOOK_BOOT = "active_book_boot_count"
    private const val KEY_CONSUMED_BOOT = "last_consumed_boot_count"

    fun currentBootCount(context: Context): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)

    fun load(context: Context): BootResumeSnapshot {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return BootResumeSnapshot(
            enabled = prefs.getBoolean(KEY_ENABLED, true),
            activeBookId = prefs.getString(KEY_BOOK_ID, null)?.takeIf { it.isNotBlank() },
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

    /** Called when InkHome dispatches a book to the reader app. */
    fun markBookOpened(context: Context, bookId: String) {
        val boot = currentBootCount(context)
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BOOK_ID, bookId)
            .putInt(KEY_BOOK_BOOT, boot)
            .commit()
    }

    /**
     * Called when the user explicitly returns to InkHome within the SAME boot cycle.
     * Clears the active-reading marker so powering off from the Home shelf boots to the shelf.
     */
    fun clearIfSameBoot(context: Context) {
        val boot = currentBootCount(context)
        val snap = load(context)
        if (snap.activeBookId != null && (boot <= 0 || snap.activeAtBootCount == boot)) {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_BOOK_ID)
                .remove(KEY_BOOK_BOOT)
                .apply()
        }
    }

    /**
     * Atomically evaluates and claims a one-shot cold-boot resume.
     * Updates [KEY_CONSUMED_BOOT] and [KEY_BOOK_BOOT] to [boot] before launching the reader
     * so repeated relaunches in the same boot never loop, while powering off AGAIN directly
     * from the resumed reader will still resume on the next boot.
     */
    fun claimBootResume(context: Context, isHomeEntry: Boolean): String? {
        val boot = currentBootCount(context)
        val snap = load(context)
        val bookId = evaluateBootBookResume(snap, isHomeEntry, boot) ?: return null
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_CONSUMED_BOOT, boot)
            .putInt(KEY_BOOK_BOOT, boot)
            .commit()
        return bookId
    }
}
