package app.inkhome.feature.panel

import app.inkhome.contracts.ActionResult
import app.inkhome.contracts.DeviceAction
import app.inkhome.contracts.DevicePort
import app.inkhome.contracts.Section

/**
 * Controllable test and standalone implementation of [DevicePort].
 * Records every invoked action and separates simulated responses from physical E6 verification.
 */
class FakeDevicePort(
    initialBrightness: Int = 35,
    private val handler: ((DeviceAction, FakeDevicePort) -> ActionResult)? = null
) : DevicePort {
    private val _history = mutableListOf<DeviceAction>()
    val history: List<DeviceAction> get() = _history.toList()

    var brightnessPercent: Int = initialBrightness.coerceIn(0, 100)
        private set

    var homeCount: Int = 0
        private set
    var backCount: Int = 0
        private set
    var fullRefreshCount: Int = 0
        private set
    var lightPanelOpenCount: Int = 0
        private set
    var recentsOpenCount: Int = 0
        private set
    var memoryClearedByRecents: Boolean = false
        private set

    private val _openedSettings = mutableListOf<Section>()
    val openedSettings: List<Section> get() = _openedSettings.toList()

    private val overrides = mutableMapOf<PanelActionKey, ActionResult>()

    fun stub(key: PanelActionKey, result: ActionResult): FakeDevicePort = apply {
        overrides[key] = result
    }

    override fun perform(action: DeviceAction): ActionResult {
        _history += action
        handler?.let { custom ->
            val result = custom(action, this)
            recordSuccessfulEffects(action, result)
            return result
        }
        val key = action.toKey()
        val result = overrides[key] ?: defaultResult(action)
        recordSuccessfulEffects(action, result)
        return result
    }

    private fun defaultResult(action: DeviceAction): ActionResult = when (action) {
        is DeviceAction.Settings -> ActionResult.SettingsOpened
        else -> ActionResult.Done
    }

    private fun recordSuccessfulEffects(action: DeviceAction, result: ActionResult) {
        val succeeded = result is ActionResult.Done || result is ActionResult.SettingsOpened
        if (!succeeded) return
        when (action) {
            DeviceAction.Home -> homeCount += 1
            DeviceAction.Back -> backCount += 1
            DeviceAction.FullRefresh -> fullRefreshCount += 1
            DeviceAction.LightPanel -> lightPanelOpenCount += 1
            DeviceAction.Recents -> {
                recentsOpenCount += 1
                // Recents must never auto-clear running apps.
                memoryClearedByRecents = false
            }
            is DeviceAction.SetLight -> {
                if (result is ActionResult.Done) {
                    brightnessPercent = action.percent
                }
            }
            is DeviceAction.Settings -> _openedSettings += action.section
        }
    }

    companion object {
        fun allSupported(initialBrightness: Int = 35): FakeDevicePort =
            FakeDevicePort(initialBrightness = initialBrightness)

        /**
         * Mirrors current E6 verification status: system settings transitions open settings,
         * while direct full E-Ink refresh and direct backlight write remain unverified until IH-09/IH-10.
         */
        fun meebookE6Baseline(initialBrightness: Int = 35): FakeDevicePort =
            FakeDevicePort(initialBrightness = initialBrightness)
                .stub(
                    PanelActionKey.FULL_REFRESH,
                    ActionResult.Unsupported("Прямое обновление E-Ink не подключено (см. IH-09)")
                )
                .stub(
                    PanelActionKey.SET_LIGHT,
                    ActionResult.Unsupported("Прямая регулировка яркости не подключена (см. IH-10)")
                )
    }
}

internal fun DeviceAction.toKey(): PanelActionKey = when (this) {
    DeviceAction.Home -> PanelActionKey.HOME
    DeviceAction.Back -> PanelActionKey.BACK
    DeviceAction.FullRefresh -> PanelActionKey.FULL_REFRESH
    DeviceAction.LightPanel -> PanelActionKey.LIGHT_PANEL
    DeviceAction.Recents -> PanelActionKey.RECENTS
    is DeviceAction.SetLight -> PanelActionKey.SET_LIGHT
    is DeviceAction.Settings -> when (section) {
        Section.REFRESH -> PanelActionKey.REFRESH_SETTINGS
        Section.WIFI -> PanelActionKey.WIFI_SETTINGS
        Section.WALLPAPER -> PanelActionKey.WALLPAPER_SETTINGS
        else -> PanelActionKey.SYSTEM_SETTINGS
    }
}
