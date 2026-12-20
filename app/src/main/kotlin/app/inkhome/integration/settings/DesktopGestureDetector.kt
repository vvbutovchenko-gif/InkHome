package app.inkhome.integration.settings

import app.inkhome.feature.panel.ShadeGestureDetector
import app.inkhome.feature.panel.ShadeGestureOutcome
import kotlin.math.abs

/**
 * Pure Kotlin 4-direction gesture recognizer restricted strictly to the InkHome desktop surface.
 *
 * Guarantees:
 * - Ignores touches starting in top/bottom/left/right system edge exclusion zones.
 * - Ignores touches when gestures are disabled, shade is expanded, a dialog/overlay is open,
 *   or text input is active.
 * - Yields to scrollable content along the corresponding scroll axis.
 * - Cancels immediately on multitouch (`onPointerDown`) or system cancel (`onCancel`).
 * - Fires at most once per gesture sequence.
 * - When [shadeDetectorOwnsSwipeDown] is true and `config.down == OPEN_SHADE`, defers downward
 *   swipes to [ShadeGestureDetector] so the shade never opens twice for one gesture.
 */
class DesktopGestureDetector(
    private val thresholds: GestureThresholds,
    initialConfig: GestureConfig = GestureConfig.DEFAULT,
    private val shadeDetectorOwnsSwipeDown: Boolean = true
) {
    var config: GestureConfig = initialConfig
        private set

    private var active: Boolean = false
    private var ignored: Boolean = false
    private var intercepting: Boolean = false
    private var triggeredThisGesture: Boolean = false
    private var activePointerId: Int = INVALID_POINTER_ID
    private var startX: Float = 0f
    private var startY: Float = 0f
    private var lockedDirection: GestureDirection? = null

    val isIntercepting: Boolean get() = intercepting

    fun updateConfig(next: GestureConfig) {
        config = next
        if (!next.enabled) {
            reset()
        }
    }

    fun onDown(pointerId: Int, x: Float, y: Float, context: GestureContext) {
        reset()
        activePointerId = pointerId
        startX = x
        startY = y

        if (!config.enabled ||
            context.isShadeExpanded ||
            context.isDialogOrOverlayOpen ||
            context.isTextInputActive ||
            !thresholds.isInsideSafeStartZone(x, y, context.viewportWidthPx, context.viewportHeightPx)
        ) {
            active = false
            ignored = true
            return
        }

        active = true
        ignored = false
    }

    /**
     * Any secondary pointer cancels the in-progress single-finger gesture immediately.
     */
    fun onPointerDown(): DesktopGestureOutcome {
        val wasTracking = active || intercepting
        active = false
        ignored = true
        intercepting = false
        lockedDirection = null
        return if (wasTracking) DesktopGestureOutcome.Cancelled else DesktopGestureOutcome.None
    }

    fun onMove(pointerId: Int, x: Float, y: Float, context: GestureContext): DesktopGestureOutcome {
        if (!active || ignored || triggeredThisGesture || pointerId != activePointerId) {
            return DesktopGestureOutcome.None
        }
        if (!config.enabled ||
            context.isShadeExpanded ||
            context.isDialogOrOverlayOpen ||
            context.isTextInputActive
        ) {
            ignored = true
            active = false
            intercepting = false
            lockedDirection = null
            return DesktopGestureOutcome.Cancelled
        }

        val dx = x - startX
        val dy = y - startY
        val absDx = abs(dx)
        val absDy = abs(dy)

        if (maxOf(absDx, absDy) < thresholds.touchSlopPx) {
            return DesktopGestureOutcome.None
        }

        val direction = resolveDirection(dx, dy, absDx, absDy)
        if (direction == null) {
            if (!intercepting) {
                ignored = true
                active = false
            }
            return DesktopGestureOutcome.None
        }

        val locked = lockedDirection
        if (locked != null && direction != locked) {
            // Reversal after locking a direction cancels without triggering an unintended action.
            ignored = true
            active = false
            intercepting = false
            lockedDirection = null
            return DesktopGestureOutcome.Cancelled
        }

        val action = config.actionFor(direction)
        if (action == InkHomeGestureAction.NONE) {
            ignored = true
            active = false
            return DesktopGestureOutcome.None
        }

        if (direction == GestureDirection.DOWN &&
            action == InkHomeGestureAction.OPEN_SHADE &&
            shadeDetectorOwnsSwipeDown
        ) {
            ignored = true
            active = false
            return DesktopGestureOutcome.DeferredToShade
        }

        if (isBlockedByScroll(direction, context)) {
            ignored = true
            active = false
            return DesktopGestureOutcome.None
        }

        val primaryDistance = if (direction.isHorizontal) absDx else absDy
        val secondaryDistance = if (direction.isHorizontal) absDy else absDx
        if (primaryDistance >= thresholds.triggerDistancePx &&
            secondaryDistance <= primaryDistance * thresholds.dominantAxisRatio
        ) {
            triggeredThisGesture = true
            active = false
            intercepting = false
            lockedDirection = null
            return DesktopGestureOutcome.Triggered(direction, action)
        }

        if (!intercepting) {
            intercepting = true
            lockedDirection = direction
            return DesktopGestureOutcome.Intercept(direction)
        }

        return DesktopGestureOutcome.None
    }

    fun onUp(pointerId: Int): DesktopGestureOutcome {
        if (pointerId == activePointerId || !active) {
            reset()
        }
        return DesktopGestureOutcome.None
    }

    fun onCancel(): DesktopGestureOutcome {
        val wasTracking = active || intercepting
        reset()
        return if (wasTracking) DesktopGestureOutcome.Cancelled else DesktopGestureOutcome.None
    }

    private fun resolveDirection(dx: Float, dy: Float, absDx: Float, absDy: Float): GestureDirection? {
        val horizontalDominant = absDx >= thresholds.touchSlopPx &&
            absDy <= absDx * thresholds.dominantAxisRatio
        val verticalDominant = absDy >= thresholds.touchSlopPx &&
            absDx <= absDy * thresholds.dominantAxisRatio
        return when {
            horizontalDominant && !verticalDominant ->
                if (dx > 0f) GestureDirection.RIGHT else GestureDirection.LEFT
            verticalDominant && !horizontalDominant ->
                if (dy > 0f) GestureDirection.DOWN else GestureDirection.UP
            else -> null
        }
    }

    private fun isBlockedByScroll(direction: GestureDirection, context: GestureContext): Boolean = when (direction) {
        GestureDirection.DOWN -> context.contentCanScrollUp
        GestureDirection.UP -> context.contentCanScrollDown
        GestureDirection.RIGHT -> context.contentCanScrollLeft
        GestureDirection.LEFT -> context.contentCanScrollRight
    }

    private fun reset() {
        active = false
        ignored = false
        intercepting = false
        triggeredThisGesture = false
        activePointerId = INVALID_POINTER_ID
        lockedDirection = null
    }

    companion object {
        private const val INVALID_POINTER_ID: Int = -1
    }
}

