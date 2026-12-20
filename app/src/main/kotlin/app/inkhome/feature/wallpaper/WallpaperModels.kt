package app.inkhome.feature.wallpaper

import app.inkhome.i18n.I18n
import java.util.Locale

enum class WallpaperSlot(
    private val ruTitle: String,
    private val enTitle: String,
    val filePrefix: String
) {
    SLEEP("Сон", "Sleep", "inkhome-sleep"),
    POWER_OFF("Выключение", "Power-off", "inkhome-poweroff");

    val title: String get() = I18n.tr(ruTitle, enTitle)
}

enum class ScaleMode(
    private val ruLabel: String,
    private val enLabel: String,
    val fileToken: String
) {
    FIT("Вписать", "Fit", "fit"),
    CROP("Обрезать", "Crop", "crop");

    val label: String get() = I18n.tr(ruLabel, enLabel)
}

enum class ExifOrientation(
    val exifCode: Int,
    val swapsAxes: Boolean
) {
    NORMAL(1, false),
    FLIP_HORIZONTAL(2, false),
    ROTATE_180(3, false),
    FLIP_VERTICAL(4, false),
    TRANSPOSE(5, true),
    ROTATE_90(6, true),
    TRANSVERSE(7, true),
    ROTATE_270(8, true);

    companion object {
        fun fromExifCode(code: Int): ExifOrientation = when (code) {
            1 -> NORMAL
            2 -> FLIP_HORIZONTAL
            3 -> ROTATE_180
            4 -> FLIP_VERTICAL
            5 -> TRANSPOSE
            6 -> ROTATE_90
            7 -> TRANSVERSE
            8 -> ROTATE_270
            else -> NORMAL
        }
    }
}

/**
 * Target geometry and memory/file-size limits for Meebook E6 wallpaper copies.
 *
 * Units & boundary rules:
 * - Output target dimensions: strictly 1072 x 1448 px (Meebook E6 portrait, 320 dpi).
 * - [maxOutputBytes] defaults to 10_000_000 bytes (10 MB SI = 10 * 1000 * 1000 bytes).
 *   Using decimal SI MB guarantees compliance with both SI 10 MB and binary 10 MiB (10_485_760 B)
 *   firmware limits. Boundary rule: `byteCount <= maxOutputBytes` is accepted;
 *   `byteCount > maxOutputBytes` is rejected with [WallpaperError.OutputTooLarge].
 * - [maxInputBytes] defaults to 20_000_000 bytes (20 MB SI). Boundary rule:
 *   `bytesRead <= maxInputBytes` is accepted; `bytesRead > maxInputBytes` aborts reading
 *   immediately (even when stream length is unknown or misreported).
 * - [maxSourceDimension] and [maxSourcePixels] reject decompression bombs before pixel decoding.
 * - [maxDecodePixels] caps the decoded intermediate pixel buffer via power-of-two subsampling.
 */
data class WallpaperLimits(
    val targetWidth: Int = TARGET_WIDTH,
    val targetHeight: Int = TARGET_HEIGHT,
    val maxOutputBytes: Long = MAX_OUTPUT_BYTES,
    val maxInputBytes: Long = MAX_INPUT_BYTES,
    val maxSourceDimension: Int = MAX_SOURCE_DIMENSION,
    val maxSourcePixels: Long = MAX_SOURCE_PIXELS,
    val maxDecodePixels: Long = MAX_DECODE_PIXELS
) {
    init {
        require(targetWidth > 0 && targetHeight > 0) { "Target dimensions must be positive" }
        require(maxOutputBytes > 0) { "maxOutputBytes must be positive" }
        require(maxInputBytes > 0) { "maxInputBytes must be positive" }
        require(maxSourceDimension > 0) { "maxSourceDimension must be positive" }
        require(maxSourcePixels > 0) { "maxSourcePixels must be positive" }
        require(maxDecodePixels > 0) { "maxDecodePixels must be positive" }
    }

    companion object {
        const val TARGET_WIDTH: Int = 1072
        const val TARGET_HEIGHT: Int = 1448
        const val MAX_OUTPUT_BYTES: Long = 10_000_000L
        const val MAX_INPUT_BYTES: Long = 20_000_000L
        const val MAX_SOURCE_DIMENSION: Int = 16_384
        const val MAX_SOURCE_PIXELS: Long = 64_000_000L
        const val MAX_DECODE_PIXELS: Long = 8_000_000L
    }
}

