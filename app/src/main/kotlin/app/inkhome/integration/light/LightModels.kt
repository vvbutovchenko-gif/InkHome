package app.inkhome.integration.light

import app.inkhome.contracts.ActionResult
import app.inkhome.feature.panel.ActionAvailability
import app.inkhome.feature.panel.PanelActionKey
import app.inkhome.feature.panel.PanelCapabilities
import app.inkhome.i18n.I18n
import kotlin.math.abs

/**
 * Confirmed or unknown power state of the device frontlight.
 * Explicitly separates [OFF] from [UNKNOWN] so read errors or unverified raw readings
 * are never treated as an intentional turn-off.
 */
enum class LightPowerState {
    ON,
    OFF,
    UNKNOWN
}

enum class LightObservationSource {
    SYSTEM_READ,
    EXTERNAL_CHANGE,
    LOCAL_COMMAND,
    UNKNOWN
}

/**
 * Optional warm/cold frontlight channel snapshot when a firmware exposes separate channels.
 * When [couplingConfirmed] is false, direct single-slider writes must not overwrite the
 * channel balance.
 */
data class LightChannelInfo(
    val warm: Int? = null,
    val cold: Int? = null,
    val couplingConfirmed: Boolean = false
)

/**
 * Optional firmware light profile (for example MEE OS presets) and channel state.
 */
data class LightProfileInfo(
    val name: String? = null,
    val channels: LightChannelInfo? = null
)

/**
 * Raw unnormalized reading from the underlying Android/firmware gateway.
 * Keeps [rawValue], [brightnessMode], [powerFlag], [profile], and [readError] separate
 * so unverified device units are never confused with normalized percentages.
 */
data class RawLightReading(
    val rawValue: Int? = null,
    val brightnessMode: Int? = null,
    val powerFlag: LightPowerState = LightPowerState.UNKNOWN,
    val profile: LightProfileInfo? = null,
    val firmwareId: String? = null,
    val observedAtMillis: Long = 0L,
    val readError: String? = null
) {
    val hasError: Boolean get() = !readError.isNullOrBlank()
}

data class ScalePoint(
    val percent: Int,
    val rawValue: Int
) {
    init {
        require(percent in 1..100) { "ScalePoint.percent must be in 1..100" }
        require(rawValue >= 0) { "ScalePoint.rawValue must be >= 0" }
    }
}

data class ScaleConversion(
    val targetRaw: Int,
    val appliedPercent: Int
) {
    init {
        require(targetRaw >= 0) { "targetRaw must be >= 0" }
        require(appliedPercent in 1..100) { "appliedPercent must be in 1..100" }
    }
}

/**
 * Isolated conversion contract between normalized UI percentages (1..100) and
 * firmware-specific raw values. Bound strictly to a confirmed device model and firmware.
 */
interface LightScale {
    val scaleId: String
    val supportedModel: String
    val supportedFirmware: String
    val supportsExplicitOffFlag: Boolean
    val rawOffValue: Int?

    fun matches(model: String?, firmwareId: String?): Boolean

    /**
     * Converts a raw reading to 0..100% only if the reading is valid for this scale.
     * Returns null when the raw value is out of bounds or cannot be safely interpreted.
     */
    fun rawToPercent(rawValue: Int, powerFlag: LightPowerState): Int?

    /**
     * Converts a positive UI request (1..100%) to the nearest valid discrete hardware step.
     * Must never map a positive request to OFF.
     */
    fun percentToRaw(percent: Int): ScaleConversion
}

/**
 * Monotonic piecewise-discrete table scale bound to a specific model and firmware.
 *
 * Rounding rule:
 * - [percentToRaw] picks the discrete [ScalePoint] minimizing `abs(point.percent - percent)`.
 * - Ties break upward (higher positive step) so small positive requests never round down to OFF.
 * - [rawToPercent] accepts raw values strictly within `[minRaw, maxRaw]` (or [rawOffValue] when
 *   explicitly configured) and maps monotonically to the nearest discrete step (ties breaking upward).
 */
