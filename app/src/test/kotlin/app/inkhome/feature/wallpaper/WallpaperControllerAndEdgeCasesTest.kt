package app.inkhome.feature.wallpaper

import app.inkhome.contracts.Access
import app.inkhome.contracts.ActionResult
import app.inkhome.contracts.BookRef
import app.inkhome.contracts.DeviceAction
import app.inkhome.contracts.Section
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.time.ZoneOffset

class WallpaperControllerAndEdgeCasesTest {
    @Test fun restoredPreviewOwnedByLiveSessionOrReleasedAfterDisposal() {
        val slot = WallpaperSlot.POWER_OFF
        for (closeEarly in listOf(false, true)) {
            val store = InMemoryWallpaperStateStore()
            store.records[slot] = SavedWallpaperRecord(slot, "qa.png", "content://media/1",
                "Pictures", ScaleMode.CROP, 1072, 1448, 4096L, "a".repeat(64), 100L)
            val h = TestHarness(immediateMainThread = false, stateStore = store)
            var released = 0
            val preview = object : WallpaperPreviewHandle {
                override val width = 268
                override val height = 362
                override fun release() { released++ }
            }
            h.controller.restorePreviews { preview }
            if (closeEarly) h.controller.dispose()
            h.mainThread.runAll()
            if (!closeEarly) {
                assertSame(preview, h.controller.savedPreviewFor(slot))
                assertNull(h.controller.savedPreviewFor(WallpaperSlot.SLEEP))
                assertEquals(0, released)
                h.controller.dispose()
            }
            assertNull(h.controller.savedPreviewFor(slot))
            assertEquals(1, released)
            assertEquals(0, store.saveCount)
        }
    }

    @Test fun emptySlotsDoNotStartThumbnailReads() {
        val h = TestHarness()
        var loads = 0
        h.controller.restorePreviews { loads++; null }
        assertEquals(0, loads)
    }

    @Test fun delayedCatalogCannotReopenAfterDismissalOrFileImport() {
        for (file in listOf(false, true)) {
            val h = TestHarness(immediateExecutor = false, immediateMainThread = false,
                coverSource = WallpaperCoverSource { emptyList() })
            h.controller.openCatalogCoverPicker(WallpaperSlot.SLEEP)
            h.executor.runAll()
            if (file) h.controller.importImage(WallpaperSlot.SLEEP,
                WallpaperSource("x", "test.png", "content://test/file", null))
            else h.controller.dismissCatalogCoverPicker()
            h.mainThread.runAll()
            assertNull(h.controller.state.coverPickerSlot)
            assertTrue(h.controller.state.availableCovers.isEmpty())
        }
    }

    @Test fun publicationAndCancellationAreMutuallyExclusive() {
        val cancelled = CancellationFlag()
        assertTrue(cancelled.cancel())
        assertFalse(cancelled.beginPublication())
        val published = CancellationFlag()
        assertTrue(published.beginPublication())
        assertFalse(published.cancel())
        assertFalse(published.isCancelled())
    }

    @Test fun brokenStreamCannotSpinWithoutProgress() {
        val broken = object : InputStream() {
            override fun read(): Int = error("unexpected")
            override fun read(b: ByteArray, off: Int, len: Int) = 0
        }
        assertEquals(BoundedInputReader.CopyResult.Failed(WallpaperError.ReadFailed),
            BoundedInputReader.copyBounded(broken, java.io.ByteArrayOutputStream(), 16, CancellationFlag()))
    }


    private class TestHarness(
        limits: WallpaperLimits = WallpaperLimits(),
        immediateExecutor: Boolean = true,
        immediateMainThread: Boolean = true,
        coverSource: WallpaperCoverSource? = null,
        val stateStore: InMemoryWallpaperStateStore = InMemoryWallpaperStateStore()
    ) {
        val reader = FakeWallpaperSourceReader()
        val codec = JvmImageIoWallpaperCodec()
        val copyStore = FakeWallpaperCopyStore()
        val devicePort = FakeWallpaperDevicePort()
        val executor = ControllableWallpaperExecutor(immediateExecutor)
        val mainThread = ControllableMainThreadDispatcher(immediateMainThread)
        var nowMillis: Long = 1_797_180_000_000L

        val controller = WallpaperController(
            pipeline = WallpaperPipeline(reader, codec, limits),
            copyStore = copyStore,
            stateStore = stateStore,
            devicePort = devicePort,
            executor = executor,
            mainThread = mainThread,
            coverSource = coverSource,
            clock = { nowMillis },
            zoneId = ZoneOffset.UTC
        )
    }

