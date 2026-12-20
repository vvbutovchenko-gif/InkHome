package app.inkhome.integration.settings

import app.inkhome.contracts.ActionResult
import app.inkhome.contracts.DeviceAction
import app.inkhome.contracts.DevicePort
import app.inkhome.contracts.Section
import app.inkhome.integration.light.FakeLightSystemGateway
import app.inkhome.integration.light.InMemoryLightPreferenceStore
import app.inkhome.integration.light.LightController
import app.inkhome.integration.light.LightDevicePort
import app.inkhome.integration.refresh.FakeRefreshExecutor
import app.inkhome.integration.refresh.RefreshCoordinator
import app.inkhome.integration.refresh.RefreshDevicePort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsAdapterTest {
    @Test fun onlyMatchingSystemWallpaperTargetIsLaunched() {
        val action = SettingsActions.ACTION_WALLPAPER_SETTINGS
        val target = FakeAndroidSettingsEnvironment.verifiedTarget(action,
            "com.haoqing.wallpaper", "com.haoqing.wallpaper.MainActivity")
        val env = FakeAndroidSettingsEnvironment()
        val adapter = MeebookSettingsAdapter(env)
        for (invalid in listOf(target.copy(isSystemApp = false),
            target.copy(action = SettingsActions.ACTION_POWER_SETTINGS))) {
            env.setTargets(action, listOf(invalid))
            adapter.openSection(Section.WALLPAPER)
            assertTrue(env.launchCalls.isEmpty())
        }
        env.setTargets(action, listOf(target))
        assertEquals(SettingsOpenOutcome.DIRECT_OPENED, adapter.openSection(Section.WALLPAPER).outcome)
        assertEquals(listOf(target), env.launchCalls)
    }


    @Test
    fun t1_directPathsAndSecondaryCandidatesForEverySection() {
        // Primary direct paths on E6
        val env = FakeAndroidSettingsEnvironment.fullMeebookE6()
        val adapter = MeebookSettingsAdapter(env)

        val expectedPrimary = mapOf(
            Section.POWER to SettingsActions.ACTION_POWER_SETTINGS,
            Section.GESTURES to SettingsActions.ACTION_GESTURE_SETTING,
            Section.KEYS to SettingsActions.ACTION_KEY_SETTING,
            Section.WALLPAPER to SettingsActions.ACTION_WALLPAPER_SETTINGS,
            Section.WIFI to SettingsActions.ACTION_WIFI_PANEL,
            Section.HOME to SettingsActions.ACTION_HOME_SETTINGS,
            Section.SYSTEM to SettingsActions.ACTION_SYSTEM_SETTINGS
        )

        var totalLaunches = 0
        for ((section, expectedAction) in expectedPrimary) {
            val result = adapter.openSection(section)
            totalLaunches++
            assertEquals("Section $section should open directly", SettingsOpenOutcome.DIRECT_OPENED, result.outcome)
            assertEquals(ActionResult.SettingsOpened, result.actionResult)
            assertEquals(expectedAction, result.launchedAction)
            assertFalse(result.usedFallback)
            assertNull(result.hint)
            assertEquals(totalLaunches, env.launchCalls.size)
            assertEquals(totalLaunches, env.openedScreens.size)
        }

        // Secondary candidates when primary candidate is unavailable
        val secondaryCases = listOf(
            Triple(Section.GESTURES, SettingsActions.ACTION_GESTURE_SETTING, SettingsActions.ACTION_GESTURE_SETTING1),
            Triple(Section.KEYS, SettingsActions.ACTION_KEY_SETTING, SettingsActions.ACTION_KEY_CUSTOMIZATION),
            Triple(Section.WALLPAPER, SettingsActions.ACTION_WALLPAPER_SETTINGS, SettingsActions.ACTION_WALLPAPER_SELECTION),
            Triple(Section.WIFI, SettingsActions.ACTION_WIFI_PANEL, SettingsActions.ACTION_WIFI_SETTINGS)
        )

        for ((section, primaryAction, secondaryAction) in secondaryCases) {
            val secEnv = FakeAndroidSettingsEnvironment.fullMeebookE6()
            secEnv.setTargets(primaryAction, emptyList())
            val secAdapter = MeebookSettingsAdapter(secEnv)

            val result = secAdapter.openSection(section)
            assertEquals(SettingsOpenOutcome.DIRECT_OPENED, result.outcome)
            assertEquals(ActionResult.SettingsOpened, result.actionResult)
            assertEquals(secondaryAction, result.launchedAction)
            assertFalse(result.usedFallback)
            assertEquals("Exactly one launch per tap", 1, secEnv.launchCalls.size)
            assertEquals(1, secEnv.openedScreens.size)
        }
    }

    @Test
    fun t2_unverifiedAndAmbiguousTargetsNeverLaunchedAndFallbackWithHint() {
        val env = FakeAndroidSettingsEnvironment()
        val systemFallback = FakeAndroidSettingsEnvironment.verifiedTarget(
            action = SettingsActions.ACTION_SYSTEM_SETTINGS,
            packageName = "com.haoqing.settings",
            className = "com.haoqing.settings.HaoqingSettingsActivity",
            priority = 100
        )
        // Also register lower-priority AOSP settings to verify priority tie-breaker picks unambiguous winner
        val aospFallback = FakeAndroidSettingsEnvironment.verifiedTarget(
            action = SettingsActions.ACTION_SYSTEM_SETTINGS,
            packageName = "com.android.settings",
            className = "com.android.settings.Settings",
            priority = 0
        )
        env.register(systemFallback, aospFallback)

        // POWER has only unverified recipients: disabled, non-exported, non-system, untrusted package, permission-gated, ResolverActivity
        env.register(
            ResolvedSettingsTarget(
                action = SettingsActions.ACTION_POWER_SETTINGS,
                packageName = "com.haoqing.settings",
                className = "com.haoqing.settings.DisabledPower",
                exported = true,
                enabled = false,
                isSystemApp = true
            ),
            ResolvedSettingsTarget(
                action = SettingsActions.ACTION_POWER_SETTINGS,
                packageName = "com.haoqing.settings",
                className = "com.haoqing.settings.PrivatePower",
                exported = false,
                enabled = true,
                isSystemApp = true
            ),
            ResolvedSettingsTarget(
                action = SettingsActions.ACTION_POWER_SETTINGS,
                packageName = "com.haoqing.settings",
                className = "com.haoqing.settings.UserSpoofPower",
                exported = true,
                enabled = true,
                isSystemApp = false
            ),
            ResolvedSettingsTarget(
                action = SettingsActions.ACTION_POWER_SETTINGS,
                packageName = "com.untrusted.vendor",
                className = "com.untrusted.vendor.PowerActivity",
                exported = true,
                enabled = true,
                isSystemApp = true
            ),
            ResolvedSettingsTarget(
                action = SettingsActions.ACTION_POWER_SETTINGS,
                packageName = "com.haoqing.settings",
                className = "com.haoqing.settings.PrivilegedPower",
                exported = true,
                enabled = true,
                isSystemApp = true,
                requiredPermission = "com.haoqing.permission.POWER_ADMIN",
                permissionGranted = false
            ),
            ResolvedSettingsTarget(
                action = SettingsActions.ACTION_POWER_SETTINGS,
                packageName = "android",
                className = "com.android.internal.app.ResolverActivity",
                exported = true,
                enabled = true,
                isSystemApp = true
            )
        )

        // GESTURES: primary candidate is AMBIGUOUS (two equal-priority verified targets), secondary missing
        env.register(
            FakeAndroidSettingsEnvironment.verifiedTarget(
                action = SettingsActions.ACTION_GESTURE_SETTING,
                packageName = "com.haoqing.settings",
                className = "com.haoqing.settings.GestureA",
                priority = 0
            ),
            FakeAndroidSettingsEnvironment.verifiedTarget(
                action = SettingsActions.ACTION_GESTURE_SETTING,
                packageName = "com.haoqing.settings",
                className = "com.haoqing.settings.GestureB",
                priority = 0
            )
        )

        val adapter = MeebookSettingsAdapter(env)

        val powerResult = adapter.openSection(Section.POWER)
        assertEquals(SettingsOpenOutcome.FALLBACK_SETTINGS_OPENED, powerResult.outcome)
        assertEquals(ActionResult.SettingsOpened, powerResult.actionResult)
        assertTrue(powerResult.usedFallback)
        assertEquals(SettingsActions.ACTION_SYSTEM_SETTINGS, powerResult.launchedAction)
        assertEquals(systemFallback.componentLabel, powerResult.launchedComponent)
        assertEquals(SettingsStrings.FALLBACK_POWER, powerResult.hint)
        // Unverified direct targets were NEVER launched; only the single fallback launched
        assertEquals(1, env.launchCalls.size)
        assertEquals(1, env.openedScreens.size)
        assertEquals(CandidateAttemptStatus.REJECTED, powerResult.attempts.first().status)

        val gesturesResult = adapter.openSection(Section.GESTURES)
        assertEquals(SettingsOpenOutcome.FALLBACK_SETTINGS_OPENED, gesturesResult.outcome)
        assertEquals(ActionResult.SettingsOpened, gesturesResult.actionResult)
        assertTrue(gesturesResult.usedFallback)
        assertEquals(SettingsStrings.FALLBACK_GESTURES, gesturesResult.hint)
        assertEquals(CandidateAttemptStatus.AMBIGUOUS, gesturesResult.attempts.first().status)
        // Ambiguous direct target was NEVER launched; only fallback launched
        assertEquals(2, env.launchCalls.size)
        assertEquals(2, env.openedScreens.size)
    }

    @Test
    fun t3_permissionDeniedOrDisappearedWindowFallsBackWithSingleOpenedScreen() {
        // Case A: Direct POWER throws SecurityException -> fallback opens once with hint
        val secEnv = FakeAndroidSettingsEnvironment.fullMeebookE6()
        secEnv.setActionLaunchOutcome(SettingsActions.ACTION_POWER_SETTINGS, SettingsLaunchOutcome.SECURITY_DENIED)
        val secAdapter = MeebookSettingsAdapter(secEnv)

        val secResult = secAdapter.openSection(Section.POWER)
        assertEquals(SettingsOpenOutcome.FALLBACK_SETTINGS_OPENED, secResult.outcome)
        assertEquals(ActionResult.SettingsOpened, secResult.actionResult)
        assertTrue(secResult.usedFallback)
        assertEquals(SettingsStrings.FALLBACK_POWER, secResult.hint)
        assertEquals(1, secEnv.openedScreens.size)
        assertEquals(SettingsActions.ACTION_SYSTEM_SETTINGS, secEnv.openedScreens.single().action)
        assertEquals(CandidateAttemptStatus.LAUNCH_SECURITY_DENIED, secResult.attempts.first().status)

        // Case B: Primary KEYS window disappears (ActivityNotFoundException) -> secondary KEYS succeeds without fallback
        val keysEnv = FakeAndroidSettingsEnvironment.fullMeebookE6()
        keysEnv.setActionLaunchOutcome(SettingsActions.ACTION_KEY_SETTING, SettingsLaunchOutcome.NOT_FOUND)
        val keysAdapter = MeebookSettingsAdapter(keysEnv)

        val keysResult = keysAdapter.openSection(Section.KEYS)
        assertEquals(SettingsOpenOutcome.DIRECT_OPENED, keysResult.outcome)
        assertEquals(ActionResult.SettingsOpened, keysResult.actionResult)
        assertFalse(keysResult.usedFallback)
        assertEquals(SettingsActions.ACTION_KEY_CUSTOMIZATION, keysResult.launchedAction)
        assertNull(keysResult.hint)
        assertEquals(1, keysEnv.openedScreens.size)
        assertEquals(CandidateAttemptStatus.LAUNCH_NOT_FOUND, keysResult.attempts.first().status)

        // Case C: Both WALLPAPER candidates disappear -> fallback opens once with hint
        val wpEnv = FakeAndroidSettingsEnvironment.fullMeebookE6()
        wpEnv.setActionLaunchOutcome(SettingsActions.ACTION_WALLPAPER_SETTINGS, SettingsLaunchOutcome.NOT_FOUND)
        wpEnv.setActionLaunchOutcome(SettingsActions.ACTION_WALLPAPER_SELECTION, SettingsLaunchOutcome.NOT_FOUND)
        val wpAdapter = MeebookSettingsAdapter(wpEnv)

        val wpResult = wpAdapter.openSection(Section.WALLPAPER)
        assertEquals(SettingsOpenOutcome.FALLBACK_SETTINGS_OPENED, wpResult.outcome)
        assertEquals(ActionResult.SettingsOpened, wpResult.actionResult)
        assertTrue(wpResult.usedFallback)
        assertEquals(SettingsStrings.FALLBACK_WALLPAPER, wpResult.hint)
        assertEquals(1, wpEnv.openedScreens.size)
    }

    @Test
    fun t4_fallbackUnavailableOrFailingReturnsExplicitErrorOrUnsupportedAndZeroOpenedScreens() {
        // Case A: Neither direct nor fallback exists
        val emptyEnv = FakeAndroidSettingsEnvironment()
        val emptyAdapter = MeebookSettingsAdapter(emptyEnv)

        val unavailable = emptyAdapter.openSection(Section.POWER)
        assertEquals(SettingsOpenOutcome.UNAVAILABLE, unavailable.outcome)
        assertTrue(unavailable.actionResult is ActionResult.Unsupported)
        assertEquals(SettingsStrings.UNAVAILABLE_NO_FALLBACK, unavailable.hint)
        assertEquals(0, emptyEnv.launchCalls.size)
        assertEquals(0, emptyEnv.openedScreens.size)

        // Case B: Direct missing, fallback throws SecurityException -> Failure, 0 screens opened
        val deniedFallbackEnv = FakeAndroidSettingsEnvironment()
        deniedFallbackEnv.register(
            FakeAndroidSettingsEnvironment.verifiedTarget(
                SettingsActions.ACTION_SYSTEM_SETTINGS,
                "com.android.settings",
                "com.android.settings.Settings"
            )
        )
        deniedFallbackEnv.setActionLaunchOutcome(SettingsActions.ACTION_SYSTEM_SETTINGS, SettingsLaunchOutcome.SECURITY_DENIED)
        val deniedAdapter = MeebookSettingsAdapter(deniedFallbackEnv)

        val denied = deniedAdapter.openSection(Section.KEYS)
        assertEquals(SettingsOpenOutcome.PERMISSION_DENIED, denied.outcome)
        assertTrue(denied.actionResult is ActionResult.Failure)
        assertEquals(SettingsStrings.PERMISSION_DENIED_NO_FALLBACK, denied.hint)
        assertEquals(1, deniedFallbackEnv.launchCalls.size)
        assertEquals(0, deniedFallbackEnv.openedScreens.size)

        // Case C: Direct missing, fallback disappears (NOT_FOUND) -> Failure, 0 screens opened
        val missingFallbackEnv = FakeAndroidSettingsEnvironment()
        missingFallbackEnv.register(
            FakeAndroidSettingsEnvironment.verifiedTarget(
                SettingsActions.ACTION_SYSTEM_SETTINGS,
                "com.android.settings",
                "com.android.settings.Settings"
            )
        )
        missingFallbackEnv.setActionLaunchOutcome(SettingsActions.ACTION_SYSTEM_SETTINGS, SettingsLaunchOutcome.NOT_FOUND)
        val missingAdapter = MeebookSettingsAdapter(missingFallbackEnv)

        val failed = missingAdapter.openSection(Section.GESTURES)
        assertEquals(SettingsOpenOutcome.LAUNCH_FAILED, failed.outcome)
        assertTrue(failed.actionResult is ActionResult.Failure)
        assertEquals(SettingsStrings.LAUNCH_FAILED_NO_FALLBACK, failed.hint)
        assertEquals(1, missingFallbackEnv.launchCalls.size)
        assertEquals(0, missingFallbackEnv.openedScreens.size)

        // Case D: Section.SYSTEM fails -> never attempts a duplicate fallback call
        val systemFailEnv = FakeAndroidSettingsEnvironment()
        systemFailEnv.register(
            FakeAndroidSettingsEnvironment.verifiedTarget(
                SettingsActions.ACTION_SYSTEM_SETTINGS,
                "com.android.settings",
                "com.android.settings.Settings"
            )
        )
        systemFailEnv.setActionLaunchOutcome(SettingsActions.ACTION_SYSTEM_SETTINGS, SettingsLaunchOutcome.ERROR)
        val systemFailAdapter = MeebookSettingsAdapter(systemFailEnv)

        val sysResult = systemFailAdapter.openSection(Section.SYSTEM)
        assertEquals(SettingsOpenOutcome.LAUNCH_FAILED, sysResult.outcome)
        assertTrue(sysResult.actionResult is ActionResult.Failure)
        assertEquals(1, systemFailEnv.launchCalls.size)
        assertEquals(0, systemFailEnv.openedScreens.size)
        assertEquals(1, sysResult.attempts.size)

        // Case E: Fallback itself is ambiguous -> 0 launches, Unsupported with ambiguity hint
        val ambFallbackEnv = FakeAndroidSettingsEnvironment()
        ambFallbackEnv.register(
            FakeAndroidSettingsEnvironment.verifiedTarget(
                SettingsActions.ACTION_SYSTEM_SETTINGS,
                "com.haoqing.settings",
                "com.haoqing.settings.SettingsA",
                priority = 0
            ),
            FakeAndroidSettingsEnvironment.verifiedTarget(
                SettingsActions.ACTION_SYSTEM_SETTINGS,
                "com.android.settings",
                "com.android.settings.SettingsB",
                priority = 0
            )
        )
        val ambAdapter = MeebookSettingsAdapter(ambFallbackEnv)
        val ambResult = ambAdapter.openSection(Section.POWER)
        assertEquals(SettingsOpenOutcome.UNAVAILABLE, ambResult.outcome)
        assertTrue(ambResult.actionResult is ActionResult.Unsupported)
        assertEquals(SettingsStrings.AMBIGUOUS_NO_FALLBACK, ambResult.hint)
        assertEquals(0, ambFallbackEnv.launchCalls.size)
        assertEquals(0, ambFallbackEnv.openedScreens.size)
    }

    @Test
    fun t5_foreignCommandsDelegatedExactlyOnceAndCompatibleWithRefreshAndLightDecorators() {
        val env = FakeAndroidSettingsEnvironment.fullMeebookE6()
        val settingsAdapter = MeebookSettingsAdapter(env)

        val baseCalls = mutableListOf<DeviceAction>()
        val basePort = DevicePort { action ->
            baseCalls += action
            ActionResult.Done
        }

        val refreshExecutor = FakeRefreshExecutor()
        val refreshCoordinator = RefreshCoordinator(refreshExecutor)
        val lightGateway = FakeLightSystemGateway()
        val lightController = LightController(lightGateway, InMemoryLightPreferenceStore())

        // Order 1: Light -> Refresh -> Settings -> Base
        val receivedReports = mutableListOf<SettingsOpenResult>()
        val settingsPort = SettingsDevicePort(basePort, settingsAdapter) { receivedReports += it }
        val composed1 = LightDevicePort(
            RefreshDevicePort(settingsPort, refreshCoordinator, refreshExecutor),
            lightController
        )

        val foreignForSettings = listOf(
            DeviceAction.Home,
            DeviceAction.Back,
            DeviceAction.Recents,
            DeviceAction.FullRefresh,
            DeviceAction.LightPanel,
            DeviceAction.SetLight(40),
            DeviceAction.Settings(Section.REFRESH)
        )

        for (action in foreignForSettings) {
            composed1.perform(action)
        }
        assertEquals("Settings adapter must not query or launch for foreign actions", 0, env.queriedActions.size)
        assertEquals(0, env.launchCalls.size)
        assertEquals(listOf(DeviceAction.Home, DeviceAction.Back, DeviceAction.Recents), baseCalls)

        // Settings actions handled by SettingsDevicePort (never reach basePort)
        assertEquals(ActionResult.SettingsOpened, composed1.perform(DeviceAction.Settings(Section.POWER)))
        assertEquals(ActionResult.SettingsOpened, composed1.perform(DeviceAction.Settings(Section.WIFI)))
        assertEquals(3, baseCalls.size)
        assertEquals(2, env.openedScreens.size)
        assertEquals(2, receivedReports.size)
        assertEquals(Section.WIFI, settingsPort.lastResult?.section)

        // Order 2: Settings -> Light -> Refresh -> Base (verify Section.REFRESH and Light/Refresh pass through exactly once)
        val directDelegateCalls = mutableListOf<DeviceAction>()
        val countingDelegate = DevicePort { action ->
            directDelegateCalls += action
            ActionResult.Done
        }
        val outerSettingsPort = SettingsDevicePort(countingDelegate, settingsAdapter)

        for (action in foreignForSettings) {
            assertEquals(ActionResult.Done, outerSettingsPort.perform(action))
        }
        assertEquals(foreignForSettings, directDelegateCalls)
        assertEquals(2, env.openedScreens.size)
    }

    @Test
    fun t6_withoutMeeOsHandlersGracefullyFallsBackAndPreservesReadOnlyPowerObservation() {
        val env = FakeAndroidSettingsEnvironment.stockAndroidWithoutMeeOs()
        val adapter = MeebookSettingsAdapter(env)

        // Probe report (0 launches)
        val probe = adapter.probeAllSections()
        assertEquals(0, env.launchCalls.size)
        assertEquals(SectionAvailability.FALLBACK_ONLY, probe.getValue(Section.POWER).availability)
        assertEquals(SectionAvailability.FALLBACK_ONLY, probe.getValue(Section.GESTURES).availability)
        assertEquals(SectionAvailability.FALLBACK_ONLY, probe.getValue(Section.KEYS).availability)
        assertEquals(SectionAvailability.FALLBACK_ONLY, probe.getValue(Section.WALLPAPER).availability)
        assertEquals(SectionAvailability.DIRECT_AVAILABLE, probe.getValue(Section.WIFI).availability)
        assertEquals(SettingsActions.ACTION_WIFI_SETTINGS, probe.getValue(Section.WIFI).directAction)
        assertEquals(SectionAvailability.DIRECT_AVAILABLE, probe.getValue(Section.HOME).availability)
        assertEquals(SectionAvailability.DIRECT_AVAILABLE, probe.getValue(Section.SYSTEM).availability)

        // MEE OS sections fall back to android.settings.SETTINGS with distinct Russian hints
        for (section in listOf(Section.POWER, Section.GESTURES, Section.KEYS, Section.WALLPAPER)) {
            val beforeOpened = env.openedScreens.size
            val result = adapter.openSection(section)
            assertEquals(SettingsOpenOutcome.FALLBACK_SETTINGS_OPENED, result.outcome)
            assertEquals(ActionResult.SettingsOpened, result.actionResult)
            assertTrue(result.usedFallback)
            assertEquals(SettingsActions.ACTION_SYSTEM_SETTINGS, result.launchedAction)
            assertNotNull(result.hint)
            assertEquals(SettingsStrings.fallbackHintFor(section), result.hint)
            assertEquals(beforeOpened + 1, env.openedScreens.size)
        }

        // Standard Android sections open directly
        val wifiResult = adapter.openSection(Section.WIFI)
        assertEquals(SettingsOpenOutcome.DIRECT_OPENED, wifiResult.outcome)
        assertEquals(SettingsActions.ACTION_WIFI_SETTINGS, wifiResult.launchedAction)
        assertFalse(wifiResult.usedFallback)

        val homeResult = adapter.openSection(Section.HOME)
        assertEquals(SettingsOpenOutcome.DIRECT_OPENED, homeResult.outcome)
        assertEquals(SettingsActions.ACTION_HOME_SETTINGS, homeResult.launchedAction)

        val systemResult = adapter.openSection(Section.SYSTEM)
        assertEquals(SettingsOpenOutcome.DIRECT_OPENED, systemResult.outcome)
        assertEquals(SettingsActions.ACTION_SYSTEM_SETTINGS, systemResult.launchedAction)

        // Power observation is strictly read-only and never claims shutdown_timeout=30 units/origin are confirmed
        val powerObs = adapter.observePowerPolicy()
        assertEquals(300_000, powerObs.screenOffTimeoutMs)
        assertEquals(30, powerObs.shutdownTimeoutRaw)
        assertFalse(powerObs.shutdownTimeoutUnitsConfirmed)
        assertFalse(powerObs.shutdownTimeoutOriginConfirmed)
    }

    @Test
    fun t11_homeSettingsAcceptsAndroid11PermissionControllerRolePicker() {
        val env = FakeAndroidSettingsEnvironment(
            initialTargets = mapOf(
                SettingsActions.ACTION_HOME_SETTINGS to listOf(
                    ResolvedSettingsTarget(
                        action = SettingsActions.ACTION_HOME_SETTINGS,
                        packageName = "com.android.permissioncontroller",
                        className = "com.android.permissioncontroller.role.ui.DefaultAppActivity",
                        exported = true,
                        enabled = true,
                        isSystemApp = true
                    )
                )
            )
        )
        val adapter = MeebookSettingsAdapter(env)
        val result = adapter.openSection(Section.HOME)
        assertEquals(SettingsOpenOutcome.DIRECT_OPENED, result.outcome)
        assertEquals(ActionResult.SettingsOpened, result.actionResult)
        assertFalse(result.usedFallback)
        assertEquals(SettingsActions.ACTION_HOME_SETTINGS, result.launchedAction)
        assertEquals(
            "com.android.permissioncontroller/com.android.permissioncontroller.role.ui.DefaultAppActivity",
            result.launchedComponent
        )
    }
}