data class WallpaperSource(
    val id: String,
    val displayName: String,
    val uri: String,
    val declaredSizeBytes: Long? = null,
    val fromCatalogCover: Boolean = false
) {
    init {
        require(id.isNotBlank()) { "Source id must not be blank" }
        require(uri.isNotBlank()) { "Source uri must not be blank" }
    }
}

data class CatalogCoverItem(
    val bookId: String,
    val title: String,
    val author: String?,
    val coverUri: String
) {
    init {
        require(bookId.isNotBlank()) { "bookId must not be blank" }
        require(coverUri.isNotBlank()) { "coverUri must not be blank" }
    }

    fun toWallpaperSource(): WallpaperSource = WallpaperSource(
        id = "cover:$bookId",
        displayName = title.ifBlank { bookId },
        uri = coverUri,
        declaredSizeBytes = null,
        fromCatalogCover = true
    )
}

fun interface WallpaperCoverSource {
    fun availableCovers(): List<CatalogCoverItem>
}

sealed interface WallpaperError {
    val message: String

    data object EmptyInput : WallpaperError {
        override val message: String = "Выбранный файл пуст."
    }

    data class InputTooLarge(
        val limitBytes: Long,
        val observedBytes: Long?
    ) : WallpaperError {
        override val message: String =
            "Исходный файл превышает лимит ${formatMegabytes(limitBytes)}."
    }

    data object CorruptedImage : WallpaperError {
        override val message: String = "Не удалось прочитать изображение. Файл повреждён или формат не поддерживается."
    }

    data class DimensionsTooLarge(
        val width: Int,
        val height: Int,
        val maxDimension: Int,
        val maxPixels: Long
    ) : WallpaperError {
        override val message: String =
            "Размер изображения ${width}×${height} превышает допустимый предел обработки."
    }

    data class OutputTooLarge(
        val actualBytes: Long,
        val limitBytes: Long
    ) : WallpaperError {
        override val message: String =
            "Готовая копия (${formatSize(actualBytes)}) превышает предел ${formatMegabytes(limitBytes)}."
    }

    data object AccessDenied : WallpaperError {
        override val message: String = "Нет доступа к выбранному файлу. Выберите изображение заново."
    }

    data object ReadFailed : WallpaperError {
        override val message: String = "Не удалось прочитать исходный файл."
    }

    data object WriteFailed : WallpaperError {
        override val message: String = "Не удалось сохранить копию. Предыдущие заставки не изменены."
    }

    data object Cancelled : WallpaperError {
        override val message: String = "Операция отменена."
    }
}

data class PreparedWallpaper(
    val slot: WallpaperSlot,
    val source: WallpaperSource,
    val mode: ScaleMode,
    val orientation: ExifOrientation,
    val sourceRawWidth: Int,
    val sourceRawHeight: Int,
    val sourceOrientedWidth: Int,
    val sourceOrientedHeight: Int,
    val sampleSize: Int,
    val outputWidth: Int,
    val outputHeight: Int,
    val outputBytesCount: Long,
    val mimeType: String,
    val sha256: String,
    val preview: WallpaperPreviewHandle,
    val payload: WallpaperEncodedPayload
) {
    fun releaseResources() {
        preview.release()
        payload.release()
    }
}

data class SavedWallpaperRecord(
    val slot: WallpaperSlot,
    val fileName: String,
    val uri: String,
    val relativeFolder: String,
    val mode: ScaleMode,
    val width: Int,
    val height: Int,
    val byteSize: Long,
    val sha256: String,
    val savedAtMillis: Long
) {
    init {
        require(fileName.isNotBlank()) { "fileName must not be blank" }
        require(uri.isNotBlank()) { "uri must not be blank" }
        require(width > 0 && height > 0) { "width and height must be positive" }
        require(byteSize > 0) { "byteSize must be positive" }
    }
}

enum class SlotPhase {
    IDLE,
    PROCESSING,
    PREVIEW_READY,
    SAVING,
    ERROR
}

