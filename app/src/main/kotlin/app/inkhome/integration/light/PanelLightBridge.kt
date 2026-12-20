package app.inkhome.integration.light

import app.inkhome.feature.panel.PanelController

/**
 * Pure Kotlin one-way bridge synchronizing [LightController] observations and capability
 * flags into [PanelController] without triggering feedback writes.
 *
 * Idempotent on repeated [attach] calls; updates only `SET_LIGHT` and `LIGHT_PANEL`
 * capability keys so Wi-Fi, system settings, and IH-09 refresh flags stay intact.
 */
class PanelLightBridge(
    private val lightController: LightController,
    private val panelController: PanelController
) {
    private var attached = false

    private val listener: (LightState) -> Unit = { state ->
        panelController.syncObservedLight(state.uiLightPercent, state.capabilities.canSwitchOff)
        panelController.updateCapabilities(
            lightController.applyToPanelCapabilities(panelController.state.capabilities)
        )
    }

    val isAttached: Boolean get() = attached

    fun syncNow() {
        listener(lightController.state)
    }

    fun attach() {
        if (attached) return
        attached = true
        panelController.lightStep = { direction, step ->
            lightController.step(direction, step).toActionResult()
        }
        panelController.lightPower = { turnOn ->
            (if (turnOn) lightController.turnOn() else lightController.turnOff()).toActionResult()
        }
        lightController.addListener(listener)
    }

    fun detach() {
        if (!attached) return
        attached = false
        panelController.lightStep = null
        panelController.lightPower = null
        lightController.removeListener(listener)
    }
}
