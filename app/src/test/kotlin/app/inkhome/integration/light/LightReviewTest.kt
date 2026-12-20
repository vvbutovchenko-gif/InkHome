package app.inkhome.integration.light

import app.inkhome.contracts.ActionResult
import app.inkhome.contracts.DevicePort
import app.inkhome.feature.panel.PanelController
import app.inkhome.feature.panel.PanelStatus
import app.inkhome.feature.panel.PanelStatusProvider
import org.junit.Assert.*
import org.junit.Test

class LightReviewTest {
    private val fake = FakeLightSystemGateway().apply { setConfirmedLevel(35) }
    private val store = InMemoryLightPreferenceStore()
    private fun visible(gateway: LightSystemGateway = fake) =
        LightController(gateway, store).apply { onScreenVisible() }

    private val env = FakeAndroidLightEnvironment(TestLightScales.MODEL_TEST, TestLightScales.FW_V1).apply {
        snapshot = SystemBrightnessSnapshot(35, 0)
        writeSettingsGranted = true
        writeSettingsInManifest = true
    }

    @Test fun noWritesInAutoOrUnknownMode() {
        val adapter = MeebookLightAdapter(env, configuredScale = TestLightScales.linear100())
        for (mode in listOf(1, null)) {
            env.snapshot = SystemBrightnessSnapshot(35, mode)
            assertFalse(adapter.probeCapabilities().canWriteDirect)
            assertFalse(adapter.writeLevel(45, 45) is LightWriteOutcome.Confirmed)
        }
        assertTrue(env.rawWrites.isEmpty())
    }

    @Test fun noConfirmationWithoutMatchingReadback() {
        val stale = object : AndroidLightEnvironment by env {
            override fun writeSystemBrightnessRaw(rawValue: Int) = true
        }
        val adapter = MeebookLightAdapter(stale, configuredScale = TestLightScales.linear100())
        assertFalse(adapter.writeLevel(55, 55) is LightWriteOutcome.Confirmed)
    }

    @Test fun unchangedReadbackCannotProveOff() {
        val adapter = MeebookLightAdapter(env, configuredScale = TestLightScales.linear100(),
            directPowerOffWriter = { true })
        assertFalse(adapter.writePowerOff() is LightWriteOutcome.Confirmed)
    }

    @Test fun wrongPowerDoesNotUpdatePreference() {
        val c = visible()
        fake.scriptedWriteOutcomes.add(LightWriteOutcome.Confirmed(fake.currentReading))
        assertFalse(c.turnOff() is LightCommandResult.Confirmed)
        assertEquals(LightPowerState.ON, c.state.preference.desiredPower)
    }

    @Test fun invalidArgumentCannotSwitchOff() {
        val c = visible()
        c.setPercent(-1)
        c.setPercent(101)
        assertEquals(0, fake.totalWriteCount)
    }

    @Test fun sleepingHiddenAndDisposedRejectWrites() {
        val c = visible()
        c.onDisplayPowerChanged(true)
        c.turnOff()
        c.onDisplayPowerChanged(false)
        c.onScreenHidden()
        c.step(+1)
        c.dispose()
        c.setPercent(99)
        assertEquals(0, fake.totalWriteCount)
    }

    @Test fun lateObserverAfterReopenDoesNotOverwriteNewValue() {
        val callbacks = mutableListOf<(RawLightReading) -> Unit>()
        val gateway = object : LightSystemGateway by fake {
            override fun subscribeExternalChanges(onChanged: (RawLightReading) -> Unit): LightSubscription {
                callbacks.add(onChanged)
                return LightSubscription {}
            }
        }
        val c = visible(gateway)
        val old = fake.currentReading
        c.onScreenHidden()
        fake.setConfirmedLevel(15)
        c.onScreenVisible()
        callbacks.first()(old)
        assertEquals(15, c.state.uiLightPercent)
        assertEquals(15, store.stored?.lastNonZeroPercent)
    }

    @Test fun externalChangeClearsPendingUi() {
        val c = visible()
        fake.scriptedWriteOutcomes.add(LightWriteOutcome.Pending(1L))
        c.setPercent(55)
        assertEquals(1L, c.state.pendingRequestId)
        fake.emitExternal(fake.currentReading.copy(rawValue = 15))
        assertNull(c.state.pendingRequestId)
        assertEquals(15, c.state.uiLightPercent)
    }

    @Test fun discreteStepMovesToNextDistinctLevel() {
        fake.verifiedScale = TestLightScales.nonLinearDiscrete()
        fake.setConfirmedLevel(25)
        val c = visible()
        c.step(+1)
        assertEquals(50, c.state.uiLightPercent)
        c.step(-1)
        assertEquals(25, c.state.uiLightPercent)
    }

    @Test fun pendingBootAttemptCannotRepeatEvenAfterRecreation() {
        visible().dispose()
        fake.setConfirmedOff()
        fake.scriptedWriteOutcomes.add(LightWriteOutcome.Pending(5L))
        repeat(2) {
            LightController(fake, store).evaluateBootRestore("one", true, true)
        }
        assertEquals(1, fake.totalWriteCount)
    }

