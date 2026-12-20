package app.inkhome.integration.refresh

import app.inkhome.feature.panel.CustomIntervalParseResult
import app.inkhome.feature.panel.RefreshInterval
import app.inkhome.feature.panel.RefreshIntervalStore
import app.inkhome.feature.panel.parseCustomRefreshInterval
import org.junit.Assert.*
import org.junit.Test

class RefreshCoordinatorTest {

    private class InMemoryIntervalStore(
        var interval: RefreshInterval? = null,
        var lastCustom: Int? = null
    ) : RefreshIntervalStore {
        var saveCount: Int = 0
        override fun loadInterval(): RefreshInterval? = interval
        override fun loadLastCustom(): Int? = lastCustom
        override fun save(interval: RefreshInterval, lastCustom: Int) {
            this.interval = interval
            this.lastCustom = lastCustom
            saveCount += 1
        }
    }

    @Test
    fun t01_periodicThresholdsForAllStandardAndCustomValues() {
        val intervals = listOf(1, 3, 5, 7, 10, 20)
        for (n in intervals) {
            val executor = FakeRefreshExecutor()
            val coordinator = RefreshCoordinator(executor, RefreshInterval.Every(n))
            val ids = SessionTransitionIds()

            for (step in 1..(2 * n)) {
                val decision = coordinator.onTransition(
                    TransitionEvent(ids.nextId(), TransitionKind.LIBRARY_PAGE_CHANGE, "page-$step")
                )
                when (step) {
                    n - 1 -> {
                        assertEquals("N=$n at N-1", 0, executor.automaticCallCount)
                        assertEquals(TransitionOutcome.COUNTED, decision.outcome)
                    }
                    n -> {
                        assertEquals("N=$n at N", 1, executor.automaticCallCount)
                        assertEquals(0L, coordinator.state.pendingTransitions)
                        assertEquals(TransitionOutcome.AUTO_REFRESH_TRIGGERED, decision.outcome)
                    }
                    2 * n -> {
                        assertEquals("N=$n at 2N", 2, executor.automaticCallCount)
                        assertEquals(0L, coordinator.state.pendingTransitions)
                        assertEquals(TransitionOutcome.AUTO_REFRESH_TRIGGERED, decision.outcome)
                    }
                }
            }
            assertEquals("N=$n manual calls", 0, executor.manualCallCount)
        }
    }

    @Test
    fun t02_offModeDisablesAutoAllowsManualAndReenablingStartsFresh() {
        val executor = FakeRefreshExecutor()
        val coordinator = RefreshCoordinator(executor, RefreshInterval.Off)
        val ids = SessionTransitionIds()

        repeat(50) {
            val decision = coordinator.onTransition(
                TransitionEvent(ids.nextId(), TransitionKind.LIBRARY_PAGE_CHANGE)
            )
            assertEquals(TransitionOutcome.AUTO_REFRESH_DISABLED_OFF, decision.outcome)
        }
        assertEquals(0, executor.automaticCallCount)
        assertEquals(0L, coordinator.state.pendingTransitions)

        val manual = coordinator.requestManualRefresh()
        assertTrue(manual is RefreshExecutionResult.Confirmed)
        assertEquals(1, executor.manualCallCount)

        repeat(50) {
            coordinator.onTransition(TransitionEvent(ids.nextId(), TransitionKind.SCREEN_CHANGE))
        }
        assertEquals(0, executor.automaticCallCount)
        assertEquals(1, executor.manualCallCount)

        // Enabling N=3 starts a fresh countdown from 0.
        coordinator.syncInterval(RefreshInterval.Every(3))
        assertEquals(0L, coordinator.state.pendingTransitions)
        repeat(2) {
            coordinator.onTransition(TransitionEvent(ids.nextId(), TransitionKind.LIBRARY_PAGE_CHANGE))
        }
        assertEquals(0, executor.automaticCallCount)
        coordinator.onTransition(TransitionEvent(ids.nextId(), TransitionKind.LIBRARY_PAGE_CHANGE))
        assertEquals(1, executor.automaticCallCount)
        assertEquals(0L, coordinator.state.pendingTransitions)
    }

