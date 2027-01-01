package app.inkhome.feature.wallpaper

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import app.inkhome.contracts.Access
import app.inkhome.data.catalog.Entry
import app.inkhome.data.catalog.LibraryIO
import app.inkhome.data.catalog.LocalCatalog
import app.inkhome.data.catalog.recentBooks
import app.inkhome.i18n.I18n
import app.inkhome.integration.device.EinkDeviceProfileRegistry
import java.io.IOException

enum class SleepWallpaperMode(private val ru: String, private val en: String) {
    CUSTOM_IMAGE("Изображение", "Image"),
    CURRENT_BOOK_COVER("Обложка книги", "Book cover"),
    CURRENT_PAGE("Страница книги", "Current page");

    val label: String get() = I18n.tr(ru, en)
}

enum class PowerOffWallpaperMode(private val ru: String, private val en: String) {
    CUSTOM_IMAGE("Изображение", "Image"),
    CURRENT_BOOK_COVER("Обложка книги", "Book cover");

    val label: String get() = I18n.tr(ru, en)
}

data class DynamicWallpaperConfig(
    val sleepMode: SleepWallpaperMode = SleepWallpaperMode.CUSTOM_IMAGE,
    val powerOffMode: PowerOffWallpaperMode = PowerOffWallpaperMode.CUSTOM_IMAGE,
    val sleepCoverScale: ScaleMode = ScaleMode.FIT,
    val powerOffCoverScale: ScaleMode = ScaleMode.FIT,
    val lastSleepBookTitle: String = "",
    val lastPowerOffBookTitle: String = ""
) {
    fun encode(): Map<String, String> = mapOf(
        KEY_SLEEP_MODE to sleepMode.name,
        KEY_POWEROFF_MODE to powerOffMode.name,
        KEY_SLEEP_SCALE to sleepCoverScale.name,
        KEY_POWEROFF_SCALE to powerOffCoverScale.name,
        KEY_LAST_SLEEP_TITLE to lastSleepBookTitle,
        KEY_LAST_POWEROFF_TITLE to lastPowerOffBookTitle
    )

    companion object {
        const val KEY_SLEEP_MODE = "sleep_mode"
        const val KEY_POWEROFF_MODE = "poweroff_mode"
        const val KEY_SLEEP_SCALE = "sleep_cover_scale"
        const val KEY_POWEROFF_SCALE = "poweroff_cover_scale"
        const val KEY_LAST_SLEEP_TITLE = "last_sleep_book_title"
        const val KEY_LAST_POWEROFF_TITLE = "last_poweroff_book_title"

        fun decode(raw: Map<String, *>): DynamicWallpaperConfig = DynamicWallpaperConfig(
            sleepMode = SleepWallpaperMode.entries.firstOrNull { it.name == raw[KEY_SLEEP_MODE] }
                ?: SleepWallpaperMode.CUSTOM_IMAGE,
            powerOffMode = PowerOffWallpaperMode.entries.firstOrNull { it.name == raw[KEY_POWEROFF_MODE] }
                ?: PowerOffWallpaperMode.CUSTOM_IMAGE,
            sleepCoverScale = ScaleMode.entries.firstOrNull { it.name == raw[KEY_SLEEP_SCALE] }
                ?: ScaleMode.FIT,
            powerOffCoverScale = ScaleMode.entries.firstOrNull { it.name == raw[KEY_POWEROFF_SCALE] }
                ?: ScaleMode.FIT,
            lastSleepBookTitle = (raw[KEY_LAST_SLEEP_TITLE] as? String).orEmpty(),
            lastPowerOffBookTitle = (raw[KEY_LAST_POWEROFF_TITLE] as? String).orEmpty()
        )
    }
}

object DynamicWallpaperStore {
    private const val PREFS_NAME = "inkhome_dynamic_wallpaper"

    fun load(context: Context): DynamicWallpaperConfig {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return DynamicWallpaperConfig.decode(prefs.all)
    }

    fun save(context: Context, config: DynamicWallpaperConfig) {
        val editor = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        for ((k, v) in config.encode()) {
            editor.putString(k, v)
        }
        editor.apply()
    }
}

/**
 * Pure helper mapping InkHome sleep mode to MEE OS `com.haoqing.wallpaper` standby mode IDs.
 * - `0` = Picture wallpaper ("图片壁纸")
 * - `3` = Transparent wallpaper ("透明壁纸" — preserves current reading page on E-Ink sleep)
 */
