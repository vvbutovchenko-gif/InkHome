package app.inkhome.feature.panel

import app.inkhome.contracts.DeviceAction
import app.inkhome.i18n.I18n
import java.time.DayOfWeek
import java.time.Instant
import java.time.Month
import java.time.ZoneId

/**
 * Controls whether InkHome renders its own top action strip.
 *
 * Meebook E6 already displays a system top bar above apps with Home, Back,
 * Full Refresh, Light, Battery, Clock, and Recents. Keep [NATIVE_SYSTEM_BAR]
 * by default on E6 to avoid duplicating system controls.
 */
enum class TopBarMode {
    NATIVE_SYSTEM_BAR,
    EMBEDDED_BAR
}

enum class WifiStatus {
    ON,
    OFF,
    UNKNOWN
}

data class PanelStatus(
    val timeText: String,
    val dateText: String,
    val batteryPercent: Int? = null,
    val isCharging: Boolean = false,
    val wifiStatus: WifiStatus = WifiStatus.UNKNOWN,
    val observedAtMillis: Long = 0L
) {
    init {
        require(batteryPercent == null || batteryPercent in 0..100) {
            "batteryPercent must be null or in 0..100"
        }
        require(!timeText.contains(':') || timeText.count { it == ':' } == 1) {
            "timeText must not include seconds"
        }
    }
}

sealed interface RefreshInterval {
    data object Off : RefreshInterval
    data class Every(val transitions: Int) : RefreshInterval {
        init {
            require(transitions >= 1) { "transitions must be >= 1" }
        }
    }

    companion object {
        val PRESET_VALUES: List<Int> = listOf(3, 5, 10, 20)
        const val DEFAULT_INTERVAL: Int = 5
        const val DEFAULT_CUSTOM_INTERVAL: Int = 7
    }
}

sealed interface CustomIntervalParseResult {
    data class Valid(val transitions: Int) : CustomIntervalParseResult
    data class Invalid(val message: String) : CustomIntervalParseResult
}

fun parseCustomRefreshInterval(raw: String): CustomIntervalParseResult {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) {
        return CustomIntervalParseResult.Invalid(PanelStrings.CUSTOM_INTERVAL_EMPTY)
    }
    if (trimmed.startsWith("-")) {
        return CustomIntervalParseResult.Invalid(PanelStrings.CUSTOM_INTERVAL_MIN_ONE)
    }
    if (!trimmed.all { it in '0'..'9' }) {
        return CustomIntervalParseResult.Invalid(PanelStrings.CUSTOM_INTERVAL_INTEGER_ONLY)
    }
    val parsed = trimmed.toIntOrNull()
        ?: return CustomIntervalParseResult.Invalid(PanelStrings.CUSTOM_INTERVAL_OVERFLOW)
    if (parsed < 1) {
        return CustomIntervalParseResult.Invalid(PanelStrings.CUSTOM_INTERVAL_MIN_ONE)
    }
    return CustomIntervalParseResult.Valid(parsed)
}

enum class PanelActionKey {
    HOME,
    BACK,
    FULL_REFRESH,
    AUTO_REFRESH,
    REFRESH_SETTINGS,
    LIGHT_PANEL,
    RECENTS,
    SET_LIGHT,
    WIFI_SETTINGS,
    WALLPAPER_SETTINGS,
    SYSTEM_SETTINGS
}

enum class ActionAvailability {
    AVAILABLE,
    SETTINGS_ONLY,
    UNAVAILABLE
}