    @Test
    fun t03_confirmedManualRefreshResetsPendingCount() {
        val executor = FakeRefreshExecutor()
        val coordinator = RefreshCoordinator(executor, RefreshInterval.Every(5))
        val ids = SessionTransitionIds()

        repeat(4) {
            coordinator.onTransition(TransitionEvent(ids.nextId(), TransitionKind.LIBRARY_PAGE_CHANGE))
        }
        assertEquals(4L, coordinator.state.pendingTransitions)
        assertEquals(0, executor.totalRefreshCallCount)

        val manual = coordinator.requestManualRefresh()
        assertTrue(manual is RefreshExecutionResult.Confirmed)
        assertEquals(1, executor.manualCallCount)
        assertEquals(0L, coordinator.state.pendingTransitions)

        repeat(4) {
            coordinator.onTransition(TransitionEvent(ids.nextId(), TransitionKind.LIBRARY_PAGE_CHANGE))
        }
        assertEquals(4L, coordinator.state.pendingTransitions)
        assertEquals(0, executor.automaticCallCount)

        coordinator.onTransition(TransitionEvent(ids.nextId(), TransitionKind.LIBRARY_PAGE_CHANGE))
        assertEquals(1, executor.manualCallCount)
        assertEquals(1, executor.automaticCallCount)
        assertEquals(0L, coordinator.state.pendingTransitions)
    }

    @Test
    fun t04_nonConfirmedManualResultsKeepAccumulatedProgressAndNeverRecurse() {
        val nonSuccessResults = listOf(
            RefreshExecutionResult.Failure("Временная ошибка"),
            RefreshExecutionResult.Unsupported("Нет доступа"),
            RefreshExecutionResult.SettingsOpened("com.haoqing.settings/.AppRefresh"),
            RefreshExecutionResult.DispatchedUnconfirmed("vendor-hook", "Отправка не подтверждена")
        )

        for (outcome in nonSuccessResults) {
            val executor = FakeRefreshExecutor().enqueueResult(outcome)
            val coordinator = RefreshCoordinator(executor, RefreshInterval.Every(5))
            val ids = SessionTransitionIds()

            repeat(4) {
                coordinator.onTransition(TransitionEvent(ids.nextId(), TransitionKind.SCREEN_CHANGE))
            }
            assertEquals(4L, coordinator.state.pendingTransitions)

            val result = coordinator.requestManualRefresh()
            assertEquals(outcome, result)
            assertEquals(1, executor.manualCallCount)
            assertEquals(0, executor.automaticCallCount)
            // Accumulated 4 steps must not be lost.
            assertEquals(4L, coordinator.state.pendingTransitions)
            // Notification hook does not trigger any hardware call.
            assertEquals(1, executor.totalRefreshCallCount)
        }
    }

    @Test
    fun t05_intervalChangeResetsCounterWhileSameIntervalPreservesProgress() {
        // Part 1: change mode 5 -> 3 after 4 steps resets to 0
        val exec1 = FakeRefreshExecutor()
        val coord1 = RefreshCoordinator(exec1, RefreshInterval.Every(5))
        val ids1 = SessionTransitionIds()

        repeat(4) { coord1.onTransition(TransitionEvent(ids1.nextId(), TransitionKind.LIBRARY_PAGE_CHANGE)) }
        assertEquals(4L, coord1.state.pendingTransitions)

        coord1.syncInterval(RefreshInterval.Every(3))
        assertEquals(0L, coord1.state.pendingTransitions)

        repeat(2) { coord1.onTransition(TransitionEvent(ids1.nextId(), TransitionKind.LIBRARY_PAGE_CHANGE)) }
        assertEquals(0, exec1.automaticCallCount)
        coord1.onTransition(TransitionEvent(ids1.nextId(), TransitionKind.LIBRARY_PAGE_CHANGE))
        assertEquals(1, exec1.automaticCallCount)

        // Part 2: re-selecting 5 after 4 steps does NOT reset progress
        val exec2 = FakeRefreshExecutor()
        val coord2 = RefreshCoordinator(exec2, RefreshInterval.Every(5))
        val ids2 = SessionTransitionIds()

        repeat(4) { coord2.onTransition(TransitionEvent(ids2.nextId(), TransitionKind.LIBRARY_PAGE_CHANGE)) }
        coord2.syncInterval(RefreshInterval.Every(5))
        assertEquals(4L, coord2.state.pendingTransitions)

        coord2.onTransition(TransitionEvent(ids2.nextId(), TransitionKind.LIBRARY_PAGE_CHANGE))
        assertEquals(1, exec2.automaticCallCount)
    }