internal fun meeOsStandbyModeValueFor(mode: SleepWallpaperMode): Int = when (mode) {
    SleepWallpaperMode.CURRENT_PAGE -> DynamicWallpaperEngine.MEEOS_STANDBY_TRANSPARENT
    SleepWallpaperMode.CUSTOM_IMAGE,
    SleepWallpaperMode.CURRENT_BOOK_COVER -> DynamicWallpaperEngine.MEEOS_STANDBY_PICTURE
}

/**
 * Handles dynamic sleep/power-off wallpaper modes:
 * - Sleep = CURRENT_PAGE: toggles MEE OS transparent sleep via exported `STANDBY_OPTION_CHANGED`.
 * - Sleep / Power-Off = CURRENT_BOOK_COVER: renders the opened book's cover into a stable monochrome
 *   PNG in `Pictures/InkHome/Wallpaper/` (in-place MediaStore update, zero extra permissions).
 */
internal object DynamicWallpaperEngine {
    const val AUTO_SLEEP_FILENAME = "inkhome-current-sleep.png"
    const val AUTO_POWEROFF_FILENAME = "inkhome-current-poweroff.png"
    const val ACTION_MEEOS_STANDBY_OPTION = "com.haoqing.action.STANDBY_OPTION_CHANGED"
    const val MEEOS_WALLPAPER_PACKAGE = "com.haoqing.wallpaper"
    const val MEEOS_STANDBY_PICTURE = 0
    const val MEEOS_STANDBY_TRANSPARENT = 3

    fun fileNameFor(slot: WallpaperSlot): String = when (slot) {
        WallpaperSlot.SLEEP -> AUTO_SLEEP_FILENAME
        WallpaperSlot.POWER_OFF -> AUTO_POWEROFF_FILENAME
    }