    // T5: Independent SLEEP / POWER_OFF slots, cancellation, repeat replacement, originals untouched.
    @Test
    fun t05_independentSlotsCancellationAndRepeatReplacementWithoutMutatingOriginals() {
        val h = TestHarness()
        val bytesA = SyntheticImages.encodePng(SyntheticImages.createHighContrastPortrait(268, 362))
        val bytesB = SyntheticImages.encodePng(SyntheticImages.createHighContrastWide(600, 300))
        val bytesC = SyntheticImages.encodePng(SyntheticImages.createHighContrastSquareWithAlpha(300))
        val shaA = computeSha256Hex(bytesA)
        val shaB = computeSha256Hex(bytesB)
        val shaC = computeSha256Hex(bytesC)

        h.reader.putBytes("content://orig/sleepA.png", bytesA)
        h.reader.putBytes("content://orig/powerB.png", bytesB)
        h.reader.putBytes("content://orig/sleepC.png", bytesC)

        // 1. Import into SLEEP -> preview only, ZERO saves, ZERO settings calls!
        h.controller.importImage(
            WallpaperSlot.SLEEP,
            WallpaperSource("a", "sleepA.png", "content://orig/sleepA.png", bytesA.size.toLong())
        )
        assertEquals(SlotPhase.PREVIEW_READY, h.controller.state.sleep.phase)
        assertEquals(SlotPhase.IDLE, h.controller.state.powerOff.phase)
        assertEquals(0, h.copyStore.saveAttempts)
        assertTrue(h.devicePort.actions.isEmpty())

        // Switching scale mode while preview is ready re-renders preview without saving automatically!
        h.controller.setScaleMode(WallpaperSlot.SLEEP, ScaleMode.CROP)
        assertEquals(SlotPhase.PREVIEW_READY, h.controller.state.sleep.phase)
        assertEquals(ScaleMode.CROP, h.controller.state.sleep.draft?.mode)
        assertEquals(0, h.copyStore.saveAttempts)
        h.controller.setScaleMode(WallpaperSlot.SLEEP, ScaleMode.FIT)
        assertEquals(ScaleMode.FIT, h.controller.state.sleep.draft?.mode)
        assertEquals(0, h.copyStore.saveAttempts)

        // 2. Explicit save for SLEEP
        h.controller.saveCopy(WallpaperSlot.SLEEP)
        val savedSleep1 = requireNotNull(h.controller.state.sleep.saved)
        assertEquals(1, h.copyStore.saveAttempts)
        assertTrue(savedSleep1.fileName.startsWith("inkhome-sleep-fit-"))
        assertNull(h.controller.state.powerOff.saved)
        assertTrue(h.controller.state.handoff is WallpaperHandoffState.ExportedNotAssigned)
        assertFalse(h.controller.state.handoff.confirmedSystemAssignment)

        // 3. Configure POWER_OFF independently in CROP mode and save
        h.nowMillis += 1000L
        h.controller.setScaleMode(WallpaperSlot.POWER_OFF, ScaleMode.CROP)
        assertEquals(ScaleMode.FIT, h.controller.state.sleep.selectedMode)
        assertEquals(ScaleMode.CROP, h.controller.state.powerOff.selectedMode)

        h.controller.importImage(
            WallpaperSlot.POWER_OFF,
            WallpaperSource("b", "powerB.png", "content://orig/powerB.png", bytesB.size.toLong())
        )
        assertEquals(SlotPhase.PREVIEW_READY, h.controller.state.powerOff.phase)
        h.controller.saveCopy(WallpaperSlot.POWER_OFF)
        val savedPowerOff = requireNotNull(h.controller.state.powerOff.saved)
        assertTrue(savedPowerOff.fileName.startsWith("inkhome-poweroff-crop-"))
        assertNotEquals(savedSleep1.fileName, savedPowerOff.fileName)
        assertEquals(savedSleep1, h.controller.state.sleep.saved)

        // 4. Import C into SLEEP, preview it, then CANCEL -> previous SLEEP copy & POWER_OFF untouched
        h.controller.importImage(
            WallpaperSlot.SLEEP,
            WallpaperSource("c", "sleepC.png", "content://orig/sleepC.png", bytesC.size.toLong())
        )
        assertEquals(SlotPhase.PREVIEW_READY, h.controller.state.sleep.phase)
        h.controller.cancelSlot(WallpaperSlot.SLEEP)
        assertEquals(SlotPhase.IDLE, h.controller.state.sleep.phase)
        assertNull(h.controller.state.sleep.draft)
        assertEquals(savedSleep1, h.controller.state.sleep.saved)
        assertEquals(savedPowerOff, h.controller.state.powerOff.saved)
        assertEquals(2, h.copyStore.savedFiles.size)

        // 5. Repeat replacement in SLEEP -> creates a new distinct copy without overwriting prior copy or originals
        h.nowMillis += 1000L
        h.controller.importImage(
            WallpaperSlot.SLEEP,
            WallpaperSource("c", "sleepC.png", "content://orig/sleepC.png", bytesC.size.toLong())
        )
        h.controller.saveCopy(WallpaperSlot.SLEEP)
        val savedSleep2 = requireNotNull(h.controller.state.sleep.saved)
        assertNotEquals(savedSleep1.fileName, savedSleep2.fileName)
        assertFalse(h.copyStore.overwriteAttempted)
        assertEquals(3, h.copyStore.savedFiles.size)
        assertTrue(savedSleep1.fileName in h.copyStore.savedFiles)
        assertEquals(savedPowerOff, h.controller.state.powerOff.saved)

        // Verify all original source byte arrays remained byte-for-byte unchanged
        assertEquals(shaA, computeSha256Hex(h.reader.originalBytes("content://orig/sleepA.png")))
        assertEquals(shaB, computeSha256Hex(h.reader.originalBytes("content://orig/powerB.png")))
        assertEquals(shaC, computeSha256Hex(h.reader.originalBytes("content://orig/sleepC.png")))
    }