    @Test
    fun t06_monotonicDeduplicationIgnoresImmediateAndLateDuplicatesButCountsRevisitedTarget() {
        val executor = FakeRefreshExecutor()
        val coordinator = RefreshCoordinator(executor, RefreshInterval.Every(3))
        coordinator.recordInitialSurface("A")

        // A -> B with id=1 twice
        assertEquals(
            TransitionOutcome.COUNTED,
            coordinator.onTransition(TransitionEvent(1L, TransitionKind.SCREEN_CHANGE, "B")).outcome
        )
        assertEquals(
            TransitionOutcome.IGNORED_DUPLICATE,
            coordinator.onTransition(TransitionEvent(1L, TransitionKind.SCREEN_CHANGE, "B")).outcome
        )
        assertEquals(1L, coordinator.state.pendingTransitions)

        // B -> A with id=2
        assertEquals(
            TransitionOutcome.COUNTED,
            coordinator.onTransition(TransitionEvent(2L, TransitionKind.SCREEN_CHANGE, "A")).outcome
        )
        assertEquals(2L, coordinator.state.pendingTransitions)

        // Late replay of id=1 ignored
        assertEquals(
            TransitionOutcome.IGNORED_DUPLICATE,
            coordinator.onTransition(TransitionEvent(1L, TransitionKind.SCREEN_CHANGE, "B")).outcome
        )
        assertEquals(2L, coordinator.state.pendingTransitions)
        assertEquals(0, executor.automaticCallCount)

        // A -> B with new id=3 triggers refresh (revisiting B in a new transition is valid)
        val third = coordinator.onTransition(TransitionEvent(3L, TransitionKind.SCREEN_CHANGE, "B"))
        assertEquals(TransitionOutcome.AUTO_REFRESH_TRIGGERED, third.outcome)
        assertEquals(1, executor.automaticCallCount)
        assertEquals(0L, coordinator.state.pendingTransitions)
        assertEquals("B", coordinator.state.currentSurface)
    }

    @Test
    fun t07_nonNavigationEventsAddZeroStepsAndRerenderOfSamePageCountsOnce() {
        val executor = FakeRefreshExecutor()
        val coordinator = RefreshCoordinator(executor, RefreshInterval.Every(2))

        // Initial desktop show, restore, resume without navigation: 0 steps
        coordinator.recordInitialSurface("desktop")
        coordinator.onVisibilityChanged(true)
        coordinator.onVisibilityChanged(false)
        coordinator.onVisibilityChanged(true)
        coordinator.syncInterval(RefreshInterval.Every(2))
        assertEquals(0L, coordinator.state.pendingTransitions)

        // One real page change accompanied by repeated render callbacks carrying the same event id -> 1 step
        val pageChangeId = 1L
        coordinator.onTransition(TransitionEvent(pageChangeId, TransitionKind.LIBRARY_PAGE_CHANGE, "lib:p1"))
        coordinator.onTransition(TransitionEvent(pageChangeId, TransitionKind.LIBRARY_PAGE_CHANGE, "lib:p1"))
        coordinator.onTransition(TransitionEvent(pageChangeId, TransitionKind.LIBRARY_PAGE_CHANGE, "lib:p1"))
        assertEquals(1L, coordinator.state.pendingTransitions)
        assertEquals(0, executor.automaticCallCount)
    }

    @Test
    fun t08_simultaneousCycleDeduplicationAndTwoDistinctPageChangesAtN1() {
        // Part 1: Simultaneous threshold + re-entrant manual + cycle-scoped manual + duplicate confirmation -> 1 call
        lateinit var coordinator: RefreshCoordinator
        var reentrantResult: RefreshExecutionResult? = null
        val executor = FakeRefreshExecutor(
            refreshHandler = { trigger, _ ->
                if (trigger == RefreshTrigger.AUTOMATIC) {
                    // Simulate re-entrant manual click and confirmation callback while auto refresh is running
                    reentrantResult = coordinator.requestManualRefresh()
                    coordinator.notifyManualRefreshConfirmed()
                }
                RefreshExecutionResult.Confirmed("fake-epd")
            }
        )
        coordinator = RefreshCoordinator(executor, RefreshInterval.Every(2))
        val cycleBefore = coordinator.state.cycleId

        coordinator.onTransition(TransitionEvent(1L, TransitionKind.LIBRARY_PAGE_CHANGE))
        coordinator.onTransition(TransitionEvent(2L, TransitionKind.LIBRARY_PAGE_CHANGE))

        // Cycle-scoped manual request for the cycle that was just refreshed does not fire a second time
        val sameCycleManual = coordinator.requestManualRefresh(forCycleId = cycleBefore)
        coordinator.notifyManualRefreshConfirmed()

        assertTrue(reentrantResult is RefreshExecutionResult.Failure)
        assertTrue(sameCycleManual is RefreshExecutionResult.Confirmed)
        assertEquals(1, executor.totalRefreshCallCount)
        assertEquals(0L, coordinator.state.pendingTransitions)

        // Part 2: Two distinct page changes at N=1 trigger two refreshes without arbitrary delay
        val execN1 = FakeRefreshExecutor()
        val coordN1 = RefreshCoordinator(execN1, RefreshInterval.Every(1))
        coordN1.onTransition(TransitionEvent(1L, TransitionKind.LIBRARY_PAGE_CHANGE, "p1"))
        coordN1.onTransition(TransitionEvent(2L, TransitionKind.LIBRARY_PAGE_CHANGE, "p2"))
        assertEquals(2, execN1.automaticCallCount)
        assertEquals(0L, coordN1.state.pendingTransitions)
    }

