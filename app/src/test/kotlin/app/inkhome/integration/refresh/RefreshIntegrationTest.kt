package app.inkhome.integration.refresh

import app.inkhome.contracts.ActionResult
import app.inkhome.contracts.DeviceAction
import app.inkhome.contracts.DevicePort
import app.inkhome.contracts.Section
import app.inkhome.feature.panel.FakePanelStatusProvider
import app.inkhome.feature.panel.PanelConfig
import app.inkhome.feature.panel.PanelController
import app.inkhome.feature.panel.PanelFeedback
import app.inkhome.feature.panel.RefreshInterval
import app.inkhome.feature.panel.RefreshIntervalStore
import org.junit.Assert.*
import org.junit.Test

class RefreshIntegrationTest {

    private class CountingIntervalStore(
        var interval: RefreshInterval? = RefreshInterval.Every(5),
        var custom: Int? = 7
    ) : RefreshIntervalStore {
        var saveCount: Int = 0
        override fun loadInterval(): RefreshInterval? = interval
        override fun loadLastCustom(): Int? = custom
        override fun save(interval: RefreshInterval, lastCustom: Int) {
            this.interval = interval
            this.custom = lastCustom
            saveCount += 1
        }
    }

    private class FakeAndroidRefreshEnvironment(
        var targets: List<ResolvedRefreshTarget> = emptyList(),
        var launchOutcome: SettingsLaunchOutcome = SettingsLaunchOutcome.LAUNCHED,
        var hardwareProbe: RefreshHardwareProbe = RefreshHardwareProbe(),
        var directOutcome: DirectRefreshOutcome = DirectRefreshOutcome.UNAVAILABLE,
        var broadcastOutcome: BroadcastRefreshOutcome = BroadcastRefreshOutcome.UNAVAILABLE
    ) : AndroidRefreshEnvironment {
        var launchCount: Int = 0
        var directCallCount: Int = 0
        var lastDirectMethod: String? = null
        var broadcastCallCount: Int = 0

        override fun resolveRefreshSettingsTargets(
            action: String,
            preferredPackages: List<String>
        ): List<ResolvedRefreshTarget> = targets

        override fun launchSettingsTarget(
            action: String,
            target: ResolvedRefreshTarget
        ): SettingsLaunchOutcome {
            launchCount += 1
            return launchOutcome
        }

        override fun probeHardware(): RefreshHardwareProbe = hardwareProbe

        override fun invokeDirectEinkRefresh(methodName: String): DirectRefreshOutcome {
            directCallCount += 1
            lastDirectMethod = methodName
            return directOutcome
        }

        override fun sendSystemUiFullRefreshBroadcast(): BroadcastRefreshOutcome {
            broadcastCallCount += 1
            return broadcastOutcome
        }
    }

