package app.inkhome.feature.resume

import org.junit.Assert.*
import org.junit.Test

class WakeGateTest {
    private var time = 0L
    private val gate = WakeGate { time }.apply { resume() }

    @Test fun screenOffBeforePauseWaitsUntilInteractiveUnlockedAndResumed() {
        gate.screenOff()
        gate.pause(false)
        assertFalse(gate.consume(true, true))
        gate.resume()
        assertFalse(gate.consume(false, true))
        assertFalse(gate.consume(true, false))
        assertTrue(gate.consume(true, true))
        assertFalse(gate.consume(true, true))
    }

    @Test fun pauseBeforeBroadcastAndRecreationPreserveSingleReturn() {
        gate.pause(false)
        gate.screenOff()
        val recreated = WakeGate { time }.apply { restore(gate.pending); resume() }
        assertTrue(recreated.consume(true, true))
        assertFalse(recreated.consume(true, true))
    }

    @Test fun normalPauseOrRotationDoesNotCloseLibrary() {
        gate.pause(true)
        gate.resume()
        assertFalse(gate.consume(true, true))
    }

    @Test fun readerOrPickerInFrontCannotArmBackgroundLibrary() {
        gate.leave()
        gate.pause(false)
        gate.screenOff()
        gate.resume()
        assertFalse(gate.consume(true, true))
        gate.pause(true)
        time += WakeGate.TRANSITION_MS + 1
        gate.screenOff()
        gate.resume()
        assertFalse(gate.consume(true, true))
    }

    @Test fun deferredBookLaunchDoesNotSurviveHomeSleepOrLeaving() {
        for (interrupt in listOf(gate::explicitHome, gate::screenOff, gate::leave, { gate.pause(true) })) {
            gate.resume()
            val valid = gate.captureLaunch()
            assertTrue(valid())
            interrupt()
            gate.resume()
            assertFalse(valid())
        }
    }

    @Test fun explicitHomeCancelsOnlyCurrentSleep() {
        gate.screenOff()
        gate.explicitHome()
        assertFalse(gate.consume(true, true))
        gate.screenOff()
        assertTrue(gate.consume(true, true))
    }

    @Test fun delayedOffBehindDreamSurvivesStopAndWaitsForUnlock() {
        gate.pause(true)
        assertTrue(gate.awaitingOff)
        time += 6_000
        gate.screenOff()
        assertTrue(gate.pending)
        assertFalse(gate.awaitingOff)
        time += 45_000
        assertFalse(gate.consume(true, true))
        gate.resume()
        assertFalse(gate.consume(true, false))
        assertTrue(gate.consume(true, true))
        assertFalse(gate.consume(true, true))
    }

    @Test fun dreamOrLampWithDisplayOnDoesNotCountEvenAfterDelay() {
        gate.pause(true)
        time += 6_000
        gate.resume()
        assertFalse(gate.awaitingOff)
        assertFalse(gate.consume(true, true))
    }

    @Test fun leavingForReaderOrExplicitHomeCancelsGracePeriod() {
        for (exit in listOf(gate::leave, gate::explicitHome)) {
            gate.resume()
            gate.pause(true)
            exit()
            time += 200
            gate.screenOff()
            gate.resume()
            assertFalse(gate.consume(true, true))
        }
    }

    @Test fun delayedDisplayAndBroadcastTogetherGiveOneReturnPerCycle() {
        repeat(2) {
            gate.pause(true)
            time += 500
            gate.screenOff()
            gate.screenOff()
            gate.resume()
            assertTrue(gate.consume(true, true))
            assertFalse(gate.consume(true, true))
        }
    }

    @Test fun stoppedDesktopCannotClaimLibrarySleep() {
        gate.leave()
        gate.pause(true)
        val library = WakeGate { time }.apply { resume(); pause(true) }
        time += 6_000
        gate.screenOff()
        library.screenOff()
        library.resume()
        assertTrue(library.consume(true, true))
        gate.resume()
        assertFalse(gate.consume(true, true))
    }

    @Test fun e6HintThenPauseThenLateStopStillAcceptsOffExactlyOnce() {
        // PID 5669, R4a and LibraryActivity. Replay both possible OFF/stop orders.
        for (elapsed in listOf(5784L, 5759L, 5687L, 5748L, 5660L, 5645L)) {
            for (offFirst in listOf(false, true)) {
                val launch = gate.captureLaunch()
                gate.userLeaveHint()
                assertFalse(launch())
                gate.pause(true)
                assertTrue(gate.awaitingOff)
                time += elapsed
                if (offFirst) gate.screenOff()
                gate.stoppedWhileInteractive()
                gate.screenOff()
                assertTrue(gate.pending)
                assertFalse(gate.consume(true, true))
                time += 60_000
                gate.resume()
                assertFalse(gate.consume(true, false))
                assertTrue(gate.consume(true, true))
                assertFalse(gate.consume(true, true))
            }
        }
    }

    @Test fun hintAloneNeverInfersSleep() {
        gate.userLeaveHint()
        gate.pause(true)
        time += 5_800
        gate.stoppedWhileInteractive()
        time += 2_000
        gate.resume()
        assertFalse(gate.consume(true, true))
    }

    @Test fun explicitDepartureAfterHintBlocksReaderSleep() {
        gate.userLeaveHint()
        gate.leave()
        gate.pause(true)
        assertFalse(gate.awaitingOff)
        time += 5_800
        gate.screenOff()
        gate.resume()
        assertFalse(gate.consume(true, true))
    }