    @Suppress("DEPRECATION")
    fun hasMeeOsWallpaper(context: Context): Boolean = runCatching {
        val pm = context.applicationContext.packageManager
        if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(MEEOS_WALLPAPER_PACKAGE, PackageManager.PackageInfoFlags.of(0L))
        } else {
            pm.getPackageInfo(MEEOS_WALLPAPER_PACKAGE, 0)
        }
        true
    }.getOrDefault(false)

    fun applyMeeOsStandbyMode(context: Context, mode: SleepWallpaperMode): Boolean {
        val app = context.applicationContext
        if (!hasMeeOsWallpaper(app)) return false
        val value = meeOsStandbyModeValueFor(mode)
        return runCatching {
            val intent = Intent(ACTION_MEEOS_STANDBY_OPTION)
                .setPackage(MEEOS_WALLPAPER_PACKAGE)
                .putExtra("new_value", value)
                .putExtra("open", false)
            app.sendBroadcast(intent)
            true
        }.getOrDefault(false)
    }

    /** Called when any book is opened via InkHome (Moon+ Reader, AlReaderX, etc.). */
    fun onBookOpened(context: Context, entry: Entry) {
        val app = context.applicationContext
        val cfg = DynamicWallpaperStore.load(app)
        val needSleep = cfg.sleepMode == SleepWallpaperMode.CURRENT_BOOK_COVER
        val needPowerOff = cfg.powerOffMode == PowerOffWallpaperMode.CURRENT_BOOK_COVER
        if (!needSleep && !needPowerOff) return
        val coverUri = entry.book.coverUri?.takeIf { it.isNotBlank() } ?: return
        val title = entry.title
        LibraryIO.submit {
            var updated = DynamicWallpaperStore.load(app)
            if (needSleep) {
                val ok = exportCoverToStableFile(app, WallpaperSlot.SLEEP, entry.book.id, title, coverUri, updated.sleepCoverScale)
                if (ok) updated = updated.copy(lastSleepBookTitle = title)
            }
            if (needPowerOff) {
                val ok = exportCoverToStableFile(app, WallpaperSlot.POWER_OFF, entry.book.id, title, coverUri, updated.powerOffCoverScale)
                if (ok) updated = updated.copy(lastPowerOffBookTitle = title)
            }
            DynamicWallpaperStore.save(app, updated)
        }
    }

    /** Immediately exports the most recently opened readable book's cover for [slot]. */
    fun syncLatestBookCoverNow(
        context: Context,
        slot: WallpaperSlot,
        scaleMode: ScaleMode,
        onDone: (bookTitle: String?, error: String?) -> Unit
    ) {
        val app = context.applicationContext
        LibraryIO.submit {
            val latest = runCatching {
                LocalCatalog.get(app).rows()
                    .recentBooks()
                    .firstOrNull { it.book.access == Access.READABLE && !it.book.coverUri.isNullOrBlank() }
                    ?: LocalCatalog.get(app).rows()
                        .firstOrNull { it.book.access == Access.READABLE && !it.book.coverUri.isNullOrBlank() }
            }.getOrNull()
            if (latest == null) {
                onDone(
                    null,
                    I18n.tr(
                        "В библиотеке пока нет книги с обложкой. Откройте книгу с обложкой — файл обновится автоматически.",
                        "No book with a cover found yet. Open a book with a cover and the file will update automatically."
                    )
                )
                return@submit
            }
            val coverUri = latest.book.coverUri.orEmpty()
            val ok = exportCoverToStableFile(app, slot, latest.book.id, latest.title, coverUri, scaleMode)
            if (ok) {
                val current = DynamicWallpaperStore.load(app)
                val next = when (slot) {
                    WallpaperSlot.SLEEP -> current.copy(lastSleepBookTitle = latest.title)
                    WallpaperSlot.POWER_OFF -> current.copy(lastPowerOffBookTitle = latest.title)
                }
                DynamicWallpaperStore.save(app, next)
                onDone(latest.title, null)
            } else {
                onDone(
                    null,
                    I18n.tr(
                        "Не удалось подготовить обложку книги «${latest.title}».",
                        "Could not prepare cover for \"${latest.title}\"."
                    )
                )
            }
        }
    }

    private fun exportCoverToStableFile(
        appContext: Context,
        slot: WallpaperSlot,
        bookId: String,
        bookTitle: String,
        coverUri: String,
        scaleMode: ScaleMode
    ): Boolean {
        val dm = appContext.resources.displayMetrics
        val (targetW, targetH) = EinkDeviceProfileRegistry.wallpaperTargetSize(dm.widthPixels, dm.heightPixels)
        val pipeline = WallpaperPipeline(
            sourceReader = AndroidWallpaperSourceReader(appContext),
            codec = AndroidWallpaperImageCodec(appContext),
            limits = WallpaperLimits(targetWidth = targetW, targetHeight = targetH)
        )
        val source = WallpaperSource(
            id = "auto-cover:$bookId",
            displayName = bookTitle.ifBlank { bookId },
            uri = coverUri,
            fromCatalogCover = true
        )
        val prep = pipeline.prepare(slot, source, scaleMode, CancellationFlag())
        if (prep !is PrepareOutcome.Success) return false
        val prepared = prep.prepared
        return try {
            writeOrUpdateStableMediaStorePng(
                context = appContext,
                fileName = fileNameFor(slot),
                payload = prepared.payload
            )
        } finally {
            prepared.releaseResources()
        }
    }

    @android.annotation.SuppressLint("InlinedApi")
    private fun writeOrUpdateStableMediaStorePng(
        context: Context,
        fileName: String,
        payload: WallpaperEncodedPayload
    ): Boolean {
        val resolver = context.contentResolver
        val relativeFolder = WallpaperStrings.DEFAULT_RELATIVE_FOLDER
        val normalizedPath = if (relativeFolder.endsWith('/')) relativeFolder else "$relativeFolder/"

        // 1. Try overwriting existing owned MediaStore row in-place so the exact path stays stable.
        val existingUri: Uri? = runCatching {
            val selection = "${MediaStore.Images.Media.RELATIVE_PATH} = ? AND ${MediaStore.Images.Media.DISPLAY_NAME} = ?"
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Images.Media._ID),
                selection,
                arrayOf(normalizedPath, fileName),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString())
                } else null
            }
        }.getOrNull()

        if (existingUri != null) {
            val overwritten = runCatching {
                val out = resolver.openOutputStream(existingUri, "wt") ?: return@runCatching false
                out.use { dst ->
                    payload.openStream().use { src ->
                        src.copyTo(dst, 16 * 1024)
                    }
                    dst.flush()
                }
                true
            }.getOrDefault(false)
            if (overwritten) return true
            // Fall through to insert if existing row wasn't writable.
            runCatching { resolver.delete(existingUri, null, null) }
        }

        // 2. Insert atomically with IS_PENDING = 1 -> 0.
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, payload.mimeType)
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                relativeFolder.ifBlank { "${Environment.DIRECTORY_PICTURES}/InkHome/Wallpaper" }
            )
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val inserted = runCatching {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        }.getOrNull() ?: return false

        return try {
            val out = resolver.openOutputStream(inserted, "w") ?: throw IOException("Cannot open stream")
            out.use { dst ->
                payload.openStream().use { src -> src.copyTo(dst, 16 * 1024) }
                dst.flush()
            }
            val publish = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(inserted, publish, null, null) > 0
        } catch (_: Exception) {
            runCatching { resolver.delete(inserted, null, null) }
            false
        }
    }
}