    // Explicit catalog cover import uses the exact same pipeline, no auto-apply, no AlReaderX progress dependency.
    @Test
    fun t05b_explicitCatalogCoverImportUsesSamePipelineWithoutAutoApplyOrAlReaderDependency() {
        val coverBytes = SyntheticImages.encodePng(SyntheticImages.createHighContrastPortrait(200, 300))
        val books = listOf(
            BookRef("b1", "content://books/1.epub", "book1.epub", "application/epub+zip", 100L, Access.READABLE, "Маяк", "Автор", "file:///cache/covers/b1.jpg"),
            BookRef("b2", "content://books/2.epub", "book2.epub", "application/epub+zip", 200L, Access.MISSING, "Скрытая", null, "file:///cache/covers/b2.jpg"),
            BookRef("b3", "content://books/3.epub", "book3.epub", "application/epub+zip", 300L, Access.READABLE, "Без обложки", null, null)
        )
        val coverSource = WallpaperCoverSource { books.toWallpaperCovers() }
        val h = TestHarness(coverSource = coverSource)
        h.reader.putBytes("file:///cache/covers/b1.jpg", coverBytes)

        assertTrue(h.controller.hasCatalogCoverSource())
        h.controller.openCatalogCoverPicker(WallpaperSlot.SLEEP)
        assertEquals(WallpaperSlot.SLEEP, h.controller.state.coverPickerSlot)
        // Only READABLE books with non-blank coverUri are listed
        assertEquals(1, h.controller.state.availableCovers.size)
        val cover = h.controller.state.availableCovers.single()
        assertEquals("Маяк", cover.title)

        // Explicit import -> preview only, NOT auto-saved!
        h.controller.importFromCatalogCover(WallpaperSlot.SLEEP, cover)
        assertNull(h.controller.state.coverPickerSlot)
        assertEquals(SlotPhase.PREVIEW_READY, h.controller.state.sleep.phase)
        assertEquals(0, h.copyStore.saveAttempts)
        assertTrue(h.devicePort.actions.isEmpty())

        // Explicit save commits copy
        h.controller.saveCopy(WallpaperSlot.SLEEP)
        assertEquals(1, h.copyStore.saveAttempts)
        assertNotNull(h.controller.state.sleep.saved)
    }