    @Test
    fun t13_integrationWithPanelControllerAndSingleStoreWrite() {
        val store = CountingIntervalStore(interval = RefreshInterval.Every(5), custom = 7)
        val executor = FakeRefreshExecutor()
        val coordinator = RefreshCoordinator(
            executor = executor,
            initialInterval = store.loadInterval()!!
        )
        val basePort = DevicePort { ActionResult.Unsupported("Прочие команды не подключены") }
        val devicePort = RefreshDevicePort(basePort, coordinator, executor)

        val panelController = PanelController(
            devicePort = devicePort,
            statusProvider = FakePanelStatusProvider(),
            config = PanelConfig(),
            intervalStore = store,
            onRefreshIntervalChanged = { coordinator.syncInterval(it) },
            onFullRefreshConfirmed = { coordinator.notifyManualRefreshConfirmed() }
        )

        // Accumulate 4 steps, then press manual refresh -> Done, exactly 1 executor call, counter reset once
        repeat(4) { i ->
            coordinator.onTransition(TransitionEvent(i + 1L, TransitionKind.LIBRARY_PAGE_CHANGE))
        }
        assertEquals(4L, coordinator.state.pendingTransitions)

        val okResult = panelController.onFullRefreshPressed()
        assertEquals(ActionResult.Done, okResult)
        assertEquals(1, executor.manualCallCount)
        assertEquals(0L, coordinator.state.pendingTransitions)

        // Accumulate 2 steps, then press manual refresh with Failure -> counter preserved, failure surfaced
        repeat(2) { i ->
            coordinator.onTransition(TransitionEvent(i + 10L, TransitionKind.LIBRARY_PAGE_CHANGE))
        }
        executor.enqueueResult(RefreshExecutionResult.Failure("Шина EPD занята"))
        val failResult = panelController.onFullRefreshPressed()
        assertTrue(failResult is ActionResult.Failure)
        assertTrue(panelController.state.feedback is PanelFeedback.Failure)
        assertEquals(2, executor.manualCallCount)
        assertEquals(2L, coordinator.state.pendingTransitions)

        // Changing interval in PanelController writes to store ONCE and updates coordinator threshold
        val savesBefore = store.saveCount
        panelController.selectRefreshInterval(RefreshInterval.Every(3))
        assertEquals(savesBefore + 1, store.saveCount)
        assertEquals(RefreshInterval.Every(3), coordinator.state.interval)
        assertEquals(0L, coordinator.state.pendingTransitions)
    }

    @Test
    fun t14_adapterHonestyAcrossMissingHandlerPermissionDeniedSettingsOnlyAndUnconfirmedDispatch() {
        // 1. No handler at all
        val emptyEnv = FakeAndroidRefreshEnvironment(targets = emptyList())
        val emptyAdapter = MeebookRefreshAdapter(emptyEnv)
        val emptyProbe = emptyAdapter.probe()
        assertEquals(RefreshCapability.UNAVAILABLE, emptyProbe.manualInApp)
        assertEquals(RefreshCapability.UNAVAILABLE, emptyProbe.automaticInApp)
        assertFalse(emptyProbe.settingsActionAvailable)
        assertFalse(emptyProbe.readerEventSourceAvailable)
        assertFalse(emptyProbe.externalBarObservable)
        assertTrue(emptyAdapter.openRefreshSettings() is RefreshExecutionResult.Unsupported)
        assertTrue(emptyAdapter.executeFullRefresh(RefreshTrigger.MANUAL) is RefreshExecutionResult.Unsupported)

        // 2. Permission denied when opening settings
        val deniedEnv = FakeAndroidRefreshEnvironment(
            targets = listOf(ResolvedRefreshTarget("com.haoqing.settings", ".AppRefreshActivity", exported = true)),
            launchOutcome = SettingsLaunchOutcome.SECURITY_DENIED
        )
        val deniedAdapter = MeebookRefreshAdapter(deniedEnv)
        val deniedResult = deniedAdapter.openRefreshSettings()
        assertTrue(deniedResult is RefreshExecutionResult.Failure)
        assertTrue(deniedResult.toActionResult() is ActionResult.Failure)

        // 3. Only settings handler exists (matches E6 diagnostics: APP_REFRESH in hqreader & settings)
        val e6LikeEnv = FakeAndroidRefreshEnvironment(
            targets = listOf(
                ResolvedRefreshTarget("com.haoqing.settings", ".AppRefreshActivity", exported = true),
                ResolvedRefreshTarget("com.haoqing.app.hqreader", ".AppRefreshActivity", exported = true)
            ),
            launchOutcome = SettingsLaunchOutcome.LAUNCHED
        )
        val e6Adapter = MeebookRefreshAdapter(e6LikeEnv)
        val e6Probe = e6Adapter.probe()
        assertTrue(e6Probe.settingsActionAvailable)
        assertEquals(2, e6Probe.settingsTargets.size)
        assertEquals(RefreshCapability.UNAVAILABLE, e6Probe.manualInApp)
        assertEquals(RefreshCapability.UNAVAILABLE, e6Probe.automaticInApp)
        assertFalse(e6Probe.readerEventSourceAvailable)
        assertFalse(e6Probe.externalBarObservable)

        // FullRefresh stays Unsupported (with top-bar hint) and never opens settings
        val manualRes = e6Adapter.executeFullRefresh(RefreshTrigger.MANUAL)
        val autoRes = e6Adapter.executeFullRefresh(RefreshTrigger.AUTOMATIC)
        assertTrue(manualRes is RefreshExecutionResult.Unsupported)
        assertTrue(autoRes is RefreshExecutionResult.Unsupported)
        assertEquals(0, e6LikeEnv.launchCount)
        assertTrue((manualRes.toActionResult() as ActionResult.Unsupported).reason.contains("верхней строке"))

        // Explicit Section.REFRESH opens settings and maps to SettingsOpened (never Done)
        val coordinator = RefreshCoordinator(e6Adapter, RefreshInterval.Every(3))
        val port = RefreshDevicePort(DevicePort { ActionResult.Unsupported("stub") }, coordinator, e6Adapter)
        assertEquals(ActionResult.SettingsOpened, port.perform(DeviceAction.Settings(Section.REFRESH)))
        assertEquals(1, e6LikeEnv.launchCount)

        // 4. DispatchedUnconfirmed never maps to ActionResult.Done
        val unconfirmed = RefreshExecutionResult.DispatchedUnconfirmed("vendor-epd", "Подтверждение цикла отсутствует")
        assertFalse(unconfirmed.toActionResult() is ActionResult.Done)
        assertTrue(unconfirmed.toActionResult() is ActionResult.Unsupported)
    }