class MonotonicTableLightScale(
    override val scaleId: String,
    override val supportedModel: String,
    override val supportedFirmware: String,
    steps: List<ScalePoint>,
    override val supportsExplicitOffFlag: Boolean = true,
    override val rawOffValue: Int? = null
) : LightScale {
    val steps = steps.toList()

    init {
        require(scaleId.isNotBlank()) { "scaleId must not be blank" }
        require(supportedModel.isNotBlank()) { "supportedModel must not be blank" }
        require(supportedFirmware.isNotBlank()) { "supportedFirmware must not be blank" }
        require(steps.isNotEmpty()) { "steps must not be empty" }
        for (i in 1 until steps.size) {
            require(steps[i].percent > steps[i - 1].percent) {
                "steps.percent must be strictly increasing"
            }
            require(steps[i].rawValue > steps[i - 1].rawValue) {
                "Scale raw values must be strictly increasing"
            }
        }
        if (rawOffValue != null) {
            require(rawOffValue >= 0)
            require(steps.none { it.rawValue == rawOffValue }) {
                "rawOffValue must not collide with any positive scale step"
            }
        }
    }

    private val minRaw: Int = steps.first().rawValue
    private val maxRaw: Int = steps.last().rawValue

    override fun matches(model: String?, firmwareId: String?): Boolean {
        if (model.isNullOrBlank() || firmwareId.isNullOrBlank()) return false
        return model == supportedModel && firmwareId == supportedFirmware
    }

    override fun rawToPercent(rawValue: Int, powerFlag: LightPowerState): Int? {
        if (powerFlag == LightPowerState.OFF) return 0
        if (rawOffValue != null && rawValue == rawOffValue) return 0
        if (rawValue < minRaw || rawValue > maxRaw) return null

        var best = steps.first()
        var bestDist = abs(best.rawValue - rawValue)
        for (i in 1 until steps.size) {
            val candidate = steps[i]
            val dist = abs(candidate.rawValue - rawValue)
            if (dist < bestDist || (dist == bestDist && candidate.percent > best.percent)) {
                best = candidate
                bestDist = dist
            }
        }
        return best.percent
    }

    override fun percentToRaw(percent: Int): ScaleConversion {
        val clamped = percent.coerceIn(1, 100)
        var best = steps.first()
        var bestDist = abs(best.percent - clamped)
        for (i in 1 until steps.size) {
            val candidate = steps[i]
            val dist = abs(candidate.percent - clamped)
            if (dist < bestDist || (dist == bestDist && candidate.percent > best.percent)) {
                best = candidate
                bestDist = dist
            }
        }
        return ScaleConversion(targetRaw = best.rawValue, appliedPercent = best.percent)
    }
}

/**
 * Latest session observation of device frontlight state.
 * Distinct from [LightPreference], which stores the user's persisted intent.
 */
data class LightObservation(
    val power: LightPowerState = LightPowerState.UNKNOWN,
    val percent: Int? = null,
    val rawValue: Int? = null,
    val brightnessMode: Int? = null,
    val profile: LightProfileInfo? = null,
    val source: LightObservationSource = LightObservationSource.UNKNOWN,
    val observedAtMillis: Long = 0L,
    val isFresh: Boolean = false,
    val diagnosticError: String? = null
) {
    init {
        require(percent == null || percent in 0..100) {
            "percent must be null or in 0..100"
        }
    }
}

/**
 * Minimal persisted preference stored in app-private SharedPreferences.
 * [lastNonZeroPercent] is preserved across intentional turn-off so turning back ON
 * restores the last confirmed positive level.
 */
data class LightPreference(
    val lastNonZeroPercent: Int? = null,
    val desiredPower: LightPowerState = LightPowerState.UNKNOWN,
    val scaleId: String? = null,
    val firmwareId: String? = null,
    val lastBootRestoreId: String? = null
) {
    init {
        require(lastNonZeroPercent == null || lastNonZeroPercent in 1..100) {
            "lastNonZeroPercent must be null or in 1..100"
        }
    }
}

