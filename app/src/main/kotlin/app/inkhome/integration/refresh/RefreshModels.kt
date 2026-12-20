package app.inkhome.integration.refresh

import app.inkhome.contracts.ActionResult
import app.inkhome.feature.panel.RefreshInterval
import app.inkhome.i18n.I18n
import java.util.concurrent.atomic.AtomicLong

enum class TransitionKind {
    SCREEN_CHANGE,
    LIBRARY_PAGE_CHANGE
}

/**
 * Represents one completed UI transition inside InkHome.
 *
 * [id] is a strictly positive monotonic session sequence number. Duplicate deliveries
 * of the same transition carry the same [id] and are ignored in O(1) memory.
 */
data class TransitionEvent(
    val id: Long,
    val kind: TransitionKind,
    val target: String = ""
) {
    init {
        require(id > 0L) { "TransitionEvent.id must be positive" }
    }
}

/**
 * Process-scoped monotonic sequence generator for completed InkHome transitions.
 * Never persists transitions to disk.
 */
class SessionTransitionIds(initial: Long = 0L) {
    private val counter = AtomicLong(initial)

    fun nextId(): Long = counter.incrementAndGet()

    fun current(): Long = counter.get()
}

enum class RefreshTrigger {
    MANUAL,
    AUTOMATIC
}

/**
 * Rich internal outcome for E-Ink refresh operations.
 *
 * Separates confirmed hardware execution from unconfirmed dispatch, settings UI launch,
 * unavailability, and transient errors so callers never treat dispatch or settings as [ActionResult.Done].
 */
sealed interface RefreshExecutionResult {
    data class Confirmed(val mechanism: String) : RefreshExecutionResult

    data class DispatchedUnconfirmed(
        val mechanism: String,
        val reason: String
    ) : RefreshExecutionResult

    data class SettingsOpened(val target: String) : RefreshExecutionResult

    data class Unsupported(
        val reason: String,
        val fallbackHint: String = RefreshStrings.FALLBACK_TOP_BAR_HINT
    ) : RefreshExecutionResult

    data class Failure(
        val reason: String,
        val retryable: Boolean = true
    ) : RefreshExecutionResult

    fun toActionResult(): ActionResult = when (this) {
        is Confirmed -> ActionResult.Done
        is DispatchedUnconfirmed -> ActionResult.Unsupported(reason)
        is SettingsOpened -> ActionResult.SettingsOpened
        is Unsupported -> ActionResult.Unsupported("$reason. $fallbackHint")
        is Failure -> ActionResult.Failure(reason)
    }
}

enum class RefreshCapability {
    CONFIRMED,
    UNCONFIRMED_DISPATCH_ONLY,
    SETTINGS_ONLY,
    UNAVAILABLE
}

data class RefreshProbeReport(
    val manualInApp: RefreshCapability,
    val automaticInApp: RefreshCapability,
    val settingsActionAvailable: Boolean,
    val settingsTargets: List<String>,
    val readerEventSourceAvailable: Boolean,
    val externalBarObservable: Boolean,
    val reason: String,
    val fallbackHint: String = RefreshStrings.FALLBACK_TOP_BAR_HINT
) {
    val canAttemptManualRefresh: Boolean
        get() = manualInApp == RefreshCapability.CONFIRMED

    val canAttemptAutoRefresh: Boolean
        get() = automaticInApp == RefreshCapability.CONFIRMED
}

enum class AutoRefreshBlockReason {
    NONE,
    UNSUPPORTED,
    UNCONFIRMED_MECHANISM,
    CONSECUTIVE_FAILURES
}

data class RefreshCounterState(
    val interval: RefreshInterval,
    val pendingTransitions: Long = 0L,
    val lastProcessedEventId: Long = 0L,
    val cycleId: Long = 1L,
    val isVisible: Boolean = true,
    val consecutiveAutoFailures: Int = 0,
    val stepsUntilNextAutoAttempt: Long = 0L,
    val autoBlockReason: AutoRefreshBlockReason = AutoRefreshBlockReason.NONE,
    val currentSurface: String? = null,
    val lastResult: RefreshExecutionResult? = null
) {
    init {
        require(pendingTransitions >= 0L) { "pendingTransitions must be >= 0" }
        require(lastProcessedEventId >= 0L) { "lastProcessedEventId must be >= 0" }
        require(cycleId >= 1L) { "cycleId must be >= 1" }
        require(consecutiveAutoFailures >= 0) { "consecutiveAutoFailures must be >= 0" }
        require(stepsUntilNextAutoAttempt >= 0L) { "stepsUntilNextAutoAttempt must be >= 0" }
    }
}

enum class TransitionOutcome {
    IGNORED_HIDDEN,
    IGNORED_DUPLICATE,
    COUNTED,
    AUTO_REFRESH_DISABLED_OFF,
    AUTO_REFRESH_BLOCKED,
    AUTO_REFRESH_COOLDOWN,
    AUTO_REFRESH_TRIGGERED,
    SKIPPED_IN_FLIGHT
}

data class TransitionDecision(
    val event: TransitionEvent,
    val outcome: TransitionOutcome,
    val pendingBefore: Long,
    val pendingAfter: Long,
    val executionResult: RefreshExecutionResult? = null
)

object RefreshStrings {
    val FALLBACK_TOP_BAR_HINT: String get() = I18n.tr("Используйте значок обновления в верхней строке", "Use the refresh icon in the system top bar")
    val HARDWARE_UNCONFIRMED: String get() = I18n.tr("Программная очистка E-Ink из обычного приложения не подтверждена для этой прошивки", "Software E-Ink full refresh is not confirmed for this firmware")
    val HARDWARE_EINK_SERVICE_READY: String get() = I18n.tr("Доступна системная служба E-Ink (EinkManager)", "System E-Ink service (EinkManager) available")
    val HARDWARE_SYSTEMUI_BROADCAST_READY: String get() = I18n.tr("Доступна команда полного обновления MEE OS", "MEE OS full-refresh broadcast available")
    val HARDWARE_PERMISSION_DENIED: String get() = I18n.tr("Система ограничила программный вызов очистки E-Ink", "System denied E-Ink refresh call")
    val HARDWARE_EXECUTION_ERROR: String get() = I18n.tr("Не удалось выполнить программную очистку E-Ink", "Failed to execute E-Ink full refresh")
    val SETTINGS_NOT_FOUND: String get() = I18n.tr("Раздел настроек обновления не найден на устройстве", "Refresh settings screen not found on this device")
    val SETTINGS_PERMISSION_DENIED: String get() = I18n.tr("Система ограничила доступ к настройкам обновления", "System denied access to refresh settings")
    val SETTINGS_LAUNCH_ERROR: String get() = I18n.tr("Не удалось открыть настройки обновления", "Failed to open refresh settings")
    val SCREEN_HIDDEN_REASON: String get() = I18n.tr("Экран скрыт или выключен", "Screen is hidden or off")
    val REENTRANT_IN_FLIGHT: String get() = I18n.tr("Обновление уже выполняется", "Refresh already in progress")
    val EXECUTOR_EXCEPTION_PREFIX: String get() = I18n.tr("Ошибка выполнения обновления: ", "Refresh error: ")
}
