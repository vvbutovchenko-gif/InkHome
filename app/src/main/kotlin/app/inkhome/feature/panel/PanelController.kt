package app.inkhome.feature.panel

import app.inkhome.contracts.ActionResult
import app.inkhome.contracts.DeviceAction
import app.inkhome.contracts.DevicePort
import app.inkhome.contracts.Section

/**
 * Coordinates the top bar and expandable control shade.
 *
 * Pure Kotlin state machine with no background polling and no status refreshes
 * while the screen is hidden or turned off.
 */
class PanelController(
    private val devicePort: DevicePort,
    private val statusProvider: PanelStatusProvider,
    config: PanelConfig = PanelConfig(),
    private val intervalStore: RefreshIntervalStore? = null,
    private val onRefreshIntervalChanged: ((RefreshInterval) -> Unit)? = null,
    private val onFullRefreshConfirmed: (() -> Unit)? = null
) {
    val lightStepPercent: Int = config.lightStepPercent
    internal var lightStep: ((Int, Int) -> ActionResult)? = null
    internal var lightPower: ((Boolean) -> ActionResult)? = null
    internal var openSystemRefreshFrequency: (() -> ActionResult)? = null
    private val listeners = linkedSetOf<(PanelState) -> Unit>()
    private var stateVersion = 0L

    var state: PanelState
        private set

    init {
        val storedInterval = intervalStore?.loadInterval() ?: config.initialRefreshInterval
        val storedCustom = intervalStore?.loadLastCustom()
            ?.takeIf { it >= 1 }
            ?: config.initialCustomInterval
        state = PanelState(
            topBarMode = config.topBarMode,
            isExpanded = false,
            isCustomIntervalDialogOpen = false,
            isScreenVisible = false,
            status = PanelStatus(
                timeText = PanelStrings.VALUE_UNKNOWN,
                dateText = "",
                batteryPercent = null,
                isCharging = false,
                wifiStatus = WifiStatus.UNKNOWN,
                observedAtMillis = 0L
            ),
            lightPercent = config.initialLightPercent,
            refreshInterval = storedInterval,
            lastCustomInterval = storedCustom,
            capabilities = config.capabilities
        )
    }

    fun addListener(listener: (PanelState) -> Unit) {
        listeners += listener
        listener(state)
    }

    fun removeListener(listener: (PanelState) -> Unit) {
        listeners -= listener
    }

    fun onScreenVisible() {
        val freshStatus = if (state.showsStatus) statusProvider.read() else state.status
        updateState {
            copy(
                isScreenVisible = true,
                refreshInterval = intervalStore?.loadInterval() ?: refreshInterval,
                lastCustomInterval = intervalStore?.loadLastCustom() ?: lastCustomInterval,
                status = freshStatus
            )
        }
    }

    fun onScreenHidden() {
        if (!state.isScreenVisible) return
        updateState { copy(isScreenVisible = false) }
    }

    /**
     * Refreshes clock, date, battery, and network state only while the screen is visible.
     * Ignored when screen is hidden or turned off.
     */
    fun refreshStatus(): Boolean {
        if (!state.isScreenVisible || !state.showsStatus) return false
        val freshStatus = statusProvider.read()
        updateState { copy(status = freshStatus) }
        return true
    }

    fun setTopBarMode(mode: TopBarMode) {
        if (state.topBarMode == mode) return
        updateState { copy(topBarMode = mode) }
        if (mode == TopBarMode.EMBEDDED_BAR) refreshStatus()
    }

    fun updateCapabilities(capabilities: PanelCapabilities) {
        if (state.capabilities == capabilities) return
        updateState { copy(capabilities = capabilities) }
    }

    fun expand() {
        val refreshedStatus = if (state.isScreenVisible) statusProvider.read() else state.status
        updateState {
            copy(
                isExpanded = true,
                status = refreshedStatus
            )
        }
    }

    fun collapse() {
        if (!state.isExpanded && !state.isCustomIntervalDialogOpen) return
        updateState {
            copy(
                isExpanded = false,
                isCustomIntervalDialogOpen = false,
                customIntervalError = null,
                feedback = PanelFeedback.None
            )
        }
    }

    fun toggle() {
        if (state.isExpanded) collapse() else expand()
    }

    /**
     * Consumes Back when an overlay (custom interval dialog or shade) is open.
     * Returns true if the panel handled Back; false if the host should handle it.
     */
    fun handleBackPress(): Boolean {
        if (state.isCustomIntervalDialogOpen) {
            dismissCustomIntervalDialog()
            return true
        }
        if (state.isExpanded) {
            collapse()
            return true
        }
        return false
    }

    fun onHomePressed(): ActionResult {
        if (state.isExpanded || state.isCustomIntervalDialogOpen) {
            collapse()
        }
        return dispatch(DeviceAction.Home)
    }

    fun onBackPressed(): ActionResult {
        if (handleBackPress()) {
            return ActionResult.Done
        }
        return dispatch(DeviceAction.Back)
    }

    fun onFullRefreshPressed(): ActionResult {
        val result = dispatch(DeviceAction.FullRefresh)
        if (result is ActionResult.Done) {
            onFullRefreshConfirmed?.invoke()
        }
        return result
    }

    fun onLightPanelPressed(): ActionResult = dispatch(DeviceAction.LightPanel)

    fun onRecentsPressed(): ActionResult = dispatch(DeviceAction.Recents)

    fun openSettings(section: Section): ActionResult = dispatch(DeviceAction.Settings(section))

    fun syncSystemRefresh(managed: Boolean, frequency: Int?) {
        updateState {
            copy(
                systemRefreshManaged = managed,
                systemRefreshFrequency = frequency
            )
        }
    }

    fun onSystemRefreshFrequencyPressed(): ActionResult {
        val result = openSystemRefreshFrequency?.invoke()
            ?: ActionResult.Unsupported("Настройка частоты обновления недоступна")
        val reason = when (result) {
            is ActionResult.Failure -> result.reason
            is ActionResult.Unsupported -> result.reason
            else -> null
        }
        updateState { copy(feedback = reason?.let { PanelFeedback.Info(it) } ?: PanelFeedback.None) }
        return result
    }

    fun toggleLight(): ActionResult {
        val percent = state.lightPercent ?: return ActionResult.Failure("Уровень подсветки неизвестен")
        val result = lightPower?.invoke(percent == 0) ?: return ActionResult.Failure("Переключение недоступно")
        return lightFeedback(result)
    }

    private fun lightFeedback(result: ActionResult): ActionResult {
        val reason = when (result) {
            is ActionResult.Failure -> result.reason
            is ActionResult.Unsupported -> result.reason
            else -> null
        }
        updateState { copy(feedback = reason?.let { PanelFeedback.Info(it) } ?: PanelFeedback.None) }
        return result
    }

    fun stepLight(direction: Int): ActionResult {
        lightStep?.let { return lightFeedback(it(direction, lightStepPercent)) }
        val base = state.lightPercent ?: return ActionResult.Failure("Уровень подсветки неизвестен")
        val delta = when {
            direction > 0 -> lightStepPercent
            direction < 0 -> -lightStepPercent
            else -> 0
        }
        return setLight((base + delta).coerceIn(0, 100))
    }

    fun setLight(percent: Int): ActionResult {
        val clamped = percent.coerceIn(0, 100)
        val result = dispatch(DeviceAction.SetLight(clamped))
        // Bound controllers publish the actual (possibly rounded) value through syncObservedLight.
        if (result is ActionResult.Done && lightStep == null) {
            updateState { copy(lightPercent = clamped) }
        }
        return lightFeedback(result)
    }

    /**
     * Allows host/IH-10 to synchronize externally observed system brightness
     * without overwriting system changes with stale cached values.
     */
    fun syncObservedLight(percent: Int?, canSwitchOff: Boolean = state.canSwitchLightOff) {
        require(percent == null || percent in 0..100) { "percent must be null or in 0..100" }
        updateState { copy(lightPercent = percent, canSwitchLightOff = canSwitchOff) }
    }

    fun selectRefreshInterval(interval: RefreshInterval) {
        updateState {
            copy(
                refreshInterval = interval,
                isCustomIntervalDialogOpen = false,
                customIntervalError = null,
                feedback = PanelFeedback.None
            )
        }
        intervalStore?.save(interval, state.lastCustomInterval)
        onRefreshIntervalChanged?.invoke(interval)
    }

    fun openCustomIntervalDialog() {
        updateState {
            copy(
                isExpanded = true,
                isCustomIntervalDialogOpen = true,
                customIntervalError = null
            )
        }
    }

    fun dismissCustomIntervalDialog() {
        if (!state.isCustomIntervalDialogOpen) return
        updateState {
            copy(
                isCustomIntervalDialogOpen = false,
                customIntervalError = null
            )
        }
    }

    fun submitCustomInterval(rawInput: String): Boolean {
        return when (val parsed = parseCustomRefreshInterval(rawInput)) {
            is CustomIntervalParseResult.Invalid -> {
                updateState { copy(customIntervalError = parsed.message) }
                false
            }
            is CustomIntervalParseResult.Valid -> {
                val nextInterval = RefreshInterval.Every(parsed.transitions)
                updateState {
                    copy(
                        refreshInterval = nextInterval,
                        lastCustomInterval = parsed.transitions,
                        isCustomIntervalDialogOpen = false,
                        customIntervalError = null,
                        feedback = PanelFeedback.None
                    )
                }
                intervalStore?.save(nextInterval, parsed.transitions)
                onRefreshIntervalChanged?.invoke(nextInterval)
                true
            }
        }
    }

    fun clearFeedback() {
        if (state.feedback == PanelFeedback.None) return
        updateState { copy(feedback = PanelFeedback.None) }
    }

    private fun dispatch(action: DeviceAction): ActionResult {
        val result = devicePort.perform(action)
        val key = action.toKey()
        when (result) {
            ActionResult.Done -> {
                updateState { copy(feedback = PanelFeedback.None) }
            }
            ActionResult.SettingsOpened -> {
                updateState { copy(feedback = PanelFeedback.None) }
            }
            is ActionResult.Unsupported -> {
                updateState {
                    copy(
                        capabilities = capabilities.withAvailability(key, ActionAvailability.UNAVAILABLE),
                        feedback = PanelFeedback.Unsupported(action, result.reason)
                    )
                }
            }
            is ActionResult.Failure -> {
                updateState {
                    copy(feedback = PanelFeedback.Failure(action, result.reason))
                }
            }
        }
        return result
    }

    private inline fun updateState(transform: PanelState.() -> PanelState) {
        val next = state.transform()
        if (next == state) return
        state = next
        val version = ++stateVersion
        for (listener in listeners.toList()) {
            if (stateVersion != version) break
            listener(next)
        }
    }
}