    @Test
    fun t09_autoRefreshHandlesUnsupportedExceptionsAndBoundedRetryWithoutOpeningSettings() {
        // Case A: Unsupported stops further automatic attempts immediately
        val unsupportedExec = FakeRefreshExecutor()
            .enqueueResult(RefreshExecutionResult.Unsupported("Нет аппаратной команды"))
        val coordUnsupported = RefreshCoordinator(unsupportedExec, RefreshInterval.Every(2))
        val idsA = SessionTransitionIds()

        repeat(6) {
            coordUnsupported.onTransition(TransitionEvent(idsA.nextId(), TransitionKind.SCREEN_CHANGE))
        }
        assertEquals(1, unsupportedExec.automaticCallCount)
        assertEquals(0, unsupportedExec.settingsCallCount)
        assertEquals(AutoRefreshBlockReason.UNSUPPORTED, coordUnsupported.state.autoBlockReason)

        // Case B: Transient exception + failure -> bounded cooldown of 1 full interval N, then stops after 2 failures
        val flakyExec = FakeRefreshExecutor()
            .enqueueThrow(IllegalStateException("EPD busy"))
            .enqueueResult(RefreshExecutionResult.Failure("Timeout", retryable = true))
        val coordFlaky = RefreshCoordinator(flakyExec, RefreshInterval.Every(3), maxConsecutiveAutoFailures = 2)
        val idsB = SessionTransitionIds()

        // Steps 1..3: first auto attempt fails (exception caught safely)
        repeat(3) { coordFlaky.onTransition(TransitionEvent(idsB.nextId(), TransitionKind.LIBRARY_PAGE_CHANGE)) }
        assertEquals(1, flakyExec.automaticCallCount)
        assertEquals(1, coordFlaky.state.consecutiveAutoFailures)
        assertEquals(3L, coordFlaky.state.stepsUntilNextAutoAttempt)
        assertEquals(3L, coordFlaky.state.pendingTransitions)

        // Steps 4..5: cooldown (no retries!)
        repeat(2) {
            val d = coordFlaky.onTransition(TransitionEvent(idsB.nextId(), TransitionKind.LIBRARY_PAGE_CHANGE))
            assertEquals(TransitionOutcome.AUTO_REFRESH_COOLDOWN, d.outcome)
        }
        assertEquals(1, flakyExec.automaticCallCount)

        // Step 6 (next full interval): second auto attempt fails -> blocked after 2 consecutive failures
        coordFlaky.onTransition(TransitionEvent(idsB.nextId(), TransitionKind.LIBRARY_PAGE_CHANGE))
        assertEquals(2, flakyExec.automaticCallCount)
        assertEquals(AutoRefreshBlockReason.CONSECUTIVE_FAILURES, coordFlaky.state.autoBlockReason)

        // Steps 7..15: no infinite retry loop and never opens settings
        repeat(9) {
            val d = coordFlaky.onTransition(TransitionEvent(idsB.nextId(), TransitionKind.LIBRARY_PAGE_CHANGE))
            assertEquals(TransitionOutcome.AUTO_REFRESH_BLOCKED, d.outcome)
        }
        assertEquals(2, flakyExec.automaticCallCount)
        assertEquals(0, flakyExec.settingsCallCount)
    }

