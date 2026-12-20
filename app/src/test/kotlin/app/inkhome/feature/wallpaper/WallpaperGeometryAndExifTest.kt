package app.inkhome.feature.wallpaper

import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneOffset
import kotlin.math.abs

class WallpaperGeometryAndExifTest {

    private fun prepareWithJvmCodec(
        bytes: ByteArray,
        mode: ScaleMode,
        slot: WallpaperSlot = WallpaperSlot.SLEEP,
        limits: WallpaperLimits = WallpaperLimits()
    ): Pair<PreparedWallpaper, JvmImageIoWallpaperCodec> {
        val reader = FakeWallpaperSourceReader()
        val uri = "content://test/image"
        reader.putBytes(uri, bytes)
        val codec = JvmImageIoWallpaperCodec()
        val pipeline = WallpaperPipeline(reader, codec, limits)
        val outcome = pipeline.prepare(
            slot = slot,
            source = WallpaperSource("src-1", "sample.png", uri, bytes.size.toLong()),
            mode = mode,
            cancellation = CancellationFlag()
        )
        assertTrue("Expected Success, got $outcome", outcome is PrepareOutcome.Success)
        return (outcome as PrepareOutcome.Success).prepared to codec
    }

    private fun assertAllPixelsOpaqueMonochrome(image: java.awt.image.BufferedImage, step: Int = 7) {
        for (y in 0 until image.height step step) {
            for (x in 0 until image.width step step) {
                val argb = image.getRGB(x, y)
                val a = (argb ushr 24) and 0xFF
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                assertEquals("Alpha must be opaque at ($x,$y)", 255, a)
                assertEquals("R==G monochrome violated at ($x,$y)", r, g)
                assertEquals("G==B monochrome violated at ($x,$y)", g, b)
            }
        }
    }

    private fun pixelLum(image: java.awt.image.BufferedImage, x: Int, y: Int): Int {
        val argb = image.getRGB(x, y)
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        assertEquals(r, g)
        assertEquals(g, b)
        return r
    }

    // T1: Standard portrait source (native 1072x1448 & scaled 536x724), both FIT and CROP.
    @Test
    fun t01_standardPortraitFitAndCrop_exactResolutionMonochromeAlphaAndPreviewParity() {
        val portrait = SyntheticImages.createHighContrastPortrait(536, 724)
        val pngBytes = SyntheticImages.encodePng(portrait)

        for (mode in listOf(ScaleMode.FIT, ScaleMode.CROP)) {
            val (prepared, _) = prepareWithJvmCodec(pngBytes, mode)
            assertEquals(WallpaperLimits.TARGET_WIDTH, prepared.outputWidth)
            assertEquals(WallpaperLimits.TARGET_HEIGHT, prepared.outputHeight)
            assertTrue(prepared.outputBytesCount in 1L..WallpaperLimits.MAX_OUTPUT_BYTES)

            val savedPngBytes = prepared.payload.openStream().use { it.readBytes() }
            assertEquals(prepared.outputBytesCount, savedPngBytes.size.toLong())
            assertEquals(computeSha256Hex(savedPngBytes), prepared.sha256)

            val decodedSaved = SyntheticImages.decodePng(savedPngBytes)
            assertEquals(1072, decodedSaved.width)
            assertEquals(1448, decodedSaved.height)
            assertAllPixelsOpaqueMonochrome(decodedSaved)

            // Transparent top-left notch (50x50 in 536x724 -> 100x100 in 1072x1448) must be pure white.
            assertEquals(255, pixelLum(decodedSaved, 20, 20))
            // Semi-transparent 50% black top-right notch -> ~127-128 gray over white.
            val semiLum = pixelLum(decodedSaved, 1050, 20)
            assertTrue("Expected ~127 for 50% alpha black over white, got $semiLum", semiLum in 124..131)
            // Pure red quadrant -> Rec. 709 ~54; pure green quadrant -> ~182; black -> 0; blue -> ~18.
            assertTrue(pixelLum(decodedSaved, 250, 350) in 50..58)
            assertTrue(pixelLum(decodedSaved, 800, 350) in 178..186)
            assertEquals(0, pixelLum(decodedSaved, 250, 1100))
            assertTrue(pixelLum(decodedSaved, 800, 1100) in 15..22)

            // Monochrome preview matches saved copy pixel-for-pixel.
            val previewImage = (prepared.preview as JvmPreviewHandle).image
            assertEquals(decodedSaved.width, previewImage.width)
            assertEquals(decodedSaved.height, previewImage.height)
            for (y in 0 until decodedSaved.height step 19) {
                for (x in 0 until decodedSaved.width step 19) {
                    assertEquals(decodedSaved.getRGB(x, y), previewImage.getRGB(x, y))
                }
            }
            prepared.releaseResources()
        }
    }

