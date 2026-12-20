package app.inkhome.feature.wallpaper

import app.inkhome.contracts.ActionResult
import app.inkhome.contracts.DeviceAction
import app.inkhome.contracts.DevicePort
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO
import kotlin.math.max

/**
 * JVM test preview handle holding the exact rendered BufferedImage and tracking release calls.
 */
internal class JvmPreviewHandle(
    val image: BufferedImage
) : WallpaperPreviewHandle {
    override val width: Int = image.width
    override val height: Int = image.height
    private val releasedFlag = AtomicBoolean(false)
    val isReleased: Boolean get() = releasedFlag.get()

    override fun release() {
        releasedFlag.set(true)
    }
}

/**
 * Real pixel-level JVM codec using JDK ImageIO + BufferedImage so T1-T10 verify actual decoded
 * images, EXIF orientation transforms, alpha-over-white compositing, Rec. 709 monochrome output,
 * FIT white margins, CROP center geometry, PNG byte encoding, and preview-vs-saved identity.
 *
 * Strictly test-only (under src/test); Android runtime uses [AndroidWallpaperImageCodec].
 */
internal class JvmImageIoWallpaperCodec : WallpaperImageCodec {
    var syntheticBoundsOverride: ImageBounds? = null
    var syntheticEncodedSizeOverride: Long? = null
    var lastPlan: RenderPlan? = null
    var decodeCount: Int = 0

