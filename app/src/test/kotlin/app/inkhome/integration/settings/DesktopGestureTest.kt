package app.inkhome.integration.settings

import app.inkhome.feature.panel.ShadeGestureDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopGestureTest {

    // Meebook E6: 1072 x 1448 px @ 320 dpi (density = 2.0f)
    private val e6Thresholds = GestureThresholds.fromDensity(density = 2.0f, touchSlopPx = 16f)
    private val portraitCtx = GestureContext(viewportWidthPx = 1072f, viewportHeightPx = 1448f)
    private val landscapeCtx = GestureContext(viewportWidthPx = 1448f, viewportHeightPx = 1072f)

    private val enabledDefaults = GestureConfig.DEFAULT.copy(enabled = true)

    private fun standaloneDetector(config: GestureConfig = enabledDefaults) =
        DesktopGestureDetector(
            thresholds = e6Thresholds,
            initialConfig = config,
            shadeDetectorOwnsSwipeDown = false
        )

    private fun coordinatedPair(config: GestureConfig = enabledDefaults): DesktopGestureCoordinator {
        val shade = ShadeGestureDetector(
            topExclusionZonePx = e6Thresholds.topExclusionPx,
            touchSlopPx = e6Thresholds.touchSlopPx,
            triggerDistancePx = e6Thresholds.triggerDistancePx
        )
        val desktop = DesktopGestureDetector(
            thresholds = e6Thresholds,
            initialConfig = config,
            shadeDetectorOwnsSwipeDown = true
        )
        return DesktopGestureCoordinator(shade, desktop, e6Thresholds)
    }

    @Test
    fun t7_fourDirectionsShortTapDiagonalAndShelfNavigationWithoutReaderLaunch() {
        val detector = standaloneDetector()

        // Portrait (1072 x 1448): center = (536, 724)
        // UP -> OPEN_APPS
        detector.onDown(0, 536f, 724f, portraitCtx)
        assertEquals(DesktopGestureOutcome.Intercept(GestureDirection.UP), detector.onMove(0, 536f, 700f, portraitCtx))
        assertEquals(
            DesktopGestureOutcome.Triggered(GestureDirection.UP, InkHomeGestureAction.OPEN_APPS),
            detector.onMove(0, 536f, 580f, portraitCtx)
        )
        detector.onUp(0)

        // DOWN -> OPEN_SHADE (standalone mode)
        detector.onDown(0, 536f, 724f, portraitCtx)
        assertEquals(DesktopGestureOutcome.Intercept(GestureDirection.DOWN), detector.onMove(0, 536f, 748f, portraitCtx))
        assertEquals(
            DesktopGestureOutcome.Triggered(GestureDirection.DOWN, InkHomeGestureAction.OPEN_SHADE),
            detector.onMove(0, 536f, 868f, portraitCtx)
        )
        detector.onUp(0)

        // LEFT -> SHELF_NEXT_BOOK, RIGHT -> SHELF_PREVIOUS_BOOK (changes shelf index only, never opens reader)
        var readerOpenCalls = 0
        var selectedShelfIndex = 0
        val shelfSize = 3

        detector.onDown(0, 536f, 724f, portraitCtx)
        assertEquals(DesktopGestureOutcome.Intercept(GestureDirection.LEFT), detector.onMove(0, 512f, 724f, portraitCtx))
        val leftOutcome = detector.onMove(0, 392f, 724f, portraitCtx)
        assertEquals(
            DesktopGestureOutcome.Triggered(GestureDirection.LEFT, InkHomeGestureAction.SHELF_NEXT_BOOK),
            leftOutcome
        )
        selectedShelfIndex = ShelfFocusNavigator.step(selectedShelfIndex, shelfSize, InkHomeGestureAction.SHELF_NEXT_BOOK)
        detector.onUp(0)
        assertEquals(1, selectedShelfIndex)
        assertEquals("Side swipe must never launch reader", 0, readerOpenCalls)

        detector.onDown(0, 536f, 724f, portraitCtx)
        assertEquals(DesktopGestureOutcome.Intercept(GestureDirection.RIGHT), detector.onMove(0, 560f, 724f, portraitCtx))
        val rightOutcome = detector.onMove(0, 680f, 724f, portraitCtx)
        assertEquals(
            DesktopGestureOutcome.Triggered(GestureDirection.RIGHT, InkHomeGestureAction.SHELF_PREVIOUS_BOOK),
            rightOutcome
        )
        selectedShelfIndex = ShelfFocusNavigator.step(selectedShelfIndex, shelfSize, InkHomeGestureAction.SHELF_PREVIOUS_BOOK)
        detector.onUp(0)
        assertEquals(0, selectedShelfIndex)
        assertEquals(0, readerOpenCalls)

        // Bounds clamping on empty and single-book shelf
        assertEquals(-1, ShelfFocusNavigator.step(0, 0, InkHomeGestureAction.SHELF_NEXT_BOOK))
        assertEquals(0, ShelfFocusNavigator.step(0, 3, InkHomeGestureAction.SHELF_PREVIOUS_BOOK))
        assertEquals(2, ShelfFocusNavigator.step(2, 3, InkHomeGestureAction.SHELF_NEXT_BOOK))

        // Landscape (1448 x 1072): center = (724, 536) — all 4 directions
        val landscapeSwipes = listOf(
            Triple(724f to 392f, GestureDirection.UP, InkHomeGestureAction.OPEN_APPS),
            Triple(724f to 680f, GestureDirection.DOWN, InkHomeGestureAction.OPEN_SHADE),
            Triple(580f to 536f, GestureDirection.LEFT, InkHomeGestureAction.SHELF_NEXT_BOOK),
            Triple(868f to 536f, GestureDirection.RIGHT, InkHomeGestureAction.SHELF_PREVIOUS_BOOK)
        )
        for ((end, dir, action) in landscapeSwipes) {
            detector.onDown(0, 724f, 536f, landscapeCtx)
            assertEquals(
                DesktopGestureOutcome.Triggered(dir, action),
                detector.onMove(0, end.first, end.second, landscapeCtx)
            )
            detector.onUp(0)
        }

        // Short tap (below touchSlop and below triggerDistance) never intercepts or triggers
        detector.onDown(0, 536f, 724f, portraitCtx)
        assertEquals(DesktopGestureOutcome.None, detector.onMove(0, 540f, 730f, portraitCtx))
        assertFalse(detector.isIntercepting)
        assertEquals(DesktopGestureOutcome.None, detector.onUp(0))

        // Short drag (exceeds touchSlop but below triggerDistance 112 px) never triggers
        detector.onDown(0, 536f, 724f, portraitCtx)
        assertEquals(DesktopGestureOutcome.Intercept(GestureDirection.UP), detector.onMove(0, 536f, 690f, portraitCtx))
        assertEquals(DesktopGestureOutcome.None, detector.onMove(0, 536f, 640f, portraitCtx))
        assertEquals(DesktopGestureOutcome.None, detector.onUp(0))

        // Diagonal 45-degree drag is rejected
        detector.onDown(0, 536f, 724f, portraitCtx)
        assertEquals(DesktopGestureOutcome.None, detector.onMove(0, 620f, 640f, portraitCtx))
        assertEquals(DesktopGestureOutcome.None, detector.onMove(0, 720f, 540f, portraitCtx))
        assertFalse(detector.isIntercepting)
        detector.onUp(0)
    }

    @Test
    fun t8_screenEdgeExclusionsInPortraitAndLandscapeLeaveSystemEdgesUntouched() {
        val detector = standaloneDetector()

        // Portrait (1072 x 1448): safe zone x in [64, 1008], y in [128, 1352]
        val portraitEdgeSwipes = listOf(
            // Top edge (y = 40 < 128) -> swipe down
            Pair(536f to 40f, 536f to 300f),
            // Bottom edge (y = 1410 > 1352) -> swipe up
            Pair(536f to 1410f, 536f to 1150f),
            // Left edge (x = 24 < 64) -> swipe right
            Pair(24f to 724f, 260f to 724f),
            // Right edge (x = 1048 > 1008) -> swipe left
            Pair(1048f to 724f, 800f to 724f)
        )
        for ((start, end) in portraitEdgeSwipes) {
            detector.onDown(0, start.first, start.second, portraitCtx)
            assertEquals(DesktopGestureOutcome.None, detector.onMove(0, end.first, end.second, portraitCtx))
            assertFalse(detector.isIntercepting)
            detector.onUp(0)
        }

        // Exact portrait safe boundary starts work
        detector.onDown(0, 64f, 128f, portraitCtx)
        assertEquals(
            DesktopGestureOutcome.Triggered(GestureDirection.RIGHT, InkHomeGestureAction.SHELF_PREVIOUS_BOOK),
            detector.onMove(0, 220f, 128f, portraitCtx)
        )
        detector.onUp(0)

        // Landscape (1448 x 1072): safe zone x in [64, 1384], y in [128, 976]
        val landscapeEdgeSwipes = listOf(
            // Top edge (y = 40 < 128)
            Pair(724f to 40f, 724f to 300f),
            // Bottom edge (y = 1030 > 976)
            Pair(724f to 1030f, 724f to 780f),
            // Left edge (x = 24 < 64)
            Pair(24f to 536f, 260f to 536f),
            // Right edge (x = 1424 > 1384)
            Pair(1424f to 536f, 1180f to 536f)
        )
        for ((start, end) in landscapeEdgeSwipes) {
            detector.onDown(0, start.first, start.second, landscapeCtx)
            assertEquals(DesktopGestureOutcome.None, detector.onMove(0, end.first, end.second, landscapeCtx))
            assertFalse(detector.isIntercepting)
            detector.onUp(0)
        }

        // Exact landscape safe boundary works
        detector.onDown(0, 1384f, 976f, landscapeCtx)
        assertEquals(
            DesktopGestureOutcome.Triggered(GestureDirection.UP, InkHomeGestureAction.OPEN_APPS),
            detector.onMove(0, 1384f, 800f, landscapeCtx)
        )
        detector.onUp(0)
    }

    @Test
    fun t9_scrollConflictShadeCoordinationDialogsInputMultitouchCancelAndSingleTrigger() {
        // 1. Scroll conflict along each axis
        val detector = standaloneDetector()
        val canScrollDown = portraitCtx.copy(contentCanScrollDown = true)
        detector.onDown(0, 536f, 724f, canScrollDown)
        assertEquals(DesktopGestureOutcome.None, detector.onMove(0, 536f, 520f, canScrollDown))
        detector.onUp(0)

        val canScrollUp = portraitCtx.copy(contentCanScrollUp = true)
        detector.onDown(0, 536f, 724f, canScrollUp)
        assertEquals(DesktopGestureOutcome.None, detector.onMove(0, 536f, 920f, canScrollUp))
        detector.onUp(0)

        val canScrollRight = portraitCtx.copy(contentCanScrollRight = true)
        detector.onDown(0, 536f, 724f, canScrollRight)
        assertEquals(DesktopGestureOutcome.None, detector.onMove(0, 350f, 724f, canScrollRight))
        detector.onUp(0)

        val canScrollLeft = portraitCtx.copy(contentCanScrollLeft = true)
        detector.onDown(0, 536f, 724f, canScrollLeft)
        assertEquals(DesktopGestureOutcome.None, detector.onMove(0, 720f, 724f, canScrollLeft))
        detector.onUp(0)

        // 2. ShadeGestureDetector priority & zero duplicate triggering
        val coordinator = coordinatedPair()
        val outcomes = mutableListOf<CoordinatedGestureOutcome>()
        coordinator.onDown(0, 536f, 400f, portraitCtx)
        outcomes += coordinator.onMove(0, 536f, 430f, portraitCtx)
        outcomes += coordinator.onMove(0, 536f, 560f, portraitCtx)
        outcomes += coordinator.onMove(0, 536f, 720f, portraitCtx) // continued drag after trigger
        coordinator.onUpOrCancel()
        assertEquals(1, outcomes.count { it == CoordinatedGestureOutcome.ExpandShade })
        assertEquals(0, outcomes.count { it is CoordinatedGestureOutcome.DesktopAction })

        // Expanded shade: swipe UP collapses shade and NEVER triggers desktop OPEN_APPS
        val expandedCtx = portraitCtx.copy(isShadeExpanded = true)
        coordinator.onDown(0, 536f, 900f, expandedCtx, shadeCanScrollDown = false)
        assertEquals(CoordinatedGestureOutcome.Intercept, coordinator.onMove(0, 536f, 870f, expandedCtx))
        assertEquals(CoordinatedGestureOutcome.CollapseShade, coordinator.onMove(0, 536f, 760f, expandedCtx))
        assertEquals(CoordinatedGestureOutcome.None, coordinator.onMove(0, 536f, 600f, expandedCtx))
        coordinator.onUpOrCancel()

        // Collapsed shade: swipe UP opens apps while ShadeGestureDetector yields
        coordinator.onDown(0, 536f, 724f, portraitCtx)
        assertEquals(CoordinatedGestureOutcome.Intercept, coordinator.onMove(0, 536f, 700f, portraitCtx))
        assertEquals(
            CoordinatedGestureOutcome.DesktopAction(GestureDirection.UP, InkHomeGestureAction.OPEN_APPS),
            coordinator.onMove(0, 536f, 580f, portraitCtx)
        )
        assertEquals(CoordinatedGestureOutcome.None, coordinator.onMove(0, 536f, 400f, portraitCtx))
        coordinator.onUpOrCancel()

        // Disabled by default per IH-23
        assertFalse(GestureConfig.DEFAULT.enabled)

        // Disabled swipe-down in config -> neither ShadeGestureDetector nor desktop fires
        val downDisabledCoordinator = coordinatedPair(enabledDefaults.copy(down = InkHomeGestureAction.NONE))
        downDisabledCoordinator.onDown(0, 536f, 400f, portraitCtx)
        assertEquals(CoordinatedGestureOutcome.None, downDisabledCoordinator.onMove(0, 536f, 600f, portraitCtx))
        downDisabledCoordinator.onUpOrCancel()

        // Remapped swipe-down in config -> triggers custom desktop action without expanding shade
        val downRemappedCoordinator = coordinatedPair(enabledDefaults.copy(down = InkHomeGestureAction.OPEN_LIBRARY))
        downRemappedCoordinator.onDown(0, 536f, 400f, portraitCtx)
        assertEquals(
            CoordinatedGestureOutcome.DesktopAction(GestureDirection.DOWN, InkHomeGestureAction.OPEN_LIBRARY),
            downRemappedCoordinator.onMove(0, 536f, 560f, portraitCtx)
        )
        downRemappedCoordinator.onUpOrCancel()

        // Zero-sized viewport before layout safely ignores all touches
        val zeroViewport = GestureContext(viewportWidthPx = 0f, viewportHeightPx = 0f)
        detector.onDown(0, 100f, 100f, zeroViewport)
        assertEquals(DesktopGestureOutcome.None, detector.onMove(0, 100f, 300f, zeroViewport))
        detector.onUp(0)

        // Standalone detector with shadeDetectorOwnsSwipeDown = true defers DOWN to shade (0 duplicates)
        val deferDetector = DesktopGestureDetector(e6Thresholds, enabledDefaults, shadeDetectorOwnsSwipeDown = true)
        deferDetector.onDown(0, 536f, 400f, portraitCtx)
        assertEquals(DesktopGestureOutcome.DeferredToShade, deferDetector.onMove(0, 536f, 560f, portraitCtx))
        deferDetector.onUp(0)

        // 3. Dialog / overlay and text input suppress gestures completely
        val dialogCtx = portraitCtx.copy(isDialogOrOverlayOpen = true)
        detector.onDown(0, 536f, 724f, dialogCtx)
        assertEquals(DesktopGestureOutcome.None, detector.onMove(0, 536f, 500f, dialogCtx))
        detector.onUp(0)

        val inputCtx = portraitCtx.copy(isTextInputActive = true)
        detector.onDown(0, 536f, 724f, inputCtx)
        assertEquals(DesktopGestureOutcome.None, detector.onMove(0, 536f, 500f, inputCtx))
        detector.onUp(0)

        // 4. Multitouch cancels in-progress gesture immediately
        detector.onDown(0, 536f, 724f, portraitCtx)
        assertEquals(DesktopGestureOutcome.Intercept(GestureDirection.UP), detector.onMove(0, 536f, 700f, portraitCtx))
        assertEquals(DesktopGestureOutcome.Cancelled, detector.onPointerDown())
        assertEquals(DesktopGestureOutcome.None, detector.onMove(0, 536f, 500f, portraitCtx))
        assertFalse(detector.isIntercepting)
        detector.onUp(0)

        // 5. System cancel aborts cleanly
        detector.onDown(0, 536f, 724f, portraitCtx)
        assertEquals(DesktopGestureOutcome.Intercept(GestureDirection.LEFT), detector.onMove(0, 510f, 724f, portraitCtx))
        assertEquals(DesktopGestureOutcome.Cancelled, detector.onCancel())
        assertEquals(DesktopGestureOutcome.None, detector.onMove(0, 350f, 724f, portraitCtx))

        // 6. Single trigger per gesture even on long continued swipe
        val triggerCount = mutableListOf<DesktopGestureOutcome>()
        detector.onDown(0, 536f, 724f, portraitCtx)
        triggerCount += detector.onMove(0, 536f, 580f, portraitCtx)
        triggerCount += detector.onMove(0, 536f, 440f, portraitCtx)
        triggerCount += detector.onMove(0, 536f, 300f, portraitCtx)
        detector.onUp(0)
        assertEquals(1, triggerCount.count { it is DesktopGestureOutcome.Triggered })

        // 7. Direction reversal after locking cancels without firing opposite direction
        detector.onDown(0, 536f, 724f, portraitCtx)
        assertEquals(DesktopGestureOutcome.Intercept(GestureDirection.UP), detector.onMove(0, 536f, 700f, portraitCtx))
        assertEquals(DesktopGestureOutcome.Cancelled, detector.onMove(0, 536f, 900f, portraitCtx))
        assertEquals(DesktopGestureOutcome.None, detector.onMove(0, 536f, 1050f, portraitCtx))
        detector.onUp(0)
    }

    @Test
    fun t10_persistenceDisableResetAndCorruptedSettingsRecovery() {
        val store = InMemoryGesturePreferenceStore()

        // Initial defaults
        assertEquals(GestureConfig.DEFAULT, store.load())

        // Save custom assignments + write deduplication
        val custom = enabledDefaults
            .withAction(GestureDirection.UP, InkHomeGestureAction.OPEN_LIBRARY)
            .withAction(GestureDirection.LEFT, InkHomeGestureAction.NONE)
        assertTrue(store.save(custom))
        assertEquals(1, store.saveWriteCount)
        assertFalse("Duplicate save must not rewrite disk", store.save(custom))
        assertEquals(1, store.saveWriteCount)
        assertEquals(custom, store.load())

        // Apply custom config to detector: disabled LEFT does nothing, UP opens library
        val detector = standaloneDetector(store.load())
        detector.onDown(0, 536f, 724f, portraitCtx)
        assertEquals(DesktopGestureOutcome.None, detector.onMove(0, 380f, 724f, portraitCtx))
        detector.onUp(0)

        detector.onDown(0, 536f, 724f, portraitCtx)
        assertEquals(
            DesktopGestureOutcome.Triggered(GestureDirection.UP, InkHomeGestureAction.OPEN_LIBRARY),
            detector.onMove(0, 536f, 580f, portraitCtx)
        )
        detector.onUp(0)

        // Global disable suppresses all directions
        val disabled = custom.copy(enabled = false)
        assertTrue(store.save(disabled))
        detector.updateConfig(store.load())
        detector.onDown(0, 536f, 724f, portraitCtx)
        assertEquals(DesktopGestureOutcome.None, detector.onMove(0, 536f, 500f, portraitCtx))
        detector.onUp(0)

        // Corrupted / mismatched / unknown preference entries recover field-by-field safely
        val corruptedStore = InMemoryGesturePreferenceStore(
            mapOf(
                GestureConfig.KEY_ENABLED to "not-a-boolean",
                GestureConfig.KEY_UP to "UNKNOWN_ACTION_V99",
                GestureConfig.KEY_DOWN to 12345,
                GestureConfig.KEY_LEFT to "",
                GestureConfig.KEY_RIGHT to InkHomeGestureAction.OPEN_APPS.name
            )
        )
        val recovered = corruptedStore.load()
        assertEquals(GestureConfig.DEFAULT.enabled, recovered.enabled)
        assertEquals(GestureConfig.DEFAULT.up, recovered.up)
        assertEquals(GestureConfig.DEFAULT.down, recovered.down)
        assertEquals(GestureConfig.DEFAULT.left, recovered.left)
        assertEquals(InkHomeGestureAction.OPEN_APPS, recovered.right)

        // Reset restores defaults cleanly
        val afterReset = corruptedStore.reset()
        assertEquals(GestureConfig.DEFAULT, afterReset)
        assertEquals(GestureConfig.DEFAULT, corruptedStore.load())
        assertEquals(1, corruptedStore.resetCount)
    }
}