data class SlotUiState(
    val slot: WallpaperSlot,
    val selectedMode: ScaleMode = ScaleMode.FIT,
    val phase: SlotPhase = SlotPhase.IDLE,
    val draft: PreparedWallpaper? = null,
    val saved: SavedWallpaperRecord? = null,
    val lastError: WallpaperError? = null,
    val activeOperationId: Long = 0L
) {
    val canSave: Boolean
        get() = phase == SlotPhase.PREVIEW_READY && draft != null

    val canCancel: Boolean
        get() = phase == SlotPhase.PROCESSING || phase == SlotPhase.PREVIEW_READY || phase == SlotPhase.SAVING

    val isBusy: Boolean
        get() = phase == SlotPhase.PROCESSING || phase == SlotPhase.SAVING
}

/**
 * Explicitly separates:
 * 1) exporting a prepared copy to user-accessible storage ([ExportedNotAssigned]),
 * 2) opening system wallpaper settings via DevicePort ([SettingsOpenedUnconfirmed]),
 * 3) manual fallback instructions when system wallpaper settings are unavailable or failed
 *    ([ManualRequired], [OpenFailed]).
 *
 * [confirmedSystemAssignment] is strictly false because InkHome cannot verify or confirm
 * system-level sleep/power-off wallpaper assignment through Android public APIs.
 */
sealed interface WallpaperHandoffState {
    val confirmedSystemAssignment: Boolean
        get() = false

    val manualPath: String
        get() = WallpaperStrings.MANUAL_SETTINGS_PATH

    data object Idle : WallpaperHandoffState

    data class ExportedNotAssigned(
        val slot: WallpaperSlot,
        val fileName: String,
        val relativeFolder: String
    ) : WallpaperHandoffState

    data class SettingsOpenedUnconfirmed(
        val slot: WallpaperSlot?,
        val fileName: String?,
        val relativeFolder: String?
    ) : WallpaperHandoffState

    data class ManualRequired(
        val slot: WallpaperSlot?,
        val fileName: String?,
        val relativeFolder: String?,
        val reason: String
    ) : WallpaperHandoffState

    data class OpenFailed(
        val slot: WallpaperSlot?,
        val fileName: String?,
        val relativeFolder: String?,
        val reason: String
    ) : WallpaperHandoffState
}

data class WallpaperUiState(
    val sleep: SlotUiState = SlotUiState(WallpaperSlot.SLEEP),
    val powerOff: SlotUiState = SlotUiState(WallpaperSlot.POWER_OFF),
    val handoff: WallpaperHandoffState = WallpaperHandoffState.Idle,
    val availableCovers: List<CatalogCoverItem> = emptyList(),
    val coverPickerSlot: WallpaperSlot? = null,
    val isDisposed: Boolean = false
) {
    fun slot(slot: WallpaperSlot): SlotUiState = when (slot) {
        WallpaperSlot.SLEEP -> sleep
        WallpaperSlot.POWER_OFF -> powerOff
    }

    fun withSlot(next: SlotUiState): WallpaperUiState = when (next.slot) {
        WallpaperSlot.SLEEP -> copy(sleep = next)
        WallpaperSlot.POWER_OFF -> copy(powerOff = next)
    }
}

object WallpaperStrings {
    val SCREEN_TITLE: String get() = I18n.tr("Заставки", "Wallpapers")
    val SUBTITLE: String get() = I18n.tr(
        "Отдельные монохромные копии для сна и выключения. Оригиналы не изменяются.",
        "Separate monochrome copies for sleep and power-off screens. Originals are never modified."
    )
    val ACTION_CLOSE: String get() = I18n.tr("Закрыть", "Close")
    val ACTION_PICK_FILE: String get() = I18n.tr("Выбрать файл", "Pick image")
    val ACTION_PICK_COVER: String get() = I18n.tr("Обложка книги", "Book cover")
    val ACTION_SAVE: String get() = I18n.tr("Сохранить копию", "Save copy")
    val ACTION_CANCEL: String get() = I18n.tr("Отмена", "Cancel")
    val ACTION_OPEN_SETTINGS: String get() = I18n.tr("Открыть «Обои»", "Open Wallpapers")
    val MANUAL_SETTINGS_PATH: String get() = I18n.tr("Опции → Обои", "Settings → Wallpaper")
    const val DEFAULT_RELATIVE_FOLDER = "Pictures/InkHome/Wallpaper"

