package app.inkhome.feature.wallpaper

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import kotlin.math.roundToInt

/**
 * Self-contained high-contrast E-Ink styling (Variant B: crisp borders, soft rounded corners,
 * zero animations) matching InkHome-v03 visual guidelines without coupling to sibling modules.
 */
internal object WallpaperColors {
    const val WHITE: Int = Color.WHITE
    const val INK: Int = 0xFF111111.toInt()
    const val BORDER: Int = 0xFF222222.toInt()
    const val MUTED: Int = 0xFF555555.toInt()
    const val MUTED_BORDER: Int = 0xFF9A9A9A.toInt()
    const val SURFACE_TINT: Int = Color.WHITE
    const val SCRIM: Int = 0xCCFFFFFF.toInt()
}

internal fun Context.wpDp(value: Int): Int =
    (value * resources.displayMetrics.density).roundToInt()

internal fun Context.wpDpF(value: Float): Float =
    value * resources.displayMetrics.density

internal fun wallpaperBoxDrawable(
    context: Context,
    fillColor: Int = WallpaperColors.WHITE,
    strokeColor: Int = WallpaperColors.BORDER,
    strokeDp: Float = 1.5f,
    radiusDp: Float = 16f
): GradientDrawable = GradientDrawable().apply {
    setColor(fillColor)
    setStroke(context.wpDpF(strokeDp).roundToInt().coerceAtLeast(1), strokeColor)
    cornerRadius = context.wpDpF(radiusDp)
}