    // T6: Screen rotation (view detach/reattach), screen destroy (dispose) mid-processing, and stale out-of-order results.
    @Test
    fun t06_rotationDetachReattachDestroyAndStaleOutOfOrderResultsDoNotCorruptOrLeak() {
        val h = TestHarness(immediateExecutor = false, immediateMainThread = false)
        val bytes1 = SyntheticImages.encodePng(SyntheticImages.createHighContrastPortrait(200, 300))
        val bytes2 = SyntheticImages.encodePng(SyntheticImages.createHighContrastWide(400, 200))
        h.reader.putBytes("content://test/1.png", bytes1)
        h.reader.putBytes("content://test/2.png", bytes2)

        // Attach View #1
        val view1States = mutableListOf<WallpaperUiState>()
        val view1Listener: (WallpaperUiState) -> Unit = { view1States.add(it) }
        h.controller.addListener(view1Listener)

        // Start slow import #1 on SLEEP
        h.controller.importImage(WallpaperSlot.SLEEP, WallpaperSource("1", "one.png", "content://test/1.png"))
        assertEquals(SlotPhase.PROCESSING, h.controller.state.sleep.phase)

        // Simulate screen rotation: View #1 detaches, View #2 attaches while job #1 is still in flight
        h.controller.removeListener(view1Listener)
        val view1CountAfterDetach = view1States.size

        val view2States = mutableListOf<WallpaperUiState>()
        val view2Listener: (WallpaperUiState) -> Unit = { view2States.add(it) }
        h.controller.addListener(view2Listener)
        assertEquals(SlotPhase.PROCESSING, view2States.last().sleep.phase)

        // User starts newer import #2 on SLEEP BEFORE job #1 finishes
        h.controller.importImage(WallpaperSlot.SLEEP, WallpaperSource("2", "two.png", "content://test/2.png"))
        assertEquals(2, h.executor.pendingCount)

        // Complete job #2 first (LIFO), then complete stale job #1 late!
        h.executor.runLast()
        h.mainThread.runAll()
        assertEquals(SlotPhase.PREVIEW_READY, h.controller.state.sleep.phase)
        assertEquals("2", h.controller.state.sleep.draft?.source?.id)

        // Now deliver stale job #1 -> must be ignored without overwriting job #2!
        h.executor.runNext()
        h.mainThread.runAll()
        assertEquals(SlotPhase.PREVIEW_READY, h.controller.state.sleep.phase)
        assertEquals("2", h.controller.state.sleep.draft?.source?.id)
        // Detached View #1 received ZERO callbacks after detach (no leak!)
        assertEquals(view1CountAfterDetach, view1States.size)

        // Start a save on SLEEP, then DISPOSE screen mid-save -> late completion ignored, resources released!
        val draftPreview = h.controller.state.sleep.draft?.preview as JvmPreviewHandle
        h.controller.saveCopy(WallpaperSlot.SLEEP)
        assertEquals(SlotPhase.SAVING, h.controller.state.sleep.phase)

        val view2CountBeforeDispose = view2States.size
        h.controller.dispose()
        assertTrue(h.controller.state.isDisposed)

        // Execute queued save worker + main thread callback after dispose
        h.executor.runAll()
        h.mainThread.runAll()
        assertEquals(view2CountBeforeDispose, view2States.size)
        assertTrue(draftPreview.isReleased)
        assertEquals(0, h.copyStore.savedFiles.size)
        assertEquals(0, h.copyStore.pendingFiles.size)
    }

