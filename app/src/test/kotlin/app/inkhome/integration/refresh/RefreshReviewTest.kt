package app.inkhome.integration.refresh

import app.inkhome.feature.panel.RefreshInterval
import org.junit.Assert.*
import org.junit.Test

class RefreshReviewTest {
    private val fake = FakeRefreshExecutor()
    private val counter = RefreshCoordinator(fake, RefreshInterval.Every(3))
    private fun step(id: Long) = counter.onTransition(TransitionEvent(id, TransitionKind.SCREEN_CHANGE))

    @Test fun hiddenEventCannotReplayOnWake() {
        counter.onVisibilityChanged(false)
        step(1)
        counter.onVisibilityChanged(true)
        assertEquals(TransitionOutcome.IGNORED_DUPLICATE, step(1).outcome)
        assertEquals(0L, counter.state.pendingTransitions)
    }

    @Test fun repeatedAcknowledgementDoesNotResetLaterSteps() {
        counter.requestManualRefresh()
        counter.notifyManualRefreshConfirmed()
        step(1)
        counter.notifyManualRefreshConfirmed()
        assertEquals(1L, counter.state.pendingTransitions)
        assertEquals(2L, counter.state.cycleId)
    }

    @Test fun retiredCycleRemainsDeduplicatedAcrossMultipleRefreshes() {
        repeat(3) { counter.requestManualRefresh() }
        counter.requestManualRefresh(1)
        assertEquals(3, fake.manualCallCount)
    }

    @Test fun unknownCycleCannotReportSuccess() {
        assertTrue(counter.requestManualRefresh(0) is RefreshExecutionResult.Failure)
        assertTrue(counter.requestManualRefresh(2) is RefreshExecutionResult.Failure)
        assertEquals(0, fake.totalRefreshCallCount)
    }

    @Test fun manualFailureDoesNotDisableIndependentAutomaticCapability() {
        fake.enqueueResult(RefreshExecutionResult.Unsupported("manual"))
        step(1)
        counter.requestManualRefresh()
        step(2)
        step(3)
        assertEquals(1, fake.automaticCallCount)
    }

    @Test fun ignoresForeignAndPrivateSettingsActivities() {
        val env = object : AndroidRefreshEnvironment {
            override fun resolveRefreshSettingsTargets(action: String, preferredPackages: List<String>) =
                listOf(ResolvedRefreshTarget("other.app", "Handler"),
                    ResolvedRefreshTarget("com.haoqing.settings", "Private", false))
            override fun launchSettingsTarget(action: String, target: ResolvedRefreshTarget): SettingsLaunchOutcome =
                error("Unexpected settings launch")
        }
        val adapter = MeebookRefreshAdapter(env)
        assertFalse(adapter.probe().settingsActionAvailable)
        assertTrue(adapter.openRefreshSettings() is RefreshExecutionResult.Unsupported)
    }
}