    @Test
    fun t10_parserValidationAndIntMaxValueBoundaryWithoutOverflow() {
        val invalidInputs = listOf("", "   ", "0", "-1", "1.5", "1,5", "abc", "2147483648")
        for (raw in invalidInputs) {
            assertTrue("Expected Invalid for '$raw'", parseCustomRefreshInterval(raw) is CustomIntervalParseResult.Invalid)
        }
        assertEquals(CustomIntervalParseResult.Valid(1), parseCustomRefreshInterval("1"))
        assertEquals(CustomIntervalParseResult.Valid(7), parseCustomRefreshInterval(" 7 "))
        assertEquals(CustomIntervalParseResult.Valid(Int.MAX_VALUE), parseCustomRefreshInterval("2147483647"))

        // Boundary test at N = Int.MAX_VALUE via model state (no billion-step loop)
        val maxN = Int.MAX_VALUE
        val executor = FakeRefreshExecutor()
        val coordinator = RefreshCoordinator(
            executor = executor,
            initialInterval = RefreshInterval.Every(maxN),
            initialState = RefreshCounterState(
                interval = RefreshInterval.Every(maxN),
                pendingTransitions = maxN.toLong() - 2L,
                lastProcessedEventId = 10L
            )
        )

        // N - 1: no call, no overflow
        val beforeThreshold = coordinator.onTransition(TransitionEvent(11L, TransitionKind.SCREEN_CHANGE))
        assertEquals(TransitionOutcome.COUNTED, beforeThreshold.outcome)
        assertEquals(maxN.toLong() - 1L, coordinator.state.pendingTransitions)
        assertEquals(0, executor.automaticCallCount)

        // N: triggers cleanly and resets to 0
        val atThreshold = coordinator.onTransition(TransitionEvent(12L, TransitionKind.SCREEN_CHANGE))
        assertEquals(TransitionOutcome.AUTO_REFRESH_TRIGGERED, atThreshold.outcome)
        assertEquals(1, executor.automaticCallCount)
        assertEquals(0L, coordinator.state.pendingTransitions)
    }

    @Test
    fun t11_storeRoundtripAndRebindingDoesNotResetProgress() {
        val store = InMemoryIntervalStore()
        // Save custom 13, then select preset 10 while keeping lastCustom 13
        store.save(RefreshInterval.Every(13), 13)
        store.save(RefreshInterval.Every(10), 13)

        // Recreate coordinator initialized from store (independent of any first button click)
        val executor = FakeRefreshExecutor()
        val coordinator = RefreshCoordinator(
            executor = executor,
            initialInterval = store.loadInterval() ?: RefreshInterval.Every(RefreshInterval.DEFAULT_INTERVAL)
        )
        assertEquals(RefreshInterval.Every(10), coordinator.state.interval)
        assertEquals(13, store.loadLastCustom())

        // Accumulate 4 steps, then re-bind same settings -> progress preserved
        repeat(4) { i ->
            coordinator.onTransition(TransitionEvent(i + 1L, TransitionKind.LIBRARY_PAGE_CHANGE))
        }
        coordinator.syncInterval(store.loadInterval()!!)
        assertEquals(4L, coordinator.state.pendingTransitions)

        // Switch to Off, persist, then restore 10 -> starts fresh from 0 while lastCustom remains 13
        store.save(RefreshInterval.Off, store.loadLastCustom()!!)
        coordinator.syncInterval(RefreshInterval.Off)
        assertEquals(0L, coordinator.state.pendingTransitions)
        assertEquals(13, store.loadLastCustom())

        store.save(RefreshInterval.Every(10), store.loadLastCustom()!!)
        coordinator.syncInterval(RefreshInterval.Every(10))
        assertEquals(RefreshInterval.Every(10), coordinator.state.interval)
        assertEquals(13, store.loadLastCustom())
    }

    @Test
    fun t12_hiddenWindowAndScreenOffDoNotQueueOrTriggerRefreshes() {
        val executor = FakeRefreshExecutor()
        val coordinator = RefreshCoordinator(executor, RefreshInterval.Every(1))

        coordinator.onVisibilityChanged(false)
        val hidden1 = coordinator.onTransition(TransitionEvent(1L, TransitionKind.SCREEN_CHANGE))
        val hidden2 = coordinator.onTransition(TransitionEvent(2L, TransitionKind.LIBRARY_PAGE_CHANGE))
        val hiddenManual = coordinator.requestManualRefresh()

        assertEquals(TransitionOutcome.IGNORED_HIDDEN, hidden1.outcome)
        assertEquals(TransitionOutcome.IGNORED_HIDDEN, hidden2.outcome)
        assertTrue(hiddenManual is RefreshExecutionResult.Failure)
        assertEquals(0, executor.totalRefreshCallCount)
        assertEquals(0L, coordinator.state.pendingTransitions)

        // Returning to visible without a new transition triggers nothing
        coordinator.onVisibilityChanged(true)
        assertEquals(0, executor.totalRefreshCallCount)
        assertEquals(0L, coordinator.state.pendingTransitions)
    }
}