    // T7: Access denied and incomplete/partial write leave previous copy and other slot intact.
    @Test
    fun t07_accessDeniedAndIncompletePartialWriteLeavePreviousCopyAndOtherSlotIntact() {
        val h = TestHarness()
        val goodBytes = SyntheticImages.encodePng(SyntheticImages.createHighContrastPortrait(268, 362))
        val powerBytes = SyntheticImages.encodePng(SyntheticImages.createHighContrastWide(600, 300))
        h.reader.putBytes("content://ok/sleep.png", goodBytes)
        h.reader.putBytes("content://ok/power.png", powerBytes)
        h.reader.putThrowing("content://denied/secret.png") { SecurityException("Permission revoked") }

        // Establish valid saved copies in both slots first
        h.controller.importImage(WallpaperSlot.SLEEP, WallpaperSource("s1", "sleep.png", "content://ok/sleep.png"))
        h.controller.saveCopy(WallpaperSlot.SLEEP)
        val initialSleep = requireNotNull(h.controller.state.sleep.saved)

        h.nowMillis += 1000L
        h.controller.importImage(WallpaperSlot.POWER_OFF, WallpaperSource("p1", "power.png", "content://ok/power.png"))
        h.controller.saveCopy(WallpaperSlot.POWER_OFF)
        val initialPower = requireNotNull(h.controller.state.powerOff.saved)

        // 1. Access denied on SLEEP import -> error reported, previous SLEEP saved copy & POWER_OFF intact
        h.controller.importImage(WallpaperSlot.SLEEP, WallpaperSource("denied", "secret.png", "content://denied/secret.png"))
        assertEquals(SlotPhase.ERROR, h.controller.state.sleep.phase)
        assertEquals(WallpaperError.AccessDenied, h.controller.state.sleep.lastError)
        // Error message must not leak raw URI
        assertFalse(h.controller.state.sleep.lastError!!.message.contains("content://"))
        assertEquals(initialSleep, h.controller.state.sleep.saved)
        assertEquals(initialPower, h.controller.state.powerOff.saved)

        // 2. Partial write failure mid-stream during saveCopy on SLEEP -> pending entry cleaned up, prior copy intact!
        h.controller.importImage(WallpaperSlot.SLEEP, WallpaperSource("s2", "sleep2.png", "content://ok/sleep.png"))
        assertEquals(SlotPhase.PREVIEW_READY, h.controller.state.sleep.phase)
        h.copyStore.failAfterBytes = 1024L
        h.nowMillis += 1000L
        h.controller.saveCopy(WallpaperSlot.SLEEP)

        assertEquals(SlotPhase.ERROR, h.controller.state.sleep.phase)
        assertEquals(WallpaperError.WriteFailed, h.controller.state.sleep.lastError)
        assertEquals(1, h.copyStore.cleanedUpPendingCount)
        assertTrue("No partial files may remain", h.copyStore.pendingFiles.isEmpty())
        assertEquals(2, h.copyStore.savedFiles.size)
        assertEquals(initialSleep, h.controller.state.sleep.saved)
        assertEquals(initialPower, h.controller.state.powerOff.saved)
    }