data class PanelCapabilities(
    val actions: Map<PanelActionKey, ActionAvailability> = defaultAllAvailable()
) {
    fun availabilityOf(key: PanelActionKey): ActionAvailability =
        actions[key] ?: ActionAvailability.UNAVAILABLE

    fun isInteractive(key: PanelActionKey): Boolean =
        availabilityOf(key) != ActionAvailability.UNAVAILABLE

    fun withAvailability(key: PanelActionKey, availability: ActionAvailability): PanelCapabilities =
        copy(actions = actions + (key to availability))

    companion object {
        fun defaultAllAvailable(): Map<PanelActionKey, ActionAvailability> =
            PanelActionKey.entries.associateWith { ActionAvailability.AVAILABLE }

        fun meebookE6Default(): PanelCapabilities = PanelCapabilities(
            mapOf(
                PanelActionKey.HOME to ActionAvailability.AVAILABLE,
                PanelActionKey.BACK to ActionAvailability.AVAILABLE,
                PanelActionKey.FULL_REFRESH to ActionAvailability.UNAVAILABLE,
                PanelActionKey.LIGHT_PANEL to ActionAvailability.AVAILABLE,
                PanelActionKey.RECENTS to ActionAvailability.AVAILABLE,
                PanelActionKey.SET_LIGHT to ActionAvailability.UNAVAILABLE,
                PanelActionKey.WIFI_SETTINGS to ActionAvailability.SETTINGS_ONLY,
                PanelActionKey.WALLPAPER_SETTINGS to ActionAvailability.SETTINGS_ONLY,
                PanelActionKey.SYSTEM_SETTINGS to ActionAvailability.SETTINGS_ONLY
            )
        )
    }
}

sealed interface PanelFeedback {
    data object None : PanelFeedback
    data class Info(val message: String) : PanelFeedback
    data class Unsupported(val action: DeviceAction, val reason: String) : PanelFeedback
    data class Failure(val action: DeviceAction, val reason: String) : PanelFeedback
}

data class PanelConfig(
    val topBarMode: TopBarMode = TopBarMode.NATIVE_SYSTEM_BAR,
    val lightStepPercent: Int = 5,
    val initialLightPercent: Int? = null,
    val initialRefreshInterval: RefreshInterval = RefreshInterval.Every(RefreshInterval.DEFAULT_INTERVAL),
    val initialCustomInterval: Int = RefreshInterval.DEFAULT_CUSTOM_INTERVAL,
    val capabilities: PanelCapabilities = PanelCapabilities()
) {
    companion object {
        // Only actions actually wired by MainActivity. The five native buttons belong to MEE OS.
        fun desktop(
            manual: Boolean = false,
            automatic: Boolean = false,
            settings: Boolean = false,
            wallpaper: Boolean = false
        ) = PanelConfig(
            capabilities = PanelCapabilities(buildMap {
                if (manual) put(PanelActionKey.FULL_REFRESH, ActionAvailability.AVAILABLE)
                if (automatic) put(PanelActionKey.AUTO_REFRESH, ActionAvailability.AVAILABLE)
                if (settings) put(PanelActionKey.REFRESH_SETTINGS, ActionAvailability.SETTINGS_ONLY)
                if (wallpaper) put(PanelActionKey.WALLPAPER_SETTINGS, ActionAvailability.AVAILABLE)
                put(PanelActionKey.WIFI_SETTINGS, ActionAvailability.SETTINGS_ONLY)
                put(PanelActionKey.SYSTEM_SETTINGS, ActionAvailability.SETTINGS_ONLY)
            })
        )
    }

    init {
        require(lightStepPercent in 1..50) { "lightStepPercent must be in 1..50" }
        require(initialLightPercent == null || initialLightPercent in 0..100) {
            "initialLightPercent must be null or in 0..100"
        }
        require(initialCustomInterval >= 1) { "initialCustomInterval must be >= 1" }
    }
}

