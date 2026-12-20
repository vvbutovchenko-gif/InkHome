package app.inkhome.integration.settings

import app.inkhome.contracts.ActionResult
import app.inkhome.contracts.Section
import app.inkhome.i18n.I18n

/**
 * Intent action constants for Meebook E6 (MEE OS, Android 11 API 30) and standard
 * Android settings screens handled by IH-11.
 */
object SettingsActions {
    const val ACTION_POWER_SETTINGS: String = "com.haoqing.action.POWER_SETTINGS"
    const val ACTION_GESTURE_SETTING: String = "com.haoqing.action.GESTURE_SETTING"
    const val ACTION_GESTURE_SETTING1: String = "com.haoqing.action.GESTURE_SETTING1"
    const val ACTION_KEY_SETTING: String = "com.haoqing.action.KEY_SETTING"
    const val ACTION_KEY_CUSTOMIZATION: String = "com.haoqing.action.KEY_CUSTOMIZATION"
    const val ACTION_WALLPAPER_SETTINGS: String = "android.settings.WALLPAPER_SETTINGS"
    const val ACTION_WALLPAPER_SELECTION: String = "com.haoqing.action.WALLPAPER_SELECTION"
    const val ACTION_WIFI_PANEL: String = "android.settings.panel.action.WIFI"
    const val ACTION_WIFI_SETTINGS: String = "android.settings.WIFI_SETTINGS"
    const val ACTION_HOME_SETTINGS: String = "android.settings.HOME_SETTINGS"
    const val ACTION_DISPLAY_SETTINGS: String = "android.settings.DISPLAY_SETTINGS"
    const val ACTION_SYSTEM_SETTINGS: String = "android.settings.SETTINGS"
}

/**
 * Trusted system package allowlists for settings targets.
 * Non-system applications and packages outside these sets are never launched.
 */
object SettingsTrustedPackages {
    val MEE_OS_PACKAGES: Set<String> = setOf(
        "com.haoqing.settings",
        "com.haoqing.app.hqreader",
        "com.android.settings"
    )

    val SYSTEM_SETTINGS_PACKAGES: Set<String> = setOf(
        "com.android.settings",
        "com.haoqing.settings",
        "com.android.systemui",
        "com.haoqing.systemui"
    )

    val HOME_SETTINGS_PACKAGES: Set<String> = SYSTEM_SETTINGS_PACKAGES + setOf(
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller"
    )

    val WALLPAPER_PACKAGES: Set<String> = setOf(
        "com.haoqing.wallpaper",
        "com.android.settings",
        "com.haoqing.settings",
        "com.haoqing.app.hqreader",
        "com.android.wallpaperpicker",
        "com.android.wallpaper.livepicker"
    )
}

data class SettingsCandidateSpec(
    val action: String,
    val allowedPackages: Set<String>
)

/**
 * Metadata for a single Activity returned by PackageManager for a settings Intent action.
 */
data class ResolvedSettingsTarget(
    val action: String,
    val packageName: String,
    val className: String,
    val exported: Boolean,
    val enabled: Boolean,
    val isSystemApp: Boolean,
    val requiredPermission: String? = null,
    val permissionGranted: Boolean = true,
    val priority: Int = 0
) {
    val componentLabel: String get() = "$packageName/$className"
}

enum class TargetRejectionReason {
    BLANK_COMPONENT,
    RESOLVER_STUB,
    DISABLED,
    NOT_EXPORTED,
    NOT_SYSTEM_APP,
    UNTRUSTED_PACKAGE,
    PERMISSION_REQUIRED
}

enum class SettingsLaunchOutcome {
    LAUNCHED,
    NOT_FOUND,
    SECURITY_DENIED,
    ERROR
}

enum class CandidateAttemptStatus {
    LAUNCHED,
    NO_MATCH,
    REJECTED,
    AMBIGUOUS,
    LAUNCH_NOT_FOUND,
    LAUNCH_SECURITY_DENIED,
    LAUNCH_ERROR
}

data class SettingsCandidateAttempt(
    val action: String,
    val isFallback: Boolean,
    val status: CandidateAttemptStatus,
    val component: String? = null,
    val rejectionReasons: List<TargetRejectionReason> = emptyList(),
    val matchedCount: Int = 0
)

enum class SettingsOpenOutcome {
    DIRECT_OPENED,
    FALLBACK_SETTINGS_OPENED,
    UNAVAILABLE,
    PERMISSION_DENIED,
    LAUNCH_FAILED
}

/**
 * Structured outcome of attempting to open a system settings [section].
 *
 * Note: [ActionResult.SettingsOpened] only means the settings screen was launched;
 * it never confirms that a system setting or hardware parameter was modified.
 */
