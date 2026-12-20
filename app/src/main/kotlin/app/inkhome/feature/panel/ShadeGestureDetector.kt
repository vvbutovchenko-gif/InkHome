package app.inkhome.feature.panel

import kotlin.math.abs

enum class ShadeGestureOutcome {
    NONE,
    INTERCEPT,
    EXPAND_SHADE,
    COLLAPSE_SHADE
}

/**
 * Pure Kotlin gesture detector for opening the shade by swiping down from the middle
 * of the desktop without ever intercepting gestures starting in the top edge zone.
 */
class ShadeGestureDetector(
    private val topExclusionZonePx: Float,
    private val touchSlopPx: Float,
    private val triggerDistancePx: Float,
    private val maxHorizontalRatio: Float = 0.75f
) {
    init {
        require(topExclusionZonePx >= 0f) { "topExclusionZonePx must be >= 0" }
        require(touchSlopPx >= 0f) { "touchSlopPx must be >= 0" }
        require(triggerDistancePx > 0f) { "triggerDistancePx must be > 0" }
    }

    private var active = false
    private var ignored = false
    private var intercepting = false
    private var startX = 0f
    private var startY = 0f

    val isIntercepting: Boolean get() = intercepting

    fun onDown(
        x: Float,
        y: Float,
        isShadeExpanded: Boolean,
        contentCanScrollUp: Boolean = false,
        shadeCanScrollDown: Boolean = false
    ) {
        startX = x
        startY = y
        intercepting = false
        if (!isShadeExpanded && (y < topExclusionZonePx || contentCanScrollUp)) {
            active = false
            ignored = true
        } else if (isShadeExpanded && shadeCanScrollDown) {
            active = false
            ignored = true
        } else {
            active = true
            ignored = false
        }
    }

    fun onMove(x: Float, y: Float, isShadeExpanded: Boolean): ShadeGestureOutcome {
        if (!active || ignored) return ShadeGestureOutcome.NONE
        val dx = x - startX
        val dy = y - startY
        val absDx = abs(dx)
        val absDy = abs(dy)

        if (!isShadeExpanded) {
            if (dy < 0f) {
                ignored = true
                return ShadeGestureOutcome.NONE
            }
            if (absDx > touchSlopPx && absDx > absDy * maxHorizontalRatio && !intercepting) {
                ignored = true
                return ShadeGestureOutcome.NONE
            }
            if (dy >= triggerDistancePx && absDx <= dy * maxHorizontalRatio) {
                reset()
                return ShadeGestureOutcome.EXPAND_SHADE
            }
            if (!intercepting && dy >= touchSlopPx && absDx <= dy * maxHorizontalRatio) {
                intercepting = true
                return ShadeGestureOutcome.INTERCEPT
            }
        } else {
            val upward = -dy
            if (upward < 0f) return ShadeGestureOutcome.NONE
            if (absDx > touchSlopPx && absDx > absDy * maxHorizontalRatio && !intercepting) {
                ignored = true
                return ShadeGestureOutcome.NONE
            }
            if (upward >= triggerDistancePx && absDx <= upward * maxHorizontalRatio) {
                reset()
                return ShadeGestureOutcome.COLLAPSE_SHADE
            }
            if (!intercepting && upward >= touchSlopPx && absDx <= upward * maxHorizontalRatio) {
                intercepting = true
                return ShadeGestureOutcome.INTERCEPT
            }
        }
        return ShadeGestureOutcome.NONE
    }

    fun onUpOrCancel() {
        reset()
    }

    private fun reset() {
        active = false
        ignored = false
        intercepting = false
    }
}
