package app.inkhome.feature.wallpaper

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class ImageBounds(
    val width: Int,
    val height: Int
) {
    init {
        require(width > 0 && height > 0) { "Image dimensions must be positive" }
    }
}

data class IntRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

data class FloatRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

data class RenderPlacement(
    val orientedWidth: Int,
    val orientedHeight: Int,
    val targetWidth: Int,
    val targetHeight: Int,
    val mode: ScaleMode,
    val sourceCropRect: FloatRect,
    val destRect: IntRect,
    val scale: Double,
    val hasWhiteMargins: Boolean
)

data class RenderPlan(
    val rawWidth: Int,
    val rawHeight: Int,
    val orientation: ExifOrientation,
    val orientedWidth: Int,
    val orientedHeight: Int,
    val sampleSize: Int,
    val mode: ScaleMode,
    val targetWidth: Int,
    val targetHeight: Int
)

object WallpaperGeometry {

    fun orientedDimensions(rawWidth: Int, rawHeight: Int, orientation: ExifOrientation): ImageBounds =
        if (orientation.swapsAxes) ImageBounds(rawHeight, rawWidth)
        else ImageBounds(rawWidth, rawHeight)

    /**
     * Computes a power-of-two [inSampleSize] that:
     * 1) avoids decoding unnecessarily huge resolutions for [targetWidth] x [targetHeight], and
     * 2) strictly enforces decoded pixel count <= [maxDecodePixels] to bound RAM usage.
     */
    fun computeSampleSize(
        rawWidth: Int,
        rawHeight: Int,
        orientation: ExifOrientation,
        mode: ScaleMode,
        targetWidth: Int = WallpaperLimits.TARGET_WIDTH,
        targetHeight: Int = WallpaperLimits.TARGET_HEIGHT,
        maxDecodePixels: Long = WallpaperLimits.MAX_DECODE_PIXELS
    ): Int {
        require(rawWidth > 0 && rawHeight > 0) { "raw dimensions must be positive" }
        require(targetWidth > 0 && targetHeight > 0) { "target dimensions must be positive" }
        require(maxDecodePixels > 0) { "maxDecodePixels must be positive" }

        val oriented = orientedDimensions(rawWidth, rawHeight, orientation)
        val scale = when (mode) {
            ScaleMode.FIT -> min(
                targetWidth.toDouble() / oriented.width.toDouble(),
                targetHeight.toDouble() / oriented.height.toDouble()
            )
            ScaleMode.CROP -> max(
                targetWidth.toDouble() / oriented.width.toDouble(),
                targetHeight.toDouble() / oriented.height.toDouble()
            )
        }

        var sample = 1
        if (scale > 0.0 && scale < 0.5) {
            val maxRatio = floor(1.0 / scale).toInt()
            while (sample * 2 <= maxRatio) {
                sample *= 2
            }
        }

        // Enforce strict decoded pixel budget even for extreme panoramas in CROP mode.
        while (decodedPixels(rawWidth, rawHeight, sample) > maxDecodePixels) {
            sample *= 2
        }
        return sample
    }

    private fun decodedPixels(rawWidth: Int, rawHeight: Int, sampleSize: Int): Long {
        val w = max(1, (rawWidth + sampleSize - 1) / sampleSize).toLong()
        val h = max(1, (rawHeight + sampleSize - 1) / sampleSize).toLong()
        return w * h
    }

    fun createPlan(
        bounds: ImageBounds,
        orientation: ExifOrientation,
        mode: ScaleMode,
        limits: WallpaperLimits
    ): RenderPlan {
        val oriented = orientedDimensions(bounds.width, bounds.height, orientation)
        val sampleSize = computeSampleSize(
            rawWidth = bounds.width,
            rawHeight = bounds.height,
            orientation = orientation,
            mode = mode,
            targetWidth = limits.targetWidth,
            targetHeight = limits.targetHeight,
            maxDecodePixels = limits.maxDecodePixels
        )
        return RenderPlan(
            rawWidth = bounds.width,
            rawHeight = bounds.height,
            orientation = orientation,
            orientedWidth = oriented.width,
            orientedHeight = oriented.height,
            sampleSize = sampleSize,
            mode = mode,
            targetWidth = limits.targetWidth,
            targetHeight = limits.targetHeight
        )
    }

