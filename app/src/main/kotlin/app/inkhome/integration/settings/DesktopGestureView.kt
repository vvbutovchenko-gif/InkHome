package app.inkhome.integration.settings

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout

/**
 * Isolated Android View container attaching [DesktopGestureDetector] exclusively to the
 * InkHome desktop content view.
 *
 * Integration point: wrap `desktop.view` inside `InkHomePanelContainer` in `MainActivity`.
 * - Leaves top/bottom/side edges untouched for MEE OS and Android system gestures.
 * - Never intercepts when the shade is expanded, a dialog/overlay is open, or text input is focused.
 * - Defers swipe-down to [app.inkhome.feature.panel.ShadeGestureDetector] when
 *   [shadeDetectorOwnsSwipeDown] is true and `config.down == InkHomeGestureAction.OPEN_SHADE`.
 * - Never runs outside the InkHome window (does not affect AlReaderX or other apps).
 */
@SuppressLint("ViewConstructor")
class DesktopGestureView(
    context: Context,
    initialConfig: GestureConfig = GestureConfig.DEFAULT,
    shadeDetectorOwnsSwipeDown: Boolean = true,
    private val isShadeExpanded: () -> Boolean = { false },
    private val isOverlayOpen: () -> Boolean = { false },
    private val onAction: (GestureDirection, InkHomeGestureAction) -> Unit
) : FrameLayout(context) {

    val detector: DesktopGestureDetector = DesktopGestureDetector(
        thresholds = GestureThresholds.fromDensity(
            density = context.resources.displayMetrics.density,
            touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        ),
        initialConfig = initialConfig,
        shadeDetectorOwnsSwipeDown = shadeDetectorOwnsSwipeDown
    )

    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID

    fun updateConfig(config: GestureConfig) {
        detector.updateConfig(config)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = ev.getPointerId(0)
                detector.onDown(activePointerId, ev.x, ev.y, buildContext(ev.x, ev.y))
                return false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                detector.onPointerDown()
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val index = ev.findPointerIndex(activePointerId)
                if (index < 0) return false
                val x = ev.getX(index)
                val y = ev.getY(index)
                return when (val outcome = detector.onMove(activePointerId, x, y, buildContext(x, y))) {
                    is DesktopGestureOutcome.Intercept -> true
                    is DesktopGestureOutcome.Triggered -> {
                        onAction(outcome.direction, outcome.action)
                        true
                    }
                    DesktopGestureOutcome.DeferredToShade,
                    DesktopGestureOutcome.Cancelled,
                    DesktopGestureOutcome.None -> false
                }
            }
            MotionEvent.ACTION_UP -> {
                detector.onUp(activePointerId)
                activePointerId = MotionEvent.INVALID_POINTER_ID
                return false
            }
            MotionEvent.ACTION_CANCEL -> {
                detector.onCancel()
                activePointerId = MotionEvent.INVALID_POINTER_ID
                return false
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return detector.config.enabled && !isShadeExpanded() && !isOverlayOpen()
            MotionEvent.ACTION_POINTER_DOWN -> {
                detector.onPointerDown()
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(activePointerId)
                if (index < 0) return false
                val x = event.getX(index)
                val y = event.getY(index)
                return when (val outcome = detector.onMove(activePointerId, x, y, buildContext(x, y))) {
                    is DesktopGestureOutcome.Triggered -> {
                        onAction(outcome.direction, outcome.action)
                        true
                    }
                    is DesktopGestureOutcome.Intercept -> true
                    DesktopGestureOutcome.DeferredToShade,
                    DesktopGestureOutcome.Cancelled,
                    DesktopGestureOutcome.None -> detector.isIntercepting
                }
            }
            MotionEvent.ACTION_UP -> {
                val handled = detector.isIntercepting
                detector.onUp(activePointerId)
                activePointerId = MotionEvent.INVALID_POINTER_ID
                if (handled) performClick()
                return handled
            }
            MotionEvent.ACTION_CANCEL -> {
                detector.onCancel()
                activePointerId = MotionEvent.INVALID_POINTER_ID
                return false
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun buildContext(x: Float, y: Float): GestureContext {
        val focusedInput = findFocus() is EditText || isTouchInsideTextInput(this, x, y)
        return GestureContext(
            viewportWidthPx = width.toFloat(),
            viewportHeightPx = height.toFloat(),
            isShadeExpanded = isShadeExpanded(),
            isDialogOrOverlayOpen = isOverlayOpen(),
            isTextInputActive = focusedInput,
            contentCanScrollUp = canChildScrollVertically(this, -1),
            contentCanScrollDown = canChildScrollVertically(this, 1),
            contentCanScrollLeft = canChildScrollHorizontally(this, -1),
            contentCanScrollRight = canChildScrollHorizontally(this, 1)
        )
    }

    private fun canChildScrollVertically(view: View, direction: Int): Boolean {
        if (view !== this && view.canScrollVertically(direction)) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (canChildScrollVertically(view.getChildAt(i), direction)) return true
            }
        }
        return false
    }

    private fun canChildScrollHorizontally(view: View, direction: Int): Boolean {
        if (view !== this && view.canScrollHorizontally(direction)) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (canChildScrollHorizontally(view.getChildAt(i), direction)) return true
            }
        }
        return false
    }

    private fun isTouchInsideTextInput(view: View, x: Float, y: Float): Boolean {
        if (view.visibility != VISIBLE) return false
        if (view is EditText) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i)
                if (child.visibility != VISIBLE) continue
                val childX = x + view.scrollX - child.left
                val childY = y + view.scrollY - child.top
                if (childX >= 0f && childX <= child.width && childY >= 0f && childY <= child.height) {
                    if (isTouchInsideTextInput(child, childX, childY)) return true
                }
            }
        }
        return false
    }
}
