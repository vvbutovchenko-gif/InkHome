package app.inkhome.integration.device

import android.content.Context
import android.os.Build
import app.inkhome.feature.wallpaper.WallpaperLimits
import app.inkhome.i18n.I18n
import app.inkhome.integration.light.LightPowerState
import app.inkhome.integration.light.LightScale
import app.inkhome.integration.light.LightStrings
import app.inkhome.integration.light.MeebookLightAdapter
import app.inkhome.integration.light.ScaleConversion
import app.inkhome.integration.refresh.MeebookRefreshAdapter
import app.inkhome.integration.refresh.RefreshStrings
import kotlin.math.roundToInt

/**
 * Hardware/firmware family of an Android E-Ink reader (Android 9–15, API 28+, primary focus API 30+).
 */
enum class EinkDeviceFamily {
    MEEBOOK_BOYUE,
    ONYX_BOOX,
    BIGME,
    POCKETBOOK,
    GENERIC_ANDROID
}

/**
 * Pure value snapshot of Android Build fields so profile detection is 100% JVM-testable.
 */
data class DeviceFingerprint(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val display: String,
    val sdkInt: Int,
    val hasEinkFeature: Boolean = false
)

/**
 * Standard Android 1..255 linear `Settings.System.SCREEN_BRIGHTNESS` scale for non-E6 Android E-Ink
 * devices (other Meebook/Boyue models, Onyx BOOX, Bigme, PocketBook Android, generic Android).
 *
 * Still strictly requires `WRITE_SETTINGS` permission, `SCREEN_BRIGHTNESS_MODE_MANUAL`, and
 * readback confirmation inside [MeebookLightAdapter]. Never guesses a raw OFF value (`rawOffValue = null`).
 */
class GenericAndroidLinearLightScale(
    override val scaleId: String = "android-linear-1-255"
) : LightScale {
    override val supportedModel: String = "*"
    override val supportedFirmware: String = "*"
    override val supportsExplicitOffFlag: Boolean = false
    override val rawOffValue: Int? = null

    override fun matches(model: String?, firmwareId: String?): Boolean =
        !model.isNullOrBlank()

    override fun rawToPercent(rawValue: Int, powerFlag: LightPowerState): Int? {
        if (powerFlag == LightPowerState.OFF) return 0
        if (rawValue !in 1..255) return null
        return (1 + ((rawValue - 1) * 99.0 / 254.0).roundToInt()).coerceIn(1, 100)
    }

    override fun percentToRaw(percent: Int): ScaleConversion {
        val clamped = percent.coerceIn(1, 100)
        val raw = (1 + ((clamped - 1) * 254.0 / 99.0).roundToInt()).coerceIn(1, 255)
        return ScaleConversion(targetRaw = raw, appliedPercent = clamped)
    }
}

/**
 * Modular device profile isolating OEM-specific integrations (`MEE OS`, `Onyx`, `Bigme`,
 * `PocketBook`, or standard AOSP Android) behind safe fallbacks.
 */
data class EinkDeviceProfile(
    val family: EinkDeviceFamily,
    val profileId: String,
    val displayName: String,
    val systemSettingsTitle: String,
    val refreshFallbackHint: String,
    val lightFallbackHint: String,
    val trustedSettingsPackages: Set<String>,
    val preferredFileManagers: List<String>,
    val supportsSystemDisplayFallback: Boolean,
    val lightScale: LightScale
)

object EinkDeviceProfileRegistry {
    private val GENERIC_SCALE = GenericAndroidLinearLightScale()

    private val GENERIC_REFRESH_HINT: String get() = I18n.tr(
        "Используйте штатную кнопку обновления экрана или быструю панель вашего ридера.",
        "Use your reader's system refresh button or quick panel."
    )
    private val GENERIC_LIGHT_HINT: String get() = I18n.tr(
        "Отрегулируйте подсветку в верхней системной шторке или в настройках экрана устройства.",
        "Adjust brightness from the system shade or display settings."
    )

