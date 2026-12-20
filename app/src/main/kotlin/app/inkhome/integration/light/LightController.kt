package app.inkhome.integration.light

import app.inkhome.feature.panel.PanelCapabilities

/**
 * Device-independent state machine for backlight observation, persistence, safe writes,
 * external-change priority, sleep/wake handling, and cold-boot restore decisions.
 *
 * No Android dependencies, no background polling, no timers, no automatic settings launch.
 */
class LightController(
    private val gateway: LightSystemGateway,
    private val store: LightPreferenceStore,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val onTrace: ((String) -> Unit)? = null
) {
    private data class PendingWrite(
        val requestId: Long,
        val epoch: Long,
        val requestedPower: LightPowerState,
        val requestedPercent: Int
    )

    private val listeners = linkedSetOf<(LightState) -> Unit>()
    private var subscriptionEpoch = 0L
    private var subscription: LightSubscription? = null
    private var pendingWrite: PendingWrite? = null
    private var requestEpoch: Long = 0L
    private var externalChangeSinceBoot: Boolean = false
    private var disposed: Boolean = false

    var state: LightState
        private set

    init {
        val loadedPref = try {
            store.load()
        } catch (_: RuntimeException) {
            null
        } ?: LightPreference()

        val caps = safeProbeCapabilities()
        state = LightState(
            observation = LightObservation(source = LightObservationSource.UNKNOWN, isFresh = false),
            preference = loadedPref,
            capabilities = caps,
            isVisible = false,
            isDisplayOff = false,
            pendingRequestId = null,
            lastResult = null
        )
    }

    val hasActiveSubscription: Boolean
        get() = subscription != null

    fun addListener(listener: (LightState) -> Unit) {
        if (disposed) return
        listeners += listener
        listener(state)
    }

    fun removeListener(listener: (LightState) -> Unit) {
        listeners -= listener
    }

    /**
     * Re-evaluates live hardware/permission capabilities without restarting the process.
     */
    fun recheckCapabilities(): LightCapabilitiesReport {
        val caps = safeProbeCapabilities()
        updateState { copy(capabilities = caps) }
        return caps
    }

    /**
     * Applies only `SET_LIGHT` and `LIGHT_PANEL` availability flags onto [current],
     * preserving every other key (Wi-Fi, system settings, IH-09 refresh, etc.).
     */
    fun applyToPanelCapabilities(current: PanelCapabilities): PanelCapabilities =
        state.capabilities.applyTo(current)

    /**
     * Called when InkHome's shade or backlight UI becomes visible while the display is interactive.
     * Re-probes capabilities, reads fresh system state without issuing any write, and ensures
     * at most one active external-change subscription.
     */
    fun onScreenVisible() {
        if (disposed) return
        val caps = safeProbeCapabilities()
        if (state.isDisplayOff) {
            updateState { copy(capabilities = caps, isVisible = true) }
            return
        }
        val wasVisible = state.isVisible
        updateState { copy(capabilities = caps, isVisible = true) }
        refreshFromSystem(LightObservationSource.SYSTEM_READ)
        ensureSubscribed()
        if (!wasVisible) {
            trace(
                "visible raw=${state.observation.rawValue} pct=${state.observation.percent} " +
                    "power=${state.observation.power} profile=${state.observation.profile?.name} " +
                    "warm=${state.observation.profile?.channels?.warm} " +
                    "write=${caps.canWriteDirect} panel=${caps.canOpenSystemPanel}"
            )
        }
    }

    /**
     * Called when InkHome's shade or host screen is hidden.
     * Cancels subscriptions and discards any in-flight write expectations.
     */
    fun onScreenHidden() {
        unsubscribe()
        invalidatePendingWrites()
        if (state.isVisible || state.pendingRequestId != null) {
            updateState { copy(isVisible = false, pendingRequestId = null) }
            trace("hidden")
        }
    }

    /**
     * Called on display sleep (`isOff = true`) and wake (`isOff = false`).
     * A temporary display-off reading (such as raw 0 during panel power-down) must never
     * overwrite the user's persisted [LightPreference].
     */
    fun onDisplayPowerChanged(isOff: Boolean) {
        if (disposed) return
        if (isOff) {
            unsubscribe()
            invalidatePendingWrites()
            if (!state.isDisplayOff || state.pendingRequestId != null) {
                updateState { copy(isDisplayOff = true, pendingRequestId = null) }
                trace("display_off")
            }
        } else {
            val wasOff = state.isDisplayOff
            if (wasOff) {
                updateState { copy(isDisplayOff = false) }
                trace("display_on")
            }
            if (state.isVisible) {
                recheckCapabilities()
                refreshFromSystem(LightObservationSource.SYSTEM_READ)
                ensureSubscribed()
            }
        }
    }

    /**
     * Forces a read-only refresh from the system gateway without writing anything.
     */
    fun refreshObservation(): LightObservation {
        if (disposed || state.isDisplayOff) return state.observation
        return refreshFromSystem(LightObservationSource.SYSTEM_READ)
    }

    /**
     * Accepts an external observation (MEE OS Brightness popup, side gesture, ContentObserver).
     * Always takes precedence over cached preferences and never triggers a counter-write.
     */
    fun onExternalObservation(reading: RawLightReading) {
        if (disposed) return
        if (state.isDisplayOff) {
            // Ignore transient display-off zeros so user preference is never corrupted.
            trace("external_ignored_display_off raw=${reading.rawValue} power=${reading.powerFlag}")
            return
        }
        externalChangeSinceBoot = true
        invalidatePendingWrites()
        recheckCapabilities()
        applyObservedReading(reading, LightObservationSource.EXTERNAL_CHANGE)
    }

    /**
     * Explicit UI command to set brightness (`0` = turn off, `1..100` = positive level).
     * Never writes raw `0` as a brightness level unless verified, never opens settings on failure,
     * and updates state/cache only from confirmed observations.
     */
    fun setPercent(percent: Int): LightCommandResult {
        if (disposed || state.isDisplayOff || !state.isVisible) return LightCommandResult.Failure("Панель закрыта")
        if (percent !in 0..100) return LightCommandResult.Failure("Уровень вне диапазона")
        return if (percent == 0) turnOff() else requestPositiveLevel(percent)
    }

    /**
     * Explicit command to turn frontlight OFF while preserving `preference.lastNonZeroPercent`.
     * Idempotent when frontlight is already confirmed OFF.
     */
    fun turnOff(): LightCommandResult {
        if (disposed || state.isDisplayOff || !state.isVisible) return LightCommandResult.Failure("Панель закрыта")
        val caps = recheckCapabilities()
        val scale = effectiveScale()
        if (!caps.canWriteDirect || scale == null) {
            val result = unavailableWriteResult(caps)
            updateState { copy(lastResult = result) }
            trace("turn_off_blocked reason=${result}")
            return result
        }
        if (state.observation.isFresh &&
            state.observation.power == LightPowerState.OFF &&
            state.preference.desiredPower == LightPowerState.OFF
        ) {
            val result = LightCommandResult.Confirmed(
                power = LightPowerState.OFF,
                actualPercent = 0,
                rawValue = state.observation.rawValue,
                profile = state.observation.profile
            )
            updateState { copy(lastResult = result) }
            trace("turn_off_idempotent")
            return result
        }
        if (!caps.canSwitchOff || (!scale.supportsExplicitOffFlag && scale.rawOffValue == null)) {
            val result = LightCommandResult.Unsupported(
                reason = LightStrings.OFF_METHOD_UNVERIFIED,
                fallbackHint = caps.fallbackHint
            )
            updateState { copy(lastResult = result) }
            return result
        }

        val epoch = beginWriteEpoch()
        val outcome = try {
            gateway.writePowerOff()
        } catch (e: SecurityException) {
            LightWriteOutcome.PermissionDenied(e.message ?: LightStrings.WRITE_PERMISSION_REVOKED)
        } catch (e: RuntimeException) {
            LightWriteOutcome.Failure(e.message ?: LightStrings.WRITE_EXCEPTION)
        }
        return handleWriteOutcome(
            outcome = outcome,
            epoch = epoch,
            requestedPower = LightPowerState.OFF,
            requestedPercent = 0
        )
    }

    /**
     * Explicit command to turn frontlight ON by restoring the last confirmed non-zero level.
     * If no reliable non-zero history exists, asks the user to choose a level instead of
     * inventing a synthetic value (never substitutes 35% or 100%).
     */
    fun turnOn(): LightCommandResult {
        if (disposed || state.isDisplayOff || !state.isVisible) return LightCommandResult.Failure("Панель закрыта")
        val caps = recheckCapabilities()
        val scale = effectiveScale()
        if (!caps.canWriteDirect || scale == null) {
            val result = unavailableWriteResult(caps)
            updateState { copy(lastResult = result) }
            trace("turn_on_blocked")
            return result
        }

        val historyPercent = compatibleHistoryPercent(scale)
        if (historyPercent == null) {
            val result = LightCommandResult.NeedUserSelection(LightStrings.NEED_USER_LEVEL)
            updateState { copy(lastResult = result) }
            trace("turn_on_need_user_selection")
            return result
        }

        if (state.observation.isFresh &&
            state.observation.power == LightPowerState.ON &&
            state.observation.percent == historyPercent
        ) {
            val result = LightCommandResult.Confirmed(
                power = LightPowerState.ON,
                actualPercent = historyPercent,
                rawValue = state.observation.rawValue,
                profile = state.observation.profile
            )
            updateState { copy(lastResult = result) }
            trace("turn_on_idempotent pct=$historyPercent")
            return result
        }

        return requestPositiveLevel(historyPercent)
    }

    /**
     * Steps brightness up (`direction > 0`) or down (`direction < 0`) by [stepPercent] (default 5).
     *
     * Rules:
     * - If the starting level is unknown, refreshes from the system first; if still unknown,
     *   refuses to invent 0 and returns [LightCommandResult.Failure].
     * - When currently OFF: stepping down (`direction < 0`) stays OFF with zero commands;
     *   stepping up (`direction > 0`) turns ON at `stepPercent.coerceIn(1, 100)` (clamped to
     *   the lowest positive discrete step of the active scale).
     * - Clamps strictly within `0..100`.
     */
    fun step(direction: Int, stepPercent: Int = DEFAULT_STEP_PERCENT): LightCommandResult {
        if (disposed || state.isDisplayOff || !state.isVisible) return LightCommandResult.Failure("Панель закрыта")
        require(stepPercent in 1..50) { "stepPercent must be in 1..50" }
        if (direction == 0) return LightCommandResult.Failure("Не задано направление")

        var obs = state.observation
        if (!obs.isFresh || (obs.power == LightPowerState.UNKNOWN && obs.percent == null)) {
            obs = refreshFromSystem(LightObservationSource.SYSTEM_READ)
        }

        if (obs.power == LightPowerState.OFF) {
            return if (direction < 0) {
                turnOff()
            } else {
                setPercent(stepPercent.coerceIn(1, 100))
            }
        }

        val current = obs.percent
        if (obs.power != LightPowerState.ON || current == null) {
            val caps = recheckCapabilities()
            val result = if (!caps.canWriteDirect) {
                unavailableWriteResult(caps)
            } else {
                LightCommandResult.Failure(LightStrings.UNKNOWN_STARTING_LEVEL, retryable = true)
            }
            updateState { copy(lastResult = result) }
            trace("step_unknown_start")
            return result
        }

        val delta = if (direction > 0) stepPercent else -stepPercent
        var target = (current + delta).coerceIn(0, 100)
        // For sparse profiles a nominal step can round back to the same hardware level.
        val scale = effectiveScale()
        if (scale != null) {
            while (target in 1..99 && scale.percentToRaw(target).appliedPercent == current) {
                target += if (direction > 0) 1 else -1
            }
        }
        return if (target == 0) {
            turnOff()
        } else {
            if (target == current && (current == 100 && direction > 0)) {
                // Already at upper boundary; no redundant write needed if confirmed.
                val caps = recheckCapabilities()
                if (!caps.canWriteDirect) {
                    val result = unavailableWriteResult(caps)
                    updateState { copy(lastResult = result) }
                    return result
                }
                val result = LightCommandResult.Confirmed(
                    power = LightPowerState.ON,
                    actualPercent = 100,
                    rawValue = obs.rawValue,
                    profile = obs.profile
                )
                updateState { copy(lastResult = result) }
                trace("step_at_max_boundary")
                return result
            }
            requestPositiveLevel(target)
        }
    }

    /**
     * Explicitly marks a cancelled slider drag gesture. Issues zero device commands.
     */
    fun onSliderDragCancelled() {
        trace("slider_drag_cancelled")
    }

    /**
     * Explicit user action to open a verified system light regulator window.
     * Never called automatically after a write failure or on startup.
     */
    fun openLightPanel(): LightCommandResult {
        if (disposed || state.isDisplayOff || !state.isVisible) return LightCommandResult.Failure("Панель закрыта")
        val caps = recheckCapabilities()
        if (!caps.canOpenSystemPanel) {
            val result = LightCommandResult.Unsupported(
                reason = LightStrings.PANEL_UNAVAILABLE,
                fallbackHint = caps.fallbackHint
            )
            updateState { copy(lastResult = result) }
            trace("open_panel_unavailable")
            return result
        }

        val outcome = try {
            gateway.openSystemLightPanel()
        } catch (e: SecurityException) {
            LightPanelOutcome.PermissionDenied(e.message ?: LightStrings.PANEL_LAUNCH_DENIED)
        } catch (e: RuntimeException) {
            LightPanelOutcome.Failure(e.message ?: LightStrings.PANEL_LAUNCH_ERROR)
        }

        val result = when (outcome) {
            is LightPanelOutcome.Opened -> LightCommandResult.SettingsOpened(outcome.target)
            is LightPanelOutcome.Unavailable -> LightCommandResult.Unsupported(
                reason = outcome.reason,
                fallbackHint = caps.fallbackHint
            )
            is LightPanelOutcome.PermissionDenied -> LightCommandResult.PermissionDenied(outcome.reason)
            is LightPanelOutcome.Failure -> LightCommandResult.Failure(outcome.reason, retryable = false)
        }
        updateState { copy(lastResult = result) }
        trace("open_panel result=$result")
        return result
    }

    /**
     * Delivers a deferred/asynchronous response for an earlier [LightWriteOutcome.Pending] command.
     * Stale, superseded, post-hide, or duplicate responses are safely ignored.
     * Returns `null` when the response was ignored as stale.
     */
    fun onAsyncWriteResult(requestId: Long, outcome: LightWriteOutcome): LightCommandResult? {
        if (disposed) return null
        val pending = pendingWrite
        if (pending == null || pending.requestId != requestId || pending.epoch != requestEpoch) {
            trace("stale_async_result_ignored id=$requestId")
            return null
        }
        pendingWrite = null
        updateState { copy(pendingRequestId = null) }
        return handleWriteOutcome(
            outcome = outcome,
            epoch = pending.epoch,
            requestedPower = pending.requestedPower,
            requestedPercent = pending.requestedPercent
        )
    }

    /**
     * Evaluates whether a cold-boot frontlight restore should be executed.
     * Intended to be called explicitly by IH-04 / host orchestration — never from a boot receiver
     * or `onResume`.
     *
     * Rules:
     * - By default (`confirmedFirmwareReset == false`), performs ZERO writes and only syncs UI.
     * - Even when a firmware reset on boot is proven (`confirmedFirmwareReset == true`):
     *   - Defers if `!systemReady`.
     *   - Does nothing if user's persisted state is OFF or UNKNOWN or has no compatible history.
     *   - Cancels if an external change already arrived during this boot.
     *   - Fires at most ONCE per [bootId].
     */
    fun evaluateBootRestore(
        bootId: String,
        systemReady: Boolean,
        confirmedFirmwareReset: Boolean = false
    ): BootRestoreDecision {
        require(bootId.isNotBlank()) { "bootId must not be blank" }
        if (disposed || state.isDisplayOff) return BootRestoreDecision.NoAction(LightStrings.BOOT_RESTORE_NOT_REQUIRED)
        if (!confirmedFirmwareReset) {
            trace("boot_restore_skipped_no_confirmed_reset bootId=$bootId")
            return BootRestoreDecision.NoAction(LightStrings.BOOT_RESTORE_NOT_REQUIRED)
        }
        if (!systemReady) {
            trace("boot_restore_deferred_not_ready bootId=$bootId")
            return BootRestoreDecision.Deferred(LightStrings.BOOT_RESTORE_NOT_READY)
        }
        if (externalChangeSinceBoot) {
            trace("boot_restore_cancelled_external bootId=$bootId")
            return BootRestoreDecision.CancelledByExternalChange(LightStrings.BOOT_RESTORE_EXTERNAL)
        }
        if (state.preference.lastBootRestoreId == bootId) {
            trace("boot_restore_already_done bootId=$bootId")
            return BootRestoreDecision.AlreadyRestoredForBoot(bootId)
        }
        if (state.preference.desiredPower != LightPowerState.ON) {
            trace("boot_restore_skipped_desired=${state.preference.desiredPower} bootId=$bootId")
            return BootRestoreDecision.NoAction(LightStrings.BOOT_RESTORE_NOT_REQUIRED)
        }

        val scale = effectiveScale()
        val targetPercent = compatibleHistoryPercent(scale)
        if (scale == null || targetPercent == null) {
            trace("boot_restore_skipped_unverified_or_no_history bootId=$bootId")
            return BootRestoreDecision.NoAction(LightStrings.SCALE_UNVERIFIED)
        }

        val rawReading = try {
            gateway.readCurrent()
        } catch (e: RuntimeException) {
            RawLightReading(observedAtMillis = clockMillis(), readError = e.message ?: "read_error")
        }
        val currentObs = interpretReading(rawReading, LightObservationSource.SYSTEM_READ)
        if (!currentObs.isFresh || currentObs.power == LightPowerState.UNKNOWN ||
            currentObs.profile?.channels?.couplingConfirmed == false || !recheckCapabilities().canWriteDirect
        ) {
            updateState { copy(observation = currentObs) }
            trace("boot_restore_skipped_ambiguous bootId=$bootId")
            return BootRestoreDecision.NoAction(LightStrings.UNKNOWN_STARTING_LEVEL)
        }
        if (currentObs.power == LightPowerState.ON && currentObs.percent == targetPercent) {
            updateState { copy(observation = currentObs) }
            markBootRestoreConsumed(bootId)
            trace("boot_restore_already_matching pct=$targetPercent bootId=$bootId")
            return BootRestoreDecision.NoAction(LightStrings.BOOT_RESTORE_NOT_REQUIRED)
        }

        // Reserve before dispatch. A timeout or pending response must not trigger a retry.
        if (!markBootRestoreConsumed(bootId)) {
            return BootRestoreDecision.NoAction(LightStrings.BOOT_RESTORE_NOT_REQUIRED)
        }
        val result = requestPositiveLevel(targetPercent)
        return when (result) {
            is LightCommandResult.Confirmed -> {
                val applied = result.actualPercent ?: targetPercent
                trace("boot_restore_confirmed pct=$applied bootId=$bootId")
                BootRestoreDecision.Restored(bootId = bootId, appliedPercent = applied)
            }
            else -> {
                trace("boot_restore_failed result=$result bootId=$bootId")
                BootRestoreDecision.Failed(bootId = bootId, result = result)
            }
        }
    }

    /**
     * Releases observer subscriptions and listeners when the owner is permanently destroyed.
     */
    fun dispose() {
        disposed = true
        unsubscribe()
        invalidatePendingWrites()
        listeners.clear()
        updateState { copy(isVisible = false, pendingRequestId = null) }
    }

    private fun requestPositiveLevel(
        requestedPercent: Int
    ): LightCommandResult {
        val caps = recheckCapabilities()
        val scale = effectiveScale()
        if (!caps.canWriteDirect || scale == null) {
            val result = unavailableWriteResult(caps)
            updateState { copy(lastResult = result) }
            trace("write_blocked pct=$requestedPercent")
            return result
        }

        val channels = state.observation.profile?.channels
        if (channels != null && !channels.couplingConfirmed) {
            val result = LightCommandResult.Unsupported(
                reason = LightStrings.CHANNEL_COUPLING_UNKNOWN,
                fallbackHint = caps.fallbackHint
            )
            updateState { copy(lastResult = result) }
            trace("write_blocked_channel_coupling pct=$requestedPercent")
            return result
        }

        val conversion = scale.percentToRaw(requestedPercent)
        val epoch = beginWriteEpoch()
        val outcome = try {
            gateway.writeLevel(rawValue = conversion.targetRaw, targetPercent = conversion.appliedPercent)
        } catch (e: SecurityException) {
            LightWriteOutcome.PermissionDenied(e.message ?: LightStrings.WRITE_PERMISSION_REVOKED)
        } catch (e: RuntimeException) {
            LightWriteOutcome.Failure(e.message ?: LightStrings.WRITE_EXCEPTION)
        }

        return handleWriteOutcome(
            outcome = outcome,
            epoch = epoch,
            requestedPower = LightPowerState.ON,
            requestedPercent = conversion.appliedPercent
        )
    }

    private fun handleWriteOutcome(
        outcome: LightWriteOutcome,
        epoch: Long,
        requestedPower: LightPowerState,
        requestedPercent: Int
    ): LightCommandResult {
        if (epoch != requestEpoch) {
            trace("write_outcome_superseded")
            return LightCommandResult.Failure(LightStrings.UNCONFIRMED_DISPATCH, retryable = false)
        }

        val result: LightCommandResult = when (outcome) {
            is LightWriteOutcome.Confirmed -> {
                val obs = interpretReading(outcome.reading, LightObservationSource.LOCAL_COMMAND)
                if (!obs.isFresh || obs.diagnosticError != null || obs.power != requestedPower || obs.percent == null) {
                    LightCommandResult.Failure(
                        obs.diagnosticError ?: LightStrings.UNCONFIRMED_DISPATCH,
                        retryable = false
                    )
                } else {
                    val nextPref = computeNextPreference(obs)
                    persistPreference(nextPref)
                    updateState {
                        copy(
                            observation = obs,
                            preference = nextPref,
                            pendingRequestId = null
                        )
                    }
                    LightCommandResult.Confirmed(
                        power = obs.power,
                        actualPercent = obs.percent,
                        rawValue = obs.rawValue,
                        profile = obs.profile
                    )
                }
            }
            is LightWriteOutcome.Pending -> {
                pendingWrite = PendingWrite(
                    requestId = outcome.requestId,
                    epoch = epoch,
                    requestedPower = requestedPower,
                    requestedPercent = requestedPercent
                )
                updateState { copy(pendingRequestId = outcome.requestId) }
                LightCommandResult.Pending(outcome.requestId, LightStrings.PENDING_CONFIRMATION)
            }
            is LightWriteOutcome.DispatchedUnconfirmed -> {
                LightCommandResult.DispatchedUnconfirmed(outcome.reason)
            }
            is LightWriteOutcome.PermissionDenied -> {
                val refreshedCaps = safeProbeCapabilities().copy(canWriteDirect = false)
                updateState { copy(capabilities = refreshedCaps) }
                LightCommandResult.PermissionDenied(outcome.reason)
            }
            is LightWriteOutcome.Unsupported -> {
                val refreshedCaps = safeProbeCapabilities()
                updateState { copy(capabilities = refreshedCaps) }
                LightCommandResult.Unsupported(outcome.reason, refreshedCaps.fallbackHint)
            }
            is LightWriteOutcome.Timeout -> {
                LightCommandResult.Failure(outcome.reason, retryable = true)
            }
            is LightWriteOutcome.Failure -> {
                LightCommandResult.Failure(outcome.reason, retryable = true)
            }
        }

        updateState { copy(lastResult = result) }
        trace("write_result outcome=${result.javaClass.simpleName} obsPct=${state.observation.percent} power=${state.observation.power}")
        return result
    }

    private fun refreshFromSystem(source: LightObservationSource): LightObservation {
        val reading = try {
            gateway.readCurrent()
        } catch (e: RuntimeException) {
            RawLightReading(
                observedAtMillis = clockMillis(),
                readError = e.message ?: "read_error"
            )
        }
        return applyObservedReading(reading, source)
    }

    private fun applyObservedReading(
        reading: RawLightReading,
        source: LightObservationSource
    ): LightObservation {
        val obs = interpretReading(reading, source)
        val nextPref = computeNextPreference(obs)
        if (nextPref != state.preference) {
            persistPreference(nextPref)
        }
        updateState {
            copy(
                observation = obs,
                preference = nextPref
            )
        }
        trace(
            "observed source=$source power=${obs.power} pct=${obs.percent} raw=${obs.rawValue} " +
                "mode=${obs.brightnessMode} profile=${obs.profile?.name} warm=${obs.profile?.channels?.warm}"
        )
        return obs
    }

    private fun interpretReading(
        reading: RawLightReading,
        source: LightObservationSource
    ): LightObservation {
        val ts = if (reading.observedAtMillis > 0L) reading.observedAtMillis else clockMillis()
        if (reading.hasError) {
            return LightObservation(
                power = LightPowerState.UNKNOWN,
                percent = null,
                rawValue = null,
                brightnessMode = reading.brightnessMode,
                profile = reading.profile,
                source = source,
                observedAtMillis = ts,
                isFresh = false,
                diagnosticError = reading.readError
            )
        }

        val scale = effectiveScale(reading.firmwareId)
        if (scale == null) {
            return LightObservation(
                power = reading.powerFlag,
                percent = if (reading.powerFlag == LightPowerState.OFF) 0 else null,
                rawValue = reading.rawValue,
                brightnessMode = reading.brightnessMode,
                profile = reading.profile,
                source = source,
                observedAtMillis = ts,
                isFresh = reading.rawValue != null || reading.powerFlag != LightPowerState.UNKNOWN,
                diagnosticError = null
            )
        }

        if (reading.powerFlag == LightPowerState.OFF) {
            return LightObservation(
                power = LightPowerState.OFF,
                percent = 0,
                rawValue = reading.rawValue,
                brightnessMode = reading.brightnessMode,
                profile = reading.profile,
                source = source,
                observedAtMillis = ts,
                isFresh = true,
                diagnosticError = null
            )
        }

        val raw = reading.rawValue
        if (raw != null) {
            val pct = scale.rawToPercent(raw, reading.powerFlag)
            return if (pct == null) {
                LightObservation(
                    power = LightPowerState.UNKNOWN,
                    percent = null,
                    rawValue = raw,
                    brightnessMode = reading.brightnessMode,
                    profile = reading.profile,
                    source = source,
                    observedAtMillis = ts,
                    isFresh = false,
                    diagnosticError = "invalid_raw=$raw"
                )
            } else if (pct == 0) {
                LightObservation(
                    power = LightPowerState.OFF,
                    percent = 0,
                    rawValue = raw,
                    brightnessMode = reading.brightnessMode,
                    profile = reading.profile,
                    source = source,
                    observedAtMillis = ts,
                    isFresh = true,
                    diagnosticError = null
                )
            } else {
                LightObservation(
                    power = LightPowerState.ON,
                    percent = pct,
                    rawValue = raw,
                    brightnessMode = reading.brightnessMode,
                    profile = reading.profile,
                    source = source,
                    observedAtMillis = ts,
                    isFresh = true,
                    diagnosticError = null
                )
            }
        }

        return LightObservation(
            power = reading.powerFlag,
            percent = null,
            rawValue = null,
            brightnessMode = reading.brightnessMode,
            profile = reading.profile,
            source = source,
            observedAtMillis = ts,
            isFresh = false,
            diagnosticError = null
        )
    }

    private fun computeNextPreference(obs: LightObservation): LightPreference {
        val current = state.preference
        if (!obs.isFresh || obs.diagnosticError != null) {
            return current
        }
        val activeScale = effectiveScale()
        return when (obs.power) {
            LightPowerState.OFF -> current.copy(
                desiredPower = LightPowerState.OFF
            )
            LightPowerState.ON -> {
                val pct = obs.percent
                if (pct != null && pct in 1..100) {
                    current.copy(
                        lastNonZeroPercent = pct,
                        desiredPower = LightPowerState.ON,
                        scaleId = activeScale?.scaleId ?: current.scaleId,
                        firmwareId = gateway.firmwareId.takeIf { it.isNotBlank() } ?: current.firmwareId
                    )
                } else {
                    current.copy(desiredPower = LightPowerState.ON)
                }
            }
            LightPowerState.UNKNOWN -> current
        }
    }

    private fun markBootRestoreConsumed(bootId: String): Boolean {
        val updated = state.preference.copy(lastBootRestoreId = bootId)
        if (!runCatching { store.save(updated) }.getOrDefault(false)) return false
        updateState { copy(preference = updated) }
        return true
    }

    private fun persistPreference(preference: LightPreference) {
        try {
            store.save(preference)
        } catch (_: RuntimeException) {
            // Persistence failure must never crash UI or corrupt in-memory state.
        }
    }

    private fun effectiveScale(readingFirmwareId: String? = null): LightScale? {
        val scale = gateway.verifiedScale ?: return null
        val fw = readingFirmwareId?.takeIf { it.isNotBlank() } ?: gateway.firmwareId
        return if (scale.matches(gateway.deviceModel, fw)) scale else null
    }

    private fun compatibleHistoryPercent(scale: LightScale?): Int? {
        val pref = state.preference
        val pct = pref.lastNonZeroPercent ?: return null
        if (scale == null || pref.firmwareId != gateway.firmwareId || pref.scaleId != scale.scaleId) return null
        return pct
    }

    private fun unavailableWriteResult(caps: LightCapabilitiesReport): LightCommandResult {
        return if (caps.scaleVerified && !caps.writeSettingsGranted) {
            LightCommandResult.PermissionDenied(LightStrings.WRITE_PERMISSION_MISSING)
        } else {
            LightCommandResult.Unsupported(caps.reason, caps.fallbackHint)
        }
    }

    private fun safeProbeCapabilities(): LightCapabilitiesReport {
        val rawReport = try {
            gateway.probeCapabilities()
        } catch (e: RuntimeException) {
            LightCapabilitiesReport(
                canReadRaw = false,
                canReadPercent = false,
                canDetectPower = false,
                canWriteDirect = false,
                canOpenSystemPanel = false,
                writeSettingsGranted = false,
                scaleVerified = false,
                reason = e.message ?: LightStrings.DIRECT_WRITE_UNAVAILABLE
            )
        }
        val validScale = effectiveScale() != null
        return if (!validScale && (rawReport.scaleVerified || rawReport.canWriteDirect || rawReport.canReadPercent)) {
            rawReport.copy(
                canReadPercent = false,
                canWriteDirect = false,
                scaleVerified = false,
                reason = LightStrings.SCALE_UNVERIFIED
            )
        } else {
            rawReport
        }
    }

    private fun ensureSubscribed() {
        if (subscription != null || disposed || !state.isVisible || state.isDisplayOff) return
        val token = ++subscriptionEpoch
        subscription = try {
            gateway.subscribeExternalChanges { reading ->
                if (token == subscriptionEpoch && state.isVisible) onExternalObservation(reading)
            }
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun unsubscribe() {
        subscriptionEpoch++
        val active = subscription ?: return
        subscription = null
        try {
            active.cancel()
        } catch (_: RuntimeException) {
            // Best-effort cleanup.
        }
    }

    private fun beginWriteEpoch(): Long {
        invalidatePendingWrites()
        return requestEpoch
    }

    private fun invalidatePendingWrites() {
        pendingWrite = null
        requestEpoch += 1L
        if (state.pendingRequestId != null) updateState { copy(pendingRequestId = null) }
    }

    private fun trace(message: String) {
        onTrace?.invoke(message)
    }

    private inline fun updateState(transform: LightState.() -> LightState) {
        val next = state.transform()
        if (next == state) return
        state = next
        listeners.toList().forEach { it(next) }
    }

    companion object {
        const val DEFAULT_STEP_PERCENT: Int = 5
    }
}
