package app.inkhome.integration.settings

import app.inkhome.feature.panel.InkHomePanelContainer
import app.inkhome.i18n.I18n

enum class GestureDirection(val isHorizontal: Boolean) {
    UP(isHorizontal = false),
    DOWN(isHorizontal = false),
    LEFT(isHorizontal = true),
    RIGHT(isHorizontal = true)
}

/**
 * Actions assignable to in-app InkHome desktop gestures.
 *
 * Side gestures ([SHELF_PREVIOUS_BOOK], [SHELF_NEXT_BOOK]) only move shelf focus
 * and never launch a reader or open a book directly.
 */
enum class InkHomeGestureAction(private val ru: String, private val en: String) {
    NONE("Отключено", "Disabled"),
    OPEN_APPS("Все приложения", "All apps"),
    OPEN_SHADE("Экран (свет и обновление)", "Screen (light & refresh)"),
    SHELF_PREVIOUS_BOOK("Предыдущая книга полки", "Previous shelf book"),
    SHELF_NEXT_BOOK("Следующая книга полки", "Next shelf book"),
    OPEN_LIBRARY("Библиотека", "Library");

    val label: String get() = I18n.tr(ru, en)
}

/**
 * User-configurable desktop gesture assignments for InkHome.
 *
 * Defaults:
 * - UP -> all apps ([InkHomeGestureAction.OPEN_APPS])
 * - DOWN -> existing control shade ([InkHomeGestureAction.OPEN_SHADE])
 * - LEFT -> next shelf book without opening reader ([InkHomeGestureAction.SHELF_NEXT_BOOK])
 * - RIGHT -> previous shelf book without opening reader ([InkHomeGestureAction.SHELF_PREVIOUS_BOOK])
 */
