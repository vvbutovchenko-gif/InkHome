package app.inkhome.feature.wallpaper

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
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
    val lastPowerOffBookTitle: String = "",
    val wallpaperFolderUri: String = ""
) {
    fun encode(): Map<String, String> = mapOf(
        KEY_SLEEP_MODE to sleepMode.name,
        KEY_POWEROFF_MODE to powerOffMode.name,
        KEY_SLEEP_SCALE to sleepCoverScale.name,
        KEY_POWEROFF_SCALE to powerOffCoverScale.name,
        KEY_LAST_SLEEP_TITLE to lastSleepBookTitle,
        KEY_LAST_POWEROFF_TITLE to lastPowerOffBookTitle,
        KEY_WALLPAPER_FOLDER_URI to wallpaperFolderUri
    )

    companion object {
        const val KEY_SLEEP_MODE = "sleep_mode"
        const val KEY_POWEROFF_MODE = "poweroff_mode"
        const val KEY_SLEEP_SCALE = "sleep_cover_scale"
        const val KEY_POWEROFF_SCALE = "poweroff_cover_scale"
        const val KEY_LAST_SLEEP_TITLE = "last_sleep_book_title"
        const val KEY_LAST_POWEROFF_TITLE = "last_poweroff_book_title"
        const val KEY_WALLPAPER_FOLDER_URI = "wallpaper_folder_tree_uri"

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
            lastPowerOffBookTitle = (raw[KEY_LAST_POWEROFF_TITLE] as? String).orEmpty(),
            wallpaperFolderUri = (raw[KEY_WALLPAPER_FOLDER_URI] as? String).orEmpty()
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
 * Pure helpers mapping InkHome sleep mode to MEE OS `com.haoqing.wallpaper` standby broadcast extras.
 * Verified on Meebook E6 `HaoqingReceiver.onReceive`:
 *   `saved = open ? new_value : 0`
 * - `open=true, new_value=3` -> Transparent wallpaper ("透明壁纸" — preserves current reading page on E-Ink sleep)
 * - `open=false, new_value=0` -> Picture wallpaper ("图片壁纸")
 */
internal fun meeOsStandbyModeValueFor(mode: SleepWallpaperMode): Int = when (mode) {
    SleepWallpaperMode.CURRENT_PAGE -> DynamicWallpaperEngine.MEEOS_STANDBY_TRANSPARENT
    SleepWallpaperMode.CUSTOM_IMAGE,
    SleepWallpaperMode.CURRENT_BOOK_COVER -> DynamicWallpaperEngine.MEEOS_STANDBY_PICTURE
}

internal fun meeOsStandbyOpenFlagFor(mode: SleepWallpaperMode): Boolean =
    mode == SleepWallpaperMode.CURRENT_PAGE

/**
 * Handles dynamic sleep/power-off wallpaper modes:
 * - Sleep = CURRENT_PAGE: toggles MEE OS transparent sleep via exported `STANDBY_OPTION_CHANGED`
 *   (`open=true, new_value=3`).
 * - Sleep / Power-Off = CURRENT_BOOK_COVER: renders the opened book's cover into a stable monochrome
 *   PNG either inside the user-granted SAF folder (e.g. `/sdcard/Wallpaper/` scanned directly by MEE OS
 *   "Обои") or fallback `Pictures/InkHome/Wallpaper/` via MediaStore.
 */
internal object DynamicWallpaperEngine {
    const val AUTO_SLEEP_FILENAME = "inkhome-current-sleep.png"
    const val AUTO_POWEROFF_FILENAME = "inkhome-current-poweroff.png"
    const val ACTION_MEEOS_STANDBY_OPTION = "com.haoqing.action.STANDBY_OPTION_CHANGED"
    const val MEEOS_WALLPAPER_PACKAGE = "com.haoqing.wallpaper"
    const val MEEOS_STANDBY_PICTURE = 0
    const val MEEOS_STANDBY_TRANSPARENT = 3
    private const val INITIAL_WALLPAPER_DOC_URI =
        "content://com.android.externalstorage.documents/document/primary%3AWallpaper"

    fun fileNameFor(slot: WallpaperSlot): String = when (slot) {
        WallpaperSlot.SLEEP -> AUTO_SLEEP_FILENAME
        WallpaperSlot.POWER_OFF -> AUTO_POWEROFF_FILENAME
    }

    fun createPickWallpaperFolderIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri.parse(INITIAL_WALLPAPER_DOC_URI))
        }
    }

    fun hasWritableWallpaperFolder(context: Context): Boolean {
        val raw = DynamicWallpaperStore.load(context).wallpaperFolderUri.trim()
        if (raw.isEmpty()) return false
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return false
        return context.contentResolver.persistedUriPermissions.any { perm ->
            perm.uri == uri && perm.isWritePermission
        }
    }

    fun displayFolderLabel(context: Context): String {
        val raw = DynamicWallpaperStore.load(context).wallpaperFolderUri.trim()
        if (raw.isEmpty()) return WallpaperStrings.DEFAULT_RELATIVE_FOLDER
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(Uri.parse(raw))
            docId.substringAfter(':', docId).ifBlank { docId }
        }.getOrDefault(WallpaperStrings.DEFAULT_RELATIVE_FOLDER)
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
        val open = meeOsStandbyOpenFlagFor(mode)
        return runCatching {
            val intent = Intent(ACTION_MEEOS_STANDBY_OPTION)
                .setPackage(MEEOS_WALLPAPER_PACKAGE)
                .putExtra("new_value", value)
                .putExtra("open", open)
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
                val ok = exportCoverToStableFile(
                    app, WallpaperSlot.SLEEP, entry.book.id, title, coverUri,
                    updated.sleepCoverScale, updated.wallpaperFolderUri
                )
                if (ok) updated = updated.copy(lastSleepBookTitle = title)
            }
            if (needPowerOff) {
                val ok = exportCoverToStableFile(
                    app, WallpaperSlot.POWER_OFF, entry.book.id, title, coverUri,
                    updated.powerOffCoverScale, updated.wallpaperFolderUri
                )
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
            val currentCfg = DynamicWallpaperStore.load(app)
            val coverUri = latest.book.coverUri.orEmpty()
            val ok = exportCoverToStableFile(
                app, slot, latest.book.id, latest.title, coverUri, scaleMode, currentCfg.wallpaperFolderUri
            )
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
        scaleMode: ScaleMode,
        wallpaperFolderUri: String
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
        val fileName = fileNameFor(slot)
        return try {
            val safWritten = if (wallpaperFolderUri.isNotBlank()) {
                writeOrUpdateSafFolderPng(appContext, Uri.parse(wallpaperFolderUri), fileName, prepared.payload)
            } else false
            if (safWritten) true
            else writeOrUpdateStableMediaStorePng(appContext, fileName, prepared.payload)
        } finally {
            prepared.releaseResources()
        }
    }

    /**
     * Writes or overwrites [fileName] in-place inside a SAF-granted directory (e.g. `/sdcard/Wallpaper`),
     * so MEE OS system Wallpapers sees the exact filename immediately and reflects every cover change.
     */
    private fun writeOrUpdateSafFolderPng(
        context: Context,
        treeUri: Uri,
        fileName: String,
        payload: WallpaperEncodedPayload
    ): Boolean {
        val resolver = context.contentResolver
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return false
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)

        val existingDocUri: Uri? = runCatching {
            resolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME
                ),
                null,
                null,
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1)
                    if (name == fileName) {
                        val docId = cursor.getString(0)
                        return@use DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    }
                }
                null
            }
        }.getOrNull()

        val targetUri = existingDocUri ?: runCatching {
            DocumentsContract.createDocument(resolver, parentDocUri, payload.mimeType, fileName)
        }.getOrNull() ?: return false

        return runCatching {
            val out = resolver.openOutputStream(targetUri, "wt")
                ?: resolver.openOutputStream(targetUri, "w")
                ?: throw IOException("Cannot open SAF output stream")
            out.use { dst ->
                payload.openStream().use { src -> src.copyTo(dst, 16 * 1024) }
                dst.flush()
            }
            true
        }.getOrDefault(false)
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
            runCatching { resolver.delete(existingUri, null, null) }
        }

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