    // T8: Empty file, corrupted bytes, decompression bomb, oversized input, unknown stream length,
    // and exact 10 MB (10_000_000 B vs 10_000_001 B) output boundary.
    @Test
    fun t08_emptyCorruptedOversizedInputUnknownLengthBombAndExact10MbOutputBoundary() {
        val h = TestHarness()
        val validBytes = SyntheticImages.encodePng(SyntheticImages.createHighContrastPortrait(268, 362))
        h.reader.putBytes("content://test/empty.png", ByteArray(0))
        h.reader.putBytes("content://test/corrupt.png", "not-valid-image-bytes-12345".toByteArray())
        h.reader.putBytes("content://test/valid.png", validBytes)

        // 1. Empty input (0 bytes)
        h.controller.importImage(WallpaperSlot.SLEEP, WallpaperSource("e", "empty.png", "content://test/empty.png", 0L))
        assertEquals(WallpaperError.EmptyInput, h.controller.state.sleep.lastError)

        // 2. Corrupted image bytes
        h.controller.importImage(WallpaperSlot.SLEEP, WallpaperSource("c", "corrupt.png", "content://test/corrupt.png"))
        assertEquals(WallpaperError.CorruptedImage, h.controller.state.sleep.lastError)

        // 3. Declared oversized input (> 20_000_000 B) rejected before reading stream
        val readsBefore = h.reader.readCalls
        h.controller.importImage(
            WallpaperSlot.SLEEP,
            WallpaperSource("big-decl", "huge.jpg", "content://test/valid.png", WallpaperLimits.MAX_INPUT_BYTES + 1L)
        )
        assertTrue(h.controller.state.sleep.lastError is WallpaperError.InputTooLarge)
        assertEquals("Should reject oversized declared length without reading stream", readsBefore, h.reader.readCalls)

        // 4. Unknown stream length (declaredSizeBytes = null) emitting endless bytes -> stopped right past maxInputBytes!
        val tinyLimit = WallpaperLimits(maxInputBytes = 100_000L)
        val hSmallCap = TestHarness(limits = tinyLimit)
        var bytesGenerated = 0L
        hSmallCap.reader.putStreamFactory("content://test/unknown-huge") {
            object : InputStream() {
                override fun read(): Int {
                    bytesGenerated++
                    return 0x42
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val chunk = minOf(len, 8192)
                    b.fill(0x42, off, off + chunk)
                    bytesGenerated += chunk
                    return chunk
                }
            }
        }
        hSmallCap.controller.importImage(
            WallpaperSlot.SLEEP,
            WallpaperSource("unk", "stream.bin", "content://test/unknown-huge", declaredSizeBytes = null)
        )
        assertTrue(hSmallCap.controller.state.sleep.lastError is WallpaperError.InputTooLarge)
        assertTrue("Stream must abort near 100_000 limit, generated=$bytesGenerated", bytesGenerated <= 120_000L)

        // 4b. Lying small declared size (claims 100 bytes, stream exceeds maxInputBytes) -> still rejected!
        bytesGenerated = 0L
        hSmallCap.controller.importImage(
            WallpaperSlot.SLEEP,
            WallpaperSource("lying", "lying.bin", "content://test/unknown-huge", declaredSizeBytes = 100L)
        )
        assertTrue(hSmallCap.controller.state.sleep.lastError is WallpaperError.InputTooLarge)
        assertTrue("Lying stream must also abort near 100_000 limit, generated=$bytesGenerated", bytesGenerated <= 120_000L)

        // 4c. Corrupted state store on startup does not crash or corrupt either slot
        val brokenStore = InMemoryWallpaperStateStore().apply { throwOnLoad = true }
        val recoveredController = WallpaperController(
            pipeline = WallpaperPipeline(h.reader, h.codec),
            copyStore = h.copyStore,
            stateStore = brokenStore,
            devicePort = h.devicePort,
            executor = ControllableWallpaperExecutor(true),
            mainThread = ControllableMainThreadDispatcher(true)
        )
        assertNull(recoveredController.state.sleep.saved)
        assertNull(recoveredController.state.powerOff.saved)
        assertEquals(SlotPhase.IDLE, recoveredController.state.sleep.phase)

        // 5. Decompression bomb (20000 x 20000 reported in bounds) rejected BEFORE decoding pixels!
        val decodesBeforeBomb = h.codec.decodeCount
        h.codec.syntheticBoundsOverride = ImageBounds(20_000, 20_000)
        h.controller.importImage(WallpaperSlot.SLEEP, WallpaperSource("bomb", "bomb.png", "content://test/valid.png"))
        h.codec.syntheticBoundsOverride = null
        assertTrue(h.controller.state.sleep.lastError is WallpaperError.DimensionsTooLarge)
        assertEquals("Bomb must never invoke full pixel decode", decodesBeforeBomb, h.codec.decodeCount)

        // 6. Exact 10 MB output boundary (10_000_000 B allowed; 10_000_001 B rejected)
        h.codec.syntheticEncodedSizeOverride = WallpaperLimits.MAX_OUTPUT_BYTES // 10_000_000 B exact
        h.controller.importImage(WallpaperSlot.SLEEP, WallpaperSource("exact10m", "exact.png", "content://test/valid.png"))
        assertEquals(SlotPhase.PREVIEW_READY, h.controller.state.sleep.phase)
        assertEquals(10_000_000L, h.controller.state.sleep.draft?.outputBytesCount)

        h.codec.syntheticEncodedSizeOverride = WallpaperLimits.MAX_OUTPUT_BYTES + 1L // 10_000_001 B
        h.controller.importImage(WallpaperSlot.SLEEP, WallpaperSource("over10m", "over.png", "content://test/valid.png"))
        h.codec.syntheticEncodedSizeOverride = null
        assertEquals(SlotPhase.ERROR, h.controller.state.sleep.phase)
        val err = h.controller.state.sleep.lastError
        assertTrue(err is WallpaperError.OutputTooLarge)
        assertEquals(10_000_001L, (err as WallpaperError.OutputTooLarge).actualBytes)
        assertEquals(10_000_000L, err.limitBytes)
    }