    // T2: Wide landscape source (2:1) in FIT (white margins, preserved aspect ratio) and CROP (full frame, center crop).
    @Test
    fun t02_wideSourceFitWhiteMarginsAndCropCenteredNoMargins() {
        val wide = SyntheticImages.createHighContrastWide(1200, 600)
        val pngBytes = SyntheticImages.encodePng(wide)

        // FIT mode
        val placementFit = WallpaperGeometry.computePlacement(1200, 600, 1072, 1448, ScaleMode.FIT)
        assertTrue(placementFit.hasWhiteMargins)
        assertEquals(1072, placementFit.destRect.width)
        assertEquals(536, placementFit.destRect.height)
        assertEquals(0, placementFit.destRect.left)
        assertEquals(456, placementFit.destRect.top)
        assertEquals(992, placementFit.destRect.bottom)
        assertEquals(2.0, placementFit.destRect.width.toDouble() / placementFit.destRect.height.toDouble(), 0.01)

        val (preparedFit, _) = prepareWithJvmCodec(pngBytes, ScaleMode.FIT)
        val imgFit = SyntheticImages.decodePng(preparedFit.payload.openStream().use { it.readBytes() })
        assertEquals(1072, imgFit.width)
        assertEquals(1448, imgFit.height)
        assertAllPixelsOpaqueMonochrome(imgFit)
        // Top & bottom margins are pure white #FFFFFF
        assertEquals(255, pixelLum(imgFit, 536, 10))
        assertEquals(255, pixelLum(imgFit, 536, 450))
        assertEquals(255, pixelLum(imgFit, 536, 998))
        assertEquals(255, pixelLum(imgFit, 536, 1440))
        // Outer black strips preserved on far left & far right inside fitted band
        assertEquals(0, pixelLum(imgFit, 20, 724))
        assertEquals(0, pixelLum(imgFit, 1052, 724))
        // Upper center dark gray (~32), lower center light gray (~192)
        assertTrue(pixelLum(imgFit, 536, 550) in 28..36)
        assertTrue(pixelLum(imgFit, 536, 900) in 188..196)
        preparedFit.releaseResources()

        // CROP mode
        val placementCrop = WallpaperGeometry.computePlacement(1200, 600, 1072, 1448, ScaleMode.CROP)
        assertFalse(placementCrop.hasWhiteMargins)
        assertEquals(IntRect(0, 0, 1072, 1448), placementCrop.destRect)
        // Aspect ratio of source crop window matches target 1072/1448
        val cropAspect = placementCrop.sourceCropRect.width / placementCrop.sourceCropRect.height
        val targetAspect = 1072f / 1448f
        assertEquals(targetAspect, cropAspect, 0.002f)

        val (preparedCrop, _) = prepareWithJvmCodec(pngBytes, ScaleMode.CROP)
        val imgCrop = SyntheticImages.decodePng(preparedCrop.payload.openStream().use { it.readBytes() })
        assertEquals(1072, imgCrop.width)
        assertEquals(1448, imgCrop.height)
        assertAllPixelsOpaqueMonochrome(imgCrop)
        // Zero white margins: top edge is dark upper center (~32), bottom edge is light lower center (~192)
        assertTrue(pixelLum(imgCrop, 536, 10) in 28..36)
        assertTrue(pixelLum(imgCrop, 536, 1438) in 188..196)
        // Outer black strips (x < 200 and x >= 1000) were cropped out symmetrically!
        assertTrue(pixelLum(imgCrop, 10, 200) in 28..36)
        assertTrue(pixelLum(imgCrop, 1060, 200) in 28..36)
        preparedCrop.releaseResources()
    }