    fun computePlacement(
        orientedWidth: Int,
        orientedHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
        mode: ScaleMode
    ): RenderPlacement {
        require(orientedWidth > 0 && orientedHeight > 0) { "oriented dimensions must be positive" }
        require(targetWidth > 0 && targetHeight > 0) { "target dimensions must be positive" }

        return when (mode) {
            ScaleMode.FIT -> {
                val scale = min(
                    targetWidth.toDouble() / orientedWidth.toDouble(),
                    targetHeight.toDouble() / orientedHeight.toDouble()
                )
                val destW = (orientedWidth * scale).roundToInt().coerceIn(1, targetWidth)
                val destH = (orientedHeight * scale).roundToInt().coerceIn(1, targetHeight)
                val left = (targetWidth - destW) / 2
                val top = (targetHeight - destH) / 2
                val dest = IntRect(left, top, left + destW, top + destH)
                RenderPlacement(
                    orientedWidth = orientedWidth,
                    orientedHeight = orientedHeight,
                    targetWidth = targetWidth,
                    targetHeight = targetHeight,
                    mode = mode,
                    sourceCropRect = FloatRect(0f, 0f, orientedWidth.toFloat(), orientedHeight.toFloat()),
                    destRect = dest,
                    scale = scale,
                    hasWhiteMargins = dest.left > 0 || dest.top > 0 || dest.right < targetWidth || dest.bottom < targetHeight
                )
            }
            ScaleMode.CROP -> {
                val scale = max(
                    targetWidth.toDouble() / orientedWidth.toDouble(),
                    targetHeight.toDouble() / orientedHeight.toDouble()
                )
                val cropW = (targetWidth.toDouble() / scale).coerceAtMost(orientedWidth.toDouble())
                val cropH = (targetHeight.toDouble() / scale).coerceAtMost(orientedHeight.toDouble())
                val srcLeft = (orientedWidth.toDouble() - cropW) / 2.0
                val srcTop = (orientedHeight.toDouble() - cropH) / 2.0
                RenderPlacement(
                    orientedWidth = orientedWidth,
                    orientedHeight = orientedHeight,
                    targetWidth = targetWidth,
                    targetHeight = targetHeight,
                    mode = mode,
                    sourceCropRect = FloatRect(
                        left = srcLeft.toFloat(),
                        top = srcTop.toFloat(),
                        right = (srcLeft + cropW).toFloat(),
                        bottom = (srcTop + cropH).toFloat()
                    ),
                    destRect = IntRect(0, 0, targetWidth, targetHeight),
                    scale = scale,
                    hasWhiteMargins = false
                )
            }
        }
    }

    /**
     * Maps a pixel coordinate `(outX, outY)` in EXIF-corrected oriented space back to raw pixel
     * coordinate `(rawX, rawY)` in the unrotated source buffer of size `rawWidth x rawHeight`.
     */
    fun mapOrientedToRaw(
        outX: Int,
        outY: Int,
        rawWidth: Int,
        rawHeight: Int,
        orientation: ExifOrientation
    ): Long {
        val rawX: Int
        val rawY: Int
        when (orientation) {
            ExifOrientation.NORMAL -> {
                rawX = outX
                rawY = outY
            }
            ExifOrientation.FLIP_HORIZONTAL -> {
                rawX = rawWidth - 1 - outX
                rawY = outY
            }
            ExifOrientation.ROTATE_180 -> {
                rawX = rawWidth - 1 - outX
                rawY = rawHeight - 1 - outY
            }
            ExifOrientation.FLIP_VERTICAL -> {
                rawX = outX
                rawY = rawHeight - 1 - outY
            }
            ExifOrientation.TRANSPOSE -> {
                // forward: (x, y) -> (y, x), inverse: (u, v) -> (v, u)
                rawX = outY
                rawY = outX
            }
            ExifOrientation.ROTATE_90 -> {
                // forward: (x, y) -> (H - 1 - y, x), inverse: (u, v) -> (v, H - 1 - u)
                rawX = outY
                rawY = rawHeight - 1 - outX
            }
            ExifOrientation.TRANSVERSE -> {
                // forward: (x, y) -> (H - 1 - y, W - 1 - x), inverse: (u, v) -> (W - 1 - v, H - 1 - u)
                rawX = rawWidth - 1 - outY
                rawY = rawHeight - 1 - outX
            }
            ExifOrientation.ROTATE_270 -> {
                // forward: (x, y) -> (y, W - 1 - x), inverse: (u, v) -> (W - 1 - v, u)
                rawX = rawWidth - 1 - outY
                rawY = outX
            }
        }
        val cx = rawX.coerceIn(0, rawWidth - 1)
        val cy = rawY.coerceIn(0, rawHeight - 1)
        return (cx.toLong() shl 32) or (cy.toLong() and 0xFFFFFFFFL)
    }

    /**
     * Composites a non-premultiplied ARGB pixel over opaque white (#FFFFFF) and converts to
     * opaque monochrome ARGB using Android ColorMatrix.setSaturation(0f) luminance weights
     * (0.213 R + 0.715 G + 0.072 B).
     */
    fun compositeOverWhiteAndMonochrome(argb: Int): Int {
        val a = (argb ushr 24) and 0xFF
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF

        val invA = 255 - a
        val cr = (r * a + 255 * invA + 127) / 255
        val cg = (g * a + 255 * invA + 127) / 255
        val cb = (b * a + 255 * invA + 127) / 255

        val lum = (0.213f * cr + 0.715f * cg + 0.072f * cb).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (lum shl 16) or (lum shl 8) or lum
    }
}
