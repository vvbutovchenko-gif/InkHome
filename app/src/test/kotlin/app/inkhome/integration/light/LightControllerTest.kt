package app.inkhome.integration.light

import app.inkhome.contracts.ActionResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LightControllerTest {

    // T01: First launch without history, unknown observation, then explicit turnOn().
    @Test
    fun t01_firstLaunchNoHistoryUnknownAndExplicitTurnOn() {
        val gateway = FakeLightSystemGateway().apply {
            currentReading = RawLightReading(rawValue = null, powerFlag = LightPowerState.UNKNOWN)
        }
        val store = InMemoryLightPreferenceStore(initial = null)
        val controller = LightController(gateway, store)

        controller.onScreenVisible()

        assertEquals(LightPowerState.UNKNOWN, controller.state.observation.power)
        assertNull(controller.state.observation.percent)
        assertNull(controller.state.uiLightPercent)
        assertEquals(0, gateway.totalWriteCount)
        assertEquals(0, gateway.openPanelCount)
        assertNull(store.stored)

        val result = controller.turnOn()

        assertTrue(result is LightCommandResult.NeedUserSelection)
        assertEquals(0, gateway.totalWriteCount)
        assertEquals(0, gateway.openPanelCount)
        assertNull(controller.state.observation.percent)
        assertNull(controller.state.preference.lastNonZeroPercent)
        assertNull(store.stored)
    }

    // T02: Confirmed 35%, turnOff, repeat turnOff, turnOn -> restores 35 once.
    @Test
    fun t02_confirmed35_turnOff_repeatTurnOff_turnOn() {
        val gateway = FakeLightSystemGateway()
        gateway.setConfirmedLevel(35)
        val store = InMemoryLightPreferenceStore()
        val controller = LightController(gateway, store)
        controller.onScreenVisible()

        assertEquals(35, controller.state.observation.percent)
        assertEquals(LightPowerState.ON, controller.state.observation.power)
        assertEquals(35, store.stored?.lastNonZeroPercent)
        assertEquals(0, gateway.totalWriteCount)

        val off1 = controller.turnOff()
        assertTrue(off1 is LightCommandResult.Confirmed)
        assertEquals(LightPowerState.OFF, controller.state.observation.power)
        assertEquals(0, controller.state.uiLightPercent)
        assertEquals(LightPowerState.OFF, store.stored?.desiredPower)
        assertEquals(35, store.stored?.lastNonZeroPercent)
        assertEquals(1, gateway.writePowerOffCount)
        assertEquals(1, gateway.totalWriteCount)

        val off2 = controller.turnOff()
        assertTrue(off2 is LightCommandResult.Confirmed)
        assertEquals(1, gateway.writePowerOffCount)
        assertEquals(1, gateway.totalWriteCount)

        val on1 = controller.turnOn()
        assertTrue(on1 is LightCommandResult.Confirmed)
        assertEquals(35, (on1 as LightCommandResult.Confirmed).actualPercent)
        assertEquals(LightPowerState.ON, controller.state.observation.power)
        assertEquals(35, controller.state.observation.percent)
        assertEquals(LightPowerState.ON, store.stored?.desiredPower)
        assertEquals(35, store.stored?.lastNonZeroPercent)
        assertEquals(1, gateway.writeLevelCount)
        assertEquals(2, gateway.totalWriteCount)
    }

    // T03: From 35%, external panel sets 15%, then turnOff and turnOn via module -> restores 15.
    @Test
    fun t03_externalChangeTo15_overrides35_turnOffAndTurnOnRestores15() {
        val gateway = FakeLightSystemGateway()
        gateway.setConfirmedLevel(35)
        val store = InMemoryLightPreferenceStore()
        val controller = LightController(gateway, store)
        controller.onScreenVisible()

        assertEquals(35, controller.state.preference.lastNonZeroPercent)
        assertEquals(0, gateway.totalWriteCount)

        gateway.emitExternal(
            RawLightReading(
                rawValue = 15,
                powerFlag = LightPowerState.ON,
                firmwareId = gateway.firmwareId
            )
        )

        assertEquals(LightObservationSource.EXTERNAL_CHANGE, controller.state.observation.source)
        assertEquals(15, controller.state.observation.percent)
        assertEquals(15, controller.state.preference.lastNonZeroPercent)
        assertEquals(15, store.stored?.lastNonZeroPercent)
        assertEquals(0, gateway.totalWriteCount)

        val off = controller.turnOff()
        assertTrue(off is LightCommandResult.Confirmed)
        assertEquals(LightPowerState.OFF, controller.state.observation.power)
        assertEquals(15, store.stored?.lastNonZeroPercent)
        assertEquals(1, gateway.totalWriteCount)

        val on = controller.turnOn()
        assertTrue(on is LightCommandResult.Confirmed)
        assertEquals(15, (on as LightCommandResult.Confirmed).actualPercent)
        assertEquals(15, controller.state.observation.percent)
        assertEquals(2, gateway.totalWriteCount)
    }

    // T04: External panel turns OFF while lastNonZero=35; hide, show, recreate process -> stays OFF.
    @Test
    fun t04_externalTurnOffPreservesLastNonZeroAcrossHideShowAndProcessRestart() {
        val gateway = FakeLightSystemGateway()
        gateway.setConfirmedLevel(35)
        val store = InMemoryLightPreferenceStore()
        val controller1 = LightController(gateway, store)
        controller1.onScreenVisible()

        gateway.emitExternal(
            RawLightReading(
                rawValue = 35,
                powerFlag = LightPowerState.OFF,
                firmwareId = gateway.firmwareId
            )
        )

        assertEquals(LightPowerState.OFF, controller1.state.observation.power)
        assertEquals(LightPowerState.OFF, store.stored?.desiredPower)
        assertEquals(35, store.stored?.lastNonZeroPercent)
        assertEquals(0, gateway.totalWriteCount)

        controller1.onScreenHidden()
        assertEquals(0, gateway.activeSubscriptions)
        controller1.onScreenVisible()
        assertEquals(LightPowerState.OFF, controller1.state.observation.power)
        assertEquals(35, controller1.state.preference.lastNonZeroPercent)
        assertEquals(0, gateway.totalWriteCount)
        controller1.dispose()

        // Simulate new process reading the same persisted store.
        val controller2 = LightController(gateway, store)
        controller2.onScreenVisible()

        assertEquals(LightPowerState.OFF, controller2.state.observation.power)
        assertEquals(LightPowerState.OFF, controller2.state.preference.desiredPower)
        assertEquals(35, controller2.state.preference.lastNonZeroPercent)
        assertEquals(0, gateway.totalWriteCount)
    }

    // T05: App hidden, 35% changed to 15% externally while hidden, return -> adopts 15, no counter-write,
    // repeated identical event produces zero extra disk writes.
    @Test
    fun t05_hiddenExternalChangeAdoptedOnReturnWithDeduplicatedStoreWrite() {
        val gateway = FakeLightSystemGateway()
        gateway.setConfirmedLevel(35)
        val store = InMemoryLightPreferenceStore()
        val controller = LightController(gateway, store)
        controller.onScreenVisible()
        controller.onScreenHidden()
        assertEquals(0, gateway.activeSubscriptions)

        store.resetCounts()
        // External gesture changes brightness while app is hidden.
        gateway.setConfirmedLevel(15)

        controller.onScreenVisible()

        assertEquals(15, controller.state.observation.percent)
        assertEquals(15, store.stored?.lastNonZeroPercent)
        assertEquals(0, gateway.totalWriteCount)
        assertEquals(1, store.diskWriteCount)

        // Repeating the same external observation must not cause another disk write.
        gateway.emitExternal(
            RawLightReading(
                rawValue = 15,
                powerFlag = LightPowerState.ON,
                firmwareId = gateway.firmwareId
            )
        )
        assertEquals(1, store.diskWriteCount)
        assertEquals(0, gateway.totalWriteCount)
    }

    // T06: No write permission, permission revoked between probe and action, then restored.
    @Test
    fun t06_writePermissionMissingRevokedAndRestoredWithoutRestart() {
        val gateway = FakeLightSystemGateway().apply {
            writeSettingsGranted = false
            setConfirmedLevel(35)
        }
        val store = InMemoryLightPreferenceStore(
            LightPreference(
                lastNonZeroPercent = 35,
                desiredPower = LightPowerState.ON,
                scaleId = TestLightScales.linear100().scaleId,
                firmwareId = TestLightScales.FW_V1
            )
        )
        val controller = LightController(gateway, store)
        controller.onScreenVisible()

        assertFalse(controller.state.capabilities.canWriteDirect)
        val deniedInitial = controller.setPercent(50)
        assertTrue(deniedInitial is LightCommandResult.PermissionDenied)
        assertNotEquals(ActionResult.Done, deniedInitial.toActionResult())
        assertEquals(0, gateway.openPanelCount)
        assertEquals(35, store.stored?.lastNonZeroPercent)

        // Grant permission, then revoke right before write execution.
        gateway.writeSettingsGranted = true
        assertTrue(controller.recheckCapabilities().canWriteDirect)
        gateway.scriptedWriteOutcomes.addLast(
            LightWriteOutcome.PermissionDenied(LightStrings.WRITE_PERMISSION_REVOKED)
        )
        val revokedResult = controller.setPercent(60)
        assertTrue(revokedResult is LightCommandResult.PermissionDenied)
        assertFalse(controller.state.capabilities.canWriteDirect)
        assertEquals(0, gateway.openPanelCount)
        assertEquals(35, store.stored?.lastNonZeroPercent)

        // Restore permission without recreating controller (no process restart).
        gateway.writeSettingsGranted = true
        val restoredCaps = controller.recheckCapabilities()
        assertTrue(restoredCaps.canWriteDirect)

        val ok = controller.setPercent(60)
        assertTrue(ok is LightCommandResult.Confirmed)
        assertEquals(60, controller.state.observation.percent)
        assertEquals(60, store.stored?.lastNonZeroPercent)
        assertEquals(0, gateway.openPanelCount)
    }

    // T07: Read error, empty response, corrupted store, invalid raw value.
    @Test
    fun t07_readErrorEmptyResponseCorruptedStoreAndInvalidRawDoNotCorruptState() {
        // 1. Corrupted store does not crash or produce fake 0%.
        val corruptedStore = InMemoryLightPreferenceStore(throwOnLoad = true)
        val gw1 = FakeLightSystemGateway().apply {
            currentReading = RawLightReading(readError = "io_error")
        }
        val c1 = LightController(gw1, corruptedStore)
        c1.onScreenVisible()
        assertEquals(LightPowerState.UNKNOWN, c1.state.observation.power)
        assertNull(c1.state.observation.percent)
        assertNull(c1.state.uiLightPercent)
        assertEquals(0, gw1.totalWriteCount)

        // 2. Existing valid preference is not overwritten by read error, empty reading, or invalid raw.
        val validStore = InMemoryLightPreferenceStore(
            LightPreference(
                lastNonZeroPercent = 40,
                desiredPower = LightPowerState.ON,
                scaleId = TestLightScales.linear100().scaleId,
                firmwareId = TestLightScales.FW_V1
            )
        )
        val gw2 = FakeLightSystemGateway()
        gw2.setConfirmedLevel(40)
        val c2 = LightController(gw2, validStore)
        c2.onScreenVisible()

        // Read error
        gw2.emitExternal(RawLightReading(readError = "setting_not_found"))
        assertEquals(LightPowerState.UNKNOWN, c2.state.observation.power)
        assertNull(c2.state.observation.percent)
        assertEquals(40, validStore.stored?.lastNonZeroPercent)

        // Empty response
        gw2.emitExternal(RawLightReading(rawValue = null, powerFlag = LightPowerState.UNKNOWN))
        assertEquals(LightPowerState.UNKNOWN, c2.state.observation.power)
        assertNull(c2.state.observation.percent)
        assertEquals(40, validStore.stored?.lastNonZeroPercent)

        // Out-of-range invalid raw value
        gw2.emitExternal(RawLightReading(rawValue = 9999, powerFlag = LightPowerState.ON))
        assertEquals(LightPowerState.UNKNOWN, c2.state.observation.power)
        assertNull(c2.state.observation.percent)
        assertEquals(40, validStore.stored?.lastNonZeroPercent)
        assertEquals(0, gw2.totalWriteCount)
    }

    // T08: Raw 13 without known E6 profile; separately unknown firmware rejects old scale.
    @Test
    fun t08_raw13WithoutE6ProfileAndUnknownFirmwareRejectOldScale() {
        // Case A: Real E6 adapter with raw=13 and no verified scale.
        val e6Env = FakeAndroidLightEnvironment(
            deviceModel = "E6",
            firmwareId = "V2.0.0-2026091515"
        ).apply {
            snapshot = SystemBrightnessSnapshot(rawBrightness = 13, brightnessMode = 0)
            writeSettingsGranted = true
            writeSettingsInManifest = true
        }
        val e6Adapter = MeebookLightAdapter(env = e6Env, configuredScale = null)
        val e6Store = InMemoryLightPreferenceStore()
        val e6Controller = LightController(e6Adapter, e6Store)
        e6Controller.onScreenVisible()

        assertEquals(13, e6Controller.state.observation.rawValue)
        assertNull(e6Controller.state.observation.percent)
        assertNull(e6Controller.state.uiLightPercent)
        assertEquals(LightPowerState.UNKNOWN, e6Controller.state.observation.power)
        assertTrue(e6Controller.state.capabilities.canReadRaw)
        assertFalse(e6Controller.state.capabilities.canReadPercent)
        assertFalse(e6Controller.state.capabilities.canWriteDirect)

        val blockedWrite = e6Controller.setPercent(50)
        assertTrue(blockedWrite is LightCommandResult.Unsupported)
        assertTrue(e6Env.rawWrites.isEmpty())

        // Case B: Old scale bound to FW_V1 is rejected on FW_V2.
        val oldScale = TestLightScales.linear100(model = "E6", firmware = TestLightScales.FW_V1)
        val updatedFwEnv = FakeAndroidLightEnvironment(
            deviceModel = "E6",
            firmwareId = TestLightScales.FW_V2
        ).apply {
            snapshot = SystemBrightnessSnapshot(rawBrightness = 13, brightnessMode = 0)
            writeSettingsGranted = true
            writeSettingsInManifest = true
        }
        val updatedAdapter = MeebookLightAdapter(env = updatedFwEnv, configuredScale = oldScale)
        val updatedController = LightController(updatedAdapter, InMemoryLightPreferenceStore())
        updatedController.onScreenVisible()

        assertNull(updatedAdapter.verifiedScale)
        assertNull(updatedController.state.observation.percent)
        assertFalse(updatedController.state.capabilities.scaleVerified)
        assertFalse(updatedController.state.capabilities.canWriteDirect)
        assertTrue(updatedController.setPercent(50) is LightCommandResult.Unsupported)
        assertTrue(updatedFwEnv.rawWrites.isEmpty())
    }

    // T09: Non-linear scale: min, max, intermediate, between steps, positive request never turns off,
    // separate off flag, UI/cache get confirmed applied value rather than requested number.
    @Test
    fun t09_nonLinearScaleMonotonicityRoundingPositiveMinAndSeparateOffFlag() {
        val scale = TestLightScales.nonLinearDiscrete()
        val gateway = FakeLightSystemGateway(verifiedScale = scale)
        gateway.setConfirmedLevel(25)
        val store = InMemoryLightPreferenceStore()
        val controller = LightController(gateway, store)
        controller.onScreenVisible()

        // Verify strict monotonicity across 1..100.
        var prevRaw = -1
        var prevApplied = 0
        for (p in 1..100) {
            val conv = scale.percentToRaw(p)
            assertTrue("Monotonic raw at $p", conv.targetRaw >= prevRaw)
            assertTrue("Monotonic percent at $p", conv.appliedPercent >= prevApplied)
            assertTrue("Positive request $p must never map to 0%", conv.appliedPercent >= 1)
            prevRaw = conv.targetRaw
            prevApplied = conv.appliedPercent
        }

        // Min positive request (1%) rounds to smallest positive step (3%, raw=1), never OFF!
        val minRes = controller.setPercent(1)
        assertTrue(minRes is LightCommandResult.Confirmed)
        assertEquals(LightPowerState.ON, (minRes as LightCommandResult.Confirmed).power)
        assertEquals(3, minRes.actualPercent)
        assertEquals(1, minRes.rawValue)
        assertEquals(3, controller.state.observation.percent)
        assertEquals(3, store.stored?.lastNonZeroPercent)
        assertEquals(0, gateway.writePowerOffCount)

        // Between two steps (18% between 10% and 25% -> closer to 25%):
        val midRes = controller.setPercent(18)
        assertTrue(midRes is LightCommandResult.Confirmed)
        assertEquals(25, (midRes as LightCommandResult.Confirmed).actualPercent)
        assertEquals(12, midRes.rawValue)
        assertEquals(25, controller.state.observation.percent)
        assertEquals(25, store.stored?.lastNonZeroPercent)

        // Max (100% -> raw 255):
        val maxRes = controller.setPercent(100)
        assertTrue(maxRes is LightCommandResult.Confirmed)
        assertEquals(100, (maxRes as LightCommandResult.Confirmed).actualPercent)
        assertEquals(255, maxRes.rawValue)

        // Explicit 0% uses separate power-off flag (not raw 0 write):
        val offRes = controller.setPercent(0)
        assertTrue(offRes is LightCommandResult.Confirmed)
        assertEquals(LightPowerState.OFF, controller.state.observation.power)
        assertEquals(1, gateway.writePowerOffCount)
        assertEquals(100, store.stored?.lastNonZeroPercent)
    }

    // T10: Step ±5 from 35, boundaries 0, 1, 99, 100, unknown starting level, custom step, OFF transitions.
    @Test
    fun t10_stepsFrom35BoundariesUnknownStartCustomStepAndOffTransitions() {
        val gateway = FakeLightSystemGateway()
        gateway.setConfirmedLevel(35)
        val store = InMemoryLightPreferenceStore()
        val controller = LightController(gateway, store)
        controller.onScreenVisible()

        // ±5 from 35 -> 30, then back to 35, then 40.
        assertEquals(30, (controller.step(-1, 5) as LightCommandResult.Confirmed).actualPercent)
        assertEquals(35, (controller.step(+1, 5) as LightCommandResult.Confirmed).actualPercent)
        assertEquals(40, (controller.step(+1, 5) as LightCommandResult.Confirmed).actualPercent)

        // Custom step (10): 40 -> 50 -> 40.
        assertEquals(50, (controller.step(+1, 10) as LightCommandResult.Confirmed).actualPercent)
        assertEquals(40, (controller.step(-1, 10) as LightCommandResult.Confirmed).actualPercent)

        // Boundary 1% -> step(-1, 5) -> 0 (OFF).
        controller.setPercent(1)
        val downFrom1 = controller.step(-1, 5)
        assertEquals(LightPowerState.OFF, (downFrom1 as LightCommandResult.Confirmed).power)
        assertEquals(0, controller.state.uiLightPercent)

        // From OFF: step(-1, 5) stays OFF with zero extra writes.
        val writesBeforeOffDown = gateway.totalWriteCount
        val downFromOff = controller.step(-1, 5)
        assertEquals(LightPowerState.OFF, (downFromOff as LightCommandResult.Confirmed).power)
        assertEquals(writesBeforeOffDown, gateway.totalWriteCount)

        // From OFF: step(+1, 5) turns ON at +5%.
        val upFromOff = controller.step(+1, 5)
        assertEquals(LightPowerState.ON, (upFromOff as LightCommandResult.Confirmed).power)
        assertEquals(5, upFromOff.actualPercent)

        // Boundary 99% -> step(+1, 5) -> 100%, and 100% -> step(+1, 5) -> 100% (no out of bounds).
        controller.setPercent(99)
        assertEquals(100, (controller.step(+1, 5) as LightCommandResult.Confirmed).actualPercent)
        val writesAt100 = gateway.totalWriteCount
        assertEquals(100, (controller.step(+1, 5) as LightCommandResult.Confirmed).actualPercent)
        assertEquals(writesAt100, gateway.totalWriteCount)

        // Unknown starting level: refuses to treat unknown as 0 and writes nothing.
        val unknownGw = FakeLightSystemGateway().apply {
            currentReading = RawLightReading(rawValue = null, powerFlag = LightPowerState.UNKNOWN)
        }
        val unknownCtrl = LightController(unknownGw, InMemoryLightPreferenceStore())
        unknownCtrl.onScreenVisible()
        val unknownStep = unknownCtrl.step(+1, 5)
        assertTrue(unknownStep is LightCommandResult.Failure)
        assertEquals(0, unknownGw.totalWriteCount)
    }

    // T11: Failure, exception, DispatchedUnconfirmed, timeout, or different actual confirmed value.
    @Test
    fun t11_executorFailureExceptionUnconfirmedTimeoutAndDifferentActualValue() {
        val gateway = FakeLightSystemGateway()
        gateway.setConfirmedLevel(35)
        val store = InMemoryLightPreferenceStore()
        val controller = LightController(gateway, store)
        controller.onScreenVisible()

        // 1. Failure
        gateway.scriptedWriteOutcomes.addLast(LightWriteOutcome.Failure("bus_error"))
        val failRes = controller.setPercent(60)
        assertTrue(failRes is LightCommandResult.Failure)
        assertEquals(35, controller.state.observation.percent)
        assertEquals(35, store.stored?.lastNonZeroPercent)
        assertEquals(1, gateway.totalWriteCount)

        // 2. RuntimeException
        gateway.writeException = IllegalStateException("driver_crash")
        val exRes = controller.setPercent(60)
        gateway.writeException = null
        assertTrue(exRes is LightCommandResult.Failure)
        assertEquals(35, store.stored?.lastNonZeroPercent)
        assertEquals(2, gateway.totalWriteCount)

        // 3. DispatchedUnconfirmed (must NOT be ActionResult.Done and must NOT update cache)
        gateway.scriptedWriteOutcomes.addLast(
            LightWriteOutcome.DispatchedUnconfirmed(LightStrings.UNCONFIRMED_DISPATCH)
        )
        val uncRes = controller.setPercent(60)
        assertTrue(uncRes is LightCommandResult.DispatchedUnconfirmed)
        assertNotEquals(ActionResult.Done, uncRes.toActionResult())
        assertEquals(35, store.stored?.lastNonZeroPercent)
        assertEquals(3, gateway.totalWriteCount)

        // 4. Timeout (no infinite retries)
        gateway.scriptedWriteOutcomes.addLast(LightWriteOutcome.Timeout(LightStrings.TIMEOUT_ERROR))
        val timeoutRes = controller.setPercent(60)
        assertTrue(timeoutRes is LightCommandResult.Failure)
        assertEquals(35, store.stored?.lastNonZeroPercent)
        assertEquals(4, gateway.totalWriteCount)

        // 5. Different actual hardware value confirmed (requested 60, hardware returned 58)
        gateway.scriptedWriteOutcomes.addLast(
            LightWriteOutcome.Confirmed(
                RawLightReading(rawValue = 58, powerFlag = LightPowerState.ON, firmwareId = gateway.firmwareId)
            )
        )
        val diffRes = controller.setPercent(60)
        assertTrue(diffRes is LightCommandResult.Confirmed)
        assertEquals(58, (diffRes as LightCommandResult.Confirmed).actualPercent)
        assertEquals(58, controller.state.observation.percent)
        assertEquals(58, store.stored?.lastNonZeroPercent)
        assertEquals(5, gateway.totalWriteCount)
    }

    // T12: Pending 35 superseded by external 15, late response 35 & duplicate ignored;
    // also late response after panel hidden, and after newer request.
    @Test
    fun t12_pending35SupersededByExternal15_lateAndDuplicateIgnored_alsoAfterHideAndNewerRequest() {
        val gateway = FakeLightSystemGateway()
        gateway.setConfirmedLevel(20)
        val store = InMemoryLightPreferenceStore()
        val controller = LightController(gateway, store)
        controller.onScreenVisible()

        // Case A: Pending 35, external 15 arrives, then late response 35 + duplicate.
        gateway.scriptedWriteOutcomes.addLast(LightWriteOutcome.Pending(requestId = 101L))
        val pending1 = controller.setPercent(35)
        assertTrue(pending1 is LightCommandResult.Pending)
        assertEquals(101L, controller.state.pendingRequestId)
        assertEquals(1, gateway.totalWriteCount)

        gateway.emitExternal(
            RawLightReading(rawValue = 15, powerFlag = LightPowerState.ON, firmwareId = gateway.firmwareId)
        )
        assertEquals(15, controller.state.observation.percent)
        assertEquals(15, store.stored?.lastNonZeroPercent)

        val stale1 = controller.onAsyncWriteResult(
            101L,
            LightWriteOutcome.Confirmed(RawLightReading(rawValue = 35, powerFlag = LightPowerState.ON, firmwareId = gateway.firmwareId))
        )
        val staleDup = controller.onAsyncWriteResult(
            101L,
            LightWriteOutcome.Confirmed(RawLightReading(rawValue = 35, powerFlag = LightPowerState.ON, firmwareId = gateway.firmwareId))
        )
        assertNull(stale1)
        assertNull(staleDup)
        assertEquals(15, controller.state.observation.percent)
        assertEquals(15, store.stored?.lastNonZeroPercent)
        assertEquals(1, gateway.totalWriteCount)

        // Case B: Late response after panel close (hidden) is ignored.
        gateway.scriptedWriteOutcomes.addLast(LightWriteOutcome.Pending(requestId = 102L))
        assertTrue(controller.setPercent(45) is LightCommandResult.Pending)
        controller.onScreenHidden()
        assertNull(controller.state.pendingRequestId)
        val afterHide = controller.onAsyncWriteResult(
            102L,
            LightWriteOutcome.Confirmed(RawLightReading(rawValue = 45, powerFlag = LightPowerState.ON, firmwareId = gateway.firmwareId))
        )
        assertNull(afterHide)
        assertEquals(15, controller.state.observation.percent)
        assertEquals(15, store.stored?.lastNonZeroPercent)

        // Case C: Late response after a newer request is ignored; newer request response is accepted.
        controller.onScreenVisible()
        gateway.scriptedWriteOutcomes.addLast(LightWriteOutcome.Pending(requestId = 103L))
        gateway.scriptedWriteOutcomes.addLast(LightWriteOutcome.Pending(requestId = 104L))
        assertTrue(controller.setPercent(50) is LightCommandResult.Pending)
        assertTrue(controller.setPercent(70) is LightCommandResult.Pending)

        val staleOlder = controller.onAsyncWriteResult(
            103L,
            LightWriteOutcome.Confirmed(RawLightReading(rawValue = 50, powerFlag = LightPowerState.ON, firmwareId = gateway.firmwareId))
        )
        assertNull(staleOlder)

        val newerOk = controller.onAsyncWriteResult(
            104L,
            LightWriteOutcome.Confirmed(RawLightReading(rawValue = 70, powerFlag = LightPowerState.ON, firmwareId = gateway.firmwareId))
        )
        assertTrue(newerOk is LightCommandResult.Confirmed)
        assertEquals(70, controller.state.observation.percent)
        assertEquals(70, store.stored?.lastNonZeroPercent)
    }

    // T13: Open twice, hide, display off, return, dispose -> <=1 active subscription, 0 when hidden/off/disposed.
    @Test
    fun t13_subscriptionLifecycleNoDuplicatesZeroWhenHiddenOrDisplayOffOrDisposed() {
        val gateway = FakeLightSystemGateway()
        gateway.setConfirmedLevel(35)
        val store = InMemoryLightPreferenceStore()
        val controller = LightController(gateway, store)

        controller.onScreenVisible()
        controller.onScreenVisible()
        assertEquals(1, gateway.activeSubscriptions)
        assertEquals(1, gateway.totalSubscriptionsCreated)
        assertTrue(controller.hasActiveSubscription)

        controller.onScreenHidden()
        assertEquals(0, gateway.activeSubscriptions)
        assertFalse(controller.hasActiveSubscription)

        controller.onScreenVisible()
        assertEquals(1, gateway.activeSubscriptions)

        controller.onDisplayPowerChanged(isOff = true)
        assertEquals(0, gateway.activeSubscriptions)
        assertFalse(controller.hasActiveSubscription)

        controller.onDisplayPowerChanged(isOff = false)
        assertEquals(1, gateway.activeSubscriptions)
        assertEquals(0, gateway.totalWriteCount)

        controller.dispose()
        assertEquals(0, gateway.activeSubscriptions)
        assertFalse(controller.hasActiveSubscription)

        // Calling onScreenVisible after dispose must not re-subscribe.
        controller.onScreenVisible()
        assertEquals(0, gateway.activeSubscriptions)
    }

    // T14: Visible 35, display off with temporary 0, wake with 35; repeat with external 15; repeat with intentional OFF.
    @Test
    fun t14_displayOffTemporaryZeroDoesNotOverwritePreferenceFor35_15_AndIntentionalOff() {
        val gateway = FakeLightSystemGateway()
        gateway.setConfirmedLevel(35)
        val store = InMemoryLightPreferenceStore()
        val controller = LightController(gateway, store)
        controller.onScreenVisible()

        // Pass 1: 35 -> display off with transient 0 -> wake with 35.
        controller.onDisplayPowerChanged(isOff = true)
        controller.onExternalObservation(
            RawLightReading(rawValue = 0, powerFlag = LightPowerState.OFF, firmwareId = gateway.firmwareId)
        )
        assertEquals(LightPowerState.ON, store.stored?.desiredPower)
        assertEquals(35, store.stored?.lastNonZeroPercent)

        gateway.setConfirmedLevel(35)
        controller.onDisplayPowerChanged(isOff = false)
        assertEquals(LightPowerState.ON, controller.state.observation.power)
        assertEquals(35, controller.state.observation.percent)
        assertEquals(35, store.stored?.lastNonZeroPercent)
        assertEquals(0, gateway.totalWriteCount)

        // Pass 2: display off with transient 0 -> wake with external 15.
        controller.onDisplayPowerChanged(isOff = true)
        controller.onExternalObservation(
            RawLightReading(rawValue = 0, powerFlag = LightPowerState.OFF, firmwareId = gateway.firmwareId)
        )
        gateway.setConfirmedLevel(15)
        controller.onDisplayPowerChanged(isOff = false)
        assertEquals(LightPowerState.ON, controller.state.observation.power)
        assertEquals(15, controller.state.observation.percent)
        assertEquals(15, store.stored?.lastNonZeroPercent)
        assertEquals(0, gateway.totalWriteCount)

        // Pass 3: intentional OFF -> display off -> wake still OFF, lastNonZero=15 preserved, zero restore writes.
        controller.turnOff()
        val writesAfterManualOff = gateway.totalWriteCount
        assertEquals(LightPowerState.OFF, store.stored?.desiredPower)
        assertEquals(15, store.stored?.lastNonZeroPercent)

        controller.onDisplayPowerChanged(isOff = true)
        controller.onExternalObservation(
            RawLightReading(rawValue = 0, powerFlag = LightPowerState.OFF, firmwareId = gateway.firmwareId)
        )
        gateway.setConfirmedOff()
        controller.onDisplayPowerChanged(isOff = false)

        assertEquals(LightPowerState.OFF, controller.state.observation.power)
        assertEquals(LightPowerState.OFF, store.stored?.desiredPower)
        assertEquals(15, store.stored?.lastNonZeroPercent)
        assertEquals(writesAfterManualOff, gateway.totalWriteCount)
    }

    // T15: Process start without reboot, boot simulations (system-restored, unknown, OFF),
    // and proven-firmware-reset branch (systemReady, single-shot per bootId, repeat, external cancel).
    @Test
    fun t15_processStartAndBootRestoreSafeDefaultAndProvenFirmwareResetBranch() {
        val initialPref = LightPreference(
            lastNonZeroPercent = 35,
            desiredPower = LightPowerState.ON,
            scaleId = TestLightScales.linear100().scaleId,
            firmwareId = TestLightScales.FW_V1
        )

        // 1. Normal process start (not a reboot) -> 0 writes, 0 panels opened.
        val gwNormal = FakeLightSystemGateway().apply { setConfirmedLevel(35) }
        val ctrlNormal = LightController(gwNormal, InMemoryLightPreferenceStore(initialPref))
        ctrlNormal.onScreenVisible()
        assertEquals(0, gwNormal.totalWriteCount)
        assertEquals(0, gwNormal.openPanelCount)

        // 2. Boot with default confirmedFirmwareReset=false -> 0 writes even if level differs or unknown.
        val gwSystemRestored = FakeLightSystemGateway().apply { setConfirmedLevel(35) }
        val ctrlRestored = LightController(gwSystemRestored, InMemoryLightPreferenceStore(initialPref))
        assertTrue(
            ctrlRestored.evaluateBootRestore("boot-1", systemReady = true, confirmedFirmwareReset = false)
                is BootRestoreDecision.NoAction
        )
        assertEquals(0, gwSystemRestored.totalWriteCount)

        // 3. Boot with unknown observation and confirmedFirmwareReset=true -> ambiguous, 0 writes.
        val gwUnknown = FakeLightSystemGateway().apply {
            currentReading = RawLightReading(rawValue = null, powerFlag = LightPowerState.UNKNOWN)
        }
        val ctrlUnknown = LightController(gwUnknown, InMemoryLightPreferenceStore(initialPref))
        assertTrue(
            ctrlUnknown.evaluateBootRestore("boot-2", systemReady = true, confirmedFirmwareReset = true)
                is BootRestoreDecision.NoAction
        )
        assertEquals(0, gwUnknown.totalWriteCount)

        // 4. Boot with intentional OFF saved -> 0 writes.
        val gwOff = FakeLightSystemGateway().apply { setConfirmedLevel(100) }
        val ctrlOff = LightController(
            gwOff,
            InMemoryLightPreferenceStore(initialPref.copy(desiredPower = LightPowerState.OFF))
        )
        assertTrue(
            ctrlOff.evaluateBootRestore("boot-3", systemReady = true, confirmedFirmwareReset = true)
                is BootRestoreDecision.NoAction
        )
        assertEquals(0, gwOff.totalWriteCount)

        // 5. Proven firmware reset branch: deferred when !systemReady, restored once when ready,
        // repeated bootId does not write a second time.
        val gwReset = FakeLightSystemGateway().apply { setConfirmedLevel(100) }
        val storeReset = InMemoryLightPreferenceStore(initialPref)
        val ctrlReset = LightController(gwReset, storeReset)

        assertTrue(
            ctrlReset.evaluateBootRestore("boot-4", systemReady = false, confirmedFirmwareReset = true)
                is BootRestoreDecision.Deferred
        )
        assertEquals(0, gwReset.totalWriteCount)

        val restored = ctrlReset.evaluateBootRestore("boot-4", systemReady = true, confirmedFirmwareReset = true)
        assertTrue(restored is BootRestoreDecision.Restored)
        assertEquals(35, (restored as BootRestoreDecision.Restored).appliedPercent)
        assertEquals(1, gwReset.totalWriteCount)
        assertEquals("boot-4", storeReset.stored?.lastBootRestoreId)

        val repeat = ctrlReset.evaluateBootRestore("boot-4", systemReady = true, confirmedFirmwareReset = true)
        assertTrue(repeat is BootRestoreDecision.AlreadyRestoredForBoot)
        assertEquals(1, gwReset.totalWriteCount)

        // 6. External change before boot restore cancels restore.
        val gwCancel = FakeLightSystemGateway().apply { setConfirmedLevel(100) }
        val ctrlCancel = LightController(gwCancel, InMemoryLightPreferenceStore(initialPref))
        ctrlCancel.onExternalObservation(
            RawLightReading(rawValue = 20, powerFlag = LightPowerState.ON, firmwareId = gwCancel.firmwareId)
        )
        val cancelled = ctrlCancel.evaluateBootRestore("boot-5", systemReady = true, confirmedFirmwareReset = true)
        assertTrue(cancelled is BootRestoreDecision.CancelledByExternalChange)
        assertEquals(0, gwCancel.totalWriteCount)
    }

    // T20: External profile or warm/cold channel change at same overall brightness;
    // old profile is not restored, unsafe direct write is blocked when channel coupling is unknown.
    @Test
    fun t20_externalProfileAndChannelChangeAdoptedAndUnsafeWriteBlockedWhenCouplingUnknown() {
        val dayProfile = LightProfileInfo(
            name = "День",
            channels = LightChannelInfo(warm = 10, cold = 25, couplingConfirmed = false)
        )
        val bedProfile = LightProfileInfo(
            name = "Постель",
            channels = LightChannelInfo(warm = 30, cold = 5, couplingConfirmed = false)
        )

        val gateway = FakeLightSystemGateway()
        gateway.setConfirmedLevel(35, profile = dayProfile)
        val store = InMemoryLightPreferenceStore()
        val controller = LightController(gateway, store)
        controller.onScreenVisible()

        assertEquals("День", controller.state.observation.profile?.name)

        // External switch to "Постель" keeping same overall brightness 35%.
        gateway.emitExternal(
            RawLightReading(
                rawValue = 35,
                powerFlag = LightPowerState.ON,
                profile = bedProfile,
                firmwareId = gateway.firmwareId
            )
        )

        assertEquals("Постель", controller.state.observation.profile?.name)
        assertEquals(30, controller.state.observation.profile?.channels?.warm)
        assertEquals(5, controller.state.observation.profile?.channels?.cold)
        assertEquals(0, gateway.totalWriteCount)

        // Direct single-slider write must be blocked while channel coupling is unconfirmed.
        val blocked = controller.setPercent(50)
        assertTrue(blocked is LightCommandResult.Unsupported)
        assertEquals(LightStrings.CHANNEL_COUPLING_UNKNOWN, (blocked as LightCommandResult.Unsupported).reason)
        assertEquals(0, gateway.totalWriteCount)
        assertEquals("Постель", controller.state.observation.profile?.name)
    }

    @Test
    fun sliderDragCancelledIssuesZeroCommands() {
        val gateway = FakeLightSystemGateway()
        gateway.setConfirmedLevel(35)
        val controller = LightController(gateway, InMemoryLightPreferenceStore())
        controller.onScreenVisible()

        controller.onSliderDragCancelled()

        assertEquals(0, gateway.totalWriteCount)
        assertEquals(35, controller.state.observation.percent)
    }
}