data class PanelState(
    val topBarMode: TopBarMode,
    val isExpanded: Boolean,
    val isCustomIntervalDialogOpen: Boolean,
    val isScreenVisible: Boolean,
    val status: PanelStatus,
    val lightPercent: Int?,
    val refreshInterval: RefreshInterval,
    val lastCustomInterval: Int,
    val capabilities: PanelCapabilities,
    val feedback: PanelFeedback = PanelFeedback.None,
    val canSwitchLightOff: Boolean = false,
    val customIntervalError: String? = null,
    val systemRefreshManaged: Boolean = false,
    val systemRefreshFrequency: Int? = null
) {
    val showsStatus: Boolean get() = isExpanded || topBarMode == TopBarMode.EMBEDDED_BAR

    val isCustomIntervalSelected: Boolean
        get() = refreshInterval is RefreshInterval.Every &&
            refreshInterval.transitions !in RefreshInterval.PRESET_VALUES

    fun refreshSummaryText(): String = when (refreshInterval) {
        RefreshInterval.Off -> PanelStrings.REFRESH_MANUAL_ONLY
        is RefreshInterval.Every -> "${PanelStrings.REFRESH_INTERVAL_PREFIX}${refreshInterval.transitions}"
    }

    fun lightValueText(): String = when (lightPercent) {
        null -> PanelStrings.VALUE_UNKNOWN
        else -> "$lightPercent%"
    }

    fun batteryText(): String = when (val pct = status.batteryPercent) {
        null -> PanelStrings.VALUE_UNKNOWN
        else -> "$pct%"
    }

    fun wifiStatusText(): String = when (status.wifiStatus) {
        WifiStatus.ON -> PanelStrings.WIFI_ON
        WifiStatus.OFF -> PanelStrings.WIFI_OFF
        WifiStatus.UNKNOWN -> PanelStrings.WIFI_UNKNOWN
    }
}

interface RefreshIntervalStore {
    fun loadInterval(): RefreshInterval?
    fun loadLastCustom(): Int?
    fun save(interval: RefreshInterval, lastCustom: Int)
}

object PanelTimeFormatter {
    private val daysOfWeek = mapOf(
        DayOfWeek.MONDAY to "Понедельник",
        DayOfWeek.TUESDAY to "Вторник",
        DayOfWeek.WEDNESDAY to "Среда",
        DayOfWeek.THURSDAY to "Четверг",
        DayOfWeek.FRIDAY to "Пятница",
        DayOfWeek.SATURDAY to "Суббота",
        DayOfWeek.SUNDAY to "Воскресенье"
    )

    private val monthsGenitive = mapOf(
        Month.JANUARY to "января",
        Month.FEBRUARY to "февраля",
        Month.MARCH to "марта",
        Month.APRIL to "апреля",
        Month.MAY to "мая",
        Month.JUNE to "июня",
        Month.JULY to "июля",
        Month.AUGUST to "августа",
        Month.SEPTEMBER to "сентября",
        Month.OCTOBER to "октября",
        Month.NOVEMBER to "ноября",
        Month.DECEMBER to "декабря"
    )

    private val daysOfWeekEn = mapOf(
        DayOfWeek.MONDAY to "Monday",
        DayOfWeek.TUESDAY to "Tuesday",
        DayOfWeek.WEDNESDAY to "Wednesday",
        DayOfWeek.THURSDAY to "Thursday",
        DayOfWeek.FRIDAY to "Friday",
        DayOfWeek.SATURDAY to "Saturday",
        DayOfWeek.SUNDAY to "Sunday"
    )

    private val monthsEn = mapOf(
        Month.JANUARY to "January",
        Month.FEBRUARY to "February",
        Month.MARCH to "March",
        Month.APRIL to "April",
        Month.MAY to "May",
        Month.JUNE to "June",
        Month.JULY to "July",
        Month.AUGUST to "August",
        Month.SEPTEMBER to "September",
        Month.OCTOBER to "October",
        Month.NOVEMBER to "November",
        Month.DECEMBER to "December"
    )

    fun formatTime(epochMillis: Long, zoneId: ZoneId = ZoneId.systemDefault()): String {
        val dt = Instant.ofEpochMilli(epochMillis).atZone(zoneId)
        val hh = dt.hour.toString().padStart(2, '0')
        val mm = dt.minute.toString().padStart(2, '0')
        return "$hh:$mm"
    }

    fun formatDate(epochMillis: Long, zoneId: ZoneId = ZoneId.systemDefault()): String {
        val dt = Instant.ofEpochMilli(epochMillis).atZone(zoneId)
        return if (I18n.isRussian) {
            val weekday = daysOfWeek.getValue(dt.dayOfWeek)
            val month = monthsGenitive.getValue(dt.month)
            "$weekday, ${dt.dayOfMonth} $month"
        } else {
            val weekday = daysOfWeekEn.getValue(dt.dayOfWeek)
            val month = monthsEn.getValue(dt.month)
            "$weekday, $month ${dt.dayOfMonth}"
        }
    }
}