    // T3: Square 1:1 source with transparency in FIT and CROP modes.
    @Test
    fun t03_squareSourceFitAndCrop_proportionsAlphaOverWhiteAndMonochrome() {
        val square = SyntheticImages.createHighContrastSquareWithAlpha(600)
        val pngBytes = SyntheticImages.encodePng(square)

        // FIT: centered 1072 x 1072 with 188px white top & bottom margins
        val placementFit = WallpaperGeometry.computePlacement(600, 600, 1072, 1448, ScaleMode.FIT)
        assertEquals(1072, placementFit.destRect.width)
        assertEquals(1072, placementFit.destRect.height)
        assertEquals(188, placementFit.destRect.top)
        assertEquals(1260, placementFit.destRect.bottom)

        val (preparedFit, _) = prepareWithJvmCodec(pngBytes, ScaleMode.FIT)
        val imgFit = SyntheticImages.decodePng(preparedFit.payload.openStream().use { it.readBytes() })
        assertEquals(1072, imgFit.width)
        assertEquals(1448, imgFit.height)
        assertAllPixelsOpaqueMonochrome(imgFit)
        assertEquals(255, pixelLum(imgFit, 536, 50))    // top white margin
        assertEquals(255, pixelLum(imgFit, 536, 1400))  // bottom white margin
        assertEquals(255, pixelLum(imgFit, 536, 724))   // transparent center composited to pure white
        assertEquals(0, pixelLum(imgFit, 15, 724))      // black left edge preserved
        assertEquals(0, pixelLum(imgFit, 1057, 724))    // black right edge preserved
        preparedFit.releaseResources()

        // CROP: full 1072 x 1448, left/right black edges cropped symmetrically
        val (preparedCrop, _) = prepareWithJvmCodec(pngBytes, ScaleMode.CROP)
        val imgCrop = SyntheticImages.decodePng(preparedCrop.payload.openStream().use { it.readBytes() })
        assertEquals(1072, imgCrop.width)
        assertEquals(1448, imgCrop.height)
        assertAllPixelsOpaqueMonochrome(imgCrop)
        assertEquals(255, pixelLum(imgCrop, 536, 724))  // transparent center -> white
        assertTrue(pixelLum(imgCrop, 536, 20) in 60..68)  // top dark gray (no white margin)
        assertTrue(pixelLum(imgCrop, 15, 724) in 60..68)  // black left edge was cropped off
        assertTrue(pixelLum(imgCrop, 1057, 724) in 60..68) // black right edge was cropped off
        preparedCrop.releaseResources()
    }

