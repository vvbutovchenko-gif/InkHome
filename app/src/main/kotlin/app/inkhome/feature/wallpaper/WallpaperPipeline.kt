package app.inkhome.feature.wallpaper

sealed interface PrepareOutcome {
    data class Success(val prepared: PreparedWallpaper) : PrepareOutcome
    data class Failure(val error: WallpaperError) : PrepareOutcome
}

/**
 * Single-pipeline wallpaper preparation engine:
 * 1) Bounded streaming read (rejects empty and oversized inputs even with unknown length).
 * 2) Bounds-only inspection & EXIF orientation detection (rejects corrupted inputs & image bombs).
 * 3) Memory-bounded subsampled monochrome rendering to exact 1072 x 1448 (FIT on white or center CROP).
 * 4) Strict output size validation (`<= 10_000_000` bytes by default) so preview and exported bytes match.
 */
class WallpaperPipeline(
    private val sourceReader: WallpaperSourceReader,
    private val codec: WallpaperImageCodec,
    private val limits: WallpaperLimits = WallpaperLimits()
) {

    fun prepare(
        slot: WallpaperSlot,
        source: WallpaperSource,
        mode: ScaleMode,
        cancellation: CancellationFlag
    ): PrepareOutcome {
        if (cancellation.isCancelled()) {
            return PrepareOutcome.Failure(WallpaperError.Cancelled)
        }

        val declared = source.declaredSizeBytes
        if (declared != null && declared == 0L) {
            return PrepareOutcome.Failure(WallpaperError.EmptyInput)
        }
        if (declared != null && declared > limits.maxInputBytes) {
            return PrepareOutcome.Failure(WallpaperError.InputTooLarge(limits.maxInputBytes, declared))
        }

        val readOutcome = sourceReader.readBounded(source, limits, cancellation)
        val inputData = when (readOutcome) {
            is ReadOutcome.Success -> readOutcome.data
            is ReadOutcome.Failure -> return PrepareOutcome.Failure(readOutcome.error)
        }

        return inputData.use { data ->
            if (cancellation.isCancelled()) {
                return@use PrepareOutcome.Failure(WallpaperError.Cancelled)
            }
            if (data.byteCount <= 0L) {
                return@use PrepareOutcome.Failure(WallpaperError.EmptyInput)
            }
            if (data.byteCount > limits.maxInputBytes) {
                return@use PrepareOutcome.Failure(WallpaperError.InputTooLarge(limits.maxInputBytes, data.byteCount))
            }

            val bounds = try {
                codec.inspectBounds(data)
            } catch (_: RuntimeException) {
                null
            } ?: return@use PrepareOutcome.Failure(WallpaperError.CorruptedImage)

            if (bounds.width > limits.maxSourceDimension ||
                bounds.height > limits.maxSourceDimension ||
                bounds.width.toLong() * bounds.height.toLong() > limits.maxSourcePixels
            ) {
                return@use PrepareOutcome.Failure(
                    WallpaperError.DimensionsTooLarge(
                        width = bounds.width,
                        height = bounds.height,
                        maxDimension = limits.maxSourceDimension,
                        maxPixels = limits.maxSourcePixels
                    )
                )
            }

            if (cancellation.isCancelled()) {
                return@use PrepareOutcome.Failure(WallpaperError.Cancelled)
            }

            val parsedExif = runCatching {
                data.openStream().use { ExifOrientationParser.parse(it) }
            }.getOrDefault(ExifOrientation.NORMAL)

            val orientation = if (parsedExif != ExifOrientation.NORMAL) {
                parsedExif
            } else {
                runCatching { codec.detectOrientationFallback(data) }.getOrDefault(ExifOrientation.NORMAL)
            }

            val plan = WallpaperGeometry.createPlan(
                bounds = bounds,
                orientation = orientation,
                mode = mode,
                limits = limits
            )

            val renderOutcome = try {
                codec.renderMonochrome(data, plan, cancellation)
            } catch (_: OutOfMemoryError) {
                return@use PrepareOutcome.Failure(
                    WallpaperError.DimensionsTooLarge(
                        width = bounds.width,
                        height = bounds.height,
                        maxDimension = limits.maxSourceDimension,
                        maxPixels = limits.maxSourcePixels
                    )
                )
            } catch (_: RuntimeException) {
                return@use PrepareOutcome.Failure(WallpaperError.CorruptedImage)
            }

            val rendered = when (renderOutcome) {
                is RenderOutcome.Success -> renderOutcome.output
                is RenderOutcome.Failure -> return@use PrepareOutcome.Failure(renderOutcome.error)
            }

            if (cancellation.isCancelled()) {
                rendered.releaseResources()
                return@use PrepareOutcome.Failure(WallpaperError.Cancelled)
            }

            if (rendered.outputWidth != limits.targetWidth || rendered.outputHeight != limits.targetHeight) {
                rendered.releaseResources()
                return@use PrepareOutcome.Failure(WallpaperError.CorruptedImage)
            }

            val outputBytes = rendered.payload.byteCount
            if (outputBytes <= 0L) {
                rendered.releaseResources()
                return@use PrepareOutcome.Failure(WallpaperError.CorruptedImage)
            }
            if (outputBytes > limits.maxOutputBytes) {
                rendered.releaseResources()
                return@use PrepareOutcome.Failure(
                    WallpaperError.OutputTooLarge(
                        actualBytes = outputBytes,
                        limitBytes = limits.maxOutputBytes
                    )
                )
            }

            PrepareOutcome.Success(
                PreparedWallpaper(
                    slot = slot,
                    source = source,
                    mode = mode,
                    orientation = orientation,
                    sourceRawWidth = bounds.width,
                    sourceRawHeight = bounds.height,
                    sourceOrientedWidth = plan.orientedWidth,
                    sourceOrientedHeight = plan.orientedHeight,
                    sampleSize = plan.sampleSize,
                    outputWidth = rendered.outputWidth,
                    outputHeight = rendered.outputHeight,
                    outputBytesCount = outputBytes,
                    mimeType = rendered.payload.mimeType,
                    sha256 = rendered.payload.sha256,
                    preview = rendered.preview,
                    payload = rendered.payload
                )
            )
        }
    }
}