    // T9: Opening wallpaper settings via DevicePort, unavailable path, failure, and honest unconfirmed state.
    @Test
    fun t09_openWallpaperSettingsViaDevicePort_unavailableAndFailureShowManualPathAndFileName() {
        val h = TestHarness()
        val img = SyntheticImages.encodePng(SyntheticImages.createHighContrastPortrait(268, 362))
        h.reader.putBytes("content://test/sleep.png", img)

        h.controller.importImage(WallpaperSlot.SLEEP, WallpaperSource("s", "sleep-art.png", "content://test/sleep.png"))
        h.controller.saveCopy(WallpaperSlot.SLEEP)
        val saved = requireNotNull(h.controller.state.sleep.saved)

        // 1. SettingsOpened -> invokes DeviceAction.Settings(Section.WALLPAPER), does NOT falsely confirm assignment
        h.devicePort.nextResult = { ActionResult.SettingsOpened }
        val r1 = h.controller.openWallpaperSettings(WallpaperSlot.SLEEP)
        assertEquals(ActionResult.SettingsOpened, r1)
        assertEquals(listOf<DeviceAction>(DeviceAction.Settings(Section.WALLPAPER)), h.devicePort.actions)
        val handoff1 = h.controller.state.handoff
        assertTrue(handoff1 is WallpaperHandoffState.SettingsOpenedUnconfirmed)
        assertFalse(handoff1.confirmedSystemAssignment)
        val msg1 = WallpaperStrings.formatHandoffMessage(handoff1)
        assertTrue(msg1.contains(saved.fileName))
        assertFalse(msg1.contains("назначена успешно", ignoreCase = true))

        // 2. Unsupported -> manual fallback with exact file name and "Опции → Обои"
        h.devicePort.nextResult = { ActionResult.Unsupported("Экран обоев недоступен") }
        val r2 = h.controller.openWallpaperSettings(WallpaperSlot.SLEEP)
        assertTrue(r2 is ActionResult.Unsupported)
        val handoff2 = h.controller.state.handoff
        assertTrue(handoff2 is WallpaperHandoffState.ManualRequired)
        assertFalse(handoff2.confirmedSystemAssignment)
        assertEquals("Опции → Обои", handoff2.manualPath)
        val msg2 = WallpaperStrings.formatHandoffMessage(handoff2)
        assertTrue(msg2.contains("Опции → Обои"))
        assertTrue(msg2.contains(saved.fileName))

        // 3. Failure -> error fallback with exact file name and "Опции → Обои"
        h.devicePort.nextResult = { ActionResult.Failure("Запрещено системой") }
        val r3 = h.controller.openWallpaperSettings(WallpaperSlot.SLEEP)
        assertTrue(r3 is ActionResult.Failure)
        val handoff3 = h.controller.state.handoff
        assertTrue(handoff3 is WallpaperHandoffState.OpenFailed)
        assertFalse(handoff3.confirmedSystemAssignment)
        val msg3 = WallpaperStrings.formatHandoffMessage(handoff3)
        assertTrue(msg3.contains("Опции → Обои"))
        assertTrue(msg3.contains(saved.fileName))
    }