    private val COMMON_FILE_MANAGERS = listOf(
        "com.android.documentsui/com.android.documentsui.LauncherActivity",
        "com.google.android.documentsui/com.google.android.documentsui.LauncherActivity",
        "com.android.documentsui/com.android.documentsui.files.FilesActivity"
    )

    private val MEEBOOK_FILE_MANAGERS = listOf(
        "com.haoqing.app.hqreader/com.haoqing.app.hqreader.view.activity.LauncherTabFileActivity",
        "com.haoqing.app.fileCloud/com.haoqing.app.filecloud.MainActivity"
    ) + COMMON_FILE_MANAGERS

    private val ONYX_FILE_MANAGERS = listOf(
        "com.onyx.android.filemanager/com.onyx.android.filemanager.ui.MainActivity",
        "com.onyx/com.onyx.filemanager.MainActivity"
    ) + COMMON_FILE_MANAGERS

    private val BIGME_FILE_MANAGERS = listOf(
        "com.xrz.filemanager/com.xrz.filemanager.MainActivity"
    ) + COMMON_FILE_MANAGERS

    fun resolve(fp: DeviceFingerprint): EinkDeviceProfile {
        val mfg = fp.manufacturer.trim().lowercase()
        val brand = fp.brand.trim().lowercase()
        val model = fp.model.trim()
        val modelLower = model.lowercase()
        val display = fp.display.trim()
        val displayLower = display.lowercase()
        val combined = "$mfg $brand $modelLower $displayLower"

        if (MeebookLightAdapter.MEEBOOK_E6_SCALE.matches(model, display)) {
            return EinkDeviceProfile(
                family = EinkDeviceFamily.MEEBOOK_BOYUE,
                profileId = "meebook-e6-v2",
                displayName = "Meebook E6 (MEE OS)",
                systemSettingsTitle = I18n.tr("Настройки MEE OS", "MEE OS Settings"),
                refreshFallbackHint = RefreshStrings.FALLBACK_TOP_BAR_HINT,
                lightFallbackHint = LightStrings.FALLBACK_TOP_BAR_HINT,
                trustedSettingsPackages = setOf(
                    "com.haoqing.settings",
                    "com.haoqing.app.hqreader",
                    "com.android.settings"
                ),
                preferredFileManagers = MEEBOOK_FILE_MANAGERS,
                supportsSystemDisplayFallback = false,
                lightScale = MeebookLightAdapter.MEEBOOK_E6_SCALE
            )
        }

        if (containsAny(combined, "meebook", "boyue", "likebook", "haoqing", "meeos")) {
            return EinkDeviceProfile(
                family = EinkDeviceFamily.MEEBOOK_BOYUE,
                profileId = "meebook-boyue",
                displayName = "Meebook / Boyue (${model.ifBlank { "Android" }})",
                systemSettingsTitle = I18n.tr("Настройки MEE OS", "MEE OS Settings"),
                refreshFallbackHint = RefreshStrings.FALLBACK_TOP_BAR_HINT,
                lightFallbackHint = LightStrings.FALLBACK_TOP_BAR_HINT,
                trustedSettingsPackages = setOf(
                    "com.haoqing.settings",
                    "com.haoqing.app.hqreader",
                    "com.android.settings"
                ),
                preferredFileManagers = MEEBOOK_FILE_MANAGERS,
                supportsSystemDisplayFallback = true,
                lightScale = GENERIC_SCALE
            )
        }

        if (containsAny(combined, "onyx", "boox")) {
            return EinkDeviceProfile(
                family = EinkDeviceFamily.ONYX_BOOX,
                profileId = "onyx-boox",
                displayName = "Onyx BOOX (${model.ifBlank { "Android" }})",
                systemSettingsTitle = I18n.tr("Настройки системы", "System Settings"),
                refreshFallbackHint = GENERIC_REFRESH_HINT,
                lightFallbackHint = GENERIC_LIGHT_HINT,
                trustedSettingsPackages = setOf(
                    "com.android.settings",
                    "com.onyx",
                    "com.onyx.android.settings",
                    "com.onyx.settings"
                ),
                preferredFileManagers = ONYX_FILE_MANAGERS,
                supportsSystemDisplayFallback = true,
                lightScale = GENERIC_SCALE
            )
        }

        if (containsAny(combined, "bigme", "galy", "xreader", "xrz")) {
            return EinkDeviceProfile(
                family = EinkDeviceFamily.BIGME,
                profileId = "bigme",
                displayName = "Bigme (${model.ifBlank { "Android" }})",
                systemSettingsTitle = I18n.tr("Настройки системы", "System Settings"),
                refreshFallbackHint = GENERIC_REFRESH_HINT,
                lightFallbackHint = GENERIC_LIGHT_HINT,
                trustedSettingsPackages = setOf(
                    "com.android.settings",
                    "com.xrz.settings",
                    "com.bigme.settings"
                ),
                preferredFileManagers = BIGME_FILE_MANAGERS,
                supportsSystemDisplayFallback = true,
                lightScale = GENERIC_SCALE
            )
        }

        if (containsAny(combined, "pocketbook")) {
            return EinkDeviceProfile(
                family = EinkDeviceFamily.POCKETBOOK,
                profileId = "pocketbook-android",
                displayName = "PocketBook (${model.ifBlank { "Android" }})",
                systemSettingsTitle = I18n.tr("Настройки системы", "System Settings"),
                refreshFallbackHint = GENERIC_REFRESH_HINT,
                lightFallbackHint = GENERIC_LIGHT_HINT,
                trustedSettingsPackages = setOf(
                    "com.android.settings",
                    "com.pocketbook.settings"
                ),
                preferredFileManagers = COMMON_FILE_MANAGERS,
                supportsSystemDisplayFallback = true,
                lightScale = GENERIC_SCALE
            )
        }

        val label = if (fp.hasEinkFeature) {
            "Android E-Ink (${model.ifBlank { "generic" }})"
        } else {
            "Android (${model.ifBlank { "generic" }})"
        }
        return EinkDeviceProfile(
            family = EinkDeviceFamily.GENERIC_ANDROID,
            profileId = "generic-android",
            displayName = label,
            systemSettingsTitle = I18n.tr("Настройки Android", "Android Settings"),
            refreshFallbackHint = GENERIC_REFRESH_HINT,
            lightFallbackHint = GENERIC_LIGHT_HINT,
            trustedSettingsPackages = setOf("com.android.settings"),
            preferredFileManagers = COMMON_FILE_MANAGERS,
            supportsSystemDisplayFallback = true,
            lightScale = GENERIC_SCALE
        )
    }

