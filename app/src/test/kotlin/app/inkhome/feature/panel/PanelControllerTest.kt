package app.inkhome.feature.panel

import app.inkhome.contracts.ActionResult
import app.inkhome.contracts.DeviceAction
import app.inkhome.contracts.Section
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class PanelControllerTest {

    private class InMemoryIntervalStore : RefreshIntervalStore {
        var storedInterval: RefreshInterval? = null
        var storedLastCustom: Int? = null
        var saveCount: Int = 0

        override fun loadInterval(): RefreshInterval? = storedInterval
        override fun loadLastCustom(): Int? = storedLastCustom
        override fun save(interval: RefreshInterval, lastCustom: Int) {
            storedInterval = interval
            storedLastCustom = lastCustom
            saveCount += 1
        }
    }

    @Test
    fun defaultConfigUsesNativeSystemBarToAvoidDuplication() {
        val port = FakeDevicePort.allSupported()
        val status = FakePanelStatusProvider()
        val controller = PanelController(port, status)

        assertEquals(TopBarMode.NATIVE_SYSTEM_BAR, controller.state.topBarMode)
        assertFalse(controller.state.isExpanded)

        controller.setTopBarMode(TopBarMode.EMBEDDED_BAR)
        assertEquals(TopBarMode.EMBEDDED_BAR, controller.state.topBarMode)
    }

    @Test
    fun fiveActionsDispatchIndividuallyThroughDevicePort() {
        val port = FakeDevicePort.allSupported()
        val status = FakePanelStatusProvider()
        var refreshCallbacks = 0
        val controller = PanelController(
            devicePort = port,
            statusProvider = status,
            config = PanelConfig(topBarMode = TopBarMode.EMBEDDED_BAR),
            onFullRefreshConfirmed = { refreshCallbacks += 1 }
        )

        assertEquals(ActionResult.Done, controller.onHomePressed())
        assertEquals(ActionResult.Done, controller.onBackPressed())
        assertEquals(ActionResult.Done, controller.onFullRefreshPressed())
        assertEquals(ActionResult.Done, controller.onLightPanelPressed())
        assertEquals(ActionResult.Done, controller.onRecentsPressed())

        assertEquals(
            listOf(
                DeviceAction.Home,
                DeviceAction.Back,
                DeviceAction.FullRefresh,
                DeviceAction.LightPanel,
                DeviceAction.Recents
            ),
            port.history
        )
        assertEquals(1, port.homeCount)
        assertEquals(1, port.backCount)
        assertEquals(1, port.fullRefreshCount)
        assertEquals(1, refreshCallbacks)
        assertEquals(1, port.lightPanelOpenCount)
        assertEquals(1, port.recentsOpenCount)
        assertFalse(port.memoryClearedByRecents)
        // LightPanel opens over content without forcing the shade open.
        assertFalse(controller.state.isExpanded)
    }

    @Test
    fun backClosesCustomDialogThenShadeBeforeDispatchingDeviceBack() {
        val port = FakeDevicePort.allSupported()
        val controller = PanelController(port, FakePanelStatusProvider())

        controller.expand()
        controller.openCustomIntervalDialog()
        assertTrue(controller.state.isExpanded)
        assertTrue(controller.state.isCustomIntervalDialogOpen)

        // 1st Back: closes custom dialog only
        assertEquals(ActionResult.Done, controller.onBackPressed())
        assertFalse(controller.state.isCustomIntervalDialogOpen)
        assertTrue(controller.state.isExpanded)
        assertTrue(port.history.isEmpty())

        // 2nd Back: collapses shade
        assertEquals(ActionResult.Done, controller.onBackPressed())
        assertFalse(controller.state.isExpanded)
        assertTrue(port.history.isEmpty())

        // 3rd Back: now delegates to DevicePort
        assertEquals(ActionResult.Done, controller.onBackPressed())
        assertEquals(listOf(DeviceAction.Back), port.history)
        assertFalse(controller.handleBackPress())
    }

    @Test
    fun explicitHomeCollapsesOpenShadeAndAlwaysDispatchesHome() {
        val port = FakeDevicePort.allSupported()
        val controller = PanelController(port, FakePanelStatusProvider())

        controller.expand()
        controller.openCustomIntervalDialog()
        assertEquals(ActionResult.Done, controller.onHomePressed())

        assertFalse(controller.state.isExpanded)
        assertFalse(controller.state.isCustomIntervalDialogOpen)
        assertEquals(listOf(DeviceAction.Home), port.history)
    }

    @Test
    fun unsupportedActionMarksCapabilityUnavailableAndReportsReason() {
        val port = FakeDevicePort.meebookE6Baseline(initialBrightness = 35)
        val controller = PanelController(
            devicePort = port,
            statusProvider = FakePanelStatusProvider(),
            config = PanelConfig(initialLightPercent = 35)
        )

        val refreshResult = controller.onFullRefreshPressed()
        assertTrue(refreshResult is ActionResult.Unsupported)
        assertEquals(
            ActionAvailability.UNAVAILABLE,
            controller.state.capabilities.availabilityOf(PanelActionKey.FULL_REFRESH)
        )
        assertTrue(controller.state.feedback is PanelFeedback.Unsupported)

        val lightResult = controller.setLight(60)
        assertTrue(lightResult is ActionResult.Unsupported)
        assertEquals(
            ActionAvailability.UNAVAILABLE,
            controller.state.capabilities.availabilityOf(PanelActionKey.SET_LIGHT)
        )
        // Brightness must not change when hardware rejected the update.
        assertEquals(35, controller.state.lightPercent)
    }

    @Test
    fun settingsOpenedForSetLightDoesNotFalselyMutateBrightness() {
        val port = FakeDevicePort.allSupported(initialBrightness = 35)
            .stub(PanelActionKey.SET_LIGHT, ActionResult.SettingsOpened)
        val controller = PanelController(
            devicePort = port,
            statusProvider = FakePanelStatusProvider(),
            config = PanelConfig(initialLightPercent = 35)
        )

        val result = controller.setLight(80)
        assertEquals(ActionResult.SettingsOpened, result)
        assertEquals(35, controller.state.lightPercent)
        assertEquals(35, port.brightnessPercent)
        assertEquals(PanelFeedback.None, controller.state.feedback)
    }

    @Test
    fun lightStepClampsAndExternalSyncUpdatesWithoutOverwritingPort() {
        val port = FakeDevicePort.allSupported(initialBrightness = 95)
        val controller = PanelController(
            devicePort = port,
            statusProvider = FakePanelStatusProvider(),
            config = PanelConfig(lightStepPercent = 10, initialLightPercent = 95)
        )

        controller.stepLight(+1)
        assertEquals(100, controller.state.lightPercent)
        assertEquals(100, port.brightnessPercent)

        controller.setLight(0)
        controller.stepLight(-1)
        assertEquals(0, controller.state.lightPercent)
        assertEquals(0, port.brightnessPercent)

        val historyCountBeforeSync = port.history.size
        controller.syncObservedLight(42)
        assertEquals(42, controller.state.lightPercent)
        assertEquals(historyCountBeforeSync, port.history.size)
    }

    @Test
    fun refreshIntervalsManualRefreshAndCustomValidation() {
        val port = FakeDevicePort.allSupported()
        val store = InMemoryIntervalStore()
        val emittedIntervals = mutableListOf<RefreshInterval>()
        val controller = PanelController(
            devicePort = port,
            statusProvider = FakePanelStatusProvider(),
            intervalStore = store,
            onRefreshIntervalChanged = { emittedIntervals += it }
        )

        assertEquals("Интервал в переходах · 5", controller.state.refreshSummaryText())

        controller.selectRefreshInterval(RefreshInterval.Off)
        assertEquals("Только вручную", controller.state.refreshSummaryText())
        // Manual refresh remains available even when interval is Off.
        assertEquals(ActionResult.Done, controller.onFullRefreshPressed())
        assertEquals(1, port.fullRefreshCount)

        // Custom dialog invalid inputs
        controller.openCustomIntervalDialog()
        assertFalse(controller.submitCustomInterval(""))
        assertEquals(PanelStrings.CUSTOM_INTERVAL_EMPTY, controller.state.customIntervalError)
        assertFalse(controller.submitCustomInterval("0"))
        assertEquals(PanelStrings.CUSTOM_INTERVAL_MIN_ONE, controller.state.customIntervalError)
        assertFalse(controller.submitCustomInterval("-4"))
        assertEquals(PanelStrings.CUSTOM_INTERVAL_MIN_ONE, controller.state.customIntervalError)
        assertFalse(controller.submitCustomInterval("3.5"))
        assertEquals(PanelStrings.CUSTOM_INTERVAL_INTEGER_ONLY, controller.state.customIntervalError)
        assertFalse(controller.submitCustomInterval("999999999999999"))
        assertEquals(PanelStrings.CUSTOM_INTERVAL_OVERFLOW, controller.state.customIntervalError)
        assertTrue(controller.state.isCustomIntervalDialogOpen)

        // Valid custom value
        assertTrue(controller.submitCustomInterval(" 7 "))
        assertFalse(controller.state.isCustomIntervalDialogOpen)
        assertNull(controller.state.customIntervalError)
        assertEquals(RefreshInterval.Every(7), controller.state.refreshInterval)
        assertEquals(7, controller.state.lastCustomInterval)
        assertTrue(controller.state.isCustomIntervalSelected)
        assertEquals("Интервал в переходах · 7", controller.state.refreshSummaryText())
        assertEquals(RefreshInterval.Every(7), store.storedInterval)
        assertEquals(7, store.storedLastCustom)

        // Switching to preset preserves lastCustomInterval
        controller.selectRefreshInterval(RefreshInterval.Every(10))
        assertFalse(controller.state.isCustomIntervalSelected)
        assertEquals(7, controller.state.lastCustomInterval)
        assertEquals(
            listOf(RefreshInterval.Off, RefreshInterval.Every(7), RefreshInterval.Every(10)),
            emittedIntervals
        )
    }

    @Test
    fun settingsShortcutsOpenExpectedSections() {
        val port = FakeDevicePort.allSupported()
        val controller = PanelController(port, FakePanelStatusProvider())

        assertEquals(ActionResult.SettingsOpened, controller.openSettings(Section.SYSTEM))
        assertEquals(PanelFeedback.None, controller.state.feedback)
        assertEquals(ActionResult.SettingsOpened, controller.openSettings(Section.WIFI))
        assertEquals(PanelFeedback.None, controller.state.feedback)
        assertEquals(ActionResult.SettingsOpened, controller.openSettings(Section.WALLPAPER))
        assertEquals(PanelFeedback.None, controller.state.feedback)
        assertEquals(listOf(Section.SYSTEM, Section.WIFI, Section.WALLPAPER), port.openedSettings)
    }

    @Test
    fun noStatusUpdatesWhileScreenIsOffAndNoSecondsInClock() {
        val status = FakePanelStatusProvider(
            epochMillis = ZonedDateTime.of(2026, 12, 12, 19, 42, 37, 0, ZoneId.of("UTC"))
                .toInstant()
                .toEpochMilli(),
            zoneId = ZoneId.of("UTC"),
            batteryPercent = 87,
            wifiStatus = WifiStatus.ON
        )
        val controller = PanelController(FakeDevicePort.allSupported(), status,
            PanelConfig(topBarMode = TopBarMode.EMBEDDED_BAR))

        // Before screen becomes visible: refreshStatus must not poll.
        assertFalse(controller.refreshStatus())
        assertEquals(0, status.readCount)

        // Screen turns on: single on-demand read.
        controller.onScreenVisible()
        assertEquals(1, status.readCount)
        assertEquals("19:42", controller.state.status.timeText)
        assertEquals(1, controller.state.status.timeText.count { it == ':' })
        assertEquals("Суббота, 12 декабря", controller.state.status.dateText)
        assertEquals("87%", controller.state.batteryText())
        assertEquals("Wi-Fi вкл.", controller.state.wifiStatusText())

        // Screen turns off: subsequent refresh requests are ignored.
        controller.onScreenHidden()
        status.epochMillis += 60_000L
        status.batteryPercent = 80
        assertFalse(controller.refreshStatus())
        assertEquals(1, status.readCount)
        assertEquals("19:42", controller.state.status.timeText)

        // Repeated expand/collapse while visible reads fresh state cleanly.
        controller.onScreenVisible()
        assertEquals(2, status.readCount)
        assertEquals("19:43", controller.state.status.timeText)
        controller.expand()
        assertTrue(controller.state.isExpanded)
        controller.collapse()
        assertFalse(controller.state.isExpanded)
        controller.expand()
        assertTrue(controller.state.isExpanded)
    }

    @Test(expected = IllegalArgumentException::class)
    fun panelStatusRejectsTimeContainingSeconds() {
        PanelStatus(
            timeText = "19:42:05",
            dateText = "Суббота, 12 декабря"
        )
    }

    @Test
    fun timeAndDateFormatterHandlesMidnightAndRussianMonths() {
        val utc = ZoneId.of("UTC")
        val millis = ZonedDateTime.of(2026, 1, 5, 0, 7, 59, 0, utc).toInstant().toEpochMilli()
        assertEquals("00:07", PanelTimeFormatter.formatTime(millis, utc))
        assertEquals("Понедельник, 5 января", PanelTimeFormatter.formatDate(millis, utc))
    }

    @Test fun desktopDoesNotInventBrightnessOrHardwareCommands() {
        val c = PanelController(FakeDevicePort(), FakePanelStatusProvider(), PanelConfig.desktop())
        assertNull(c.state.lightPercent)
        assertEquals(TopBarMode.NATIVE_SYSTEM_BAR, c.state.topBarMode)
        assertEquals(setOf(PanelActionKey.SYSTEM_SETTINGS, PanelActionKey.WIFI_SETTINGS),
            PanelActionKey.entries.filter(c.state.capabilities::isInteractive).toSet())
    }

    @Test fun nativeBarDoesNotNeedBackgroundStatusWhileCollapsed() {
        val status = FakePanelStatusProvider()
        val c = PanelController(FakeDevicePort(), status, PanelConfig.desktop())
        c.onScreenVisible()
        assertFalse(c.refreshStatus())
        assertEquals(0, status.readCount)
        c.expand()
        assertEquals(1, status.readCount)
        c.onScreenHidden()
        assertFalse(c.refreshStatus())
        c.onScreenVisible()
        assertEquals(2, status.readCount)
        c.collapse()
        assertFalse(c.refreshStatus())
        assertEquals(2, status.readCount)
    }

    @Test fun desktopAndHomeReloadIntervalOnReturn() {
        val store = InMemoryIntervalStore()
        fun create() = PanelController(FakeDevicePort(), FakePanelStatusProvider(), PanelConfig.desktop(), store)
        val home = create()
        val desktop = create()
        desktop.submitCustomInterval("13")
        home.onScreenVisible()
        assertEquals(RefreshInterval.Every(13), home.state.refreshInterval)
        home.selectRefreshInterval(RefreshInterval.Off)
        desktop.onScreenVisible()
        assertEquals(RefreshInterval.Off, desktop.state.refreshInterval)
        assertEquals(13, create().state.lastCustomInterval)
    }
}