data class GestureConfig(
    val enabled: Boolean = false,
    val up: InkHomeGestureAction = InkHomeGestureAction.OPEN_APPS,
    val down: InkHomeGestureAction = InkHomeGestureAction.OPEN_SHADE,
    val left: InkHomeGestureAction = InkHomeGestureAction.SHELF_NEXT_BOOK,
    val right: InkHomeGestureAction = InkHomeGestureAction.SHELF_PREVIOUS_BOOK
) {
    fun actionFor(direction: GestureDirection): InkHomeGestureAction = when (direction) {
        GestureDirection.UP -> up
        GestureDirection.DOWN -> down
        GestureDirection.LEFT -> left
        GestureDirection.RIGHT -> right
    }

    fun withAction(direction: GestureDirection, action: InkHomeGestureAction): GestureConfig = when (direction) {
        GestureDirection.UP -> copy(up = action)
        GestureDirection.DOWN -> copy(down = action)
        GestureDirection.LEFT -> copy(left = action)
        GestureDirection.RIGHT -> copy(right = action)
    }

    fun encode(): Map<String, Any> = mapOf(
        KEY_ENABLED to enabled,
        KEY_UP to up.name,
        KEY_DOWN to down.name,
        KEY_LEFT to left.name,
        KEY_RIGHT to right.name
    )

    companion object {
        const val KEY_ENABLED: String = "gestures_enabled"
        const val KEY_UP: String = "gesture_up"
        const val KEY_DOWN: String = "gesture_down"
        const val KEY_LEFT: String = "gesture_left"
        const val KEY_RIGHT: String = "gesture_right"

        val DEFAULT: GestureConfig = GestureConfig()

        /**
         * Safely decodes raw preference key-value maps, tolerating null entries,
         * wrong value types, blank strings, and unknown enum names by falling back
         * field-by-field to [DEFAULT].
         */
        fun decode(raw: Map<String, *>): GestureConfig {
            val enabled = when (val value = raw[KEY_ENABLED]) {
                is Boolean -> value
                else -> DEFAULT.enabled
            }
            return GestureConfig(
                enabled = enabled,
                up = parseAction(raw[KEY_UP], DEFAULT.up),
                down = parseAction(raw[KEY_DOWN], DEFAULT.down),
                left = parseAction(raw[KEY_LEFT], DEFAULT.left),
                right = parseAction(raw[KEY_RIGHT], DEFAULT.right)
            )
        }

        private fun parseAction(raw: Any?, fallback: InkHomeGestureAction): InkHomeGestureAction {
            val name = (raw as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return fallback
            return InkHomeGestureAction.entries.firstOrNull { it.name == name } ?: fallback
        }
    }
}

/**
 * Geometry thresholds for [DesktopGestureDetector] in pixels.
 *
 * Top exclusion and trigger distance align with [InkHomePanelContainer] (64 dp / 56 dp),
 * while side (32 dp) and bottom (48 dp) exclusions keep system navigation and MEE OS
 * edge gestures untouched.
 */
data class GestureThresholds(
    val topExclusionPx: Float,
    val bottomExclusionPx: Float,
    val leftExclusionPx: Float,
    val rightExclusionPx: Float,
    val touchSlopPx: Float,
    val triggerDistancePx: Float,
    val dominantAxisRatio: Float = DEFAULT_DOMINANT_AXIS_RATIO
) {
    init {
        require(topExclusionPx >= 0f) { "topExclusionPx must be >= 0" }
        require(bottomExclusionPx >= 0f) { "bottomExclusionPx must be >= 0" }
        require(leftExclusionPx >= 0f) { "leftExclusionPx must be >= 0" }
        require(rightExclusionPx >= 0f) { "rightExclusionPx must be >= 0" }
        require(touchSlopPx >= 0f) { "touchSlopPx must be >= 0" }
        require(triggerDistancePx > 0f) { "triggerDistancePx must be > 0" }
        require(triggerDistancePx >= touchSlopPx) { "triggerDistancePx must be >= touchSlopPx" }
        require(dominantAxisRatio in 0.1f..0.95f) { "dominantAxisRatio must be in 0.1..0.95" }
    }

    fun isInsideSafeStartZone(x: Float, y: Float, viewportWidthPx: Float, viewportHeightPx: Float): Boolean {
        if (viewportWidthPx <= 0f || viewportHeightPx <= 0f) return false
        val minX = leftExclusionPx
        val maxX = viewportWidthPx - rightExclusionPx
        val minY = topExclusionPx
        val maxY = viewportHeightPx - bottomExclusionPx
        if (minX > maxX || minY > maxY) return false
        return x in minX..maxX && y in minY..maxY
    }

    companion object {
        const val TOP_EDGE_EXCLUSION_DP: Float = InkHomePanelContainer.TOP_EDGE_EXCLUSION_DP // 64 dp
        const val BOTTOM_EDGE_EXCLUSION_DP: Float = 48f
        const val SIDE_EDGE_EXCLUSION_DP: Float = 32f
        const val SWIPE_TRIGGER_DP: Float = InkHomePanelContainer.SWIPE_TRIGGER_DP // 56 dp
        const val DEFAULT_DOMINANT_AXIS_RATIO: Float = 0.75f

        fun fromDensity(density: Float, touchSlopPx: Float): GestureThresholds {
            require(density > 0f) { "density must be > 0" }
            val safeSlop = touchSlopPx.coerceAtLeast(0f)
            val trigger = (SWIPE_TRIGGER_DP * density).coerceAtLeast(safeSlop + 1f)
            return GestureThresholds(
                topExclusionPx = TOP_EDGE_EXCLUSION_DP * density,
                bottomExclusionPx = BOTTOM_EDGE_EXCLUSION_DP * density,
                leftExclusionPx = SIDE_EDGE_EXCLUSION_DP * density,
                rightExclusionPx = SIDE_EDGE_EXCLUSION_DP * density,
                touchSlopPx = safeSlop,
                triggerDistancePx = trigger,
                dominantAxisRatio = DEFAULT_DOMINANT_AXIS_RATIO
            )
        }
    }
}

/**
 * Snapshot of the InkHome desktop surface state during a touch gesture.
 */
data class GestureContext(
    val viewportWidthPx: Float,
    val viewportHeightPx: Float,
    val isShadeExpanded: Boolean = false,
    val isDialogOrOverlayOpen: Boolean = false,
    val isTextInputActive: Boolean = false,
    val contentCanScrollUp: Boolean = false,
    val contentCanScrollDown: Boolean = false,
    val contentCanScrollLeft: Boolean = false,
    val contentCanScrollRight: Boolean = false
)

sealed interface DesktopGestureOutcome {
    data object None : DesktopGestureOutcome
    data class Intercept(val direction: GestureDirection) : DesktopGestureOutcome
    data class Triggered(val direction: GestureDirection, val action: InkHomeGestureAction) : DesktopGestureOutcome
    data object DeferredToShade : DesktopGestureOutcome
    data object Cancelled : DesktopGestureOutcome
}

/**
 * Pure helper for side-swipe book focus navigation on the shelf without opening a book.
 */
object ShelfFocusNavigator {
    fun step(currentIndex: Int, itemCount: Int, action: InkHomeGestureAction): Int {
        if (itemCount <= 0) return -1
        val safeCurrent = currentIndex.coerceIn(0, itemCount - 1)
        return when (action) {
            InkHomeGestureAction.SHELF_NEXT_BOOK -> (safeCurrent + 1).coerceAtMost(itemCount - 1)
            InkHomeGestureAction.SHELF_PREVIOUS_BOOK -> (safeCurrent - 1).coerceAtLeast(0)
            else -> safeCurrent
        }
    }
}