    // T4: All 8 EXIF orientations (rotation + mirroring) parsed from real JPEG APP1 bytes in both FIT and CROP.
    @Test
    fun t04_allEightExifOrientationsRotationAndMirroring_bothFitAndCrop() {
        // Raw corners: TL=10, TR=90, BL=170, BR=240
        // For orientations 1..4 (no axis swap): use portrait 400x600.
        // For orientations 5..8 (axis swap): use landscape 600x400 so oriented result is portrait 400x600!
        val portraitJpeg = SyntheticImages.encodeJpeg(SyntheticImages.createFourCornerMarkerImage(400, 600))
        val landscapeJpeg = SyntheticImages.encodeJpeg(SyntheticImages.createFourCornerMarkerImage(600, 400))

        // Expected visual quadrants (TL, TR, BL, BR) for each EXIF orientation 1..8:
        data class ExpectedCorners(
            val orientation: ExifOrientation,
            val tl: Int,
            val tr: Int,
            val bl: Int,
            val br: Int
        )
        val cases = listOf(
            ExpectedCorners(ExifOrientation.NORMAL, 10, 90, 170, 240),
            ExpectedCorners(ExifOrientation.FLIP_HORIZONTAL, 90, 10, 240, 170),
            ExpectedCorners(ExifOrientation.ROTATE_180, 240, 170, 90, 10),
            ExpectedCorners(ExifOrientation.FLIP_VERTICAL, 170, 240, 10, 90),
            ExpectedCorners(ExifOrientation.TRANSPOSE, 10, 170, 90, 240),
            ExpectedCorners(ExifOrientation.ROTATE_90, 170, 10, 240, 90),
            ExpectedCorners(ExifOrientation.TRANSVERSE, 240, 90, 170, 10),
            ExpectedCorners(ExifOrientation.ROTATE_270, 90, 240, 10, 170)
        )

        for (case in cases) {
            val baseJpeg = if (case.orientation.swapsAxes) landscapeJpeg else portraitJpeg
            val jpegWithExif = SyntheticImages.injectJpegExifOrientation(
                jpegBytes = baseJpeg,
                orientationCode = case.orientation.exifCode,
                littleEndian = (case.orientation.exifCode % 2 == 1)
            )
            assertEquals(case.orientation, ExifOrientationParser.parse(jpegWithExif))

            for (mode in listOf(ScaleMode.FIT, ScaleMode.CROP)) {
                val (prepared, _) = prepareWithJvmCodec(jpegWithExif, mode)
                assertEquals(case.orientation, prepared.orientation)
                assertEquals(400, prepared.sourceOrientedWidth)
                assertEquals(600, prepared.sourceOrientedHeight)
                assertEquals(1072, prepared.outputWidth)
                assertEquals(1448, prepared.outputHeight)

                val outImg = SyntheticImages.decodePng(prepared.payload.openStream().use { it.readBytes() })
                assertAllPixelsOpaqueMonochrome(outImg, step = 11)

                // Sample well inside each of the 4 quadrants (safe from JPEG block edges and FIT side margins)
                val tl = pixelLum(outImg, 350, 350)
                val tr = pixelLum(outImg, 720, 350)
                val bl = pixelLum(outImg, 350, 1100)
                val br = pixelLum(outImg, 720, 1100)

                assertTrue("Orientation ${case.orientation} $mode TL expected ~${case.tl}, got $tl", abs(tl - case.tl) <= 8)
                assertTrue("Orientation ${case.orientation} $mode TR expected ~${case.tr}, got $tr", abs(tr - case.tr) <= 8)
                assertTrue("Orientation ${case.orientation} $mode BL expected ~${case.bl}, got $bl", abs(bl - case.bl) <= 8)
                assertTrue("Orientation ${case.orientation} $mode BR expected ~${case.br}, got $br", abs(br - case.br) <= 8)

                if (mode == ScaleMode.FIT) {
                    // 400x600 has ratio 0.667 < 1072/1448 (0.740), so FIT has white left & right margins (~53px)
                    assertEquals(255, pixelLum(outImg, 10, 724))
                    assertEquals(255, pixelLum(outImg, 1062, 724))
                } else {
                    // CROP fills full frame: no white left/right bars
                    assertTrue(abs(pixelLum(outImg, 10, 350) - case.tl) <= 8)
                    assertTrue(abs(pixelLum(outImg, 1062, 350) - case.tr) <= 8)
                }
                prepared.releaseResources()
            }
        }
    }

    @Test
    fun t04b_exifParserSupportsPngExifAndGracefullyHandlesTruncatedOrInvalidData() {
        val png = SyntheticImages.encodePng(SyntheticImages.createFourCornerMarkerImage(100, 80))
        val pngWithExif = SyntheticImages.injectPngExifOrientation(png, ExifOrientation.ROTATE_270.exifCode, littleEndian = false)
        assertEquals(ExifOrientation.ROTATE_270, ExifOrientationParser.parse(pngWithExif))

        // Invalid / truncated / unknown headers always fall back to NORMAL without throwing.
        assertEquals(ExifOrientation.NORMAL, ExifOrientationParser.parse(ByteArray(0)))
        assertEquals(ExifOrientation.NORMAL, ExifOrientationParser.parse(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte())))
        assertEquals(ExifOrientation.NORMAL, ExifOrientationParser.parse("not-an-image-at-all".toByteArray()))