    val STATUS_EMPTY: String get() = I18n.tr("Изображение не выбрано", "No image selected")
    val STATUS_PROCESSING: String get() = I18n.tr("Подготовка монохромной копии…", "Preparing monochrome copy…")
    val STATUS_PREVIEW: String get() = I18n.tr("Предпросмотр (не сохранено)", "Preview (not saved)")
    val STATUS_SAVING: String get() = I18n.tr("Сохранение копии…", "Saving copy…")
    val STATUS_SAVED: String get() = I18n.tr("Копия сохранена", "Copy saved")

    val COVER_PICKER_TITLE: String get() = I18n.tr("Выберите обложку из каталога", "Choose a cover from library")
    val COVER_PICKER_EMPTY: String get() = I18n.tr("В каталоге нет доступных обложек.", "No book covers available in library.")
    val HANDOFF_TITLE: String get() = I18n.tr("Назначение на устройстве", "System assignment")
    val HANDOFF_IDLE_HINT: String get() = I18n.tr(
        "Сохраните копию и откройте системный раздел обоев. Выберите изображение для нужного режима вручную.",
        "Save a copy and open system wallpaper settings. Assign the image to your desired screen manually."
    )

    fun formatHandoffMessage(state: WallpaperHandoffState): String = when (state) {
        WallpaperHandoffState.Idle -> HANDOFF_IDLE_HINT
        is WallpaperHandoffState.ExportedNotAssigned -> I18n.tr(
            "Копия для «${state.slot.title}» сохранена: ${state.fileName} (${state.relativeFolder}). " +
                "Заставка ещё не назначена — откройте «Обои» или «$MANUAL_SETTINGS_PATH».",
            "Copy for \"${state.slot.title}\" saved: ${state.fileName} (${state.relativeFolder}). " +
                "Not assigned yet — open Wallpapers or \"$MANUAL_SETTINGS_PATH\"."
        )
        is WallpaperHandoffState.SettingsOpenedUnconfirmed -> {
            val filePart = state.fileName?.let {
                val folderPart = state.relativeFolder?.let { f -> I18n.tr(" в $f", " in $f") }.orEmpty()
                I18n.tr(" Выберите файл $it$folderPart.", " Select $it$folderPart.")
            }.orEmpty()
            I18n.tr(
                "В системных настройках откройте «Обои».$filePart Фактическое назначение подтверждается в системе.",
                "Open Wallpaper in system settings.$filePart Assignment is confirmed by the system."
            )
        }
        is WallpaperHandoffState.ManualRequired -> {
            val filePart = state.fileName?.let {
                val folderPart = state.relativeFolder?.let { f -> " ($f)" }.orEmpty()
                I18n.tr(" Файл: $it$folderPart.", " File: $it$folderPart.")
            }.orEmpty()
            I18n.tr(
                "Переход недоступен: ${state.reason}. Назначьте вручную: «$MANUAL_SETTINGS_PATH».$filePart",
                "Direct shortcut unavailable: ${state.reason}. Assign manually via \"$MANUAL_SETTINGS_PATH\".$filePart"
            )
        }
        is WallpaperHandoffState.OpenFailed -> {
            val filePart = state.fileName?.let {
                val folderPart = state.relativeFolder?.let { f -> " ($f)" }.orEmpty()
                I18n.tr(" Файл: $it$folderPart.", " File: $it$folderPart.")
            }.orEmpty()
            I18n.tr(
                "Не удалось открыть раздел обоев: ${state.reason}. Откройте вручную: «$MANUAL_SETTINGS_PATH».$filePart",
                "Failed to open wallpaper settings: ${state.reason}. Open manually via \"$MANUAL_SETTINGS_PATH\".$filePart"
            )
        }
    }
}

internal fun formatMegabytes(bytes: Long): String {
    val mb = bytes / 1_000_000.0
    return if (bytes % 1_000_000L == 0L) {
        "${bytes / 1_000_000L} МБ"
    } else {
        String.format(Locale.US, "%.1f МБ", mb)
    }
}

internal fun formatSize(bytes: Long): String = when {
    bytes >= 1_000_000L -> String.format(Locale.US, "%.2f МБ", bytes / 1_000_000.0)
    bytes >= 1_000L -> "${(bytes + 500L) / 1_000L} КБ"
    else -> "$bytes Б"
}
