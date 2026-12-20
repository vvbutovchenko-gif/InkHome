package app.inkhome.feature.panel

import org.junit.Assert.*
import org.junit.Test

class ShadeGestureDetectorTest {

    private fun detector() = ShadeGestureDetector(
        topExclusionZonePx = 128f,
        touchSlopPx = 16f,
        triggerDistancePx = 112f
    )

    @Test
    fun swipeFromTopEdgeIsNeverIntercepted() {
        val gesture = detector()
        gesture.onDown(x = 500f, y = 40f, isShadeExpanded = false)
        assertEquals(ShadeGestureOutcome.NONE, gesture.onMove(x = 500f, y = 100f, isShadeExpanded = false))
        assertEquals(ShadeGestureOutcome.NONE, gesture.onMove(x = 500f, y = 300f, isShadeExpanded = false))
        assertFalse(gesture.isIntercepting)
    }

    @Test
    fun swipeDownFromMiddleExpandsShade() {
        val gesture = detector()
        gesture.onDown(x = 500f, y = 300f, isShadeExpanded = false)
        assertEquals(ShadeGestureOutcome.INTERCEPT, gesture.onMove(x = 500f, y = 324f, isShadeExpanded = false))
        assertTrue(gesture.isIntercepting)
        assertEquals(ShadeGestureOutcome.EXPAND_SHADE, gesture.onMove(x = 505f, y = 420f, isShadeExpanded = false))
        assertFalse(gesture.isIntercepting)
    }

    @Test
    fun swipeDownIsIgnoredWhenDesktopContentCanScrollUp() {
        val gesture = detector()
        gesture.onDown(x = 500f, y = 300f, isShadeExpanded = false, contentCanScrollUp = true)
        assertEquals(ShadeGestureOutcome.NONE, gesture.onMove(x = 500f, y = 480f, isShadeExpanded = false))
        assertFalse(gesture.isIntercepting)
    }

    @Test
    fun horizontalSwipeIsNotInterceptedAsShadeGesture() {
        val gesture = detector()
        gesture.onDown(x = 300f, y = 400f, isShadeExpanded = false)
        assertEquals(ShadeGestureOutcome.NONE, gesture.onMove(x = 420f, y = 420f, isShadeExpanded = false))
        assertEquals(ShadeGestureOutcome.NONE, gesture.onMove(x = 450f, y = 550f, isShadeExpanded = false))
        assertFalse(gesture.isIntercepting)
    }

    @Test
    fun swipeUpWhenExpandedCollapsesShadeUnlessShadeCanScrollDown() {
        val gesture = detector()
        gesture.onDown(x = 500f, y = 800f, isShadeExpanded = true, shadeCanScrollDown = true)
        assertEquals(ShadeGestureOutcome.NONE, gesture.onMove(x = 500f, y = 600f, isShadeExpanded = true))

        gesture.onDown(x = 500f, y = 800f, isShadeExpanded = true, shadeCanScrollDown = false)
        assertEquals(ShadeGestureOutcome.INTERCEPT, gesture.onMove(x = 500f, y = 770f, isShadeExpanded = true))
        assertEquals(ShadeGestureOutcome.COLLAPSE_SHADE, gesture.onMove(x = 500f, y = 670f, isShadeExpanded = true))
    }
}