    @Test
    fun t15_directEinkServiceConfirmedForManualAndAutomaticRefresh() {
        val env = FakeAndroidRefreshEnvironment(
            targets = listOf(ResolvedRefreshTarget("com.haoqing.settings", ".AppRefreshActivity", exported = true)),
            hardwareProbe = RefreshHardwareProbe(
                hasEinkFeature = true,
                einkServiceClass = "android.os.EinkManager",
                einkDirectMethod = "fullRefreshNoDelay",
                einkPublicMethods = listOf("fullRefreshNoDelay(0)"),
                systemUiPackageAvailable = true,
                oemFullscreenFlush = 20,
                oemLauncherRefreshCount = 52
            ),
            directOutcome = DirectRefreshOutcome.INVOKED,
            broadcastOutcome = BroadcastRefreshOutcome.SENT
        )
        val adapter = MeebookRefreshAdapter(env)
        val probe = adapter.probe()
        assertEquals(RefreshCapability.CONFIRMED, probe.manualInApp)
        assertEquals(RefreshCapability.CONFIRMED, probe.automaticInApp)
        assertTrue(probe.canAttemptManualRefresh)
        assertTrue(probe.canAttemptAutoRefresh)
        assertFalse(probe.readerEventSourceAvailable)
        assertFalse(probe.externalBarObservable)

        val coordinator = RefreshCoordinator(adapter, RefreshInterval.Every(3))
        val port = RefreshDevicePort(DevicePort { ActionResult.Unsupported("stub") }, coordinator, adapter)

        // Manual refresh invokes direct EinkManager service only (no broadcast, no settings)
        assertEquals(ActionResult.Done, port.perform(DeviceAction.FullRefresh))
        assertEquals(1, env.directCallCount)
        assertEquals("fullRefreshNoDelay", env.lastDirectMethod)
        assertEquals(0, env.broadcastCallCount)
        assertEquals(0, env.launchCount)
        assertEquals(
            RefreshExecutionResult.Confirmed("eink-service:fullRefreshNoDelay"),
            coordinator.state.lastResult
        )

        // Automatic refresh triggers on 3rd transition and resets pendingTransitions to 0
        repeat(2) { i ->
            val d = coordinator.onTransition(TransitionEvent(i + 1L, TransitionKind.SCREEN_CHANGE, "lib"))
            assertEquals(TransitionOutcome.COUNTED, d.outcome)
        }
        val triggered = coordinator.onTransition(TransitionEvent(3L, TransitionKind.SCREEN_CHANGE, "desktop"))
        assertEquals(TransitionOutcome.AUTO_REFRESH_TRIGGERED, triggered.outcome)
        assertEquals(0L, triggered.pendingAfter)
        assertEquals(2, env.directCallCount)
        assertEquals(0, env.broadcastCallCount)
    }