sealed interface CoordinatedGestureOutcome {
    data object None : CoordinatedGestureOutcome
    data object Intercept : CoordinatedGestureOutcome
    data object ExpandShade : CoordinatedGestureOutcome
    data object CollapseShade : CoordinatedGestureOutcome
    data class DesktopAction(val direction: GestureDirection, val action: InkHomeGestureAction) :
        CoordinatedGestureOutcome
}

/**
 * Pure Kotlin arbiter coordinating [ShadeGestureDetector] (from `feature/panel`) and
 * [DesktopGestureDetector] (IH-11) so they never double-fire on swipe-down, respect
 * expanded-shade priority, and honor gesture disable/reassignment settings.
 */
class DesktopGestureCoordinator(
    private val shadeDetector: ShadeGestureDetector,
    private val desktopDetector: DesktopGestureDetector,
    private val thresholds: GestureThresholds
) {
    private var activePointerId: Int = -1
    private var cancelled: Boolean = false
    private var triggered: Boolean = false
    private var shadeArmedForCurrentGesture: Boolean = false

    fun onDown(
        pointerId: Int,
        x: Float,
        y: Float,
        context: GestureContext,
        shadeCanScrollDown: Boolean = false
    ) {
        activePointerId = pointerId
        cancelled = false
        triggered = false
        shadeArmedForCurrentGesture = false

        if (context.isDialogOrOverlayOpen || context.isTextInputActive) {
            cancelled = true
            shadeDetector.onUpOrCancel()
            desktopDetector.onCancel()
            return
        }

        if (context.isShadeExpanded) {
            shadeArmedForCurrentGesture = true
            shadeDetector.onDown(
                x = x,
                y = y,
                isShadeExpanded = true,
                contentCanScrollUp = false,
                shadeCanScrollDown = shadeCanScrollDown
            )
            desktopDetector.onCancel()
            return
        }

        desktopDetector.onDown(pointerId, x, y, context)

        val config = desktopDetector.config
        val inSafeZone = thresholds.isInsideSafeStartZone(
            x = x,
            y = y,
            viewportWidthPx = context.viewportWidthPx,
            viewportHeightPx = context.viewportHeightPx
        )
        if (config.enabled && config.down == InkHomeGestureAction.OPEN_SHADE && inSafeZone) {
            shadeArmedForCurrentGesture = true
            shadeDetector.onDown(
                x = x,
                y = y,
                isShadeExpanded = false,
                contentCanScrollUp = context.contentCanScrollUp,
                shadeCanScrollDown = false
            )
        } else {
            shadeDetector.onUpOrCancel()
        }
    }

    fun onPointerDown(): CoordinatedGestureOutcome {
        cancelled = true
        shadeArmedForCurrentGesture = false
        shadeDetector.onUpOrCancel()
        desktopDetector.onPointerDown()
        return CoordinatedGestureOutcome.None
    }

    fun onMove(pointerId: Int, x: Float, y: Float, context: GestureContext): CoordinatedGestureOutcome {
        if (cancelled || triggered || pointerId != activePointerId) {
            return CoordinatedGestureOutcome.None
        }
        if (context.isDialogOrOverlayOpen || context.isTextInputActive) {
            cancelled = true
            shadeDetector.onUpOrCancel()
            desktopDetector.onCancel()
            return CoordinatedGestureOutcome.None
        }

        if (context.isShadeExpanded) {
            if (!shadeArmedForCurrentGesture) return CoordinatedGestureOutcome.None
            return when (shadeDetector.onMove(x, y, isShadeExpanded = true)) {
                ShadeGestureOutcome.COLLAPSE_SHADE -> {
                    triggered = true
                    CoordinatedGestureOutcome.CollapseShade
                }
                ShadeGestureOutcome.INTERCEPT -> CoordinatedGestureOutcome.Intercept
                ShadeGestureOutcome.EXPAND_SHADE,
                ShadeGestureOutcome.NONE -> CoordinatedGestureOutcome.None
            }
        }

        if (shadeArmedForCurrentGesture) {
            when (shadeDetector.onMove(x, y, isShadeExpanded = false)) {
                ShadeGestureOutcome.EXPAND_SHADE -> {
                    triggered = true
                    desktopDetector.onCancel()
                    return CoordinatedGestureOutcome.ExpandShade
                }
                ShadeGestureOutcome.INTERCEPT -> {
                    desktopDetector.onCancel()
                    return CoordinatedGestureOutcome.Intercept
                }
                ShadeGestureOutcome.COLLAPSE_SHADE,
                ShadeGestureOutcome.NONE -> Unit
            }
        }

        return when (val outcome = desktopDetector.onMove(pointerId, x, y, context)) {
            is DesktopGestureOutcome.Triggered -> {
                triggered = true
                shadeArmedForCurrentGesture = false
                shadeDetector.onUpOrCancel()
                CoordinatedGestureOutcome.DesktopAction(outcome.direction, outcome.action)
            }
            is DesktopGestureOutcome.Intercept -> {
                shadeArmedForCurrentGesture = false
                shadeDetector.onUpOrCancel()
                CoordinatedGestureOutcome.Intercept
            }
            DesktopGestureOutcome.DeferredToShade,
            DesktopGestureOutcome.Cancelled,
            DesktopGestureOutcome.None -> CoordinatedGestureOutcome.None
        }
    }

    fun onUpOrCancel() {
        activePointerId = -1
        cancelled = false
        triggered = false
        shadeArmedForCurrentGesture = false
        shadeDetector.onUpOrCancel()
        desktopDetector.onCancel()
    }
}