data class SettingsOpenResult(
    val section: Section,
    val outcome: SettingsOpenOutcome,
    val actionResult: ActionResult,
    val launchedAction: String? = null,
    val launchedComponent: String? = null,
    val usedFallback: Boolean = false,
    val hint: String? = null,
    val attempts: List<SettingsCandidateAttempt> = emptyList()
)

enum class SectionAvailability {
    DIRECT_AVAILABLE,
    FALLBACK_ONLY,
    UNAVAILABLE
}

data class SectionProbeReport(
    val section: Section,
    val availability: SectionAvailability,
    val directAction: String? = null,
    val directComponent: String? = null,
    val fallbackComponent: String? = null,
    val ambiguousActions: List<String> = emptyList(),
    val note: String = ""
)

/**
 * Strictly read-only diagnostic snapshot of power-related system settings.
 *
 * InkHome never writes sleep/shutdown timers and never treats raw `shutdown_timeout`
 * (e.g. `30` observed on E6) as confirmed minutes or confirmed countdown origin.
 */
data class PowerObservation(
    val screenOffTimeoutMs: Int? = null,
    val shutdownTimeoutRaw: Int? = null,
    val shutdownTimeoutUnitsConfirmed: Boolean = false,
    val shutdownTimeoutOriginConfirmed: Boolean = false,
    val readError: String? = null
)

object SettingsStrings {
    val FALLBACK_POWER: String get() = I18n.tr(
        "Прямой переход к питанию недоступен. Откройте «Опции → Питание» в настройках.",
        "Direct power settings unavailable. Open Power in system settings."
    )
    val FALLBACK_GESTURES: String get() = I18n.tr(
        "Прямой переход к жестам недоступен. Откройте раздел жестов в настройках.",
        "Direct gesture settings unavailable. Open Gestures in system settings."
    )
    val FALLBACK_KEYS: String get() = I18n.tr(
        "Прямой переход к кнопкам недоступен. Откройте раздел кнопок в настройках.",
        "Direct key settings unavailable. Open Buttons/Keys in system settings."
    )
    val FALLBACK_WALLPAPER: String get() = I18n.tr(
        "Прямой переход к заставкам недоступен. Откройте раздел заставок в настройках.",
        "Direct wallpaper settings unavailable. Open Wallpapers in system settings."
    )
    val FALLBACK_WIFI: String get() = I18n.tr(
        "Прямой переход к Wi-Fi недоступен. Откройте раздел Wi-Fi в настройках.",
        "Direct Wi-Fi settings unavailable. Open Wi-Fi in system settings."
    )
    val FALLBACK_HOME: String get() = I18n.tr(
        "Прямой переход к выбору главного экрана недоступен. Откройте приложения по умолчанию в настройках.",
        "Direct Home settings unavailable. Open Default Apps in system settings."
    )
    val FALLBACK_GENERIC: String get() = I18n.tr(
        "Прямой переход недоступен. Открыты системные настройки.",
        "Direct section unavailable. Opened system settings."
    )

    val UNAVAILABLE_NO_FALLBACK: String get() = I18n.tr(
        "Раздел и системные настройки недоступны на этом устройстве.",
        "Section and system settings are unavailable on this device."
    )
    val AMBIGUOUS_NO_FALLBACK: String get() = I18n.tr(
        "Найдено несколько системных экранов. Выберите раздел в настройках устройства.",
        "Multiple system screens found. Choose the section in device settings."
    )
    val PERMISSION_DENIED_NO_FALLBACK: String get() = I18n.tr(
        "Система ограничила доступ к разделу и к системным настройкам.",
        "System restricted access to this settings section."
    )
    val LAUNCH_FAILED_NO_FALLBACK: String get() = I18n.tr(
        "Не удалось открыть раздел или системные настройки.",
        "Failed to open settings screen."
    )
    val REFRESH_DELEGATED_ONLY: String get() = I18n.tr(
        "Раздел обновления экрана обслуживается модулем обновления.",
        "Refresh settings are handled by the refresh module."
    )

    fun fallbackHintFor(section: Section): String = when (section) {
        Section.POWER -> FALLBACK_POWER
        Section.GESTURES -> FALLBACK_GESTURES
        Section.KEYS -> FALLBACK_KEYS
        Section.WALLPAPER -> FALLBACK_WALLPAPER
        Section.WIFI -> FALLBACK_WIFI
        Section.HOME -> FALLBACK_HOME
        Section.SYSTEM -> FALLBACK_GENERIC
        Section.REFRESH -> REFRESH_DELEGATED_ONLY
    }
}