    override fun inspectBounds(input: WallpaperInputData): ImageBounds? {
        syntheticBoundsOverride?.let { return it }
        return try {
            input.openStream().use { stream ->
                ImageIO.createImageInputStream(stream).use { iis ->
                    if (iis == null) return null
                    val readers = ImageIO.getImageReaders(iis)
                    if (!readers.hasNext()) return null
                    val reader = readers.next()
                    try {
                        reader.input = iis
                        val w = reader.getWidth(0)
                        val h = reader.getHeight(0)
                        if (w <= 0 || h <= 0) null else ImageBounds(w, h)
                    } finally {
                        reader.dispose()
                    }
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun renderMonochrome(
        input: WallpaperInputData,
        plan: RenderPlan,
        cancellation: CancellationFlag
    ): RenderOutcome {
        if (cancellation.isCancelled()) return RenderOutcome.Failure(WallpaperError.Cancelled)
        lastPlan = plan
        decodeCount++

        val sourceImage = try {
            input.openStream().use { ImageIO.read(it) }
        } catch (_: Exception) {
            null
        } ?: return RenderOutcome.Failure(WallpaperError.CorruptedImage)

        if (cancellation.isCancelled()) return RenderOutcome.Failure(WallpaperError.Cancelled)

        // Subsample according to plan.sampleSize just like Android BitmapFactory inSampleSize.
        val sample = plan.sampleSize.coerceAtLeast(1)
        val subW = max(1, (sourceImage.width + sample - 1) / sample)
        val subH = max(1, (sourceImage.height + sample - 1) / sample)
        val subsampled = if (sample == 1) {
            sourceImage
        } else {
            BufferedImage(subW, subH, BufferedImage.TYPE_INT_ARGB).also { out ->
                for (y in 0 until subH) {
                    val sy = (y * sample).coerceAtMost(sourceImage.height - 1)
                    for (x in 0 until subW) {
                        val sx = (x * sample).coerceAtMost(sourceImage.width - 1)
                        out.setRGB(x, y, sourceImage.getRGB(sx, sy))
                    }
                }
            }
        }

        val oriented = WallpaperGeometry.orientedDimensions(subsampled.width, subsampled.height, plan.orientation)
        val placement = WallpaperGeometry.computePlacement(
            orientedWidth = oriented.width,
            orientedHeight = oriented.height,
            targetWidth = plan.targetWidth,
            targetHeight = plan.targetHeight,
            mode = plan.mode
        )

        val target = BufferedImage(plan.targetWidth, plan.targetHeight, BufferedImage.TYPE_INT_ARGB)
        val whiteArgb = 0xFFFFFFFF.toInt()
        for (y in 0 until plan.targetHeight) {
            for (x in 0 until plan.targetWidth) {
                target.setRGB(x, y, whiteArgb)
            }
        }

        val dest = placement.destRect
        val crop = placement.sourceCropRect
        for (dy in dest.top until dest.bottom) {
            if (cancellation.isCancelled()) return RenderOutcome.Failure(WallpaperError.Cancelled)
            val normY = (dy - dest.top + 0.5f) / dest.height.toFloat()
            val orientY = (crop.top + normY * crop.height).toInt().coerceIn(0, oriented.height - 1)
            for (dx in dest.left until dest.right) {
                val normX = (dx - dest.left + 0.5f) / dest.width.toFloat()
                val orientX = (crop.left + normX * crop.width).toInt().coerceIn(0, oriented.width - 1)
                val packed = WallpaperGeometry.mapOrientedToRaw(
                    outX = orientX,
                    outY = orientY,
                    rawWidth = subsampled.width,
                    rawHeight = subsampled.height,
                    orientation = plan.orientation
                )
                val rawX = (packed ushr 32).toInt()
                val rawY = (packed and 0xFFFFFFFFL).toInt()
                val monoArgb = WallpaperGeometry.compositeOverWhiteAndMonochrome(subsampled.getRGB(rawX, rawY))
                target.setRGB(dx, dy, monoArgb)
            }
        }

        val baos = ByteArrayOutputStream()
        val ok = ImageIO.write(target, "png", baos)
        if (!ok) return RenderOutcome.Failure(WallpaperError.WriteFailed)
        val pngBytes = baos.toByteArray()

        val payload: WallpaperEncodedPayload = syntheticEncodedSizeOverride?.let { forcedSize ->
            SyntheticSizePayload(pngBytes, forcedSize)
        } ?: ByteArrayEncodedPayload(pngBytes, mimeType = "image/png")

        return RenderOutcome.Success(
            RenderedWallpaperOutput(
                outputWidth = plan.targetWidth,
                outputHeight = plan.targetHeight,
                preview = JvmPreviewHandle(target),
                payload = payload
            )
        )
    }

    private class SyntheticSizePayload(
        private val actualBytes: ByteArray,
        override val byteCount: Long
    ) : WallpaperEncodedPayload {
        override val mimeType: String = "image/png"
        override val sha256: String = computeSha256Hex(actualBytes)
        var released: Boolean = false
        override fun openStream(): InputStream = actualBytes.inputStream()
        override fun release() {
            released = true
        }
    }
}

internal object SyntheticImages {

    fun encodePng(image: BufferedImage): ByteArray {
        val baos = ByteArrayOutputStream()
        check(ImageIO.write(image, "png", baos))
        return baos.toByteArray()
    }

    fun encodeJpeg(image: BufferedImage): ByteArray {
        val rgb = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
        val g = rgb.createGraphics()
        try {
            g.color = java.awt.Color.WHITE
            g.fillRect(0, 0, image.width, image.height)
            g.drawImage(image, 0, 0, null)
        } finally {
            g.dispose()
        }
        val baos = ByteArrayOutputStream()
        check(ImageIO.write(rgb, "jpg", baos))
        return baos.toByteArray()
    }

    fun decodePng(bytes: ByteArray): BufferedImage =
        requireNotNull(ImageIO.read(ByteArrayInputStream(bytes))) { "Failed to decode PNG bytes" }

    /**
     * Inserts a real JPEG APP1 EXIF orientation segment right after SOI (FF D8).
     */
    fun injectJpegExifOrientation(
        jpegBytes: ByteArray,
        orientationCode: Int,
        littleEndian: Boolean = true
    ): ByteArray {
        require(jpegBytes.size >= 2 && (jpegBytes[0].toInt() and 0xFF) == 0xFF && (jpegBytes[1].toInt() and 0xFF) == 0xD8)
        val tiff = buildTiffWithOrientation(orientationCode, littleEndian)
        val payloadLen = 6 + tiff.size // "Exif\0\0" + TIFF
        val segmentLen = payloadLen + 2
        val out = ByteArrayOutputStream()
        out.write(0xFF)
        out.write(0xD8)
        out.write(0xFF)
        out.write(0xE1)
        out.write((segmentLen ushr 8) and 0xFF)
        out.write(segmentLen and 0xFF)
        out.write("Exif".toByteArray(Charsets.US_ASCII))
        out.write(0)
        out.write(0)
        out.write(tiff)
        out.write(jpegBytes, 2, jpegBytes.size - 2)
        return out.toByteArray()
    }

    /**
     * Inserts a real PNG eXIf chunk right after IHDR.
     */
    fun injectPngExifOrientation(
        pngBytes: ByteArray,
        orientationCode: Int,
        littleEndian: Boolean = false
    ): ByteArray {
        // IHDR starts at byte 8: 4-byte len (13) + 4-byte "IHDR" + 13 bytes data + 4-byte CRC = 25 bytes -> ends at 33.
        val insertAt = 33
        val tiff = buildTiffWithOrientation(orientationCode, littleEndian)
        val out = ByteArrayOutputStream()
        out.write(pngBytes, 0, insertAt)
        // Chunk length (big-endian)
        out.write((tiff.size ushr 24) and 0xFF)
        out.write((tiff.size ushr 16) and 0xFF)
        out.write((tiff.size ushr 8) and 0xFF)
        out.write(tiff.size and 0xFF)
        val type = "eXIf".toByteArray(Charsets.US_ASCII)
        out.write(type)
        out.write(tiff)
        // CRC32 over type + data
        val crc = java.util.zip.CRC32()
        crc.update(type)
        crc.update(tiff)
        val crcVal = crc.value.toInt()
        out.write((crcVal ushr 24) and 0xFF)
        out.write((crcVal ushr 16) and 0xFF)
        out.write((crcVal ushr 8) and 0xFF)
        out.write(crcVal and 0xFF)
        out.write(pngBytes, insertAt, pngBytes.size - insertAt)
        return out.toByteArray()
    }

    private fun buildTiffWithOrientation(orientationCode: Int, littleEndian: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeU16(v: Int) {
            if (littleEndian) {
                out.write(v and 0xFF)
                out.write((v ushr 8) and 0xFF)
            } else {
                out.write((v ushr 8) and 0xFF)
                out.write(v and 0xFF)
            }
        }
        fun writeU32(v: Int) {
            if (littleEndian) {
                out.write(v and 0xFF)
                out.write((v ushr 8) and 0xFF)
                out.write((v ushr 16) and 0xFF)
                out.write((v ushr 24) and 0xFF)
            } else {
                out.write((v ushr 24) and 0xFF)
                out.write((v ushr 16) and 0xFF)
                out.write((v ushr 8) and 0xFF)
                out.write(v and 0xFF)
            }
        }
        // Header (8 bytes)
        if (littleEndian) {
            out.write('I'.code); out.write('I'.code)
        } else {
            out.write('M'.code); out.write('M'.code)
        }
        writeU16(42)
        writeU32(8)
        // IFD0: 1 entry (2 + 12 + 4 = 18 bytes)
        writeU16(1)
        writeU16(0x0112) // Orientation tag
        writeU16(3)      // SHORT
        writeU32(1)      // count = 1
        writeU16(orientationCode)
        writeU16(0)      // padding to 4-byte value field
        writeU32(0)      // next IFD offset = 0
        return out.toByteArray()
    }

    /**
     * Creates a high-contrast synthetic portrait image with colored quadrants and transparent corner
     * strips so alpha compositing and monochrome conversion can be verified pixel-by-pixel.
     */
    fun createHighContrastPortrait(width: Int = 1072, height: Int = 1448): BufferedImage {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val halfW = width / 2
        val halfH = height / 2
        for (y in 0 until height) {
            for (x in 0 until width) {
                val argb = when {
                    // Transparent top-left notch (50x50) -> must composite to pure white #FFFFFF
                    x < 50 && y < 50 -> 0x00000000
                    // Semi-transparent 50% black notch in top-right -> must composite to ~#808080
                    x >= width - 50 && y < 50 -> 0x80000000.toInt()
                    // Top-left quadrant: pure red (#FF0000) -> monochrome luminance ~54
                    x < halfW && y < halfH -> 0xFFFF0000.toInt()
                    // Top-right quadrant: pure green (#00FF00) -> monochrome luminance ~182
                    x >= halfW && y < halfH -> 0xFF00FF00.toInt()
                    // Bottom-left quadrant: pure black (#000000) -> luminance 0
                    x < halfW && y >= halfH -> 0xFF000000.toInt()
                    // Bottom-right quadrant: bright blue (#0000FF) -> monochrome luminance ~18
                    else -> 0xFF0000FF.toInt()
                }
                img.setRGB(x, y, argb)
            }
        }
        return img
    }

    /**
     * Wide 2:1 synthetic image with dark outer edge bands (left/right 200px) and bright center band,
     * allowing exact verification of FIT (outer bands preserved, white top/bottom margins) vs
     * CROP (outer bands symmetrically cropped, zero white margins).
     */
    fun createHighContrastWide(width: Int = 1200, height: Int = 600): BufferedImage {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val argb = when {
                    x < width / 6 || x >= width - width / 6 -> 0xFF000000.toInt() // black outer strips
                    y < height / 2 -> 0xFF202020.toInt()                           // dark upper center
                    else -> 0xFFC0C0C0.toInt()                                     // light lower center
                }
                img.setRGB(x, y, argb)
            }
        }
        return img
    }

    /**
     * Square 1:1 synthetic image with fully transparent inner badge and high-contrast dark border.
     */
    fun createHighContrastSquareWithAlpha(size: Int = 600): BufferedImage {
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val centerMin = size / 3
        val centerMax = size - size / 3
        for (y in 0 until size) {
            for (x in 0 until size) {
                val argb = when {
                    x in centerMin until centerMax && y in centerMin until centerMax -> 0x00112233 // fully transparent -> white
                    x < 40 || x >= size - 40 -> 0xFF000000.toInt()                                 // black left/right edges
                    else -> 0xFF404040.toInt()                                                     // dark gray field
                }
                img.setRGB(x, y, argb)
            }
        }
        return img
    }

    /**
     * Creates a raw asymmetric image with 4 uniquely shaded corners (black, dark-gray, mid-gray,
     * light-gray) so every EXIF orientation 1..8 maps each corner to a distinct verifiable quadrant.
     */
    fun createFourCornerMarkerImage(rawWidth: Int, rawHeight: Int): BufferedImage {
        val img = BufferedImage(rawWidth, rawHeight, BufferedImage.TYPE_INT_RGB)
        val halfW = rawWidth / 2
        val halfH = rawHeight / 2
        for (y in 0 until rawHeight) {
            for (x in 0 until rawWidth) {
                val gray = when {
                    x < halfW && y < halfH -> 10    // Raw TL
                    x >= halfW && y < halfH -> 90   // Raw TR
                    x < halfW && y >= halfH -> 170  // Raw BL
                    else -> 240                     // Raw BR
                }
                val rgb = (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
                img.setRGB(x, y, rgb)
            }
        }
        return img
    }
}

internal class FakeWallpaperSourceReader : WallpaperSourceReader {
    private val entries = mutableMapOf<String, () -> InputStream>()
    private val originalSnapshots = mutableMapOf<String, ByteArray>()
    var readCalls: Int = 0
    var maxBytesObservedInStream: Long = 0L

    fun putBytes(uri: String, bytes: ByteArray) {
        val immutableCopy = bytes.copyOf()
        originalSnapshots[uri] = immutableCopy
        entries[uri] = { ByteArrayInputStream(bytes) }
    }

    fun putThrowing(uri: String, exceptionFactory: () -> Throwable) {
        entries[uri] = { throw exceptionFactory() }
    }

    fun putStreamFactory(uri: String, factory: () -> InputStream) {
        entries[uri] = factory
    }

    fun originalBytes(uri: String): ByteArray = requireNotNull(originalSnapshots[uri])

    override fun readBounded(
        source: WallpaperSource,
        limits: WallpaperLimits,
        cancellation: CancellationFlag
    ): ReadOutcome {
        readCalls++
        if (cancellation.isCancelled()) return ReadOutcome.Failure(WallpaperError.Cancelled)
        val factory = entries[source.uri] ?: return ReadOutcome.Failure(WallpaperError.ReadFailed)
        val stream = try {
            factory()
        } catch (_: SecurityException) {
            return ReadOutcome.Failure(WallpaperError.AccessDenied)
        } catch (_: IOException) {
            return ReadOutcome.Failure(WallpaperError.ReadFailed)
        }
        val baos = ByteArrayOutputStream()
        val copyResult = stream.use { input ->
            BoundedInputReader.copyBounded(input, baos, limits.maxInputBytes, cancellation)
        }
        return when (copyResult) {
            is BoundedInputReader.CopyResult.Completed -> {
                maxBytesObservedInStream = maxOf(maxBytesObservedInStream, copyResult.bytesRead)
                ReadOutcome.Success(ByteArrayInputData(baos.toByteArray()))
            }
            is BoundedInputReader.CopyResult.Failed -> {
                if (copyResult.error is WallpaperError.InputTooLarge) {
                    copyResult.error.observedBytes?.let {
                        maxBytesObservedInStream = maxOf(maxBytesObservedInStream, it)
                    }
                }
                ReadOutcome.Failure(copyResult.error)
            }
        }
    }
}

internal class FakeWallpaperCopyStore(
    override val relativeFolder: String = WallpaperStrings.DEFAULT_RELATIVE_FOLDER
) : WallpaperCopyStore {
    val savedFiles = linkedMapOf<String, ByteArray>()
    val pendingFiles = linkedMapOf<String, ByteArray>()
    var saveAttempts: Int = 0
    var cleanedUpPendingCount: Int = 0
    var overwriteAttempted: Boolean = false
    var nextFailure: WallpaperError? = null
    var failAfterBytes: Long? = null

    override fun existingFileNames(): Set<String> = savedFiles.keys.toSet()

    override fun saveCopy(
        slot: WallpaperSlot,
        fileName: String,
        mode: ScaleMode,
        width: Int,
        height: Int,
        payload: WallpaperEncodedPayload,
        savedAtMillis: Long,
        cancellation: CancellationFlag
    ): SaveOutcome {
        saveAttempts++
        if (cancellation.isCancelled()) return SaveOutcome.Failure(WallpaperError.Cancelled)
        if (fileName in savedFiles) {
            overwriteAttempted = true
            return SaveOutcome.Failure(WallpaperError.WriteFailed)
        }
        nextFailure?.let { err ->
            nextFailure = null
            return SaveOutcome.Failure(err)
        }

        val partial = ByteArrayOutputStream()
        pendingFiles[fileName] = ByteArray(0)
        val failAt = failAfterBytes
        failAfterBytes = null
        try {
            payload.openStream().use { input ->
                val buf = ByteArray(4096)
                var written = 0L
                while (true) {
                    if (cancellation.isCancelled()) {
                        pendingFiles.remove(fileName)
                        cleanedUpPendingCount++
                        return SaveOutcome.Failure(WallpaperError.Cancelled)
                    }
                    val read = input.read(buf)
                    if (read == -1) break
                    partial.write(buf, 0, read)
                    written += read.toLong()
                    pendingFiles[fileName] = partial.toByteArray()
                    if (failAt != null && written >= failAt) {
                        throw IOException("Simulated partial write failure at $written bytes")
                    }
                }
            }
            val bytes = partial.toByteArray()
            pendingFiles.remove(fileName)
            savedFiles[fileName] = bytes
            return SaveOutcome.Saved(
                SavedWallpaperRecord(
                    slot = slot,
                    fileName = fileName,
                    uri = "content://media/external/images/media/$saveAttempts",
                    relativeFolder = relativeFolder,
                    mode = mode,
                    width = width,
                    height = height,
                    byteSize = bytes.size.toLong(),
                    sha256 = computeSha256Hex(bytes),
                    savedAtMillis = savedAtMillis
                )
            )
        } catch (_: IOException) {
            pendingFiles.remove(fileName)
            cleanedUpPendingCount++
            return SaveOutcome.Failure(WallpaperError.WriteFailed)
        }
    }
}

internal class InMemoryWallpaperStateStore : WallpaperStateStore {
    val records = mutableMapOf<WallpaperSlot, SavedWallpaperRecord>()
    var throwOnLoad: Boolean = false
    var saveCount: Int = 0

    override fun load(slot: WallpaperSlot): SavedWallpaperRecord? {
        if (throwOnLoad) throw IllegalStateException("Corrupted prefs")
        return records[slot]
    }

    override fun save(record: SavedWallpaperRecord) {
        saveCount++
        records[record.slot] = record
    }
}

internal class FakeWallpaperDevicePort(
    var nextResult: () -> ActionResult = { ActionResult.SettingsOpened }
) : DevicePort {
    val actions = mutableListOf<DeviceAction>()

    override fun perform(action: DeviceAction): ActionResult {
        actions.add(action)
        return nextResult()
    }
}

internal class ControllableWallpaperExecutor(
    var immediate: Boolean = true
) : WallpaperExecutor {
    private val queue = ArrayDeque<Runnable>()
    val pendingCount: Int get() = queue.size

    override fun execute(task: Runnable) {
        if (immediate) {
            task.run()
        } else {
            queue.addLast(task)
        }
    }

    fun runNext(): Boolean {
        val next = queue.pollFirst() ?: return false
        next.run()
        return true
    }

    fun runLast(): Boolean {
        val last = queue.pollLast() ?: return false
        last.run()
        return true
    }

    fun runAll() {
        while (runNext()) {
            // drain
        }
    }
}

internal class ControllableMainThreadDispatcher(
    var immediate: Boolean = true
) : MainThreadDispatcher {
    private val queue = ArrayDeque<Runnable>()
    val pendingCount: Int get() = queue.size

    override fun post(task: Runnable) {
        if (immediate) {
            task.run()
        } else {
            queue.addLast(task)
        }
    }

    fun runNext(): Boolean {
        val next = queue.pollFirst() ?: return false
        next.run()
        return true
    }

    fun runAll() {
        while (runNext()) {
            // drain
        }
    }
}