object PanelStrings {
    val TITLE_CONTROL: String get() = I18n.tr("Экран", "Screen")
    val ACTION_HOME: String get() = I18n.tr("Домой", "Home")
    val ACTION_BACK: String get() = I18n.tr("Назад", "Back")
    val ACTION_REFRESH: String get() = I18n.tr("Обновить экран", "Refresh screen")
    val ACTION_LIGHT: String get() = I18n.tr("Свет", "Light")
    val ACTION_RECENTS: String get() = I18n.tr("Задачи", "Recents")
    val ACTION_SETTINGS: String get() = I18n.tr("Настройки", "Settings")
    val ACTION_COLLAPSE: String get() = I18n.tr("Свернуть", "Collapse")
    val ACTION_OPEN_SHADE: String get() = I18n.tr("Открыть настройки экрана", "Open screen settings")

    val SECTION_LIGHT: String get() = I18n.tr("Подсветка", "Frontlight")
    val LIGHT_DECREASE: String get() = I18n.tr("Уменьшить подсветку", "Decrease brightness")
    val LIGHT_INCREASE: String get() = I18n.tr("Увеличить подсветку", "Increase brightness")
    val LIGHT_OPEN_SYSTEM: String get() = I18n.tr("Разрешить", "Allow")
    val LIGHT_UNAVAILABLE_HINT: String get() = I18n.tr(
        "Разрешите изменение системных настроек для регулировки подсветки",
        "Allow modifying system settings to adjust brightness"
    )

    val SECTION_REFRESH: String get() = I18n.tr("Полное обновление", "Full refresh")
    val REFRESH_INTERVAL_PREFIX: String get() = I18n.tr("Интервал в переходах · ", "Refresh interval · ")
    val REFRESH_MANUAL_ONLY: String get() = I18n.tr("Только вручную", "Manual only")
    val REFRESH_OFF: String get() = I18n.tr("Выкл.", "Off")
    val REFRESH_CUSTOM: String get() = I18n.tr("Своё число", "Custom")

    val CUSTOM_DIALOG_TITLE: String get() = I18n.tr("Свой интервал", "Custom interval")
    val CUSTOM_DIALOG_HINT: String get() = I18n.tr("Число переходов от 1", "Transitions count (min 1)")
    val CUSTOM_DIALOG_CANCEL: String get() = I18n.tr("Отмена", "Cancel")
    val CUSTOM_DIALOG_APPLY: String get() = I18n.tr("Применить", "Apply")
    val CUSTOM_INTERVAL_EMPTY: String get() = I18n.tr("Введите целое число от 1", "Enter an integer from 1")
    val CUSTOM_INTERVAL_MIN_ONE: String get() = I18n.tr("Число должно быть не меньше 1", "Must be at least 1")
    val CUSTOM_INTERVAL_INTEGER_ONLY: String get() = I18n.tr("Допустимы только целые числа", "Integers only")
    val CUSTOM_INTERVAL_OVERFLOW: String get() = I18n.tr("Слишком большое число", "Number is too large")

    val BUTTON_WIFI: String get() = "Wi-Fi"
    val BUTTON_WALLPAPER: String get() = I18n.tr("Заставки", "Wallpapers")
    val WIFI_ON: String get() = I18n.tr("Wi-Fi вкл.", "Wi-Fi on")
    val WIFI_OFF: String get() = I18n.tr("Wi-Fi выкл.", "Wi-Fi off")
    val WIFI_UNKNOWN: String get() = I18n.tr("Сеть неизвестна", "Network unknown")
    const val VALUE_UNKNOWN = "—"

    val FEEDBACK_SETTINGS_OPENED: String get() = I18n.tr("Открыты системные настройки", "System settings opened")
}