        // Tall narrow source (1:4): FIT adds white left/right margins; CROP crops top/bottom symmetrically.
        val tallFit = WallpaperGeometry.computePlacement(400, 1600, 1072, 1448, ScaleMode.FIT)
        assertTrue(tallFit.hasWhiteMargins)
        assertEquals(362, tallFit.destRect.width)
        assertEquals(1448, tallFit.destRect.height)
        assertEquals(355, tallFit.destRect.left)
        assertEquals(717, tallFit.destRect.right)

        val tallCrop = WallpaperGeometry.computePlacement(400, 1600, 1072, 1448, ScaleMode.CROP)
        assertFalse(tallCrop.hasWhiteMargins)
        assertEquals(IntRect(0, 0, 1072, 1448), tallCrop.destRect)
        assertEquals(0f, tallCrop.sourceCropRect.left, 0.01f)
        assertEquals(400f, tallCrop.sourceCropRect.right, 0.01f)
        assertTrue(tallCrop.sourceCropRect.top > 500f && tallCrop.sourceCropRect.bottom < 1100f)
    }

    @Test
    fun t08a_sampleSizeCapsMemoryWithoutFullDecodeOfHugeSource() {
        // 8000 x 6000 (48 MP) portrait after Rotate 90 -> 6000 x 8000
        val sampleCrop = WallpaperGeometry.computeSampleSize(
            rawWidth = 8000,
            rawHeight = 6000,
            orientation = ExifOrientation.ROTATE_90,
            mode = ScaleMode.CROP
        )
        assertEquals(4, sampleCrop)
        assertTrue((8000L / sampleCrop) * (6000L / sampleCrop) <= WallpaperLimits.MAX_DECODE_PIXELS)

        // Extreme panorama 16000 x 1000 (16 MP) in CROP mode: scale > 1, but pixel budget forces sampleSize >= 2
        val samplePanorama = WallpaperGeometry.computeSampleSize(
            rawWidth = 16000,
            rawHeight = 1000,
            orientation = ExifOrientation.NORMAL,
            mode = ScaleMode.CROP,
            maxDecodePixels = 8_000_000L
        )
        assertEquals(2, samplePanorama)
        assertTrue((16000L / samplePanorama) * (1000L / samplePanorama) <= 8_000_000L)
    }

    @Test
    fun naming_generatesDistinctCollisionSafeNamesNeverMatchingOriginal() {
        val ts = 1_797_180_000_000L // fixed timestamp
        val name1 = WallpaperFileNaming.createDistinctFileName(
            slot = WallpaperSlot.SLEEP,
            mode = ScaleMode.FIT,
            sourceDisplayName = "photo_original.jpg",
            timestampMillis = ts,
            zoneId = ZoneOffset.UTC
        )
        val name2 = WallpaperFileNaming.createDistinctFileName(
            slot = WallpaperSlot.SLEEP,
            mode = ScaleMode.FIT,
            sourceDisplayName = "photo_original.jpg",
            timestampMillis = ts,
            zoneId = ZoneOffset.UTC,
            existingNames = setOf(name1)
        )
        val powerOffName = WallpaperFileNaming.createDistinctFileName(
            slot = WallpaperSlot.POWER_OFF,
            mode = ScaleMode.CROP,
            sourceDisplayName = "photo_original.jpg",
            timestampMillis = ts,
            zoneId = ZoneOffset.UTC
        )
        assertTrue(name1.startsWith("inkhome-sleep-fit-"))
        assertTrue(name1.endsWith(".png"))
        assertNotEquals("photo_original.jpg", name1)
        assertNotEquals(name1, name2)
        assertTrue(name2.endsWith("-2.png"))
        assertTrue(powerOffName.startsWith("inkhome-poweroff-crop-"))
        assertNotEquals(name1, powerOffName)
    }
}
