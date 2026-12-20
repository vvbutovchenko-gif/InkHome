package app.inkhome.feature.panel

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import app.inkhome.contracts.DevicePort
import app.inkhome.integration.settings.*

/**
 * Standalone plug-and-play container for InkHome's top panel and expandable control shade.
 *
 * Integration:
 * - Wrap the desktop content view via [InkHomePanelContainer.wrap] or [setDesktopContent].
 * - Forward Activity Back presses to [handleBackPress].
 * - By default uses [TopBarMode.NATIVE_SYSTEM_BAR] so Meebook's stock system bar is not duplicated.
 * - Swiping down from the middle of the desktop opens the shade while leaving the top edge
 *   untouched for the system panel.
 * - No animations, no background services, no polling, and zero updates while the screen is off.
 */
@SuppressLint("ViewConstructor")
class InkHomePanelContainer(
    context: Context,
    val controller: PanelController
) : FrameLayout(context) {

    val topBarView: TopPanelBarView = TopPanelBarView(context, controller)
    val shadeView: ControlShadeView = ControlShadeView(context, controller)

    private val contentHost = FrameLayout(context)
    private val gestureDetector = ShadeGestureDetector(
        topExclusionZonePx = context.dpF(TOP_EDGE_EXCLUSION_DP),
        touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat(),
        triggerDistancePx = context.dpF(SWIPE_TRIGGER_DP)
    )

    private var statusReceiverRegistered = false
    private var screenReceiverRegistered = false
    internal var onDisplayEvent: ((String?) -> Unit)? = null

    private val stateListener: (PanelState) -> Unit = { state ->
        if (state.isScreenVisible && state.showsStatus) registerStatusReceiver()
        else unregisterStatusReceiver()
        topBarView.render(state)
        shadeView.render(state)
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            // expand() / onScreenVisible() already read the current battery.
            // Still handle all subsequent changes, including ones just after opening.
            if (intent?.action == Intent.ACTION_BATTERY_CHANGED && isInitialStickyBroadcast) return
            controller.refreshStatus()
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            onDisplayEvent?.invoke(intent?.action)
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    unregisterStatusReceiver()
                    controller.onScreenHidden()
                }
                Intent.ACTION_SCREEN_ON -> {
                    if (isAttachedToWindow) updateVisibility(windowVisibility)
                }
            }
        }
    }

    init {
        setBackgroundColor(PanelColors.WHITE)

        val baseColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        baseColumn.addView(
            topBarView,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
        baseColumn.addView(
            contentHost,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
        )

        addView(baseColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(shadeView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun setDesktopContent(view: View) {
        contentHost.removeAllViews()
        contentHost.addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun handleBackPress(): Boolean = controller.handleBackPress()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        controller.addListener(stateListener)
        registerScreenReceiver()
        updateVisibility(windowVisibility)
    }

    override fun onDetachedFromWindow() {
        unregisterStatusReceiver()
        unregisterScreenReceiver()
        controller.onScreenHidden()
        controller.removeListener(stateListener)
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (!isAttachedToWindow) return
        updateVisibility(visibility)
    }

    private fun updateVisibility(visibility: Int) {
        if (visibility == VISIBLE && context.getSystemService(PowerManager::class.java).isInteractive) {
            if (!controller.state.isScreenVisible) controller.onScreenVisible()
        } else controller.onScreenHidden()
    }

    private val thresholds = GestureThresholds.fromDensity(
        resources.displayMetrics.density, ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    )
    private val desktopDetector = DesktopGestureDetector(thresholds, GestureConfig(
        up = InkHomeGestureAction.NONE, left = InkHomeGestureAction.NONE, right = InkHomeGestureAction.NONE
    ))
    private val gestures = DesktopGestureCoordinator(gestureDetector, desktopDetector, thresholds)
    private var gestureStart: GestureContext? = null
    private var claimed = false
    internal var onDesktopGesture: ((InkHomeGestureAction) -> Unit)? = null

    internal fun configureGestures(config: GestureConfig) {
        gestures.onUpOrCancel()
        desktopDetector.updateConfig(config)
    }

    // One owner for both the shade and desktop. Snapshot scroll limits before
    // a child starts scrolling, so reaching a boundary cannot trigger a second action.
    private fun track(event: MotionEvent): Boolean {
        val state = controller.state
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                claimed = false
                val start = GestureContext(
                    width.toFloat(), height.toFloat(), isShadeExpanded = state.isExpanded,
                    isDialogOrOverlayOpen = state.isCustomIntervalDialogOpen,
                    isTextInputActive = findFocus() is android.widget.EditText,
                    contentCanScrollUp = !state.isExpanded && canViewScroll(contentHost, -1),
                    contentCanScrollDown = !state.isExpanded && canViewScroll(contentHost, 1)
                )
                gestureStart = start
                gestures.onDown(event.getPointerId(0), event.x, event.y, start,
                    state.isExpanded && shadeView.canScrollContentDown())
            }
            MotionEvent.ACTION_POINTER_DOWN -> gestures.onPointerDown()
            MotionEvent.ACTION_MOVE -> {
                val start = gestureStart ?: return claimed
                if (start.isShadeExpanded != state.isExpanded || state.isCustomIntervalDialogOpen ||
                    event.pointerCount != 1) {
                    gestures.onUpOrCancel()
                    return claimed
                }
                val result = gestures.onMove(event.getPointerId(0), event.x, event.y, start)
                if (result != CoordinatedGestureOutcome.None) claimed = true
                when (result) {
                    CoordinatedGestureOutcome.ExpandShade -> controller.expand()
                    CoordinatedGestureOutcome.CollapseShade -> controller.collapse()
                    is CoordinatedGestureOutcome.DesktopAction -> onDesktopGesture?.invoke(result.action)
                    else -> Unit
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                gestureStart = null
                gestures.onUpOrCancel()
            }
        }
        return claimed
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = track(ev)

    // Swipe surface only. Child buttons own clicks and expose all actions to accessibility.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_DOWN) track(event)
        return true
    }

    private fun canViewScroll(view: View, direction: Int): Boolean {
        if (view.canScrollVertically(direction)) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (canViewScroll(view.getChildAt(i), direction)) return true
            }
        }
        return false
    }

    private fun registerStatusReceiver() {
        if (statusReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }
        registerLocalReceiver(statusReceiver, filter)
        statusReceiverRegistered = true
    }

    private fun unregisterStatusReceiver() {
        if (!statusReceiverRegistered) return
        try {
            context.unregisterReceiver(statusReceiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered.
        }
        statusReceiverRegistered = false
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        registerLocalReceiver(screenReceiver, filter)
        screenReceiverRegistered = true
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        try {
            context.unregisterReceiver(screenReceiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered.
        }
        screenReceiverRegistered = false
    }

    private fun registerLocalReceiver(receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
    }

    companion object {
        const val TOP_EDGE_EXCLUSION_DP: Float = 64f
        const val SWIPE_TRIGGER_DP: Float = 56f

        fun wrap(
            context: Context,
            desktopContent: View,
            devicePort: DevicePort,
            config: PanelConfig = PanelConfig(),
            statusProvider: PanelStatusProvider = AndroidPanelStatusProvider(context),
            intervalStore: RefreshIntervalStore = SharedPrefsRefreshIntervalStore(context),
            onRefreshIntervalChanged: ((RefreshInterval) -> Unit)? = null,
            onFullRefreshConfirmed: (() -> Unit)? = null
        ): InkHomePanelContainer {
            val controller = PanelController(
                devicePort = devicePort,
                statusProvider = statusProvider,
                config = config,
                intervalStore = intervalStore,
                onRefreshIntervalChanged = onRefreshIntervalChanged,
                onFullRefreshConfirmed = onFullRefreshConfirmed
            )
            return InkHomePanelContainer(context, controller).apply {
                setDesktopContent(desktopContent)
            }
        }
    }
}

class SharedPrefsRefreshIntervalStore(context: Context) : RefreshIntervalStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun loadInterval(): RefreshInterval? {
        if (!prefs.contains(KEY_MODE)) return null
        return when (prefs.getString(KEY_MODE, null)) {
            MODE_OFF -> RefreshInterval.Off
            MODE_EVERY -> {
                val value = prefs.getInt(KEY_VALUE, RefreshInterval.DEFAULT_INTERVAL)
                if (value >= 1) RefreshInterval.Every(value) else null
            }
            else -> null
        }
    }

    override fun loadLastCustom(): Int? {
        val value = prefs.getInt(KEY_LAST_CUSTOM, -1)
        return value.takeIf { it >= 1 }
    }

    override fun save(interval: RefreshInterval, lastCustom: Int) {
        prefs.edit().apply {
            when (interval) {
                RefreshInterval.Off -> {
                    putString(KEY_MODE, MODE_OFF)
                    remove(KEY_VALUE)
                }
                is RefreshInterval.Every -> {
                    putString(KEY_MODE, MODE_EVERY)
                    putInt(KEY_VALUE, interval.transitions)
                }
            }
            if (lastCustom >= 1) {
                putInt(KEY_LAST_CUSTOM, lastCustom)
            }
        }.apply()
    }

    companion object {
        private const val PREFS_NAME = "inkhome_panel_prefs"
        private const val KEY_MODE = "refresh_mode"
        private const val KEY_VALUE = "refresh_value"
        private const val KEY_LAST_CUSTOM = "refresh_last_custom"
        private const val MODE_OFF = "off"
        private const val MODE_EVERY = "every"
    }
}
