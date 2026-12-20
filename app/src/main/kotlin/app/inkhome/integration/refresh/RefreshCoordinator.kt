package app.inkhome.integration.refresh

import app.inkhome.feature.panel.RefreshInterval

/**
 * Coordinates manual and periodic E-Ink full refresh requests across InkHome screens.
 *
 * Design guarantees:
 * - O(1) memory deduplication via monotonic [TransitionEvent.id].
 * - Overflow-safe Long transition counting up to [Int.MAX_VALUE].
 * - No double refresh from re-entrancy, duplicate callbacks, or simultaneous manual+auto trigger in one cycle.
 * - No refreshes or deferred bursts while the window is hidden or the display is off.
 * - Automatic path never opens system settings and stops retrying after unavailability or repeated failures.
 */
class RefreshCoordinator(
    private val executor: RefreshExecutor,
    initialInterval: RefreshInterval = RefreshInterval.Every(RefreshInterval.DEFAULT_INTERVAL),
    private val maxConsecutiveAutoFailures: Int = DEFAULT_MAX_CONSECUTIVE_FAILURES,
    initialState: RefreshCounterState? = null
) {
    init {
        require(maxConsecutiveAutoFailures >= 1) { "maxConsecutiveAutoFailures must be >= 1" }
    }

    var state: RefreshCounterState = initialState ?: RefreshCounterState(
        interval = initialInterval,
        autoBlockReason = initialBlockReason(executor.probe())
    )
        private set

    private var inFlight: Boolean = false
    private var awaitingPanelAck = false

    fun probe(): RefreshProbeReport = executor.probe()

    /**
     * Records the initial visible surface (first desktop show, window restore, or resume)
     * without incrementing the transition counter.
     */
    fun recordInitialSurface(surface: String) {
        state = state.copy(currentSurface = surface)
    }

    /**
     * Updates window/screen visibility. Returning from background or waking up never adds
     * a transition step and never flushes a deferred refresh queue.
     */
    fun onVisibilityChanged(visible: Boolean) {
        if (state.isVisible == visible) return
        state = state.copy(isVisible = visible)
    }

    /**
     * Synchronizes the selected [RefreshInterval] from the single source of truth (PanelController/store).
     *
     * Changing to a different mode resets the pending counter and clears error-based suspension.
     * Re-applying the same interval leaves accumulated progress untouched.
     */
    fun syncInterval(interval: RefreshInterval) {
        if (state.interval == interval) return
        val nextBlock = when (state.autoBlockReason) {
            AutoRefreshBlockReason.CONSECUTIVE_FAILURES -> AutoRefreshBlockReason.NONE
            else -> state.autoBlockReason
        }
        state = state.copy(
            interval = interval,
            pendingTransitions = 0L,
            consecutiveAutoFailures = 0,
            stepsUntilNextAutoAttempt = 0L,
            autoBlockReason = nextBlock
        )
    }

    /**
     * Re-evaluates hardware capability from [RefreshExecutor.probe], e.g. after firmware or adapter update.
     */
    fun refreshCapability() {
        state = state.copy(
            autoBlockReason = initialBlockReason(executor.probe()),
            consecutiveAutoFailures = 0,
            stepsUntilNextAutoAttempt = 0L
        )
    }

    /**
     * Processes one completed InkHome transition event.
     */
    fun onTransition(event: TransitionEvent): TransitionDecision {
        val before = state.pendingTransitions

        if (!state.isVisible) {
            state = state.copy(lastProcessedEventId = maxOf(state.lastProcessedEventId, event.id))
            return TransitionDecision(
                event = event,
                outcome = TransitionOutcome.IGNORED_HIDDEN,
                pendingBefore = before,
                pendingAfter = before
            )
        }

        if (event.id <= state.lastProcessedEventId) {
            return TransitionDecision(
                event = event,
                outcome = TransitionOutcome.IGNORED_DUPLICATE,
                pendingBefore = before,
                pendingAfter = before
            )
        }

        if (inFlight) {
            state = state.copy(lastProcessedEventId = event.id)
            return TransitionDecision(
                event = event,
                outcome = TransitionOutcome.SKIPPED_IN_FLIGHT,
                pendingBefore = before,
                pendingAfter = before
            )
        }

        val interval = state.interval
        val targetSurface = event.target.ifBlank { state.currentSurface }

        if (interval is RefreshInterval.Off) {
            state = state.copy(
                lastProcessedEventId = event.id,
                currentSurface = targetSurface
            )
            return TransitionDecision(
                event = event,
                outcome = TransitionOutcome.AUTO_REFRESH_DISABLED_OFF,
                pendingBefore = before,
                pendingAfter = state.pendingTransitions
            )
        }

        val threshold = (interval as RefreshInterval.Every).transitions.toLong()
        val nextPending = saturatingIncrement(before)

        state = state.copy(
            pendingTransitions = nextPending,
            lastProcessedEventId = event.id,
            currentSurface = targetSurface
        )

        if (state.autoBlockReason != AutoRefreshBlockReason.NONE) {
            return TransitionDecision(
                event = event,
                outcome = TransitionOutcome.AUTO_REFRESH_BLOCKED,
                pendingBefore = before,
                pendingAfter = state.pendingTransitions
            )
        }

        if (state.stepsUntilNextAutoAttempt > 0L) {
            val remaining = state.stepsUntilNextAutoAttempt - 1L
            state = state.copy(stepsUntilNextAutoAttempt = remaining)
            if (remaining > 0L) {
                return TransitionDecision(
                    event = event,
                    outcome = TransitionOutcome.AUTO_REFRESH_COOLDOWN,
                    pendingBefore = before,
                    pendingAfter = state.pendingTransitions
                )
            }
        } else if (nextPending < threshold) {
            return TransitionDecision(
                event = event,
                outcome = TransitionOutcome.COUNTED,
                pendingBefore = before,
                pendingAfter = state.pendingTransitions
            )
        }

        val execResult = runAutoRefresh(threshold)
        return TransitionDecision(
            event = event,
            outcome = TransitionOutcome.AUTO_REFRESH_TRIGGERED,
            pendingBefore = before,
            pendingAfter = state.pendingTransitions,
            executionResult = execResult
        )
    }

    /**
     * Requests an explicit manual full E-Ink refresh.
     *
     * Pass [forCycleId] only when coordinating a manual trigger against a specific active cycle
     * to prevent duplicate execution if that cycle was already refreshed. Independent user button
     * clicks omit [forCycleId] (null) and execute independently.
     */
    fun requestManualRefresh(forCycleId: Long? = null): RefreshExecutionResult {
        if (!state.isVisible) {
            return RefreshExecutionResult.Failure(RefreshStrings.SCREEN_HIDDEN_REASON, retryable = false)
        }
        if (inFlight) {
            return RefreshExecutionResult.Failure(RefreshStrings.REENTRANT_IN_FLIGHT, retryable = false)
        }
        if (forCycleId != null && forCycleId !in 1L..state.cycleId) {
            return RefreshExecutionResult.Failure("Неизвестный цикл обновления", retryable = false)
        }
        if (forCycleId != null && forCycleId < state.cycleId) {
            return RefreshExecutionResult.Confirmed("deduplicated-cycle-$forCycleId")
        }

        inFlight = true
        val result = try {
            executor.executeFullRefresh(RefreshTrigger.MANUAL)
        } catch (t: Exception) {
            RefreshExecutionResult.Failure(
                reason = RefreshStrings.EXECUTOR_EXCEPTION_PREFIX + (t.message ?: t.javaClass.simpleName),
                retryable = true
            )
        } finally {
            inFlight = false
        }

        when (result) {
            is RefreshExecutionResult.Confirmed -> {
                val confirmedCycle = state.cycleId
                awaitingPanelAck = true
                state = state.copy(
                    pendingTransitions = 0L,
                    cycleId = saturatingIncrement(confirmedCycle),
                    consecutiveAutoFailures = 0,
                    stepsUntilNextAutoAttempt = 0L,
                    autoBlockReason = if (state.autoBlockReason == AutoRefreshBlockReason.CONSECUTIVE_FAILURES) {
                        AutoRefreshBlockReason.NONE
                    } else {
                        state.autoBlockReason
                    },
                    lastResult = result
                )
            }
            is RefreshExecutionResult.Unsupported,
            is RefreshExecutionResult.DispatchedUnconfirmed,
            is RefreshExecutionResult.SettingsOpened,
            is RefreshExecutionResult.Failure -> {
                // Not a confirmed refresh: keep accumulated transition count intact.
                state = state.copy(lastResult = result)
            }
        }
        return result
    }

    /**
     * Hook for [app.inkhome.feature.panel.PanelController]'s `onFullRefreshConfirmed` callback.
     *
     * Never invokes [RefreshExecutor], never recurses, and deduplicates the confirmation that
     * immediately follows [requestManualRefresh] for the same cycle.
     */
    fun notifyManualRefreshConfirmed(): Boolean {
        // Only the executor can confirm a cycle. An untagged UI echo cannot reset the next one.
        if (inFlight || !awaitingPanelAck) return false
        awaitingPanelAck = false
        return true
    }

    private fun runAutoRefresh(threshold: Long): RefreshExecutionResult {
        inFlight = true
        val result = try {
            executor.executeFullRefresh(RefreshTrigger.AUTOMATIC)
        } catch (t: Exception) {
            RefreshExecutionResult.Failure(
                reason = RefreshStrings.EXECUTOR_EXCEPTION_PREFIX + (t.message ?: t.javaClass.simpleName),
                retryable = true
            )
        } finally {
            inFlight = false
        }

        when (result) {
            is RefreshExecutionResult.Confirmed -> {
                val confirmedCycle = state.cycleId
                state = state.copy(
                    pendingTransitions = 0L,
                    cycleId = saturatingIncrement(confirmedCycle),
                    consecutiveAutoFailures = 0,
                    stepsUntilNextAutoAttempt = 0L,
                    lastResult = result
                )
            }
            is RefreshExecutionResult.Unsupported -> {
                state = state.copy(
                    autoBlockReason = AutoRefreshBlockReason.UNSUPPORTED,
                    stepsUntilNextAutoAttempt = 0L,
                    lastResult = result
                )
            }
            is RefreshExecutionResult.DispatchedUnconfirmed,
            is RefreshExecutionResult.SettingsOpened -> {
                // Automatic path must never rely on unconfirmed dispatch or settings UI.
                state = state.copy(
                    autoBlockReason = AutoRefreshBlockReason.UNCONFIRMED_MECHANISM,
                    stepsUntilNextAutoAttempt = 0L,
                    lastResult = result
                )
            }
            is RefreshExecutionResult.Failure -> {
                val failures = state.consecutiveAutoFailures + 1
                val blocked = !result.retryable || failures >= maxConsecutiveAutoFailures
                state = state.copy(
                    consecutiveAutoFailures = failures,
                    stepsUntilNextAutoAttempt = if (blocked) 0L else threshold,
                    autoBlockReason = if (blocked) AutoRefreshBlockReason.CONSECUTIVE_FAILURES else AutoRefreshBlockReason.NONE,
                    lastResult = result
                )
            }
        }
        return result
    }

    private fun initialBlockReason(report: RefreshProbeReport): AutoRefreshBlockReason = when (report.automaticInApp) {
        RefreshCapability.CONFIRMED -> AutoRefreshBlockReason.NONE
        RefreshCapability.UNCONFIRMED_DISPATCH_ONLY -> AutoRefreshBlockReason.UNCONFIRMED_MECHANISM
        RefreshCapability.SETTINGS_ONLY,
        RefreshCapability.UNAVAILABLE -> AutoRefreshBlockReason.UNSUPPORTED
    }

    private fun saturatingIncrement(value: Long): Long =
        if (value == Long.MAX_VALUE) Long.MAX_VALUE else value + 1L

    companion object {
        const val DEFAULT_MAX_CONSECUTIVE_FAILURES: Int = 2
    }
}
