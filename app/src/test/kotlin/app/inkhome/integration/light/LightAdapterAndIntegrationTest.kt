package app.inkhome.integration.light

import app.inkhome.contracts.ActionResult
import app.inkhome.contracts.DeviceAction
import app.inkhome.contracts.DevicePort
import app.inkhome.contracts.Section
import app.inkhome.feature.panel.ActionAvailability
import app.inkhome.feature.panel.PanelActionKey
import app.inkhome.feature.panel.PanelCapabilities
import app.inkhome.feature.panel.PanelConfig
import app.inkhome.feature.panel.PanelController
import app.inkhome.feature.panel.PanelStatus
import app.inkhome.feature.panel.PanelStatusProvider
import app.inkhome.feature.panel.WifiStatus
import app.inkhome.integration.refresh.RefreshCoordinator
import app.inkhome.integration.refresh.RefreshDevicePort
import app.inkhome.integration.refresh.RefreshCapability
import app.inkhome.integration.refresh.RefreshExecutionResult
import app.inkhome.integration.refresh.RefreshExecutor
import app.inkhome.integration.refresh.RefreshProbeReport
import app.inkhome.integration.refresh.RefreshTrigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LightAdapterAndIntegrationTest {

    // T16: Read-only, panel-only, none, and full direct write capability combinations.
    @Test
    fun t16_capabilityMatrixReadOnlyPanelOnlyNoneAndFullWrite() {
        val scale = TestLightScales.linear100(model = "E6", firmware = TestLightScales.FW_V1)
        val panelAction = "com.haoqing.action.TEST_BRIGHTNESS_PANEL"
        val validTarget = ResolvedLightTarget(
            action = panelAction,
            packageName = "com.haoqing.settings",
            className = "com.haoqing.settings.BrightnessActivity",
            exported = true,
            isSystemApp = true
        )

        // 1. Read-only (verified scale, no WRITE_SETTINGS, no panel)
        val readOnlyEnv = FakeAndroidLightEnvironment(deviceModel = "E6", firmwareId = TestLightScales.FW_V1).apply {
            snapshot = SystemBrightnessSnapshot(rawBrightness = 42, brightnessMode = 0)
            writeSettingsGranted = false
            writeSettingsInManifest = false
        }
        val readOnlyCtrl = LightController(
            MeebookLightAdapter(readOnlyEnv, configuredScale = scale),
            InMemoryLightPreferenceStore()
        )
        readOnlyCtrl.onScreenVisible()
        assertTrue(readOnlyCtrl.state.capabilities.canReadPercent)
        assertFalse(readOnlyCtrl.state.capabilities.canWriteDirect)
        assertEquals(ActionAvailability.UNAVAILABLE, readOnlyCtrl.state.capabilities.setLightAvailability)
        assertEquals(ActionAvailability.UNAVAILABLE, readOnlyCtrl.state.capabilities.lightPanelAvailability)
        assertEquals(42, readOnlyCtrl.state.uiLightPercent)
        assertTrue(readOnlyCtrl.setPercent(50) is LightCommandResult.PermissionDenied)
        assertTrue(readOnlyEnv.launchedTargets.isEmpty())

        // 2. Panel-only (no direct write, verified system panel available)
        val panelOnlyEnv = FakeAndroidLightEnvironment(deviceModel = "E6", firmwareId = TestLightScales.FW_V1).apply {
            snapshot = SystemBrightnessSnapshot(rawBrightness = 13, brightnessMode = 0)
            resolvedTargets = listOf(validTarget)
        }
        val panelOnlyCtrl = LightController(
            MeebookLightAdapter(
                env = panelOnlyEnv,
                configuredScale = null,
                verifiedPanelActions = listOf(panelAction)
            ),
            InMemoryLightPreferenceStore()
        )
        panelOnlyCtrl.onScreenVisible()
        assertEquals(ActionAvailability.UNAVAILABLE, panelOnlyCtrl.state.capabilities.setLightAvailability)
        assertNotEquals(ActionAvailability.SETTINGS_ONLY, panelOnlyCtrl.state.capabilities.setLightAvailability)
        assertEquals(ActionAvailability.AVAILABLE, panelOnlyCtrl.state.capabilities.lightPanelAvailability)

        // SetLight must NOT open the system panel by itself.
        assertTrue(panelOnlyCtrl.setPercent(50) is LightCommandResult.Unsupported)
        assertEquals(0, panelOnlyEnv.launchedTargets.size)

        // Explicit LightPanel opens the verified panel exactly once.
        val opened = panelOnlyCtrl.openLightPanel()
        assertTrue(opened is LightCommandResult.SettingsOpened)
        assertEquals(ActionResult.SettingsOpened, opened.toActionResult())
        assertEquals(1, panelOnlyEnv.launchedTargets.size)

        // 3. Neither path available (real E6 default)
        val noneEnv = FakeAndroidLightEnvironment()
        val noneCtrl = LightController(MeebookLightAdapter(noneEnv), InMemoryLightPreferenceStore())
        noneCtrl.onScreenVisible()
        assertEquals(ActionAvailability.UNAVAILABLE, noneCtrl.state.capabilities.setLightAvailability)
        assertEquals(ActionAvailability.UNAVAILABLE, noneCtrl.state.capabilities.lightPanelAvailability)
        assertTrue(noneCtrl.state.capabilities.fallbackHint.contains("лампу"))
        assertTrue(noneCtrl.openLightPanel() is LightCommandResult.Unsupported)

        // 4. Full direct write
        val fullEnv = FakeAndroidLightEnvironment(deviceModel = "E6", firmwareId = TestLightScales.FW_V1).apply {
            snapshot = SystemBrightnessSnapshot(rawBrightness = 30, brightnessMode = 0)
            writeSettingsGranted = true
            writeSettingsInManifest = true
        }
        val fullCtrl = LightController(
            MeebookLightAdapter(fullEnv, configuredScale = scale),
            InMemoryLightPreferenceStore()
        )
        fullCtrl.onScreenVisible()
        assertEquals(ActionAvailability.AVAILABLE, fullCtrl.state.capabilities.setLightAvailability)
        val res = fullCtrl.setPercent(55)
        assertTrue(res is LightCommandResult.Confirmed)
        assertEquals(55, (res as LightCommandResult.Confirmed).actualPercent)
        assertEquals(listOf(55), fullEnv.rawWrites)
    }

    // T17: Missing, third-party/untrusted, non-exported, disappeared after probe, or SecurityException handler.
    @Test
    fun t17_untrustedMissingNonExportedDisappearedAndDeniedPanelHandlers() {
        val action = "com.haoqing.action.TEST_BRIGHTNESS_PANEL"

        // 1. Missing handler
        val missingEnv = FakeAndroidLightEnvironment().apply { resolvedTargets = emptyList() }
        val missingAdapter = MeebookLightAdapter(missingEnv, verifiedPanelActions = listOf(action))
        assertFalse(missingAdapter.probeCapabilities().canOpenSystemPanel)
        val missingRes = missingAdapter.openSystemLightPanel()
        assertTrue(missingRes is LightPanelOutcome.Unavailable)
        assertTrue(missingEnv.launchedTargets.isEmpty())

        // 2. Third-party (non-system or untrusted package)
        val untrustedEnv = FakeAndroidLightEnvironment().apply {
            resolvedTargets = listOf(
                ResolvedLightTarget(action, "com.evil.fake", "com.evil.fake.FakeLight", exported = true, isSystemApp = false),
                ResolvedLightTarget(action, "com.other.vendor", "com.other.vendor.Light", exported = true, isSystemApp = true)
            )
        }
        val untrustedAdapter = MeebookLightAdapter(untrustedEnv, verifiedPanelActions = listOf(action))
        assertFalse(untrustedAdapter.probeCapabilities().canOpenSystemPanel)
        assertTrue(untrustedAdapter.openSystemLightPanel() is LightPanelOutcome.Unavailable)
        assertTrue(untrustedEnv.launchedTargets.isEmpty())

        // 3. Non-exported system handler
        val privateEnv = FakeAndroidLightEnvironment().apply {
            resolvedTargets = listOf(
                ResolvedLightTarget(action, "com.haoqing.settings", "com.haoqing.settings.InternalLight", exported = false, isSystemApp = true)
            )
        }
        val privateAdapter = MeebookLightAdapter(privateEnv, verifiedPanelActions = listOf(action))
        assertFalse(privateAdapter.probeCapabilities().canOpenSystemPanel)
        assertTrue(privateAdapter.openSystemLightPanel() is LightPanelOutcome.Unavailable)
        assertTrue(privateEnv.launchedTargets.isEmpty())

        // 4. Disappeared between probe and launch (NOT_FOUND)
        val validTarget = ResolvedLightTarget(
            action, "com.haoqing.settings", "com.haoqing.settings.BrightnessActivity",
            exported = true, isSystemApp = true
        )
        val disappearedEnv = FakeAndroidLightEnvironment().apply {
            resolvedTargets = listOf(validTarget)
            launchOutcomes[validTarget.componentLabel] = LightLaunchOutcome.NOT_FOUND
        }
        val disappearedCtrl = LightController(
            MeebookLightAdapter(disappearedEnv, verifiedPanelActions = listOf(action)),
            InMemoryLightPreferenceStore()
        )
        disappearedCtrl.onScreenVisible()
        assertTrue(disappearedCtrl.recheckCapabilities().canOpenSystemPanel)
        val disappearedRes = disappearedCtrl.openLightPanel()
        assertTrue(disappearedRes is LightCommandResult.Failure)
        assertEquals(LightStrings.FALLBACK_TOP_BAR_HINT, disappearedCtrl.state.capabilities.fallbackHint)

        // 5. SecurityException on launch
        val deniedEnv = FakeAndroidLightEnvironment().apply {
            resolvedTargets = listOf(validTarget)
            launchOutcomes[validTarget.componentLabel] = LightLaunchOutcome.SECURITY_DENIED
        }
        val deniedCtrl = LightController(
            MeebookLightAdapter(deniedEnv, verifiedPanelActions = listOf(action)),
            InMemoryLightPreferenceStore()
        )
        deniedCtrl.onScreenVisible()
        val deniedRes = deniedCtrl.openLightPanel()
        assertTrue(deniedRes is LightCommandResult.PermissionDenied)
        assertEquals(LightStrings.PANEL_LAUNCH_DENIED, (deniedRes as LightCommandResult.PermissionDenied).reason)
    }

    // T18: LightDevicePort handles only SetLight & LightPanel once; forwards all other actions
    // untouched and composes cleanly with IH-09 RefreshDevicePort.
    @Test
    fun t18_lightDevicePortCompositionWithRefreshDevicePortAndAllDeviceActions() {
        val baseCalls = mutableListOf<DeviceAction>()
        val basePort = DevicePort { action ->
            baseCalls += action
            when (action) {
                is DeviceAction.Settings -> ActionResult.SettingsOpened
                DeviceAction.Home, DeviceAction.Back, DeviceAction.Recents -> ActionResult.Done
                else -> ActionResult.Unsupported("base_unsupported")
            }
        }

        val refreshExecutor = FakeStubRefreshExecutor()
        val refreshCoordinator = RefreshCoordinator(refreshExecutor)
        val refreshPort = RefreshDevicePort(basePort, refreshCoordinator, refreshExecutor)

        val lightGateway = FakeLightSystemGateway().apply {
            setConfirmedLevel(30)
            canOpenSystemPanel = true
            panelTargets = listOf("com.haoqing.settings/.BrightnessActivity")
        }
        val lightController = LightController(lightGateway, InMemoryLightPreferenceStore())
        lightController.onScreenVisible()

        val composedPort = LightDevicePort(refreshPort, lightController)

        // Light actions handled once by LightDevicePort, never reaching basePort or refreshExecutor.
        assertEquals(ActionResult.Done, composedPort.perform(DeviceAction.SetLight(45)))
        assertEquals(1, lightGateway.writeLevelCount)
        assertEquals(ActionResult.SettingsOpened, composedPort.perform(DeviceAction.LightPanel))
        assertEquals(1, lightGateway.openPanelCount)

        // IH-09 actions handled once by RefreshDevicePort, untouched by LightDevicePort.
        assertEquals(ActionResult.Done, composedPort.perform(DeviceAction.FullRefresh))
        assertEquals(1, refreshExecutor.manualCalls)
        assertEquals(ActionResult.SettingsOpened, composedPort.perform(DeviceAction.Settings(Section.REFRESH)))
        assertEquals(1, refreshExecutor.settingsCalls)

        // All remaining actions pass through once to basePort with exact results preserved.
        val otherActions = listOf(
            DeviceAction.Home,
            DeviceAction.Back,
            DeviceAction.Recents,
            DeviceAction.Settings(Section.WIFI),
            DeviceAction.Settings(Section.SYSTEM),
            DeviceAction.Settings(Section.HOME),
            DeviceAction.Settings(Section.POWER),
            DeviceAction.Settings(Section.GESTURES),
            DeviceAction.Settings(Section.KEYS),
            DeviceAction.Settings(Section.WALLPAPER)
        )
        for (action in otherActions) {
            val expected = if (action is DeviceAction.Settings) ActionResult.SettingsOpened else ActionResult.Done
            assertEquals("Mismatch for $action", expected, composedPort.perform(action))
        }
        assertEquals(otherActions, baseCalls)
    }

    // T19: PanelController + PanelLightBridge: syncObservedLight triggers zero feedback writes,
    // re-attach produces no duplicate listeners, Wi-Fi and IH-09 capabilities stay intact,
    // and capability re-evaluation restores availability after Unsupported.
    @Test
    fun t19_panelControllerBridgeSyncObservedLightNoFeedbackLoopAndCapabilityPreservation() {
        val gateway = FakeLightSystemGateway().apply {
            setConfirmedLevel(35)
            canOpenSystemPanel = false
        }
        val lightController = LightController(gateway, InMemoryLightPreferenceStore())

        val initialPanelConfig = PanelConfig.desktop(
            manual = true,
            automatic = true,
            settings = true
        )
        val portCalls = mutableListOf<DeviceAction>()
        val recordingPort = DevicePort { action ->
            portCalls += action
            LightDevicePort(
                delegate = DevicePort { ActionResult.SettingsOpened },
                controller = lightController
            ).perform(action)
        }
        val panelController = PanelController(
            devicePort = recordingPort,
            statusProvider = PanelStatusProvider {
                PanelStatus(timeText = "12:00", dateText = "Среда, 13 декабря", wifiStatus = WifiStatus.ON)
            },
            config = initialPanelConfig
        )

        val bridge = PanelLightBridge(lightController, panelController)
        bridge.attach()
        bridge.attach() // Idempotent re-attach

        lightController.onScreenVisible()

        // Sync pushed 35% into PanelController with ZERO feedback DeviceAction.SetLight calls!
        assertEquals(35, panelController.state.lightPercent)
        assertTrue(portCalls.isEmpty())
        assertEquals(0, gateway.totalWriteCount)

        // Wi-Fi, System settings, and IH-09 flags must remain intact.
        val caps = panelController.state.capabilities
        assertEquals(ActionAvailability.AVAILABLE, caps.availabilityOf(PanelActionKey.SET_LIGHT))
        assertEquals(ActionAvailability.UNAVAILABLE, caps.availabilityOf(PanelActionKey.LIGHT_PANEL))
        assertEquals(ActionAvailability.AVAILABLE, caps.availabilityOf(PanelActionKey.FULL_REFRESH))
        assertEquals(ActionAvailability.AVAILABLE, caps.availabilityOf(PanelActionKey.AUTO_REFRESH))
        assertEquals(ActionAvailability.SETTINGS_ONLY, caps.availabilityOf(PanelActionKey.REFRESH_SETTINGS))
        assertEquals(ActionAvailability.SETTINGS_ONLY, caps.availabilityOf(PanelActionKey.WIFI_SETTINGS))
        assertEquals(ActionAvailability.SETTINGS_ONLY, caps.availabilityOf(PanelActionKey.SYSTEM_SETTINGS))

        // External change updates PanelController without any feedback loop.
        gateway.emitExternal(
            RawLightReading(rawValue = 20, powerFlag = LightPowerState.ON, firmwareId = gateway.firmwareId)
        )
        assertEquals(20, panelController.state.lightPercent)
        assertTrue(portCalls.isEmpty())

        // Simulate Unsupported disabling SET_LIGHT in PanelController, then capability recovery.
        gateway.canWriteDirect = false
        val unsupportedRes = panelController.setLight(50)
        assertTrue(unsupportedRes is ActionResult.Unsupported)
        assertEquals(ActionAvailability.UNAVAILABLE, panelController.state.capabilities.availabilityOf(PanelActionKey.SET_LIGHT))

        // Access restored -> recheckCapabilities + syncNow restores SET_LIGHT via bridge without restart.
        gateway.canWriteDirect = true
        lightController.recheckCapabilities()
        bridge.syncNow()
        assertEquals(ActionAvailability.AVAILABLE, panelController.state.capabilities.availabilityOf(PanelActionKey.SET_LIGHT))
        assertEquals(ActionAvailability.SETTINGS_ONLY, panelController.state.capabilities.availabilityOf(PanelActionKey.WIFI_SETTINGS))
        assertEquals(ActionAvailability.AVAILABLE, panelController.state.capabilities.availabilityOf(PanelActionKey.FULL_REFRESH))

        // The observed 58 must survive dispatch of a request for 60.
        gateway.scriptedWriteOutcomes.addLast(
            LightWriteOutcome.Confirmed(
                RawLightReading(rawValue = 58, powerFlag = LightPowerState.ON, firmwareId = gateway.firmwareId)
            )
        )
        val roundedRes = panelController.setLight(60)
        assertEquals(ActionResult.Done, roundedRes)
        assertEquals(58, panelController.state.lightPercent)
        val writesBeforeResync = gateway.totalWriteCount
        panelController.syncObservedLight(lightController.state.uiLightPercent)
        assertEquals(58, panelController.state.lightPercent)
        assertEquals(writesBeforeResync, gateway.totalWriteCount)

        bridge.detach()
    }

    // T20: OEM firmware power flag parser handles true/1/false/0 and ignores unknown strings.
    @Test
    fun t20_parseFirmwarePowerFlag() {
        assertEquals(LightPowerState.ON, parseFirmwarePowerFlag("true"))
        assertEquals(LightPowerState.ON, parseFirmwarePowerFlag(" TRUE "))
        assertEquals(LightPowerState.ON, parseFirmwarePowerFlag("1"))
        assertEquals(LightPowerState.OFF, parseFirmwarePowerFlag("false"))
        assertEquals(LightPowerState.OFF, parseFirmwarePowerFlag("0"))
        assertEquals(LightPowerState.UNKNOWN, parseFirmwarePowerFlag(null))
        assertEquals(LightPowerState.UNKNOWN, parseFirmwarePowerFlag(""))
        assertEquals(LightPowerState.UNKNOWN, parseFirmwarePowerFlag("auto"))
    }

    // T21: OEM channel keys (isLightOn, light_mode, haoqing_warm_light) populate read-only
    // diagnostics with couplingConfirmed=false, keep raw 13 unmapped to percent, and block direct writes.
    @Test
    fun t21_oemChannelDiagnosticsKeepUnverifiedRawOutOfPercentAndBlockWrites() {
        val env = FakeAndroidLightEnvironment(deviceModel = "E6", firmwareId = TestLightScales.FW_V1).apply {
            snapshot = SystemBrightnessSnapshot(
                rawBrightness = 13,
                brightnessMode = 0,
                powerFlag = LightPowerState.ON,
                warmLight = 0,
                lightMode = 3,
                brightnessFloat = 0.047244094f,
                isLightOnRaw = "true"
            )
            writeSettingsGranted = false
            writeSettingsInManifest = false
        }
        val traces = mutableListOf<String>()
        val ctrl = LightController(
            MeebookLightAdapter(env, configuredScale = null),
            InMemoryLightPreferenceStore(),
            onTrace = { traces += it }
        )

        ctrl.onScreenVisible()

        assertEquals(LightPowerState.ON, ctrl.state.observation.power)
        assertEquals(13, ctrl.state.observation.rawValue)
        assertNull("Raw 13 must never be displayed as 13%", ctrl.state.observation.percent)
        assertNull("UI percent must stay null without verified scale", ctrl.state.uiLightPercent)
        assertEquals("mode=3", ctrl.state.observation.profile?.name)
        assertEquals(0, ctrl.state.observation.profile?.channels?.warm)
        assertEquals(13, ctrl.state.observation.profile?.channels?.cold)
        assertEquals(false, ctrl.state.observation.profile?.channels?.couplingConfirmed)
        assertFalse(ctrl.state.capabilities.canWriteDirect)
        assertTrue(traces.any { it.contains("profile=mode=3") && it.contains("warm=0") })

        // Even with a verified scale and WRITE_SETTINGS, unconfirmed warm/cold channel coupling blocks direct write.
        val scale = TestLightScales.linear100(model = "E6", firmware = TestLightScales.FW_V1)
        env.writeSettingsGranted = true
        env.writeSettingsInManifest = true
        val blockedCtrl = LightController(
            MeebookLightAdapter(env, configuredScale = scale),
            InMemoryLightPreferenceStore()
        )
        blockedCtrl.onScreenVisible()
        val writeRes = blockedCtrl.setPercent(25)
        assertTrue(writeRes is LightCommandResult.Unsupported)
        assertEquals(LightStrings.CHANNEL_COUPLING_UNKNOWN, (writeRes as LightCommandResult.Unsupported).reason)
        assertTrue(env.rawWrites.isEmpty())
    }

    // T22: Transient sleep zeros (raw=0, isLightOn=false, light_mode=0) during displayOff
    // never overwrite persisted preference, and waking restores live OEM reading.
    @Test
    fun t22_sleepZerosDuringDisplayOffDoNotCorruptPreference() {
        val env = FakeAndroidLightEnvironment(deviceModel = "E6", firmwareId = TestLightScales.FW_V1).apply {
            snapshot = SystemBrightnessSnapshot(
                rawBrightness = 13,
                brightnessMode = 0,
                powerFlag = LightPowerState.ON,
                warmLight = 0,
                lightMode = 3
            )
        }
        val store = InMemoryLightPreferenceStore(
            LightPreference(lastNonZeroPercent = 35, desiredPower = LightPowerState.ON)
        )
        val ctrl = LightController(MeebookLightAdapter(env), store)
        ctrl.onScreenVisible()
        assertEquals(LightPowerState.ON, ctrl.state.observation.power)
        assertEquals(35, ctrl.state.preference.lastNonZeroPercent)

        // Display goes OFF -> firmware drops to 0 / isLightOn=false / mode=0.
        ctrl.onDisplayPowerChanged(isOff = true)
        ctrl.onExternalObservation(
            RawLightReading(
                rawValue = 0,
                brightnessMode = 0,
                powerFlag = LightPowerState.OFF,
                profile = LightProfileInfo(name = "mode=0", channels = LightChannelInfo(warm = 0, cold = 0, couplingConfirmed = false))
            )
        )
        assertEquals(LightPowerState.ON, ctrl.state.preference.desiredPower)
        assertEquals(35, ctrl.state.preference.lastNonZeroPercent)

        // Display wakes back ON -> firmware restores raw=13 / isLightOn=true / mode=3.
        ctrl.onDisplayPowerChanged(isOff = false)
        assertEquals(LightPowerState.ON, ctrl.state.observation.power)
        assertEquals(13, ctrl.state.observation.rawValue)
        assertEquals("mode=3", ctrl.state.observation.profile?.name)
        assertEquals(35, ctrl.state.preference.lastNonZeroPercent)
    }

    // T23: Verified Meebook E6 V2.0.0-2026091515 linear 1..255 scale maps observed hardware points,
    // enables live writes when WRITE_SETTINGS is granted, and stays disabled on unknown firmware.
    @Test
    fun t23_meebookE6VerifiedScaleMatchesDeviceAndAllowsLiveWrites() {
        val scale = MeebookLightAdapter.MEEBOOK_E6_SCALE
        assertTrue(scale.matches("E6", "V2.0.0-2026091515"))
        assertFalse(scale.matches("E6", "V9.9.9-unknown"))
        assertEquals(1, scale.rawToPercent(1, LightPowerState.ON))
        assertEquals(6, scale.rawToPercent(13, LightPowerState.ON))
        assertEquals(11, scale.rawToPercent(26, LightPowerState.ON))
        assertEquals(21, scale.rawToPercent(51, LightPowerState.ON))
        assertEquals(100, scale.rawToPercent(255, LightPowerState.ON))
        assertEquals(0, scale.rawToPercent(0, LightPowerState.OFF))

        val env = FakeAndroidLightEnvironment(deviceModel = "E6", firmwareId = "V2.0.0-2026091515").apply {
            snapshot = SystemBrightnessSnapshot(
                rawBrightness = 13,
                brightnessMode = 0,
                powerFlag = LightPowerState.ON,
                warmLight = 0,
                lightMode = 3,
                brightnessFloat = 0.047244094f,
                isLightOnRaw = "true"
            )
            writeSettingsInManifest = true
            writeSettingsGranted = true
        }
        val ctrl = LightController(
            MeebookLightAdapter(env, configuredScale = scale),
            InMemoryLightPreferenceStore()
        )
        ctrl.onScreenVisible()
        assertTrue(ctrl.state.capabilities.canWriteDirect)
        assertEquals(6, ctrl.state.uiLightPercent)

        val stepUp = ctrl.step(+1, stepPercent = 5)
        assertTrue(stepUp is LightCommandResult.Confirmed)
        assertEquals(11, ctrl.state.uiLightPercent)
        assertEquals(listOf(27), env.rawWrites)
    }

    private class FakeStubRefreshExecutor : RefreshExecutor {
        var manualCalls: Int = 0
        var settingsCalls: Int = 0

        override fun probe(): RefreshProbeReport = RefreshProbeReport(
            manualInApp = RefreshCapability.CONFIRMED,
            automaticInApp = RefreshCapability.CONFIRMED,
            settingsActionAvailable = true,
            settingsTargets = listOf("com.haoqing.settings/.AppRefresh"),
            readerEventSourceAvailable = false,
            externalBarObservable = false,
            reason = "",
            fallbackHint = ""
        )

        override fun executeFullRefresh(trigger: RefreshTrigger): RefreshExecutionResult {
            manualCalls++
            return RefreshExecutionResult.Confirmed("stub")
        }

        override fun openRefreshSettings(): RefreshExecutionResult {
            settingsCalls++
            return RefreshExecutionResult.SettingsOpened("com.haoqing.settings/.AppRefresh")
        }
    }
}