    @Test fun quickStopToSystemHomeDoesNotClaimSubsequentSleep() {
        gate.userLeaveHint()
        gate.pause(true)
        time += 450
        gate.stoppedWhileInteractive()
        assertFalse(gate.awaitingOff)
        time += 5_300
        gate.screenOff()
        gate.resume()
        assertFalse(gate.consume(true, true))
    }

    @Test fun offBeforeHintIsNotLostButExplicitHomeWins() {
        for (home in listOf(false, true)) {
            gate.screenOff()
            gate.userLeaveHint()
            gate.pause(false)
            gate.resume()
            if (home) gate.explicitHome()
            assertEquals(!home, gate.consume(true, true))
        }
    }

    @Test fun pendingOffSurvivesQuickStopAndHintExpiresOnNextResume() {
        gate.userLeaveHint()
        gate.pause(true)
        gate.screenOff()
        gate.stoppedWhileInteractive()
        gate.resume()
        assertTrue(gate.consume(true, true))
        gate.pause(true)
        gate.stoppedWhileInteractive()
        assertTrue(gate.awaitingOff)
    }

    @Test fun hintDoesNotExtendFifteenSecondLimit() {
        gate.userLeaveHint()
        gate.pause(true)
        time += 15_001
        gate.screenOff()
        gate.resume()
        assertFalse(gate.consume(true, true))
    }

    @Test fun delayedHomeStopOverTwoSecondsDoesNotClaimSubsequentSleepWithin15s() {
        // Reproduces E6 N1 (2603 ms) and 0.5.0 HOME exit (2235 ms), plus slower 4000 ms stops.
        for (stopDelay in listOf(2_235L, 2_603L, 4_000L)) {
            gate.resume()
            gate.userLeaveHint()
            gate.pause(true)
            assertTrue(gate.awaitingOff)
            time += stopDelay
            gate.stoppedWhileInteractive()
            assertFalse("Stop at ${stopDelay}ms must close grace window", gate.awaitingOff)
            assertEquals(0L, gate.remainingGraceMs())
            // User then sleeps on system HOME well inside the 15 s ceiling.
            time += 5_000
            gate.screenOff()
            assertFalse(gate.pending)
            // Later ordinary Preview launch must not fire a delayed WAKE.
            gate.explicitPreview()
            gate.resume()
            assertFalse(gate.consume(true, true))
        }
    }

    @Test fun verySlowInteractiveStopCapsRaceWindowAndBlocksLaterSleep() {
        gate.userLeaveHint()
        gate.pause(true)
        time += 4_800
        gate.stoppedWhileInteractive()
        assertTrue(gate.awaitingOff)
        assertEquals(WakeGate.POST_STOP_RACE_MS, gate.remainingGraceMs())
        // Sleep arriving more than POST_STOP_RACE_MS after stop while interactive must not arm WAKE.
        time += WakeGate.POST_STOP_RACE_MS + 1
        assertFalse(gate.awaitingOff)
        gate.screenOff()
        assertFalse(gate.pending)
        gate.resume()
        assertFalse(gate.consume(true, true))
    }

    @Test fun lateStopImmediatelyBeforeDisplayOffRaceStillArmsOnce() {
        gate.userLeaveHint()
        gate.pause(true)
        time += 5_700
        gate.stoppedWhileInteractive()
        assertTrue(gate.awaitingOff)
        time += 400
        gate.screenOff()
        assertTrue(gate.pending)
        assertFalse(gate.awaitingOff)
        gate.resume()
        assertTrue(gate.consume(true, true))
        assertFalse(gate.consume(true, true))
    }

    @Test fun explicitPreviewCancelsResidualPendingWakeAndDeferredLaunch() {
        val launch = gate.captureLaunch()
        assertTrue(launch())
        gate.screenOff()
        assertTrue(gate.pending)
        gate.pause(false)
        gate.explicitPreview()
        assertFalse(gate.pending)
        assertFalse(launch())
        gate.resume()
        assertFalse(gate.consume(true, true))
    }

    @Test fun processLossAfterHomeStopOrPreviewNeverFiresDelayedWake() {
        // Case A: real sleep before process death preserves single WAKE upon direct wake restore.
        gate.screenOff()
        val restoredWake = WakeGate { time }.apply { restore(gate.pending); resume() }
        assertTrue(restoredWake.consume(true, true))
        assertFalse(restoredWake.consume(true, true))

        // Case B: HOME stop (> 2 s) followed by sleep before process death -> saved pending is false.
        val homeGate = WakeGate { time }.apply { resume() }
        homeGate.userLeaveHint()
        homeGate.pause(true)
        time += 2_603
        homeGate.stoppedWhileInteractive()
        time += 4_000
        homeGate.screenOff()
        val restoredAfterHome = WakeGate { time }.apply { restore(homeGate.pending); resume() }
        assertFalse(restoredAfterHome.consume(true, true))

        // Case C: explicit Preview after restoring pending state clears delayed WAKE.
        val restoredThenPreview = WakeGate { time }.apply {
            restore(true)
            explicitPreview()
            resume()
        }
        assertFalse(restoredThenPreview.consume(true, true))
    }

    @Test fun sleepWithDialogOpenArmsSingleWakeWithoutRepeatLaunch() {
        // Models sleeping while a dialog ("Жесты InkHome" or "Заставки") is open on MainActivity.
        val launch = gate.captureLaunch()
        gate.userLeaveHint()
        assertFalse(launch())
        gate.pause(true)
        time += 5_700
        gate.screenOff()
        assertTrue(gate.pending)
        gate.resume()
        // First consume triggers showShelfAfterWake() (dismissing dialogs + collapsing shade).
        assertTrue(gate.consume(true, true))
        // Re-focus / second check produces zero repeat WAKE.
        assertFalse(gate.consume(true, true))
    }
}