    fun current(context: Context): EinkDeviceProfile {
        val hasEink = runCatching {
            context.applicationContext.packageManager.hasSystemFeature(MeebookRefreshAdapter.FEATURE_EINK)
        }.getOrDefault(false)
        return resolve(
            DeviceFingerprint(
                manufacturer = Build.MANUFACTURER.orEmpty(),
                brand = Build.BRAND.orEmpty(),
                model = Build.MODEL.orEmpty(),
                display = Build.DISPLAY.orEmpty().ifBlank { Build.FINGERPRINT.orEmpty() },
                sdkInt = Build.VERSION.SDK_INT,
                hasEinkFeature = hasEink
            )
        )
    }

    /**
     * Computes portrait target wallpaper dimensions for the current reader display.
     * Preserves exact `1072 x 1448` on Meebook E6 and falls back to E6 defaults if dimensions are invalid.
     */
    fun wallpaperTargetSize(widthPx: Int, heightPx: Int): Pair<Int, Int> {
        if (widthPx !in 320..4096 || heightPx !in 320..4096) {
            return WallpaperLimits.TARGET_WIDTH to WallpaperLimits.TARGET_HEIGHT
        }
        val portraitWidth = minOf(widthPx, heightPx)
        val portraitHeight = maxOf(widthPx, heightPx)
        return portraitWidth to portraitHeight
    }

    private fun containsAny(haystack: String, vararg needles: String): Boolean =
        needles.any { haystack.contains(it) }
}