/**
 * Live capability assessment separating reading, power detection, direct writing,
 * and opening a verified system light regulator.
 */
data class LightCapabilitiesReport(
    val canReadRaw: Boolean,
    val canReadPercent: Boolean,
    val canDetectPower: Boolean,
    val canWriteDirect: Boolean,
    val canOpenSystemPanel: Boolean,
    val writeSettingsGranted: Boolean,
    val scaleVerified: Boolean,
    val panelTargets: List<String> = emptyList(),
    val reason: String,
    val fallbackHint: String = LightStrings.FALLBACK_TOP_BAR_HINT,
    val canSwitchOff: Boolean = canWriteDirect && canDetectPower
) {
    /**
     * `SET_LIGHT` must never use `SETTINGS_ONLY`, because `PanelCapabilities.isInteractive`
     * treats `SETTINGS_ONLY` as interactive and would enable the slider.
     */
    val setLightAvailability: ActionAvailability
        get() = if (canWriteDirect) ActionAvailability.AVAILABLE else ActionAvailability.UNAVAILABLE

    val lightPanelAvailability: ActionAvailability
        get() = if (canOpenSystemPanel) ActionAvailability.AVAILABLE else ActionAvailability.UNAVAILABLE

    /**
     * Updates only `SET_LIGHT` and `LIGHT_PANEL`, preserving all other keys (Wi-Fi, IH-09, etc.).
     */
    fun applyTo(current: PanelCapabilities): PanelCapabilities =
        current
            .withAvailability(PanelActionKey.SET_LIGHT, setLightAvailability)
            .withAvailability(PanelActionKey.LIGHT_PANEL, lightPanelAvailability)
}

/**
 * Rich local result for backlight commands.
 * Distinguishes confirmed hardware application from unconfirmed/pending dispatch,
 * system panel launch, permission denial, and user-level selection prompts.
 */
sealed interface LightCommandResult {
    data class Confirmed(
        val power: LightPowerState,
        val actualPercent: Int?,
        val rawValue: Int?,
        val profile: LightProfileInfo? = null
    ) : LightCommandResult

    data class Pending(
        val requestId: Long,
        val reason: String
    ) : LightCommandResult

    data class DispatchedUnconfirmed(
        val reason: String
    ) : LightCommandResult

    data class SettingsOpened(
        val target: String
    ) : LightCommandResult

    data class NeedUserSelection(
        val reason: String
    ) : LightCommandResult

    data class Unsupported(
        val reason: String,
        val fallbackHint: String = LightStrings.FALLBACK_TOP_BAR_HINT
    ) : LightCommandResult

    data class PermissionDenied(
        val reason: String
    ) : LightCommandResult

    data class Failure(
        val reason: String,
        val retryable: Boolean = false
    ) : LightCommandResult

    fun toActionResult(): ActionResult = when (this) {
        is Confirmed -> ActionResult.Done
        is SettingsOpened -> ActionResult.SettingsOpened
        is Unsupported -> ActionResult.Unsupported(reason)
        is PermissionDenied -> ActionResult.Failure(reason)
        is Pending -> ActionResult.Failure(reason)
        is DispatchedUnconfirmed -> ActionResult.Failure(reason)
        is NeedUserSelection -> ActionResult.Failure(reason)
        is Failure -> ActionResult.Failure(reason)
    }
}

/**
 * Decision produced for cold-boot restore evaluation (to be triggered by IH-04 / host
 * only under confirmed conditions, never via spontaneous background receivers).
 */
sealed interface BootRestoreDecision {
    data class NoAction(val reason: String) : BootRestoreDecision
    data class Deferred(val reason: String) : BootRestoreDecision
    data class CancelledByExternalChange(val reason: String) : BootRestoreDecision
    data class AlreadyRestoredForBoot(val bootId: String) : BootRestoreDecision
    data class Restored(val bootId: String, val appliedPercent: Int) : BootRestoreDecision
    data class Failed(val bootId: String, val result: LightCommandResult) : BootRestoreDecision
}