    // T10: Two synthetic high-contrast images end-to-end: preview matches saved copy, no auto-save,
    // no false confirmation of system assignment, and originals untouched.
    @Test
    fun t10_twoSyntheticHighContrastImagesEndToEnd_previewMatchesSavedCopyAndNoFalseAssignment() {
        val h = TestHarness()
        val sleepOrig = SyntheticImages.encodePng(SyntheticImages.createHighContrastPortrait(536, 724))
        val powerOrig = SyntheticImages.encodePng(SyntheticImages.createHighContrastWide(1200, 600))
        val sleepOrigSha = computeSha256Hex(sleepOrig)
        val powerOrigSha = computeSha256Hex(powerOrig)

        h.reader.putBytes("content://synthetic/sleep-contrast.png", sleepOrig)
        h.reader.putBytes("content://synthetic/power-contrast.png", powerOrig)

        // Slot 1: SLEEP in FIT mode
        h.controller.setScaleMode(WallpaperSlot.SLEEP, ScaleMode.FIT)
        h.controller.importImage(
            WallpaperSlot.SLEEP,
            WallpaperSource("syn-sleep", "sleep-contrast.png", "content://synthetic/sleep-contrast.png", sleepOrig.size.toLong())
        )
        assertEquals(0, h.copyStore.saveAttempts)
        val sleepDraft = requireNotNull(h.controller.state.sleep.draft)
        val sleepPreviewCopy = (sleepDraft.preview as JvmPreviewHandle).image
        val sleepDraftSha = sleepDraft.sha256

        h.controller.saveCopy(WallpaperSlot.SLEEP)
        val sleepSaved = requireNotNull(h.controller.state.sleep.saved)
        assertEquals(sleepDraftSha, sleepSaved.sha256)
        assertFalse(h.controller.state.handoff.confirmedSystemAssignment)

        // Verify saved bytes decode to exact 1072x1448 monochrome image matching preview pixel-for-pixel
        val savedSleepBytes = requireNotNull(h.copyStore.savedFiles[sleepSaved.fileName])
        val savedSleepImg = SyntheticImages.decodePng(savedSleepBytes)
        assertEquals(1072, savedSleepImg.width)
        assertEquals(1448, savedSleepImg.height)
        for (y in 0 until 1448 step 23) {
            for (x in 0 until 1072 step 23) {
                assertEquals(sleepPreviewCopy.getRGB(x, y), savedSleepImg.getRGB(x, y))
            }
        }

        // Slot 2: POWER_OFF in CROP mode
        h.nowMillis += 2000L
        h.controller.setScaleMode(WallpaperSlot.POWER_OFF, ScaleMode.CROP)
        h.controller.importImage(
            WallpaperSlot.POWER_OFF,
            WallpaperSource("syn-power", "power-contrast.png", "content://synthetic/power-contrast.png", powerOrig.size.toLong())
        )
        assertEquals(1, h.copyStore.saveAttempts) // still only SLEEP saved so far!
        val powerDraft = requireNotNull(h.controller.state.powerOff.draft)
        val powerPreviewCopy = (powerDraft.preview as JvmPreviewHandle).image
        val powerDraftSha = powerDraft.sha256

        h.controller.saveCopy(WallpaperSlot.POWER_OFF)
        val powerSaved = requireNotNull(h.controller.state.powerOff.saved)
        assertEquals(powerDraftSha, powerSaved.sha256)
        assertNotEquals(sleepSaved.fileName, powerSaved.fileName)
        assertNotEquals(sleepSaved.sha256, powerSaved.sha256)
        assertFalse(h.controller.state.handoff.confirmedSystemAssignment)

        val savedPowerBytes = requireNotNull(h.copyStore.savedFiles[powerSaved.fileName])
        val savedPowerImg = SyntheticImages.decodePng(savedPowerBytes)
        assertEquals(1072, savedPowerImg.width)
        assertEquals(1448, savedPowerImg.height)
        for (y in 0 until 1448 step 23) {
            for (x in 0 until 1072 step 23) {
                assertEquals(powerPreviewCopy.getRGB(x, y), savedPowerImg.getRGB(x, y))
            }
        }

        // Even when DevicePort returns Done, confirmedSystemAssignment remains false!
        h.devicePort.nextResult = { ActionResult.Done }
        h.controller.openWallpaperSettings(WallpaperSlot.POWER_OFF)
        assertTrue(h.controller.state.handoff is WallpaperHandoffState.SettingsOpenedUnconfirmed)
        assertFalse(h.controller.state.handoff.confirmedSystemAssignment)

        // Originals untouched
        assertEquals(sleepOrigSha, computeSha256Hex(h.reader.originalBytes("content://synthetic/sleep-contrast.png")))
        assertEquals(powerOrigSha, computeSha256Hex(h.reader.originalBytes("content://synthetic/power-contrast.png")))
    }
}