    @Test
    fun t16_directDeniedFallsBackToSystemUiBroadcastAndSecurityDenialDisablesAuto() {
        val env = FakeAndroidRefreshEnvironment(
            targets = listOf(ResolvedRefreshTarget("com.haoqing.settings", ".AppRefreshActivity", exported = true)),
            hardwareProbe = RefreshHardwareProbe(
                hasEinkFeature = true,
                einkServiceClass = "android.os.EinkManager",
                einkDirectMethod = "fullRefreshNoDelay",
                systemUiPackageAvailable = true
            ),
            directOutcome = DirectRefreshOutcome.SECURITY_DENIED,
            broadcastOutcome = BroadcastRefreshOutcome.SENT
        )
        val adapter = MeebookRefreshAdapter(env)
        val res = adapter.executeFullRefresh(RefreshTrigger.MANUAL)
        assertEquals(RefreshExecutionResult.Confirmed("meeos-systemui-broadcast"), res)
        assertEquals(1, env.directCallCount)
        assertEquals(1, env.broadcastCallCount)

        // When SystemUI broadcast is also denied, non-retryable Failure blocks auto-refresh cleanly
        env.broadcastOutcome = BroadcastRefreshOutcome.SECURITY_DENIED
        val coordinator = RefreshCoordinator(adapter, RefreshInterval.Every(2))
        coordinator.onTransition(TransitionEvent(1L, TransitionKind.SCREEN_CHANGE))
        val d2 = coordinator.onTransition(TransitionEvent(2L, TransitionKind.SCREEN_CHANGE))
        assertEquals(TransitionOutcome.AUTO_REFRESH_TRIGGERED, d2.outcome)
        assertTrue(d2.executionResult is RefreshExecutionResult.Failure)
        assertEquals(AutoRefreshBlockReason.CONSECUTIVE_FAILURES, coordinator.state.autoBlockReason)
        // Further transitions do not hammer the denied broadcast
        val broadcastCallsBefore = env.broadcastCallCount
        val d3 = coordinator.onTransition(TransitionEvent(3L, TransitionKind.SCREEN_CHANGE))
        assertEquals(TransitionOutcome.AUTO_REFRESH_BLOCKED, d3.outcome)
        assertEquals(broadcastCallsBefore, env.broadcastCallCount)
    }

    @Test
    fun t17_nonMeeOsDeviceNeverUsesSystemUiBroadcast() {
        val genericEnv = FakeAndroidRefreshEnvironment(
            targets = emptyList(),
            hardwareProbe = RefreshHardwareProbe(
                hasEinkFeature = false,
                einkServiceClass = null,
                einkDirectMethod = null,
                systemUiPackageAvailable = true
            ),
            broadcastOutcome = BroadcastRefreshOutcome.SENT
        )
        val adapter = MeebookRefreshAdapter(genericEnv)
        val probe = adapter.probe()
        assertEquals(RefreshCapability.UNAVAILABLE, probe.manualInApp)
        assertEquals(RefreshCapability.UNAVAILABLE, probe.automaticInApp)
        assertFalse(probe.canAttemptManualRefresh)
        assertFalse(probe.canAttemptAutoRefresh)
        assertTrue(adapter.executeFullRefresh(RefreshTrigger.MANUAL) is RefreshExecutionResult.Unsupported)
        assertEquals(0, genericEnv.broadcastCallCount)
    }
}