    private fun panel() = PanelController(
        DevicePort { error("Unexpected fallback dispatch: $it") },
        PanelStatusProvider { PanelStatus("11:00", "13 декабря") }
    )

    @Test fun windowTracksShadeFocusScreenAndOwnerWithoutPolling() {
        val panel = panel()
        val window = LightWindow(panel) { LightController(fake, store) }
        panel.onScreenVisible()
        window.resume(true)
        assertEquals(0, fake.readCount)
        panel.expand()
        window.resume(true)
        window.focus(true)
        panel.refreshStatus()
        assertEquals(1, fake.readCount)
        assertEquals(1, fake.activeSubscriptions)
        window.focus(false)
        assertEquals(1, fake.activeSubscriptions)
        fake.emitExternal(fake.currentReading.copy(rawValue = 15))
        assertEquals(15, panel.state.lightPercent)
        window.focus(true)
        assertEquals(15, panel.state.lightPercent)
        panel.onScreenHidden()
        assertEquals(0, fake.activeSubscriptions)
        panel.onScreenVisible()
        assertEquals(1, fake.activeSubscriptions)
        panel.collapse()
        assertEquals(0, fake.activeSubscriptions)
        panel.expand()
        window.pause()
        assertEquals(0, fake.activeSubscriptions)
        window.resume(false)
        assertEquals(1, fake.activeSubscriptions)
        window.focus(true)
        assertEquals(1, fake.activeSubscriptions)
        window.destroy()
        window.resume(true)
        assertEquals(0, fake.activeSubscriptions)
        assertEquals(0, fake.totalWriteCount)
    }

    @Test fun boundPanelStepsAndRestoresLastExternalLevel() {
        val panel = panel()
        val window = LightWindow(panel) { LightController(fake, store) }
        window.resume(true)
        panel.onScreenVisible()
        panel.expand()
        assertEquals(ActionResult.Done, panel.stepLight(1))
        assertEquals(40, panel.state.lightPercent)
        fake.emitExternal(fake.currentReading.copy(rawValue = 15))
        assertEquals(ActionResult.Done, panel.toggleLight())
        assertEquals(0, panel.state.lightPercent)
        assertEquals(ActionResult.Done, panel.toggleLight())
        assertEquals(15, panel.state.lightPercent)
        assertEquals(3, fake.totalWriteCount)
        window.destroy()
    }

    @Test fun downstreamViewListenerReceivesFreshLightStateOnExpand() {
        val panel = panel()
        val window = LightWindow(panel) { LightController(fake, store) }
        window.resume(true)
        var rendered: app.inkhome.feature.panel.PanelState? = null
        panel.addListener { rendered = it }
        panel.onScreenVisible()
        panel.expand()
        assertEquals(35, rendered?.lightPercent)
        assertTrue(rendered?.capabilities?.isInteractive(app.inkhome.feature.panel.PanelActionKey.SET_LIGHT) == true)
        window.destroy()
    }

    @Test fun missingHistoryIdentityBlocksBootAndTurnOn() {
        val history = LightPreference(lastNonZeroPercent = 35, desiredPower = LightPowerState.ON)
        fake.setConfirmedOff()
        val c = LightController(fake, InMemoryLightPreferenceStore(history))
        c.evaluateBootRestore("one", true, true)
        c.onScreenVisible()
        assertTrue(c.turnOn() is LightCommandResult.NeedUserSelection)
        assertEquals(0, fake.totalWriteCount)
    }

    @Test fun rawOffRequiresMatchingReadbackAndManualMode() {
        val scale = MonotonicTableLightScale("raw", env.deviceModel, env.firmwareId,
            TestLightScales.linear100().steps, supportsExplicitOffFlag = false, rawOffValue = 0)
        val adapter = MeebookLightAdapter(env, configuredScale = scale)
        val c = visible(adapter)
        assertTrue(c.turnOff() is LightCommandResult.Confirmed)
        assertEquals(0, c.state.uiLightPercent)
        assertTrue(c.turnOn() is LightCommandResult.Confirmed)
        assertEquals(35, c.state.uiLightPercent)
        env.snapshot = SystemBrightnessSnapshot(35, 1)
        assertFalse(adapter.writePowerOff() is LightWriteOutcome.Confirmed)
        assertEquals(listOf(0, 35), env.rawWrites)
    }

    @Test fun explicitOffNeedsIndependentPowerFlag() {
        env.snapshot = SystemBrightnessSnapshot(35, 0, powerFlag = LightPowerState.ON)
        val adapter = MeebookLightAdapter(env, configuredScale = TestLightScales.linear100(),
            directPowerOffWriter = { true })
        assertTrue(adapter.writePowerOff() is LightWriteOutcome.DispatchedUnconfirmed)
    }
}
