package app.inkhome.integration.light

import app.inkhome.feature.panel.PanelController
import app.inkhome.feature.panel.PanelState

/** Reuse the panel's screen on/off events. No second receiver, timer or background service. */
class LightWindow(private val panel: PanelController, createController: () -> LightController) {
    private val controller = lazy(createController)
    private val bridge by lazy { PanelLightBridge(controller.value, panel) }
    private var resumed = false
    private var active = false
    private var destroyed = false
    private val listener: (PanelState) -> Unit = { reconcile() }

    fun resume(@Suppress("UNUSED_PARAMETER") hasFocus: Boolean) {
        if (destroyed) return
        if (!resumed) {
            resumed = true
            panel.addListener(listener)
        } else reconcile()
    }

    fun focus(@Suppress("UNUSED_PARAMETER") hasFocus: Boolean) {
        reconcile()
    }

    private fun reconcile() {
        // Keep read-only system brightness observation alive while the shade is visibly open
        // even if a floating MEE OS lamp popup temporarily takes window focus.
        val wanted = resumed && panel.state.isScreenVisible && panel.state.isExpanded
        if (active == wanted) return
        active = wanted // Bridge updates can synchronously re-enter the panel listener.
        if (wanted) {
            controller.value.onScreenVisible()
            bridge.attach()
        } else {
            bridge.detach()
            controller.value.onScreenHidden()
        }
    }

    fun pause() {
        resumed = false
        panel.removeListener(listener)
        reconcile()
    }

    fun destroy() {
        destroyed = true
        pause()
        if (controller.isInitialized()) controller.value.dispose()
    }
}