/**
 * Immutable snapshot of the backlight module state.
 */
data class LightState(
    val observation: LightObservation,
    val preference: LightPreference,
    val capabilities: LightCapabilitiesReport,
    val isVisible: Boolean = false,
    val isDisplayOff: Boolean = false,
    val pendingRequestId: Long? = null,
    val lastResult: LightCommandResult? = null
) {
    /**
     * Normalized percentage safe to display in UI (`PanelController.syncObservedLight`).
     * Returns `0` only when OFF is confirmed, `1..100` when ON and scale-verified, and `null`
     * whenever the level is unknown or unverified.
     */
    val uiLightPercent: Int?
        get() = when (observation.power) {
            LightPowerState.OFF -> 0
            LightPowerState.ON -> observation.percent
            LightPowerState.UNKNOWN -> null
        }
}

object LightStrings {
    val SCALE_UNVERIFIED: String get() = I18n.tr("Шкала подсветки E6 не подтверждена", "Frontlight scale is not verified")
    val DIRECT_WRITE_UNAVAILABLE: String get() = I18n.tr("Прямая регулировка подсветки недоступна", "Direct brightness control unavailable")
    val WRITE_PERMISSION_MISSING: String get() = I18n.tr("Нет системного доступа к яркости", "System brightness permission missing")
    val WRITE_PERMISSION_REVOKED: String get() = I18n.tr("Доступ к яркости отозван", "System brightness permission revoked")
    val PANEL_UNAVAILABLE: String get() = I18n.tr("Штатный регулятор недоступен из приложения", "System light panel unavailable")
    val PANEL_LAUNCH_DENIED: String get() = I18n.tr("Система запретила открыть регулятор света", "System denied opening light control")
    val PANEL_LAUNCH_ERROR: String get() = I18n.tr("Не удалось открыть регулятор света", "Could not open light control")
    val FALLBACK_TOP_BAR_HINT: String get() = I18n.tr(
        "Нажмите лампу в верхней строке (в полноэкранном режиме сначала смахните сверху).",
        "Tap the lamp icon in the system top bar (or swipe down in fullscreen)."
    )
    val NEED_USER_LEVEL: String get() = I18n.tr("Выберите уровень подсветки", "Choose a brightness level")
    val UNCONFIRMED_DISPATCH: String get() = I18n.tr("Команда отправлена, но изменение не подтверждено", "Command sent, but change was not confirmed")
    val PENDING_CONFIRMATION: String get() = I18n.tr("Ожидание подтверждения подсветки", "Waiting for brightness confirmation")
    val TIMEOUT_ERROR: String get() = I18n.tr("Не получено подтверждение изменения подсветки", "Timed out waiting for brightness confirmation")
    val CHANNEL_COUPLING_UNKNOWN: String get() = I18n.tr(
        "Запись заблокирована: не подтверждена связь с цветовыми каналами",
        "Write blocked: warm/cold channel coupling unconfirmed"
    )
    val UNKNOWN_STARTING_LEVEL: String get() = I18n.tr("Текущий уровень подсветки неизвестен", "Current brightness level unknown")
    val OFF_METHOD_UNVERIFIED: String get() = I18n.tr("Способ безопасного выключения подсветки не подтверждён", "Safe frontlight power-off method unverified")
    val WRITE_EXCEPTION: String get() = I18n.tr("Ошибка при изменении подсветки", "Error updating brightness")
    val BOOT_RESTORE_NOT_REQUIRED: String get() = I18n.tr("Восстановление после загрузки не требуется", "Boot brightness restore not required")
    val BOOT_RESTORE_NOT_READY: String get() = I18n.tr("Система ещё не готова к восстановлению подсветки", "System not ready to restore brightness")
    val BOOT_RESTORE_EXTERNAL: String get() = I18n.tr("Восстановление отменено из-за внешнего изменения", "Restore cancelled due to external brightness change")
}
